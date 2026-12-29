---
title: "安全模型"
description: "CoSec 何时放行请求、何时拒绝请求、何时拒绝作出决策。"
---

# 安全模型 {#security-model}

面向需要准确掌握请求放行条件的安全评审、架构师和策略作者。本页是 CoSec 决策规则的唯一出处：求值顺序、拒绝优先、默认拒绝、Indeterminate、平台边界、内置策略、break-glass、失败即拒绝及其例外，以及信任边界。

## 求值顺序 {#evaluation-order}

无论使用哪个适配器，每个请求都经过同一条 Pipeline。在引擎决策之前，Pipeline 会：

1. 对存在歧义的路径或 `CoSec-*` 参数直接以 `400` 拒绝（[Web 集成](../integration/web.md#the-request-path)）；
2. 认证凭证。无效、过期或已吊销的凭证不会中止请求，而是按匿名主体继续求值（[认证](../integration/authentication.md)）；
3. 解析成员关系并获取 A 阶段属性（如黑名单）；
4. 通过 `ScopeResolver` 解析作用域（租户、应用、空间及该空间中的角色）。作用域被拒绝即为 Deny（[信任边界](#trust-boundaries)）；
5. 读取快照视图：平台文档、作用域所在租户的文档，以及当作用域包含应用且主体在该空间持有任意角色、或租户文档将该应用的某个权限策略绑定给 `Anyone` 或主体时对应的应用文档。被黑名单拦截的请求只读取平台文档；
6. 获取候选语句所需的外部属性。

随后引擎（`Evaluator`）对**候选**（适用的策略）分两轮求值：

1. **DENY 轮。** 遍历每个候选的 DENY 语句。第一条命中的语句直接决定 **Deny**。
2. 若无 DENY 命中，只要有 DENY 失败（语句或守护它的策略条件抛出异常）或存在未解析的输入（[Indeterminate](#indeterminate)），决策即为 **Indeterminate**。
3. **ALLOW 轮。** 第一条命中的 ALLOW 语句决定 **Permit**。失败的 ALLOW 视为未命中。
4. 若无 ALLOW 命中，决策为**隐式拒绝**（不对应任何语句的 Deny）。
5. Permit 还必须通过租户的[平台边界](#platform-boundary)检查，边界只能将其转为 Deny 或 Indeterminate。
6. Permit 携带匹配的限流规则作为 Permit 之后的义务（[限流](../policies/rate-limiting.md)）。Deny 与 Indeterminate 不消耗任何许可。

```mermaid
flowchart TD
    REQ([请求及其作用域<br>与快照视图]) --> DP{有候选 DENY<br>命中?}
    DP -->|是| DENY([Deny])
    DP -->|否| ERR{有 DENY 失败，<br>或有输入未解析?}
    ERR -->|是| IND([Indeterminate])
    ERR -->|否| AP{有候选 ALLOW<br>命中?}
    AP -->|否，有 ALLOW 因<br>外部属性缺失被跳过| IND
    AP -->|否| IMP([Deny：隐式])
    AP -->|是| BD{在租户的<br>边界之内?}
    BD -->|是| PERMIT([Permit 及其义务])
    BD -->|否| DENY
    BD -->|边界失败| IND
```

Pipeline 将决策转换为响应：Permit 放行继续，Deny 返回 `401` 或 `403`，Indeterminate 一律返回 `503`（[响应与状态码](../integration/web.md#responses-and-status-codes)）。

### 候选 {#candidates}

适用策略按固定顺序遍历（`CandidateOrder`）：

1. 内置黑名单策略 `cosec:blacklist`（[内置策略](#built-in-policies)）；
2. 平台文档中的 `Anyone` 绑定（`"subject": "*"`），随后是租户文档中的；
3. 主体的附加策略（`policies` 成员关系声明，按声明顺序），随后是平台文档和租户文档中的主体绑定；
4. 应用文档中的角色绑定，随后是租户文档中的角色绑定，按主体在请求空间中持有的角色声明顺序；
5. 主体的 [break-glass](#break-glass) 绑定，排在最后。

绑定仅在其应用和空间与作用域精确匹配（`*` 匹配任意值）、角色绑定的租户限制（若有）匹配主体租户、且尚未过期时生效。匿名主体只匹配 `Anyone` 绑定。

对于带角色上限的凭证（设置了 `roles` 的 API key），附加策略与主体绑定只参与 DENY 轮：上限只收窄授予，从不解除限制（[API key](../integration/authentication.md#api-keys)）。`roles: []` 只保留 `Anyone` 授予并减去主体自身的 DENY。break-glass 仅适用于 CoSec 自己的 JWT。

候选顺序不会改变决策类型，只决定多条语句同时命中时报告哪一条。在同一份文档中，被多条绑定指向的策略每轮仅通过顺序中的第一条绑定求值一次；重复声明的附加策略也只求值一次。

### 策略条件 {#policy-conditions}

策略自身的 `condition` 在每个请求中最多求值一次，且仅在其下某条语句已匹配动作和资源后执行。条件不成立时，策略内所有语句（含 DENY）均不命中；条件抛异常时，经由它到达的 DENY 视为失败的 DENY（`Indeterminate`），ALLOW 视为未命中。必须始终生效的 DENY 应放在无条件的策略中。

### 有多个资源模式的语句 {#statements-with-several-resource-patterns}

包含多个资源模式的语句，语义与每个模式各写一条语句完全一致。当条件读取[路径变量](../policies/language.md#path-variables)且多个模式同时匹配时，按书写顺序依次用各模式的捕获值求值：任一成立即命中；若均不成立且任一次求值失败，则语句失败（DENY → `Indeterminate`，ALLOW → 未命中）。调整模式顺序不会改变决策。

## 拒绝优先 {#deny-first}

ALLOW 永远不会胜过命中的 DENY。所有候选的 DENY 语句都在任何 ALLOW 语句之前求值，不论来自哪个文档、绑定或附加策略。平台 ALLOW 不能覆盖租户 DENY，租户 ALLOW 不能覆盖平台 DENY，break-glass 也不能覆盖任何 DENY。

命中的 DENY 同样胜过所有本会导致 `Indeterminate` 的情况：失败语句、缺失策略、不可读文档或不可用的外部属性。

**原因。** 新增 DENY 只会收窄权限，新增 ALLOW 永远不会推翻既有 DENY，评审者无需推演候选顺序。

## 默认拒绝 {#default-deny}

无语句命中即为隐式拒绝。访问权限只来源于显式 ALLOW：新端点默认关闭，模式拼写错误也会失败即拒绝。省略 `resource` 不是拼写错误——不写 `resource` 的 ALLOW 会在所有服务的所有资源上授予该动作（[语句](../policies/language.md#statements)）。

隐式拒绝与显式拒绝返回完全一致的 HTTP 响应，避免泄露 DENY 是否存在；两者仅在审计与 [explain](../integration/checks.md#explaining-a-decision) 中有区别。

## Indeterminate {#indeterminate}

`Indeterminate` 表示因可能存在未被检查的 DENY 而无法决策。它绝不放行，且一律返回 `503`。在无 DENY 命中时，以下情形产生 `Indeterminate`：

- 某条 DENY 语句或其策略条件执行失败；
- 附加或绑定的策略不存在，或附加了非 `attachable` 策略；
- 同一策略 id 同时存在于租户文档与平台文档且内容不同（两者都不会静默覆盖）；
- 所需文档无法读取、编译失败或未加载（缺失的平台文档视为不可读，绝不视为空文档）；
- 黑名单不可读（[黑名单](#blacklist)）；
- 某条 ALLOW 因所需外部属性不可用而被跳过，且无其他 ALLOW 命中（[外部属性缺失](#missing-external-attributes)）；
- 边界语句失败，或租户指定的边界策略不存在（[平台边界](#platform-boundary)）。

Pipeline 自身的不可用阶段同样返回 `503`，见[失败即拒绝](#fail-closed)。

## 失败即拒绝 {#fail-closed}

无法决策时，CoSec 绝不放行。所有失败均在 `StatusMapping` 统一映射为响应，WebFlux、WebMvc 与 Gateway 应答完全一致。

| 异常情况 | 结果 |
|---|---|
| 路径或 `CoSec-*` 参数存在歧义 | `400`，发生在认证之前 |
| 凭证无效、过期或已吊销 | 按匿名主体求值：Permit 放行；Deny 返回 `401` 并说明原因 |
| 认证器失败或超出认证超时（`cosec.pipeline.timeout` 的 20 %）；API key 存储不可读 | `503` |
| 吊销存储报错 | `503`（见[已写明的例外](#the-two-documented-exceptions)） |
| 成员关系无法解析（无提供者、失败/超时，或令牌同时携带 provider 标记与角色声明） | `503`，绝不当作“无角色” |
| 快照源失败 | `503` |
| 已安装文档超过 `cosec.authorization.snapshot.fail-closed.max-lag` 未获 Redis 确认 | 仅 `cosec.authorization.snapshot.fail-closed.tenants` 中的租户返回 `503`；其他租户继续按已安装文档决策（[存储](../operations/storage.md#how-instances-read-documents)） |
| 文档、策略、语句、黑名单或边界不可读或求值失败 | 除非有 DENY 命中，否则为 `Indeterminate`（`503`） |
| 属性提供者失败或超时 | 仅其自身属性不可用（[外部属性缺失](#missing-external-attributes)） |
| Permit 时 `REQUIRED` 决策监听器失败或超时 | `503` |
| 整体求值超过 `cosec.pipeline.timeout` | `503` |
| 未建模的异常（缺陷） | `500` |
| 客户端断开连接 | 不写响应，不调用处理器 |

超时与默认值见[配置](../operations/configuration.md)；Redis 不可用时的行为见[Redis 不可用时](../operations/storage.md#when-redis-is-unavailable)。

**原因。** 依赖故障绝不能打开权限闸门。`503` 显而易见且会得到修复，而意外放行往往悄无声息。

### 两个已写明的例外 {#the-two-documented-exceptions}

有两项检查默认采用失败即放行，以免短暂的 Redis 故障在安全收益有限的情况下引发全面不可用：

- **校验请求令牌时的令牌吊销。** 吊销存储不可读时，读取器抛出 `RevocationUnavailableException`，请求校验阶段仍接受该令牌。令牌的签名与有效期仍会校验，因此暴露窗口受访问令牌有效期限制。此例外仅适用于请求校验：刷新令牌在无法读取吊销时必然失败（避免新签发令牌的存活期超过故障时间），控制面也会拒绝发布（`503`，[测试策略](../policies/testing.md#approval)）。其他吊销错误或无法解码的吊销记录一律返回 `503`（[登出与吊销](../integration/authentication.md#logout-and-revocation)）。设置 `cosec.authentication.revocation.fail-closed: true` 可关闭该例外，改为返回 `503`。CoSec 读取器给单次读取分配认证超时的 30 %（默认 `5s` Pipeline 超时下为 300 ms，`1s` 时为 60 ms）：超时设得越低越容易触发该例外。
- **未设置 `strictFailure` 的限流规则。** 规则无法计数时（限流器失败、超时或缺失）直接跳过；设置 `"strictFailure": true` 则返回 `503`。限流仅在 Permit 之后运行，跳过规则不会授予策略未允许的访问（[限流](../policies/rate-limiting.md)）。

与此并列的还有一项运行连续性行为：Redis 重载失败期间，实例继续使用已安装的快照文档决策；仅 `cosec.authorization.snapshot.fail-closed.tenants`（`*` 表示所有租户）中的租户在超过 `fail-closed.max-lag`（默认 30 分钟）后返回 `503`。此外只有一种主动声明的放宽：显式配置 `onMissing: nomatch` 的 DENY（见下）。除此之外不存在任何失败即放行。

### 外部属性缺失 {#missing-external-attributes}

当外部属性（`ext.<provider>.<name>`）无法获取时，由语句的 `onMissing` 决定行为：

- **`indeterminate`**（默认）：读取它的 DENY 视为失败（除非另有 DENY 命中，否则为 `Indeterminate`）。读取它的 ALLOW 被跳过；若无其他 ALLOW 命中，决策为 `Indeterminate`（`503`，可重试）而非隐式拒绝。
- **`nomatch`**：语句不命中。对 ALLOW 无害；对 DENY 则会在提供者故障期间暂时失效，因此带 `onMissing: nomatch` 的 DENY 仅在带有控制面确认（`onMissingConfirmed`）时才能编译。限流规则仅允许在平台文档中使用 `nomatch`。

单个提供者故障仅影响其自身属性，其余提供者的属性与 DENY 仍正常生效。引用未声明的 `ext.` 属性会导致编译失败（[策略语言](../policies/language.md)）。

## 内置策略 {#built-in-policies}

每份平台文档均内置以下策略，任何文档不得重定义：

| 策略 | 用途 |
|---|---|
| `cosec:blacklist` | 当 `environment.blocked` 为 true 时拒绝所有动作与资源。始终为 0 号候选，不可绑定。 |
| `cosec:root` | 允许所有动作与资源。仅可通过 [break-glass](#break-glass) 绑定，不可附加。 |
| `cosec:platform-admin`、`cosec:tenant-admin`、`cosec:tenant-viewer` | 控制面自身权限：针对 `doc/...` 与 `scope/...` 资源的 `cosec:*` 动作（[代码中的权限检查](../integration/checks.md#explaining-a-decision)）。 |

CoSec 不存在根主体：任何主体 id、租户或属性都无法绕过策略。紧急 root 访问必须是有时限、可审计的 `cosec:root` break-glass 绑定。

### 黑名单 {#blacklist}

starter 默认不注册黑名单提供者。注册一个 `BlacklistSource` Bean（starter 会将其包装为 `BlacklistAttributeProvider`），即可按主体（`<tenant>:<id>`）、客户端 IP 或设备（`CoSec-Device-Id`）拦截请求。被拦截请求只读平台文档并命中 `cosec:blacklist`，包括 break-glass 在内的任何规则都无法放行。

黑名单不可读时绝不当作“未拦截”：除非有 DENY 命中，决策为 `Indeterminate`（`503`）。

**为何排在最前。** 黑名单用于在事故发生时立刻封禁主体或 IP；由于拒绝优先，任何策略都无法解除封禁。

## break-glass {#break-glass}

break-glass 用于紧急场景，在有限时间内为指定主体授予一条平台策略：

- **仅限平台文档、`(platform)` 租户主体且必须过期。** 只能写在平台文档中、仅绑定 `(platform)` 租户的主体（适用于包括 `cosec:root` 在内的所有 break-glass 绑定），且必须设置 `expiresAt`。各实例依据自身时钟判断是否过期（时钟落后的实例仍会继续生效）；该绑定会一直留在文档中，直到被吊销。
- **双人创建。** 只能通过控制面创建：一人提议、另一人审批，时长受 `cosec.control.break-glass.max-duration` 限制，且两步均须经 `REQUIRED` 变更监听器记录。修订记录保存 `provenance.publishedBy` 与 `approvedBy`；数据面不校验出处名称，因为拥有存储写权限的人同样可以伪造。`cosec-migrate` 绝不写入 break-glass 绑定（其写入记录执行者为 `cosec-migrate`，不进入变更日志）。
- **排在最后且仅限 CoSec JWT。** 作为最后一个候选求值，只放行其他规则未放行的请求，所有 DENY 仍照常生效。仅对由 CoSec `JwtTokenVerifier` 校验的人类令牌生效——不适用于 API key、自定义 `TokenVerifier` 令牌或自定义认证器（凭证方式 `jwt` 保留给 CoSec 校验器，网关也仅为其转发 `jwt`）。
- **强制审计。** 经 break-glass 放行的每个请求必须先由至少一个 `REQUIRED` `DecisionListener` 记录，缺失或失败则返回 `503`。若 `AuthorizationChecker` 仅因 break-glass 获得放行，返回 `false`，因为代码内检查不产生审计事件（[代码中的权限检查](../integration/checks.md)）。

**信任根边界。** 持有 `cosec:approve`（及 `cosec:skip-shadow`）的平台管理员是控制面的信任根，发布自己的变更时可跳过授出分析与第二人审批——包括为自己绑定不过期的通配 ALLOW，而无需 break-glass 的时限与 `REQUIRED` 审计。若需强制双人复核，请开启 `cosec.control.approval.four-eyes`（[测试策略](../policies/testing.md#approval)），并在变更日志中监控宽泛的 ALLOW。

**人与工作负载。** 只有人的凭证可以成为信任根或审批变更。每个凭证必须声明 `PERSON` 或 `WORKLOAD`（`Identity.Credential.Kind`），方式名仅作为审计标签。API key、`service` 身份、无凭证主体、缺少 `cosec.kind`（或值非 `person`）的令牌，以及缺少 `auth.kind` 的转发身份，均视为工作负载。自定义认证器必须将机器客户端标记为 `WORKLOAD`（[认证器](../architecture/extending.md#authenticators)），且不要为其授予 `cosec:approve` 或 `cosec:platform-admin`。

**服务档无信任根。** 经控制面服务端口或进程内 `ControlService` 发起的调用仅携带自述身份（非网关认证），因此不享受信任根豁免：所有变更均须经过授出分析，越权项须由人在网关后的运维路由上审批。

## 平台边界 {#platform-boundary}

平台边界限定整个租户可获得的权限上限，无论租户文档自身授予了什么。平台文档定义边界策略（`"boundary": true`，仅含 ALLOW 语句）及默认边界（`boundaries.default`）；控制面可在租户文档中为其指定另一条边界（`boundary`）。`(platform)` 不受边界约束。

当租户配置了边界时，Permit 必须同时命中边界策略中的一条语句才能维持 Permit，否则转为 Deny（若边界语句失败或指定边界缺失，则转为 `Indeterminate`）。边界从不放行请求，被边界拒绝的请求也不消耗限流许可。

只有平台主体能修改租户边界，因此这是租户无法自行解除的硬限制。平台写入租户文档的 DENY 仅具劝告性质，因为租户管理员可以修改或删除自己文档中的条目；要对租户施加强制限制，应使用平台边界或平台文档。

## 信任边界 {#trust-boundaries}

决策的每项输入均来自已校验凭证、你的配置或客户端。

| 输入 | 来源 | 控制方 |
|---|---|---|
| 主体 id、属性、角色与附加策略 | 已校验令牌声明或 `MembershipProvider`。API key 仅提供主体、租户和 `apiKeyId`，角色始终来自提供者并按 key 上限收窄 | 凭证签发方与成员关系数据源 |
| 租户 | 凭证（`tenantId` 声明或 API key 租户）；缺失或匿名时为 `(0)` | 凭证签发方 |
| 应用 | 凭证（令牌 `aud` 或 API key `app`）；宿主配置了应用时必须与之匹配（网关路由元数据 `cosec-app-id`，否则 `cosec.authorization.scope.app-id`）；匿名请求使用宿主应用 | 凭证签发方与你的配置 |
| 空间 | `CoSec-Space-Id`，仅当主体在该空间持有角色时接受 | 客户端（限于凭证包含的空间） |
| 设备 | `CoSec-Device-Id` | 客户端 |
| 方法、路径、查询 | HTTP 请求；路由映射将方法与路径转为动作和资源 | 客户端（限于你的路由映射） |
| 客户端 IP | 连接对端、`X-Forwarded-For` 中不超过 `cosec.authorization.remote-ip.max-trusted-index` 跳的条目，或 Tomcat `RemoteIpValve`；只读取一次 | 客户端（限于可信代理之外） |
| 请求头、`Origin`、`Referer`（`http.*`） | HTTP 请求 | 客户端 |
| 请求属性（`request.attributes.*`） | 适配器（例如网关路由 id） | 你 |
| 外部属性（`ext.*`） | `AttributeProvider` Bean | 你 |
| gateway 模式服务的调用方（主体、租户、应用、空间、角色、声明） | `CoSec-Identity` 请求头 | 网关，以及任何能访问该服务的一方 |

`ScopeResolver` 按精确匹配（不 trim、不折叠大小写）检查作用域：

- **租户。** 始终取自凭证；客户端不更换凭证就无法切换租户。
- **应用。** 先于空间检查。配置了宿主应用的服务只接受声明该精确应用的凭证（否则 `APP_MISMATCH`）。未配置宿主应用时采用凭证的应用，未声明应用的凭证不读取应用文档。客户端从不声明应用。非法应用 id（空白、`*`、含 `:`、`/` 或控制字符、或超过 128 字符）一律拒绝。
- **空间。** 非默认空间要求主体至少持有一个该空间下的角色（否则 `SPACE_NOT_MEMBER`，绝不回退默认空间）。`*` 永远不是合法空间。匿名主体无角色，只能处于默认空间。

作用域被拒绝即为 Deny：匿名调用方返回 `401`，已认证调用方返回 `403`（`scope-rejected`）。

**应用是薄弱环节。** 角色隶属于空间而非应用。在未绑定应用的宿主上（未设置 `cosec.authorization.scope.app-id` 或路由 `cosec-app-id`），由凭证声明的应用决定加载哪份应用文档——发给应用 A 的令牌访问应用 B 的服务时会按 A 求值，而缺少 `aud` 的令牌会跳过所有应用文档的角色 DENY，同时仍能命中未限定应用的平台/租户 ALLOW。此外，`MembershipProvider`（以及所有 API key）按 `(tenant, principal)` 而非按应用返回角色（[应用](../integration/authentication.md#apps)）。防护措施：

- 在每个单应用服务上配置 `cosec.authorization.scope.app-id`；
- 在多应用网关上为每条路由设置元数据 `cosec-app-id`（[网关](../integration/web.md#gateway)），或确保各应用的路由映射与资源互不重叠，并为路径前缀添加平台 DENY（例如当 `{"not": {"eq": ["scope.app", "order"]}}` 时对 `http:path:/orders/**` 拒绝 `http:*`）。

**路由映射决定适用哪些语句。** 每个请求只有一个动作：命中路由映射时为类型化资源上的 `service:verb`，否则为 `http:path:<path>` 上的 `http:<METHOD>`。`http:` 语句与限流规则不会匹配已映射请求，`service:verb` 规则也不会匹配未映射请求。新增路由会将该路径移出 `http` 命名空间；无论是否映射都必须生效的路径限制，需要同时针对 `http:` 与业务动作各写一条（[按业务动作授权](../scenarios/route-maps.md)）。

**客户端 IP。** CoSec 只从单一可信来源读取一次客户端地址。未启用转发头策略时，`max-trusted-index`（默认 `1`）从 `X-Forwarded-For` 右侧数起指定可信代理跳数；直连客户端的宿主应设为 `0` 以防伪造。在 `web-server`（原 `native`）模式下（Spring Boot 在云平台上会自动开启），Tomcat 由 `RemoteIpValve` 解析地址，而 Reactor Netty 与 Jetty 仍按 `X-Forwarded-For` 解析。在 `framework` 模式下启动失败，因为 Spring 过滤器会采信客户端写入的条目（[代理后的客户端 IP](../integration/web.md#client-ip-behind-proxies)）。

**请求头属于客户端输入。** `http.header.<name>`、`http.origin` 与 `http.referer` 均由客户端控制：不要仅凭请求头放行，也不要把请求头 DENY 当作不可绕过的防护。若参与决策的文档读取了某个请求头，而该请求头在请求中出现多个不同值，Pipeline 会在求值前直接返回 `400`（无论语句效果如何），避免泄露 DENY 或被检查的头名（[请求头](../policies/language.md#headers)）。请求属性（`request.attributes.*`）由宿主设置。

**凭证头不可读取。** 条件与限流 `key` 均禁止读取 `authorization`、`proxy-authorization`、`cookie`、`set-cookie`、`x-api-key`、`cosec-identity` 以及自定义的 `cosec.pipeline.api-key-header`。引用这些头的文档无法编译，Pipeline 也不会为任何文档读取它们。

**网关后的服务。** `cosec.pipeline.mode=gateway` 模式的服务不持有密钥与文档，完全信任 `CoSec-Identity` 头，其安全性完全依赖网络隔离：

- 网关在每个请求上都会剥离客户端传入的 `CoSec-Identity`（不受自身配置影响），仅在已认证主体的 Permit 上注入该头，且只转发给 `lb://` 路由或声明 `cosec-identity: true` 的路由（[转发身份](../integration/web.md#forwarding-the-identity)）。enforce 模式的服务同样会在进入处理器前剥离客户端伪造的 `CoSec-Identity`。
- gateway 模式服务必须显式设置 `cosec.pipeline.identity.only-gateway-can-reach=true` 才能启动。网关会剥离方法覆盖头，CoSec 在检测到 hidden-method 过滤器时会拒绝启动；非 CoSec 后端也必须关闭表单或查询参数 `_method` 覆盖。
- `CoSec-Identity` 不带签名也不含受众：**网关与后端服务之间的网络就是信任边界**。必须通过 `NetworkPolicy`、私有网络或 mTLS 隔离（[网关后面的服务](../operations/deployment.md#services-behind-the-gateway)）。
- 内部网络中的重放窗口受 `cosec.pipeline.identity.max-age`（默认 `60s`）加 `cosec.authentication.revocation.skew` 以及凭证有效期约束（超时返回 `401` `token-expired`）。格式错误或重复出现的头返回 `400`（绝不当作匿名）；缺少该头按匿名处理。
- 后端仅看到网关转发的内容：当前作用域下的角色、无策略信息，以及 `cosec.gateway.identity.claims` 列出的声明。

## 匿名调用方能做什么 {#what-anonymous-callers-can-do}

未携带凭证或凭证被拒绝的请求，以默认租户 `(0)` 中的匿名主体 `(0)` 身份求值。匿名调用方：

- 仅匹配平台文档与租户 `(0)` 文档中的 `Anyone` 绑定；
- 无角色与附加策略，绝不匹配主体绑定、角色绑定或 break-glass 绑定（id 以 `(` 开头的主体绑定和将 `subject.id` 与 `(0)` 比较的条件均无法编译，请改用 `subject.authenticated`）；
- 只能使用默认空间（声明 `CoSec-Space-Id` 返回 `401`）；
- 被拒绝时一律返回 `401`（绝不返回 `403`）；凭证被拒时，problem 会指明原因（`token-invalid`、`token-expired` 或 `token-revoked`）。

由于租户 `(0)` 文档中的 `Anyone` 绑定会作用于未认证调用方，授出分析会将除信任根之外的任何此类授出升级为审批项（`ANONYMOUS`）。

## 租户隔离 {#tenant-isolation}

每个租户拥有独立文档。请求只读取平台文档和主体所属租户文档，绝不读取其他租户文档。租户文档只能引用自身策略与平台策略，租户管理员也只能修改自己租户的文档。

以下跨租户共享部分需要特别留意：

- **平台文档：** 其 `Anyone` 绑定作用于所有租户的全部主体（含匿名主体）。
- **应用文档：** 未限定 `tenant` 的角色绑定对所有持有该角色的租户生效；如需限定单一租户，请在绑定中指明 `tenant`。
- **平台租户 `(platform)`：** 仅其主体可通过 break-glass 绑定 `cosec:root` 或管理平台与应用文档。只应从用户无法影响的来源签发 `(platform)` 令牌。

## 条件中的角色 {#roles-in-conditions}

角色绑定严格校验请求空间。条件可通过三种属性读取角色，其中仅一种受空间约束：

| 属性 | 含义 |
|---|---|
| `scope.roles` | 主体在当前请求空间中持有的角色。 |
| `subject.roles` | 主体在**任意**空间中持有的裸角色 id。 |
| `subject.scopedRoles` | 令牌原始声明中的角色（`role`、`role@space`）。 |

在 DENY 中使用 `subject.roles`（例如 `{"in": ["suspended", "subject.roles"]}`），确保被停用主体无法通过切换空间规避拒绝。切勿将其用于 ALLOW——按空间授权应使用角色绑定或 `scope.roles`。

## 路径变量的作用域 {#path-variable-scope}

资源模式（`order/{orderId}`、`http:path:/orders/{id}`）捕获的变量仅能通过 `resource.var.<name>` 在当前语句的条件中读取，对其他语句和策略条件不可见。捕获值不会改写模式，包含 `/`（解码后的 `%2F`）的捕获值直接返回 `400`。

**原因。** 语句级作用域保证每条语句的语义独立于求值顺序。

## CoSec 不防护的范围 {#what-cosec-does-not-protect-against}

CoSec 仅控制请求能否到达处理器，它不会：

- 在未配置宿主应用时校验凭证应用与路径是否对应（[信任边界](#trust-boundaries)）；
- 在网络层隔离 gateway 模式服务（[信任边界](#trust-boundaries)）；
- 授权未被网关路由匹配的路径，如 actuator 端点（网关在应用端口暴露除 `health` 外的 actuator 端点时拒绝启动，[网关上的 actuator](../integration/web.md#actuator-on-a-gateway)）；
- 过滤处理器返回的数据行或字段（请使用领域查询和[代码中的权限检查](../integration/checks.md)）；
- 保护非 CoSec 签发的凭证（被盗令牌在过期或吊销前依然有效）；
- 拦截被错误策略放行的请求（发布前请先测试与影子验证，[测试策略](../policies/testing.md)）；
- 替代传输层安全（请在 TLS 之后运行并妥善保管 `cosec.jwt.secret`）。

## 输出中的名称 {#names-in-output}

不同输出（代码检查、控制面、审计事件、span、指标）面向各自读者使用不同的拼写：

| 概念 | 位置与拼写 |
|---|---|
| 语句效果 | 文档中为 `allow` 或 `deny`；正文中称 ALLOW 与 DENY。 |
| 决策结果 | 代码与场景 `expect` 中为 `Permit`、`Deny`、`Indeterminate`、`Rejected`、`InvalidRequest`；审计 `decision` 与 span `cosec.authorize.result` 中为 `PERMIT`、`EXPLICIT_DENY`、`IMPLICIT_DENY` 等；指标 `result` 使用小写形式（[可观测性](../operations/observability.md#what-decided-in-every-output)）。 |
| 决策语句 | 代码、场景、`simulate` 与 `explain` 中为 `by`（`policy`、从零开始的 `statement`、`name`）；审计中为 `authorization.source.policy` / `.statement`（`index`、`name`）；span 中为 `cosec.authorize.policy.id` / `.statement.index` / `.statement.name`。**在场景中请固定 `name`**，因为语句增删改序会改变序号。 |
| 生效方式 | `by` 中的 `via`：代码与场景中为 `{"binding": id, "document": …}`、`{"attached": policyId}`、`"builtin"` 或 `{"boundaryOf": tenant}`；控制面应答中为绑定 id 加 `document` 或 `attached:<policyId>`；审计中为 `binding` 与 `authorization.source.via`；span 中为 `cosec.binding.id`。失败的策略条件在 `MatcherFailed` 中记为 `guard`。 |
| 派生名称 | 简写权限 → `perm:<appId>/<id>`；角色条目 → `role:<roleId>@<app>:<permission>`（[角色](../policies/role-permissions.md#roles)）；黑名单 → `builtin`。 |
| 文档修订 | 文档中为 `revision`；`explain` 应答中为 `version`（`platform`、`app`、`tenant`，请求中用 `at` 传入）；审计中为 `snapshotVersion`；span `cosec.snapshot.version` 中为 `<platform>/<app>/<tenant>`（[解释决策](../integration/checks.md)）。 |
| 动作命名空间 | `service:verb` 中的 `service`；未映射路由属于 `http` 命名空间（`http:<METHOD>`，[路由映射](../policies/language.md#route-maps)）。 |

## 加固清单 {#hardening-checklist}

上线之前：

- **密钥与令牌：** 从密钥存储加载 `cosec.jwt.secret`，保持访问令牌短有效期，仅将密钥分发给受信任的签发进程（[每种拓扑的共同要求](../operations/topologies.md#what-every-topology-shares)），并仅从用户无法影响的来源签发 `(platform)` 令牌。
- **吊销：** 生产环境切勿保留 `RevocationReader.NONE`；校验其他服务令牌的资源服务器须使用签发方的 `cosec.key-prefix` 读取其 Redis（[资源服务器](../scenarios/resource-server.md)）。显式决策 `cosec.authentication.revocation.fail-closed`（`false` 将故障暴露窗口限于访问令牌有效期；`true` 在 Redis 故障期间返回 `503`，[已写明的例外](#the-two-documented-exceptions)）。
- **Redis 安全与持久性：** 启用 TLS 连接（`rediss://` / `spring.data.redis.ssl.enabled`），配置 `maxmemory-policy noeviction` 并从主节点读取，开启持久化、故障转移副本与演练过的备份；为控制面和数据面分配独立的 Redis ACL 用户，使数据面对文档与候选仅具只读权限（数据面凭证仍需写入影子报告与状态、吊销和刷新令牌族，并发布触发重载但不改变决策的失效消息；[存储](../operations/storage.md#who-may-write-which-keys)）。
- **快照时效：** 为不得按过期快照决策的租户配置 `cosec.authorization.snapshot.fail-closed.tenants` 与 `fail-closed.max-lag`（默认 30 分钟，[存储](../operations/storage.md#how-instances-read-documents)）。
- **应用与 IP 信任边界：** 在单应用服务设置 `cosec.authorization.scope.app-id`，在多应用网关路由设置 `cosec-app-id`，并按代理链配置 `cosec.authorization.remote-ip.max-trusted-index`（直连设为 `0`，或在 `web-server`（原 `native`）模式下由服务器配置代理链；[代理后的客户端 IP](../integration/web.md#client-ip-behind-proxies)）。
- **网关隔离：** 仅在指向自有服务的非 `lb://` 路由上设置 `cosec-identity: true`，将网关 actuator 移至管理端口，并通过 `NetworkPolicy`、私有网络或 mTLS 隔离 gateway 模式服务（[选择部署方式](../operations/topologies.md#a-gateway-with-services-behind-it)）。
- **策略与限流：** 必须始终生效的 DENY 写在无条件策略中，切勿依据客户端请求头放行，路径级平台 DENY 与限流同时覆盖 `http:` 和映射动作（[信任边界](#trust-boundaries)），关键防滥用限流设置 `"strictFailure": true`，并按租户限流控制 API（[限流](../policies/rate-limiting.md#the-control-api)）。
- **break-glass 与演示清理：** 在需要使用 break-glass 之前注册 `REQUIRED` `DecisionListener`，并移除快速开始的演示产物（`/token` 端点、对应 `public` 语句以及 `platformToken`；[上线前](./quick-start.md#before-you-deploy)）。

**下一步：** 代码如何兑现这些保证，见[架构概览](../architecture/overview.md)；要开始使用 CoSec，见[快速开始](./quick-start.md)。
