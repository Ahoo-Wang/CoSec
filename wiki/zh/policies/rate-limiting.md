---
title: "限流"
description: "用策略文档中的规则，按调用方、路径或任意键限制被允许的请求能以多高的频率执行。"
---

# 限流 {#rate-limiting}

面向需要防止 API 被滥用的策略作者和运维人员。限流规则保存在策略文档中，只在请求获得 Permit 后运行；本指南介绍如何编写规则、选择计数后端，以及触发限制时客户端会看到什么。

策略决定请求是否被允许；限流规则决定被允许的请求能以多高的频率通过。规则是 Permit 的*义务*：被拒绝或无法决策的请求不消耗任何许可，因此永远不会占用正常调用方的配额。[代码中的检查](../integration/checks.md)、`simulate`、`explain` 和影子求值同样不消耗许可。

```mermaid
flowchart LR
    A[请求] --> B[决策]
    B -->|Deny| D[401 / 403]
    B -->|Indeterminate| U[503]
    B -->|Permit| C{匹配的<br>限流规则}
    C -->|没有| E[放行]
    C -->|还有许可| E
    C -->|某条规则耗尽| F[429]
    C -->|严格规则无法计数| U
```

## 规则 {#rules}

每个文档都可以在 `rateLimits` 中定义规则（[字段](./language.md#rate-limit-rules)）：

```json
{
  "schema": 2,
  "revision": 7,
  "publishedAt": "2026-11-01T08:00:00Z",
  "policies": [],
  "bindings": [],
  "rateLimits": [
    {
      "id": "login-per-ip",
      "action": "http:POST",
      "resource": "http:path:/auth/login",
      "key": "environment.ip",
      "permitsPerSecond": 0.1,
      "windowSeconds": 60,
      "strictFailure": true
    },
    {
      "id": "export-free-tier",
      "action": "http:GET",
      "resource": "http:path:/export/**",
      "condition": { "in": ["free", "scope.roles"] },
      "key": "subject.id",
      "permitsPerSecond": 0.2,
      "windowSeconds": 60
    }
  ]
}
```

规则按 DENY 语句的方式匹配被允许的请求：匹配任一动作模式、任一资源模式且条件成立。每个窗口允许 `permitsPerSecond × windowSeconds` 个请求，且至少允许一个。服务[路由映射](../integration/web.md#route-maps)里的路由不是 `http` 请求，`http:` 规则不会限制它：需要同时为该路由的动作编写规则（[按业务动作授权](../scenarios/route-maps.md#a-request-has-one-action)）。

匹配的规则按固定顺序执行：**平台文档**优先，其次是**应用文档**（当请求读取了该应用文档时：请求带有应用，且主体在请求空间中拥有角色，或租户文档将该应用的某个权限策略绑定给了 `Anyone` 或某个主体；见[角色权限](./role-permissions.md#app-documents)），最后是**租户文档**；同一文档内按书写顺序执行：

- 每条匹配的规则消耗一个许可。第一条桶已耗尽的规则返回 `429`；其后的规则不消耗许可，其前的规则保留已消耗的许可。
- 平台规则最先运行，在任何应用或租户规则消耗许可之前先框住请求。
- 规则相互叠加：应用或租户规则永远不会替换或放宽平台规则，即使 `id` 相同。只有请求匹配的每条规则都还有许可时，请求才能通过。

每匹配一条规则，就会顺序调用一次限流器（使用 Redis 限流器时每条一次网络往返）。一份文档最多包含 **64** 条规则；超过则无法编译（控制面返回 `422` 及 `COMPILE` 发现）。尽量减少单个请求匹配的规则数量；用一条带 `key` 的规则替代多条仅计数维度不同的规则。

## 键 {#keys}

`key` 指定[属性目录](./language.md#attributes)中用于选择桶的 `String` 或 `Ip` 属性（例如 `environment.ip`、`subject.id`、`scope.tenant`、`subject.attributes.plan` 或 `resource.var.orderId`）。`resource.var.<name>` 必须被该规则的每个资源模式捕获；匹配多个模式时，取书写顺序中第一个使规则条件成立的模式捕获到的值（[路径变量](./language.md#path-variables)）。

| `key` | 桶 |
|---|---|
| 省略 | 该规则匹配的所有请求共享一个桶（`global`）。 |
| 指定 | 每个值一个桶。属性值缺失的请求共享一个单独的桶。 |

桶名在传入任何限流器之前都会规范化：

- **格式良好的文本**（最多 256 个 UTF-16 码元）：`k:<value>`（以 UTF-8 写入）。
- **含落单 UTF-16 代理项**（例如令牌属性中的 JSON 转义 `"\uD800"`）：`e:<value>`，其中每个 `\` 双写、每个落单代理项转义为 `\uXXXX`，避免与含 `?` 的值撞桶。
- **去掉前缀后超过 256 个码元**：改为 `h:<sha256>`（共 66 个字符，对 `k:` 或 `e:` 形式做 SHA-256 十六进制哈希）。客户端控制键值（如请求头）时，只能影响桶的数量，不能拉长单个桶名。自定义 `RateLimiter` 收到的桶名始终是格式良好、最多 258 个字符的文本。

不同文档的规则永远不共享桶：规则的计数器 id 为 `platform/<id>`、`app:<appId>/<id>` 或 `tenant:<tenantId>/<id>`（[`CompiledRateLimit.counterId`](https://github.com/Ahoo-Wang/CoSec/blob/main/core/engine/src/main/kotlin/me/ahoo/cosec/engine/CompiledRateLimit.kt)）。由于规则 `id` 不能包含 `:` 或 `/`，租户无法消耗或重置平台或应用的配额。

按 `subject.id` 计数会让所有匿名调用方共享同一个桶；请用单独的规则按 `environment.ip` 限制匿名调用方。登录、刷新和登出路由均为匿名路由（刷新请求携带过期访问令牌，并校验签名与会话存储），starter 提供的路由本身没有内置限流器：请像[`clients` 示例](../integration/clients.md#what-your-application-serves)那样使用 `environment.ip` 规则保护它们。

若键或条件所需的[外部属性](./language.md#external-attributes-and-onmissing)无法获取，配置了 `onMissing: "nomatch"`（仅平台规则支持）时会跳过该规则；否则按[失败行为](#failure-behavior)由 `strictFailure` 决定。

## 计数与后端 {#counting-and-backends}

两种内置限流器采用相同的滑动窗口算法：`上一窗口计数 × 重叠比例 + 当前窗口计数`。估计值低于 `permitsPerSecond × windowSeconds` 时放行；被拒绝的请求不计入。桶窗口从不回退：`LocalRateLimiter` 在桶锁内读取时钟（系统时钟回拨时仍计入当前窗口，不会清空计数），`ReactiveRedisRateLimiter` 使用 Redis 时间。

| 限流器 | 何时使用 | 范围 |
|---|---|---|
| `ReactiveRedisRateLimiter` | classpath 中包含 `cosec-cocache` 且存在 `ReactiveStringRedisTemplate` bean | 集群级，由非阻塞 Lua 脚本原子检查并计数。每个桶对应一个 key：`<cosec.key-prefix>:rate-limiter:<rule>:<bucket>`，保存当前与上一窗口并在最后一次计数两个窗口后过期。脚本使用 Redis 时间且只访问单 key，兼容节点时钟偏差和 Redis Cluster。 |
| `LocalRateLimiter` | 其他情况，以及未显式传入限流器时的 `Pipeline.builder` 或测试工具包 `PipelineFixture` | 单 JVM 级（N 个实例时实际配额放大 N 倍）。桶在空闲满 1 小时且满该规则两个窗口后被清理。上限为总计 100,000 个桶、单规则 50,000 个、单文档 25,000 个（[见下文](#the-local-limiter-is-bounded)）。 |

**计数器是客户端可撑大的内存。** 默认情况下计数器与策略文档共用同一个必须关闭逐出（`noeviction`）的 Redis（[存储](../operations/storage.md#redis-requirements)）：每个桶值占一个 key，保留两个窗口。若规则的 `key` 取自客户端可控输入（尤其是请求头）且窗口过长，客户端即可撑满 Redis 并阻塞包括发布与吊销在内的全部写入。因此 `windowSeconds` 上限为一天（`86400`）。请选用客户端无法成倍制造的键（如主体 id、可信代理上报的 IP）并保持较短窗口。如需将计数器与文档 Redis 彻底隔离，请声明自定义的 `RateLimiter` bean 指向独立 Redis（[扩展](../architecture/extending.md#rate-limiters)），starter 将不再创建内置限流器。

### 本地限流器有上限 {#the-local-limiter-is-bounded}

`LocalRateLimiter` 最多保留 **100,000** 个桶（总计）、单条规则 **50,000** 个、单份文档（平台、应用或租户）**25,000** 个。它从不逐出活跃桶来腾空间，因为丢弃计数等于发放新许可。达到上限后，已有桶继续正常计数，新桶无法准入并按规则的 `strictFailure` 处理（[失败行为](#failure-behavior)）：

- 日志 `Rate limiter unavailable: rule [<id>] ...` 包含 `The local rate limiter holds its maximum of buckets (rule [<id>]: <n> of <max>, its document: <n> of <max>, all: <n> of <max>).`。
- 指标 `cosec.ratelimit.local.refused` 按文档类型统计被拒绝准入的新桶数（[可观测性](../operations/observability.md#metrics)）。
- 由于桶名上限为 258 个字符（[键](#keys)），单个桶最多占用约 1 KB（单文档份额约 25 MB，整个限流器约 100 MB）。

高基数规则只会填满自身规则与所属文档的份额（单个租户的规则最多占四分之一，不会影响其他文档准入新桶；需要四份此类文档才会填满整个限流器）。但按客户端可控值分桶的规则一旦占满份额就会失去限流作用，因此本地规则同样应选用客户端无法成倍制造的键。如需调整上限，可注册自定义 `LocalRateLimiter` bean：`LocalRateLimiter(maximumBuckets = ..., maximumBucketsPerRule = ..., maximumBucketsPerOwner = ...)`（单规则默认占总数一半，单文档默认占四分之一）。

任何自定义 `RateLimiter` bean 都会替换上述两种内置实现（[扩展](../architecture/extending.md#rate-limiters)）。每次限流器调用的超时为 `cosec.pipeline.timeout` 的 10 %（默认 `500ms`，见[配置](../operations/configuration.md#computed-not-configured)）；超时视为失败。

## 响应与响应头 {#responses-and-headers}

规则配额耗尽时返回 `429 Too Many Requests` 及 `too-many-requests` problem（[Web 集成](../integration/web.md)）。至少消耗了一个许可的放行请求携带剩余许可最少那条规则的响应头；`429` 携带耗尽规则的响应头：

| 响应头 | 值 |
|---|---|
| `RateLimit-Limit` | 该规则每个窗口的许可数，向上取整。 |
| `RateLimit-Remaining` | 当前窗口此刻还能放行的请求数，向上取整（不足 1 个的剩余许可仍可放行一次）。 |
| `RateLimit-Reset` | 距当前窗口结束的整秒数，向上取整，至少为 `1`。 |
| `Retry-After` | 仅在 `429` 中返回：与 `RateLimit-Reset` 相同。 |

未匹配任何规则、或匹配规则全部被跳过的请求不携带这些响应头。

## 失败行为 {#failure-behavior}

当限流器失败（Redis 不可达、Lua 脚本错误、[本地限流器已满](#the-local-limiter-is-bounded)）、超时、未配置，或分桶所需的外部属性无法获取时，由 `strictFailure` 决定行为：

| `strictFailure` | 效果 |
|---|---|
| `false`（默认） | 跳过该规则，继续执行后续规则。记录 `WARN` 日志。 |
| `true` | 返回 `503 Service Unavailable`（`unavailable` problem，无 `Retry-After`）。记录 `ERROR` 日志。 |

除外部属性缺失外，因其他任何原因无法读取桶时，即使 `strictFailure` 为 `false` 也会拒绝请求。失败日志每 10 秒最多记录一次。跳过宽松规则是[失败即拒绝](../guide/security-model.md)的文档化例外之一：防滥用规则（如登录）请开启 `strictFailure`，仅用于平滑流量的规则可保持关闭。

## 控制 API {#the-control-api}

[控制 API](./testing.md#the-control-plane) 运行在管道之后，因此可以在平台文档中用按 `scope.tenant` 分桶的规则保护计算密集路由（`cosec.control.http.base-path` + `/v1` 下的 `simulate`、`explain`、`analyze` 和 `changes`）：

```json
{
  "id": "control-per-tenant",
  "action": "http:POST",
  "resource": [
    "http:path:/cosec/control/v1/simulate",
    "http:path:/cosec/control/v1/explain",
    "http:path:/cosec/control/v1/analyze",
    "http:path:/cosec/control/v1/changes",
    "http:path:/cosec/control/v1/changes/*"
  ],
  "key": "scope.tenant",
  "permitsPerSecond": 0.5,
  "windowSeconds": 60
}
```

- 将规则写在平台文档中，租户规则永远无法放宽它。
- 计数发生在管道 Permit 之后、控制面授权之前：管道放行到这些路径的每个租户主体都会消耗该租户的桶（`(platform)` 主体消耗平台桶）。请在管道中仅允许持有控制角色的主体访问控制路径，避免其他调用方耗尽租户管理员的配额。
- 桶耗尽时在控制 API 执行任何工作前即返回 `429`。控制 API 只服务上述精确路径（末尾带 `/` 为 `404`，管道会以 `400` 拒绝空段 `//`）。
- 不要将 `/break-glass` 路由纳入此规则（单独限流或不限流），以免桶耗尽阻塞紧急吊销。注意 `changes/*` 仍涵盖已审批 break-glass 授予的 `:publish`、恢复卡住吊销的 `:publish` 以及 break-glass 变更的 `:abandon`——请为平台桶预留余量，或用 `"condition": {"not": {"eq": ["scope.tenant", "(platform)"]}}` 排除平台主体。
- `documents/{key}:apply` 和 `:rollback` 也会提议变更，可视需要加入规则。

CoSec 和 `cosec-migrate bootstrap` 均不会自动发布此规则，因为合理限额取决于部署规模。

## 发布规则 {#publishing-rules}

规则随所属文档一起校验与编译（[校验策略](./testing.md#validating-policies)）：`id` 无效或重复、规则数超过 64 条、`permitsPerSecond <= 0`、`windowSeconds` 超出 `1..86400`、窗口配额（`permitsPerSecond × windowSeconds`）超过 2⁶³、`key` 非 `String`/`Ip` 属性，或 `resource.var.*` 未被所有资源模式捕获，都会导致整份文档失败。

像其他条目一样通过控制面修改规则（[变更](./testing.md#changes)）：

- `putRateLimit`（`rateLimit`，可选 `ifMatch`）新增规则或原地替换同 id 规则；`removeRateLimit`（`id`，可选 `ifMatch`）删除规则。
- `POST /documents/{key}:apply` 从整份文档提议变更（`MERGE` 写入新增与改动规则；`REPLACE` 同时删除未列出的规则）。因为规则顺序决定哪条耗尽规则先响应，调整顺序会表现为删除后重新写入；`:rollback` 以相同方式恢复目标修订的规则。

每个操作都需要对 `doc/<document>/rateLimit/<id>` 拥有 `cosec:write`（例如 `doc/tenant/acme/rateLimit/export-per-user`）。租户修改自身规则（收紧或放宽）无需第二人审批，因为它们只在租户自身桶中计数，且不会削弱平台或应用规则。平台和应用文档的规则变更（含删除）与其他变更一样需要[审批](./testing.md#approval)。

由于影子窗口只比较授权决策，而限流规则从不改变决策，仅改动 `rateLimits` 的变更在影子窗口中不会显示任何差异。

**下一步：** 在错误进入生产环境之前发现它们，见[测试策略](./testing.md)。
