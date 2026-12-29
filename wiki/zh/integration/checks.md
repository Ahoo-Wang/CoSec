---
title: "代码中的权限检查"
description: "在自己的代码中向 CoSec 请求决策，落实对象级规则，并解释一个决策为什么是这个结果。"
---

# 代码中的权限检查 {#checks-in-code}

面向授权逻辑超出路由粒度的开发者：展示或隐藏界面按钮、对已加载对象执行对象级规则、解释决策结果，或在业务代码中自动化修改策略。

## 什么时候在代码中检查 {#when-to-check-in-code}

[Web 适配器](./web.md)在进入处理器前已完成请求授权。仅当需要适配器无法提供的信息时，才在代码中调用检查：

- **调用方下一步能做什么？** 界面据此决定显示哪些操作按钮，无需发起试探性请求。
- **已加载的对象是否满足规则？** 决策依赖处理器查询到的数据，如订单所有者或状态（[对象级规则](#object-level-rules)）。

切勿在处理器中重复当前请求本身的路由检查：适配器已完成强制执行、审计与限流。代码中的检查**仅对正在进行的请求有效**，需传入该请求的 `SecurityContext`；后台任务见[不是请求的工作](#work-that-is-not-the-request)。

## 检查一个权限 {#checking-a-permission}

starter 注册一个 `AuthorizationChecker` bean（`me.ahoo.cosec.runtime`），传入当前请求的 `SecurityContext`（[访问安全上下文](./web.md#accessing-the-security-context)；单元测试见[测试你的应用](../policies/testing.md#testing-your-application)）：

```kotlin
suspend fun check(security: SecurityContext, action: String, resource: String): Boolean
```

- `action`：`service:verb`（如 `order:cancel`）或未映射路由的 `http:<METHOD>`。检查不经过路由映射（[检查与已映射的路由](#a-check-and-a-mapped-route)）；不含 `:` 的字符串直接返回 `false`。
- `resource`：类型化资源 `type/id`（`order/42`）或以 `/` 开头的 `http` 路径（`/orders/42`）。路径规范化与长度上限与 HTTP 请求完全一致（[请求路径](./web.md#the-request-path)），非法路径返回 `false`。

处于 `cosec.pipeline.mode=gateway` 的下游服务不持有策略，也不装配 `AuthorizationChecker`（[网关之后的服务](./web.md#services-behind-the-gateway)）；此类场景应由网关决策或改用 `enforce` 模式。

适配器模块提供非挂起封装：

| 模块 | 函数 | 使用场景 |
|---|---|---|
| `cosec-webflux` | `AuthorizationChecker.checkMono(security, action, resource)`：`Mono<Boolean>` | WebFlux 与网关代码；在调用线程启动，挂起后不在客户端 I/O 线程继续。 |
| `cosec-webmvc` | `AuthorizationChecker.checkBlocking(security, action, resource)`：`Boolean` | Servlet 请求线程（在 Netty 事件循环等非阻塞线程上会抛异常）。 |

```kotlin
// WebFlux，返回 Mono
import me.ahoo.cosec.runtime.AuthorizationChecker
import me.ahoo.cosec.webflux.ServerWebExchanges.requireSecurityContext
import me.ahoo.cosec.webflux.checkMono

@RestController
class OrderActionsController(private val checker: AuthorizationChecker) {
    @GetMapping("/orders/{id}/actions")
    fun actions(@PathVariable id: String, exchange: ServerWebExchange): Mono<Map<String, Boolean>> {
        val security = exchange.requireSecurityContext()
        return Mono.zip(
            checker.checkMono(security, "order:cancel", "order/$id"),
            checker.checkMono(security, "order:delete", "order/$id"),
        ).map { mapOf("cancel" to it.t1, "delete" to it.t2) }
    }
}
```

```kotlin
// WebFlux，suspend 处理器：从 exchange 取上下文，直接调用挂起函数 check
import me.ahoo.cosec.runtime.AuthorizationChecker
import me.ahoo.cosec.webflux.ServerWebExchanges.requireSecurityContext

@RestController
class OrderActionsController(private val checker: AuthorizationChecker) {
    @GetMapping("/orders/{id}/actions")
    suspend fun actions(@PathVariable id: String, exchange: ServerWebExchange): Map<String, Boolean> {
        val security = exchange.requireSecurityContext()
        return mapOf(
            "cancel" to checker.check(security, "order:cancel", "order/$id"),
            "delete" to checker.check(security, "order:delete", "order/$id"),
        )
    }
}
```

```kotlin
// Spring MVC：注入 SecurityContext 参数，在请求线程调用 checkBlocking
import me.ahoo.cosec.api.context.SecurityContext
import me.ahoo.cosec.runtime.AuthorizationChecker
import me.ahoo.cosec.webmvc.checkBlocking

@RestController
class OrderActionsController(private val checker: AuthorizationChecker) {
    @GetMapping("/orders/{id}/actions")
    fun actions(@PathVariable id: String, security: SecurityContext): Map<String, Boolean> = mapOf(
        "cancel" to checker.checkBlocking(security, "order:cancel", "order/$id"),
        "delete" to checker.checkBlocking(security, "order:delete", "order/$id"),
    )
}
```

该端点本身也是普通路由，需在策略文档中放行。

### 检查背后的决策 {#the-decision-behind-a-check}

`decide` 返回底层的 `Decision`（`me.ahoo.cosec.model.decision`），`check` 等价于 `decide(...) is Decision.Permit`：

```kotlin
suspend fun decide(security: SecurityContext, action: String, resource: String): Decision
```

| 决策 | 含义 | `check` |
|---|---|---|
| `Permit(by)` | 有 `ALLOW` 命中且无 `DENY` 命中。`by` 给出 `policy`、`index`、`name` 及生效途径 `via`（`PLATFORM`/`APP`/`TENANT` 中的 `BindingRef.Bound(id, document)`，或 `BindingRef.Attached(policy)`）。 | `true` |
| `Deny(by)` | 命中 `DENY` 语句、触碰平台边界（`StatementRef.Boundary`）或默认拒绝（`null`）。非管道构造/已结束的上下文、不含 `:` 的动作或非法路径/资源同样返回 `Deny(null)`。 | `false` |
| `Indeterminate(cause)` | 无法得出决策：文档不可读（`SourceUnavailable`）、`DENY` 求值出错、检查异常（`CheckFailed(error)` 并记警告日志），或仅凭 break-glass 放行。 | `false` |

可在进程内用 `decide` 记录放行来源（如命中的绑定）。切勿将 `Decision` 或其原因写入 HTTP 响应（[响应与状态码](./web.md#responses-and-status-codes)）；出于同一原则，适配器不提供 `decide` 的 `Mono` 或阻塞重载。`Permit` 附带的限流义务不会在检查中执行。

### 检查与请求管道的关系 {#how-a-check-relates-to-the-request-pipeline}

检查与请求使用相同的引擎、文档和[求值顺序](../guide/security-model.md#evaluation-order)，复用请求已解析的主体、成员关系、作用域与环境（客户端 IP、设备）：

| 维度 | 经适配器的请求 | `AuthorizationChecker` |
|---|---|---|
| 动作与资源 | 由路由映射解析 | 直接传入，按请求规则校验（规范化 `http` 路径、`http:HEAD` 按 `http:GET`；含小写字母的 `http` 动词或非法路径拒绝） |
| 快照文档 | 为请求读取 | 每次检查重新读取 |
| 外部属性 | A 阶段每请求获取；B 阶段按计划获取 | 为检查的动作与资源重新获取（A 阶段提供者不带作用域） |
| 决策监听器（审计、指标、追踪） | 执行 | 不执行 |
| 限流 | 消耗许可（耗尽返回 `429`） | 不消耗、不受限 |
| 仅凭 break-glass 放行的 `Permit` | 经 `REQUIRED` 审计后放行 | `false`（检查不写审计） |
| Deny、Indeterminate、错误 | HTTP 状态码 | `false`（异常记警告日志） |
| 返回值 | HTTP 结果 | `Boolean`（仅 `Permit` 为 `true`）或 `Decision` |

检查失败即拒绝：非 CoSec 管道构建的 `SecurityContext` 一律返回 `false`。请求进行期间，检查不会重新认证、复查令牌过期/吊销或重新加载成员关系；请求一旦结束，对该上下文的所有检查立即返回 `false`。切勿缓存 `SecurityContext`——请在请求入口完成授权并将决策结果随任务传递。

### 检查与已映射的路由 {#a-check-and-a-mapped-route}

`AuthorizationChecker` 不应用路由映射：`check(security, "http:POST", "/orders/42/cancel")` 会按 `http:path:/orders/42/cancel` 上的 `http:POST` 求值，即便路由映射已将其映射为 `order/42` 上的 `order:cancel`（[路由映射](./web.md#route-maps)）。由于 `http:` 与 `service:verb` 命名空间完全隔离，检查已映射路由时务必传入其业务动作与类型化资源（`order/42` 上的 `order:cancel`）。

## 不是请求的工作 {#work-that-is-not-the-request}

消息消费者、定时任务、重试与异步作业没有活跃的 HTTP 请求：

- **在请求入口授权，随消息传递决策：** 在请求进行期间检查下游所需动作，仅在放行后入队，并将主体/租户 id 作为普通字段写入消息，绝不传递 `SecurityContext`。消费者依赖消息总线自身的完整性保障。
- **在非 HTTP 入口直接调用 `Pipeline.evaluate`：** 内部端口、WebSocket 握手或带令牌的消息应接入 `Pipeline.evaluate`（[适配器之外的管道](../architecture/extending.md#pipeline-outside-the-adapters)），避免手工验签。若确需手动校验，必须同时完成验签与吊销检查（[在管道之外验证令牌](./authentication.md#verifying-a-token-outside-the-pipeline)）。
- **系统自发起的工作**（定时任务、计时器、无调用方的内部作业）没有可供 CoSec 决策的请求主体，无管道上下文的检查返回 `false`。请在业务代码中显式决策，切勿因检查返回 `false` 而回退到全放行。（后台服务修改策略请使用下文的 `ControlCaller.service`。）

**检查的请求生命周期。** 检查绑定到所属请求，在适配器结束请求时失效：

- **进行中：** 请求存活期间（含流式/SSE 响应、异步 Servlet 分派、挂起协程）检查均正常求值，即使令牌在请求途中过期。
- **结束后：** 所有检查一律返回 `false`（`decide` 返回 `Deny(null)`）。WebFlux 与网关在响应完成或取消信号向下游传播之前结束上下文；Spring MVC 在 `REQUEST` 分派返回（或 `DeferredResult`/`StreamingResponseBody`/`suspend` 完成、失败、超时）时结束（`ASYNC` 分派仍有效，请求结束后的 `ERROR` 分派中所有检查均返回 `false`）。
- **自定义传输（`Pipeline.evaluate`）：** 响应结束时关闭返回的 `Outcome`（`AutoCloseable`）：同步响应用 `evaluate(facts).use { ... }`，流式或 WebSocket 场景在完成回调中调用 `outcome.close()`。
- **测试：** `cosec-testkit` 构造的上下文保持有效，直到调用 `PipelineFixture.end(context)`、`PermittedRequest.end(context)` 或关闭 `Outcome`。

## 对象级规则 {#object-level-rules}

当权限取决于已加载的记录（所有者、租户、状态）时，分两步落实：

1. **适配器：** 基于请求本身授权路由（如 `order/42` 上的 `order:cancel`）。
2. **处理器：** 加载对象后，针对把所需事实编码为路径段的合成类型化资源发起检查。

下面通过 `order-of/<owner>/<status>/<orderId>` 编码所有者与状态，让绑定给 `*` 的语句将 `{owner}` 和 `{status}` 捕获为 `resource.var.owner` 与 `resource.var.status`：

<<< @/examples/checks/documents/platform.json [documents/platform.json]

```kotlin
// Spring MVC；orderRepository 与 Order 为业务类型。WebFlux 请用 checkMono，或在 suspend 处理器中用 check。
import me.ahoo.cosec.api.context.SecurityContext
import me.ahoo.cosec.webmvc.checkBlocking
import org.springframework.http.HttpStatus
import org.springframework.web.server.ResponseStatusException

@PostMapping("/orders/{id}/cancel")
fun cancel(@PathVariable id: String, security: SecurityContext) {
    val order = orderRepository.findById(id)
    val allowed = checker.checkBlocking(security, "order:cancel", "order-of/${order.ownerId}/${order.status}/$id")
    if (!allowed) throw ResponseStatusException(HttpStatus.FORBIDDEN)
    // ... cancel the order
}
```

[`wiki/examples/checks`](https://github.com/Ahoo-Wang/CoSec/tree/main/wiki/examples/checks/scenarios) 会在每次构建时验证（[测试决策](../policies/testing.md#testing-decisions)）：

| 检查 | 调用方 | 决策 |
|---|---|---|
| `order-of/alice/pending/42` 上的 `order:cancel` | `alice` | Permit |
| `order-of/alice/pending/42` 上的 `order:cancel` | `bob` | Deny：`not-the-owner` |
| `order-of/alice/shipped/42` 上的 `order:cancel` | `alice` | Deny：`already-shipped` |

因 `order-of/...` 不与任何路由资源冲突，这两条 `DENY` 只影响该检查；检查同时也需要覆盖 `order-of/...` 的 `ALLOW`（`cancel-an-order`）。段捕获按 `/` 切分且不解码，切勿将可能含 `/` 的值拼入资源 id（[策略语言](../policies/language.md)）。跳过检查的处理器不受此规则保护。

## 解释一个决策 {#explaining-a-decision}

启用 `cosec-control` 与 `cosec-cocache` 后，`POST <base-path>/explain`（默认 `/cosec/control/v1/explain`，[控制面路由](./web.md#control-plane-routes)）使用与执行完全一致的作用域解析器、编译器与引擎，在完整追踪级别下基于已发布文档（最新版本或指定修订）求值，不消耗限流也不修改状态：

```bash
curl -X POST localhost:8080/cosec/control/v1/explain \
  -H "Authorization: Bearer $ADMIN_TOKEN" -H 'Content-Type: application/json' -d '{
  "request": {
    "tenant": "acme",
    "principal": "alice",
    "roles": ["clerk", "lead@team-a"],
    "policies": ["orders-readonly"],
    "app": "order",
    "space": "team-a",
    "action": "order:cancel",
    "resource": "order/42"
  }
}'
```

**输入（`request`，不读取任何凭证）：**

| 字段 | 含义 |
|---|---|
| `tenant` | 必填。主体所属租户。 |
| `principal` | 主体 id；省略为匿名主体。 |
| `roles`、`policies` | 成员关系声明（`role`、`role@space`，[角色与空间](./authentication.md#roles-and-spaces)）。 |
| `app`、`space` | 模拟的应用（在该应用宿主上）与 `CoSec-Space-Id`。 |
| `action` | 必填。`service:verb`。 |
| `resource` | 必填。`type/id` 或以 `/` 开头的 `http` 路径。 |
| `remoteIp` | 客户端 IP。 |
| `time` | ISO-8601 时间（默认当前时间）。 |

可选 `at`（`{"platform": 12, "app": 3, "tenant": 7}`）基于保留的历史修订求值（已清理的修订返回 `410`；未知字段返回 `400`）。

**输出：**

```json
{
  "version": { "platform": 12, "app": 3, "tenant": 7 },
  "decision": {
    "decision": "Deny",
    "by": { "policy": "no-cancel", "statement": 0, "name": "no-cancel", "via": "no-cancel", "document": "platform" },
    "trace": {
      "redacted": 1,
      "candidates": [
        { "effect": "DENY", "outcome": "MATCHED",
          "statement": { "policy": "no-cancel", "statement": 0, "name": "no-cancel", "via": "no-cancel", "document": "platform" } }
      ]
    }
  }
}
```

| 字段 | 含义 |
|---|---|
| `version` | 参与求值的文档修订号。 |
| `decision.decision` | `Permit`、`Deny`、`Indeterminate`，或作用域被拒时的 `Rejected`（附 `reason`，无追踪）。 |
| `decision.by` | 决定性语句：`policy`、`statement` 序号、`name`、`via`（绑定 id 或 `attached:<policy>`）及 `document`。默认拒绝或 `Indeterminate` 时省略。 |
| `decision.cause` | 仅 `Indeterminate` 时存在：失败类型（`MatcherFailed`、`MissingPolicies`、`AmbiguousPolicy`、`SourceUnavailable`、`DocumentInvalid`、`NotLoaded`、`BoundaryUnavailable`、`AttributeUnavailable`、`CheckFailed`、`MembershipUnavailable`、`RequiredListenerFailed` 或 `RateLimiterUnavailable`，绝不含异常消息）。 |
| `decision.reason` | 仅 `Rejected` 时存在：`APP_MISMATCH` 或 `SPACE_NOT_MEMBER`。 |
| `decision.redacted` | 决定性语句对调用方不可见时为 `true`。 |
| `trace.candidates` | 逐条求值记录，含效果、语句引用及结果（`MATCHED`、`ACTION_MISS`、`RESOURCE_MISS`、`CONDITION_MISS`、`GUARD_MISS`、`GUARD_ERROR`、`ERROR` 或 `NOT_EVALUATED`）。 |
| `trace.redacted` | 因无读权限被隐藏的候选语句数量。 |

**权限与脱敏：** 在 `cosec.control.app-id` 下按调用方授权。需对 `doc/tenant/<tenant>` 拥有 `cosec:explain`（租户主体只能解释本租户请求；内置 `cosec:tenant-viewer` 与 `cosec:tenant-admin` 授予本租户，`cosec:platform-admin` 授予所有租户，见[内置策略](../guide/security-model.md#built-in-policies)）。仅当调用方对定义该策略的文档拥有 `cosec:read` 时才展示对应语句（附加策略需同时具备租户与平台文档读权限）；隐藏条目计入 `redacted`，隐藏的决定性语句仅返回 `"redacted": true`。无权或不可用时返回不带细节的 `403` 或 `503`。

**局限：** 读取已发布的最新版本而非实例本地已安装修订（[存储](../operations/storage.md)）；不拉取外部属性（按缺失处理，见[缺失的外部属性](../guide/security-model.md#missing-external-attributes)）；不包含令牌属性、黑名单与限流。

**模拟暂存变更：** `POST <base-path>/simulate` 接受相同 `request` 与可选 `"candidate": "<change id>"`，返回当前决策（`enforced`）、变更后决策（`candidate`）及两者差异（需对租户文档与变更文档拥有 `cosec:simulate`）。暂存、影子窗口与 `/analyze` 见[策略测试](../policies/testing.md)。

## 在代码中修改策略 {#changing-policies-from-your-code}

需要自动化开通租户或同步角色的服务通过 `ControlService`（`cosec-control-sdk`；`@ExperimentalCoSecApi`）及类型化封装 `ControlClient(service)` 调用控制面。starter 只装配一个 `ControlService` bean（同时存在两种配置会启动失败）：

- **进程内：** 当前实例运行 `cosec-control` 时（自动引入 `cosec-control-sdk`）。
- **经 HTTP：** 配置 `cosec.control.service-url` 指向控制面宿主的服务端口（如 `http://control:8082/cosec/control/v1`）时，装配 `HttpControlService`（`cosec-control-http`，自动引入 `cosec-runtime`）。

**身份、传输与超时：**

- 每次调用均经控制 API 路由按 `ControlCaller` 所声明的主体授权，进程内与经 HTTP 的应答、审计记录和拒绝方式完全一致。经 HTTP 时每次调用向网络隔离的服务端口发送 `CoSec-Identity`；缺少凭证或已结束请求的调用方会在发出网络请求前被本地拒绝（`403`，每分钟最多记一次 `WARN`）——跨请求后台任务请改用 `ControlCaller.service`。
- 经 HTTP 时，非 `2xx` 状态抛出 `ControlRefusedException`（构造 `HttpControlService` 时拒绝自动跟随重定向的 `HttpClient`，防止无签名 `CoSec-Identity` 泄露）；响应体上限 20 MB（超出抛 `IOException`）；默认超时 30 秒（`HttpTimeoutException`——重试前先回读状态，超时遗留的暂存变更在一个耐心周期后会被接管）。
- 控制调用遵循协程取消（进程内用 `withTimeout`，经 HTTP 用 `HttpControlService` 的 `timeout`）。在 WebFlux 控制面宿主上，于文档头写入前取消会干净中止（变更保持 `READY`）；文档头一旦写入，发布即执行到底。（Servlet 宿主不向请求传播客户端断连。）
- 若服务端口启用双向 TLS，声明自定义 `ControlService` bean 传入自定义 `HttpClient`：

```kotlin
@Bean
fun controlService(sslContext: SSLContext): ControlService = HttpControlService(
    URI("https://control:8082/cosec/control/v1"),
    HttpClient.newBuilder().sslContext(sslContext).build(),
)
```

**调用方、可达范围与安全规则：**

- **`ControlCaller.of(securityContext)`** 以当前请求调用方行事（拒绝手工构造的上下文）。**`ControlCaller.service("iam", roles)`** 以 `(platform)` 中的服务主体执行后台操作（校验非空主体、非空角色、无孤立代理项）。每次调用仍由策略决策。
- **不绕过安全分析：** 经 `ControlService` 发起的所有变更（哪怕声明为平台管理员）都必须经过分析，绝不享有信任根豁免。纯删减操作与持有[角色类](../policies/testing.md#the-role-class)的角色投影可自动发布；其他变更（如目录）停在 `AWAITING_APPROVAL` 等待运维人员在运维路由审批。平台文档、审批、回滚与 break-glass 均不可通过 `ControlService` 访问（与 `cosec.control.http.service-port` 的路由集合一致）。
- **审计来源：** 进程内调用记录 `via.method: in-process`（[控制面变更日志](../operations/observability.md#control-plane-change-log)）；经 HTTP 的 `ControlCaller.service` 记录凭证方式 `service`（属于工作负载凭证，从不审批、非信任根）。

**类型化客户端（`ControlClient`）：** 读写 `DocumentContent`（`Policy`、`Binding`、`Role`、`Catalog`）、`ChangeRequest`/`ApplyRequest`、`Change`、`DocumentHead` 与 `Page`（条件与限流规则通过 `Condition.of`、`RateLimitRule.of` 保持 JSON）。封闭枚举（`ChangeState`、`Effect`、`ConflictKind` 等）保留未来版本新增的未知值；含未知字段的文档条目或 `schema != 2` 的文档会拒绝读取，避免回写丢字段。`ControlRefusedException.conflict` 指明 409 冲突类型。

**自动化写入（`proposeAndPublishWithoutShadow`）：** 基于最新 head 提议、跳过影子窗口（需同时具备 `cosec:skip-shadow` 与 `cosec:write`）并发布；遇到 head 变动自动重试，遇到槽位占用在耐心时间内等待。若同一作者的崩溃写入方留下未经审批且未开影子窗口的 `CHECKED`/`SHADOWING`/`READY` 变更超过一个耐心时间（`ControlRefusedException.heldBy`），则自动放弃并接管槽位（同一主体的各副本应配置相同耐心时间；已审批或已开启影子窗口的变更绝不抢占）。提议即被拒（如 `REFERENCES`）会立即放弃并返回 `ABANDONED` 及发现列表；超时放弃时会先撤回自身提议再抛异常。

<<< @/examples/control-sdk/kotlin/AuditorsProjection.kt [AuditorsProjection.kt]

使用 `check` 可执行无副作用试运行（返回与 `propose` 相同的状态、发现与升级，不落盘、不占槽位、不写事件，需具备提议权限）。完整角色投影案例见[外部事实源同步角色](../scenarios/external-source.md)。

直接通过 `ControlService` 收发原始 JSON：

<<< @/examples/control-sdk/kotlin/Onboarding.kt [Onboarding.kt]

<<< @/examples/control-sdk/changes/auditors.json [auditors.json]

需双人审批的变更停在 `AWAITING_APPROVAL`，请交由运维路由审批。如需以自定义主体调用网关后的另一服务，使用 `IdentityHeader.write(identity)`（`cosec-document`）编码 `CoSec-Identity`。

**下一步：** 每个属性及其默认值，见[配置](../operations/configuration.md)；要编写规则本身，见[策略语言](../policies/language.md)。
