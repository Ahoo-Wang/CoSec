---
title: "配置"
description: "每个 cosec.* 配置项的类型、默认值与作用。"
---

# 配置 {#configuration}

本页是 starter 绑定的全部 `cosec.*` 配置项、自动推导的运行时上限以及影响 CoSec 行为的 `cocache.*` 配置项的唯一参考；其他页面提及配置项时链接至此查阅类型与默认值。

除标注 **必填** 外，所有配置项均为可选，且仅在对应模块位于 classpath 上时生效（[模块](../guide/introduction.md#modules)）。时长采用 Spring 格式（`500ms`、`10s`、`7d`），数据大小写作 `16MB`，集合与列表支持逗号分隔字符串或 YAML 列表，枚举值不区分大小写。7.x 中已删除或改名的配置项见[升级](./upgrading.md#removed-and-renamed-properties)。

## 未知配置项 {#unknown-properties}

只要环境中出现 CoSec 不读取的 `cosec.*` key，启动即失败（即使 `cosec.enabled=false`），防止拼错、改名或已删除的配置静默失效。没有任何配置项可关闭此检查。位于 classpath 的 `META-INF/spring-configuration-metadata.json` 中声明的 key，或位于 map/list 配置项之下的 key，均视为已知。报错会列出全部未知 key，附带[已删除与改名 key 对照表](./upgrading.md#removed-and-renamed-properties)链接，并将因改为[自动计算](#computed-not-configured)而退役的 key 标为 `no longer a property` 并给出替代项。

此检查在创建任何 bean 之前执行（开启 `spring.main.lazy-initialization=true` 时同样执行），与 starter 的其余启动检查（缺失模块、网关暴露 actuator 端点、Redis 淘汰策略、从副本读取、缺少 `MembershipProvider` 的 API key）一并生效。

key 按 Spring binder 规则归一化：`revalidate-interval`、`revalidateInterval`、`revalidate_interval` 以及环境变量 `COSEC_AUTHORIZATION_SNAPSHOT_REVALIDATEINTERVAL`（全大写、点转下划线、去掉连字符）均合法。其余拼写一律拒绝——无论是笔误（`COSEC_PIPELINE_TIMEUOT`）还是多余下划线（`COSEC_AUTHORIZATION_SNAPSHOT_REVALIDATE_INTERVAL`，会被解析为 `cosec.authorization.snapshot.revalidate.interval`）。若存在相近的已知 key，报错会提示正确写法（如 `..._REVALIDATE_INTERVAL` 提示 `COSEC_AUTHORIZATION_SNAPSHOT_REVALIDATEINTERVAL`，`COSEC_PIPELINE_TIMEUOT` 提示 `COSEC_PIPELINE_TIMEOUT`）。连字符连接的单词在环境变量中直接拼接：`eviction-check` → `COSEC_AUTHORIZATION_SNAPSHOT_EVICTIONCHECK`，`memberships-on-refresh` → `COSEC_JWT_SESSION_MEMBERSHIPSONREFRESH`。

**Kubernetes Service 链接豁免。** Kubernetes 为名为 `cosec` 或 `cosec-*` 的 Service 自动注入的环境变量（如 `COSEC_GATEWAY_SERVICE_HOST` → `cosec.gateway.service.host`）**仅**在进程环境变量中且**仅**匹配以下精确格式时跳过，其中 `<SVC>` 为 `COSEC` 或 `COSEC_<NAME>`：

- `<SVC>_SERVICE_HOST`、`<SVC>_SERVICE_PORT`、`<SVC>_SERVICE_PORT_<PORT NAME>`
- `<SVC>_PORT`，且值以 `tcp://`、`udp://` 或 `sctp://` 开头
- `<SVC>_PORT_<port>_<TCP|UDP|SCTP>` 及其 `_PROTO`、`_PORT`、`_ADDR` 后缀

其余 `COSEC_*` 变量（如 `COSEC_JWT_SECRT`）以及 `application.yaml`、系统属性中的同名 key 仍会导致启动失败。在 Pod 上设置 `enableServiceLinks: false` 可完全避免注入（[故障排查](./troubleshooting.md#startup-fails-on-an-unknown-property)）。

## 由计算得出，而非配置 {#computed-not-configured}

可由已配置期限、机器资源或内置上限推导出的值不设配置项。启动时会以 `CoSec derived, not configured:` 开头各打印一行（数据面一行、控制面一行），写明推导结果与依据。

| 值 | 计算方式 / 常量 | 依据 |
|---|---|---|
| 快照未确认滞后 `WARN` | 6 轮（默认 `60s`） | [`cosec.authorization.snapshot.revalidate-interval`](#snapshot) |
| 快照未确认滞后 `ERROR`（陈旧） | 30 轮（默认 `5m`） | 同上 |
| 冷加载文档等待超时 | 管道超时的 40 %，至少 `1ms`（默认 `2s`） | [`cosec.pipeline.timeout`](#pipeline) |
| 文档编译线程数 | 每 2 核 1 个，限定在 `[1, 4]` | `Runtime.availableProcessors()` |
| 每轮重新确认并发数 | `16`（常量；耗时超过间隔时首尾相接执行） | — |
| 吊销表本地副本（`RevokedTokenCache`、`RevokedSubjectCache`） | 堆的 1/8，按每对 `290 + 230` B 计（2 GiB 时每表 516,222 条）。不足时 `cocache.misses`（`cocache_misses_total`）上升而 `cocache.local.size` 触顶 | 堆（`Runtime.maxMemory()`） |
| 已校验令牌缓存 | 堆的 1/16，按 `令牌长度 × 5` B 计重（2 GiB 时 128 MiB）。不足时 `cosec.token.cache.evictions` 上升 | 同上 |
| Redis 中进行中的社交登录上限 | Redis 内存（`maxmemory`，否则 `total_system_memory`，启动时读一次）的 1/64，每条 512 B；读不到时回退 `100,000` 并记 `WARN` | Redis `INFO memory` |
| 单实例成员关系缓存上限 | 堆的 1/64，每主体 3,072 B（2 GiB 时约 10,900 个）；淘汰后按需重新加载 | 堆（`Runtime.maxMemory()`） |
| 读取 `CoSec-Identity` 宿主的请求头上限（`server.max-http-request-header-size`） | 未设置时取 `cosec.pipeline.identity.max-size` + 8 KB（默认 `16KB`），写入绑定后的 `ServerProperties`（覆盖 Netty、Tomcat、Jetty 与控制面服务端口）。运维显式设置的值会保留（小于推导值时记 `WARN`） | [`cosec.pipeline.identity.max-size`](#pipeline) |
| `BEST_EFFORT` 决策监听器队列容量 | 堆的 1/64 由各 `BEST_EFFORT` 监听器均分，按每事件 1 KB（`off`）或 8 KB（`full`/`exhaustive`）计：2 GiB、4 个监听器时每个容纳 8,192 条（不追踪）或 1,024 条（追踪）。不足时 `cosec.listener.dropped` 上升 | 堆、监听器数、`trace-level` |
| 常驻租户文档与应用文档上限 | 已持有数 + 堆的 1/4（扣去“不存在”条目份额）剩余空间除以典型常驻 `DocumentWeight`（典型租户约 34.6 KB → 2 GiB 时约 14,500 个）；每轮重新确认及淘汰前重算，最低 64。控制面同进程运行时三方各占 1/3（数据面快照源、控制面快照源、控制面文档缓存）。突发容差至多 `min(2 × 上限, 上限 + 4096)`。不足时 `cosec.snapshot.evictions` 上升而 `cosec.snapshot.installed` 停在 `cosec.snapshot.bound` | 堆（`Runtime.maxMemory()`） |
| “不存在”租户 id 与应用 id 上限 | 文档 1/4 份额中固定的 1/16，每条 512 B（2 GiB 时 65,280 个租户 id、256 个应用 id；应用最低 64），与常驻文档空间隔离 | 同上 |
| 变更监听器队列容量 | 堆的 1/32（2 GiB 时 64 MiB）。不足时 `cosec.control.listener.lost` 上升 | 同上 |
| CoCache 快照冷加载本地副本存活期 | 3 × 重新确认间隔（默认 `30s`）；覆盖缓存定制器与 `cocache.*` | [`cosec.authorization.snapshot.revalidate-interval`](#snapshot) |
| `Authenticator` 阶段超时 | 管道超时的 20 %（默认 `1s`）；超时返回 `503` | [`cosec.pipeline.timeout`](#pipeline) |
| `MembershipProvider` 及缓存填充超时 | 10 %（`500ms`）；超时或失败返回 `503` | 同上 |
| 默认 `AttributeProvider` 超时 | 未自设超时时为 6 %（`300ms`）；超时则属性不可用（语句依赖时返回 Indeterminate） | 同上 |
| `RateLimiter` 超时 | 10 %（`500ms`）；超时由规则的 `strictFailure` 决定（`503` 或跳过） | 同上 |
| CoSec 吊销读取器每次读取（先令牌后主体） | 认证超时的 30 %（`300ms`），两次读取合计不超认证预算。超时视作 Redis 不可读（除非开启 `fail-closed` 否则放行；刷新始终失败）。自定义 `RevocationReader` 自行限流超时（[扩展](../architecture/extending.md)） | 同上 |
| 单个 `REQUIRED` 决策监听器超时 | 20 %（`1s`）；超时或失败将 Permit 转为 `503` | 同上 |
| 全部 `REQUIRED` 变更监听器总超时（发布、break-glass） | 管道超时的 100 %（`5s`）；超时返回 `503` | 同上 |
| 控制 API 请求总期限 | 由调用方经取消传播控制；内部等待受各阶段预算与 CoCache 命令超时约束（[从代码中修改策略](../integration/checks.md#changing-policies-from-your-code)） | 调用方 |
| 关闭时每组监听器排空时长（决策、变更、Kafka 审计、Kafka 变更） | 关闭阶段的 1/6（Spring 默认 `30s` 时为 `5s`）；六次顺序排空合计不超一个阶段 | `spring.lifecycle.timeout-per-shutdown-phase` |
| 未知主体负缓存（`MembershipLoader`） | `5s`（常量）；`invalidate` 时立即清除；加载失败从不缓存（[成员关系](../integration/authentication.md#memberships)） | — |
| 影子报告与实例状态上报周期 | `min(状态存活期 / 6 = 10s, min-duration / 5)`，至少 `1s` | [`cosec.control.shadow.min-duration`](#control-plane) |
| 控制面修订回收周期 | `1h`（常量）；回收条件由 `min-age` 与 `max-count` 决定 | — |
| 单文档修订记录总大小上限 | `max-count × 8 MB`（默认 `400 MB`）；超出时删除 `max-count` 之外最旧记录，不论是否早于 `min-age` | `max-count` |
| 单文档修订索引超出 `max-count` 的条目上限 | `8 MB / 320 B` = `26,214` | 文档上限（`8 MB`） |
| 单条变更记录大小上限 | 最大请求体（`10 MB`）+ 文档上限（`8 MB`）= `18 MB`；超出时提议或步骤返回 `422` | 文档上限 |
| 单文档未结束变更记录总大小上限 | `max-count × 8 MB`（默认 `400 MB`）；超出时新变更返回 `409` `OPEN_LIMIT` | `max-count` |
| 单文档已结束变更记录总大小上限 | 按条数封顶（`max-count × 18 MB` = 默认 `900 MB`）；连同修订、未结束变更与索引，单文档至多约 1.7 GB（[存储](./storage.md#how-much-one-document-stores)） | `max-count` |
| 孤立记录 / 未写入变更的清理年龄 | 1 轮回收间隔（`1h`） | 回收间隔 |
| 控制面巡检影子窗口周期 | `min-duration / 15`，限定在 `[250ms, 1m]`（默认 `1m`） | [`cosec.control.shadow.min-duration`](#control-plane) |
| 控制 API 最大请求体 | 提议、`:apply` 及其校验为 `10 MB`（`8 MB` 文档上限 + `2 MB` 外层）；其他路由为 `64 KB`（默认 8 KB 请求头的 8 倍） | 文档上限；请求头大小 |
| 控制面在途工作预算 | 堆的 1/8（2 GiB 时 256 MiB）：带文档请求体按 `字节数 × (64 + 8)` 计重，未缓存文档按 `(存储字节 + 160 × 派生角色授权数) × 12` 计重；启动日志写明最大请求体重量与并发上限 | 堆（`Runtime.maxMemory()`） |
| 控制调用等待工作预算超时 | 管道超时的 50 %（默认 `2.5s`）；超时返回 `503` | [`cosec.pipeline.timeout`](#pipeline) |
| 吊销缓存本地副本初始容量与空闲过期 | 无（自动伸缩；由 `local-max-age` 控制过期） | — |

**阶段预算下限与吊销失败即放行。** 每个阶段份额最低为 `1ms`；`cosec.pipeline.timeout` 低于 `20ms` 时，两次吊销读取可能超过认证超时。调低 `cosec.pipeline.timeout` 会同步缩短吊销读取预算（如 `1s` 时为 `60ms`），令牌校验阶段在读取超时时会失败即放行，除非开启 `cosec.authentication.revocation.fail-closed=true`（[已写明的例外](../guide/security-model.md#the-two-documented-exceptions)）。

**统一堆预算（`HeapBudget`）。** 六项堆份额（吊销表 1/8、令牌缓存 1/16、决策监听器 1/64、变更监听器 1/32、快照文档 1/4、成员关系 1/64）合计恰好占堆的 32/64（一半），另一半留给宿主与 GC 余量。启动日志打印 `heap <n> MiB (Runtime.maxMemory())` 及各项推导上限。容器未指定 `-Xmx` 时 JVM 默认仅取内存上限的 1/4，请显式配置 `-Xmx`（[内存](./deployment.md#memory)）。

**请求头上限生效位置。** 在读取 `CoSec-Identity` 的宿主上，推导出的上限在环境就绪后直接写入绑定后的 `ServerProperties`（`maxHttpRequestHeaderSize`），不会写入任何属性源。`environment.getProperty("server.max-http-request-header-size")` 仍为 `null`；需读取生效值时请读取 `ServerProperties`。

被自动计算取代的已退役 key 会作为[未知配置项](#unknown-properties)导致启动失败，并注明 `no longer a property` 及替代项。

## 功能开关 {#feature-switches}

布尔开关仅接受 `true` 或 `false`（不区分大小写，两侧无空格）；枚举开关（`cosec.pipeline.mode`、`cosec.pipeline.caller`、`cosec.api-key.store`）仅接受列出值；省略则取默认值。其他任意值（`1`、`on`、空串）都会导致启动失败（[开关无法读取导致启动失败](./troubleshooting.md#startup-fails-on-an-unreadable-switch)）。显式设为 `false` 的开关会出现在[启动摘要](./observability.md#startup-summary)中。

| 配置项 | 类型 | 默认值 | 控制的功能 |
|---|---|---|---|
| `cosec.enabled` | boolean | `true` | 全部 CoSec 自动配置（为 `false` 时，网关剥离客户端身份头与未知配置项检查仍生效）。 |
| `cosec.authentication.login.enabled` | boolean | `true` | 登录相关 bean（`CompositeAuthentication`、`TokenCompositeAuthentication`、社交登录）。不影响管道中的请求认证。 |
| `cosec.authentication.login.social.enabled` | boolean | `true` | 社交登录（`cosec-social`；依赖 `cosec.authentication.login.enabled`）。 |
| `cosec.jwt.enabled` | boolean | `true`（`gateway` 模式下为 `false`） | JWT 签发、校验与吊销。关闭后所有令牌被拒（`token-invalid`），无令牌请求按匿名处理。 |
| `cosec.api-key.enabled` | boolean | `false` | [API key](../integration/authentication.md#api-keys)。仅接受 `true`/`false`。需要 `MembershipProvider` bean（官方 `cosec-gateway-server` 镜像不含此 bean，见[部署](./deployment.md#the-image)）。 |
| `cosec.audit.enabled` | boolean | `true` | 审计日志监听器，并与 `cosec.audit.kafka.enabled` 共同控制 Kafka 审计监听器。 |
| `cosec.audit.kafka.enabled` | boolean | `true` | Kafka 审计监听器（需要 `cosec-kafka` 与 `KafkaOperations` bean）。 |
| `cosec.metrics.enabled` | boolean | `true` | 指标监听器与[快照指标](./observability.md#snapshot-metrics)（需要 `cosec-micrometer` 与 `MeterRegistry` bean）。显式设为 `true` 但缺 `cosec-micrometer` 时启动失败；未设置时保持可选。 |
| `cosec.ip2region.enabled` | boolean | `true` | `ext.ip2region.*` 属性提供者（`cosec-ip2region`）。 |
| `cosec.ip2region.ipv6-location` | string | 无 | IPv6 `.xdb` 数据库的 Spring 资源路径（`file:`、`classpath:`），与内置 IPv4 库一同加载。未设置时 IPv6 归属地不可用；路径不存在则启动失败。 |
| `cosec.openapi.enabled` | boolean | `true` | OpenAPI bearer 认证定制器（`cosec-openapi`）。 |
| `cosec.control.enabled` | boolean | `true` | 当 classpath 包含 `cosec-control` 与 `cosec-cocache` 时启用控制面（路由需要 WebFlux 或 WebMvc）。关闭后以只读方式读取策略文档与候选（[控制面](#control-plane)）。 |
| `cosec.authorization.shadow.enabled` | boolean | `true` | 参与影子窗口求值与上报（`cosec-cocache`；见[影子窗口](#shadow-windows)）。 |
| `cosec.authorization.snapshot.prewarm-host-apps` | boolean | `true` | 启动时预热并常驻本宿主声明的应用（[快照](#snapshot)）。 |
| `cosec.gateway.identity.enabled` | boolean | `true` | 在 Spring Cloud Gateway 宿主上转发 `CoSec-Identity`（[网关身份](#gateway-identity)）。 |

无开关、自动启用的功能：

- **链路追踪**：classpath 存在 `cosec-opentelemetry` 即启用（[追踪](./observability.md#tracing)）。
- **限流器**：存在 `ReactiveStringRedisTemplate` bean（`cosec-cocache`）时使用 `ReactiveRedisRateLimiter`，否则使用单实例 `LocalRateLimiter`（[限流](#rate-limiting)）。
- **令牌吊销**：启用 JWT 时始终开启（[启动](./troubleshooting.md#startup-fails-without-a-token-store)）。
- **`cosecServiceGenerator` actuator 端点**：同时存在 `cosec-openapi`、springdoc 与 Actuator 时启用；通过 `management.endpoint.cosec-service-generator.access` 控制访问（Spring Boot 默认 `unrestricted`）。

## Key 前缀 {#key-prefix}

同一部署写入 Redis 的全部 key——快照文档、控制面记录、影子报告、吊销、成员关系、API key、限流计数器与 OAuth 状态——共用一个前缀（[Redis key](./storage.md#redis-keys)）。前缀不同的部署互不共享任何数据。CoCache 拒绝同一应用内存储空间重叠的缓存（[故障排查](./troubleshooting.md#startup-fails-on-overlapping-cache-keys)）。旧版分功能前缀（`cosec.authorization.snapshot.key-prefix`、`cosec.authorization.cache.key-prefix`、`cosec.api-key.key-prefix`）会导致启动失败（[故障排查](./troubleshooting.md#startup-fails-on-a-removed-key-prefix)）。

| 配置项 | 类型 | 默认值 | 作用 |
|---|---|---|---|
| `cosec.key-prefix` | string | `cosec` | 所有 Redis key 的统一前缀：仅允许 ASCII 字母、数字、`_`、`.`、`-`（如 `cosec`），或用花括号整体包裹作为 Redis Cluster hash tag（如 `{cosec}`）。包含 `:` 等其他字符会导致启动失败，防止前缀嵌套（[故障排查](./troubleshooting.md#startup-fails-on-the-key-prefix)）。同一部署的所有服务、控制面及 `cosec-migrate --key-prefix` 必须一致。带 hash tag 的前缀（如 `{cosec}`）会让 Redis 限流计数器全部落在同一个 Cluster slot（[限流](../policies/rate-limiting.md)）。 |

## 管道 {#pipeline}

`cosec.pipeline.*`：请求读取、运行模式与超时控制。

| 配置项 | 类型 | 默认值 | 作用 |
|---|---|---|---|
| `cosec.pipeline.timeout` | duration | `5s` | 单次请求完整求值超时；超时返回 `503` `unavailable`。各阶段超时均按比例由此推导（[由计算得出，而非配置](#computed-not-configured)）。 |
| `cosec.pipeline.allow-query-token` | boolean | `false` | 允许从 `authorization` 查询参数读取访问令牌。默认关闭，避免令牌泄露至访问日志、浏览器历史与 `Referer`。 |
| `cosec.pipeline.allow-cookie-token` | boolean | `false` | 允许从 `authorization` cookie 读取访问令牌。默认关闭；仅在做好 CSRF 防护时开启（[认证](../integration/authentication.md)）。 |
| `cosec.pipeline.api-key-header` | string | `X-API-Key` | 携带 API key 的请求头名。策略编译器禁止引用该头，与其余凭证头一致（[请求头](../policies/language.md#headers)）。 |
| `cosec.pipeline.trace-level` | `off`、`full`、`exhaustive` | `off` | 引擎求值追踪级别，附在决策事件的 `evaluationTrace` 字段（`off` 或未进入引擎时为 `null`）。级别越高开销越大。 |
| `cosec.pipeline.mode` | `enforce`、`gateway` | `enforce` | `enforce`：宿主基于策略决策。`gateway`：位于 CoSec 网关后的服务读取 `CoSec-Identity`，不装配认证器、API key、快照、策略、控制面与 Redis（[网关之后的服务](../integration/web.md#services-behind-the-gateway)）；`cosec.jwt.enabled` 默认为 `false`（若兼作签发方需显式设 `true`）。非法值、在 Spring Cloud Gateway 宿主上设置，或未声明 `only-gateway-can-reach=true` / `only-trusted-callers-can-reach=true` 时均启动失败。 |
| `cosec.pipeline.caller` | `credential`、`forwarded-identity` | `credential` | `enforce` 模式下的调用方来源。`credential`：校验请求携带的令牌或 API key。`forwarded-identity`：信任 `CoSec-Identity` 同时保留 `enforce` 装配（快照、控制面），供独立控制面宿主及内嵌控制面的 IAM 服务使用。可设 `cosec.jwt.enabled=false` 避免持有签名密钥（仍读取令牌表以检查审批人吊销）。在 Spring Cloud Gateway 宿主上、启用 hidden-method 过滤器或缺少可达性声明时启动失败。Web 适配器不对请求决策：宿主自有路由必须在网关授权；控制面操作由控制面按所声明的主体授权。 |
| `cosec.pipeline.identity.only-gateway-can-reach` | boolean | `false`（未设 `only-trusted-callers-can-reach=true` 时必填） | 在 `gateway` 模式或 `caller=forwarded-identity` 下，运维声明仅网关可访问本宿主（NetworkPolicy、双向 TLS、私有网络）。必须为精确的 `true`，启动时记录一行 `INFO`。带身份门的宿主同时禁止 hidden-method 过滤器（`spring.mvc.hiddenmethod.filter.enabled`、`spring.webflux.hiddenmethod.filter.enabled` 或 `HiddenHttpMethodFilter` bean）（[网关后面的服务](./deployment.md#services-behind-the-gateway)）。 |
| `cosec.pipeline.identity.only-trusted-callers-can-reach` | boolean | `false` | 供服务直连宿主（如带服务端口的控制面宿主）使用的声明：仅网关与指定服务可访问。满足与 `only-gateway-can-reach` 相同的启动检查。非运行时防护：任何可达工作负载均可声明任意主体。 |
| `cosec.pipeline.identity.max-age` | duration | `60s` | 在 `gateway` 模式或 `caller=forwarded-identity` 下，签发时间早于 `max-age + cosec.authentication.revocation.skew` 的 `CoSec-Identity` 被拒，返回 `401` `token-expired`。 |
| `cosec.pipeline.identity.max-size` | data size | `8KB` | 在 `gateway` 模式或 `caller=forwarded-identity` 下，超大 `CoSec-Identity` 返回 `400` `invalid-request`。8.x 不会调低默认值，所有 8.x 写入方均不超出此限。未设置 `server.max-http-request-header-size` 时据此推导（[由计算得出，而非配置](#computed-not-configured)）。同时使用 `HttpControlService` 中继调用方的宿主若低于 `6KB` 则启动失败。 |

## 授权 {#authorization}

`cosec.authorization.*`：宿主作用域、客户端 IP、路由映射与本地成员关系缓存。

| 配置项 | 类型 | 默认值 | 作用 |
|---|---|---|---|
| `cosec.authorization.scope.app-id` | string | 无 | 本宿主服务的应用 id。声明其他应用或未声明应用的凭证被拒（`403` `scope-rejected`）。未设置时沿用凭证的应用（[应用](../integration/authentication.md#apps)）。网关上路由元数据 `cosec-app-id` 优先（[网关](../integration/web.md#gateway)）。 |
| `cosec.authorization.remote-ip.max-trusted-index` | int | `1` | 解析客户端 IP 时信任的 `X-Forwarded-For` 代理跳数（`0` 忽略该头；`N` 取第 N 近代理追加的值）。在 `framework` 转发头策略下、在 `web-server`（原 `native`）策略下于 Tomcat 显式设置或于 Netty/Jetty 设为 `0`，或运行在未知/外部容器时均启动失败（[代理后的客户端 IP](../integration/web.md#client-ip-behind-proxies)）。 |
| `cosec.authorization.routes.location` | 逗号分隔的资源位置 | 未设置 | WebFlux/WebMvc 宿主启动加载的路由映射（日志打印服务名与路由条数）。位置缺失、解析失败或无路由时启动失败。未设置时全部在 `http` 命名空间授权；若存在 `classpath:cosec-routes.json` 则启动失败，直至显式指定或设为空字符串。空字符串表示明确不用路由映射。Spring Cloud Gateway 宿主忽略此项。 |
| `cosec.authorization.membership.ttl` | duration | `1m` | 实例本地缓存 `MembershipLoader` 结果的存活期（不写入 Redis）。`CoCacheMembershipProvider.invalidate` 会立即在全集群失效，此项限定失效消息丢失时的最大延迟。配置 `cocache.caches.MembershipCache.*` 会导致启动失败（[成员关系](../integration/authentication.md#memberships)）。 |

## 网关 {#gateway}

`cosec.gateway.*`，用于 `enforce` 模式的 Spring Cloud Gateway 宿主（`cosec-gateway`）。

| 配置项 | 类型 | 默认值 | 作用 |
|---|---|---|---|
| `cosec.gateway.unprotected-handlers` | bean 名集合 | 空 | 明确允许在网关宿主上绕过网关路由暴露、由其他机制保护的自有控制器、函数式路由和处理器映射。`enforce` 模式下任何未列出的处理器都会导致启动失败；拒绝含 `*` 的通配名；未匹配任何处理器的名字被忽略（[网关自己的处理器](../integration/web.md#the-gateways-own-handlers)）。 |
| `cosec.gateway.unprotected-endpoints` | 端点 id 集合 | 空 | 允许在网关应用端口上未经 CoSec 授权通过 HTTP 暴露的 actuator 端点。除 `health` 外未列出的端点会导致启动失败；永不接受 `gateway`。在独立的 `management.server.port` 上可暴露任意端点（[网关上的 actuator](../integration/web.md#actuator-on-a-gateway)）。 |

## 网关身份 {#gateway-identity}

`cosec.gateway.identity.*`，用于 Spring Cloud Gateway 宿主（`cosec-gateway`）。带主体的 Permit 会在指向注册服务（`lb://`）或带元数据 `cosec-identity: true` 的路由上写入 `CoSec-Identity`（格式见 [`schema/8.1/cosec-identity.schema.json`](https://cosec.ahoo.me/schema/8.1/cosec-identity.schema.json)）；元数据为 `cosec-identity: false` 或未标记该元数据的其他 URI 路由不会收到（[转发身份](../integration/web.md#forwarding-the-identity)）。无论这些配置、模式或 `cosec.enabled` 如何，客户端发来的 `CoSec-Identity` 始终会被移除。

| 配置项 | 类型 | 默认值 | 作用 |
|---|---|---|---|
| `cosec.gateway.identity.enabled` | boolean | `true` | 向符合条件的路由转发已验证的 `CoSec-Identity`。关闭后仍会剥离客户端发送的身份头。 |
| `cosec.gateway.identity.claims` | 属性名集合 | 空 | 随身份作为 `claims` 转发的主体属性（对 JWT 指 `attributes` 声明下的 key，非顶层声明）：仅限 ≤ 1024 字符的字符串、数字与布尔值；其他类型失败即拒绝（`500`）。 |
| `cosec.gateway.identity.max-size` | data size | `6KB` | 编码超限时失败即拒绝（`500`），绝不截断。低于 `8KB` 读取上限以预留后续字段余量（`HttpControlService` 同为 `6KB`）。高于 `8KB` 时启动记 `WARN`：所有下游服务必须同步调高 `cosec.pipeline.identity.max-size`。 |
| `cosec.gateway.identity.forward-authorization` | boolean | `false` | 是否向下游转发被接受的客户端凭证（`Authorization` 头、`cosec.pipeline.api-key-header`、`authorization` 查询参数与 `authorization` cookie）。关闭时全部剥离（保留其余 cookie）。开启时无论 `cosec.gateway.identity.enabled` 开关，仅发往可接收身份的路由（`lb://` 或 `cosec-identity: true`），且仅转发管道已接受的凭证（被拒令牌即使在公开匿名路由也会被剥离）。 |

永不过期的凭证（无 `expires-at` 的 API key）无法转发，其 Permit 返回 `500`。

## 限流 {#rate-limiting}

每次限流调用预算为 `cosec.pipeline.timeout` 的 10 %；超时后由规则的 `strictFailure` 决定（[由计算得出，而非配置](#computed-not-configured)）。

限流规则定义在策略文档中（[限流](../policies/rate-limiting.md)）。存在 `ReactiveStringRedisTemplate` bean（`cosec-cocache`）时使用 `ReactiveRedisRateLimiter`，否则使用按实例计数的 `LocalRateLimiter`。Redis 计数器位于 `<cosec.key-prefix>:rate-limiter`（[Redis key](./storage.md#redis-keys)）。自定义 `RateLimiter` bean 会替换两者。

## 快照 {#snapshot}

`cosec.authorization.snapshot.*`：实例读取与保留平台、应用及租户文档的方式（[实例如何读取文档](./storage.md#how-instances-read-documents)）。

| 配置项 | 类型 | 默认值 | 作用 |
|---|---|---|---|
| `cosec.authorization.snapshot.revalidate-interval` | duration | `10s` | 对全部已装入文档执行条件读重新确认的周期（绝不重叠；上一轮未完成时结束后立即开始下一轮）。在下一轮修复丢失的失效消息。必须在 `[1s, 5m]` 内，且配置了 `fail-closed.tenants` 时必须严格小于 `fail-closed.max-lag`，否则启动失败。6 倍间隔未确认记 `WARN`，30 倍记 `ERROR`（[由计算得出，而非配置](#computed-not-configured)；[存储](./storage.md#what-revalidation-costs-redis)）。 |
| `cosec.authorization.snapshot.fail-closed.tenants` | 租户 id 集合 | 空 | 拒绝基于陈旧文档决策的租户：若请求读取的最旧文档未确认时长超过 `max-lag`，除非匹配 `DENY`，否则返回 `503`（`SourceUnavailable`）。`*` 覆盖全部租户。未列出的租户继续使用已装入文档决策。 |
| `cosec.authorization.snapshot.fail-closed.max-lag` | duration | `30m` | 上述租户触发失败即拒绝的最大未确认滞后，不得为负。 |
| `cosec.authorization.snapshot.prewarm-apps` | 应用 id 列表 | 空 | 启动时在平台文档之后预加载的应用文档。平台文档及所列文档装入前就绪探针拒绝流量；不影响存活探针。 |
| `cosec.authorization.snapshot.prewarm-tenants` | 租户 id 列表 | 空 | 启动时预加载的租户文档，就绪门控同上。 |
| `cosec.authorization.snapshot.prewarm-host-apps` | boolean | `true` | 启动时预热并常驻本宿主声明的应用（`cosec.authorization.scope.app-id` 及网关每条路由的 `cosec-app-id`）。就绪探针等待每个应用返回存在或不存在。网关路由刷新时，新增应用在请求路径外加载。关闭后按首次请求加载（`prewarm-apps` 照常生效）。 |
| `cosec.authorization.snapshot.eviction-check` | `fail`、`warn` | `fail` | Redis 任一节点 `maxmemory-policy` 非 `noeviction` 或无法读取 `INFO memory` 时的启动行为。`fail` 终止启动；`warn` 照常启动并记录 `!!!` 开头的 `WARN`（[Redis 要求](./storage.md#redis-requirements)）。内存后端始终通过。每个 `revalidate-interval` 重新检查：Redis 可能淘汰时 `cosecSnapshotEviction` 健康状态为 `DOWN`；读不到策略时 `fail` 为 `DOWN`、`warn` 为 `UP`（`eviction: unknown`）（[故障排查](./troubleshooting.md#cosecsnapshoteviction-is-down)）。 |

## 影子窗口 {#shadow-windows}

`cosec.authorization.shadow.*`：数据面参与控制面影子窗口的配置（需要 `cosec-cocache`）。机制见[测试变更](../policies/testing.md)。

| 配置项 | 类型 | 默认值 | 作用 |
|---|---|---|---|
| `cosec.authorization.shadow.enabled` | boolean | `true` | 对抽样请求在暂存候选上二次求值并将报告写入 Redis。关闭后本实例流量不计入窗口、编译错误也不阻塞窗口；但仍上报实例状态（`shadows: false`）以登记为存储读方。 |
| `cosec.authorization.shadow.sample-rate` | double（`0`..`1`） | `0.1` | 请求路径外对暂存候选重放求值的抽样比例。 |
| `cosec.authorization.shadow.instance-id` | string | 随机 UUID | 本实例报告与状态 id 的前缀（完整格式 `<instance-id>.<suffix>`，每次启动换新后缀，确保重启不会覆盖旧进程的 `CANDIDATE_ERROR`）。可用 Redis ACL `<instance-id>.*` 隔离写权限（[存储](./storage.md#who-may-write-which-keys)）。仅允许字母、数字、`.`、`_`、`-`，否则启动失败。 |

## 认证 {#authentication}

| 配置项 | 类型 | 默认值 | 作用 |
|---|---|---|---|
| `cosec.authentication.revocation.skew` | duration | `5s` | 允许签发方时钟超前本实例的偏移。扩大主体吊销截断窗口，并容忍 `iat`/`nbf` 超前该时长；`exp` 不享有偏移余量。 |
| `cosec.authentication.revocation.fail-closed` | boolean | `false` | 吊销存储不可读时拒绝请求令牌（`503`）而非放行（[已写明的例外](../guide/security-model.md#the-two-documented-exceptions)）。刷新始终失败即拒绝。 |
| `cosec.authentication.token-cache.enabled` | boolean | `true` | 将 CoSec 自带 `JwtTokenVerifier` 已校验的令牌缓存在内存中直至过期（[已校验令牌缓存](../integration/authentication.md#the-verified-token-cache)）。吊销与保留属性检查仍对每次请求执行。不适用于自定义 `TokenVerifier` bean。 |
| `cosec.authentication.login.refresh.path` | string | 未设置 | Starter 提供 `POST` 刷新路由的路径（[构建客户端](../integration/clients.md#what-your-application-serves)）。未设置时不提供。策略文档必须允许匿名 `POST`。在网关、非 HTTP 宿主、登录或 JWT 关闭时，或路径非纯绝对路径时启动失败。 |
| `cosec.authentication.login.logout.path` | string | 未设置 | Starter 提供 `POST` 登出路由的路径（返回 `204`）。约束同 `refresh.path`，且不得与之相同。 |

## JWT {#jwt}

| 配置项 | 类型 | 默认值 | 作用 |
|---|---|---|---|
| `cosec.jwt.secret` | string | 无 | 启用 JWT 时**必填**。为空或 UTF-8 字节长度不足算法要求时启动失败：`hmac256` 需 32 字节、`hmac384` 需 48 字节、`hmac512` 需 64 字节（RFC 7518 §3.2）。请存放在密钥管理服务中。HMAC 对称密钥意味着任一持有进程均可签发任意租户、主体与角色的令牌；轮换会使所有旧令牌失效并登出全部会话（[选择部署方式](./topologies.md#what-every-topology-shares)）。 |
| `cosec.jwt.algorithm` | `hmac256`、`hmac384`、`hmac512` | `hmac256` | 签名算法；签发方与校验方必须一致。 |
| `cosec.jwt.token-validity.access` | duration | `10m` | 访问令牌有效期。 |
| `cosec.jwt.token-validity.refresh` | duration | `7d` | 刷新令牌有效期（不超过会话有效期）。吊销保留时长自动计算并在启动日志记录为 `max(access, refresh) + cosec.authentication.revocation.skew`，写入 Redis 时额外追加 `1s` 余量。 |
| `cosec.jwt.session.lifetime` | duration | `30d` | 会话自登录起的绝对存活期，不受刷新影响（[会话](../integration/authentication.md#sessions)）；也是令牌所载角色变更生效的最迟时限。 |
| `cosec.jwt.session.rotation-leeway` | duration | `30s` | 刷新后旧令牌对仍可换取当代新令牌对而不吊销会话的宽限窗口（覆盖响应丢失重试与多标签页并发刷新）。请覆盖客户端超时加一次重试；窗口之后的复用会在下次刷新时被捕获。 |
| `cosec.jwt.session.memberships-on-refresh` | string | 未设置 | 配置了 `cosec.authentication.login.refresh.path` 且未声明 `MembershipRefresh<RefreshTokenCredentials>` bean 时必填。仅接受 `from-token`（不区分大小写，其余值均启动失败），确认刷新出的令牌沿用旧令牌的成员关系，直至下次登录（最迟 `cosec.jwt.session.lifetime`）。声明 `MembershipRefresh` bean 后每次刷新重新加载，无需设置（[被移除的角色还能用多久](../integration/authentication.md#how-long-a-removed-role-lives)）。 |

启用 JWT 时，必须具备吊销与会话存储（`cosec-cocache`，或自定义的 `TokenStore`、`RevocationReader` 与 `TokenFamilyStore` bean），否则启动失败。只校验另一服务签发令牌的资源服务器需读取签发方的吊销存储（[校验另一服务所签发令牌的服务](../scenarios/resource-server.md)）。

## API key {#api-keys}

| 配置项 | 类型 | 默认值 | 作用 |
|---|---|---|---|
| `cosec.api-key.store` | `memory`、`redis` | `memory` | `memory`：使用下方静态配置。`redis`：跨实例共享，位于 `<cosec.key-prefix>:api-key`（需要 `cosec-cocache`、`StringRedisTemplate`、`ReactiveStringRedisTemplate`）。 |
| `cosec.api-key.keys[n].*` | list | 空 | `memory` 存储的 key 列表；`store=redis` 时忽略。 |

请求头见 [`cosec.pipeline.api-key-header`](#pipeline)。需要 `MembershipProvider` bean，否则启动失败（[API key](../integration/authentication.md#api-keys)）。`cosec.api-key.keys` 出现未知字段会导致启动失败。

| 字段 | 类型 | 默认值 | 含义 |
|---|---|---|---|
| `id` | string | 无 | **必填。** 唯一 key 标识。 |
| `hash` | string | 无 | **必填。** 原始 key 的 64 位小写十六进制 SHA-256 哈希（严禁配置明文 key）。哈希重复时启动失败。 |
| `principal-id` | string | 无 | **必填。** 该 key 认证对应的主体 id。 |
| `tenant-id` | string | 无 | **必填。** 主体所属租户 id。 |
| `app` | string | 无 | 所属应用（[应用](../integration/authentication.md#apps)）。省略则不声明应用，配置了 `app-id` 的宿主会拒绝它。 |
| `roles` | set | 无 | 角色上限（`role`、`role@space`）：将权限限定为主体的这些角色，不含附加策略或主体绑定（`[]` 仅剩 `Anyone` 绑定）。与 `uncapped: true` 二选一。 |
| `uncapped` | boolean | `false` | `true` 表示拥有主体的全部成员关系。必须且只能设置 `roles` 或 `uncapped: true` 之一。 |
| `expires-at` | instant | 无 | 超过该时刻即拒绝。 |
| `enabled` | boolean | `true` | 为 `false` 时拒绝。 |

## 缓存 {#cache}

`cosec.authentication.revocation.cache.*`：启用 JWT 且引入 `cosec-cocache` 时，`RevokedTokenCache` 与 `RevokedSubjectCache` 的本地副本设置。快照文档见[快照](#snapshot)。

| 配置项 | 类型 | 默认值 | 作用 |
|---|---|---|---|
| `cosec.authentication.revocation.cache.*` | [本地缓存设置](#local-cache-settings) | `local-max-age: 30s` | 吊销查询的本地副本（`RevokedTokenCache`、`RevokedSubjectCache`）。`local-max-age` 上限 `30s`（超出则启动失败）。仅缓存近期出现过的令牌或主体，未命中时在请求路径读取 Redis。条目上限自动按堆的 1/8 计算（[由计算得出，而非配置](#computed-not-configured)、[为 SaaS 网关定容量](./deployment.md#what-a-replica-holds)）。 |

### 本地缓存设置 {#local-cache-settings}

| 配置项 | 类型 | 默认值 | 作用 |
|---|---|---|---|
| `local-max-age` | duration（纯数字表示秒） | `30s` | 本地副本最长存活期；限定失效消息丢失时的最大陈旧窗口。 |

仅作用于本地副本；Redis 中的存活期在写入吊销记录时确定。

## 审计 {#audit}

| 配置项 | 类型 | 默认值 | 作用 |
|---|---|---|---|
| `cosec.audit.kafka.topic` | string | `cosec-audit` | 决策审计事件的 Kafka topic。 |
| `cosec.audit.kafka.delivery` | `best-effort`、`required` | `best-effort` | `required` 等待 broker 确认（无法审计的 Permit 返回 `503`；生产者请配 `acks=all`）。设为 `required` 但缺 `cosec-kafka` 时启动失败（[缺失模块](./troubleshooting.md#startup-fails-on-a-missing-module)）。 |

## 决策监听器 {#decision-listeners}

决策监听器不设 `cosec.observability.listener.*` 配置项；队列容量（所有 `BEST_EFFORT` 监听器均分堆的 1/64）、`REQUIRED` 超时（`cosec.pipeline.timeout` 的 20 %）及关闭排空时长（关闭阶段的 1/6）全部[自动计算](#computed-not-configured)（[决策监听器](./observability.md#decision-listeners)）。

## 控制面 {#control-plane}

`cosec.control.*`，需要 `cosec-control` 与 `cosec-cocache`（[发布文档](./storage.md#publishing-documents)）。

控制面在发布时检查审批人吊销状态：未提供 `RevocationReader` bean 且未启用 CoSec JWT + `cosec-cocache` 时启动失败（仅在审批人凭证永不吊销时才可声明 `RevocationReader.NONE`）。

| 配置项 | 类型 | 默认值 | 作用 |
|---|---|---|---|
| `cosec.control.enabled` | boolean | `true` | Classpath 含 `cosec-control` 与 `cosec-cocache` 时是否运行控制面。`false` 跳过控制存储、快照源、变更监听器、维护任务与路由，文档与候选均为只读（[谁可以写哪些 key](./storage.md#who-may-write-which-keys)），启动日志记录 `Control plane off on this instance`（共用镜像的数据面通常设 `COSEC_CONTROL_ENABLED=false`）。控制路由按普通未提供路径处理（`401`/`403`，仅策略允许时返回 `404`）。关闭时不拒绝其余 `cosec.control.*` 键。仅接受 `true`/`false`；显式 `true` 但缺模块或处于 `gateway` 模式时启动失败。 |
| `cosec.control.analysis.route-maps` | string | 未设置 | 逗号分隔的路由映射位置（校验规则同 `cosec.authorization.routes.location`）。为变更附加 `ROUTES` 警告，列出被已映射路由绕开的 `http:` `DENY` 语句与限流规则（[路由映射](../scenarios/route-maps.md)）。未设置时跳过比对并在相关变更中注明。 |
| `cosec.control.app-id` | string | `cosec-control` | 控制面动作的授权应用 id。 |
| `cosec.control.service-url` | URI | 未设置 | 控制面宿主服务端口的控制 API 基地址（如 `http://control:8082/cosec/control/v1`）。装配 `HttpControlService`（需要 `cosec-control-http`，缺失则启动失败），每次调用发送 `CoSec-Identity`（[从代码中修改策略](../integration/checks.md#changing-policies-from-your-code)）。默认使用无客户端证书的 JDK `HttpClient`，双向 TLS 需自定义 `ControlService` bean。在运行控制面的实例上设置会启动失败。 |
| `cosec.control.http.base-path` | string | `/cosec/control` | 控制 API 路径前缀（路由位于 `{base-path}/v1`）。 |
| `cosec.control.http.enabled` | boolean | `true` | 是否暴露控制 API HTTP 路由；内嵌控制面仅进程内调用时设 `false`。仅接受 `true`/`false`。 |
| `cosec.control.http.service-port` | int | 未设置 | 供直连服务使用的独立端口，提供**服务范围**路由：租户与应用文档（列表、读取，以及租户文档的 `:apply` 与 `:check`）和租户与应用文档的非人工变更流程（校验、提议、读取、按文档或状态列出、rebase、abandon、启动或跳过影子窗口、发布）。平台文档、审批/拒绝、回滚、break-glass、查询（`simulate`、`explain`、`analyze`、传播状态）及控制 API 外路径均返回 `404`。绝不放宽授权：每次调用仍按所声明的主体决策。仅支持 WebFlux；不得与应用端口或管理端口重复（`0` 绑定临时端口并公布为 `local.control.service.port`）。要求设置 `only-trusted-callers-can-reach=true`（仅设 `only-gateway-can-reach` 会启动失败）。继承应用服务器配置（`server.ssl.*`、`server.address`、HTTP/2、头与请求体上限、超时、转发头），关闭时等待在途请求最多 `spring.lifecycle.timeout-per-shutdown-phase`。 |
| `cosec.control.revisions.max-count` | int | `50` | 每份文档始终保留的最近修订数（未结束变更依赖的修订也会保留）。同时限制单文档未结束变更数（写入前检查）并决定修订与未结束变更的字节预算。 |
| `cosec.control.revisions.min-age` | duration | `7d` | 超出 `max-count` 的修订被回收前的最短保留期，受单文档字节上限（`max-count × 8 MB`）与索引上限（超出 `max-count` 最多 `26,214` 条）约束。 |
| `cosec.control.changes.expire-after` | duration | `7d` | 未结束变更请求自提议后的过期时长；必须为正（为 `0` 启动失败）。 |
| `cosec.control.approval.expire-after` | duration | `72h` | 审批有效期；必须为正且 ≤ 令牌吊销保留时长（`max(access, refresh) + skew`），否则启动失败。 |
| `cosec.control.approval.four-eyes` | boolean | `false` | 是否也分析持有 `cosec:approve` 的平台主体（信任根）所提变更；无法证明受限的变更随之需第二位平台审批人批准。提权变更无论如何均需双人审批。 |
| `cosec.control.break-glass.max-duration` | duration | `4h` | break-glass 绑定最长持续时间；必须在 `(0, 24h]` 内，否则启动失败。 |
| `cosec.control.shadow.min-duration` | duration | `15m` | 满足 `min-samples` 后影子窗口最早关闭时长。同时决定控制面巡检周期（`min-duration / 15`）及数据面影子报告周期（配置于数据面时为 `min(10s, min-duration / 5)`，至少 `1s`；[由计算得出，而非配置](#computed-not-configured)）。 |
| `cosec.control.shadow.min-samples` | long | `1000` | 在 `max-duration` 前关闭窗口所需的已比对样本数。为 `0` 时允许仅凭时间关闭（零样本），启动时记录 `WARN`。 |
| `cosec.control.shadow.max-duration` | duration | `24h` | 样本不足时强制关闭窗口的最长时长（需发布者确认证据不足）。不得小于 `min-duration`。 |
| `cosec.control.audit.kafka.enabled` | boolean | `true` | Kafka 变更监听器（需要 `cosec-kafka` 与 `KafkaOperations` bean）。 |
| `cosec.control.audit.kafka.topic` | string | `cosec-control-audit` | 控制面变更事件的 Kafka topic。 |
| `cosec.control.audit.kafka.delivery` | `best-effort`、`required` | `best-effort` | `required` 使发布与 break-glass 等待 broker 确认；设为 `required` 但无法创建监听器时启动失败。 |

## Id {#ids}

`cosec.cosid.*`，需要 `cosec-cosid` 与 CosId 5（[Id](../architecture/extending.md#ids)）。

| 配置项 | 类型 | 默认值 | 作用 |
|---|---|---|---|
| `cosec.cosid.generator` | string | `default` | 为请求、决策事件、令牌与变更生成 id 的 CosId 生成器名。生成的 id 必须为 1–64 位 `A-Z a-z 0-9 . _ -` 字符。缺少 `cosec-cosid`、缺少 `CosIdRuntime` bean 或存在自定义 `IdGenerator` bean 时启动失败（[故障排查](./troubleshooting.md#startup-fails-on-a-missing-module)）。 |

## 社交登录 {#social-login}

`cosec.authentication.login.social.registration.<name>.*` 为每个 `<name>` 配置一个 OAuth 提供方：

```yaml
cosec:
  authentication:
    login:
      social:
        registration:
          github:
            type: github           # JustAuth AuthDefaultSource
            client-id: ${GITHUB_CLIENT_ID}
            client-secret: ${GITHUB_CLIENT_SECRET}
            redirect-uri: https://app.example.com/oauth/github/callback
```

必填字段：`type`（JustAuth `AuthDefaultSource`）与 `client-id`。可选字段与 JustAuth `AuthConfig` 一一对应：`client-secret`、`redirect-uri`、`alipay-public-key`、`union-id`、`stack-overflow-key`、`agent-id`、`usertype`、`domain-prefix`、`http-config`、`ignore-check-state`、`scopes`、`device-id`、`client-os-type`、`pack-id`、`pkce`、`auth-server-id`、`ignore-check-redirect-uri`、`tenant-id`、`kid`、`team-id`、`login-type`（默认 `CorpApp`）、`lang`（默认 `zh`）、`ding-talk-org-type`、`ding-talk-corp-id`、`ding-talk-exclusive-login`、`ding-talk-exclusive-corp-id`。布尔值默认 `false`，其余默认无。

- `ignore-check-state: true` 会导致启动失败（`state` 用于防止伪造回调）。
- `ignore-check-redirect-uri: true` 可启动并记录带注册名的 `WARN`（仅跳过 JustAuth 对配置项 `redirect-uri` 是否为 http/https 的检查，用于自定义 scheme 重定向）。
- 任何未知字段（如拼错 `pcke`）均会导致启动失败。
- OAuth 状态通过 `StringRedisTemplate` 与 `cosec-cocache`（`SocialStateStore`）保存在 Redis 中。

## 影响 CoSec 的 CoCache 配置项 {#cocache-properties-that-affect-cosec}

引入 `cosec-cocache` 时，CoSec 通过 CoCache 8 的 `CoCacheFactory` 创建缓存；完整配置见 [CoCache 文档](https://cocache.ahoo.me/guide/configuration)。所有 CoCache 时长必须带单位（`2s`、`10m`），纯数字会导致启动失败。

| 配置项 | 对 CoSec 的影响 |
|---|---|
| `cocache.backend` | `redis`（默认）或 `memory`。`memory` 不跨实例共享、跳过 Redis 淘汰失败且初始无文档，仅限本地开发与测试。 |
| `cocache.defaults.cache.*`、`cocache.defaults.store.*` | 仅填补缓存声明未写的字段。CoSec 的缓存均为 `store` 且声明了自身依赖字段（[优先级](#precedence)）。 |
| `cocache.overrides.cache.*`、`cocache.overrides.store.*` | 收紧所有缓存的陈旧界限（`local-max-age`、`absent-ttl`）与 `read-failure`，CoSec 锁定字段除外。 |
| `cocache.caches.[<CacheName>].*` | 单缓存策略。修改 CoSec 锁定字段会启动失败（[优先级](#precedence)）；未知或不适用键同样失败，除非设 `cocache.caches-validation: warn`（[故障排查](./troubleshooting.md#startup-fails-on-a-locked-cache-setting)）。本实例未创建的 CoSec 缓存名（如数据面上的控制面缓存）会被接受。任何 `cocache.caches.MembershipCache.*` 均会启动失败并提示改用 `cosec.authorization.membership.ttl`。 |
| `cocache.key-prefix` | 无效；CoSec 锁定使用 [`cosec.key-prefix`](#key-prefix)。 |
| `cocache.redis.command-timeout` | 单条 Redis 命令超时（默认 `2s`）。超时的快照读取视为读取失败（[Redis 不可用时](./storage.md#when-redis-is-unavailable)）。 |
| `cocache.redis.channel-mode` | `pubsub` 或 `sharded` 失效模式；所有实例与控制面必须一致。 |
| `cocache.redis.assume-maxmemory-policy` | 读不到 `INFO memory` 时 CoCache 自身淘汰检查假定的策略。CoCache 拒绝 `allkeys-*` 及未设此项的不可读策略；`cosec.authorization.snapshot.eviction-check=warn` 无法覆盖 CoCache（[Redis 要求](./storage.md#redis-requirements)）。 |
| `cocache.redis.store-eviction-check` | CoCache 对 `volatile-*` 下带有限 TTL 的 `Store`（影子缓存，以及读写后的吊销表）的动作：`warn`（默认）、`fail` 或 `off`。CoSec 自身检查始终要求 `noeviction`（[Redis 要求](./storage.md#redis-requirements)）。 |
| `cocache.redis.store-eviction-check-interval` | CoCache 重读策略的周期（用于日志与 `storeEviction` 健康项）。CoSec 按 `revalidate-interval` 独立重读以更新 `cosecSnapshotEviction`。 |
| `spring.data.redis.*` | CoCache、Redis 限流器与 Redis API key 存储共用的 Redis 连接配置。 |

## 优先级 {#precedence}

每个 CoSec 缓存由 CoCache 分层逐字段组装，后一步覆盖前一步：

1. CoCache 类型默认值（`store`：无 `ttl`，`local-max-age` `30s`；`cache`：`ttl` `1h`）
2. `cocache.defaults.cache.*` 或 `cocache.defaults.store.*`（仅作用于未声明字段）
3. CoSec 声明（`PolicySnapshotCache` 的 `local-max-age` = `3 × revalidate-interval`；吊销表取 `cosec.authentication.revocation.cache.*`）
4. 应用的 `CacheSpecCustomizer` bean
5. `cocache.overrides.*`（只允许收紧）
6. `cocache.caches.[<CacheName>].*`
7. CoSec 约束（最后执行，优先级高于 `unlock`）

CoSec 声明的值始终优先于 `cocache.defaults.*`，即使与 CoCache 默认值相等（如 `30s`）。`cocache.caches.[<CacheName>].*` 优先于 `cosec.authentication.revocation.cache.*`。在 `cocache.caches` 中设置锁定字段（除非列入 `unlock`）或通过定制器修改都会导致启动失败；受约束字段即使 `unlock` 也不可更改：

| 缓存 | 锁定字段 | 强制约束 | 原因 |
|---|---|---|---|
| `PolicySnapshotCache`、`RevisionRecordCache`、`RevisionIndexCache`、`ControlLeaseCache`、`ControlListCache`、`ControlAppListCache`、`ChangeRequestCache`、`StageCache`、`CandidateCache` | `ttl`、`unknown-read`（`PolicySnapshotCache` 另锁 `local-max-age`） | `ttl` 永不过期；`unknown-read: throw` | Redis 是权威存储（[存储](./storage.md#redis-is-the-store-of-record)）：过期或将读取失败视作不存在会静默丢弃策略与 `DENY` 语句。作为 `Store`，不可读条目永不回收，失败删除立即抛出。 |
| `ReferenceIndexCache`、`ControlDocumentSetCache`、`ControlChangeSetCache`、`CandidateStagedCache`（控制面集合型权威存储） | `ttl`、`local-max-age`、`degraded-local-max-age` | `ttl` 永不过期；两个本地最长存活期均为 `1ns` | 集合型权威存储绝不能命中陈旧本地副本（如陈旧的反向引用会放行不安全的删除）。`1ns` 确保 CoCache 的毫秒级过期从不返回本地副本；`SetStore` 读取失败始终抛出。 |
| `ShadowReportCache`、`ShadowReporterCache`、`InstanceStatusCache`、`InstanceResidentCache`、`InstanceIndexCache` | `unknown-read`、`ttl`（`InstanceStatusCache` 与 `InstanceResidentCache` 另锁 `ttl-jitter`） | `unknown-read: throw`；`ttl`：`8d`（报告、报告者、实例索引）或 `1h` 且 `ttl-jitter: 0`（状态、常驻文档记录） | 故障不能读成“无样本”或“无实例”。报告存活长于窗口；状态 key 保留 `1h`（活跃窗口 `1m`），常驻文档记录保留 `1h`，均采用精确无抖动 TTL。 |
| `TokenFamilyCache` | `unknown-read` | `unknown-read: throw` | 无法读取的会话在刷新时失败即拒绝（`503`），绝不视作不存在；每条记录携带会话剩余 TTL。 |
| `RevokedTokenCache`、`RevokedSubjectCache` | `read-timeout`、`unknown-read`、`absent-ttl`、`local-maximum-size`（并校验 `local-max-age ≤ 30s`） | `read-timeout`：命令超时；`unknown-read: throw`；`absent-ttl: 30s` | 失效消息丢失后将“未吊销”与本地吊销的陈旧窗口封顶在 `30s`；永不回收不可读的吊销记录；读取失败保持未知以防刷新在错误上签发令牌；防止配置层缩短读超时从而放大验证阶段的失败即放行（`cosec.authentication.revocation.fail-closed`）。 |
| 每个 CoSec 缓存 | key 前缀、命名空间、key 编码器、编解码器、key 过滤器、`ttl` 函数、数据来源、`read-only` | — | 保证跨实例与控制面共享同一 Redis 键布局，并强制数据面只读、控制面可写约束。 |

**下一步：**文档存在哪里、实例如何读取它们，见[存储与缓存](./storage.md)。
