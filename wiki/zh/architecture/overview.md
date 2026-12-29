---
title: "架构概览"
description: "CoSec 8.x 的内部构造：模块及其依赖规则、请求 Pipeline、扁平引擎、策略快照、控制面、不变量与性能。"
---

# 架构概览 {#architecture-overview}

面向修改 CoSec 的贡献者与想深入了解内部机制的集成者。本页说明模块分层、请求经过协程 Pipeline 的过程、引擎如何编译与求值策略、策略快照如何到达各实例、控制面如何发布修订，以及每次修改都必须守住的不变量。决策的*语义*（拒绝优先、默认拒绝、失败即拒绝、break-glass）见[安全模型](../guide/security-model.md)。

## 设计目标 {#design-goals}

- **一个决策，多种传输层。** WebFlux、WebMvc 与 Spring Cloud Gateway 必须对同一请求给出完全一致的应答，因此所有决策与 HTTP 状态码都在与传输层无关的代码中统一产生。
- **纯粹的求值。** 引擎是作用于请求与不可变快照的同步纯函数——无 I/O、无时钟、无线程。一切需要 I/O 的步骤（凭证、成员关系、属性、限流、审计）均在其外围的 Pipeline 中完成。
- **拒绝优先，出错即拒绝。** 新增策略不会越过已匹配的拒绝扩大权限，不可读数据绝不会带来放行。
- **事件循环友好。** 内存命中的请求在当前线程直接完成，不切换线程也不设定时器；需要 I/O 的请求挂起执行，绝不阻塞线程。
- **唯一写入方。** 策略文档仅通过控制面（或写入同一存储的 `cosec-migrate`）变更，经校验、编译与可选的影子窗口后以修订形式发布。
- **按需引入。** 应用只引入实际需要的集成模块。

## 模块分层 {#module-layering}

模块按分组目录组织：`api/`（`annotations`、`api`）、`core/`（`model`、`engine`、`spi`、`document`、`runtime`、`control`、`control-sdk`）、`backends/`（`cocache`）、`edge/`（`webflux`、`webmvc`、`gateway`、`openapi`）、`extensions/`（`jwt`、`social`、`login`、`ip2region`、`micrometer`、`opentelemetry`、`cosid`、`kafka`、`control-http`）、`host/`（`spring-boot`）、`migration/`（`migrate`）、`test/`（`testkit`、`conformance`、`architecture`、`compat`、`e2e`、`client-host`、`system-test`、`system-behind`、`system-auth`、`system-enforcer`、`code-coverage-report`）、`bom/`（`bom`、`dependencies`）和 `platform/`（`gateway-server`、`control-server`）。Gradle 项目按目录命名（`:engine`、`:spring-boot`），发布的制品带 `cosec-` 前缀。

```mermaid
flowchart BT
    annotations[cosec-annotations]
    api[cosec-api]
    model[cosec-model]
    engine[cosec-engine] --> model
    spi[cosec-spi] --> model & api
    document[cosec-document] --> engine & spi
    runtime[cosec-runtime] --> document & engine & spi & annotations
    controlsdk[cosec-control-sdk] --> document & spi & api
    control[cosec-control] --> runtime & document & controlsdk
    controlhttp[cosec-control-http] --> controlsdk & runtime
    cocache[cosec-cocache] --> spi & document
    kafka[cosec-kafka] --> spi & runtime
    login[cosec-login] --> runtime
    jwt[cosec-jwt] --> login
    social[cosec-social] --> login
    openapi[cosec-openapi] --> document
    listeners[cosec-opentelemetry<br>cosec-micrometer<br>cosec-ip2region] --> runtime
    cosid[cosec-cosid] --> spi
    webflux[cosec-webflux] --> runtime
    webmvc[cosec-webmvc] --> runtime
    gateway[cosec-gateway] --> webflux
    starter[cosec-spring-boot] --> runtime & login & jwt
    starter -. on the classpath .-> webflux & webmvc & gateway & cocache & control & controlhttp & kafka & social & listeners & openapi & cosid
    migrate[cosec-migrate] --> cocache & control & document
    testkit[cosec-testkit] --> runtime
    server[cosec-gateway-server] --> starter
    controlserver[cosec-control-server] --> starter & control & cocache
```

实线箭头指向依赖，虚线箭头表示由 `cosec-spring-boot` 按类路径自动装配的可选模块。各层规则如下：

- **`cosec-model` 与 `cosec-engine`**（`core/model/`、`core/engine/`）：纯粹内核——id、绑定、成员关系、条件 AST、作用域、决策、模式编译与扁平求值器。仅依赖 Kotlin 标准库与 `cosec-annotations`（`EnginePurityTest`、`DependencyRulesTest`）。`ScopeConstructionTest` 确保只有 `ScopeResolver` 能构造已解析的 `Scope`。
- **`cosec-api`**（`api/api/`）：应用编译依赖的公共契约（`CoSecPrincipal`、`CompositeToken`、`SecurityContext`、`AuditEvent`），仅依赖标准库。
- **`cosec-annotations`**（`api/annotations/`）：稳定性标记（error 级 opt-in 的 `@InternalCoSecApi`、warning 级 opt-in 的 `@ExperimentalCoSecApi` 以及 `@CoSecSpi`；见[稳定性等级](./extending.md#stability-levels)）。`SourceRulesTest` 禁止在 CoSec 源码之外 opt in `@InternalCoSecApi`。
- **`cosec-spi`**（`core/spi/`）：`me.ahoo.cosec.spi.*` 下的端口、值类型与内存实现（`SnapshotDocumentStore`、`MembershipProvider`、`TokenVerifier`、`RevocationReader`、`TokenStore`、`TokenRevoker`、`TokenFamilyStore`、`ApiKeyReader`、`RateLimiter`、`AttributeProvider`、`Authenticator`、`AuditEventSink`、`IdGenerator` / `RandomIdGenerator`、`SocialStateStore`，以及内部影子端口 `CandidateStore`、`ShadowReportSink`、`ShadowReportReader`）。仅依赖 `cosec-model`、`cosec-api`、`cosec-annotations` 与 `kotlinx-coroutines`。依赖某层自身类型的端口留在对应层（`cosec-runtime` 中的 `DecisionListener`、`RequestGate`；`cosec-control` 中的 `ChangeListener`）。
- **`cosec-document`**（`core/document/`）：文档格式（`PolicyDocumentCodec`、`PolicyDocumentCompiler`、`RoleExpansion`、生成 schema 的格式描述符 `document.format`、路由映射 `document.route`、`CoSec-Identity` 编解码 `document.identity` 及内部 `CoSecJson`）。仅依赖 `cosec-engine`、`cosec-spi` 与 Jackson，使 `cosec-openapi` 等工具无需引入请求路径。`api/` 与 `core/` 的公共签名中不得出现 Jackson 类型（`JacksonSignatureTest`）。
- **`cosec-runtime`**（`core/runtime/`）：数据面——协程 `Pipeline`、`StatusMapping`、`AuthorizationChecker`、`SnapshotSource`、令牌校验、内置认证器与日志审计 sink。内部由底层的 `runtime.http`（适配器契约）经 `runtime.stage` 分层至根包装配（`PackageDependencyTest` / `PackageLedger`）。`RuntimeBoundaryTest` 禁止 `runtime/` 及更底层出现 `reactor.*`、Spring、Servlet API、协程桥接（`runBlocking`）、`GlobalScope`、`Dispatchers.IO` 与 `runCatching`。
- **`cosec-control-sdk`**（`core/control-sdk/`）：`ControlService`、`ControlCaller`、`ControlRefusedException`（`CTL-65`）及类型化 `ControlClient`（`CTL-76`），仅依赖 `cosec-document`、`cosec-spi` 与 `cosec-api`。
- **`cosec-control-http`**（`extensions/control-http/`）：`HttpControlService`，通过 JDK `HttpClient` 复用 `cosec-control-sdk` 的路由表调用控制面宿主服务端口，并通过 `IdentityIssuer` / `ServiceIdentity` 传递 `CoSec-Identity`（`CTL-77`；配置 `cosec.control.service-url` 时自动装配，`STA-11`）。
- **`cosec-control`**（`core/control/`）：修订、变更、影子窗口、审批、break-glass、模拟、授出分析与进程内 `LocalControlService`。`ControlBoundaryTest` 禁止 Spring、`reactor.*`、Redis 客户端、`runBlocking`、`Dispatchers.IO` 与 `GlobalScope`。
- **单一技术适配器与扩展**：Web 栈（`cosec-webflux`、`cosec-webmvc`、`cosec-gateway`）、CoCache Redis（`cosec-cocache`）、Kafka（`cosec-kafka`）、登录（`cosec-login`）、JWT（`cosec-jwt`）、OAuth（`cosec-social`）、OpenAPI（`cosec-openapi`）、CosId 5（`cosec-cosid`）与观察者（`cosec-opentelemetry`、`cosec-micrometer`、`cosec-ip2region`）。适配器只做翻译，不做决策。
- **`cosec-spring-boot`**（`host/spring-boot/`）：默认引入 `cosec-runtime`、`cosec-login` 与 `cosec-jwt`，其余模块通过 `@ConditionalOnClass` 按需激活。启动检查（`STA-1`，[`CoSecModuleCheckAutoConfiguration`](https://github.com/Ahoo-Wang/CoSec/blob/main/host/spring-boot/src/main/kotlin/me/ahoo/cosec/spring/boot/CoSecModuleCheckAutoConfiguration.kt)）在已开启功能缺少模块时快速失败（[模块](../guide/introduction.md#modules)）。
- **`cosec-testkit`**（`test/testkit/`）：基于 JUnit 6（Jupiter）的场景测试工具（`cosec-runtime` + `junit-jupiter-api`），与 `conformance` 共用引擎场景格式。
- **工具、服务端应用与测试模块（不作为库发布）**：`cosec-migrate`（命令行工具）、`cosec-gateway-server` 与 `cosec-control-server`（服务端镜像），以及测试模块 `conformance`、`architecture`、`compat`（跨版本测试装置：在独立类加载器中与当前构建并行运行 `cosec-previous` 并共享同一 Redis 验证 `MIX-*` 规则）、`e2e`、`client-host`（供 TypeScript `pnpm test:host` 运行的真实 WebFlux 宿主）、`system-test` / `system-behind` / `system-auth` / `system-enforcer`（由 `system-test.yml` 通过 Docker Compose 驱动的系统测试）与 `code-coverage-report`。

`architecture`（`test/architecture/`）守卫跨模块结构规则（RFC 0011 §5）：

- **`DependencyRulesTest`**：基于 `architectureFacts` 检验声明与解析依赖——禁止向外层反向依赖（`DependencyRules` 中经评审的例外除外）、纯标准库内核、`runtime`/`control` 禁止 Reactor/Spring/Servlet/Redis、后端禁止依赖 `cosec-runtime`、CosId 严格限定在 `cosec-cosid` 与 starter。
- **`SourceRulesTest`**：扫描编译产物——Reactor 仅允许出现在 `edge/`、`host/` 与 `cosec-cocache` 内部；`api/` 与 `core/` 禁止 Spring/Servlet/Redis；后端不得引用 `cosec-runtime` 且仅能经白名单端口访问 `cosec-control`；包归属唯一模块；仅 CoSec 自身源码可 opt in 内部 API。
- **`JacksonSignatureTest`**、**`ApiVariantTest`**（`java-api` 变体完整性）、**`SpiMarkerTest`**（`@CoSecSpi` 与[扩展 CoSec](./extending.md#extension-points) 一致）、**`ProjectListTest`** 与 **`CatalogTest`**。

除 `cosec-migrate` 外，每个发布的库模块均以 `api/<project>.api` 固定公共 ABI，并由 `checkKotlinAbi` 校验。`@InternalCoSecApi` 不进转储；自 8.0 GA 起，删除或修改稳定行即破坏性变更。

## 请求路径 {#request-path}

[`Pipeline.kt`](https://github.com/Ahoo-Wang/CoSec/blob/main/core/runtime/src/main/kotlin/me/ahoo/cosec/runtime/Pipeline.kt) 中的 `Pipeline.evaluate` 是从 `HttpFacts` 到 `Outcome` 的单一挂起函数。它在截止时间内依次运行 `runtime.stage` 中的各阶段（共享一个 `RequestState`）：`ReadRequest`、`Authenticate`、`ResolveMembers`、`ResolveScope`、`LoadView`、`FetchAttributes`、`Evaluate`、`RunObligations`、`Respond`（`StageOrderTest`、`RequestStateWriterTest`），随后执行网关身份转发，并依次通知 `REQUIRED` 与 `BEST_EFFORT` 监听器。

Web 适配器（`PipelineWebFilter`、`PipelineServletFilter`、`PipelineGatewayFilter`）只依赖 `RequestGate`：`Pipeline`（enforce 模式）或 `IdentityGate`（`cosec.pipeline.mode=gateway`，直接信任 `CoSec-Identity` 而不运行认证器、快照与引擎）。两者统一经由 `StatusMapping` 构造结果（[信任边界](../guide/security-model.md#trust-boundaries)）。

```mermaid
sequenceDiagram
    autonumber
    participant A as Web adapter
    participant P as Pipeline
    participant N as Authenticator
    participant X as Attribute providers
    participant M as MembershipProvider
    participant S as Snapshot source
    participant E as Flat engine
    participant R as RateLimiter
    participant L as Decision listeners
    A->>P: evaluate(HttpFacts)
    P->>P: normalize the path, read CoSec-* parameters, resolve the route
    P->>N: authenticate(credentials)
    par stage A
        P->>X: stage-A attributes, such as the blacklist
    and memberships
        P->>M: memberships, only when the token asks for the provider
    end
    P->>P: ScopeResolver, tenant, app, space and roles
    P->>S: view(scope), from memory or loaded on a miss
    P->>E: plan(request, view)
    P->>X: stage-B attributes the plan names
    P->>E: evaluate(request, view)
    P->>R: rate limit obligations of a Permit
    P->>L: REQUIRED listeners
    P-->>A: Outcome from StatusMapping
    A->>A: write the problem, or continue with the security context
    P-)L: BEST_EFFORT listeners, off the request path
```

- **读取（1）。** 适配器一次性将方法、原始路径、查询、请求头、Cookie、客户端 IP（按转发头策略只读一次，`PIP-16`）与 host 读入 `HttpFacts`。WebFlux 与 Gateway 直接在事件循环启动且不调度，仅在真实挂起后切至 `Dispatchers.Default`；WebMvc 在 Servlet 线程经 `runBlocking` 桥接。
- **路由（2）。** 非法路径或有歧义的 `CoSec-*` 参数返回 `400`。命中[路由映射](./extending.md#route-maps)时生成类型化资源上的 `service:verb`，否则为 `http:path:<path>` 上的 `http:<METHOD>`。
- **认证（3）。** `Authenticator` 校验令牌或 API key；被拒凭证按匿名主体继续，认证器异常或超时返回 `503`。
- **成员关系与 A 阶段（4–5）。** A 阶段属性（如黑名单）与成员关系并行解析（令牌声明，或针对 API key 及带 provider 标记令牌的 `MembershipProvider`，并受 key 上限收窄）。未知或停用主体导致凭证被拒；提供者失败或超时返回 `503`。
- **作用域（6）。** `ScopeResolver` 校验租户、应用（宿主应用或路由 `cosec-app-id` 与凭证应用）及空间成员关系；被拒即为 Deny（[信任边界](../guide/security-model.md#trust-boundaries)）。
- **快照视图（7）。** `SnapshotSource` 从内存返回平台、应用与租户文档，未命中则加载（被黑名单拦截的请求仅读平台文档）。
- **B 阶段（8–9）。** `Engine.plan` 计算候选语句、策略条件、限流规则与租户边界实际可能读取的外部属性（`ATR-8`）；B 阶段提供者按各自超时并行获取，单点失败仅影响该提供者的属性。`AuthorizationChecker` 会同时计划并获取两个阶段的属性。
- **决策（10）。** 引擎返回 `Permit`（含义务）、`Deny` 或 `Indeterminate`。
- **义务（11）。** 按顺序执行限流义务；首个耗尽返回 `429`；限流器故障在 `strictFailure` 下返回 `503`，否则跳过。
- **REQUIRED 监听器（12）。** 在返回结果前执行；失败仅将 Permit 转为 `503`。break-glass 放行至少需要一个 `REQUIRED` 监听器。
- **状态映射与响应（13–14）。** `StatusMapping` 生成状态码、响应头、`problem+json` 响应体及网关 `CoSec-Identity` 转发头；适配器写出拒绝响应或携带安全上下文继续处理（[Web 集成](../integration/web.md)）。
- **BEST_EFFORT 监听器（15）。** 审计日志、指标、追踪、影子监听器及默认 Kafka 通过各自的有界队列在请求路径外异步接收事件。

所有 SPI 调用经由统一包装施加超时（按 `StageBudgets` 切分 `cosec.pipeline.timeout`，快照冷加载使用冷加载超时）并保留外部取消。定时器惰性装配（无挂起零开销）；未建模异常返回 `500`；客户端断开则取消协程并不写响应。

`AuthorizationChecker` 复用后半段路径（视图、属性、引擎）执行[代码中的权限检查](../integration/checks.md)，不执行义务与监听器，且不因单独的 break-glass 返回 `true`。

## 扁平引擎 {#the-flat-engine}

[`Engine.kt`](https://github.com/Ahoo-Wang/CoSec/blob/main/core/engine/src/main/kotlin/me/ahoo/cosec/engine/Engine.kt) 针对单个 `SnapshotView` 求值（编译后的平台文档、租户文档，以及作用域在应用中有角色或租户文档将应用权限策略绑定给 `Anyone` 或主体时的应用文档）。引擎不读时钟、不做 I/O，并拒绝与请求租户或应用不匹配的视图。

### 候选顺序 {#candidate-order}

[`CandidateOrder.kt`](https://github.com/Ahoo-Wang/CoSec/blob/main/core/engine/src/main/kotlin/me/ahoo/cosec/engine/CandidateOrder.kt) 按固定顺序枚举适用策略：

| # | 候选 |
|---|---|
| 0 | 内置黑名单 DENY `cosec:blacklist`。 |
| 1 | 平台文档 `Anyone` 绑定，按策略 id 排序。 |
| 2 | 租户文档 `Anyone` 绑定，按策略 id 排序。 |
| 3 | 已认证主体：按声明顺序的附加策略，随后是平台与租户文档中的主体绑定（按绑定 id）。带角色上限的凭证仅参与 DENY 轮。 |
| 4 | 应用文档角色绑定，随后是租户文档角色绑定：按作用域角色声明顺序，同一角色内按文档顺序。 |
| 5 | 已认证主体：break-glass 绑定，排在最后。 |

绑定仅在匹配应用与空间且未过 `expiresAt` 时生效。缺失或存在歧义（租户与平台定义同 id 但内容不同）的策略会被记录，绝不静默跳过。

### 求值 {#evaluation}

决策类型仅取决于候选集合，与顺序无关：

1. 先检查所有候选的 DENY 语句，首个命中即 `Deny`。
2. 无 DENY 命中时，任何失败的 DENY 或未解析输入（缺失/歧义策略、不可读文档或属性）均产生 `Indeterminate`。
3. 再检查 ALLOW 语句，首个命中即 `Permit`，否则隐式 `Deny`。
4. 若租户存在平台边界，Permit 须同时匹配边界语句方可保留。

完整语义见[安全模型](../guide/security-model.md)。大策略按动作、资源与条件键建立索引；同文档中被多条绑定引用的策略每轮通过惰性分配的位集只求值一次（`ALG-9`）。路径模式按文档设限（`DOC-4`，[路径模式的上界](../policies/language.md#path-pattern-bounds)）。追踪求值（`cosec.pipeline.trace-level` 与 `explain`）位于独立类中，保证非追踪热路径零额外开销。

## 策略快照 {#policy-snapshots}

文档（平台、应用、租户）以 schema 2 JSON 存储，每个修订编译一次并在内存中不可变持有。每次求值的 `SnapshotView` 固定指向各文档的单一修订（`SNP-1`，`SnapshotConsistencyPropertyTest`）。角色与权限简写通过 [`RoleExpansion.effective`](https://github.com/Ahoo-Wang/CoSec/blob/main/core/document/src/main/kotlin/me/ahoo/cosec/document/RoleExpansion.kt) 统一展开，供编译、授出分析、索引与 diff 使用（`ROL-1`、`ROL-2`）。

[`SnapshotSource`](https://github.com/Ahoo-Wang/CoSec/blob/main/core/runtime/src/main/kotlin/me/ahoo/cosec/runtime/snapshot/SnapshotSource.kt) 负责加载与缓存：

- **热路径：** `peek` 为同步内存查找（无 future、无 I/O、事件循环安全），仅未命中走 `load`。
- **单飞与有界编译池：** 同键并发加载共享一次读取与编译，编译运行在有界线程池（每 2 核 1 线程，上限 4）。队列满时重载保留旧文档重试，冷加载重试直至冷加载超时，避免冷副本启动高峰直接触发 `503`（[新副本的代价](../operations/deployment.md#what-a-new-replica-costs)）。同键按加载发起顺序安装（`SNP-2`，`SnapshotInstallOrderPropertyTest`）。
- **有界内存：** 平台文档启动加载且永不淘汰；应用与租户文档按堆四分之一动态计算的上限 LRU 淘汰（`SNP-24`），支持指定键预热。不存在的键隔离在同一份额的独立切片中（`SNP-7`）。
- **重新验证：** 已安装文档每隔 `revalidate-interval`（默认 `10s`，上限 `5m`，不可关闭，`SNP-6`）对权威存储发起条件读取（摘要未变不传正文），兜底丢失的变更通知；变更通知则加速触发重载。冷加载后立即通过条件读取确认。
- **失败即拒绝：** 重载失败保留当前版本并上报滞后；解码或编译失败安装为*失败*状态；冷加载失败或超时返回*失败*；曾存在的键读为缺失按失败处理。失败或缺失的平台文档视为未解析（无 DENY 命中即 `Indeterminate`）。

启用 `cosec-cocache` 时，`SnapshotDocumentStore` 为 [`RedisSnapshotDocumentStore`](https://github.com/Ahoo-Wang/CoSec/blob/main/backends/cocache/src/main/kotlin/me/ahoo/cosec/cocache/snapshot/RedisSnapshotDocumentStore.kt)（Redis 权威存储、CoCache 最长 `local-max-age` 本地副本、条件读绕过本地副本、失效通道推送变更）；否则 starter 使用内存实现。详见[存储](../operations/storage.md)与[配置](../operations/configuration.md)。

## 控制面 {#control-plane}

`cosec-control` 是唯一的策略写入组件，数据面实例只读。它运行在同一条请求 Pipeline 之后，挂载在 `cosec.control.http.base-path`。

```mermaid
sequenceDiagram
    autonumber
    participant O as Operator
    participant C as Control plane
    participant R as Redis
    participant D as Data-plane instances
    O->>C: propose a change on revision n
    C->>C: authorize, analyze grants, check and compile the candidate
    O->>C: start the shadow window
    C->>R: stage the candidate
    D->>R: read the candidate
    D->>D: evaluate sampled requests on it too
    D->>R: report outcome counts
    C->>R: read the reports, close the window
    O->>C: approve, when the change needs it
    O->>C: publish, acknowledging the shadow numbers
    C->>C: check and compile again on the current heads
    C->>R: write revision n+1, then move the head if it is still n
    R-)D: change notification
    D->>R: conditional read, install revision n+1
```

安全机制：

- **修订：** 发布先写入不可变修订记录，再在 head 仍等于基线时原子推进 head；历史、diff 与回滚沿父修订链读取。
- **变更：** 条目级编辑使用数据面编译器校验，head 前移后标记为 `CONFLICTED` 直到变基。每份文档仅有一个暂存槽。
- **授权：** 每步操作均以操作者身份（针对文档资源的 `cosec:*`）依据已确认的最新 head 授权，并在结束时复核，使大变更只需确认寥寥数次文档而非逐条确认（`CTL-8`）。无法证明受限的授予将升级审批。
- **影子窗口：** 实例按 `cosec.authorization.shadow.sample-rate` 采样真实流量同步求值候选并上报差异（`SAME`、`WIDENED`、`NARROWED` 等）。暂存的平台限制与属性声明不影响线上执行（`SNP-10`）。任一实例编译或求值失败即阻塞发布，因此控制面与数据面必须注册相同的 `AttributeProvider`。存在差异或样本不足时，发布须显式确认结果。
- **break-glass：** 仅能经控制面创建，需要第二人审批、过期时间与 `REQUIRED` 变更监听器。
- **维护：** `ControlMaintenanceScheduler` 通过 `ControlStore` 租约（`acquireLease` / `releaseLease`）定期回收旧修订并关闭到期影子窗口（[修订、历史与回滚](../operations/storage.md#revisions-history-and-rollback)）。

工作流详见[测试策略](../policies/testing.md)。

## 不变量 {#invariants}

每条不变量均由自动化测试守护，绝不可为通过构建而削弱守卫。规范性规则位于 [`test/conformance/src/test/resources/rules/`](https://github.com/Ahoo-Wang/CoSec/tree/main/test/conformance/src/test/resources/rules)，`:conformance:mutationCheck` 通过主动注入缺陷（[`test/conformance/mutants/`](https://github.com/Ahoo-Wang/CoSec/tree/main/test/conformance/mutants)）验证守卫有效。

| 不变量 | 原因 | 守卫 |
|---|---|---|
| **拒绝优先。** 无论来源与顺序，ALLOW 绝不胜过已匹配的 DENY。 | 防止新增策略意外放大权限。 | `EnginePropertyTest`（`P1'`、伪代码对照）、`ALG-1` 场景 |
| **失败即拒绝。** 缺失或不可读数据绝不放行，错误返回 `503` 或 `500`，绝不返回 `200`（例外见[安全模型](../guide/security-model.md#the-two-documented-exceptions)）。 | 依赖故障不得打开闸门。 | `EnginePropertyTest`（`P9`）、`PipelineTest`、`CoCacheRevocationReaderTest`、`SafeDefaultsTest` |
| **唯一决策路径。** 状态码与 problem 响应体仅由 `StatusMapping` 生成，适配器不接触 `Decision`。 | 保证三种适配器应答逐字节一致。 | `OneDecisionPathTest`、`WebAdapterParityTest` |
| **不阻塞事件循环。** 数据面 SPI 均挂起，存储读写与摘要计算离开调用线程，`peek` 零 I/O。 | 阻塞 Netty 线程会卡死同线程所有请求。 | `SnapshotStoreBlockHoundTest`、`RedisSnapshotDocumentStoreTest`、`PipelineBlockHoundTest`、`SuspendingRedisRateLimitingTest`、`RuntimeBoundaryTest` |
| **纯粹引擎与 Permit 后义务。** 引擎无 I/O 无状态；被拒绝请求绝不消耗限流许可。 | 保证高性能、可预测、可解释，并防止被拒流量耗尽配额。 | `EnginePurityTest`、`RateLimitObligationTest` |
| **快照缓存永不过期且读失败必抛异常**，不受 CoCache 覆盖影响。 | Redis 是权威存储，过期或静默吞错会丢失策略。 | `CacheTtlPolicyTest`、`StrictCacheFailureTest` |
| **单次求值每份文档固定一个修订**，按加载顺序安装。 | 防止单次决策混用同一文档的两个修订。 | `SnapshotConsistencyPropertyTest`、`SnapshotInstallOrderPropertyTest` |
| **热路径改动须附 JMH 前后对比。** | 授权位于每个请求的必经路径。 | `EngineAuthorizationBenchmark`、`PipelineBenchmark`（评审） |
| **8.x 内冻结共享 Redis 布局**（`FrozenLayout`：键、脚本字段、失效通道；新格式使用新键空间）。 | 保障相邻次版本混跑时吊销、计数与文档语义一致。 | `FrozenLayoutTest`、`FrozenScriptsTest`、`RedisAuthStateCacheTest`、`SNP-26` |
| **公共签名仅有意变更。** 发布库模块须与 `api/<project>.api` 一致。 | 避免无意破坏调用方与 SPI 实现。 | `checkKotlinAbi`、`SpiMarkerTest` |

## 性能 {#performance}

三套 JMH 基准衡量热路径开销：

- **`EngineAuthorizationBenchmark`**（`core/engine/src/jmh`）：纯引擎测试，覆盖 `global`、`role`、`none` 与 `role-heavy`（3 条全局策略、2 条附加策略、50 个应用权限），分别测试 0、1 与 8 条边界语句。
- **`PipelineBenchmark`**（`test/e2e/src/jmh`）：基于已预热 CoCache/Redis 快照的端到端 `Pipeline.evaluate`，覆盖 `global`、`role`、`none`、`anonymous`、`blacklist`、`blocked`、`listener` 与 `routed`（含路由映射查找）。
- **`EdgeRequestBenchmark`**（`test/e2e/src/jmh`）：模拟真实请求（14 个请求头、bearer 令牌、2 个 Cookie、3 跳 `X-Forwarded-For`）经过 `HttpFacts`（零拷贝请求头/Cookie 视图，`PIP-32`）、WebFlux 过滤器、Servlet 过滤器及 `gatewayFilters`（剥离、Pipeline、末跳转发）的适配器开销。在 4 vCPU CI runner 上，基于视图的读取将单请求分配控制在 `HttpFacts` 约 2.4 kB、WebFlux 约 10.0 kB、Servlet 约 19.5 kB、`gatewayFilters` 约 19.9 kB。

8.x 在所有可比场景中均不得慢于 7.x，由 [`jmh-v7-v8.yml`](https://github.com/Ahoo-Wang/CoSec/blob/main/.github/workflows/jmh-v7-v8.yml) 把关（8.x/7.x 中位数比值 ≥ 100 %；8.0 准入测试中引擎达 7.x 的 364–601 %，Pipeline 达 126–219 %）。在 Apple M4 单线程下，热快照完整走过 Pipeline 耗时**低于 2 µs**，`global`、`role`、`none` 与 `anonymous` 场景单请求分配 **3–5 kB**。完整结果见 [`docs/perf/`](https://github.com/Ahoo-Wang/CoSec/tree/main/docs/perf)。

### 检查一个变更的开销 {#what-checking-a-change-costs}

控制面在请求路径之外校验变更，受[条目预算](../policies/language.md#entry-budgets)（默认值位于 10k 行）、8 MB 文档上限与 50,000 条角色派生绑定上限约束。单机内存实测（`core/control` 中的 `DocumentBudgetMeasurement`）：

| 策略、语句、绑定 | 存储大小 | 编译 | 提议（信任根） | 提议（租户管理员） | 变基 | 发布 |
|---|---|---|---|---|---|---|
| 1k、2k、1k | 275 KB | 8 ms | 99 ms | 89 ms | 97 ms | 96 ms |
| 10k、20k、10k | 2.7 MB | 41 ms | 591 ms | 495 ms | 502 ms | 478 ms |
| 30k、60k、30k | 8.3 MB | 59 ms | 1,124 ms | 1,403 ms | 1,480 ms | 1,166 ms |
| 100k、200k、100k | 27.9 MB | 181 ms | 3,800 ms | 4,682 ms | 5,323 ms | 4,025 ms |

受 8 MB 文档上限与 50,000 条派生绑定约束的角色与目录场景：

| 文档 | 存储大小 | 编译 | 提议（信任根） | 提议（租户管理员） | 变基 | 发布 |
|---|---|---|---|---|---|---|
| 租户：50,000 个角色，无权限 | 2.2 MB | 5 ms | 751 ms | 880 ms | 954 ms | 748 ms |
| 租户：150,000 个角色，无权限 | 6.8 MB | 11 ms | 2,186 ms | 2,689 ms | 3,129 ms | 2,239 ms |
| 租户：500 个角色 × 100 个权限（派生 50,000 条） | 309 KB | 14 ms | 72 ms | 126 ms | 37 ms | 84 ms |
| 租户：1 个角色 × 50,000 个权限 | 428 KB | 16 ms | 100 ms | 197 ms | 24 ms | 135 ms |
| 应用：150,000 个权限的目录 | 5.8 MB | 148 ms | 317 ms | | 504 ms | 383 ms |
| 应用：50,000 个权限的目录 + 系统角色 `*` | 1.9 MB | 73 ms | 198 ms | | 81 ms | 150 ms |

授出分析跳过未变策略与语句（`CTL-50`），按动作服务索引授出者 ALLOW，并将单次分析封顶在 4,000,000 次比较，超出部分标记为 `TOO_LARGE` 升级审批（`CTL-49`，`SaasAppChangeMeasurement`）：

| 变更（20,000 条语句的策略，1,200–20,000 条授出者 ALLOW） | 优化前 | 优化后 |
|---|---|---|
| 不触及该 20,000 条语句策略的变更 | 33.4 s | 1 ms |
| 放宽其最后一条语句 | 33.4 s | 9 ms |
| 由持有相同权限者授出 12 个角色 × 100 个权限 | | 15 ms（60,600 次比较） |
| 2,000 个片段对照 20,000 条同动作已持有 ALLOW | 约 15 s | 1.4 s，随后 `TOO_LARGE` |

#### 多租户下的存储 {#the-store-at-many-tenants}

单租户发布的存储读写量不随租户总数增长：策略反向引用以集合存放，每个引用方修订占一个成员，每次发布仅更新自身成员（`CTL-44`，`SaasScaleMeasurement`，每租户 5 个自定义角色 × 20 个应用权限 + 20 条角色绑定）：

| 租户文档 | 单个反向引用集合 | 新租户发布 | 移除 2 个引用 | 应用删除共享权限 | 单次回收 |
|---|---|---|---|---|---|
| 10,000 | 10,000 成员，146 KB | 新增 21 成员（约 15 B/个）+ 自身索引/记录/head：约 10 KB | 删除 2 成员（约 20 KB），不读集合 | 读 1 个集合，146 KB，6 ms | 读 10,000 个索引与 head，无写入，43 ms |
| 50,000 | 50,000 成员，732 KB | 同上 | 同上 | 读 1 个集合，732 KB，12 ms | 读 50,000 个索引与 head，无写入，155 ms |

应用或平台删除检查仅读一个集合而不读任何租户文档，50 个租户并发发布全部成功且无条件写冲突，每次成员增删对应一次命令和一次发往控制面实例的失效消息（[存储](../operations/storage.md#redis-keys)）。

### 测量方法 {#measuring}

通过 Gradle 运行冒烟基准（默认 1 fork × 1 预热 × 1 测量；可通过 `-PjmhWarmupIterations`、`-PjmhIterations`、`-PjmhFork`、`-PjmhProfilers`、`-PjmhJavaVersion` 覆盖）：

```bash
./gradlew :engine:jmh -PjmhIncludes=EngineAuthorizationBenchmark
./gradlew :e2e:jmh -PjmhIncludes=PipelineBenchmark      # 需要 localhost:6379 上的 Redis
```

正式对比版本时，构建并直接运行 JMH jar：

```bash
./gradlew :e2e:jmhJar
java -jar test/e2e/build/libs/e2e-*-jmh.jar 'PipelineBenchmark.evaluate' \
  -f 3 -wi 5 -i 10 -w 2s -r 2s -prof gc -rf json -rff jmh.json \
  -jvmArgsAppend "-Dlogback.configurationFile=$PWD/config/logback-jmh.xml"
```

**直接运行 jar 时务必传入 `-jvmArgsAppend -Dlogback.configurationFile=…`。** 否则 Logback 默认按 `DEBUG` 输出日志，测量结果会被日志开销主导（Gradle 的 `jmh` 任务已自动传入该参数）。

在 CI 中，`jmh-ab.yml` 以 head/base 比值比较两个 ref（[`scripts/jmh-ab/README.md`](https://github.com/Ahoo-Wang/CoSec/blob/main/scripts/jmh-ab/README.md)），`jmh-v7-v8.yml` 对比 8.x 与 7.x。

- **避免在繁忙机器上测数：** 在空闲机器上用**同一个 JDK** 紧邻运行前后两次测量，小于误差列的差异视为噪声。在共享 CI runner 上，仅同一作业内的比值有参考意义。

**下一步：** 在[扩展 CoSec](./extending.md)中添加自定义认证器、属性提供者、监听器与存储。
