---
title: "构建客户端"
description: "CoSec 8 应用的客户端契约：应用提供的端点、各 problem 类型处理、轮换下的刷新、可读取声明、CoSec-* 请求头以及 CORS。"
---

# 构建客户端 {#building-a-client}

面向用任意语言为受 CoSec 保护的应用编写客户端（浏览器应用、移动应用或服务）的开发者。本页定义与具体客户端库无关的客户端契约：端点形态、problem 处理、令牌轮换、可读取 JWT 声明、`CoSec-*` 请求头以及 CORS。服务端配置见[认证](./authentication.md)和[Web 集成](./web.md#responses-and-status-codes)。

机器可读的契约文件位于 [`contract/`](https://github.com/Ahoo-Wang/CoSec/tree/main/contract)：所有 problem 的状态码/响应头/响应体、`CoSec-*` 请求头与请求 id 语法、令牌对格式、JWT 声明（`token/claims.json`）以及内置刷新/登出路由应答。服务端测试与 `@ahoo-wang/cosec-fetcher` 测试均对着这些文件断言，文档检查也会校验[可读取声明表](#the-claims-a-client-may-read)与 `contract/token/claims.json` 一致。

## 你的应用提供什么 {#what-your-application-serves}

CoSec 不内置登录与租户切换端点，由应用基于 CoSec 的类自行实现（[登录](./authentication.md#logging-in)）。刷新与登出在配置路径后由 starter 自动提供；未配置时由应用自行实现。

| 端点 | 提供方 | 报文形态 |
|---|---|---|
| 登录 | 应用（`TokenCompositeAuthentication.authenticateAsToken`） | 自定义凭证 → `CompositeToken` |
| 刷新 | starter，位于 `cosec.authentication.login.refresh.path`（需 `MembershipRefresh` bean 或 `cosec.jwt.session.memberships-on-refresh=from-token`）；未配置时由应用基于 `RefreshTokenAuthentication` 提供 | `{"accessToken": "...", "refreshToken": "..."}` → `CompositeToken` |
| 登出 | starter，位于 `cosec.authentication.login.logout.path`；未配置时由应用提供（`TokenRevoker.revoke(accessToken)`，访问令牌过期后用 `revoke(compositeToken)`） | 内置路由：令牌对 → `204`（结束服务端会话） |
| 租户/应用切换 | 应用（`SwitchTenantAuthentication`，基于活跃会话的令牌对） | `Authorization` 头携带当前访问令牌 + 请求体携带令牌对（`accessToken`、`refreshToken`）与自定义字段 → `CompositeToken` |

`CompositeToken` 严格序列化为 `{"accessToken":"<jwt>","refreshToken":"<jwt>"}`。应用可在登录响应中附加字段（客户端须忽略未知字段），但发回刷新与登出路由时**只能**发送令牌对，否则返回 `400 invalid-request`。`cosec-fetcher` 仅保留 `accessToken` 与 `refreshToken`。

**内置刷新路由的应答**（所有响应均带 `Cache-Control: no-store`）：

| 请求 / 结果 | 状态码 | 响应体 |
|---|---|---|
| `POST`、`Content-Type: application/json`、精确令牌对、≤ 32 KiB | `200` | `CompositeToken` |
| 多余/缺失/空字段、错误媒体类型、> 32 KiB、非法 JSON | `400` | `invalid-request` |
| 会话寿命到期（`cosec.jwt.session.lifetime`）或刷新令牌过期 | `401` | `token-expired`：重新登录 |
| 会话已结束（登出或令牌对重放） | `401` | `token-revoked`：重新登录 |
| 令牌对无效、无会话或不配对 | `401` | `token-invalid`：重新登录 |
| 吊销或会话存储不可用（未签发新令牌） | `503` | `unavailable`：保留令牌对稍后重试 |
| 其他异常 | `500` | `internal-error`：保留令牌对 |

非令牌响应体均采用标准 [problem 格式](#on-this-problem-type-a-client-does-this)（`requestId` 与 `CoSec-Request-Id` 一致，不含 `traceId`）。内置登出路由在结束会话或会话早已结束时均返回 `204`（支持幂等重试），其余错误与上表一致（`400`/`401`/`503`/`500`）。

由于内置路由仅从 JSON 请求体读取凭证且不写 Cookie，不存在 CSRF 风险。网关不提供这两个路由（在网关配置路径会导致启动失败），应由网关后的签发服务承载。自定义刷新路由请按同表映射 `RefreshTokenAuthentication` 异常：

| 抛出异常 | 响应 |
|---|---|
| `TokenExpiredException`、`TokenRevokedException`、其他 `TokenVerificationException`（`RefreshTokenMismatchException`、`DelegationUnsupportedException`） | `401`，对应上表 problem 类型 |
| `RevocationUnavailableException`、`SessionStoreUnavailableException` | `503`（未签发新令牌） |
| 其他异常 | `500` |

**登录与刷新必须允许匿名调用方访问。** 已过期的访问令牌会按匿名主体求值；若策略不允许匿名访问刷新路由，刷新请求自身将返回 `401 token-expired`。内置路由也不豁免于管道（文档拒绝它们时 starter 会记录 `WARN` 并在 `cosecLoginRoutes` 健康指示器告警）：

<<< @/examples/clients/documents/platform.json [documents/platform.json：客户端需要的路由的语句]

验证带过期访问令牌刷新（有/无放行语句）的场景：

<<< @/examples/clients/scenarios/refresh-is-permitted-to-an-expired-access-token.json [scenarios/refresh-is-permitted-to-an-expired-access-token.json]

<<< @/examples/clients/scenarios-closed/refresh-is-denied-without-a-statement.json [scenarios-closed/refresh-is-denied-without-a-statement.json，同一个请求，没有这条语句]

## 在这个 problem 类型下，客户端这样做 {#on-this-problem-type-a-client-does-this}

被拒绝的请求返回 `application/problem+json`，固定按序包含 `type`、`title`、`status`、`code`、`requestId`（及可选 `traceId`），不含其他字段（[响应与状态码](./web.md#responses-and-status-codes)）。请按 `code`（或 `type` 末尾段）分支判断，绝不按 `title`。小版本可能新增 problem 类型，客户端应对未知类型按 HTTP 状态码类别做默认处理：

| `code` | 状态码 | 含义 | 客户端动作 |
|---|---|---|---|
| `INVALID_REQUEST` | `400` | 请求格式有误：`CoSec-*` 头冲突、路径被拒或无法解析转发身份 | 客户端缺陷。不重试，不刷新 |
| `UNAUTHORIZED` | `401` | 无凭证，或匿名调用方声明了 `CoSec-Space-Id` | 登录（或检查是否正确发送了令牌） |
| `TOKEN_EXPIRED` | `401` | 访问令牌已过期 | 用令牌对刷新一次并重试原请求一次；若刷新返回 `401` 则重新登录 |
| `TOKEN_REVOKED` | `401` | 令牌或其主体已被吊销 | 重新登录（刷新无法恢复已结束会话） |
| `TOKEN_INVALID` | `401` | 凭证无效：签名/声明错误、把刷新令牌当访问令牌用、委托令牌，或提供者判定主体未知/已停用 | 重新登录（刷新无济于事） |
| `FORBIDDEN` | `403` | 已认证调用方被策略拒绝 | 不重试；除非后端刷新时重载成员关系，否则刷新通常无效。提示用户无权 |
| `SCOPE_REJECTED` | `403` | 应用不匹配、主体在目标空间无角色，或空间以 `(` 开头 | 不重试，绝不擅自切换空间（防止后续写入落入错误空间）。交由应用引导用户选择有角色的空间或重新登录目标应用，且不再发送被拒空间 |
| `TOO_MANY_REQUESTS` | `429` | 请求已放行，但匹配的[限流规则](../policies/rate-limiting.md)许可耗尽 | 等待 `Retry-After` 秒后重试。绝不视作登出（刷新路由亦然） |
| `UNAVAILABLE` | `503` | 无法作出决策（失败即拒绝） | 退避重试并保留会话。`503` 从不带 `Retry-After` |
| `INTERNAL_ERROR` | `500` | CoSec 未建模异常 | 不盲目重试；上报 `requestId` |

伴随的响应头：

- **`CoSec-Request-Id`**（所有响应均携带，包括 `400`）：合法客户端 id 原样回显，否则自动生成，与 problem 中的 `requestId` 一致。请记录以便关联审计与追踪。
- **`RateLimit-Limit`、`RateLimit-Remaining`、`RateLimit-Reset`**：出现在 `429` 以及消耗了许可的放行响应上；`Retry-After` 仅出现在 `429` 上且等于 `RateLimit-Reset`（[响应与响应头](../policies/rate-limiting.md#responses-and-headers)）。
- CoSec 不设置 `WWW-Authenticate`。

**公开路由收到过期令牌返回 `200`**（按匿名主体处理）。如需提前续期，读取令牌的 `exp` 声明主动刷新，而非等待 `401`。

## 自己渲染 problem 的宿主 {#a-host-that-renders-its-own-problems}

宿主可通过 `ProblemRenderer`（[Problem 渲染器](../architecture/extending.md#problem-renderer)）以自有目录格式渲染拒绝响应体，同时保留 CoSec 的状态码与响应头。**`cosec-fetcher` 仅通过 `type`（`https://cosec.ahoo.me/problems/<slug>`）识别 CoSec 拒绝**，且只在 `type` 匹配时读取 `code`。若宿主替换了 `type`：

- 所有 `401` 都会触发一次刷新（已吊销/无效令牌不会结束会话，匿名请求会白白刷新）；
- `onUnauthorized` 与 `onForbidden` 拿不到解析后的 problem，无法区分 `TOKEN_EXPIRED` 与 `TOKEN_REVOKED`，或 `FORBIDDEN` 与 `SCOPE_REJECTED`。

要保持客户端正常识别，请保留 CoSec 的 `type` 和 `code`，并将自有目录字段作为扩展成员附在旁边；若必须替换 `type`，请为客户端提供自定义状态处理逻辑。

## 轮换下的刷新 {#refreshing-under-rotation}

一个会话只有最新一对令牌可以刷新（[会话](./authentication.md#sessions)）：

- **对同一令牌对的所有副本串行刷新：** 共享存储的标签页、窗口与进程必须共用同一把锁，获锁后重读存储。两份副本并发独立刷新会触发重放检测并终止会话。
- **先持久化新令牌对再使用**，随后丢弃旧令牌对。
- **仅在轮换宽限期内重试超时刷新：** 刷新响应丢失时，在 `cosec.jwt.session.rotation-leeway`（默认 30 秒，服务端配置）内重发同一令牌对会返回当前代新对且不推进会话；超过宽限期再重发会终止所有标签页与设备上的整个会话。客户端重试窗口必须 ≤ 服务端宽限期，否则宁可不重试。
- **区分刷新结果：** 只有 `401` 表示会话结束（清除令牌对并重新登录）；`503`、网络错误、超时以及非 `401` 的 `4xx`（如 `429`、`400`）均**不是**会话终止信号，须保留令牌对。
- **尊重刷新令牌 `exp`：** 任何令牌都不会超过 `cosec.jwt.session.lifetime`；刷新令牌过期后直接跳过刷新。

**浏览器存储权衡：** `cosec-fetcher` 默认使用 `localStorage`，使所有标签页共享同一把锁与令牌对。同源上的任何脚本都能读取 `localStorage`（`sessionStorage` 或内存同样挡不住同源脚本，还会破坏跨标签页刷新协同）。保护令牌对的根本手段是严格的 Content-Security-Policy 与可信依赖。

## 客户端可以读取的声明 {#the-claims-a-client-may-read}

客户端无法校验 JWT 签名——声明仅用于界面展示与刷新时机判断，绝不作为权限依据（[令牌](./authentication.md#tokens)）：

| 声明 | 客户端可以用来 | 缺失时 |
|---|---|---|
| `exp` | 决定何时刷新。没有 `exp` 的令牌会被拒绝，所以它总是存在 | |
| `iat` | 令牌的签发时间 | |
| `sub` | 主体 id，用于显示或填充路径 | |
| `tenantId` | 租户，用于显示或填充路径 | 主体在默认租户；第一步登录得到的令牌不指明租户 |
| `aud` | 令牌所属的应用，一个字符串 | 令牌不属于任何应用：读不到应用文档 |
| `attributes` | 应用放在里面的显示数据 | 为空 |
| `roles`、`policies` | 不要用来判断用户能做什么：为空时不写，**`cosec.membership` 为 `"provider"` 时也不写**，变化要到下次登录或刷新才生效 | 不表示"没有角色" |
| `jti` | 一个 id | |
| `sid`、`auth_time` | 会话 id 和用户登录的时间（秒） | 不属于会话：这个令牌对永远不会被刷新 |
| `cosec.generation`、`cosec.token`、`cosec.membership`、`cosec.kind` | 不要用：客户端不能依赖它们 | |

刷新令牌只需读取 `exp`；其余声明仅供服务端使用。

## CoSec 请求头 {#the-cosec-request-headers}

均仅作为 HTTP 请求头发送（查询参数会被忽略，[应用与空间](./web.md#app-and-space)）：

| 请求头 | 发送内容 | 服务端行为 |
|---|---|---|
| `Authorization` | `Bearer <访问令牌>` | 凭证；刷新时携带过期令牌按匿名求值 |
| `CoSec-Space-Id` | 单值，仅用于已认证且主体在该空间持有角色的请求。**登录、刷新及任意无令牌请求切勿发送**（返回 `401`） | 匿名带空间 → `401`；无角色空间或以 `(` 开头 → `403 scope-rejected`；空或空白 → 默认空间 |
| `CoSec-Device-Id` | 单值，按安装实例稳定不变 | 对已认证请求记录，供策略与黑名单读取 |
| `CoSec-Request-Id` | 单值，1–64 位 `A-Z a-z 0-9 . _ -`，每请求更新 | 原样回显；非法值替换为自动生成 id |

重复发送冲突值（含 ASCII 空白与非空白并存）返回 `400 invalid-request`。没有任何请求头用于声明应用。

**源信任控制：** 仅向可信源（API 源与当前页面源）发送上述请求头，以及从令牌填充的 `{tenantId}`/`{ownerId}`。第三方分页链接、下载地址或回调绝不能收到凭证，其 `401` 也绝不能触发刷新或登出。`@ahoo-wang/cosec-fetcher` 默认开启此保护（`isTrusted`，默认 `sameOriginTrust`）。刷新、登出与租户切换的 `POST` 请求在发出前都会基于 `Fetcher` 的 `baseURL` 经过 `isTrusted` 校验，且绝不跟随重定向（防止 `307`/`308` 泄露请求体中的令牌对；CoSec 路由从不重定向）。使用独立 `Fetcher` 的刷新器或吊销器信任该 `Fetcher` 的 `baseURL`。

## 应用来自令牌 {#the-app-comes-from-the-token}

客户端不通过请求头选择应用：应用来自令牌的 `aud` 声明。服务于特定应用的宿主（`cosec.authorization.scope.app-id` 或网关路由 `cosec-app-id`）会以 `403 scope-rejected` 拒绝其他应用或无应用的令牌。如需切换到其他应用，调用应用的切换端点并保存新令牌对（[应用](./authentication.md#apps)）。

## 登出与切换 {#logout-and-switching}

- **登出先调服务端，再清本地：** 仅删除本地令牌对会让会话在过期前仍可刷新。调用登出端点（结束会话、若为切换会话则连同根登录一并结束并吊销访问令牌；`cosec-fetcher` 的 `JwtTokenManager.logout()` 会自动等待在途刷新完成并用最新令牌对执行两步操作），即便服务端未确认（`503`/`500`/网络错误）也清除本地令牌对并提示用户服务端会话可能存续至过期。仅当已知会话已经结束时才只执行本地清理（`cosec-react` 的 `signOut`，对应完整登出为带 `tokenManager` 的 `logout`）。
- **租户/应用切换返回新令牌对：** 像刷新一样出示当前令牌对（同时在 `Authorization` 中携带访问令牌），保存返回的新令牌对并丢弃旧对。切换要求活跃会话的当前代令牌对（或轮换宽限期内的上一代；更早代会吊销会话），保留登录 `auth_time`，且不推进原会话代数——因此响应丢失时重发切换是安全的（孤立会话随根登录结束）。遇到 `401 token-expired` 时先刷新一次再重试切换（区分访问令牌过期与会话寿命到期）；其他 `401` 终止会话，`503` 保留令牌对，其他业务拒绝保持会话不变。`cosec-fetcher` 的 `JwtTokenManager.switchTenant({ endpoint })`（配合 `CoSecTenantSwitcher`）在刷新锁内完整实现了上述流程。

## CORS {#cors}

CoSec 不设置 `Access-Control-*` 响应头。浏览器客户端需要应用声明 `CorsConfigurationSource` bean（WebMvc/WebFlux）或配置 `globalcors`（网关），以确保预检放行、拒绝响应带 CORS 头，并暴露 `CoSec-Request-Id`、`RateLimit-Limit`、`RateLimit-Remaining`、`RateLimit-Reset` 与 `Retry-After`（[CORS](./web.md#cors)）。浏览器在预期收到 `401` 处报网络错误，通常是因为拒绝响应缺少 CORS 头。

## 从 `@ahoo-wang/fetcher-cosec` 迁移 {#coming-from-ahoo-wang-fetcher-cosec}

CoSec 8 的 TypeScript 客户端包为 `@ahoo-wang/cosec-fetcher` 与 `@ahoo-wang/cosec-react`，取代 `@ahoo-wang/fetcher-cosec` 与 `@ahoo-wang/fetcher-react` 中的 CoSec hooks。搭配 `@ahoo-wang/fetcher` 6.1.x（≥ 6.1.1）或 8.x 安装（[fetcher 迁移指南](https://fetcher.ahoo.me/guides/integrations/cosec)）：

```bash
pnpm add @ahoo-wang/fetcher @ahoo-wang/fetcher-eventbus @ahoo-wang/fetcher-storage \
  @ahoo-wang/cosec-fetcher @ahoo-wang/cosec-react
```

当客户端需与服务端版本严格同步时，显式锁定对应的 CoSec 版本号（如 `@ahoo-wang/cosec-fetcher@8.1.2`）。更新 `package.json` 包名并将 hooks 导入从 `@ahoo-wang/fetcher-react` 改为 `@ahoo-wang/cosec-react`。行为变化如下：

| `@ahoo-wang/fetcher-cosec`（7.x） | `@ahoo-wang/cosec-fetcher`（8.x） |
|---|---|
| 向所有绝对 URL 发送令牌与 `CoSec-*` 头，并无条件替换 `{tenantId}`/`{ownerId}` | 仅向 `baseURL` 源与当前页面源发送（`isTrusted`，默认 `sameOriginTrust`）；额外源需显式放行。第三方 `401` 不触发刷新或登出 |
| 通过 `appId` 选项发送 `CoSec-App-Id` | 移除 `appId` 选项且不再发送 `CoSec-App-Id`：应用由令牌决定（[应用来自令牌](#the-app-comes-from-the-token)） |
| 遇到任意 `401` 即刷新 | 按 problem 类型处理：仅对 `token-expired`（或非 CoSec 无正文 `401`）刷新一次并重试；`unauthorized` 不刷新；`token-revoked`/`token-invalid` 不刷新并清除令牌对 |
| 任意刷新失败均结束会话 | 仅刷新路由返回 `401` 时结束会话（`400`/`403`/`404`/`429`/`5xx`/网络失败保留会话；可通过 `isRefreshRejected` 自定义；刷新超时 10 秒） |
| 所有 `403` 均交由 `onForbidden` | `403 scope-rejected` 交由 `onScopeRejected`（未提供时回退至 `onForbidden`），第二参数传入解析后的 problem |
| 在 `RefreshTokenError` 与 `RefreshUnavailableError` 上附加令牌对 | 所有错误均不携带令牌（刷新/登出错误仅保留原错误名与消息；上报自有请求错误前请清理 `exchange` 中的 `Authorization` 头） |

完整移除成员列表见各包 README。
