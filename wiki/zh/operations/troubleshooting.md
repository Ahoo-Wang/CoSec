---
title: "故障排查"
description: "从症状出发，找出请求为什么被拒绝、被放行、被拒之门外或失败，以及实例为什么启动不了。"
---

# 故障排查 {#troubleshooting}

面向需要排查意外决策、启动失败或控制面错误的开发者和运维人员。请从症状入手；每节给出日志特征、原因与修复方式，并链接到权威页面查看完整细节。引用的消息与 CoSec 实际日志或返回值完全一致，`<...>` 表示动态填入的值。每个 problem 响应体的 `type` 均为 `https://cosec.ahoo.me/problems/<slug>`，下文按 slug 逐一列出。

## 找出是谁做的决定 {#find-out-what-decided}

响应体只暴露客户端可据此行动的信息。排查细节请查看审计事件与 `explain`：

1. 获取响应头 `CoSec-Request-Id`（同时也是所有 problem 响应体中的 `requestId`）。
2. 在 `me.ahoo.cosec.audit` 日志中查找对应审计事件（拒绝、`429`、`503` 与 `500` 以 `WARN`/`ERROR` 输出）：查看 `authorization.reasonCode`、`authorization.reason`、`authorization.source`、`binding` 及 `snapshotVersion`（[审计事件](./observability.md#audit-events)）。
3. 通过控制面 `explain` 接口查看决策检查过的每一条语句（[解释一个决策](../integration/checks.md)）。启用 `cosec-opentelemetry` 时，做出决定的语句也会记录在 `cosec.authorize` span 上（[追踪](./observability.md#tracing)）。

## 按状态码 {#by-status-code}

| 状态码 | Problem `code` | 去往 |
|---|---|---|
| `400` | `INVALID_REQUEST` | [`invalid-request`](#invalid-request) |
| `401` | `UNAUTHORIZED` | [`unauthorized`](#unauthorized) |
| `401` | `TOKEN_INVALID`、`TOKEN_EXPIRED`、`TOKEN_REVOKED` | [`token-invalid`](#token-invalid)、[`token-expired`](#token-expired)、[`token-revoked`](#token-revoked) |
| `403` | `FORBIDDEN` | [`forbidden`](#forbidden) |
| `403` | `SCOPE_REJECTED` | [`scope-rejected`](#scope-rejected) |
| `429` | `TOO_MANY_REQUESTS` | [`too-many-requests`](#too-many-requests) |
| `503` | `UNAVAILABLE` | [`unavailable`](#unavailable) |
| `500` | `INTERNAL_ERROR` | [`internal-error`](#internal-error) |

响应体中不含 `https://cosec.ahoo.me/problems/` 前缀 `type` 的 `5xx` 并非来自 CoSec（[网关自身错误](#a-permitted-request-answers-500-with-the-gateways-own-error-body)）。显式拒绝与隐式拒绝的 HTTP 响应相同，需通过审计事件区分。状态码映射规则见[Web 集成](../integration/web.md)；控制面状态码见[控制面错误](#control-plane-errors)。

### `invalid-request` {#invalid-request}

请求无法无歧义地读取，在认证之前即被拒绝（审计事件 `kind: BAD_REQUEST`）：

- **路径存在歧义：** 包含 `.` 或 `..` 段、格式错误的百分号转义、中间空段（`//`）、编码后的分隔符（`%2F`）或反斜杠（`\`、`%5C`）。末尾的 `/` 允许通过。
- **路径含编码 `;` 或控制字符：** 包含 `%3B`、原始控制字符或 `%00`–`%1F` / `%7F`。请在审计或访问日志的 `request.path` 中核对这些序列。将值移至查询参数/请求体，或对 `%` 二次编码（`%253B`）。末尾的 `.`、空格和 `%25` 允许通过。
- **作用域/设备头冲突：** `CoSec-Space-Id` 或 `CoSec-Device-Id` 出现多个不同值（含空白与非空白并存）。
- **路由映射捕获值**改变了资源 id 的分段结构。
- **策略读取的请求头冲突：** 决策文档的条件、边界或限流规则读取的某个请求头以不同值多次出现（在解析文档后检查，无论语句效果或是否匹配）。常见于多层代理分别追加 `X-Forwarded-For`：让代理合并为单行，或改读 `environment.ip`。
- **gateway 模式：** `CoSec-Identity` 请求头无法读取（[网关之后的服务拒绝请求](#a-service-behind-the-gateway-refuses-requests)）。

请修正客户端（[Web 集成](../integration/web.md)）。控制 API 的 `400` 会在 `detail` 中写明原因（[控制面错误](#control-plane-errors)）。

### `unauthorized` {#unauthorized}

调用方为匿名主体且请求被拒绝（含匿名调用方的作用域被拒）。

1. **检查凭证位置：** `Authorization` 请求头、`authorization` 查询参数（`cosec.pipeline.allow-query-token=true`）、`authorization` Cookie（`cosec.pipeline.allow-cookie-token=true`），或 [`cosec.pipeline.api-key-header`](./configuration.md#pipeline)（需 `cosec.api-key.enabled=true`）。
2. **确认访问意图：** 若本应允许匿名访问，请绑定允许匿名主体的语句；否则携带有效凭证。

### `token-invalid` {#token-invalid}

令牌或 API key 被拒绝，按匿名主体求值后请求被拒。（若有语句允许匿名主体，被拒凭证的请求会以匿名身份放行。）

- **密钥/算法不匹配或 JWT 关闭：** 签发方与校验方必须共用 [`cosec.jwt.secret` 与 `cosec.jwt.algorithm`](./configuration.md#jwt)；`cosec.jwt.enabled=false` 会拒绝所有令牌。
- **声明格式不合法：** `tenantId` 为空或非字符串；`roles`/`policies` 非字符串数组；`attributes` 非对象或包含保留键 `apiKeyId`（[认证](../integration/authentication.md#tokens)）。
- **id 含落单 UTF-16 代理项：** `sub`、`tenantId`、`jti`、`roles` 或 `policies` 含有落单代理项（如 `"beta\uD800"`）。CoSec 签发方会拒绝签发（`Principal [alice\uD800] holds an unpaired UTF-16 surrogate ...`）。请修正签发方或用户存储。
- **空白主体：** `sub` 仅含空白字符。CoSec 签发方记录 `A token has a subject that is not blank (IDN-38).`。id 不会被裁剪（`" alice "` 与 `alice` 不同）。
- **租户或应用 id 含 `/`：** `tenantId` 或 `aud` 含 `/`（如 `acme/west`），而租户与应用 id 必须是单个路径段（[升级](./upgrading.md#tenant-and-app-ids-hold-no-slash)）。
- **整秒边界偶发失败：** 日志输出 `Token refused as not valid yet: The token's iat is later than this instance's clock`（`subject.rejected` 为 `TOKEN_NOT_YET_VALID`）。签发方时钟比本实例快出超过 [`cosec.authentication.revocation.skew`](./configuration.md#authentication)（5 秒）。请用 NTP 同步时钟，仅在已知有界偏差时调大余量。
- **委托令牌：** 令牌携带 `act` 声明（`reasonCode: DELEGATION_UNSUPPORTED`）。请改用主体自身令牌（[认证](../integration/authentication.md#tokens)）。
- **API key：** SHA-256 哈希未存储、已禁用或已过期（[API key](../integration/authentication.md#api-keys)）。携带 API key 的请求会忽略承载令牌。
- **主体未知或已停用：** `MembershipProvider` 对 API key 或 `cosec.membership: provider` 令牌返回 `Unknown` 或 `active = false`（`subject.rejected` 为 `API_KEY_INVALID` 或 `TOKEN_INVALID`，`subject.refused` 指明主体与凭证）。请确保主体存在且已启用，必要时对 `CoCacheMembershipProvider` 调用 `invalidate`。（已知活跃主体但无角色会返回 `forbidden`，而非 `token-invalid`。）
- **网关之后：** `CoSec-Identity` 版本不支持、缺少 `auth.exp` 或签发时间在未来（[网关之后的服务拒绝请求](#a-service-behind-the-gateway-refuses-requests)）。

### `token-expired` {#token-expired}

访问令牌已过期：请刷新令牌（[认证](../integration/authentication.md)），或核对时钟与 [`cosec.jwt.token-validity.access`](./configuration.md#jwt)。网关之后转发的身份超出 `max-age` 也会触发此错误（[网关之后的服务拒绝请求](#a-service-behind-the-gateway-refuses-requests)）。

刷新接口返回 `token-expired` 说明会话总有效期已到（[`cosec.jwt.session.lifetime`](./configuration.md#jwt)，默认 30 天），需重新登录。

**每次刷新都返回 `401 token-expired`（或 `unauthorized`）导致客户端退出：** 没有策略允许匿名 `POST` 访问刷新路由（过期令牌会被当作匿名主体）。请查找 `WARN` `cosec.authentication.login.refresh.path=<path>: no statement permits an anonymous POST of it`（或 `a DENY statement matches` / `the tenant's platform boundary does not cover it`）及 `cosecLoginRoutes` 健康详情中的 `denied since`。请为所有人放行刷新与登出路径的 `http:POST`（[应用提供的接口](../integration/clients.md#what-your-application-serves)）。

### `token-revoked` {#token-revoked}

令牌已因登出或主体吊销而失效（包括主体吊销后 [`cosec.authentication.revocation.skew`](./configuration.md#authentication) 5 秒内签发的令牌），请重新登录。刷新返回 `token-revoked` 也表示会话因登出或超出 `cosec.jwt.session.rotation-leeway`（30 秒）的旧令牌对重放而终结：请检查是否存在多客户端共享会话或超时重试。

若登出后令牌在另一实例上短暂仍可用，是因为本地“未吊销”缓存为 30 秒（限定失效消息丢失时的窗口）；Redis 故障期间吊销校验会放行令牌（[Redis 不可用时](./storage.md#when-redis-is-unavailable)）。

### `forbidden` {#forbidden}

调用方已认证但被拒绝。查看审计事件 `reasonCode`（`EXPLICIT_DENY`、`IMPLICIT_DENY` 或 `BOUNDARY`）并使用 `explain`（[找出是谁做的决定](#find-out-what-decided)）：

- **`EXPLICIT_DENY`：** `DENY` 优先于一切允许（[安全模型](../guide/security-model.md)）。注意：绑定或附加到主体的 `DENY` 同样约束该主体的所有 API key，不受 key 权限上限影响（[API key](../integration/authentication.md#api-keys)）。
- **`IMPLICIT_DENY`：** 检查动作与资源（有路由映射时以映射后的动作为准）、条件及绑定作用域（[策略语言](../policies/language.md)、[角色权限](../policies/role-permissions.md)）。成员关系变更在换发新令牌或成员关系缓存刷新后生效。
- **`BOUNDARY`：** 匹配了允许，但租户的平台边界未覆盖该请求。

### `scope-rejected` {#scope-rejected}

无法授予请求声明的作用域：

- 凭证声明的应用（`aud`）与宿主应用（网关路由元数据 `cosec-app-id`，或 [`cosec.authorization.scope.app-id`](./configuration.md#authorization)）不一致、在要求应用时缺失，或不是合法应用 id（空白、`*`、含 `:`、`/`、控制字符或超 128 字符；[应用](../integration/authentication.md#apps)）。
- `CoSec-Space-Id` 指定的空间中主体没有任何角色。

请发送宿主对应的应用（或在无应用限定时不传）以及主体所属的空间（[信任边界](../guide/security-model.md#trust-boundaries)）。

### `too-many-requests` {#too-many-requests}

放行后耗尽了某条限流规则的许可（参见 `RateLimit-*` 与 `Retry-After` 头，审计 `reasonCode: TOO_MANY_REQUESTS`；[限流](../policies/rate-limiting.md)）。

- **无关调用方共享限额：** 规则的桶 `key` 对它们求得相同值。
- **实际限额为配置值的 N 倍：** 缺少 `ReactiveStringRedisTemplate` Bean 时，`LocalRateLimiter` 按单实例计数（[限流配置](./configuration.md#rate-limiting)）。
- **规则从未触发：** 被拒请求不消耗许可；限流器故障时会跳过非严格规则（`WARN` `Rate limiter unavailable: rule [<id>] is skipped.`）。

### `unavailable` {#unavailable}

无法得出决策，CoSec 失败即拒绝（`decision: INDETERMINATE`；`503` 从不带 `Retry-After`）。按 `authorization.reason` / 指标 `cause` 排查：

| `reason` / 指标 `cause` | 原因 | 修复 |
|---|---|---|
| `INDETERMINATE: SourceUnavailable` / `source_unavailable`（全部请求） | 尚未发布平台文档（`cosec-migrate bootstrap` 只写平台租户文档）或 Redis 丢失了它。就绪状态在首次安装后锁存，后续丢失会返回 `503` 且 `cosecSnapshot` 变为 `DOWN`（[实例未就绪](#instance-is-not-ready)）。 | 用 `cosec-migrate publish` 发布平台文档（[最初的文档](./storage.md#the-first-documents)）。 |
| `INDETERMINATE: SourceUnavailable` / `source_unavailable`（部分租户） | 租户在 [`cosec.authorization.snapshot.fail-closed.tenants`](./configuration.md#snapshot) 中且滞后超过 `fail-closed.max-lag`（`Snapshot lag [<lag>] exceeds the fail-closed bound [<max>] of tenant [<tenant>].`）。 | 恢复 Redis；见[决策使用了旧的修订](#decisions-use-an-old-revision)。 |
| `INDETERMINATE: SourceUnavailable` / `source_unavailable`（一般情况） | 冷加载超时或失败、数据无法解码，或曾见过的文档消失（`Loading snapshot document [<doc>] failed.`、`Snapshot document [<doc>] disappeared from the store; failing closed.`）。 | 恢复 Redis 或发布可读修订（[Redis 不可用时](./storage.md#when-redis-is-unavailable)）。 |
| `INDETERMINATE: DocumentInvalid` / `document_invalid` | 已存储文档在本实例上无法编译（如滚动升级期间由更新版本写入、绕过控制面写入，或平台 `limits`/`attributes` 变化导致不兼容）。以 `ERROR` 记录一次：`Snapshot document [<doc>] revision <n> does not compile against the limits and attributes of platform revision <p>; every request that needs it fails closed (503) until a revision that compiles is published.`（恢复时 `INFO`：`... compiles; it is decided with again.`），并列在 `cosecSnapshot` 的 `invalid` / `invalidFirst` 中。 | 完成滚动升级，或通过控制面发布可编译的修订。 |
| `cosec-migrate publish` 报 `Refused: [<p>:meta:cocache8] marks a CoCache 6 to 8 upgrade...` | Redis 中残留旧的迁移标记键 `<p>:meta:cocache8`。 | 确认列出的文档均已发布后删除该标记键。 |
| `INDETERMINATE: MissingPolicies`、`AmbiguousPolicy` / `missing_policies` | 绑定或附加策略指向未定义的策略，或平台与租户定义了同名策略 id。 | 通过控制面修正文档。 |
| `INDETERMINATE: MembershipUnavailable` / `membership` | `MembershipProvider` 失败或超过 `cosec.pipeline.timeout` 的 10 %（`The membership loader did not answer within ...`），或返回了含落单 UTF-16 代理项的 id（`The membership provider answered an id with an unpaired UTF-16 surrogate for principal [<id>].`）。 | 修复提供者/存储，或清除非法代理项字符。 |
| `INDETERMINATE: AttributeUnavailable` / `attribute` | 外部属性提供者失败或超过 `cosec.pipeline.timeout` 的 6 %（`WARN` `<provider> failed to fetch [...]`，每提供者最多每 10 秒一次）。若仅 IPv6 客户端在 `ext.ip2region.*` 上失败，启动日志会有 `ip2region databases: [IPv4]. The IPv6 addresses are unavailable: ...`。 | 修复提供者、调大 `AttributeProvider.timeout` / `cosec.pipeline.timeout`，或通过 [`cosec.ip2region.ipv6-location`](./configuration.md#feature-switches) 加载 IPv6 库（或按需设 `onMissing: nomatch`）。 |
| `INDETERMINATE: MatcherFailed` / `matcher` | `DENY` 语句（或其策略）的条件求值失败。（失败的 `ALLOW` 仅视为不匹配；冲突的策略读取请求头会提前返回 `400` [`invalid-request`](#invalid-request)。） | 修正出错的条件。 |
| `INDETERMINATE: BoundaryUnavailable` / `boundary` | 放行后求值租户边界语句失败（如外部属性提供者故障）。 | 修复边界或属性提供者。 |
| `INDETERMINATE: RateLimiterUnavailable` / `rate_limiter` | 严格规则无法计数（`ERROR` `Rate limiter unavailable: rule [<id>] refuses the request.`），或 `LocalRateLimiter` 达到桶上限（`The local rate limiter holds its maximum of buckets (rule [<id>]: <n> of <max>, all: <n> of <max>).`）。 | 恢复 Redis、取消 `strictFailure`，或收敛本地限流键 / 改用 Redis 限流（[本地限流器有上限](../policies/rate-limiting.md#the-local-limiter-is-bounded)）。 |
| `INDETERMINATE: RequiredListenerFailed` / `required_listener` | `REQUIRED` 决策监听器在放行时失败/超时（`REQUIRED decision listener [<name>] failed on request [<id>].`），或 break-glass 放行时未注册 `REQUIRED` 监听器（`Request [<id>] permitted through break-glass, but no REQUIRED listener is registered.`）。 | 修复监听器后端，或先注册 `REQUIRED` 监听器（[决策监听器](./observability.md#decision-listeners)）。 |
| `AUTHENTICATOR_UNAVAILABLE` / `authenticator` | 认证器失败或超过 `cosec.pipeline.timeout` 的 20 %（如 Redis API key 存储不可达）。也可能由以下原因触发：更新版本签发方在 JWS `crit` 中标记了本版本不理解的头参数（`TokenNotUnderstoodException`，`The <route> route was given a token whose crit header names what this version does not understand`）；自定义认证器占用了保留方式 `jwt`（`The authentication method [jwt] is CoSec's own token's ...`）；主体或 API key 含落单代理项或空白 id（`Principal [<id>] of tenant [<tenant>] holds an id with an unpaired UTF-16 surrogate ...`、`A principal id is not blank.`、`API key [<id>] has a blank principal.`）；或不支持的 API key 格式（`API key format [null] is not 3.`）。 | 恢复存储；升级读方以支持新 `crit`；改用自定义认证方式名；修正非法 id；转换 7.x API key（[升级](./upgrading.md#api-keys-narrow-and-memberships-decide)）或对其他格式重新签发。 |
| `DEADLINE_EXCEEDED` / `deadline` | 整条管道耗时超过 [`cosec.pipeline.timeout`](./configuration.md#pipeline)。 | 通过追踪定位耗时阶段。 |

只要匹配到 `DENY`，即使其他文档不可用，请求仍返回 `401`/`403`。

### `internal-error` {#internal-error}

未建模异常（CoSec 或扩展中的缺陷）。以 `ERROR` 记录 `Request [<requestId>] failed with an unmodelled exception.` 及堆栈（响应体绝不泄露异常信息）。

网关特有的 `500` 原因：

- **身份无法转发**（`Request [<requestId>]: the identity cannot be forwarded.`）：
  - `The credential of [<subject>] never expires: a service could not bound the identity.`：为 API key 加上 `expires-at`（或为令牌加上 `exp`），或将路由元数据设为 `cosec-identity: false`。
  - `The identity of [<subject>] is <n> bytes encoded, over the limit of <max>: ...`、`Claim [<name>] is <n> characters, over 1024.` 或 `Claim [<name>] is a <type>, not a string, number or boolean.`：精简角色或 [`cosec.gateway.identity.claims`](./configuration.md#gateway-identity)，或同时调大网关与下游服务的 `max-size`。
- **路由 `cosec-app-id` 元数据非法：** `The cosec-app-id of route [<routeId>] cannot be an app id: ...` 或 `The cosec-app-id of route [<routeId>] is a <type>, not a string: ...`。将其修正为带引号的合法应用 id 字符串（[网关](../integration/web.md#gateway)）。

## 已放行的请求以网关自己的错误体返回 500 {#a-permitted-request-answers-500-with-the-gateways-own-error-body}

CoSec 已放行请求，但网关连接上游目标失败。响应是 Spring Boot 默认错误 JSON（不含 `https://cosec.ahoo.me/problems/` 下的 `type`），`AbstractErrorWebExceptionHandler` 记录如 `500 Server Error for HTTP GET "<path>"` 与 `java.net.UnknownHostException: Failed to resolve '<host>'`。请修复路由 `uri` 或 DNS/Service 目标，而非 CoSec 策略。

若日志为 `IllegalStateException: Not sent: since CoSec permitted this request`，说明 `Retry` 过滤器重发了已被另一条路由接管的请求——请将 `Retry` 配置在目标路由上（[转发身份](../integration/web.md#forwarding-the-identity)）。

## 请求被意外放行 {#request-allowed-unexpectedly}

1. 在审计事件或 `explain` 结果中查看 `source.policy`、`binding` 与 `breakGlass`。
2. **过宽的允许：** 收窄 `*`/`**` 动作、资源或 `*` 授予对象，或补充条件/`DENY`。
3. **未匹配的拒绝：** 通过 `explain` 确认动作、资源或条件哪一项未命中。
4. **break-glass：** `breakGlass: true` 且 `source.policy: cosec:root`——不再需要时通过控制面吊销。
5. **旧修订：** 对比 `snapshotVersion` 与已发布头修订（[决策使用了旧的修订](#decisions-use-an-old-revision)）。
6. **已映射路由：** 平台 `http:*` 拒绝或限流不会匹配已被路由映射接管的路径。检查 `WARN` `[<doc>] revision <n>: <count> mapped route(s) escape its http: statements …`，并为映射后的动作补充规则（[CoSec 会警告什么](../scenarios/route-maps.md#what-cosec-warns-about)）。

## 代码中的检查为 false，尽管文档允许 {#a-check-answers-false}

以下情况会在读取策略前直接令 `AuthorizationChecker.check` 返回 `false`（`decide` 返回 `Deny(null)`）：

- **请求已结束：** `SecurityContext` 活得比响应更久（存入字段、缓存、异步任务或 Spring MVC `ERROR` 分派）。请在请求生命周期内检查（[代码中的权限检查](../integration/checks.md#how-a-check-relates-to-the-request-pipeline)）。
- **非管道构造的上下文：** 手动构造或 mock 的 `SecurityContext`。适配器读取器会忽略它（`securityContextOrNull()` 返回 `null`，每分钟最多记一次 `WARN` `A SecurityContext is bound … that CoSec's pipeline did not make, and it is ignored`）。测试中请使用 `PipelineFixture.securityContext` 或 `PermittedRequest`。
- **动作或路径非法：** 动作缺少 `:`、`http` 方法含小写字母，或路径会被执法管道拒绝。

logger `me.ahoo.cosec.runtime.AuthorizationChecker` 对每种调用错误每分钟最多记录一次 `WARN`（每次均记 `DEBUG`）：

| 消息开头 | 修复 |
|---|---|
| `Check denied before any policy was read: the SecurityContext is not one the pipeline made` | 传入适配器绑定的上下文（测试中使用 `PipelineFixture` / `PermittedRequest`）。 |
| `Check denied before any policy was read: its request has ended` | 在响应/传输层 `Outcome` 关闭前执行检查。 |
| `Check denied before any policy was read: the action is not` | 使用 `service:verb` 或 `http:<大写方法>`。 |

被拒绝的路径可能来自客户端，因此不记日志。

## 已发布的修订不再是头部 {#a-published-revision-is-no-longer-the-head}

出现 `HEAD_LOST` 变更事件、`cosec.control.revisions.lost` 上升，或 `me.ahoo.cosec.control.lifecycle` 输出 `ERROR`：`[<doc>] revision <n> (<digest>) was published and is not on the head's chain, now at revision <m>`。异步复制的 Redis 故障切换丢失了头写入而保留了索引条目，导致该变更未生效（例如被吊销的绑定重新生效）。请在当前头上重新发布（或回滚），并在 Redis 上配置 `min-replicas-to-write`（[Redis 要求](./storage.md#redis-requirements)）。已安装该丢失修订的数据面实例会记录一次回退并跟随头修订退回。

## 修订在 min-age 之内被回收 {#revisions-reclaimed-within-min-age}

`cosec.control.revisions.reclaimed-young` 上升且 `me.ahoo.cosec.control.store` 以 `WARN` 记录 `records younger than ... reclaimed` 并点名文档：该文档保留字节总数超过 `max-count` × 文档上限，或索引在 `max-count` 之外超出 26,214 条。最近 `max-count` 个修订、头修订及未结束变更基准始终保留，但回滚更早修订可能返回 `410`。请从变更审计事件定位循环发布大文档的客户端并按租户限流（[控制 API 限流](../policies/rate-limiting.md#the-control-api)）。

## 决策使用了旧的修订 {#decisions-use-an-old-revision}

审计事件的 `snapshotVersion` 或 span 的 `cosec.snapshot.version` 落后于已发布头修订：

- **Redis 不可达：** 超过 6 个间隔（60 秒）记 `WARN` `Snapshot document [<doc>] revision <n> has not been confirmed for <lag>.`，超过 30 个间隔（5 分钟）记 `ERROR` `... is stale: not confirmed for <lag>.`。恢复 Redis。
- **错过失效通知：** 周期确认会在 [`revalidate-interval`](./configuration.md#snapshot)（默认 10 秒，上限 5 分钟）内追平；若 Redis 正常但滞后更久，排查日志中的确认轮次错误。
- **命名空间不一致：** 确认所有实例与控制面共用 [`cosec.key-prefix`](./configuration.md#key-prefix) 和同一 Redis。
- **编译超时：** `Compiling snapshot document [<doc>] revision <n> did not end within <budget>; ...`（`ERROR`）会保留旧修订（[编译不结束](#a-compilation-does-not-end)）。
- **故障切换丢写：** `Snapshot document [<doc>] regressed from revision <a> to <b>; ...`（`ERROR`）——重新发布变更，并用 [`cosec-migrate verify-chain`](./upgrading.md#verify-the-revision-chains) 排查断链文档。

可通过 `GET /documents/<doc>/revisions/<n>/propagation`、`cosec.snapshot.lag`、`cosec.snapshot.lagging` 与 `cosec.snapshot.regressions` 追踪进度（[快照指标](./observability.md#snapshot-metrics)）。

## `propagation` 应答的 `unknown` 大于 0 {#propagation-answers-unknown-above-0}

`GET /documents/{key}/revisions/{rev}/propagation` 将无法读取常驻文档记录的存活实例计入 `unknown`。在 `unknown == 0` 之前，无法确认没有实例持有旧修订。常见原因：

- **常驻记录写入失败：** 实例每个上报间隔记 `WARN` `Writing the resident documents failed; the next cycle writes it again.`——通常缺少 Redis ACL `~<s>:shadow:resident:<instance>*`（[Redis key](./storage.md#redis-keys)）。
- **常驻记录无法解码：** 控制面主机以 `WARN`（最多每 5 秒一次）记录 `The resident documents of instance [<instance>] do not read: propagation counts it unknown (<why>).`。若 `<why>` 为更新格式，说明数据面版本新于控制面（升级控制面）；否则为损坏数据，重启该实例以覆盖写入。

## 更新的版本写的记录 {#a-record-a-later-version-wrote}

滚动升级期间，旧实例以 `WARN`（每分钟最多一次）记录 `The session store could not <operation>: a later CoSec wrote the session record (members [<path>] in its crit) ...`（控制面主机则记录 `Control API <method> <path> (request <id>) is 503: a later CoSec wrote a stored record (the <record> record), members [<path>] in its crit ...`），返回 `503` 且不改写记录，同时累加 `cosec.stored.refused{reason="later"}`。升级该实例使集群版本一致即可恢复（[不支持的情形](./upgrading.md#what-is-not-supported)；通过 `GET /instances` 查看各实例版本）。

若上升的是 `cosec.stored.refused{reason="malformed"}`，说明 CoSec 的 Redis key 中存在损坏或外部写入的异常数据（[记录格式](./storage.md#record-formats)）。

## 网关之后的服务拒绝请求 {#a-service-behind-the-gateway-refuses-requests}

[`cosec.pipeline.mode=gateway`](./configuration.md#pipeline) 的服务信任网关转发的 `CoSec-Identity`（无此头则按匿名处理；非法头绝不降级为匿名）：

| 状态码 | 原因 | 修复 |
|---|---|---|
| `400` `invalid-request` | 非法 base64url v1 JSON 或 `crit`、缺字段、含落单代理项、空白 `sub`/`tenant`/`rid`、非法租户 id（如含 `/`）、超过 [`cosec.pipeline.identity.max-size`](./configuration.md#pipeline)、重复请求头，或作用域无法解析。 | 确保仅 CoSec 网关设置此头，且服务 `max-size` ≥ 网关 `cosec.gateway.identity.max-size`。 |
| `401` `token-invalid` | 不支持的身份版本、缺少 `auth.exp`，或签发时间晚于当前时间加 [`cosec.authentication.revocation.skew`](./configuration.md#authentication)。 | 同步升级网关与服务；同步时钟。 |
| `503` `unavailable` | 更新版本网关或服务写入了本服务不认识的 `crit` 成员（`cosec.identity.refused{problem="unavailable"}`）。 | 升级本服务。 |
| `401` `token-expired` | 凭证过期，或身份签发时间早于 [`cosec.pipeline.identity.max-age`](./configuration.md#pipeline) 加偏差。 | 同步时钟；若链路延迟较大则调大 `max-age`；测试中为每个请求生成新的 [`IdentityHeader`](../integration/web.md#services-behind-the-gateway)。 |
| `431`（Netty/Jetty）或不带 CoSec 响应体的 `400`（Tomcat） | 请求头总大小超过 Web 服务器上限。未设置 `server.max-http-request-header-size` 时 starter 默认推导为 16 KB；查看启动日志（`derived from`、`below ... as the operator set it` 或 `not derived` 表示其他 Bean/定制器修改了 `ServerProperties`）。检查实际生效值请读绑定后的 `ServerProperties.maxHttpRequestHeaderSize`，而非原始 `Environment`。 | 取消设置 `server.max-http-request-header-size` 或调至不低于推导值。 |

具体原因绝不返回给客户端，请查看 logger `me.ahoo.cosec.runtime.identity.IdentityGate`（按 problem 每分钟最多一条 `WARN`，每次均记 `DEBUG`）：

```text
Request [<id>]: the forwarded identity is refused (<status> <problem>), <reason>.
```

并计入 [`cosec.identity.refused{problem}`](./observability.md#web-and-identity-meters)。

**所有请求都变成匿名：** 网关仅向负载均衡 `lb` 协议路由（`lb://`、`lb:http://`、`lb:https://`、`lb:ws://`、`lb:wss://`）或元数据带 `cosec-identity: true` 的路由转发 `CoSec-Identity`（不向无此标记或 `cosec-identity: false` 的普通 `http://`/`https://` 路由转发）。指向自有服务时请标记 `cosec-identity: true`；若下游还需校验承载令牌，再开启 `cosec.gateway.identity.forward-authorization=true`（[转发身份](../integration/web.md#forwarding-the-identity)）。

## 声明了渲染器，拒绝却得到 CoSec 的响应体 {#a-refusal-is-answered-with-cosecs-body-though-a-renderer-is-declared}

```text
Request [<id>]: the ProblemRenderer [<class>] failed with <exception>, so the <status> <slug> refusal is answered with CoSec's own body (PIP-34). ...
```

自定义 `ProblemRenderer` 抛异常或未返回字节；CoSec 保持原有状态码与响应头并退回默认响应体（每分钟最多一条 `WARN`，每次记 `DEBUG`，计入 `cosec.problem.render.failed`）。请确保渲染器覆盖所有 `ProblemType`（含用默认分支兼容未来类型）。若无此日志且渲染器从未生效，请确认已将其注册为单个 Spring Bean（[Problem 渲染器](../architecture/extending.md#problem-renderer)）。

## 实例未就绪 {#instance-is-not-ready}

在平台文档与全部 [`prewarm-apps` / `prewarm-tenants`](./configuration.md#snapshot) 文档安装完成前，就绪探针保持 `DOWN`（不影响存活探针）：

- **未发布平台文档：** 启动时及每 6 个重新确认间隔记录 `No platform document under [cosec:snapshot:platform] in Redis <host:port/db>: this instance is not ready ...`。用 `cosec-migrate publish` 发布文档，或核对 `cosec.key-prefix` 与 Redis 库号。
- **预热文档加载/编译失败：** 排查 `Loading snapshot document [<doc>] failed.`，修复/发布文档或将其移出预热列表。
- **Redis 不可达：** 实例每 1–30 秒自动重试（`WARN` `Snapshot prewarm failed for [...]; retrying in ...`），Redis 恢复后自动就绪。

通过 `cosecSnapshot` 健康指示器查看详情（`platform`：`installed`/`invalid`/`failed`/`absent`/`loading`、`prewarmed`、`missing`），可用 `management.endpoint.health.group.readiness.include=readinessState,cosecSnapshot` 纳入就绪组。

### `cosecSnapshotEviction` 为 DOWN {#cosecsnapshoteviction-is-down}

```text
Redis may evict CoSec's policy snapshot: maxmemory-policy is {<node>=<policy>}, not noeviction: an instance that loads an app or tenant document Redis evicted reads it as absent, and its DENY statements silently stop applying. Set maxmemory-policy to noeviction.
```

`EvictionPolicyMonitor` 每个 `revalidate-interval` 轮询所有 Redis 节点的 `maxmemory-policy`，一旦有节点允许驱逐即记 `ERROR` 并将 `cosecSnapshotEviction` 置为 `DOWN`（恢复后变 `UP` 并记 `INFO` `Redis no longer evicts CoSec's policy snapshot.`）。请在所有节点重新设置 `maxmemory-policy noeviction`。

若详情为 `Cannot tell whether Redis may evict ...`，请为 Redis 用户授予 `+info`，或在自行确认 `noeviction` 后设置 [`cosec.authorization.snapshot.eviction-check=warn`](./configuration.md#snapshot)（`UP` 且 `eviction: unknown`；[Redis 要求](./storage.md#redis-requirements)）。切勿将 `cosecSnapshotEviction` 加入就绪组。

在**控制面宿主**（`cosec-control` 镜像）上，就绪组还包含 `cosecControlStoreFormat`：未修复的旧格式控制存储会使其保持未就绪并在 `format` 中提示 `cosec-migrate repair-references`。停机执行该命令后再启动（[控制面存储](./deployment.md#control-plane-store)）。探针请指向管理端口 `8081`，而非 `8080`。

## pod 内存耗尽 {#a-pod-runs-out-of-memory}

| 现象 | 原因 | 修复 |
|---|---|---|
| `java.lang.OutOfMemoryError: Java heap space`（`data/` 下有堆转储） | 编译后文档与运行时分配超出堆内存 | 核对启动日志的堆大小（`heap <n> MiB (Runtime.maxMemory())`；快照占堆的 1/4），同步调大 `-Xmx` 与容器内存限制（[内存](./deployment.md#memory)） |
| `java.lang.OutOfMemoryError: Direct buffer memory` | Netty 缓冲区达到 `-XX:MaxDirectMemorySize` | 同步调大直接内存与容器限制；监控 `jvm_buffer_memory_used_bytes{id="direct"}` |
| `OOMKilled`（退出码 `137`）且无 Java 报错 | 容器限制小于堆 + 直接内存 + ~250 MiB JVM 原生开销 | 调大容器限制，或调低 `-Xmx` / `MaxDirectMemorySize`（[内存](./deployment.md#memory)） |

## 探针回答 401 或 503，或 pod 在第一次发布之前反复重启 {#probes-answer-401-or-503}

在 `enforce` 模式且 `caller: credential` 下，应用端口（以及 WebFlux 的管理端口）上的 HTTP 探针都会经过 CoSec 管道：首次发布平台文档前返回 `503`，之后若未放行则返回 `401`。（`gateway` 模式或 `caller: forwarded-identity` 且无 `CoSec-Identity` 的宿主，如 `cosec-control`，探针直达 Spring；[应用上的 actuator](../integration/web.md#actuator-on-an-application)。）

- **HTTP 就绪探针：** 在平台策略中允许匿名 `GET` 访问探针路径（首次发布前返回 `503` 正是正确的未就绪语义）。
- **存活/启动探针：** WebMvc 指向 `management.server.port`（不经 CoSec）；WebFlux 在应用端口使用 `tcpSocket` 探针，切勿在受保护端口使用 HTTP 存活探针。
- **控制/登录路由返回 `404`：** WebFlux 下 CoSec 的控制 API 与登录路由仅监听应用端口（及控制服务端口），管理端口返回 `404`。若在应用端口返回 `404` 且日志提示某 `WebFilter` 替换了请求，请改用 `ServerHttpRequestDecorator` 或 `request.mutate()`。

## 条件无法编译 {#a-condition-does-not-compile}

- `` `<path>` is a credential header, which no attribute reference may read ``：策略禁止读取 `authorization`、`proxy-authorization`、`cookie`、`set-cookie`、`x-api-key`、`cosec-identity` 或 `cosec.pipeline.api-key-header`。请改用主体属性或作用域（[请求头](../policies/language.md#headers)）。
- `` `<path>` is not a header name: a header name is an ASCII token (RFC 9110) ``：`http.header.` 后含非法字符。
- **未声明的 `ext.*` 属性：** 在平台文档中声明，或在控制面宿主部署对应的 `AttributeProvider`。
- `` is not a day of the week: `<value>` ``：`daysOfWeek` 仅接受大写三字母 `MON`–`SUN`。
- **路径模式超出开销上界**（[路径模式上界](../policies/language.md#path-pattern-bounds)）：`the pattern is <n> characters, more than 2048`、`segment [<s>] has <n> parts (...), more than 16`，或混合通配段总计超 `2048`（前导 `**` 之后的段计两次）。请拆分为整段 `*`/`{name}` 或简化模式。

## 升级后模式无法编译 {#a-pattern-does-not-compile-after-an-upgrade}

- `` '<c>' is reserved for a future pattern syntax; write \<c> for the character ``：存在未转义的保留字符 `[ ] ( ) | ! ^ $ \`。请使用反斜杠转义（如 `\$`，JSON 中双写；[保留字符](../policies/language.md#reserved-characters)）。升级前请用 [`cosec-migrate check-patterns`](./upgrading.md#check-the-patterns-before-an-upgrade) 扫描已存文档。
- `` \<c> escapes nothing ``：反斜杠后面不是 `[ ] ( ) | ! ^ $ \ * ? { }` 之一。
- `` a request path holds no backslash ``、`` hold no ';' ``、`` holds no control character ``、`` holds no dot segment `` 或 `` more than the 256 a request path's segment holds ``：模式不可能匹配管道放行的任何规范化路径，请按规范化后的路径改写。路由映射遵循相同规则。
- **含 `\` 的模式匹配行为变化：** 模式中 `\` 为转义符；用 `cosec-migrate check-patterns` 找出需要转义为 `\\` 的字面反斜杠并重新发布。

## 编译不结束 {#a-compilation-does-not-end}

以 `ERROR` 记录 `Compiling snapshot document [<doc>] revision <n> did not end within <budget>; the load fails, and the revision is not compiled again while that compilation runs.`：编译耗时超出 2 秒（冷加载）或 30 秒（重载）。冷加载返回 `503`；重载则继续沿用已安装修订，同时滞后持续增长（6/30 个间隔触发滞后告警，`fail-closed.tenants` 超过 `fail-closed.max-lag` 后返回 `503`）。每个卡住的编译都会占住一个编译线程（按每 2 核 1 个派生，范围 `[1, 4]`），占满后其他加载均会超时并失败即拒绝。

经控制面校验的文档编译仅需亚毫秒级——请排查是否绕过控制面直接写入了 Redis，并发布修正后的修订。可通过 `cosecSnapshot`（`compileTimedOut`、`compileTimedOutFirst`）与 `cosec.snapshot.compile.duration{result="failure"}` 观测。

## 影子窗口在等待某个实例 {#shadow-window-waiting-for-an-instance}

控制面记录 `Shadow window <w> of change <c> is waiting for [<instances>]`：曾上报该窗口的实例停止上报（停机、缩容或 Redis 故障切换丢报告）。存活实例会在上报间隔（10 秒）内重传；永久离开的实例会拖住窗口直到 `cosec.control.shadow.max-duration`，届时窗口以*证据不足*关闭并在 `vanished` 中点名它——可确认后发布，或放弃并重新暂存（[影子模式](../policies/testing.md#trying-changes-in-shadow-mode)）。

## 影子窗口在等待确认 {#shadow-window-waiting-for-an-acknowledgement}

控制面记录 `Shadow window <w> of change <c> is waiting for the acknowledgement of [<instances>]`（`GET /changes/{id}` 的 `shadow.waitingFor` 同步列出）：窗口等待所有参与影子比较的存活实例（1 分钟内写过状态且 `shadows: true`）确认。

- **旧版本实例：** 不发送确认，下线后 1 分钟内自动过期。
- **无法读取暂存列表：** 实例记录 `The staged list cannot be read since it was at <instant>` 且 `cosec.shadow.staged.age` 上升。请授予 `<s>:candidate-staged:all` 读权限（[Redis key](./storage.md#redis-keys)）。若*所有*实例都未确认，检查 `<s>:candidate-staged:all` 是否缺少 `.kept` 标记（下次暂存或影子巡检会自动写入）。
- **新启动实例：** 编译候选后会在几个上报间隔内确认。
- **实例状态无法解码：** 控制面记录 `WARN`（每实例每分钟最多一次）`The status of instance [<instance>] does not read: it counts as live and acknowledging no shadow window until it reads, or until a minute after its last write, which its key's remaining life tells (<why>).` 并计入 `cosec.control.shadow.status.unreadable`。`<why>` 为更新格式时请升级控制面；否则停止或重启损坏的实例。

设置了 `cosec.authorization.shadow.enabled=false`（如 `cosec-control`）或使用自定义 `CandidateSource` 的宿主会上报 `shadows: false`，从不阻塞窗口。若 `waitingFor` 为空，说明窗口在等待足够样本直至 `cosec.control.shadow.max-duration`。

## 影子窗口被候选错误阻塞 {#shadow-window-blocked-by-a-candidate-error}

任一实例上报 `CANDIDATE_ERROR` 即阻塞影子窗口——最常见原因是候选引用的 `ext.*` `AttributeProvider` 仅部署在控制面而缺失于数据面（或声明类型不一致）。请在开启影子窗口前将一致的属性提供者部署到全部实例（[测试变更](../policies/testing.md)）。

## 类型化控制客户端读不了文档 {#the-typed-control-client-does-not-read-a-document}

`ControlClient` 抛出 `SnapshotFormatException`：`The control plane's answer does not read: a <entry> has members this version does not know`。控制面宿主版本新于 `cosec-control-sdk`，类型化客户端拒绝读取以避免 `:apply` 丢失未知成员。请升级 `cosec-control-sdk` 与控制面一致，或临时通过 `ControlService` 以 JSON 读取（[在代码中修改策略](../integration/checks.md#changing-policies-from-your-code)）。未知枚举值（变更状态、冲突类型）不会触发此错误。

## 社交登录被拒：进行中的登录过多 {#social-sign-in-is-refused-too-many-sign-ins-in-progress}

`authorize` 抛出 `SocialAuthenticationException`（`The [<provider>] provider has too many sign-ins in progress: try again shortly.`），并以 `WARN`（每分钟最多一次）记录 `Refused <n> [<provider>] sign-in start(s) since the last such line: <n> social sign-ins are in progress ...`。进行中的 OAuth state 数量达到上限（Redis 内存的 1/64 按 512 字节/条计算，Redis 未上报上限时为 100,000；`InMemorySocialStateStore` 为 10,000；见启动日志 `Social sign-in states: ...`）。请在边缘对匿名登录发起路由限流；已在进行的登录不受影响。

## 启动失败 {#startup-failures}

### 未知配置项导致启动失败 {#startup-fails-on-an-unknown-property}

```text
CoSec does not read <n> cosec.* properties, which would do nothing:
  cosec.authentication.enabled
Remove or rename them: https://cosec.ahoo.me/operations/upgrading#removed-and-renamed-properties
```

存在任何 CoSec 模块都不读取的 `cosec.*` 配置项（拼写错误或已移除/改名；[已移除和改名的配置项](./upgrading.md#removed-and-renamed-properties)）。请改名或删除——此检查不可关闭（[未知配置项](./configuration.md#unknown-properties)）。

**Kubernetes Service 链接：** 对于名为 `cosec` 或 `cosec-*` 的 Service，Kubernetes 会自动注入如 `COSEC_GATEWAY_SERVICE_HOST`、`COSEC_GATEWAY_PORT` 等环境变量。CoSec 仅在进程环境变量中跳过这些确切的 Service 链接变量；拼错的变量（如 `COSEC_JWT_SECRT`）以及出现在 `application.yaml` 或系统属性中的同名 key 仍会导致启动失败。可在 pod spec 中设置 `enableServiceLinks: false` 彻底阻止注入（[清单设置了什么](./deployment.md#what-the-manifests-set)）。

### 管道模式导致启动失败 {#startup-fails-on-the-pipeline-mode}

- `cosec.pipeline.mode=gateway on a Spring Cloud Gateway host: ...`：从网关移除 `cosec.pipeline.mode=gateway`（网关始终运行在 `enforce` 模式；`gateway` 模式用于下游服务）。
- 绑定失败：取值必须为 `enforce` 或 `gateway`。

### 网络边界未声明导致启动失败 {#startup-fails-because-the-network-boundary-is-not-stated}

```text
cosec.pipeline.mode=gateway: this service believes any CoSec-Identity header it receives, and the header carries no signature, so whoever can reach this service is whoever they claim to be ... State it once it is true: cosec.pipeline.identity.only-gateway-can-reach=true (the environment variable COSEC_PIPELINE_IDENTITY_ONLYGATEWAYCANREACH=true). It is not set (STA-7, ...).
```

信任无签名 `CoSec-Identity` 头的宿主（`cosec.pipeline.mode=gateway`、`cosec.pipeline.caller=forwarded-identity` 或自定义 `IdentityGate` Bean）必须在实际落好网络隔离（Kubernetes `NetworkPolicy`、mTLS 或私有网络；参见 [`k8s/examples/gateway-mode-service-networkpolicy.yaml`](https://github.com/Ahoo-Wang/CoSec/blob/main/k8s/examples/gateway-mode-service-networkpolicy.yaml) 与 [`k8s/control/`](https://github.com/Ahoo-Wang/CoSec/tree/main/k8s/control)）后显式声明：

- 仅网关可达：`cosec.pipeline.identity.only-gateway-can-reach=true`（`COSEC_PIPELINE_IDENTITY_ONLYGATEWAYCANREACH=true`）。
- 受信任服务也可直连（开启控制面服务端口时必需）：`cosec.pipeline.identity.only-trusted-callers-can-reach=true`（`COSEC_PIPELINE_IDENTITY_ONLYTRUSTEDCALLERSCANREACH=true`）。

`It is [false]`（或 `1`、`on`、空值）说明取值不是字面 `true`。网络隔离生效前切勿提前设置。

### 控制面宿主的边界检查失败 {#the-control-hosts-boundary-check-fails}

```text
FAIL reached the control host at 10.244.0.7:8080 from a pod no NetworkPolicy admits (curl exit 0): the cluster does not enforce the policies, and COSEC_PIPELINE_IDENTITY_ONLYTRUSTEDCALLERSCANREACH=true is false. Whoever reaches the host can state any principal.
```

[`k8s/control/`](https://github.com/Ahoo-Wang/CoSec/tree/main/k8s/control) 中的 `cosec-control-boundary-check` Job 从未授权 pod 成功连上了控制面宿主，证明集群网络插件未强制执行 `NetworkPolicy`。请在网络插件生效前从 overlay 中移除该声明，生效后删除 Job 并重新 apply（切勿删除 Job 掩盖失败）。

`FAIL could not tell` 表示 10 分钟内未连通：请通过 `kubectl logs deploy/cosec-control` 确认宿主已监听，或在网络插件采用拒绝而非丢弃策略时手动验证隔离性。

### 控制面镜像的设置导致启动失败 {#startup-fails-on-the-control-plane-images-settings}

```text
cosec-control-server verifies no credential and issues no token: it believes the CoSec-Identity header it is sent, under the statement that nothing but the gateway and the services you name can reach it. cosec.jwt.enabled=true would wire verification or a login that nothing here uses ... (STA-10)
```

`cosec-control-server` 拒绝 `cosec.jwt.enabled=true`、`cosec.api-key.enabled=true`、`cosec.authentication.login.enabled=true`、`cosec.control.enabled=false`、`cosec.enabled=false`、`cosec.control.http.enabled=false`、`cosec.pipeline.mode=gateway` 与 `cosec.pipeline.caller=credential`。请移除对应键；若需要自行校验令牌或提供登录的控制面，请在自有应用中内嵌 `cosec-control`。

### 两个控制服务导致启动失败 {#startup-fails-on-two-control-services}

```text
This instance runs the control plane, and cosec.control.service-url names a control-plane host as well: an application has one ControlService. ... (STA-11)
```

二选一：删除 `cosec.control.service-url` 以运行进程内控制面，或设置 `cosec.control.enabled=false`（或移除 `cosec-control`）以调用远程宿主。报 `cosec.control.service-url needs cosec-control-http` 时请添加 `me.ahoo.cosec:cosec-control-http`。

### 因身份头上限启动失败 {#startup-fails-on-the-identity-header-limit}

```text
cosec.pipeline.identity.max-size is 4096 bytes, below the 6144 bytes HttpControlService relays this host's callers within: it would relay identity headers larger than its own gate admits (IDN-43). Set cosec.pipeline.identity.max-size to at least 6144 bytes.
```

请将 `cosec.pipeline.identity.max-size` 调至至少 `6144` 字节（或取消设置以使用默认 8 KB）。

### 经 HTTP 的控制调用因客户端或应答失败 {#a-control-call-over-http-fails-on-its-client-or-its-answer}

```text
The control API's client follows redirects: a redirect is a refusal, and one followed would send CoSec-Identity where it points. ...
The control plane's answer is over 20971520 bytes (... read or declared): no answer of the control API is that large, so it is not read.
```

- **重定向：** 构造 `HttpClient` 时使用 `followRedirects(HttpClient.Redirect.NEVER)`（JDK 默认值）。
- **响应体超 20 MB：** 核对 `cosec.control.service-url` 及中间代理，控制面宿主绝不会返回如此大的响应体。

### 两个 problem 渲染器导致启动失败 {#startup-fails-on-two-problem-renderers}

```text
PIP-34: 2 ProblemRenderer beans of the application, [first, second]: a refusal has one body, so CoSec takes one renderer. Declare one.
```

仅保留一个 `ProblemRenderer` Bean（或声明一个负责委托的聚合 Bean；[Problem 渲染器](../architecture/extending.md#problem-renderer)）。

### 网关之后的 hidden-method 过滤器导致启动失败 {#startup-fails-on-a-hidden-method-filter-behind-a-gateway}

```text
cosec.pipeline.mode=gateway: spring.mvc.hiddenmethod.filter.enabled=true. The gateway decided the method of the request line, but this service would run a POST as the method a form field `_method` names ... (STA-6).
```

在 `gateway` 模式下移除 `spring.mvc.hiddenmethod.filter.enabled`、`spring.webflux.hiddenmethod.filter.enabled` 及所有 `HiddenHttpMethodFilter` Bean，避免表单 `_method` 绕过网关的 `http:DELETE` 拒绝。

### 没有选定刷新时的成员关系而启动失败 {#startup-fails-because-the-memberships-on-refresh-are-not-chosen}

```text
cosec.authentication.login.refresh.path=/auth/refresh serves the refresh route, and nothing says how a refreshed token gets its memberships. Without a choice it would copy the memberships of the token it replaces: a role removed from a member keeps working until that member signs in again, up to cosec.jwt.session.lifetime=30d as long as they refresh within cosec.jwt.token-validity.refresh=7d. Choose one: declare a MembershipRefresh<RefreshTokenCredentials> bean ... or state that refreshed tokens keep the memberships of the token they replace ... To keep the token's memberships add cosec.jwt.session.memberships-on-refresh=from-token ... It is not set (STA-8, ...).
```

要么声明 `MembershipRefresh<RefreshTokenCredentials>` Bean 在每次刷新时重读成员关系，要么显式配置 `cosec.jwt.session.memberships-on-refresh=from-token`（`It is [<其他值>]` 表示取值非法）。泛型不是 `RefreshTokenCredentials` 的 Bean 不会被识别（[被移除的角色还能用多久](../integration/authentication.md#how-long-a-removed-role-lives)）。

### 开关无法读取导致启动失败 {#startup-fails-on-an-unreadable-switch}

```text
CoSec cannot read 2 cosec.* switches; a value it cannot read would switch the feature off without a word:
  cosec.enabled=[1]: write true or false
  cosec.pipeline.mode=[]: write enforce or gateway
Set each to one of its values, or remove it to take its default: https://cosec.ahoo.me/operations/configuration
```

某个开关（`*.enabled`、`cosec.pipeline.mode`、`cosec.pipeline.caller`、`cosec.api-key.store`）写成了非法值（`1`、`on`、`yes`、空字符串或含前后空格）。请写入确切的合法值或移除该键。

### 日志说 CoSec 已关闭 {#the-log-says-cosec-is-off}

`CoSec is off: cosec.enabled=false. This application authorizes no request and nothing is protected by CoSec.`（`WARN`）：CoSec 装配的所有功能均未启用（网关仍会剥离客户端 `CoSec-Identity`）。若非有意关闭，请移除 `cosec.enabled=false` 或设为 `true`。

### 网关自己的处理器导致启动失败 {#startup-fails-on-the-gateways-own-handlers}

```text
This is a Spring Cloud Gateway host: CoSec decides the requests of gateway routes only. n handler(s) of the application itself are served outside the gateway's routes and would be answered with no CoSec decision (no authentication, no policy, no rate limit): ... (STA-13, ...)
```

将应用自有控制器/处理器迁移至网关后的服务；若由其他层保护，将其确切 Bean 名（不可用 `*` 通配符）列入 `cosec.gateway.unprotected-handlers`（`COSEC_GATEWAY_UNPROTECTEDHANDLERS`；[网关自己的处理器](../integration/web.md#the-gateways-own-handlers)）。

### 缺少模块时启动失败 {#startup-fails-on-a-missing-module}

```text
A Spring MVC host needs cosec-webmvc (me.ahoo.cosec:cosec-webmvc) on the classpath: add it to the application's dependencies (STA-1).
```

已启用功能缺少必需模块或 Bean 时，starter 会拒绝启动（在 `spring.main.lazy-initialization=true` 下同样执行）：

| 报错开头 | 修复 |
|---|---|
| `A Spring MVC host needs cosec-webmvc` | 添加 `cosec-webmvc` |
| `A WebFlux host needs cosec-webflux` | 添加 `cosec-webflux` |
| `A Spring Cloud Gateway host needs cosec-gateway` | 添加 `cosec-gateway`（即使 `cosec.enabled=false` 也检查） |
| `cosec.api-key.store=redis needs cosec-cocache` | 添加 `cosec-cocache`（[模块](../guide/introduction.md#modules)），或改用 `store=memory` |
| `cosec-cocache needs a CacheRuntime bean` | 添加 `me.ahoo.cocache:cocache-spring-boot-starter` |
| `cosec-cocache needs a ReactiveStringRedisTemplate bean` | 添加 `spring-boot-data-redis` 并配置 `spring.data.redis.*` |
| `cosec.audit.kafka.delivery=required needs cosec-kafka` | 添加 `cosec-kafka` 与 `spring-boot-starter-kafka`，或设 `delivery=best-effort` |
| `cosec.audit.kafka.delivery=required, but no Kafka audit listener was created` | 提供 `KafkaOperations` Bean 并保持 `cosec.audit.enabled=true` 与 `cosec.audit.kafka.enabled=true` |
| `cosec.cosid.generator needs cosec-cosid` | 添加 `cosec-cosid` 与 `cosid-spring-boot-starter` 5.x，或移除该配置项 |
| `cosec.cosid.generator is set, but CoSec's ids do not come from CosId` | 提供 `CosIdRuntime`（且无覆盖的自定义 `IdGenerator` Bean），或移除该配置项 |
| `cosec.metrics.enabled=true needs cosec-micrometer` | 添加 `cosec-micrometer`，或取消设置该配置项 |
| `cosec.control.enabled=true needs cosec-control`（或 `cosec-cocache`） | 添加报错指明的制品，或取消设置该配置项 |
| `cosec.control.enabled=true, but cosec.pipeline.mode=gateway` | 在 `enforce` 模式宿主上运行控制面，或取消设置 `cosec.control.enabled` |
| `Social sign-in, whose states are kept in Redis ..., needs cosec-cocache` | 添加 `cosec-cocache`、声明 `SocialStateStore` Bean，或设 `cosec.authentication.login.social.enabled=false` |
| `CoSec is on (cosec.enabled), but this web host registers none of its gates (PipelineServletFilter, PipelineWebFilter, PipelineGatewayFilter)...` | 保留 `CoSecPipelineWebAutoConfiguration`、自行注册 CoSec 过滤器 Bean/Registration，或设 `cosec.enabled=false` |

### 刷新路由的认证导致启动失败 {#startup-fails-on-the-refresh-routes-authentication}

```text
cosec.authentication.login.refresh.path is set, but the RefreshTokenAuthentication bean refreshes <your credentials class>, not the pair the served route presents ... (IDN-25).
```

要么自行提供刷新路由并取消设置 `cosec.authentication.login.refresh.path`，要么基于 `RefreshTokenCredentials` 声明 `RefreshTokenAuthentication`（[刷新令牌](../integration/authentication.md#refreshing-tokens)）。

### 暴露了 actuator 端点导致启动失败 {#startup-fails-on-an-exposed-actuator-endpoint}

```text
Actuator endpoints [gateway] are exposed over HTTP on the gateway's application port, where CoSec does not authorize them: anyone who reaches the gateway reaches them, and [gateway] writes its routes. ... (STA-2, https://cosec.ahoo.me/operations/troubleshooting#startup-fails-on-an-exposed-actuator-endpoint).
cosec.gateway.unprotected-endpoints lists [gateway], which it never accepts: that endpoint writes the gateway's routes. ...
```

CoSec 只授权网关路由，不管辖应用端口上的 actuator 端点。请将 actuator 迁至 `management.server.port=8081`、收窄 `management.endpoints.web.exposure.include=health`，或在 [`cosec.gateway.unprotected-endpoints`](./configuration.md#gateway) 中列出由外部保护的只读端点（绝不接受 `gateway`；[网关上的 actuator](../integration/web.md#actuator-on-a-gateway)）。

### 客户端地址导致启动失败 {#startup-fails-on-the-client-address}

```text
server.request.header.forwarded.strategy=framework: Spring's ForwardedHeaderFilter and ForwardedHeaderTransformer make the leftmost X-Forwarded-For entry, which the client writes, the remote address ... (https://cosec.ahoo.me/operations/troubleshooting#startup-fails-on-the-client-address).
cosec.authorization.remote-ip.max-trusted-index is set, but Tomcat's RemoteIpValve resolves the client address on this host ...
cosec.authorization.remote-ip.max-trusted-index=0 reads the connection's peer, but with the web-server forwarded-header strategy ... the peer cannot be read. ...
The web-server forwarded-header strategy is on (configured or inferred from the cloud platform), but CoSec cannot tell how this host's server resolves the client address ...
```

CoSec 要求客户端 IP 来源唯一且无歧义（注意：Spring Boot 在 Kubernetes/云平台上会自动开启 `web-server` 策略；完整对照见[代理后的客户端 IP](../integration/web.md#client-ip-behind-proxies)）：

- `framework`（或改写请求的 `ForwardedHeaderFilter`/`ForwardedHeaderTransformer`；允许 `removeOnly`）：改为 `web-server` 并在服务器配置代理，或设为 `none` 并配置 `cosec.authorization.remote-ip.max-trusted-index`。
- Tomcat + `web-server`：取消 `max-trusted-index` 并配置 `server.tomcat.remoteip.*`，或将策略设为 `none`。
- Netty/Jetty + `web-server` + `max-trusted-index=0`：将索引设为前置代理数量；客户端直连时将策略设为 `none`。
- 未知容器（如外部 WAR）：将策略设为 `none` 并配置 `max-trusted-index`。

若 `max-trusted-index` 保持默认 `1`，在客户端直连的宿主上请设为 `0`，防止伪造 `X-Forwarded-For`。

### 驱逐检查导致启动失败 {#startup-fails-on-the-eviction-check}

```text
Redis may evict CoSec's policy snapshot: maxmemory-policy is {<node>=<policy>}, not noeviction, so a global DENY could silently vanish (cosec.authorization.snapshot.eviction-check).
Cannot tell whether Redis may evict CoSec's policy snapshot (Redis refused INFO (...): grant the Redis user +info), so a global DENY could silently vanish (cosec.authorization.snapshot.eviction-check).
Cannot tell whether Redis may evict CoSec's policy snapshot (Redis did not answer INFO memory in 5 attempts (last: ...): a timeout or a connection failure, not a missing permission; ...), so a global DENY could silently vanish (cosec.authorization.snapshot.eviction-check).
```

- **非 `noeviction` 策略：** 在所有 Redis 节点上设置 `maxmemory-policy noeviction`。
- **`Redis refused INFO`：** 授予 `+info`，或在自行确认 `noeviction` 后设置 [`cosec.authorization.snapshot.eviction-check=warn`](./configuration.md#snapshot)（启动时输出 `!!!` `WARN`）。
- **`Redis did not answer INFO memory in 5 attempts` / `INFO memory failed (...)`：** 启动期网络或 CPU 争用问题，而非权限缺失——请排查 Redis 连通性与启动 CPU 余量。

CoCache 8 对其权威 `Store` 独立执行检查（不受 `eviction-check=warn` 控制）：

```text
Cannot read maxmemory-policy (INFO memory) to check that the authoritative caches [...] keep their only copy in Redis: Redis refused INFO (...). Grant the Redis user +info, or assume the policy of your deployment. Set it with cocache.redis.assume-maxmemory-policy.
Authoritative caches [...] keep their only copy in Redis, but maxmemory-policy {...} can evict them when memory is full. Use noeviction, or a volatile-* policy when they have no ttl.
```

请授予 `+info` 或设置 `cocache.redis.assume-maxmemory-policy: noeviction`（任何配置都不接受 `allkeys-*`；[Redis 要求](./storage.md#redis-requirements)）。

### 锁定的缓存设置导致启动失败 {#startup-fails-on-a-locked-cache-setting}

- `Cache[PolicySnapshotCache] - ... locked by cosec ...`：`cocache.caches.*` 或 `CacheSpecCustomizer` 试图修改 CoSec 锁定的字段（`ttl`、`unknown-read`、`absent-ttl`、`key-prefix`）。请移除设置，或在定制器 `supports(cacheName)` 中排除 CoSec 缓存（[优先级](./configuration.md#precedence)）。
- `cocache.caches sets unknown keys [...]` / `cocache.caches configures undeclared caches [...]`：修正拼错的缓存名或属性名。
- `CoSec reads PolicySnapshotCache read-only in this process, which does not run the control plane: a cocache.* property or customizer cannot make it read-write (SNP-18).`：移除对 `PolicySnapshotCache` 或 `CandidateCache` 的 `read-only` 覆盖——读写性由类路径和 `cosec.control.enabled` 决定（[谁可以写哪些 key](./storage.md#who-may-write-which-keys)）。

### Redis 权限导致启动失败 {#startup-fails-on-a-redis-permission}

CoCache 在启动时校验 Redis ACL（[谁可以写哪些 key](./storage.md#who-may-write-which-keys)）：

| 消息包含 | 给 Redis ACL 用户加上 |
|---|---|
| `Read-only store of Keyspace(...): Redis denied the command [evalsha_ro]: allow [+evalsha_ro]` | `+evalsha_ro +eval_ro`（针对限制命令的 ACL 用户） |
| `allow the key pattern [%R~<s>:snapshot:*]`（或 `<s>:candidate:*`） | 快照或候选 key 的读权限 |
| `allow the channel pattern [&<s>:inv:*]` | 失效通道：`&<s>:*` |

若数据面实例出现 `Redis denied publishing to the invalidation channel[cosec:inv:snapshot]...`，说明镜像带了 `cosec-control` 却使用只读 Redis 用户：请设置 `cosec.control.enabled=false`（`COSEC_CONTROL_ENABLED=false`）或移除 `cosec-control`，或为控制面赋予 `<s>:*` 写权限。`cosec.control.enabled must be true or false, not [...]`：请写字面 `true` 或 `false`。

### 缓存 key 重叠导致启动失败 {#startup-fails-on-overlapping-cache-keys}

```text
Cache[PolicySnapshotCache] - its storage keys (cosec:snapshot:…) overlap those of Cache[<other>] (cosec:…): one prefix starts the other, ...
```

应用的某个 CoCache 缓存与 CoSec 的 [`cosec.key-prefix`](./configuration.md#key-prefix) 发生前缀重叠或嵌套。请修改应用缓存的前缀/命名空间（修改 `cosec.key-prefix` 需同步迁移所有 CoSec 实例、控制面与 `cosec-migrate`）。

### 通道权限导致启动失败 {#startup-fails-on-a-channel-permission}

```text
Redis denied publishing to the invalidation channel[<channel>] of <cache>: allow the channel pattern [<pattern>] in the ACL of this connection's user (atomic broadcast also needs the key pattern [~<prefix>*]). Without it every write would fail at its broadcast after changing L1. Redis replied: <Redis 的错误>
```

请在 Redis ACL 中放行 `cosec.key-prefix` 下的失效通道（默认：`&cosec:inv:*`、`&cosec:token:inv:*`、`&cosec:token:subject:inv:*`、`&cosec:control:inv:*`、`&cosec:shadow:inv:*`，或直接 `&cosec:*`）以及 `pubsub` 模式下的 CoCache 探测（[Redis 要求](./storage.md#redis-requirements)）。

### 从 Redis 副本读取导致启动失败 {#startup-fails-because-redis-is-read-from-replicas}

```text
CoSec's Redis template [stringRedisTemplate] reads from replicas (ReadFromReplicaPreferred): a replica lags the primary, and CoSec reads Redis as its store of record. ...
```

移除 `spring.data.redis.lettuce.read-from`（或设为 `upstream`），并去掉主 `StringRedisTemplate` / `ReactiveStringRedisTemplate` 连接工厂上读副本的 `ReadFrom` 定制器。业务数据需读副本时请使用独立的非 `@Primary` 模板（[Redis 要求](./storage.md#redis-requirements)）。

### macOS 上因扩展 TCP keepalive 选项启动失败 {#startup-fails-on-macos-with-extended-tcp-keepalive-options}

```text
Extended TCP keepalive options could not be applied. Native transports (io_uring or epoll) or a compatible NIO transport are required.
```

仅限 macOS：Lettuce 的 kqueue 传输不支持扩展 TCP keepalive 选项（Linux epoll/io_uring 不受影响）。请通过 `-Dio.lettuce.core.kqueue=false` 强制使用 NIO（如 `JAVA_TOOL_OPTIONS=-Dio.lettuce.core.kqueue=false`），不要关闭 keepalive 选项。

### 重新确认间隔导致启动失败 {#startup-fails-on-the-revalidation-interval}

```text
cosec.authorization.snapshot.revalidate-interval (PT0S) must be positive: the periodic revalidation cannot be turned off.
```

周期确认不可关闭：必须介于 `1s` 与 `5m` 之间，且配置 `fail-closed.tenants` 时必须小于 `fail-closed.max-lag`（[快照配置](./configuration.md#snapshot)）。

### key 前缀导致启动失败 {#startup-fails-on-the-key-prefix}

```text
cosec.key-prefix [cosec:prod] holds ':': a key prefix is letters, digits, '_', '.' and '-' (cosec), or such a string wrapped whole in braces, a Redis Cluster hash tag ({cosec}), so that no deployment's prefix nests inside another's (SNP-9). ...
```

仅允许 `[A-Za-z0-9_.-]`（可选整体包裹在一对 `{...}` 中作为 Redis Cluster hash tag）。去掉末尾 `:`（`cosec:` -> `cosec`），若中间含 `:` 则需迁移 key。

### 已移除的 key 前缀导致启动失败 {#startup-fails-on-a-removed-key-prefix}

```text
CoSec does not read 1 cosec.* property, which would do nothing:
  cosec.authorization.snapshot.key-prefix
Remove or rename them: https://cosec.ahoo.me/operations/upgrading#removed-and-renamed-properties
```

`cosec.authorization.snapshot.key-prefix`、`cosec.authorization.cache.key-prefix` 与 `cosec.api-key.key-prefix` 已统一为 [`cosec.key-prefix`](./configuration.md#key-prefix)。移除旧配置项前，请先用 `COPY` 或 `RENAME` 将分散前缀下的令牌吊销记录与 API key 迁移到统一的 `cosec.key-prefix` 空间下，避免已有吊销失效。

### 缺少令牌存储导致启动失败 {#startup-fails-without-a-token-store}

```text
CoSec's tokens are on, but TokenStore, RevocationReader, TokenFamilyStore are missing. Verifying and refreshing tokens needs three stores: a TokenStore records revoked tokens, a RevocationReader reads them for every token verified, a TokenFamilyStore keeps the refresh token families. Add cosec-cocache, which brings all three, or a bean of each missing one, or set cosec.jwt.enabled=false. RevocationReader.NONE accepts revoked tokens until they expire: use it only where no one revokes a token, on this service or on the one that issued it.
```

添加 `cosec-cocache`、声明自定义 `TokenStore`/`RevocationReader`/`TokenFamilyStore` Bean，或设置 `cosec.jwt.enabled=false`。仅声明自定义 `TokenVerifier` Bean 的服务只需要 `RevocationReader`（`A TokenVerifier bean turns token authentication on, and every token it verifies is checked against revoked tokens, but no RevocationReader is available.`）。使用 `RevocationReader.NONE` 会在启动时记录 `WARN`（`Tokens are verified against RevocationReader.NONE: ...`），仅适用于从不吊销令牌的场景（[资源服务场景](../scenarios/resource-server.md)）。

### JWT 密钥错误导致启动失败 {#startup-fails-with-a-jwt-secret-error}

- `Property [cosec.jwt.secret] must not be blank when JWT is enabled.`：设置随机密钥或 `cosec.jwt.enabled=false`。
- `Property [cosec.jwt.secret] has <n> bytes, and HMAC256 needs at least 32 (RFC 7518 §3.2).`：签发方与校验方均需使用足够长度的 UTF-8 密钥（`hmac256` ≥ 32 字节、`hmac384` ≥ 48 字节、`hmac512` ≥ 64 字节）。

### 路由映射导致启动失败 {#startup-fails-on-the-route-map}

- `classpath:cosec-routes.json exists but cosec.authorization.routes.location is not set...`：显式将 [`cosec.authorization.routes.location`](./configuration.md#authorization) 设为该路径，或设为空以不使用路由映射。
- `The route map [<location>] (cosec.authorization.routes.location) does not exist...`：补充文件（可通过 `cosecServiceGenerator/routes` 生成）、修正路径或设为空。
- 解析失败或 `<location> $.routes: has no routes`：修正 JSON。启动日志会输出 `Route map [<location>]: service [<service>], <n> routes.` 或 `No route map: requests are authorized as http:<METHOD> on http:path:<path>.`。

### 影子实例 id 导致启动失败 {#startup-fails-on-the-shadow-instance-id}

`An instance id has only letters, digits, '.', '_' and '-': [<id>].`：修正 [`cosec.authorization.shadow.instance-id`](./configuration.md#shadow-windows)，或留空由系统自动生成。

### API key 导致启动失败 {#startup-fails-on-api-keys}

- `API keys are enabled, but no ApiKeyReader is available for the store <class>...`：添加 `cosec-cocache` 与 Spring Data Redis，或注册 `ApiKeyReader`。
- `cosec.api-key.enabled=true needs a MembershipProvider bean: an API key's memberships are its principal's ... (IDN-6).`：添加 `cosec-cocache` 与 `MembershipLoader` Bean，或声明 `MembershipProvider`（仅在 `enforce` 模式检查；默认 `cosec-gateway-server` 镜像不含该 Bean，需构建派生镜像）。
- 缺少哈希/主体/租户、id 重复（`API key [<id>] needs ...`、`Duplicate API key ids: [...]`），或未在 `roles` 与 `uncapped: true` 之间二选一：修正 [`cosec.api-key.keys`](./configuration.md#api-keys)。
- `cosec.api-key.enabled=[<value>] is neither true nor false.`：写成 `true` 或 `false`。
- `.policies` 或 `.attributes` 绑定错误：移除它们，改用 `roles` 收窄权限（[升级](./upgrading.md#api-keys-narrow-and-memberships-decide)）。

### 网关刚部署后重启一次 {#a-gateway-restarts-once-right-after-it-is-deployed}

`kubectl apply -k` 后 pod 仅重启一次且 `--previous` 日志结尾为 `RedisConnectionException: Unable to connect to redis/<unresolved>:6379` 属正常现象：网关早于 Redis 就绪时按失败即拒绝退出，待 Redis 可达后自动恢复。若重启次数持续增长，请排查 `cosec-gateway-redis` ConfigMap、凭证或 `NetworkPolicy`。添加等待 Redis 的 init 容器可避免此次重启。

### 其他启动失败 {#other-startup-failures}

| 消息 | 修复 |
|---|---|
| `STA-5: <n> CorsConfigurationSource beans of the application: the CORS filter before CoSec takes one.` | 仅保留一个 `CorsConfigurationSource` 或声明自定义 `CorsFilter` Bean（[CORS](../integration/web.md#cors)）。 |
| `cosec.audit.kafka.delivery=[<value>] is neither required nor best-effort.` | 使用 `required` 或 `best-effort`（[审计配置](./configuration.md#audit)）。 |
| `Decision listener <name> is registered twice.` | 为每个 `DecisionListener` 指定唯一的 `name`。 |
| `CoSec's <CacheName> is the store of record: a Store.` | 勿覆盖 CoSec 的缓存定义。 |
| `revalidateInterval ...` 及其他快照选项检查 | 修正 [`cosec.authorization.snapshot.*`](./configuration.md#snapshot)。 |
| `Invalid change options.`、`Invalid shadow window options.` | 修正 [`cosec.control.*`](./configuration.md#control-plane)（`break-glass.max-duration ≤ 24h`，`shadow.max-duration ≥ shadow.min-duration`）。 |
| `cosec.control.audit.kafka.delivery=required, but no Kafka change listener was created: ...` | 补齐 `cosec-kafka`、`KafkaOperations` 与 `cosec.control.audit.kafka.enabled=true`，或改用 `best-effort`。 |
| `The control plane checks its approvers' revocations, but no revocation reader is available: ...` | 开启 CoSec JWT + `cosec-cocache` 或提供 `RevocationReader`（仅审批人凭证从不吊销时可用 `RevocationReader.NONE`）。 |
| `A token revocation is kept for <d>: ... shorter than cosec.control.approval.expire-after (<d>): ...` | 调大令牌有效期或调小 `cosec.control.approval.expire-after`，确保吊销记录比审批活得更长。 |
| `cosec.authentication.login.refresh.path is set on a Spring Cloud Gateway host. ...` | 在网关上取消设置，改在下游认证服务配置。 |
| `... is set, but this application serves no HTTP ...` / `... login or JWT is off ...` / `... not one plain absolute path ...` / `... name one path ...` | 取消设置[登录路由路径](./configuration.md#authentication)，或补齐缺失条件。 |

## 控制调用答 503 并带 Retry-After {#a-control-call-is-503-with-retry-after}

返回 `503` 且带 `Retry-After: 1`，`cosec.control.work.refused` 上升，宿主以 `INFO` 记录 `... is 503: [<tenant>]'s work of <n> bytes is refused`。与存储故障（无 `Retry-After`，`WARN` 记 `the store did not answer`）不同，这说明控制面单机工作内存预算（堆的 1/8）被并发大文档占满超过半个管道超时。请重试；若频繁出现，增大控制面堆内存或错开大型 `POST /changes` / `:apply` 调用（有其他租户等待时，单租户最多占预算一半）。

## 控制面错误 {#control-plane-errors}

控制 API 请求先经过宿主管道（`401`/`403`/`429`/`503`），再由控制面在 [`cosec.control.app-id`](./configuration.md#control-plane) 中做二次授权。`400`、`409`、`410`、`412`、`422` 与 `428` 在 `detail` 中说明问题；`401`、`403`、`404`、`500` 与 `503` 不返回 `detail`，原因以 `INFO` 记在 `me.ahoo.cosec.control.api`：`Control API <method> <path> by <tenant>/<principal> is <status> (request <requestId>): <reason>`。

| 状态码 / 症状 | 原因 | 修复 |
|---|---|---|
| `401` | 匿名或未认证调用方（不读取请求体）。 | 发送有权访问 `cosec.control.http.base-path` 的凭证。 |
| `403` | 缺少控制面角色/策略，或违反硬性规则（作者自审、他人变基、非作者放弃仍在生效的 break-glass 吊销）。 | 为操作者绑定对应控制策略（`cosec:platform-admin`、`cosec:tenant-admin` 等；[测试变更](../policies/testing.md)）。 |
| `400` | JSON/字段/类型错误；请求体超 10 MB（文档路由）或超 64 KB（WebFlux 与 WebMvc 的非文档路由均适用）；`simulate`/`explain` 租户非法或策略读取头冲突；非法 `http` 路径或超长 id；或含落单 UTF-16 代理项（`The request holds a string with an unpaired UTF-16 surrogate, which no id may hold (IDN-10).`）。 | 按 `detail`（或 `INFO` 日志 `Control API <method> <path> (request <requestId>) is 400: <reason>`）修正请求。 |
| `404` | 路由/文档/变更不存在、路径带末尾 `/` 或 `//`，或操作者无权查看。 | 使用精确路由路径。 |
| `409` | 基准修订已变（`[<doc>] is at revision <n>, not <m>`）、状态不符、暂存槽被占（[抢占被占用的暂存槽](../policies/testing.md#taking-a-busy-slot)）、影子窗口打开/受阻、`:apply` `REPLACE` 基准过期，或 break-glass 吊销未生效（`binding [<id>] still grants: change <id> is <state>`）。 | 变基、刷新头修订、等待/确认影子窗口或重试吊销。 |
| `422`（锁死检查） | `publishing change <id>: after this change <principal>@<tenant> could not reach the control plane: …` | 调整变更，或在有意移交权限时传入 `"lockout": true`（[发布与回滚](../policies/testing.md#publishing-and-rolling-back)）。 |
| 平台发布后所有控制调用返回 `401`/`403` | 平台文档将所有操作者锁在外面。 | 运行 `cosec-migrate restore --document platform --revision <最后正常修订>` 并加 `--confirm`（[从被锁在外面中恢复](./storage.md#recovering-from-a-lock-out)），切勿清空 Redis。 |
| 单个变更 `503`，或维护巡检报 `Could not read the open changes; no revision is reclaimed this pass.` | 无法解码的变更记录（非法应用 id 或损坏记录）阻塞回收。 | 从 Redis 删除 `<key-prefix>:control:change:<id>`。 |
| 文档不出现在 `GET /documents`（`The documents list names [tenant:<id>], which is no document key: left out.`）或 `503` 点名含 `/` 的 id（`Change [<id>] does not read: ...`、`The back-reference set of ... does not read: ...`） | 存储记录包含带 `/` 的租户或应用 id（整条失败即拒绝）。 | 改名去掉 `/` 后重新发布，并清理 Redis 中的旧 key。 |
| `503` / 启动 `ERROR` `The control store was written before 8.0.0-beta.5`、`The back-reference set of [<doc>] policy [<id>] is of the format before 8.0.0-beta.5 (...)`、`The open-change sets are not kept (a list of the format before 8.0.0-beta.5 is there)...` 或 `cosecControlStoreFormat` 为 `DOWN` | 控制存储仍含旧的单值反向引用或旧列表格式。 | 停止所有旧版本控制面实例后运行 `cosec-migrate repair-references`（如输出 `FAILED change [<id>] does not read` 请先清理或修复再重跑）。 |
| `The back-reference set is malformed` | `<p>:control:refs:<doc>:<policyId>` 处的反向引用集合损坏。 | 停掉控制面，删除该 key，运行 `cosec-migrate repair-references` 后重启。 |
| `A document holds binding [<id>] in app [<app>], which no document key can name` | 文档头包含指向非法应用 id 的绑定。 | 在发布或修复引用前移除该绑定。 |
| `422` `REFERENCES`：`[<id>] is referred to by [<doc>]`（残留） | `<doc>` 上次发布登记引用后丢了头写入。 | 运行 [`cosec-migrate repair-references`](./upgrading.md#repair-the-back-reference-index)（若 `<doc>` 头落后于登记修订，先发布一次 `<doc>`）。 |
| `422` `REFERENCES`：`[<id>] changes between a policy and a boundary...` / `is a boundary of the platform, and a boundary is not bound` | 仍被引用时切换策略与边界类型，或将边界用于绑定。 | 先解除引用；租户应通过文档 `boundary` 字段引用边界而非绑定。 |
| `422` `V2`：`[<id>]: an entry's id has no [/]` | 策略、绑定、角色或限流 id 含 `/`（仅 `perm:<app>/<id>` 允许）。 | 重命名该条目。 |
| `410` | 请求的修订已被回收。 | 读取仍保留的修订或当前头。 |
| `428` | 发布需要确认影子窗口统计。 | 带上窗口 `ack` 重新发布。 |
| `503` | 授权无法判定、Redis 不可达、发布时读不到审批人吊销（`the revocations of the approver could not be read`），或 `REQUIRED` 变更监听器失败/缺失（`break-glass needs a REQUIRED change listener, and none is configured`）。 | 恢复 Redis 或变更监听器（[控制面变更日志](./observability.md#control-plane-change-log)）。 |
| `500` | 存储文档/记录无法解码（`Control API <method> <path> (request <requestId>): a stored value does not decode.`，如滚动升级期间更新版本写入）或缺陷（`... failed (request <requestId>).`）。 | 完成滚动升级使所有控制面与最新写入方版本一致，或排查堆栈。 |

校验未通过的变更不会返回 HTTP 错误，而是停在 `DRAFT` 并附 `findings`（`422` 或 `412`）：

- **策略 id 冲突（`V2`）：** `[<id>] is a policy id [tenant:...] already use`（平台变更）、`[<id>] is a platform policy's id, and this policy is not an exact copy of it`（租户变更）或 `[<id>] is copied by [tenant:...]: change it only after their copies are removed`（平台变更）。请改名或先移除租户副本（[分区计划](./upgrading.md#partition-plan)）。
- **发布后出现 `REVIEW_NEEDED`：** 依赖的其他文档在写入前发生变化（或比较超时 `DETECTION_TIMED_OUT`）；按[一次发布比较什么](./storage.md#what-a-publish-compares)复核。
- **`[<doc>] revision <n> is published; its index or the references it dropped could not be updated`（`WARN`）：** 头写入已生效，`history` 会自动重建索引；若变更结算失败，再次发布即可补全后置步骤并返回 `PUBLISHED`。
- **仅删除条目的平台/应用变更停在 `AWAITING_APPROVAL`：** 删除 `DENY`（含删除角色）会产生 `NOT_ANALYZED`（`it removes a DENY: only the trust root does it alone`），需另一位持有 `cosec:approve` 的平台主体审批（[审批](../policies/testing.md#approval)）。
- **发布时审批失效或 `:approve` 返回 `403`：** 出现 `APPROVAL` 发现（`the token the approver approved with is revoked`、`the approver's tokens are revoked`、`the approver no longer holds cosec:approve on the document`、`only a platform principal approves a boundary change`、`under four-eyes, only a platform principal approves a platform principal's change`、`the approval does not say its approver was a person: approve the change again` 或 `the approval does not say what credential its approver approved with`）时需重新审批。`:approve` 返回 `403` 且日志记 `a workload's credential (an API key, a service) cannot approve` 或 `an approval names the approver's credential, and this one names none` 时，请用带凭证 id 的个人令牌审批。若个人令牌被当作工作负载（缺少 `cosec.kind: person` 或自定义登录签为 `Kind.WORKLOAD`），请重新以个人会话登录并检查登录逻辑。
- **服务声明平台管理员仍需人工审批：** 经 `ControlService` 或服务端口提交的变更从不是信任根（应用目录为 `NOT_ANALYZED`，租户授出为 `CROSS_TENANT`）。请由人在运维路由审批，或为租户角色授予 `cosec:manage-roles`（[角色类](../policies/testing.md#the-role-class)）。
- **发布因暂存槽竞争出现 `FAILED`：** `another change took the staging slot before the head write`、`the document moved before the head write`、`revision <n> was published over the same base first, by <id>` 或 `conflicted by <id>, which did not take the slot`——变基后重试。
- **break-glass 吊销失败（`DELETE /break-glass/{bindingId}`）：**
  - `503`：`REQUIRED` 变更监听器故障，吊销以 `READY` 留在槽中——监听器恢复后重试即可（期间可先吊销主体令牌）。仅作者可放弃（他人 `403`，缺 `REQUIRED` 监听器 `503`）。
  - `409` `binding [<id>] still grants: change <id> is <state>`：`CONFLICTED` 请重试，`DRAFT` 查看 `findings`。
  - `409` `binding [<id>] is not a break-glass binding`：该绑定为普通绑定，请通过常规变更删除。
  - `409` `[platform] is at revision <n>, not <m>`：查 `GET /documents/platform` 确认是否仍在后重试。
  - `404`：绑定不存在（超时后重试返回 `404` 通常说明已被删除，可查平台修订历史确认；宿主以 `INFO` 记 `the platform document has no binding [<id>]`）。
- **`409` `conflict: OPEN_LIMIT`：** 未结束变更达到 `cosec.control.revisions.max-count`（默认 50，`heldBy` 指向最早者）。请放弃（`POST /changes/{id}:abandon`）、发布或等待 `cosec.control.changes.expire-after` 过期。
- **已结束变更 `GET /changes/{id}` 返回 `404`：** 已超出 `max-count` 与 `min-age` 被回收；可在 `GET /documents/{key}/revisions/{revision}` 的 `provenance` 或变更审计日志中查看记录。
- **租户变更出现 `TOO_LARGE` 升级项：** 授出分析达到 400 万次比较上限（或 `change of tenant:<t>` 超过 80,000 个授出片段），请拆分为更小的变更。
- **所有跨应用租户授出均以 `UNREADABLE` 等待审批：** `WARN` 记录 `The app list is missing or incomplete: run cosec-migrate repair-references; ...`（以及 `The app list misses...` / `has an entry that names no app document`）。在所有实例升级完成后运行一次 [`cosec-migrate repair-references`](./upgrading.md#repair-the-back-reference-index)。

## 快照日志缺失 {#snapshot-log-lines-are-missing}

实例以 `WARN` 记录 `Snapshot housekeeping since its last summary: refused <n> tasks, full or stopped …` 且 `cosec.snapshot.housekeeping.refused` 上升：单个维护线程的 4,096 任务队列因同步日志 appender 过慢（常见于批量加载失败期间）而写满。请改用异步 appender（Logback `AsyncAppender`、Log4j 2 异步 logger）。请求延迟与决策不受影响，被丢弃的淘汰会在下次加载时重试。摘要中的 `meter failures` 统计绑定 `MeterRegistry` 抛出的异常。

## 日志行中的 id 带 `\u` 转义 {#a-log-line-names-an-id-with-u-escapes}

CoSec 在日志与错误消息中将 id 里的控制字符与落单 UTF-16 代理项转义为 `\uXXXX`（如 `Tenant id [beta\uD800] ...`），防止日志伪造或与 `?` 碰撞。此类 id 均在入口处被拒（[`token-invalid`](#token-invalid)、[`unavailable`](#unavailable)、[控制面错误](#control-plane-errors)），请排查发送它们的签发方、用户存储、成员关系提供者或脚本。含落单代理项的限流键会被隔离在转义桶中（`e:<value>`）。

## 审计事件缺失 {#audit-events-are-missing}

1. 确认 `cosec.audit.enabled=true`（默认）。
2. `PERMIT` 以 `DEBUG` 记录：将 `me.ahoo.cosec.audit` 调至 `DEBUG` 即可看到放行记录。
3. 排查队列丢弃（`Dropping decision events: the queue of listener [<name>] is full; <n> dropped since the last report.`、`cosec.listener.dropped`）或监听器异常（`Decision listener [<name>] failed.`）。
4. Kafka：检查 `Failed to publish audit event to Kafka topic [<topic>]: <n> failed since the last report.`、`The Kafka audit queue of [<topic>] is full.`（关闭期间为 `is closed.`）及 `cosec.audit.kafka.failures`（[审计日志与 Kafka](./observability.md#audit-log-and-kafka)）。
5. 关闭排空：队列事件最多继续投递 `spring.lifecycle.timeout-per-shutdown-phase` 的 1/6（默认 5 秒），超时后剩余事件被丢弃（`Decision listeners did not deliver every queued event within <timeout>; <n> were dropped, and no listener call starts any more.`）。

**下一步：** 将现有部署升级到新版本，见[升级](./upgrading.md)。
