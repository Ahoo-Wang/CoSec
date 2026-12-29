---
title: "认证"
description: "CoSec 如何读取凭证，以及如何签发、刷新和吊销令牌、接受 API key、通过社交平台登录用户。"
---

# 认证 {#authentication}

面向构建受 CoSec 保护的应用登录与凭证侧的开发者。本页涵盖 JWT 令牌、认证器、已校验令牌缓存、角色与空间、成员关系、登录、会话、刷新、登出与吊销、API key、租户与租户切换、应用、社交登录以及在网关之后运行。所有配置项与默认值见[配置](../operations/configuration.md)。

## 令牌 {#tokens}

一次登录产生一个**组合令牌**：一个短期有效的访问令牌和一个较长期有效的刷新令牌，均为使用 `cosec.jwt.secret` 签名的 JWT（默认 HMAC-SHA256，可选 HMAC-SHA384/512）。开启 JWT 时（除 `cosec.pipeline.mode=gateway` 外默认开启），未配置密钥或密钥长度短于算法哈希长度会阻止启动：HMAC-SHA256 至少 32 字节（UTF-8），HMAC-SHA384 至少 48 字节，HMAC-SHA512 至少 64 字节（RFC 7518 §3.2）。

访问令牌携带主体声明，请求认证除吊销检查外无需额外查询：

| 声明 | 内容 |
|---|---|
| `jti` | 令牌 id，用于[吊销](#logout-and-revocation)。 |
| `sub` | 主体 id。 |
| `roles` | 角色 id，写作 `role` 或 `role@space`（[角色与空间](#roles-and-spaces)）。为空时省略。 |
| `policies` | 附加到主体的策略 id。为空时省略。 |
| `attributes` | 自定义主体属性（`subject.attributes.<name>`）。`apiKeyId` 保留给 [API key](#api-keys)：携带该键的令牌按 `token-invalid` 拒绝，`JwtTokenConverter` 亦拒绝签发。 |
| `tenantId` | 主体所属租户（[租户](#tenants)）。非字符串或非法租户 id（为空/空白、`*`、含 `:`、`/`、控制字符或超 128 字符）会使令牌无效。 |
| `aud` | 令牌所属应用（[应用](#apps)）：单个合法应用 id（字符串或单元素字符串数组，校验规则同 `tenantId`）。无应用时省略。 |
| `cosec.membership` | 成员关系来自 `MembershipProvider` 时写作 `"provider"` 以替代 `roles` 和 `policies`（[成员关系](#memberships)）。其余情况省略。 |
| `iat`、`exp` | 签发与过期时间。无 `exp` 的令牌被拒绝；`iat` 决定[吊销主体全部令牌](#revoking-every-token-of-a-principal)的生效范围。 |
| `sid`、`auth_time`、`cosec.generation` | [会话](#sessions)元数据：会话 id、登录时间（epoch 秒）和轮换代数。令牌对中两个令牌均携带。 |

刷新令牌仅包含自身的 `jti`、`iat`、`exp`、`cosec.token: "refresh"`、会话声明，以及指向配对访问令牌 `jti` 的 `sub`。令牌 id 由应用的 `IdGenerator` bean（如 CosId）或 `RandomIdGenerator` 生成（[Id](../architecture/extending.md#ids)）。有效期默认为 `cosec.jwt.token-validity.access`（10 分钟）与 `cosec.jwt.token-validity.refresh`（7 天），且不超过会话生命周期。调用 `toToken(subject, access, refresh)` 指定的有效期只能等于或短于配置值，不能更长——否则令牌会在吊销记录过期后复活，`JwtTokenConverter` 会拒绝签发并指明应调高的配置项。

核心令牌约束：

- **被拒令牌降级为匿名：** 过期、签名错误或已吊销的令牌按匿名主体求值，公开路径不受影响；若请求最终被拒，响应 `401` 并返回 `token-expired`、`token-revoked` 或 `token-invalid`（[响应与状态码](./web.md#responses-and-status-codes)）。
- **拒绝孤立代理项：** `sub`、`tenantId`、`jti`、`roles` 或 `policies` 中包含孤立 UTF-16 代理项（如 `"beta\uD800"`）的令牌在读取吊销前即按 `token-invalid` 拒绝（防止 Redis 键中 `?` 替换碰撞），`JwtTokenConverter` 也拒绝在含 `attributes` 在内的任何声明中签发它们。合法代理对（如 emoji）正常支持。
- **拒绝保留前缀 `(` 与空白 `sub`：** 缺少 `sub`/`jti`、空白 `sub` 或以 `(`（保留给 `(0)` 与 `(platform)`）开头的 `sub` 在请求与刷新路径上均为 `token-invalid`，`JwtTokenConverter` 亦拒绝签发。id 从不自动去空白（`" alice "` 与 `"alice"` 互异）。
- **刷新令牌不可用于请求认证：** 携带 `cosec.token`（刷新令牌写 `"refresh"`）的令牌在需要访问令牌的任何路径均为 `token-invalid`。只有 `TokenVerifier.refresh` 接受刷新令牌。
- **拒绝委托令牌：** 携带 [RFC 8693](https://www.rfc-editor.org/rfc/rfc8693) `act` 声明的令牌按 `token-invalid` 拒绝（拒绝时审计原因码为 `DELEGATION_UNSUPPORTED`，匿名放行时记录在 `subject.rejected`），因为 CoSec 不评估委托。`may_act` 会被忽略。

## 认证器 {#authenticators}

管道提取凭证后交由单一 `Authenticator` bean 认证。starter 默认装配 `CompositeAuthenticator`，组合以下两者：

- **`TokenAuthenticator`：** 使用 `TokenVerifier` bean（未自定义时为 CoSec 的 `JwtTokenVerifier`，刷新与登出共用同一 bean）校验令牌，再经 `RevocationReader` 检查吊销。`JwtTokenVerifier` 容忍 `iat`/`nbf` 超前本机时钟不超过 `cosec.authentication.revocation.skew`（5 秒），超出按 `token-invalid` 拒绝；`exp` 不留时钟偏差余量。手动构造时使用 `JwtTokenVerifier(signing, skew)`，传入 `JwtSigning`（`JwtSigning.hmac256(secret)`、`hmac384`、`hmac512`）。CoSec 不提供跳过签名校验读取声明的 API。
  - 存在 `TokenVerifier` bean 或 `cosec.jwt.secret` 时即启用令牌认证。仅声明自定义 `TokenVerifier` 而无密钥时，可校验外部签发方令牌（不装配登录/刷新路由与转换器），但仍需 `RevocationReader` bean 或 `cosec-cocache`。两者均无（`cosec.jwt.enabled=false`）时，携带令牌的请求返回 `token-invalid`。
  - **自定义 `TokenVerifier` bean 视作外部签发方**（即使内部包装了 `JwtTokenVerifier`）：其令牌凭证方式记为 `token`，无会话（不可切换租户，网关后不转发会话），且不具备 [break-glass](../guide/security-model.md#break-glass)。只有 CoSec 自带的 `JwtTokenVerifier` 支持会话与 break-glass。
  - **JWS `crit` 头：** 签名验证通过后，`JwtTokenVerifier` 在管道、刷新、租户切换与登出路径上均会检查访问令牌和刷新令牌的 `crit` 头。CoSec 当前不理解任何关键头参数：列出任意参数即以 `503` `unavailable`（`TokenNotUnderstoodException`）拒绝，提示客户端保留会话待升级后重试；格式错误（非数组、空数组、重复名、头中缺失或 JOSE 已注册参数）返回 `401` `token-invalid`；未列于 `crit` 的扩展头会被忽略。自定义刷新/登出/租户切换端点及自定义 `TokenVerifier` 同样必须将未知 `crit` 映射为 `TokenNotUnderstoodException` / `503`（而非 `401`），并捕获底层 JWT 库对未知 `crit` 的异常。
  - 请求路径上，CoSec 的 `JwtTokenVerifier` 会启用[已校验令牌缓存](#the-verified-token-cache)。
- **`ApiKeyAuthenticator`：** 仅在 `cosec.api-key.enabled=true` 时启用（[API key](#api-keys)）。

启用 API key 且请求携带 API key 请求头时，仅按该 key 认证——被拒的 key 绝不回退到同一请求中的令牌。

**令牌提取顺序：**

1. `Authorization` 请求头（可选精确前缀 `Bearer `，由 CoSec 校验器剥离）。
2. `authorization` 查询参数（仅 `cosec.pipeline.allow-query-token=true` 时启用；默认关闭以防 URL 泄露至访问日志和 `Referer`）。
3. `authorization` Cookie（仅 `cosec.pipeline.allow-cookie-token=true` 时启用；默认关闭，因为浏览器跨站自动携带 Cookie 且 CoSec 不提供 CSRF 防护——开启时须自行配合 `SameSite` 及防伪令牌或 `Origin` 校验）。

空白值会被跳过。API key 仅从 `cosec.pipeline.api-key-header`（默认 `X-API-Key`）读取。

**失败处理：** 认证器抛异常、返回 `AuthnResult.Unavailable` 或超出认证超时（`cosec.pipeline.timeout` 的 20 %，默认 1 秒）时返回 `503`。唯一例外是请求校验期间吊销存储不可读：默认接受已校验令牌，除非开启 `cosec.authentication.revocation.fail-closed=true`（[登出与吊销](#logout-and-revocation)）。

如需替换 starter 的认证器，声明非阻塞 `suspend` `Authenticator` bean（[扩展 CoSec](../architecture/extending.md)）。

### 已校验令牌缓存 {#the-verified-token-cache}

验签与声明解析是请求认证的主要开销。在请求管道上，CoSec 的 `JwtTokenVerifier` 默认在内存中缓存已校验令牌（`cosec.authentication.token-cache.*`，[配置](../operations/configuration.md#authentication)）：

- **语义严格等价：** 缓存条目记录时间边界（`exp` 及 `iat`/`nbf` 偏差），仅在重新验签同样会成功的时间窗内命中；超出边界即回退重新验签。
- **键安全：** 以完整令牌（含签名）的 SHA-256 为键，不保存原始令牌，且只缓存校验通过的令牌。
- **始终执行吊销检查：** 无论缓存是否命中，每次请求都会执行吊销与保留属性检查。
- **仅限请求路径：** 刷新、租户切换、登出及自定义 `TokenVerifier` bean 不使用该缓存。
- **按堆推导容量：** 上限为 JVM 堆的 1/16，写入时按 `令牌长度 × 5 字节` 计重（2 GiB 堆上为 128 MiB，可容纳超过 16,384 个约 7.3 KB 的令牌；[由计算得出，而非配置](../operations/configuration.md#computed-not-configured)）。命中、未命中与淘汰均暴露为指标（[可观测性](../operations/observability.md)），启动摘要会打印状态（`token-cache=on (max-bytes=134217728)`）。

## 角色与空间 {#roles-and-spaces}

令牌中的角色写法为：

- `role` — 默认空间中的角色（不带 `CoSec-Space-Id` 的请求）；
- `role@space` — 仅在 `space` 中生效的角色（如 `admin@team-a`、`admin@team-b`）。

按字面精确匹配（不去空白、不折大小写）。畸形角色（角色或空间为空、多个 `@` 或 `role@*`）在任何空间均不生效。

- **角色绑定**严格按空间匹配：`CoSec-Space-Id: team-a` 只匹配 `…@team-a`，不带该头时只匹配无后缀角色（[角色权限](../policies/role-permissions.md)）。
- **条件**通过 `scope.roles` 读取当前空间角色，或通过 `subject.roles` 读取全空间角色（[条件中的角色](../guide/security-model.md#roles-in-conditions)）。

客户端通过 `CoSec-Space-Id` 选择的空间必须存在于主体的成员关系中，否则被拒。请仅在确认主体归属该空间后再签发 `role@space`。由于角色随令牌传递，移除角色在下次登录或下次[刷新](#refreshing-tokens)（配置了 `MembershipRefresh` 时，见[被移除的角色还能用多久](#how-long-a-removed-role-lives)）生效；需立即生效请[吊销主体全部令牌](#revoking-every-token-of-a-principal)或改用 `MembershipProvider`。

## 成员关系 {#memberships}

CoSec 将 `roles` 与 `policies` 读取为主体的**成员关系**（保持声明顺序；无 `tenantId` 时归属默认租户 `(0)`）。

**庞大或高频变化的成员关系：** 令牌可携带 `cosec.membership: "provider"` 替代 `roles` 和 `policies`，使管道在每次请求时按 `(tenant, principal)` 查询 `MembershipProvider` bean。为 `JwtTokenConverter` 配置 `membershipClaimLimit`（starter 默认不限）即可在超限时自动切换为该标记。刷新出的令牌会保留该标记，除非 `MembershipRefresh` 另有返回。

**实现与缓存提供者：** `MembershipProvider` 是非阻塞 `suspend` SPI，返回 `MembershipAnswer.Known`（`source = PROVIDER` 且携带 `active`）或 `MembershipAnswer.Unknown`，查找失败时抛异常。

- `InMemoryMembershipProvider` 适用于测试与本地开发（未注册主体返回 `Unknown`）。
- `cosec-cocache` 提供 `CoCacheMembershipProvider`，仅在**各实例本地内存**缓存 `MembershipLoader` 结果，绝不写入 Redis，防止其他进程篡改角色。成员关系变更时调用 `invalidate(tenant, principal)` 立即本地淘汰并通过 Redis 广播失效；条目亦在 [`cosec.authorization.membership.ttl`](../operations/configuration.md#authorization)（1 分钟）后过期。未知主体在本地固定缓存 5 秒（防止已删除成员的令牌打穿 loader）；失败或超时的加载从不缓存。声明 `MembershipLoader` bean 且无自定义 `MembershipProvider` 时，starter 会自动装配 `CoCacheMembershipProvider`，并将单次加载限制在成员关系超时内（`cosec.pipeline.timeout` 的 10 %）。同一主体只能取自声明或提供者之一，不可混用。

**未知或已停用即拒绝：** 若提供者返回 `Unknown` 或 `active = false`，带标记令牌或 [API key](#api-keys) 会被拒绝（按匿名求值，被拒返回 `401` `token-invalid`；决策事件将 `subject.rejected` 记为 `API_KEY_INVALID` 或 `TOKEN_INVALID` 并在 `subject.refused` 中指明主体与凭证）。停用主体会在调用 `invalidate` 或 TTL 过期后令其全部 API key 失效。自带声明的令牌不查询提供者，在过期或被[吊销](#revoking-every-token-of-a-principal)前一直有效。

**失败返回 `503`：** CoSec 绝不降级为“无成员关系”（以免绕过按角色绑定的 `DENY`）。以下情况返回 `503`：

- 凭证要求查询提供者但未注册 `MembershipProvider` bean；
- 提供者抛异常、返回非 `PROVIDER` 来源的结果，或超过成员关系超时（`cosec.pipeline.timeout` 的 10 %，默认 500 毫秒）；
- `cosec.membership` 值不是 `"provider"`，或与 `roles`/`policies` 并存。

## 登录 {#logging-in}

CoSec 不内置登录端点——由业务校验凭证，CoSec 负责签发令牌：

1. 为凭证类型 `C` 实现 `Authentication<C>`（`me.ahoo.cosec.login`，由 `cosec-login` 提供）并声明为 bean，返回 `TokenSubject`（`me.ahoo.cosec.login.token`）。starter 按 `credentialsType` 自动注册。
2. 在登录端点中调用 `TokenCompositeAuthentication.authenticateAsToken(credentials)`（`suspend`），它会按精确类型或唯一父类型分发（存在多个父类型候选时直接失败），返回 `CompositeToken`。

```kotlin
data class PasswordCredentials(val username: String, val password: String) : LoginCredentials

@Component
class PasswordAuthentication(private val users: UserService) :
    Authentication<PasswordCredentials> {
    override val credentialsType = PasswordCredentials::class.java

    override suspend fun authenticate(credentials: PasswordCredentials): TokenSubject {
        val user = users.verify(credentials.username, credentials.password)
        return TokenSubject(id = user.id, kind = Kind.PERSON, app = "order", roles = user.rolesIn("order"))
    }
}

@RestController
class LoginController(private val authentication: TokenCompositeAuthentication) {
    @PostMapping("/auth/login")
    suspend fun login(@RequestBody credentials: PasswordCredentials): CompositeToken =
        authentication.authenticateAsToken(credentials)
}
```

- **必填 `kind`（`Identity.Credential.Kind`）：** 人类登录声明为 `Kind.PERSON`，机器/服务账号声明为工作负载类型。工作负载从不审批控制面变更、非信任根、无 break-glass。CoSec 将其写入 `cosec.kind` 并在刷新和租户切换时保持不变（无论钩子返回什么）。缺少 `cosec.kind` 的令牌按工作负载读取（刷新亦然），直至重新登录。`TokenSubject` 中 `tenant` 位于 `app` 之前，建议 `id` 之后的参数全部命名传参。
- **非阻塞与异常处理：** `authenticate` 通过抛异常拒绝登录，失败或调用方取消时绝不签发令牌。阻塞式用户存储（如 JDBC）请包在 `runInterruptible(myDispatcher) { ... }` 中。Spring MVC 的 `suspend` 控制器需引入 `kotlinx-coroutines-reactor`（或使用 `runBlocking { ... }`）。
- **配置与会话：** `cosec.authentication.login.enabled`（默认开启）仅控制登录 bean、社交登录及 starter 提供的刷新/登出路由（配置了路由路径而登录关闭时启动失败），不影响管道认证。登录路径需通过 `Anyone` 绑定允许匿名访问（[快速开始](../guide/quick-start.md#write-a-first-policy)）。`authenticateAsToken` 会开启[会话](#sessions)；直接调用 `TokenConverter.toToken(subject)` 签发的令牌对不在会话内且不可刷新，手动签发可刷新令牌对请先绑定会话：`converter.toToken(subject.inSession(tokenFamilies.start(tenant, principal)))`。非 Spring 环境可通过 `TokenCompositeAuthentication.of(authentications, tokenConverter, tokenFamilies)` 构造。

### 只签发令牌的服务 {#a-service-that-only-issues-tokens}

若服务只负责登录与签发令牌、不执行业务策略，注意各开关的实际效果：

| 配置 | 行为 |
|---|---|
| `cosec.enabled=false` | 关闭所有 CoSec bean，包括 `TokenConverter`、`TokenVerifier` 和 `TokenCompositeAuthentication`（登录控制器会启动失败）。 |
| `cosec.jwt.enabled=false` | 关闭 JWT 签发、校验与吊销（不注册 `TokenConverter`）。 |
| `cosec.pipeline.mode=gateway` + `cosec.jwt.enabled=true` | 登录与签发可用且无需策略文档。**会无条件信任任意 `CoSec-Identity` 头**，仅限置于 CoSec 网关之后（[网关之后的服务](./web.md#services-behind-the-gateway)）。 |
| 默认 `enforce` + 全放行平台文档 | 登录、签发与令牌校验均可用，策略评估全部放行（冲突 `CoSec-*` 仍返回 `400`，匿名空间声明返回 `401`）。需要 Redis 与已发布文档（发布前返回 `503`）。 |

两种可行方案均需吊销存储（`cosec-cocache` 或自定义 bean，[登出与吊销](#logout-and-revocation)）。面向公网的签发服务可发布以下平台文档（[快速开始](../guide/quick-start.md#publish-the-platform-document)）且不引入 `cosec-control`：

<<< @/examples/token-issuer/documents/platform.json [documents/platform.json]

（[`wiki/examples/token-issuer`](https://github.com/Ahoo-Wang/CoSec/tree/main/wiki/examples/token-issuer/scenarios) 中的场景验证了匿名与已认证请求均放行。）反向场景——仅校验外部签发方令牌的服务——见[资源服务](../scenarios/resource-server.md)。

## 会话 {#sessions}

每次登录开启一个**会话**（令牌族），带有 `sid`、`auth_time`（登录时间）和 `cosec.generation`，并写入访问与刷新令牌。会话存储在 Redis 的 `<cosec.key-prefix>:token:family:<sid>`（[存储](../operations/storage.md#redis-keys)），TTL 取剩余会话寿命与刷新令牌有效期中较短者（结束的会话改为标记状态并保留同等时长）。会话仅在登录、租户切换、刷新与登出时访问，普通请求不读取。

- **单主体单租户最多 64 个会话：** 固定保留最近开始的 64 个会话；超出时淘汰最早开始的会话（无论活跃、已登出还是已结束），被淘汰会话下次刷新返回 `401 token-invalid`，其访问令牌在过期前仍有效。登录频次请通过[限流](../policies/rate-limiting.md)控制。
- **轮换与重试宽限期：** 只有当前一代可推进会话。在推进后的 `cosec.jwt.session.rotation-leeway`（默认 30 秒，固定窗口）内出示刚被替换的令牌对，会返回当前一代的新令牌对且不再次推进会话，兼容网络丢包与多标签页并发刷新。请将宽限期设为覆盖客户端超时加一次重试（窗口期内持有被替换对的一方可反复换取新对）。
- **重放检测：** 出示更早一代或在宽限期过后出示被替换对，会立即吊销整个会话，此后该会话所有刷新均返回 `token-revoked`（宽限期内发出的副本在宽限期后二次刷新时同样会被捕获）。
- **绝对寿命：** 会话自登录起最长持续 `cosec.jwt.session.lifetime`（30 天），且每次刷新须在 `cosec.jwt.token-validity.refresh`（7 天）到期前完成；任何令牌都不会长于所属会话。
- **短访问令牌与失败即拒绝：** 因请求路径不读会话，旧代访问令牌在 `exp` 前仍有效，请保持 `cosec.jwt.token-validity.access` 较短或主动[吊销](#logout-and-revocation)。会话存储不可读写时失败即拒绝（`503`）；未知会话返回 `401 token-invalid`。

## 刷新令牌 {#refreshing-tokens}

`TokenVerifier.refresh(compositeToken)` 会校验：

- 刷新令牌签名有效、未过期且携带 `cosec.token: "refresh"`（传入访问令牌会被拒绝）；
- 访问令牌（允许已过期）由同一密钥有效签名；
- 两者配对一致：刷新令牌 `sub` 等于访问令牌 `jti`，共享 `iat` 与会话声明，且均非委托令牌（否则抛 `DelegationUnsupportedException`）。

校验失败抛出 `TokenVerificationException`（不配对时抛出子类 `RefreshTokenMismatchException`）。

**starter 提供的刷新路由。** 在 WebMvc 或 WebFlux 上配置 `cosec.authentication.login.refresh.path`（需开启登录与 JWT；Spring Cloud Gateway 不支持）即可启用内置刷新端点（[协议详情](./clients.md#what-your-application-serves)）：

- 若你声明了 `RefreshTokenAuthentication<RefreshTokenCredentials>` bean，则直接使用它（优先于 `MembershipRefresh` bean；基于自定义凭证子类的 `RefreshTokenAuthentication` 不能挂载到 starter 路由，同时配置路径会启动失败）。
- 否则使用默认 `RefreshTokenAuthentication`，优先挂载你的 `MembershipRefresh<RefreshTokenCredentials>` bean；若无该 bean，则须显式声明 `cosec.jwt.session.memberships-on-refresh=from-token`（[见下](#how-long-a-removed-role-lives)）。
- 刷新请求携带已过期的访问令牌，策略必须放行该路径的匿名访问（文档拒绝内置刷新路由时 starter 会记录 `WARN`）。

**自定义刷新端点。** 将 `RefreshTokenAuthentication` 声明为 bean，经 `TokenCompositeAuthentication` 认证 `RefreshTokenCredentials`。它会非阻塞完成令牌对校验、吊销检查、`MembershipRefresh` 钩子执行、`TokenFamilies` 轮换与新令牌签发：

```kotlin
@Bean
fun refreshTokenAuthentication(
    tokenVerifier: TokenVerifier,
    tokenRevocation: TokenRevocation,
    tokenFamilies: TokenFamilies,
) = RefreshTokenAuthentication(tokenVerifier, tokenRevocation, tokenFamilies, MembershipRefresh.CLAIMS)

data class RefreshCredentials(override val accessToken: String, override val refreshToken: String) :
    RefreshTokenCredentials

@PostMapping("/auth/refresh")
suspend fun refresh(@RequestBody credentials: RefreshCredentials): CompositeToken =
    authentication.authenticateAsToken(credentials)
```

自定义端点的错误映射：

- `TokenRevokedException`（会话已结束/重放）→ `401` `token-revoked`
- `TokenExpiredException`（刷新令牌或会话寿命已过期）→ `401` `token-expired`
- `TokenVerificationException`（无效或无会话的令牌对）→ `401` `token-invalid`
- `RevocationUnavailableException` / `SessionStoreUnavailableException` → `503` `unavailable`（不终止客户端会话；写入轮换失败由宽限期重试兜底）
- 其他异常 → `500` `internal-error`

`MembershipRefresh.CLAIMS` 沿用旧令牌声明（`RefreshTokenAuthentication` 无默认值）。如需刷新时重新查询角色与策略，传入自定义 `MembershipRefresh` 回调（返回 `null` 保留旧声明；返回不同应用抛出 `IllegalArgumentException` / `500`；抛出 `TokenVerificationException` 或 `TokenRevokedException` 返回 `401` 且不消耗代数）：

```kotlin
@Bean
fun refreshTokenAuthentication(
    tokenVerifier: TokenVerifier,
    tokenRevocation: TokenRevocation,
    tokenFamilies: TokenFamilies,
    users: Users,
) = RefreshTokenAuthentication(tokenVerifier, tokenRevocation, tokenFamilies) { token, _ ->
    val user = users.active(token.principal) ?: throw TokenRevokedException("User [${token.principal}] is disabled.")
    TenantMembership(roles = user.rolesIn(token.tenant, token.app))
}
```

如需在钩子中读取额外请求字段（如受信任设备 id）且避免强转，可定义自定义 `RefreshTokenCredentials` 子类并传入 `RefreshTokenAuthentication`：

```kotlin
data class Renew(
    override val accessToken: String,
    override val refreshToken: String,
    val deviceId: String,
) : RefreshTokenCredentials

@Bean
fun refreshTokenAuthentication(
    tokenVerifier: TokenVerifier,
    tokenRevocation: TokenRevocation,
    tokenFamilies: TokenFamilies,
    devices: TrustedDevices,
) = RefreshTokenAuthentication(tokenVerifier, tokenRevocation, tokenFamilies, Renew::class.java) { token, renew ->
    if (!devices.trusts(token.principal, renew.deviceId)) {
        throw TokenVerificationException("Sign in again on this device.")
    }
    null
}

@PostMapping("/auth/refresh")
suspend fun refresh(@RequestBody pair: CompositeToken, security: SecurityContext): CompositeToken =
    authentication.authenticateAsToken(Renew(pair.accessToken, pair.refreshToken, security.deviceId))
```

在 WebFlux 上请通过 `exchange.requireSecurityContext()` 获取上下文，而非 Spring MVC 的 `SecurityContext` 参数。

## 被移除的角色还能用多久 {#how-long-a-removed-role-lives}

当成员关系（`roles` 与 `policies` 声明）随令牌携带时，刷新策略决定了被移除的角色或附加策略还能继续生效多久。启用 `cosec.authentication.login.refresh.path` 且未声明 `MembershipRefresh<RefreshTokenCredentials>` bean 的宿主，在显式写明选择前拒绝启动：

| 配置方式 | 被移除的角色或附加策略何时失效 | 配置位置 |
|---|---|---|
| 声明 `MembershipRefresh<RefreshTokenCredentials>` bean 重新查询当前角色与附加策略 | 下次刷新时：最长不超过 `cosec.jwt.token-validity.access`（10 分钟） | 该 bean |
| 刷新时保留旧令牌的成员关系 | 下次登录时：若在 `cosec.jwt.token-validity.refresh`（7 天）内持续刷新，最长可达 `cosec.jwt.session.lifetime`（30 天） | `cosec.jwt.session.memberships-on-refresh=from-token`（`COSEC_JWT_SESSION_MEMBERSHIPSONREFRESH`） |
| 手动构造 `RefreshTokenAuthentication` | 取决于传入的 `MembershipRefresh`（`MembershipRefresh.CLAIMS` 同上一行） | 业务代码（无默认值） |

`cosec.jwt.session.memberships-on-refresh` 设为其他任意值（包括空值与 `true`）均会导致启动失败。设为 `from-token` 时，启动日志会打印一行 `INFO` 说明对应的会话寿命；使用 bean 时无额外日志。不提供刷新路由的宿主（网关、`gateway` 模式服务、关闭登录的服务）不受此检查约束。

无论采用哪种方式，[`TokenRevoker.revokeSubject`](#revoking-every-token-of-a-principal) 都能令主体的全部令牌立即失效。

## 登出与吊销 {#logout-and-revocation}

开启 JWT 时吊销始终开启且无关闭开关，需要 `cosec-cocache` 或自定义 `TokenStore`、`RevocationReader`、`TokenFamilyStore` bean（缺任一即启动失败）。只校验外部签发方令牌的服务必须连接**签发方**的吊销存储（[资源服务](../scenarios/resource-server.md)）。`RevocationReader.NONE` 仅适用于永不吊销的令牌，启动时会记录 `WARN`。

**starter 提供的登出路由：** 配置 `cosec.authentication.login.logout.path`（WebMvc 或 WebFlux，不支持网关）并在策略中允许匿名 `POST`。它接收 `CompositeToken` 请求体（访问令牌可已过期），会话结束或早已结束均返回 `204`，请求体畸形返回 `400`，令牌对无效或刷新令牌过期返回 `401`，存储异常返回 `503`。

**自定义登出端点：** 调用 `TokenRevoker.revoke(accessToken)`（访问令牌可能过期时调用 `TokenRevoker.revoke(compositeToken)`，按配对校验刷新令牌），均为非阻塞 `suspend` 函数：

- 校验令牌、若为切换会话则先结束根登录会话（[切换租户和应用](#switching-tenant-and-app)）、再结束当前会话，并将访问令牌 `jti` 写入 Redis（保留时长为刷新令牌有效期）。
- 将 `TokenRevokedException` 视作幂等成功（`204`）；将 `SessionStoreUnavailableException` 映射为 `503`，让客户端保留令牌对重试。
- 此后该访问令牌在所有实例均被拒为 `token-revoked`，且该会话任何令牌对（含早期副本）均不可再刷新。更早一代的访问令牌有效至 `exp`；用户其他会话不受影响，需全部终止请调用 [`revokeSubject`](#revoking-every-token-of-a-principal)。

**运行时吊销检查特性：**

- **本地“未吊销”缓存 ≤ 30 秒：** `cosec.authentication.revocation.cache.local-max-age` 仅可缩短该上限。经 `TokenRevoker` 吊销会立即向全部实例广播失效；若失效消息丢失或外部直接写入 Redis，实例最多在 30 秒内继续接受该令牌。
- **请求校验期间 Redis 不可读（已写明的例外）：** 若吊销存储不可达或超出吊销读取超时（认证超时的 30 %，默认 300 毫秒），`TokenAuthenticator` 默认放行已验签令牌，计数 `cosec.revocation.unchecked`（[指标](../operations/observability.md#metrics)）并以最多每 10 秒一次的频率记录 `WARN`（[两个已写明的例外](../guide/security-model.md#the-two-documented-exceptions)）。请保持访问令牌短期有效，或开启 `cosec.authentication.revocation.fail-closed=true` 改为返回 `503`。手动构造 `TokenAuthenticator` 须显式传入第三参数 `acceptUnavailableRevocations`（无默认值）；自定义 `RevocationReader` 须自行限定超时，超过认证超时无论 `fail-closed` 如何均返回 `503`（[认证器](../architecture/extending.md#authenticators)）。
- **刷新期间 Redis 不可读始终失败即拒绝：** `RefreshTokenAuthentication` 在吊销不可读时绝不签发新令牌，而是抛出 `RevocationUnavailableException`（`503`）。
- **其他错误一律返回 `503`：** 损坏的吊销记录或自定义 `RevocationReader` 异常绝不会放行令牌。

### 吊销主体的全部令牌 {#revoking-every-token-of-a-principal}

调用 `TokenRevoker.revokeSubject(tenant, principal, issuedBefore)`（`issuedBefore` 默认当前时间，默认租户为 `(0)`），即可吊销该主体在该租户中 `iat` 早于 `issuedBefore` 的全部访问与刷新令牌：

- 与 `issuedBefore` 同一整秒及之后 `cosec.authentication.revocation.skew`（5 秒）内签发的令牌在请求与刷新时同样被拒（防范签发方时钟偏快）；不带 `iat` 的令牌一律被拒。窗口内重新登录的用户需再次登录。
- 记录在 `issuedBefore` 之后保留 `max(访问有效期, 刷新有效期) + skew`；并发传入更早时间戳不会缩短保留期。
- 复用同一吊销存储（自定义 `TokenStore` 未实现时抛 `UnsupportedOperationException`；存储失败抛 `SessionStoreUnavailableException` → `503`），并遵循相同的 30 秒本地缓存与请求/刷新可用性规则。

## 在管道之外验证令牌 {#verifying-a-token-outside-the-pipeline}

优先将携带令牌的入口（内部端口、WebSocket 握手）接入 `Pipeline.evaluate`（[适配器之外的管道](../architecture/extending.md#pipeline-outside-the-adapters)）。必须手动验证令牌时，需**同时**调用 `TokenVerifier.verify` 与 `TokenRevocation.check`（仅调用前者会放行已吊销令牌）：

```kotlin
suspend fun principalOf(token: String): String? = try {
    val verified = verifier.verify(token)
    revocation.check(verified)
    verified.principal
} catch (_: TokenVerificationException) {   // 过期、无效、委托，以及 TokenRevokedException
    null
} catch (_: RevocationUnavailableException) {
    null
}
```

`TokenRevocation`（`me.ahoo.cosec.runtime.token`，开启 JWT 时自动注册）复用管道的读取器与时钟偏差。请显式决定如何处理 `RevocationUnavailableException`（如上拒绝最安全，切勿在宽泛的 `catch (Exception)` 中吞掉它）。注意这两步不会校验 `VerifiedToken.app`、解析成员关系或评估策略。

## API key {#api-keys}

配置 `cosec.api-key.enabled=true`（默认关闭；仅接受严格的 `true`/`false`）即可为机器客户端启用经 `cosec.pipeline.api-key-header`（默认 `X-API-Key`）认证的 API key。

**key 只收窄主体权限，自身绝不授予权限：** API key 的成员关系来自其主体的 [`MembershipProvider`](#memberships)，且必须显式声明角色上限（`roles`）或 `uncapped: true`：

| key 配置 | 生效权限 |
|---|---|
| `uncapped: true` | 主体拥有的全部权限（角色、附加策略、主体绑定）。 |
| `roles: [billing, auditor@team-a]` | 仅主体所持有角色中的交集，按空间精确匹配。主体绑定与附加策略不授予任何权限，但它们的 `DENY` 仍生效。 |
| `roles: []` | 仅 `Anyone` 绑定授予的权限减去主体的 `DENY`（无角色、无附加/主体授予）。 |

API key 安全规则：

- **上限绝不解除 `DENY`：** 主体绑定与附加策略中的 `DENY` 对该主体的所有 key 均生效。
- **无 break-glass：** API key 永远无法获得 break-glass（[break-glass](../guide/security-model.md#break-glass)）。
- **属性：** API key 仅携带 `apiKeyId`（不带令牌 `attributes`）；针对 key 的 `DENY` 请基于角色或 `apiKeyId` 编写，而不要用带 `onMissing: nomatch` 的 `subject.attributes.*`。
- **拒绝与哈希：** 带 API key 的请求仅按该 key 认证（不回退到 JWT）。未知、已停用、已过期或提供者判定不存在/停用的 key 按匿名求值（被拒返回 `401` `token-invalid`），因此停用服务账号会同时停用其所有 key。CoSec 仅存储并比对 SHA-256 哈希（`ApiKeys.hash`）。
- **必须有 `MembershipProvider`：** 在 `enforce` 模式下，开启 `cosec.api-key.enabled=true` 而无 `MembershipProvider` bean 会阻止启动（添加 `cosec-cocache` + `MembershipLoader` 或自定义提供者）。`gateway` 模式服务不读取 key，无需提供者。

**内存存储（配置）：** 使用 `ApiKeys.generate()` 生成密钥并仅向客户端展示一次，配置中只保存 `ApiKeys.hash(key)`：

```yaml
cosec:
  api-key:
    enabled: true
    keys:
      - id: billing-sync
        hash: <key 的 SHA-256 十六进制值，来自 ApiKeys.hash(key)>
        principal-id: svc-billing
        tenant-id: acme
        app: order                        # key 所属应用；省略则不声明
        roles: [billing, billing-admin@eu]
        expires-at: 2027-01-01T00:00:00Z
      - id: billing-admin
        hash: <另一个 key 的 SHA-256 十六进制值>
        principal-id: svc-billing
        tenant-id: acme
        uncapped: true                    # 持有 svc-billing 的全部权限
```

每个配置 key 都必须具备唯一 `id`、唯一 64 位小写十六进制 `hash`、`principal-id`、`tenant-id`，以及 `roles` 与 `uncapped: true` **二选一**（出现 `policies`、`attributes` 等未知字段会启动失败）。代码中 `ApiKey` 对 `app` 和 `roles` 均无默认值。经过网关使用的 key 必须设置 `expires-at`，否则网关在转发身份的路由上会失败即拒绝返回 `500`（[转发身份](./web.md#forwarding-the-identity)）。轮换时先新增新 key、切换客户端后再移除旧 key。

**Redis 存储：** 设置 `cosec.api-key.store: redis`（需 `cosec-cocache`；存储在 `<cosec.key-prefix>:api-key`，默认 `cosec:api-key`）。管道经非阻塞 `RedisApiKeyReader` 读取；管理操作请在事件循环外通过阻塞式 `RedisApiKeyStore` bean 执行：

| 调用 | 效果 |
|---|---|
| `issue(apiKey)` | 生成 key，仅保存哈希，并返回明文一次（之后无法找回）。 |
| `save(hash, apiKey)` | 替换记录（如设 `enabled = false` 停用或更新 `roles`）。 |
| `revoke(hash)` | 立即删除该 key。 |

Redis API key 查询失败即拒绝（Redis 不可用时返回 `503`）。记录格式为 `format: 3`（`{"format":3,"id":…,"principalId":…,"tenantId":…,"app":…|null,"roles":[…]|null,"expiresAt":…|null,"enabled":…}`）；读取其他格式返回 `503`（旧记录请通过 `cosec-migrate api-keys` 转换，见[升级](../operations/upgrading.md#api-keys-narrow-and-memberships-decide)）。

**自定义存储：** 声明非阻塞 `ApiKeyReader` bean（读取失败抛异常）。开启 API key 但既无内置存储也无 `ApiKeyReader` 时启动失败。

## 租户 {#tenants}

`TokenSubject.tenant` 写入 `tenantId` 声明（省略归属默认租户 `(0)`）。非法 `tenantId`（非字符串、空/空白、`*`、含 `:`、`/`、控制字符或超 128 字符）为 `token-invalid` 且 `JwtTokenConverter` 拒绝签发；租户 id 非法的 API key 加载失败（`503`）。条件通过 `subject.tenant` 或 `scope.tenant` 读取。隔离边界见[租户隔离](../guide/security-model.md#tenant-isolation)。

### 切换租户和应用 {#switching-tenant-and-app}

两步登录（先认证身份再选择租户和应用）或后续切换租户/应用，使用 `SwitchTenantAuthentication`：传入 `TokenVerifier`、`TokenFamilies`、`TokenRevocation`、你的 `SwitchTenantCredentials` 类以及返回 `TenantMembership`（或 `TenantMembership.fromProvider()`）的 `TenantSwitch` 回调：

```kotlin
class SelectTenant(
    override val targetTenantId: String,
    override val targetAppId: String?,
    override val context: SecurityContext,
    override val accessToken: String,
    override val refreshToken: String,
) : SwitchTenantCredentials

@Bean
fun selectTenantAuthentication(
    tokenVerifier: TokenVerifier,
    families: TokenFamilies,
    revocation: TokenRevocation,
    members: Members,
    devices: TrustedDevices,
) = SwitchTenantAuthentication(tokenVerifier, families, revocation, SelectTenant::class.java) { credentials ->
    val app = requireNotNull(credentials.targetAppId) { "Name the app to work in." }
    val member = requireNotNull(members.find(credentials.context.principal.id, credentials.targetTenantId, app)) {
        "Not a member of this tenant's $app."
    }
    require(devices.trusts(credentials.context.principal.id, credentials.context.deviceId)) {
        "Sign in again on this device."
    }
    TenantMembership(roles = member.rolesIn(app), app = app)
}

@PostMapping("/auth/select/{tenant}/{app}")
suspend fun select(
    @PathVariable tenant: String,
    @PathVariable app: String,
    @RequestBody pair: CompositeToken,
    security: SecurityContext,
): CompositeToken =
    authentication.authenticateAsToken(SelectTenant(tenant, app, security, pair.accessToken, pair.refreshToken))
```

请求在 `Authorization` 中携带当前访问令牌，并在请求体携带完整令牌对（`{"accessToken": "...", "refreshToken": "..."}`）。设备信息直接取 `context.deviceId`（已由 CoSec 校验）。WebFlux 上请用 `exchange.requireSecurityContext()` 代替 Spring MVC 参数。

关键行为：

- **全新租户成员关系与应用控制：** 新令牌只包含目标租户及回调返回的 `TenantMembership`（不继承原租户的角色、策略或属性）。应用取 `TenantMembership.app`（省略时沿用原令牌应用）；`targetAppId` 仅是客户端请求意向。
- **绑定根会话：** 切换出的会话记录根登录会话并沿用原 `auth_time`（不延长登录寿命）。每次刷新或再切换都会校验并续期根会话；一旦根登录结束或被吊销，切换出的会话将在下次刷新或切换时返回 `401 token-revoked`（已有访问令牌有效至 `exp`）。自定义 `TokenFamilyStore` 必须持久化 `TokenFamily.root`。
- **登出切换会话会同时结束根登录：** 通过内置登出路由或 `TokenRevoker.revoke` 登出切换会话时，按条件先吊销根登录，再结束当前会话，最后记录 `jti`。任一步失败均返回 `503`（`SessionStoreUnavailableException`）以便客户端重试，绝不在根登录仍存活时报告成功。（若切换会话已被挤出 64 会话上限则无法定位根登录。）如需结束跨租户全部会话，请在目标租户中分别调用 [`revokeSubject`](#revoking-every-token-of-a-principal)。
- **进入回调前严格校验活跃会话：** `context` 必须来自 CoSec 管道对 CoSec JWT 会话的认证（API key 不可切换 → `token-invalid`），且请求体令牌对必须与请求访问令牌匹配并通过刷新级校验：
  - 严格检查吊销（`RevocationUnavailableException` / `SessionStoreUnavailableException` → `503`，即便当前请求本身在吊销不可用期间被放行）。
  - 会话必须仍存活（`TokenRevokedException` → `401 token-revoked`；寿命到期 → `TokenExpiredException` → `401 token-expired`）。
  - 令牌对必须是当前一代或处于轮换宽限期内（更早一代视为重放并吊销会话）。切换不推进原会话代数。
- **在网关之后：** `gateway` 模式服务可设置 `cosec.jwt.enabled=true` 并共享网关的 `cosec.jwt.secret`、`cosec.jwt.algorithm`、Redis 与 `cosec.key-prefix` 来承载租户切换（[网关之后的服务](./web.md#services-behind-the-gateway)）。

**测试切换。** 使用 `PermittedRequest.withToken`（`cosec-testkit`）基于同一内存 `TokenFamilies` 构造真实的管道 `SecurityContext`：

```kotlin
class SelectTenantTest {
    private val signing = JwtSigning.hmac256("test-secret-test-secret-test-secret")
    private val verifier = JwtTokenVerifier(signing)
    private val families = TokenFamilies(InMemoryTokenFamilyStore())
    private val revocation = TokenRevocation(RevocationReader.NONE)
    private val members = testMembers() // your own directory, alice a clerk of globex's order
    private val devices = testDevices() // alice trusts her "phone"
    private val login = TokenCompositeAuthentication.of(
        listOf(
            passwordAuthentication,
            SelectTenantConfiguration().selectTenantAuthentication(verifier, families, revocation, members, devices),
        ),
        JwtTokenConverter(IdGenerator { UUID.randomUUID().toString() }, signing),
        families,
    )

    @Test
    fun `a member of globex switches into it with the app she has there`() = runTest {
        val pair = login.authenticateAsToken(PasswordCredentials("alice", "secret"))
        val request = PermittedRequest.withToken(
            pair.accessToken,
            verifier,
            RevocationReader.NONE,
            headers = mapOf("CoSec-Device-Id" to listOf("phone")),
        )

        val switched = login.authenticateAsToken(
            SelectTenant("globex", "order", request, pair.accessToken, pair.refreshToken),
        )

        val token = verifier.verify(switched.accessToken)
        token.tenant.assert().isEqualTo("globex")
        token.app.assert().isEqualTo("order")
    }
}
```

`withToken` 按 CoSec 真实规则校验 `headers`（拒绝 `Authorization`、`X-API-Key`、`CoSec-Identity` 及冲突的 `CoSec-Device-Id`）。测试授权决策请使用 `PipelineFixture` 和 [`PolicyTestKit`](../policies/testing.md)。

## 应用 {#apps}

凭证归属单个应用：令牌的 `aud`（`TokenSubject.app`）或 API key 的 `app`。**客户端从不声明应用。** `ScopeResolver` 将凭证应用与宿主应用（`cosec.authorization.scope.app-id`，网关上为路由元数据 `cosec-app-id`）比对：

| 宿主应用 | 凭证应用 | 结果 |
|---|---|---|
| `order` | `order` | 在 `order` 中求值 |
| `order` | `billing` | 拒绝（`403` `scope-rejected`） |
| `order` | 未声明 | 拒绝（`403` `scope-rejected`） |
| 未配置 | `order` | 在 `order` 中求值 |
| 未配置 | 未声明 | 无应用，不读取应用文档 |

匿名请求继承宿主应用。多应用登录按应用分别签发仅含该应用角色的令牌；刷新保留应用；操作控制面的令牌指向 `cosec.control.app-id`。多值、非字符串或畸形 `aud`（空白、`*`、`:`、`/`、控制字符或超 128 字符）均为 `token-invalid`。

**使用 `MembershipProvider` 时的共享角色命名空间：** 因 `MembershipProvider` 仅按 `(tenant, principal)` 查询（不含应用，API key 亦然），提供者返回的 `admin` 角色会在每个定义了 `admin` 的应用中生效。多应用共用主体与提供者时，请为角色加应用前缀（如 `wms.admin`、`pos.admin`）。

**平台租户 `(platform)` 享有特权：** 只有 `(platform)` 主体可通过 break-glass 获得 `cosec:root`，或在控制面管理平台/应用文档（[break-glass](../guide/security-model.md#break-glass)）。绝不可由用户输入影响 `(platform)` 的签发。

## 社交登录 {#social-login}

引入 `cosec-social` 后，`SocialAuthentication` 通过 `cosec.authentication.login.social.registration.<name>`（`type`、client id、secret、redirect URI，[配置](../operations/configuration.md)）接入 [JustAuth](https://github.com/justauth/JustAuth) 提供方。自定义非 JustAuth 提供方不属于公开 SPI。

1. **发起登录（`socialAuthentication.authorize("<name>")`）：** 挂起调用返回 `SocialAuthorization(url, binding)`。OAuth `state` 与 `binding` 均为 `SecureRandom` 生成的 128 位随机数（绝不使用 `IdGenerator`）。通过 `Set-Cookie: <authorization.setCookie(path)>` 下发绑定 Cookie（`cosec_oauth_binding`，`HttpOnly; Secure; SameSite=Lax`，3 分钟有效且限定在回调路径）并重定向至 `url`。CoSec 通过 `cosec-cocache` 非阻塞客户端在 Redis 中保存 `state` 与 `SHA-256(binding)` 3 分钟（或自定义 `SocialStateStore` + JustAuth `AuthStateCache`）。
   - 单提供方并发发起上限为 64，全集群状态占用上限为 Redis 报告内存的 1/64（按每次登录 512 字节计，[存储](../operations/storage.md#redis-keys)）；超限立即抛 `SocialAuthenticationException`（请应答 `429` 或 `503`；内存上限拒绝最多每分钟记一条 `WARN`）。请在边缘对发起登录路由限流。
2. **处理回调：** 将回调查询参数（`code`、`state` 等）绑定为 `JustAuthCredentials("<name>", bindingCookieOrEmpty)` 并传入 `TokenCompositeAuthentication.authenticateAsToken`。CoSec 在联系提供方前以 `GETDEL` 原子消费 Redis 中的 `state`，并以恒定时间比对绑定值哈希，从而防御登录 CSRF（配置 `ignore-check-state: true` 会阻止启动）。单提供方回调并发上限为 64（运行在独立于发起线程的 16 线程调度器上，超限立即抛 `SocialAuthenticationException`）；请按 IP 对发起与回调路由同时限流（[限流](../policies/rate-limiting.md)）。
3. **映射主体（`SocialUserPrincipalConverter`）：** 默认的 `DirectSocialUserPrincipalConverter` 为 `cosec.authorization.scope.app-id`（无则为空）签发主体 id `<providerUserId>@<name>`，仅携带 `cosec_oauth_provider` 与 `cosec_oauth_user_id` 两个属性，且**无角色、策略或租户**（用户可在提供方随意修改的昵称、邮箱等资料不会进入签名声明）。如需映射本地账号与角色，声明自定义 `SocialUserPrincipalConverter` bean。仅提供方用户 id 为必填项（缺失用户名默认取用户 id，性别为 `UNKNOWN`，`rawInfo` 为空；缺少用户 id 抛出 `SocialAuthenticationException`）。

JustAuth 的阻塞 I/O 运行在各提供方隔离的 16 线程调度器上，而 Redis 状态操作以非阻塞方式挂起，因此可在事件循环等任意线程安全调用；慢提供方相互隔离，取消请求会中断调用。

## 网关之后 {#behind-a-gateway}

位于 CoSec 网关之后的服务可在信任网关与独立执行策略之间二选一（绝不信任未经校验的令牌）：

- **信任转发身份（`cosec.pipeline.mode=gateway`）：** 由网关完成认证、吊销检查与决策，并通过 `CoSec-Identity` 转发身份。服务无需密钥、文档或 Redis，除非自身签发令牌（需开启 `cosec.jwt.enabled=true` 并共享密钥与存储）。服务必须仅对网关可达（[网关之后的服务](./web.md#services-behind-the-gateway)）。
- **独立再次决策（默认 `enforce`）：** 在网关上开启 `cosec.gateway.identity.forward-authorization=true`，使通过校验的凭证转发至接收身份的路由（[转发身份](./web.md#forwarding-the-identity)）。服务与网关共享 `cosec.jwt.secret`、`cosec.jwt.algorithm`、Redis 与 `cosec.key-prefix`，各自配置 `cosec.authorization.scope.app-id` 与 `cosec.authorization.remote-ip.max-trusted-index`（计入网关，[信任边界](../guide/security-model.md#trust-boundaries)）。网关转发 `CoSec-Request-Id` 以关联审计记录。

**下一步：** 在自己的代码中请求决策，见[代码中的权限检查](./checks.md)。
