---
title: "扩展 CoSec"
description: "将自定义认证器、成员关系来源、属性提供者、决策监听器、限流器、存储和路由映射接入 8.x Pipeline。"
---

# 扩展 CoSec {#extending-cosec}

面向需要 CoSec 未内置行为的开发者。本页列出 8.x Pipeline 与控制面的所有扩展点、每个扩展点必须遵守的契约，以及 starter 如何装配它们。这些契约源于[架构不变量](./overview.md#invariants)：阻塞线程或隐藏失败的扩展会削弱每一次决策。

## 扩展点 {#extension-points}

使用 starter 时，声明 Spring Bean 即可扩展 CoSec：部分扩展点收集该类型的全部 Bean，其余接收单个 Bean 并替换 starter 默认实现（`@ConditionalOnMissingBean`）。不使用 Spring 时，可通过 `Pipeline.builder(authenticator, store)`（`memberships`、`attributes`、`listener`、`rateLimiter`、`ids`）构建 `Pipeline`，并在处理请求前调用 `awaitDocuments()`。构建器标为 `@ExperimentalCoSecApi`（[稳定性等级](#stability-levels)）；测试可通过 `PipelineFixture`（`cosec-testkit`）获取真实 Pipeline。

扩展点须使用 Kotlin 实现。数据面端口均为 `suspend` 函数且签名包含值类 id（`TenantId`、`AppId`、`PrincipalId`），在 JVM 上会生成带哈希后缀的方法名（如 `memberships-hPxUw84`），Java 无法声明。Java 应用可照常配置 starter、读取调用方并用 `checkMono`（WebFlux）或 `checkBlocking`（WebMvc）执行检查，但 SPI 实现需使用 Kotlin。公共与 SPI 签名中的时长、时刻与时钟统一采用 `java.time`（`KotlinTimeSignatureTest`）。

| 扩展点 | 模块、包 | 用途 | starter 装配方式 |
|---|---|---|---|
| `Authenticator` | `cosec-spi`，`spi.authn` | 支持其他凭证格式，或替换内置的令牌与 API key 认证。 | 单个 Bean，替换内置组合认证器 |
| `TokenVerifier` | `cosec-spi`，`spi.token` | 校验其他格式或签名方案的访问令牌与刷新令牌（纯计算，无 I/O）。 | 单个 Bean，替换 `JwtTokenVerifier` |
| `TokenStore`、`RevocationReader` | `cosec-spi`，`spi.token` | 在 Redis 之外存储与查询已吊销令牌。 | 各一个 Bean，替换 `CoCacheTokenStore` 及其读取器 |
| `TokenFamilyStore` | `cosec-spi`，`spi.token` | 在 Redis 之外保存刷新令牌会话。 | 单个 Bean，替换 `CoCacheTokenFamilyStore` |
| `TokenRevoker` | `cosec-spi`，`spi.token` | 自定义登出与按主体批量吊销逻辑。 | 单个 Bean，替换 `StoreTokenRevoker` |
| `ApiKeyReader` | `cosec-spi`，`spi.apikey` | 在内存或 Redis 之外查找 API key。 | 单个 Bean |
| `MembershipProvider` | `cosec-spi`，`spi.membership` | 为 API key 和带 provider 标记的令牌提供角色与附加策略，并报告主体是否存在及启用。 | 单个 Bean；启用 API key 时必需 |
| `MembershipLoader` | `cosec-cocache`，`cocache` | 为 `CoCacheMembershipProvider` 加载仅缓存在各实例内存中的成员关系（绝不写入 Redis）。 | 单个 Bean；无 `MembershipProvider` 时自动包装 |
| `AttributeProvider` | `cosec-spi`，`spi.attribute` | 为条件提供外部属性（`ext.<provider>.<name>`）。 | 全部 Bean |
| `AuditEventSink` | `cosec-spi`，`spi.audit` | 接收每次决策的扁平审计记录。 | 全部 Bean，包装为 `BEST_EFFORT` 监听器 |
| `RateLimiter` | `cosec-spi`，`spi.ratelimit` | 在 Redis 或本地内存之外计数限流许可。 | 单个 Bean，替换内置限流器 |
| `SnapshotDocumentStore` | `cosec-spi`，`spi.snapshot` | 在 Redis 之外存储策略文档。8.x 中为 `@ExperimentalCoSecApi`（规划了批量/全局条件读取）。 | 单个 Bean（未引入 `cosec-cocache` 时） |
| `IdGenerator` | `cosec-spi`，`spi.id` | 自定义请求 id、令牌 id 与变更 id 生成（`cosec-cosid` 适配 CosId 5）。 | 单个 Bean，替换 `RandomIdGenerator` |
| `SocialStateStore` | `cosec-spi`，`spi.social` | 在 Redis 之外存储一次性 OAuth state（`put` 存入绑定哈希，原子 `take`，均挂起）。内置 `InMemorySocialStateStore` 供测试与单实例使用。 | 单个 Bean，替换 `RedisSocialStateStore` |
| `Authentication` | `cosec-login`，`login` | 校验某类登录凭证并返回令牌主体；抛出异常表示拒绝。 | 全部 Bean，按支持的凭证类型分发 |
| `TenantSwitch` | `cosec-login`，`login.token` | 切换租户或应用时解析目标成员关系与应用（[切换租户和应用](../integration/authentication.md#switching-tenant-and-app)）；抛出异常拒绝。 | 无：将 `SwitchTenantAuthentication(tokenVerifier, tokenFamilies, tokenRevocation, YourCredentials::class.java, yourSwitch)` 声明为 `Authentication` Bean |
| `MembershipRefresh` | `cosec-login`，`login.token` | 刷新令牌时加载最新成员关系（[刷新令牌](../integration/authentication.md#refreshing-tokens)）。抛 `TokenVerificationException`（`401`）拒绝；其他异常返回 `500`；返回 `null` 保留原声明。 | 无：传入 `RefreshTokenAuthentication`；starter 的刷新路由接收 `MembershipRefresh<RefreshTokenCredentials>` Bean，否则除非设置 `cosec.jwt.session.memberships-on-refresh=from-token`，启动失败 |
| `TokenConverter` | `cosec-login`，`login.token` | 以其他格式签发令牌。 | 单个 Bean，替换 `JwtTokenConverter` |
| `SocialUserPrincipalConverter` | `cosec-social`，`social` | 将社交登录提供方的用户转换为你的主体。 | 单个 Bean，替换 `DirectSocialUserPrincipalConverter` |
| `BlacklistSource` | `cosec-runtime`，`runtime.attribute` | 报告被拦截的主体、客户端 IP 与设备。 | 单个 Bean，包装为 `BlacklistAttributeProvider` |
| `DecisionListener` | `cosec-runtime`，`runtime.event` | 观察每一次决策（审计、告警、分析）。 | 全部 Bean |
| `BridgeContextContributor` | `cosec-runtime`，`runtime.event` | 将线程本地上下文（日志、追踪）传入协程 Pipeline。 | 全部 Bean |
| `ProblemRenderer` | `cosec-runtime`，`runtime.http` | 使用宿主框架的 problem 目录渲染拒绝响应体（[Problem 渲染器](#problem-renderer)）。 | 单个 Bean，替换 CoSec 默认响应体（声明两个则启动失败） |
| `Headers`、`Cookies` | `cosec-runtime`，`runtime.http` | 从自定义传输层向 Pipeline 提供请求头与 Cookie（[管道在适配器之外](#pipeline-outside-the-adapters)）。 | 无：通过 `HttpFacts` 传给 `Pipeline.evaluate` |
| `ChangeListener` | `cosec-control`，`control.audit` | 观察或把关控制面变更。 | 全部 Bean（引入 `cosec-control` 时） |
| 路由映射 | `cosec-document`，`document.route` | 将 HTTP 路由映射为 `service:verb` 动作与类型化资源。 | `cosec.authorization.routes.location` |

所有包均位于 `me.ahoo.cosec` 之下。仅依赖模型与契约的端口位于 `cosec-spi`（附带内存实现 `InMemorySnapshotDocumentStore`、`InMemoryMembershipProvider`、`InMemoryApiKeyStore`）；依赖某层自身类型的端口（`DecisionListener`、`ChangeListener`）留在对应层。控制面存储（`ControlStore` 及 `spi.shadow` 端口）为 `@InternalCoSecApi`，不属于扩展点（[控制面存储](#control-store)）。

上表每个接口均带有 `@CoSecSpi`，由 `SpiMarkerTest` 守护。

Web 适配器调用 `RequestGate`（enforce 模式为 `Pipeline`，`gateway` 模式为 `IdentityGate`）。`RequestGate` 不是扩展点（`@SubclassOptInRequired(InternalCoSecApi::class)`），确保不会出现绕过 `StatusMapping` 的第二决策路径。登录层中的 `CompositeAuthentication`（`@Primary`）与 `TokenCompositeAuthentication` 也支持被自定义 Bean 替换；控制面授权 Bean 有意禁止替换，重复声明会导致启动失败。

如需向现成的 `cosec-gateway-server` 镜像挂载上述 SPI Bean 或 Spring Cloud Gateway 扩展（如自定义 `GatewayFilter`、`ReactorServiceInstanceLoadBalancer`）而不重建镜像，请通过[外部插件](../operations/deployment.md#external-plugins)挂载扩展 jar。网关扩展遵循[过滤器顺序](../integration/web.md#filter-order)，并按[访问安全上下文](../integration/web.md#accessing-the-security-context)读取已校验的 `SecurityContext`。

## 管道在适配器之外 {#pipeline-outside-the-adapters}

自定义传输层（内部端口、WebSocket 握手、自定义服务器）将请求读入 `HttpFacts` 后调用 `Pipeline.evaluate`。被拒绝的 `Outcome` 包含 `status`、`headers` 以及可用 `ProblemEncoder` 编码的 `problem`；放行的 `Outcome`（`proceed`）提供 `Outcome.security?.securityContext`，即 `AuthorizationChecker` 唯一接受的 `SecurityContext`（[代码中的权限检查](../integration/checks.md)）：

```kotlin
pipeline.evaluate(facts).use { outcome ->
    if (!outcome.proceed) {
        return respond(outcome.status, outcome.headers, outcome.problem?.let(ProblemEncoder::encode))
    }
    val security: SecurityContext = checkNotNull(outcome.security).securityContext
    val mayCancel = AuthorizationChecker(pipeline).check(security, "order:cancel", "order/42")
    handle(security, mayCancel)
} // 请求已结束：此后对 `security` 的检查均返回 false
```

关闭 `Outcome` 即结束该请求：之后对其 `SecurityContext` 的检查一律返回 `false`，与 Web 适配器响应结束后一致。若响应生命周期长于处理器（流式响应、WebSocket 会话），请在连接/流结束回调中关闭 `Outcome`，不要在处理器返回时关闭：

```kotlin
val outcome = pipeline.evaluate(facts)
connection.onClose { outcome.close() } // 完成、失败与取消均触发
```

关闭被拒绝的 `Outcome` 或重复关闭均无副作用；CoSec 内置 Web 适配器会自动关闭其绑定的请求。`Pipeline.evaluate`、`Outcome`、`HttpFacts`、`Headers`、`Cookies`、`ProblemEncoder` 与 `RequestSecurity` 均为稳定 API；不使用 Spring 构建 `Pipeline` 为实验性 API（[稳定性等级](#stability-levels)）。在自定义端口上运行 Pipeline 是校验令牌的正确方式——直接调用 `TokenVerifier` 会跳过吊销检查（[在管道之外验证令牌](../integration/authentication.md#verifying-a-token-outside-the-pipeline)）。

## 稳定性等级 {#stability-levels}

发布模块的每个公共声明均属于四个稳定性等级之一（`me.ahoo.cosec.annotations`）：

| 标记 | 承诺 | 使用方式 |
|---|---|---|
| 无 | 稳定。自 8.0 GA 起，破坏性变更仅发生在主版本。 | 直接使用。 |
| `@CoSecSpi` | 供应用实现的接口（上文扩展点）。保持稳定；次版本新增成员必带默认实现。 | 实现它。 |
| `@ExperimentalCoSecApi` | 公开，但次版本可能修改或移除（会在发布说明中写明）。8.x 中包括：无 Spring 构建 Pipeline（`Pipeline.builder`、`PipelineBuilder`、`PipelineSettings`、`SnapshotSettings`、`IdentityForwardingSettings`、`Pipeline.behindGateway`、`GatewayIdentitySettings`、`awaitDocuments`）；`SnapshotDocumentStore`；测试工具策略/Pipeline API（`PolicyTestKit`、`PipelineFixture`、`AttributeRequests`、`EngineOutcome`、`RequestFacts`）；`cosec-control-sdk`（`ControlService`、`ControlClient`、`ControlCaller`、`ControlRefusedException`）与 `HttpControlService`；求值轨迹（`me.ahoo.cosec.engine.trace`、`DecisionEvent.evaluationTrace`）。 | 使用 `@OptIn(ExperimentalCoSecApi::class)`。 |
| `@InternalCoSecApi` | 仅用于 CoSec 模块间调用，无兼容性承诺（如 `ControlStore`、除 `ChangeEvent` 值外的 `control.change.*`、`CoCacheControlStore`、`spi.shadow`、`CoCacheShadowReports`、`JustAuthProvider`）。 | 禁止使用（error 级 opt-in，仅限 CoSec 自身源码）。 |

无需 opt-in 的核心稳定 API 包括：适配器契约（调用侧 `RequestGate`、`HttpFacts`、`Headers`、`Cookies`、`Outcome`、`Problem`、`ProblemEncoder`、`ProblemRenderer`、`RequestSecurity`、`Pipeline.evaluate`）；测试工具请求上下文（`PermittedRequest`、测试工具 `IdentityHeader`、`CoSecTestBindings`）；`document.identity.IdentityHeader`；以及变更事件（`ChangeListener`、`ChangeEvent` 及其值类型）。

除 `cosec-migrate` 外，每个发布库模块在 `api/<project>.api` 保存公共 ABI 转储并由 `checkKotlinAbi` 校验（`@InternalCoSecApi` 不入转储，`@ExperimentalCoSecApi` 入转储以便评审）。有意变更公共签名时运行：

```bash
./gradlew :spi:updateKotlinAbi
```

删除或修改稳定行属于破坏性变更，PR 标题必须带 `!`（[`CONTRIBUTING.md`](https://github.com/Ahoo-Wang/CoSec/blob/main/CONTRIBUTING.md#3-commits-and-pull-request-titles)）；变更 `@ExperimentalCoSecApi` 行无需 `!`，但须在 PR 描述中说明。

### 会增长的集合 {#sets-that-grow}

以下类型视为开放集合——在 `when` 表达式中务必保留 `else` 分支，监听器、日志读取方与消费者也应兼容未知值：

| 集合 | 可能增长的方式 |
|---|---|
| `AuthnResult.RejectReason` | 新的凭证拒绝原因 |
| `ProblemType` | 新的 problem 类型（如 `413`、`415`） |
| `Obligation` | 新的 Permit 后义务种类 |
| `Cause` | 新的 `Indeterminate` 原因 |
| `ChangeEvent.Kind` | 新的控制面生命周期事件种类 |
| `OutcomeSummary.Reason` | 新的结果原因（如新义务拒绝） |
| `DecisionEvent.Kind` | 新的请求结束方式 |
| `StatementRef`、`BindingRef` | 新的决策规则或绑定来源 |
| `AuditDecision`、`AuditReasonCode`、`AuditEventKind`、`AuditVia` | 随上述集合同步扩展的值 |
| `Escalation.Reason` | 新的越权原因（旧版读方将未知值映射为 `UNKNOWN`） |

公共 `data class` 仅限固定形态的值（`PublicApiStabilityTest.REVIEWED_VALUES`）；可扩展类型（`Decision`、`Cause`、`Obligation`、`ViewVersion`、`ChangeEvent` 值）均为普通 final 类，新增字段通过次构造器添加，不破坏 `copy` 或解构。

## 每个扩展都遵守的规则 {#rules-every-extension-follows}

数据面 SPI 运行在请求路径上（常见于 Netty 事件循环），登录契约运行在登录端点上：

- **绝不阻塞调用线程。** SPI 均为 `suspend` 函数（`SnapshotDocumentStore` 返回 `CompletableFuture`）。调用阻塞客户端（JDBC、阻塞 HTTP）须使用 `runInterruptible(myDispatcher) { ... }` 切至专属有界调度器（`Dispatchers.IO.limitedParallelism(n)` 或自建执行器，如 `JustAuthProvider`），切勿直接使用裸 `Dispatchers.IO`。
- **响应取消。** 超时是协作式的：Pipeline 会取消协程并等待其返回再应答 `503`。`withContext` 无法中断阻塞 I/O，须配合 `runInterruptible` 与客户端自身的查询/读超时。
- **通过抛异常报告失败。** 查找失败切勿返回“空”或“未吊销”——那可能将 Deny 变为 Permit。异常与超时均转为 `Indeterminate`（无 DENY 命中即返回 `503`）。
- **返回规范且非空白的 id。** 任何 id（主体、租户、凭证、角色、空间、策略）均不得含落单 UTF-16 代理项（在 Redis 键中会变为 `?` 导致键冲突），主体 id 也不得为空白（`AuthenticatedPrincipal`、`ApiKey`、`PrincipalId` 构造时即抛异常 → `503`）。未指向有效主体的凭证应返回 `Rejected`。id 不做 trim（`" alice "` 与 `"alice"` 不同）。校验与安全输出请用 `Identifiers.isWellFormed` 与 `Identifiers.printable`（`cosec-model`）。
- **不要吞掉取消。** 始终重新抛出 `CancellationException`，避免用 `runCatching` 包裹挂起调用。
- **保持低开销。** 每次调用受 `cosec.pipeline.timeout` 内的阶段预算约束；不挂起的本地命中无线程切换和定时器开销。

## 认证器 {#authenticators}

`Authenticator` 将 `Credentials`（`token`、`apiKey`）转换为 `AuthnResult`：

| 结果 | 条件 | 后续行为 |
|---|---|---|
| `Authenticated(principal, method)` | 凭证有效。 | 按 `principal` 求值；`method`（`Identity.Method`：`JWT`、`API_KEY` 或自定义名称）写入审计。 |
| `Anonymous` | 无凭证。 | 按匿名主体求值。 |
| `Rejected(reason)` | 凭证无效、过期或已吊销。 | 按匿名主体求值；被拒绝时返回 `401` 并附带 `reason`。 |
| `Unavailable(cause)` | 依赖故障。 | `503`（抛异常效果相同）。 |

`AuthenticatedPrincipal` 包含 `id`、`tenant`、`app`（[应用](../integration/authentication.md#apps)，可选）、成员关系来源、`attributes`（`subject.attributes.<name>`）与 `credential`。交出后切勿修改属性映射，且仅存放不可变值（字符串、布尔、数字及不可变集合）。`credential`（`Identity.Credential`：`method`、`kind`、`id`、`expiresAt`，绝不含密钥）由网关转发：缺少它时放行请求不会以已认证身份转发；缺少 `expiresAt` 时网关返回 `500`。

**凭证种类、工作负载、审批与 break-glass：**

- 每个 `Identity.Credential` 必须显式指定 `Kind.PERSON` 或 `Kind.WORKLOAD`（无默认值）。`method`（如 `Identity.Method("ldap")` 或 `Identity.Method("oauth-client")`）仅是审计标签，不决定信任级别。
- `WORKLOAD` 凭证（含 `API_KEY`、`SERVICE`——声明为 `Kind.PERSON` 会抛 `IllegalArgumentException`——以及无凭证主体）绝不能审批变更、充当控制面信任根或使用 break-glass。请将机器客户端（client credentials、mTLS、服务账号）标记为 `Kind.WORKLOAD`，切勿授予 `cosec:approve` 或 `cosec:platform-admin`。
- [break-glass](../guide/security-model.md#break-glass) 仅适用于经 `TokenAuthenticator` 由 CoSec `JwtTokenVerifier` 校验的 `Kind.PERSON` 令牌。`Identity.Method.JWT` 为保留方式：用其构造 `AuthenticatedPrincipal` 会抛 `IllegalArgumentException`（`503`）。
- 控制面审批会记录 `credential.id`（无 id 的审批无效）。自定义认证器构造的主体缺少 `issuedAt`，因此任意 `subjectRevokedBefore` 都会使其审批作废。

认证器可读取令牌（来自 `Authorization`，开启 `cosec.pipeline.allow-query-token` 或 `allow-cookie-token` 时也读取查询参数或 Cookie）和 API key（`cosec.pipeline.api-key-header`）。

starter 默认装配 `CompositeAuthenticator`（开启 `cosec.api-key.enabled` 且存在 API key 时走 `ApiKeyAuthenticator`，否则走 JWT `TokenAuthenticator`）。**声明自定义 `Authenticator` Bean 会整体替换组合认证器，并绕过 `cosec.authentication.revocation.*` 装配。** `TokenAuthenticator` 强制要求传入 `acceptUnavailableRevocations`（无默认值），默认偏差为 5 秒。若需扩展额外令牌格式同时保留内置认证与吊销配置，请组合并委托：

```kotlin
@Bean
fun cosecAuthenticator(
    signing: JwtSigning,                       // starter 基于 cosec.jwt 的签名密钥
    verifier: ObjectProvider<TokenVerifier>,   // 若已注册自定义 TokenVerifier
    tokenStore: TokenStore,                    // cosec-cocache 存储，其 `reader` 检查吊销
    unchecked: UncheckedRevocations,           // 吊销存储不可用期间放行令牌的计数器
    keys: ApiKeyReader,                        // Redis 读取器，或 InMemoryApiKeyStore.reader
    @Value("\${cosec.authentication.revocation.skew:5s}") skew: Duration,
    @Value("\${cosec.authentication.revocation.fail-closed:false}") failClosed: Boolean,
): Authenticator {
    val builtIn = CompositeAuthenticator(
        TokenAuthenticator(
            verifier.getIfAvailable { JwtTokenVerifier(signing, skew) },
            (tokenStore as CoCacheTokenStore).reader,   // 或你自己的 RevocationReader Bean
            acceptUnavailableRevocations = !failClosed,  // 必填：遵循运维的 fail-closed 配置
            revocationSkew = skew,
            unchecked = unchecked,
        ),
        ApiKeyAuthenticator(keys),
    )
    val sessions = SessionTokenAuthenticator() // 处理 "Session ..." 令牌的自定义 Authenticator
    return Authenticator { credentials ->
        if (credentials.token?.startsWith("Session ") == true) {
            sessions.authenticate(credentials)
        } else {
            builtIn.authenticate(credentials)
        }
    }
}
```

务必保留这三项吊销设置：硬编码 `acceptUnavailableRevocations = true` 会静默覆盖运维的 `fail-closed: true` 策略（[已写明的例外](../guide/security-model.md#the-two-documented-exceptions)）。

**自定义 `TokenVerifier` 规则：**

- 纯计算（无 I/O、不阻塞）。不在此检查吊销——`TokenAuthenticator`、`RefreshTokenAuthentication` 与 `TokenRevoker` 统一通过 `TokenRevocation` 和 `RevocationReader` 检查。
- 返回不可变 `VerifiedToken`（`me.ahoo.cosec.spi.token`），必须显式给出 `kind`（无法证明属于人时默认 `WORKLOAD`；CoSec 校验器读取 `cosec.kind`，非 `person` 一律视为 `WORKLOAD`）。非法声明（以 `(` 开头的 id、空白主体、空租户、落单代理项、非法应用）会抛 `TokenVerificationException`。
- 拒绝携带 `act` 委托声明的令牌：抛出 `DelegationUnsupportedException`（自定义 `Authenticator` 返回 `AuthnResult.Rejected(DELEGATION_UNSUPPORTED)`）。
- 验签通过后强制检查 JWS `crit`（RFC 7515 §4.1.11）：遇到不理解的关键头参数抛出 `TokenNotUnderstoodException`（`503` `unavailable`，保留客户端会话），格式错误则抛 `TokenVerificationException`（`401`）。注意 `java-jwt` 会忽略 `crit`；若所用库对 `crit` 抛出自有异常，应转换为 `TokenNotUnderstoodException`，并在自定义刷新/登出端点中同样映射为 `503`。8.x 中 CoSec 自身校验器不理解任何关键参数。

面向用户的令牌与声明语义见[认证](../integration/authentication.md)。

## 凭证与吊销 {#credentials-and-revocation}

| 扩展点 | 契约 |
|---|---|
| `TokenStore` | 吊销写入侧，由 `TokenRevoker` 调用（应用代码切勿直接调用）：`revoke(tokenId, ttl)` 接收 `jti`（`VerifiedToken.id`）而非原始令牌串；`revokeSubject(tenant, principal, issuedBefore, ttl)` 按时间点批量吊销主体令牌。两者均挂起且不阻塞；条目 TTL 必须长于对应刷新令牌有效期；不支持主体级吊销时从 `revokeSubject` 抛异常。 |
| `TokenFamilyStore` | 刷新令牌会话（[会话](../integration/authentication.md#sessions)）：`create`、`read` 及跨实例原子的条件替换 `replace`。仅用于登录、刷新与登出；读失败或写未确认须抛异常。`expiresAt` 为寿命上界（刷新有效期过后即可回收）。每个 `(tenant, principal)` 保留最近开始的 `TokenFamilyStore.SESSIONS_PER_PRINCIPAL`（64）个会话，超出时在 `create` 中淘汰最早会话。必须持久化 `root` 字段，确保租户切换会话仍绑定原始登录会话。 |
| `RevocationReader` | 吊销读取侧，每个已认证请求都会调用：挂起函数 `isRevoked(tokenId)` 与 `subjectRevokedBefore(tenant, principal)`。须自行限制单次读超时并在超时或不可用时抛出 `RevocationUnavailableException`——CoSec 仅施加认证超时（`cosec.pipeline.timeout` 的 20 %），超时必返 `503` 且不受 `fail-closed` 影响。CoSec 内置读取器单次读预算为认证超时的 30 %。 |
| `ApiKeyReader` | 挂起函数 `findByHash(hash): ApiKey?`。未知 key 返回 `null`；查找失败抛异常（`503`）。 |

使用 `cosec-cocache` 时 starter 装配 `CoCacheTokenStore` 及其读取器；否则启用 JWT 时须自行注册 `TokenStore` 与 `RevocationReader` Bean（或关闭 `cosec.jwt.enabled=false`）。注册 `RevocationReader.NONE` 表示显式关闭吊销检查。

存储不可读时 `RevocationReader` 须抛 `RevocationUnavailableException`（绝不返回“未吊销”），由调用方决定行为（`TokenAuthenticator` 默认放行请求校验除非 `fail-closed: true`；刷新失败；其他异常一律 `503`；见[安全模型](../guide/security-model.md#the-two-documented-exceptions)）。

## 成员关系 {#memberships}

令牌可将角色与附加策略写入声明，或在变动频繁、体积受限时改为携带 provider 标记；API key 始终使用 `MembershipProvider`：

```kotlin
fun interface MembershipProvider {
    suspend fun memberships(tenant: TenantId, principal: PrincipalId): MembershipAnswer
}
```

- 已知主体返回 `MembershipAnswer.Known(Memberships(Memberships.Source.PROVIDER, roles, attachments))`，角色按空间分组（默认空间用 `SpaceId.DEFAULT`），附加策略保序。
- 未知主体返回 `MembershipAnswer.Unknown`，已停用主体返回 `active = false`（均以 `token-invalid` 拒绝凭证）。切勿对未知主体返回空成员关系，否则其 API key 会继续生效。
- 查找失败抛异常。失败、超时（`cosec.pipeline.timeout` 的 10 %）或缺少提供者均返回 `503`，绝不当作“无角色”（否则会跳过角色 DENY）。
- 返回主体完整成员关系，API key 的角色上限随后由 `MembershipResolver` 施加。

`InMemoryMembershipProvider`（`cosec-spi`）用于测试。`CoCacheMembershipProvider`（`cosec-cocache`）将 `MembershipLoader` 结果仅缓存在实例本地内存（绝不写入 Redis），不缓存 `Unknown`，加载超时（`cosec.pipeline.timeout` 的 10 %）即失败，并提供 `invalidate`。声明 `MembershipProvider` 或 `MembershipLoader` Bean 即可（启用 API key 时必需）。

## 外部属性 {#external-attributes}

条件可直接读取请求、主体与作用域属性，其余外部事实由 `AttributeProvider` Bean 提供：

```kotlin
@Component
class DirectoryAttributeProvider(private val directory: DirectoryClient) : AttributeProvider {
    override val attributes = listOf(AttributeDeclaration("ext.directory.department", AttributeType.STRING))

    override val timeout: Duration = Duration.ofMillis(200) // java.time；null 表示使用 cosec.pipeline.timeout 的 6 %

    override suspend fun fetch(request: AttributeRequest, names: Set<String>): Map<String, Any> {
        if (!request.subject.authenticated) {
            return emptyMap() // 缺失：比较结果为 false
        }
        val department = directory.departmentOf(request.tenant.value, request.subject.id) // 挂起；失败时抛异常
        return if (department == null) emptyMap() else mapOf("ext.directory.department" to department)
    }
}
```

```json
{ "eq": ["ext.directory.department", "finance"] }
```

- **声明：** 所有 `ext.<provider>.<name>` 路径在全部提供者中唯一声明，类型为 `STRING`、`BOOL`、`STRING_SET` 或 `IP`。引用未声明路径的策略无法编译。平台文档也可声明该目录。
- **跨宿主一致：** 控制面宿主与每个数据面实例必须注册相同的提供者；任一实例缺少提供者会触发 `CANDIDATE_ERROR` 并阻塞影子窗口（[部署](../operations/deployment.md#before-the-first-request)）。
- **返回值：** 返回对应类型的 `String`、`Boolean`、`Set<String>` 或 `IpAddress`（`cosec-model`，`IpAddress.parse`）。未返回的键为*缺失*；类型错误、抛异常或超时会使请求路径变为*不可用*，由语句的 `onMissing` 决定处理方式（[策略语言](../policies/language.md)）。
- **阶段：** B 阶段属性（默认）仅在作用域解析后、且 `Engine.plan` 表明候选规则可能读取时才获取。A 阶段属性在作用域解析前与成员关系并行获取，适用于决定加载范围的场景（如黑名单）。`AuthorizationChecker` 会获取两个阶段的计划属性（A 阶段仍不带作用域）。
- **输入：** `AttributeRequest` 包含租户、主体、作用域（A 阶段为 `null`）、动作、资源、客户端 IP、请求 id 与设备 id，不含其他属性值。

**测试提供者。** 使用 `AttributeRequests`（`cosec-testkit`，`@ExperimentalCoSecApi`）通过 Pipeline 自身的 `ScopeResolver` 构造请求（A 阶段使用 `AttributeRequests.beforeScope`；非法作用域直接抛异常）：

```kotlin
@OptIn(ExperimentalCoSecApi::class)
class DirectoryAttributeProviderTest {
    private val provider = DirectoryAttributeProvider(FakeDirectory(mapOf("acme/alice" to "finance")))
    private val alice = PipelineFixture.Principal("alice", tenant = "acme", roles = setOf("reader"))

    @Test
    // <Unit>：JUnit 会静默跳过带返回值的测试方法
    fun `reads the department of the principal`() = runBlocking<Unit> {
        val request = AttributeRequests.of(Action("order", "read"), Resource("order", "7", emptyMap()), alice)
        val values = provider.fetch(request, setOf("ext.directory.department"))
        check(values == mapOf("ext.directory.department" to "finance"))
    }
}
```

**黑名单：** `BlacklistAttributeProvider(source)` 是 A 阶段提供者，声明 `ext.blacklist.principal`、`ext.blacklist.ip` 与 `ext.blacklist.device` 供内置 `cosec:blacklist` DENY 使用。声明一个 `BlacklistSource` Bean（主体格式为 `<tenant>:<principal id>`，IP 为规范形式如 `2001:db8::1`，`::ffff:192.0.2.1` 规范为 `192.0.2.1`；内置 `InMemoryBlacklistSource`），starter 会自动包装。未声明时启动以 `INFO` 记录 `No BlacklistSource bean: requests are not checked against a blacklist (ext.blacklist.*).`。数据源失败返回 `503`（除非有 DENY 命中）。

引入 `cosec-ip2region` 后，starter 自动注册 `Ip2RegionAttributeProvider`（`ext.ip2region.country`、`.province`、`.city`、`.isp`）。

## 决策监听器 {#decision-listeners}

`DecisionListener` 观察每次决策的 `DecisionEvent`（结果、状态码、决策语句与绑定、文档修订、主体、作用域、动作、资源、外部属性状态——不含值——以及可选追踪），但不能修改决策：

```kotlin
@Component
class BreakGlassAlerts(private val pager: PagerClient) : DecisionListener {
    override val name = "break-glass-alerts" // 在所有监听器中唯一

    override suspend fun onDecision(event: DecisionEvent) {
        if (event.breakGlass) {
            pager.page("break-glass used by ${event.subject.tenant}/${event.subject.id}")
        }
    }
}
```

| `delivery` | 执行方式 | 失败时 |
|---|---|---|
| `BEST_EFFORT`（默认） | 非阻塞入队至独立有界队列并在请求路径外异步处理（满时丢弃）。 | 记录日志与指标，不影响响应。 |
| `REQUIRED` | 返回响应前在 `cosec.pipeline.timeout` 的 20 % 内等待完成。 | 将 Permit 转为 `503`；其他结果不变。 |

- break-glass 放行至少需要一个 `REQUIRED` 监听器（否则 `503`）。`REQUIRED` 监听器应按 `event.id` 保持幂等，因为超时写入仍可能成功。
- 所有 `DecisionListener` Bean（按 `@Order`）及独立的 `AuditEventSink` Bean（包装为 `BEST_EFFORT`）都会与 `LoggingAuditListener`（除非 `cosec.audit.enabled=false`）、`MetricsListener`、`TracingListener`、`KafkaAuditListener` 及影子监听器一并注册（[可观测性](../operations/observability.md)）。
- `event.evaluationTrace` 按 `cosec.pipeline.trace-level` 填充（默认 `off` 时为 `null`）。
- 关闭应用时，队列中剩余事件会在 `spring.lifecycle.timeout-per-shutdown-phase` 的六分之一时间内排空。
- 可通过 `PipelineFixture(listeners = …)`（`cosec-testkit`）测试真实事件投递（`REQUIRED` 在 `evaluate` 返回前到达，`BEST_EFFORT` 在关闭夹具时到达；[测试策略](../policies/testing.md#testing-your-code-against-a-real-pipeline)）。

## 限流器 {#rate-limiters}

`RateLimiter` 执行 Permit 之后的限流义务：

```kotlin
fun interface RateLimiter {
    suspend fun tryAcquire(ruleId: String, bucket: String, limit: RateLimitSpec): RateLimitResult
}
```

按 `limit.limitPerWindow` 与 `limit.windowMillis` 从规则 `ruleId` 的 `bucket` 中消耗一个许可，并用 `limit.resultOf(...)`（`me.ahoo.cosec.spi.ratelimit.resultOf`）构造返回值。后端失败时抛异常，由 `strictFailure` 决定返回 `503` 或跳过规则。starter 在有 `cosec-cocache` 与 `ReactiveStringRedisTemplate` 时装配 `ReactiveRedisRateLimiter`，否则装配 `LocalRateLimiter`；自定义 Bean 会替换两者。`Pipeline.builder` 默认使用 `LocalRateLimiter`。详见[限流](../policies/rate-limiting.md)。

## 快照文档存储 {#snapshot-document-stores}

`SnapshotDocumentStore`（`@ExperimentalCoSecApi`）为 `SnapshotSource` 提供底层存储：

- `read(key)` 可返回本地副本（通过 `localCopyMaxAge` 声明最大有效期）；`readIfChanged(key, known)` 必须读取权威存储，摘要一致时返回 `Unchanged`；`subscribe(listener)` 在变更可读后发出通知。
- 所有方法均非阻塞返回 `CompletableFuture` 且不同步抛异常（失败以异常完成 future；无法解码的值应在 cause 链中携带 `SnapshotFormatException`）。
- 切勿删除文档：曾存在的键返回 `Absent` 会触发失败即拒绝。
- 必须通过 `SnapshotDocuments.read(bytes)`（`cosec-document`）构造 `SnapshotDocument` 以确保修订头与字节一致，并使用 32 字节 SHA-256 `SnapshotDigest`（文本形式 `SHA-256:<64 hex>`）：

  ```kotlin
  override fun read(key: SnapshotKey): CompletableFuture<SnapshotRead> = fetch(key).thenApply { bytes ->
      bytes?.let { SnapshotRead.Present(SnapshotDocuments.read(it), SnapshotDigest(sha256(it))) } ?: SnapshotRead.Absent
  }
  ```

引入 `cosec-cocache` 时 starter 装配 `RedisSnapshotDocumentStore`；否则装配 `InMemorySnapshotDocumentStore`（`put(key, SnapshotDocuments.read(bytes))`），除非声明自定义 Bean。在平台文档安装之前，所有请求均失败即拒绝。

## Id {#ids}

`IdGenerator`（`generate(): String`）生成请求 id（`CoSec-Request-Id` 与转发 `rid`）、决策事件 id、令牌 id（`jti`）及变更 id。默认实现 `RandomIdGenerator` 使用非阻塞的 `ThreadLocalRandom` 生成 UUIDv4。

- id 须在共享存储的所有实例间唯一，长度 1–64 且仅含 `A-Z a-z 0-9 . _ -`。
- `generate` 在请求线程（含事件循环）运行且不得阻塞；若抛异常，CoSec 回退到随机 id 而不影响决策，并至多每 10 秒记录一次日志。
- 安全敏感密钥（OAuth `state`、API key 密钥）绝不经由 `IdGenerator`——CoSec 直接通过 `SecureRandom` 生成。

使用 CosId 5 时引入 `cosec-cosid` 与 `me.ahoo.cosid:cosid-spring-boot-starter` 5.x，starter 按 `cosec.cosid.generator`（默认 `default`）装配 `CosIdIdGenerator` 并在启动时校验格式。请选用时间型生成器（Snowflake、CosId80）并配置 `ClockRegressionPolicy.FAIL` 以免时钟回拨阻塞事件循环（避免会等待存储的号段生成器）。

```kotlin
implementation("me.ahoo.cosec:cosec-cosid")
implementation("me.ahoo.cosid:cosid-spring-boot-starter") // 5.x，并配置你的 cosid.* 生成器
```

或提供自定义非阻塞 Bean：

```kotlin
@Bean
fun cosecIdGenerator(ids: MyIds): IdGenerator = IdGenerator { ids.next() }
```

不使用 Spring 时，将其传入 `Pipeline.builder(…).ids(…)`、`Pipeline.behindGateway { ids = … }` 及 `JwtTokenConverter`。

## 桥接上下文 {#bridge-context}

`BridgeContextContributor` 在接收请求的线程上捕获线程本地状态，确保 Pipeline 在其他线程恢复执行时还原该上下文：

```kotlin
fun interface BridgeContextContributor {
    fun capture(): CoroutineContext
}
```

starter 默认注册 `MdcContextContributor`（SLF4J MDC），引入 `cosec-opentelemetry` 时同时注册 OpenTelemetry 上下文。所有 Bean 按 `@Order` 在每个请求运行一次，请保持 `capture` 轻量。

## Problem 渲染器 {#problem-renderer}

拥有自有 RFC 9457 目录的宿主框架可声明一个 `ProblemRenderer` Bean，统一渲染所有拒绝响应的**响应体**（覆盖三种 Web 适配器与内置登录路由）：

```kotlin
fun interface ProblemRenderer {
    fun render(problem: Problem): ByteArray
}
```

- **输入：** 仅传入 `Problem`（包含 `status`、`slug`、`code`、`uri`、`title` 的 `type`、`requestId`、`traceId`），绝不包含决策、策略、主体或请求详情。
- **状态码与响应头仍归 CoSec：** 适配器负责写入 `Content-Type: application/problem+json`、`CoSec-Request-Id`、`Retry-After` 与 `RateLimit-*`；渲染器仅返回 JSON 响应体（`status` 应等于 `problem.status`），无法修改状态码或响应头。
- **非阻塞且安全：** 运行在写响应线程（WebFlux/网关上为事件循环），不得阻塞，且须正确转义所有字段（`requestId` 可能来自客户端）。
- **降级：** 抛异常或返回空字节数组时回退为 `ProblemEncoder`（`ProblemRenderer.DEFAULT`），递增 `cosec.problem.render.failed`，每分钟最多记录一次 `WARN`（[故障排查](../operations/troubleshooting.md#a-refusal-is-answered-with-cosecs-body-though-a-renderer-is-declared)）。控制 API 使用独立 problem 目录，不经过 `ProblemRenderer`。

**务必保留 CoSec 的 `type` 与 `code`。** CoSec 的 TypeScript 客户端依赖 `type`（`https://cosec.ahoo.me/problems/<slug>`）识别过期令牌刷新与吊销会话清理；替换 `type` 会破坏客户端处理（[客户端](../integration/clients.md#a-host-that-renders-its-own-problems)）。请将自有目录字段作为扩展成员附加：

```kotlin
@Bean
fun problemRenderer(): ProblemRenderer {
    val json = JsonMapper.builder().build()
    return ProblemRenderer { problem ->
        val code = when (problem.type) {
            ProblemType.UNAUTHORIZED, ProblemType.TOKEN_INVALID, ProblemType.TOKEN_EXPIRED,
            ProblemType.TOKEN_REVOKED -> "app.auth.unauthenticated"
            ProblemType.FORBIDDEN, ProblemType.SCOPE_REJECTED -> "app.auth.forbidden"
            else -> "app.error.${problem.type.slug}"
        }
        json.writeValueAsBytes(
            linkedMapOf(
                "type" to problem.type.uri,          // CoSec 原生字段：供客户端识别
                "title" to problem.type.title,
                "status" to problem.status,
                "code" to problem.type.code,         // CoSec 原生字段
                "requestId" to problem.requestId,
                "appCode" to code,                   // 自有目录的扩展成员
            ),
        )
    }
}
```

## 变更监听器 {#change-listeners}

引入 `cosec-control` 后，`ChangeListener` 会在控制面变更的每个生命周期步骤（提议、检查、影子、审批、发布、break-glass）收到 `ChangeEvent`（绝不含文档内容）：

- `REQUIRED` 监听器在 `cosec.pipeline.timeout`（默认 5 秒）内为发布及 break-glass 的每一步把关；失败或超时均以 `503` 中止写入。创建 break-glass 至少需要一个 `REQUIRED` 监听器。
- 其他事件与 `BEST_EFFORT` 监听器异步投递，失败仅记录日志。
- 所有 `ChangeListener` Bean 均与 `LoggingChangeListener` 并存（后者仅在你声明自定义 `LoggingChangeListener` 时退让）。引入 `cosec-kafka` 与 `KafkaOperations` 时，starter 自动注册 `KafkaChangeListener`（`cosec.control.audit.kafka.*`，[可观测性](../operations/observability.md#control-plane-change-log)）。

`ChangeListener`、`ChangeEvent` 及其值类型（`MovedHead`、`RevisionRef`、`Escalation`、`ChangeOrigin`）均为稳定普通类；`ChangeEvent.change` 对应控制 API 的 `Change.id`；`ChangeEvent.Kind` 与 `Escalation.Reason` 为开放集合（[会增长的集合](#sets-that-grow)）。

## 控制面存储 {#control-store}

控制面存储（基于 Redis 的 `CoCacheControlStore` 与 `CoCacheShadowReports`）在 8.x 中属于 `@InternalCoSecApi`，不是扩展点。请通过控制面 HTTP API、`cosec-control-sdk` 与[变更监听器](#change-listeners)集成。存储不变量见 `ControlStore` KDoc（`core/control/src/main/kotlin/me/ahoo/cosec/control/store/ControlStore.kt`）。

## 路由映射 {#route-maps}

路由映射将 HTTP 路由转换为领域 `service:verb` 动作与类型化资源（如 `order/{orderId}` 上的 `order:read`）；未映射请求保留在 `http` 命名空间：

```json
{
  "service": "order",
  "routes": [
    { "method": "GET", "path": "/orders/{orderId}", "action": "order:read", "resource": "order/{orderId}" },
    { "method": "POST", "path": "/orders/{orderId}/cancel", "action": "order:cancel", "resource": "order/{orderId}" }
  ]
}
```

- starter 启动时加载 `cosec.authorization.routes.location` 指定的逗号分隔路径。缺失、空列表、格式非法或存在重叠路由均会导致启动失败。未配置该属性但存在 `classpath:cosec-routes.json` 时启动同样失败，直到显式指定路径或置空。网关宿主不加载路由映射。
- 搭配 `cosec-openapi`、springdoc 与 Actuator，`cosecServiceGenerator` 端点可从 OpenAPI 元数据同时生成 `routes`（`cosec-routes.json`）与 `app`（目录和权限策略）。
- 解析严格执行（[`RouteMapCodec.kt`](https://github.com/Ahoo-Wang/CoSec/blob/main/core/document/src/main/kotlin/me/ahoo/cosec/document/route/RouteMapCodec.kt)）：未知或缺失字段均失败。

代码中可通过 `RouteMapCodec`（`me.ahoo.cosec.document.route`）调用 `load(listOf(location to bytes))` 与 `decode(bytes, location)`，通过 `RouteMap.of(routes)` 与 `resolve(method, path)` 获取 `Mapped`、`Unmapped` 或 `Invalid`（`400`），便于搭配 `PipelineFixture(routes = …)` 编写测试。应用文档与目录见[角色权限](../policies/role-permissions.md)。

**下一步：** 如何提交并合入变更，见 [`CONTRIBUTING.md`](https://github.com/Ahoo-Wang/CoSec/blob/main/CONTRIBUTING.md)；修改 CoSec 的构建规则与不变量，见 [`AGENTS.md`](https://github.com/Ahoo-Wang/CoSec/blob/main/AGENTS.md)。
