---
title: "配置"
description: "每个 cosec.* 配置项的类型、默认值以及它改变什么。"
---

# 配置 {#configuration}

面向调整部署的开发者和运维人员。本页是 starter 绑定的 `cosec.*` 配置项，以及会改变 CoSec 行为的 `cocache.*`
配置项的唯一参考；其他页面提到某个配置项时，链接到这里查它的类型和默认值。

除标注 **必填** 的以外，所有配置项都是可选的。配置项只有在它所配置的模块位于 classpath 上时才起作用：每个集成都是
应用在 starter 旁边添加的一个模块（[模块](../guide/introduction.md#modules)）。时长使用 Spring 的格式（`500ms`、`10s`、`7d`），
数据大小写成 `16MB`；集合和列表可以写成逗号分隔的值或 YAML 列表；枚举值不区分大小写。7.x 有而 8.0 没有的配置项列在
[升级](./upgrading.md#removed-and-renamed-properties)中。

## 未知配置项 {#unknown-properties}

出现 CoSec 不读取的 `cosec.*` key 时启动失败，无论其他配置如何（包括 `cosec.enabled=false`）：否则拼错、改名或已删除的
key 会悄无声息地不起作用。classpath 上的配置元数据（`META-INF/spring-configuration-metadata.json`）声明了的 key，或位于
map、list 类型配置项之下的 key，算作已知。错误信息列出每个未知 key，并链接到
[已删除和改名的 key 对照表](./upgrading.md#removed-and-renamed-properties)。8.0 的某个预览版有、后来的版本因其值可以[计算](#computed-not-configured)而删除的 key，会被列为 `no longer a property`，并给出取代它的内容。没有任何配置项能关闭这项检查：
某个版本取代的 key 前缀如果被忽略，令牌吊销就会留在没人读取的地方。
这项检查在创建任何 bean（包括应用自己的 bean）之前运行，所以仍设置着已删除 key 的配置会先得知每一个这样的 key，然后才会遇到其他启动失败，例如缺少令牌存储。

这项检查以及 starter 的其他启动检查（缺少模块、网关上暴露的 actuator 端点、Redis 的逐出策略、从副本读取、没有 `MembershipProvider` 的 API key），在设置 `spring.main.lazy-initialization=true` 时同样运行（`STA-3`）：没有 bean 依赖这些检查，延迟初始化的应用否则会把它们全部跳过。

key 的比较方式与 Spring 的 binder 一致，所以 Spring 文档给出的各种写法对已知 key 都算已知：properties 文件里的 `revalidate-interval`、
`revalidateInterval` 或 `revalidate_interval`，以及环境变量 `COSEC_AUTHORIZATION_SNAPSHOT_REVALIDATEINTERVAL`（大写、点换成下划线、去掉连字符）。
不是已知 key 的这种写法的变量仍算未知：拼错的 `COSEC_PIPELINE_TIMEUOT`，以及遗留写法
`COSEC_AUTHORIZATION_SNAPSHOT_REVALIDATE_INTERVAL` 都一样，错误信息会把它列为 `cosec.authorization.snapshot.revalidate.interval`；
并且当 CoSec 读取的某个 key 与它相近时，还会给出应该写的拼写：只有分隔符不同时给出 key 和变量
（`..._REVALIDATE_INTERVAL` 应写成 `COSEC_AUTHORIZATION_SNAPSHOT_REVALIDATEINTERVAL`），或者给出笔误只差两次编辑的那个唯一的 key
（`COSEC_PIPELINE_TIMEUOT` 应写成 `COSEC_PIPELINE_TIMEOUT`）。key 的各个单词在变量里是连在一起的，不管 key 里有没有连字符：
`eviction-check` 是 `COSEC_AUTHORIZATION_SNAPSHOT_EVICTIONCHECK`，`memberships-on-refresh` 是
`COSEC_JWT_SESSION_MEMBERSHIPSONREFRESH`。本文档、`k8s/` 和镜像文件里出现的每个变量都受这项检查约束。

有一类变量永远不算未知 key：Kubernetes 为名为 `cosec` 或 `cosec-*` 的 Service 注入的环境变量（Service 链接），Spring 会把它们读作
`cosec.*` key（`COSEC_GATEWAY_SERVICE_HOST` 读作 `cosec.gateway.service.host`）。检查只跳过它们的确切形状，按变量名匹配，
并且只在进程环境变量中生效；其中 `<SVC>` 是 `COSEC` 或 `COSEC_<名字>`：

- `<SVC>_SERVICE_HOST`、`<SVC>_SERVICE_PORT` 和 `<SVC>_SERVICE_PORT_<端口名>`；
- `<SVC>_PORT`，且值是 `tcp://`、`udp://` 或 `sctp://` 开头的 URL；
- `<SVC>_PORT_<端口>_<TCP|UDP|SCTP>`，以及带 `_PROTO`、`_PORT` 或 `_ADDR` 后缀的同名变量。

其余的 `COSEC_*` 变量照常检查（`COSEC_JWT_SECRT` 会使启动失败），同一个 key 出现在 `application.yaml`、系统属性或其他来源中也一样。
CoSec 没有哪个配置项叫这些名字，而已知的 key 无论来源都不是未知的，所以这个豁免不会藏起 CoSec 读取的配置项。在 pod 上设置
`enableServiceLinks: false`，则这些变量根本不会进入环境（[故障排查](./troubleshooting.md#startup-fails-on-an-unknown-property)）。

## 由计算得出，而非配置 {#computed-not-configured}

能计算出来的就不是配置项：下面每个值都由你设置的某个值、机器本身，或 CoSec 自己拥有的某个上限推出，没有对应的 key。每个值在启动时记录一次，那一行以 `CoSec derived, not configured:` 开头（数据面的值一行，控制面的一行），并写明它由什么推出。

| 值 | 计算方式 | 依据 |
|---|---|---|
| 文档超过这个时长未被确认时以 `WARN` 记录 | 6 轮：默认 `60s` | [`cosec.authorization.snapshot.revalidate-interval`](#snapshot) |
| ……以 `ERROR` 记录为陈旧 | 30 轮：默认 `5m` | 同上 |
| 请求等待一个未装入的文档多久 | 管道超时的 40 %，至少 `1ms`：默认 `2s` | [`cosec.pipeline.timeout`](#pipeline) |
| 编译文档的线程数 | 每 2 个核心一个，至少 1 个、至多 4 个 | 进程的核心数 |
| 一次重新确认并发确认的文档数 | 16，常量：一轮超过间隔时各轮首尾相接，只有突发量取决于它 | |
| 每个吊销表的本地副本（`RevokedTokenCache`、`RevokedSubjectCache`）容纳 | 堆的八分之一，按每表每条 290 + 230 字节计数：2 GiB 时每表 516,222 条，原来的上限是 500,000。对你的流量太小时表现为带标签 `cache=RevokedTokenCache`（或 `RevokedSubjectCache`）的 `cocache.misses`（Prometheus 中为 `cocache_misses_total`，即本地副本没有应答的读取）持续上升，而同标签的 gauge `cocache.local.size` 停在该数（`IDN-33`） | 堆（`Runtime.maxMemory()`） |
| 已校验令牌缓存容纳的量 | 堆的十六分之一，每个条目按其令牌长度 × 5 字节计重：2 GiB 时 128 MiB：按字节不少于原上限的 16,384 个最大测试令牌，可装约 16,298 个今天最大的令牌（多了 `cosec.kind` 声明）。太小时表现为 `cosec.token.cache.evictions`（`IDN-32`） | 同上 |
| 部署在 Redis 中最多持有多少个进行中的社交登录 | Redis 报告的内存（`maxmemory`，否则 `total_system_memory`，启动时读一次）的六十四分之一，每个登录按 512 字节计（两把键实测 352 字节）；Redis 两者都不报告时为 100,000，并记 WARN | 相同 |
| 实例持有多少个主体的成员关系 | 堆的六十四分之一，按每个主体 3,072 字节计（十个角色分布在两个空间、五个附加策略时实测 2,293 字节）：2 GiB 时约 10,900 个。多出的一个会重新加载，从不被拒绝 | 相同 |
| 读取 `CoSec-Identity` 的宿主（`gateway` 模式，或 `cosec.pipeline.caller=forwarded-identity`）上 Web 服务器的请求头上限（Spring Boot 的 `server.max-http-request-header-size`），你没有设置时 | 宿主读取的最大身份头，加上请求其余各头的 8 KB：默认时为 `16KB`，在应用运行时写到 Web 服务器的属性上，无论是什么设置了模式或调用方（包括你自己的环境后处理器），Reactor Netty、Tomcat 和 Jetty 都一样；控制 API 的服务端口用同一个上限（`IDN-43`）。启动日志写出生效的上限及其来源。你设置的值保留不变，写明是你的，比它小时以 `WARN` 写出 | [`cosec.pipeline.identity.max-size`](#pipeline) |
| 一个 `BEST_EFFORT` 决策监听器最多可以有多少个待处理的事件 | 堆的六十四分之一，由各 `BEST_EFFORT` 监听器均分，按 `cosec.pipeline.trace-level` 下一个事件的大小计数：不追踪时 1 KB，追踪时（`full`、`exhaustive`）8 KB，因为追踪带着每条候选语句。2 GiB、四个监听器时，每个容纳 8,192 个不追踪的事件或 1,024 个追踪的事件，原来不论级别都是每个 1,024 个。太小时表现为 `cosec.listener.dropped`（`OBS-11`） | 同上，以及监听器数 |
| 一个实例持有多少租户文档和应用文档 | 每个族已持有的，加上堆的四分之一（减去“不存在”条目那一份）剩下的空间，按其常驻文档的典型重量计数；重量是一个从不低于一个文档实际保留量的估计（`DocumentWeight`）：2 GiB 时约 14,500 个部署页面那种形状的租户（估计 34.6 KB，实际保留 29.5 KB）。每轮重新确认时以及每次淘汰之前重新计算，因此只在常驻内容的重量超过份额时才淘汰文档，从不低于 64 个；控制面与管道同在一个进程时各得三分之一，另外三分之一是控制面的文档缓存（DR1-F-5）；一个很重的文档只从空间里拿走它自己的重量。冷加载突发时一个族可能短暂地持有至多其上限的两倍，且绝不超出上限 4,096 个以上。太小时表现为 `cosec.snapshot.evictions` 上升而 `cosec.snapshot.installed` 停在 `cosec.snapshot.bound`（`SNP-24`） | 堆（`Runtime.maxMemory()`） |
| 一个实例记住多少个没有文档的租户 id 和应用 id | 文档那四分之一中固定的十六分之一，每个 512 字节：2 GiB 时 65,280 个租户 id 和 256 个应用 id。固定不变，所以没有主人的 id 绝不会缩小文档所得（`SNP-7`） | 同上 |
| 变更监听器的队列容纳的量 | 堆的三十二分之一，与以前相同：2 GiB 时 64 MiB。太小时表现为 `cosec.control.listener.lost` | 同上 |
| CoCache 中文档的本地副本为冷加载提供多久，之后重新询问 Redis | 3 个重新确认间隔：默认 `30s`；无论缓存定制器或 `cocache.*` 配置项设置了什么 | [`cosec.authorization.snapshot.revalidate-interval`](#snapshot) |
| 一次 `Authenticator` 调用；超过后得到 `503` | 管道超时的 20 %：默认 `1s` | [`cosec.pipeline.timeout`](#pipeline) |
| 一次 `MembershipProvider` 调用，以及成员关系缓存的一次填充；超时或失败时得到 `503` | 10 %：`500ms` | 同上 |
| 一次没有自行设置超时的 `AttributeProvider` 调用；超时后它的属性不可用，需要这些属性的语句使决策成为 Indeterminate | 6 %：`300ms` | 同上 |
| 一次 `RateLimiter` 调用；超时后由规则的 `strictFailure` 决定：`503`，或跳过该规则 | 10 %：`500ms` | 同上 |
| CoSec 自己的吊销读取器的每次读取（先读令牌，再读它的主体）；超过后 Redis 算作无法读取：令牌被接受（使用 `fail-closed` 时被拒绝），刷新失败 | 认证超时的 30 %：`300ms`。它的两倍，即一个令牌的两次读取，在认证超时之内结束，所以挂起的 Redis 绝不会让每个经过认证的请求都返回 `503`。应用自己的 `RevocationReader` 自行限定它的读取（[扩展](../architecture/extending.md)） | 同上 |
| 一个 `REQUIRED` 决策监听器；失败或超时会把放行变成 `503` | 20 %：`1s`，所以它的等待在请求之内结束 | 同上 |
| 所有 `REQUIRED` 变更监听器合计记录一个受控步骤（发布、break-glass）；超过后该步骤以 `503` 失败 | 管道超时，即控制请求自身授权的上限：`5s` | 同上 |
| 一次控制请求可以用多久 | 没有自己的期限：期限是调用方的，经取消到达；其中每个等待由上面的值和 CoCache 的命令超时各自限定（`CTL-82`，[在代码中修改策略](../integration/checks.md#changing-policies-from-your-code)） | 调用方 |
| 关闭时，每组监听器（决策监听器、变更监听器）还能继续投递排队事件多久；之后剩下的被丢弃。Kafka 审计监听器和 Kafka 变更监听器还会再用同样长的时间等待它们手中的发送 | 关闭阶段的六分之一：Spring 默认 `30s` 时为 `5s`。六次排空合计不超过一个阶段 | `spring.lifecycle.timeout-per-shutdown-phase` |
| 一个实例记住 `MembershipLoader` 不认识某个主体（被移除成员仍有效的令牌）多久 | 5 秒，常量：你新增的主体在它结束时被每个实例认识，在执行 `invalidate` 的实例上立即被认识；失败的加载从不被记住（[成员关系](../integration/authentication.md#memberships)） | |
| 实例多久写一次影子报告和状态 | 状态存活期的六分之一（`10s`），且不比窗口最短存活期的五分之一或一秒更频繁 | [`cosec.control.shadow.min-duration`](#control-plane)，在它被设置的地方读取 |
| 每个控制面实例多久回收一次修订 | 1 小时，常量：回收什么由 `min-age` 和 `max-count` 决定 | |
| 一个文档的修订记录合计（包括最近 `max-count` 个）至多多大（`CTL-84`） | `max-count` 乘以文档上限：默认 400 MB；超出时从最近的之外最老的开始删除，不论是否早于 `min-age` | `max-count` |
| 一个文档的索引在最近 `max-count` 个之外至多列出多少条修订（`CTL-84`） | 文档上限除以每条 320 字节（一条至多占用的大小）：26,214 | 文档上限 |
| 一条变更记录至多多大（`CTL-83`，DR2-E-2） | 路由读取的最大请求体，加上文档上限（留给检查得出的发现与越权项）：默认 18 MB。超出的记录不写入：提议或那一步返回 `422` | 文档上限 |
| 一个文档的未结束变更记录连同新的一个至多多大（`CTL-83`） | `max-count` 乘以文档上限，与它的修订相同：默认 400 MB；超出时新变更返回 `409` `OPEN_LIMIT`，说明是字节 | `max-count` |
| 一个文档的已结束变更记录至多多大（`CTL-83`） | 不测量：至多 `max-count` 条，每条至多一条记录的上界，所以默认 900 MB。连同修订、未结束的变更与索引，一个租户文档至多约 1.7 GB，再乘以文档数（[存储](./storage.md#how-much-one-document-stores)） | `max-count` |
| 修订链之外的记录、或登记了却从未写入的变更何时删除 | 满一轮回收的年龄：1 小时 | 回收间隔 |
| 多久查看一次处于影子阶段的变更 | `min-duration` 的十五分之一，在 250 ms 到 1 分钟之间：默认 `1m` | [`cosec.control.shadow.min-duration`](#control-plane) |
| 控制 API 读取的最大请求体 | 提议、`:apply` 及其校验：文档上限（8 MB）再加操作外层 JSON 的 2 MB，即 10 MB；其他路由：64 KB，即 Spring Boot 服务器默认请求头大小 8 KB 的八倍（模拟请求就是一个请求的头与属性） | 文档上限；请求头大小 |
| 控制面的工作预算（`CTL-85`）：控制调用同时持有的、为自己解析的请求体与解码或编译的文档 | 堆的八分之一（`HeapBudget` 留下的那一半的四分之一）：2 GiB 时 256 MB；带文档的请求体按其字节数乘以树系数再加候选的 8 计重，缓存不收的文档按其计重大小（存储字节加上每条派生角色授权 160 字节）乘以 12；启动行写明最大的请求体重多少、同时能跑几个 | 堆 |
| 控制调用等待工作预算多久，之后答 `503` | 管道超时的一半：默认 `2.5s` | [`cosec.pipeline.timeout`](#pipeline) |
| 吊销缓存本地副本的初始容量和空闲过期 | 没有：缓存自己决定大小，`local-max-age` 让每个条目过期 | |

管道超时的每一份至少为 `1ms`；`cosec.pipeline.timeout` 低于 20 ms 时，一个令牌的两次吊销读取可能不再在认证超时之内结束。

**更低的期限会缩短唯一一个失败即放行的阶段。** 吊销读取的预算随期限缩放：`cosec.pipeline.timeout=1s` 时每次读取只有 60 ms，而原来固定为 300 ms。超过预算的读取意味着吊销无法读取，此时校验会接受请求的令牌，除非设置了 `cosec.authentication.revocation.fail-closed=true`（[已写明的例外](../guide/security-model.md#the-two-documented-exceptions)）。期限低于默认值时，请设置 `fail-closed`，或确认 Redis 的应答远在读取预算之内。

**堆的各份额在一张表里**（`HeapBudget`，`STA-12`）：上面五个上限，加上快照文档的四分之一（各族的上限由它推出，`SNP-24`），合计占堆的 32/64，即一半，给网关的其余部分和 ZGC 留出空间。堆越小得到的越少，而且可见：512 MiB 的堆得到 64 MiB 的吊销表（每表 129,055 条）、32 MiB 的令牌缓存（约 4,070 个大令牌）、8 MiB 的决策监听器队列（四个监听器时每个 2,048 个事件），以及约 3,600 个典型租户的文档。启动日志行写明每一项得到多少，以及它读到的堆：`heap <n> MiB (Runtime.maxMemory())`。没有 `-Xmx` 的容器按 JVM 的默认只得到内存限制的四分之一，所以那里的上限偏小来自堆偏小：给 JVM 明确的 `-Xmx`（[内存](./deployment.md#memory)）。

**请求头上限写在 Web 服务器的属性上，不在环境里。** 在读取 `CoSec-Identity` 的宿主上，推导出的上限写到绑定后的
`ServerProperties`（`maxHttpRequestHeaderSize`）上：每种服务器的定制器都从这里读取，启动日志报告的也是它（`IDN-43`）。它从不进入任何属性源：
`environment.getProperty("server.max-http-request-header-size")` 仍是 null，从那里读取并回退到 Spring Boot 默认值的代码会报告 8 KB，而服务器实际用的是 16 KB。
要读取生效值的代码，读绑定后的 `ServerProperties`。它不做成属性，是因为 CoSec 自己的环境后处理器会先于宿主自己的运行：宿主的后处理器较晚才设置
`cosec.pipeline.mode` 时，上限会停在 8 KB，第一个用 8.0.0-beta.9 的应用就遇到了这种情况。绑定后的属性在环境确定之后才读取。

曾经设置过其中某一项的 key 会让启动失败（作为 CoSec 不读取的 key），并说明它已不再是配置项，以及由什么取代（[未知配置项](#unknown-properties)）。其中包括 8.0 预览版的四个快照上限：`cosec.authorization.snapshot.max-apps`、`max-tenants`、`max-absent-apps` 和 `max-absent-tenants`，现在由文档的那四分之一推出（[预览版升级说明](https://github.com/Ahoo-Wang/CoSec/blob/v8.0.0-rc.2/wiki/zh/operations/upgrading-previews.md)）。

## 功能开关 {#feature-switches}

开关接受 `true` 或 `false`（不区分大小写，两侧不能有空格），枚举 `cosec.pipeline.mode` 和 `cosec.api-key.store` 接受为它们列出的值；不写就取默认值。写成其他任何值（`1`、`on`、空字符串）都会使启动失败，信息指明 key、读到的值和可接受的值：Spring 的绑定器会把其中一些读作 true，而装配该功能的条件把它们读作关闭（[开关无法读取导致启动失败](./troubleshooting.md#startup-fails-on-an-unreadable-switch)）。写成 `false` 的开关会关闭它的功能，启动摘要会说明这一点（[启动摘要](./observability.md#startup-summary)）。

| 配置项 | 类型 | 默认值 | 打开 |
|---|---|---|---|
| `cosec.enabled` | boolean | `true` | CoSec 的全部自动配置 |
| `cosec.authentication.login.enabled` | boolean | `true` | 把凭证换成令牌的登录 bean：基于你的 `Authentication` bean 的 `CompositeAuthentication`、启用 JWT 时的 `TokenCompositeAuthentication`，以及社交登录。管道中对请求的认证不依赖它 |
| `cosec.authentication.login.social.enabled` | boolean | `true` | 社交登录（`cosec-social`；需要 `cosec.authentication.login.enabled`） |
| `cosec.jwt.enabled` | boolean | `true`；`cosec.pipeline.mode=gateway` 时为 `false` | 签发、校验和吊销 JWT。关闭后，管道拒绝每个令牌（`token-invalid`），没有令牌的请求按匿名处理 |
| `cosec.api-key.enabled` | boolean | `false` | 面向机器客户端的 [API key](../integration/authentication.md)。只能是 `true` 或 `false`，需要 `MembershipProvider` Bean，而 `cosec-gateway-server` 镜像没有它：按出厂配置不能使用 API key（[部署](./deployment.md#the-image)）。其他值会导致启动失败。 |
| `cosec.audit.enabled` | boolean | `true` | 审计日志监听器；与 `cosec.audit.kafka.enabled` 一起决定 Kafka 审计监听器 |
| `cosec.audit.kafka.enabled` | boolean | `true` | Kafka 审计监听器（需要 `cosec-kafka` 和一个 `KafkaOperations` bean） |
| `cosec.metrics.enabled` | boolean | `true` | 指标监听器和[快照源的指标](./observability.md#snapshot-metrics)（需要 `cosec-micrometer` 和一个 `MeterRegistry` bean，Spring Boot 自动配置的那个也可以）。显式写为 `true` 而缺少 `cosec-micrometer` 时启动失败；不设置时指标是可选的 |
| `cosec.ip2region.enabled` | boolean | `true` | `ext.ip2region.*` 属性提供者（`cosec-ip2region`） |
| `cosec.ip2region.ipv6-location` | string | 无 | IPv6 `.xdb` 数据库的 Spring 资源位置（`file:`、`classpath:`），与随附的 IPv4 数据库一同加载。未设置时，IPv6 客户端的归属地取不到。位置不存在时启动失败。 |
| `cosec.openapi.enabled` | boolean | `true` | OpenAPI 文档的 bearer 认证定制器（`cosec-openapi`） |
| `cosec.control.enabled` | boolean | `true` | 控制面，当 `cosec-control` 和 `cosec-cocache` 在 classpath 上时；它的路由需要 WebFlux 或 WebMvc 应用。关闭时，实例不运行它的任何部分，并以只读方式读取策略文档和候选（[控制面](#control-plane)） |
| `cosec.authorization.shadow.enabled` | boolean | `true` | 本实例参与影子窗口（`cosec-cocache`）；见[影子窗口](#shadow-windows) |
| `cosec.authorization.snapshot.prewarm-host-apps` | boolean | `true` | 启动时加载本主机指定的应用并持有它们（`SNP-20`）；见[快照](#snapshot) |
| `cosec.gateway.identity.enabled` | boolean | `true` | 在 Spring Cloud Gateway 宿主上，把已验证的身份转发给其后的服务；见[网关身份](#gateway-identity) |

以下功能没有开关：

- **追踪**：只要 `cosec-opentelemetry` 在 classpath 上就开启（[追踪](./observability.md#tracing)）。
- **限流器**：始终存在。有 `ReactiveStringRedisTemplate` bean 时（`cosec-cocache`）基于 Redis，否则按实例计数
  （[限流](#rate-limiting)）。
- **令牌吊销**：启用 JWT 时始终开启（[启动](./troubleshooting.md#startup-fails-without-a-token-store)）。
- **`cosecServiceGenerator` actuator 端点**：只要有 `cosec-openapi`、springdoc 和 Spring Boot Actuator 就存在；像其他 actuator
  端点一样决定是否暴露它，并用 Spring Boot 的 `management.endpoint.cosec-service-generator.access` 限制访问（默认
  `unrestricted`）。

## Key 前缀 {#key-prefix}

一个部署写入 Redis 的每个 key 都在同一个前缀之下（`SNP-9`）：快照文档、控制面记录、影子报告、吊销、成员关系、API key、
限流计数器和 OAuth 状态（[Redis key](./storage.md#redis-keys)）。同一个 Redis 上前缀不同的两个部署不共享任何 key。
在同一个应用里，CoCache 拒绝创建存储 key 会与另一个缓存重叠的缓存，所以把 CoSec 的某个缓存放到应用自己的缓存之下的前缀
会使启动失败（[故障排查](./troubleshooting.md#startup-fails-on-overlapping-cache-keys)）。
它取代了 `cosec.authorization.snapshot.key-prefix`、`cosec.authorization.cache.key-prefix` 和 `cosec.api-key.key-prefix`：
设置其中任何一项的环境都会启动失败，和其他 CoSec 不读取的 key 一样（[故障排查](./troubleshooting.md#startup-fails-on-a-removed-key-prefix)）。

| 配置项 | 类型 | 默认值 | 作用 |
|---|---|---|---|
| `cosec.key-prefix` | string | `cosec` | 每个 Redis key 的前缀：字母、数字、`_`、`.` 和 `-`（`cosec`），或者用一对花括号整个包住这样的串，即 Redis Cluster 的 hash tag（`{cosec}`）。其他任何形式，包括含 `:` 的，都会让启动失败，这样任何部署的前缀都不会嵌套在另一个部署的前缀里（`SNP-9`，[故障排查](./troubleshooting.md#startup-fails-on-the-key-prefix)）。同一部署的所有服务、它的控制面以及 `cosec-migrate --key-prefix` 使用同一个值。使用 Redis 限流器时，自带 hash tag 的前缀（如 `{cosec}`）让所有限流计数器落在 Redis Cluster 的同一个 slot 上（[限流](../policies/rate-limiting.md)）。 |

## 管道 {#pipeline}

`cosec.pipeline.*`：如何读取并限定一个请求。

| 配置项 | 类型 | 默认值 | 作用 |
|---|---|---|---|
| `cosec.pipeline.timeout` | duration | `5s` | 一个请求的整个求值过程。超过后请求得到 `503` `unavailable`。每个阶段自己的超时都是它的一份（[由计算得出，而非配置](#computed-not-configured)）。 |
| `cosec.pipeline.allow-query-token` | boolean | `false` | 也从 `authorization` 查询参数读取访问令牌。默认关闭，因为 URL 会进入访问日志、浏览器历史和 `Referer` 头。 |
| `cosec.pipeline.allow-cookie-token` | boolean | `false` | 也从 `authorization` cookie 读取访问令牌。默认关闭，因为浏览器会自动带上 cookie，跨站请求也不例外：只有自己做好 CSRF 防护时才打开（[认证](../integration/authentication.md)）。 |
| `cosec.pipeline.api-key-header` | string | `X-API-Key` | 携带 API key 的请求头。任何文档都不能读取它：宿主的每个编译器都像拒绝其他携带凭证的请求头一样拒绝对它的引用（[请求头](../policies/language.md#headers)）。 |
| `cosec.pipeline.trace-level` | `off`、`full`、`exhaustive` | `off` | 引擎对每次求值记录多少追踪信息。决策事件以 `evaluationTrace` 携带这份追踪（`off` 时，以及请求没有到达引擎时为 null）；级别越高，每个请求花的时间越多。 |
| `cosec.pipeline.mode` | `enforce`、`gateway` | `enforce` | `enforce`：宿主用策略决策。`gateway`：位于 CoSec 网关之后的服务从网关转发的 `CoSec-Identity` 头读取调用方，不装配自己的认证器、API key、快照、策略、控制面或 Redis（[网关之后的服务](../integration/web.md#services-behind-the-gateway)）。其他值使启动失败；在 Spring Cloud Gateway 宿主上设为 `gateway` 也使启动失败。`gateway` 模式下只有网关可以访问到该服务，在 `cosec.pipeline.identity.only-gateway-can-reach` 声明这一点之前启动会失败。`gateway` 模式下 `cosec.jwt.enabled` 默认为 `false`：也签发令牌的服务要设为 `true`。 |
| `cosec.pipeline.caller` | `credential`、`forwarded-identity` | `credential` | 用策略决策的宿主（`enforce`）上，请求的调用方来自哪里。`credential`：请求携带的令牌或 API key，在本宿主校验。`forwarded-identity`：网关或运维信任的服务声明的 `CoSec-Identity` 头，像 `gateway` 模式那样被相信，同时装配 `enforce` 的全部内容（快照、控制面）：控制面宿主，或内嵌控制面的 IAM 服务就这样运行。此时宿主不校验任何凭证（设置 `cosec.jwt.enabled=false` 可使它不持有签名密钥），只为审批人的吊销而读取令牌表，并且**只有在声明了什么能访问它之后才会启动**（`cosec.pipeline.identity.only-gateway-can-reach` 或 `only-trusted-callers-can-reach`）：它相信任何能访问到它的人，仍按策略决策每次调用并记入审计，但不能防御能访问到它的被攻陷的工作负载（`STA-9`）。在 Spring Cloud Gateway 宿主上、或有 hidden-method 过滤器时，启动失败，与 `gateway` 模式相同。这样的宿主上，web 适配器不再决策请求，与 `gateway` 模式相同：经过网关的请求由网关决策；没有经过网关的调用，只由控制面对每个操作按调用方声明的主体所做的授权来决策。因此这种宿主上应用自己的路由（内嵌部署的 IAM 服务）要么在网关授权，要么不授权。 |
| `cosec.pipeline.identity.only-gateway-can-reach` | boolean | 无，必填 | `gateway` 模式下，或 `cosec.pipeline.caller=forwarded-identity` 时，你的声明：除网关之外没有任何东西能访问这个宿主（放行网关 pod 的 NetworkPolicy、双向 TLS、私有网络）：它相信任何没有签名的 `CoSec-Identity`。除非它或 `only-trusted-callers-can-reach` 是 `true`，宿主不会启动；未设置、空、`false`、`1` 和 `on` 同样失败，信息会说明该写什么。设置之后，启动日志记录一行 `INFO`。有这种 gate 的宿主有 hidden-method 过滤器（`spring.mvc.hiddenmethod.filter.enabled`、`spring.webflux.hiddenmethod.filter.enabled` 或 `HiddenHttpMethodFilter` bean）时也启动失败（[网关后面的服务](./deployment.md#services-behind-the-gateway)）。 |
| `cosec.pipeline.identity.only-trusted-callers-can-reach` | boolean | 无 | 服务会直接调用的宿主（例如控制面宿主）的声明：除网关和你指名的服务之外，没有任何东西能访问它（按端口放行这些 pod 的 NetworkPolicy、双向 TLS、私有网络）。它通过与 `only-gateway-can-reach` 相同的检查，宿主的启动信息会同时列出两者。它不是防御：能访问到宿主的工作负载可以声明任何主体（包括平台管理员），并同时成为一项变更的作者和审批人。边界是网络。 |
| `cosec.pipeline.identity.max-age` | duration | `60s` | `gateway` 模式下，签发时间早于这个时长（再加 `cosec.authentication.revocation.skew`）的身份被拒绝：`401` `token-expired`。 |
| `cosec.pipeline.identity.max-size` | data size | `8KB` | `gateway` 模式下，更大的 `CoSec-Identity` 头被拒绝：`400` `invalid-request`。8.x 的任何版本都不调低这个默认值，8.x 的每个网关都在它之内写（`IDN-43`）。你没有设置 Web 服务器的请求头上限时，它由此推出（[由计算得出，而非配置](#computed-not-configured)）。同时用 `HttpControlService` 转述调用方的宿主，把它设得低于转述写入的 6 KB 时不能启动。 |

## 授权 {#authorization}

`cosec.authorization.*`：宿主的作用域和路由映射。

| 配置项 | 类型 | 默认值 | 作用 |
|---|---|---|---|
| `cosec.authorization.scope.app-id` | string | 无 | 本宿主服务的应用。声明了其他应用或未声明应用的凭证被拒绝（`403` `scope-rejected`）。不设置时取凭证的应用（[应用](../integration/authentication.md#apps)）。在网关上，路由元数据 `cosec-app-id` 对该路由的请求优先（[网关](../integration/web.md#gateway)）。 |
| `cosec.authorization.remote-ip.max-trusted-index` | int | `1` | 解析客户端 IP 时信任 `X-Forwarded-For` 中的几跳代理。`0` 忽略该请求头（宿主直接对外）；`N` 取第 N 近的代理追加的那一项。在 `native` 转发头策略下，于 Tomcat 上显式设置，或在 Reactor Netty、Jetty 上设为 `0`，都会导致启动失败，其他服务器或没有服务器（外部容器里的 war）也一样；`framework` 总是导致启动失败（[代理后的客户端 IP](../integration/web.md#client-ip-behind-proxies)，`PIP-16`）。 |
| `cosec.authorization.routes.location` | 逗号分隔的资源位置 | 未设置 | WebFlux 或 WebMvc 宿主在启动时加载的路由映射，日志会写明每份映射的服务和路由条数。位置不存在、映射无法解析或映射没有路由，启动失败。未设置时不加载路由映射，每个请求都在 `http` 命名空间中授权；但 `classpath:cosec-routes.json` 存在时启动失败，直到配置项指明它或设为空。设置为空表示明确不使用路由映射。Spring Cloud Gateway 宿主忽略它，不加载路由映射。 |
| `cosec.authorization.membership.ttl` | duration | `1m` | 实例保留它的 `MembershipLoader` 对一个主体所答成员关系的时长。每个实例持有自己的一份，从不放进 Redis，并自行询问加载器；`CoCacheMembershipProvider.invalidate` 会立即在所有实例上丢弃该主体，这是一次成员关系变化在没收到失效通知的实例上生效所需的最长时间（RFC 0001 §3.2）。更长则询问加载器更少；更短则错过的变化生效更快。取代 8.0 预览版的 `cocache.caches.MembershipCache.ttl`，后者现在会使启动失败（[成员关系](../integration/authentication.md#memberships)）。 |

## 网关 {#gateway}

`cosec.gateway.*`，用于按策略决策的 Spring Cloud Gateway 宿主（`cosec-gateway`）。

| 配置项 | 类型 | 默认值 | 作用 |
|---|---|---|---|
| `cosec.gateway.unprotected-handlers` | bean 名集合 | 空 | 可以在 Spring Cloud Gateway 宿主上提供的应用自己的控制器、函数式路由和处理器映射：CoSec 不决策它们（它们在所有路由之外提供服务），它们由其他手段保护。其他任何一个都会让 enforce 模式下的启动失败（`STA-13`）；带 `*` 的名字被拒绝；对不上任何处理器的名字被忽略。哪些处理器不需要 CoSec 决策只有运维知道，所以它是一项声明，而不是算出来的值（[网关自己的处理器](../integration/web.md#the-gateways-own-handlers)）。 |
| `cosec.gateway.unprotected-endpoints` | 端点 id 集合 | 空 | 可以在网关应用端口上通过 HTTP 暴露的 actuator 端点：CoSec 不授权它们，它们由其他手段保护。其他任何 `health` 以外的端点在那里暴露都会使启动失败（`STA-2`）；会修改路由的 `gateway` 从不接受。在单独的 `management.server.port` 上可以暴露任何端点（[网关上的 actuator](../integration/web.md#actuator-on-a-gateway)）。 |

## 网关身份 {#gateway-identity}

`cosec.gateway.identity.*`，用于 Spring Cloud Gateway 宿主（`cosec-gateway`）：网关转发给其后服务的内容。对有主体的
放行，它在接收身份的路由上把 `CoSec-Identity` 设为自己验证过的身份（格式见
[`schema/8.0/cosec-identity.schema.json`](https://cosec.ahoo.me/schema/8.0/cosec-identity.schema.json)）：指向已注册服务的路由（`lb://`），或元数据为 `cosec-identity: true` 的路由。元数据为
`cosec-identity: false` 的路由，以及指向其他 URI 又没有该元数据的路由，不接收身份（[转发身份](../integration/web.md#forwarding-the-identity)）。
无论这些配置项、模式或 `cosec.enabled` 如何，网关总是移除客户端发来的 `CoSec-Identity`。

| 配置项 | 类型 | 默认值 | 作用 |
|---|---|---|---|
| `cosec.gateway.identity.enabled` | boolean | `true` | 把已验证的身份转发给接收身份的路由。关闭后，网关仍然移除客户端的身份。 |
| `cosec.gateway.identity.claims` | 属性名集合 | 空 | 作为 `claims` 随身份一起转发的主体属性，如 `name` 和 `email`（对 JWT 而言是其 `attributes` 声明中的 key，不是顶层声明）：最多 1024 个字符的字符串、数字和布尔值。其他值使请求失败（`500`）。 |
| `cosec.gateway.identity.max-size` | data size | `6KB` | 编码后更大的身份使请求失败即拒绝（`500`），而不是被截断。比 8.x 的每个服务读取的 8 KB 小，留出以后的版本新增成员所需的余量（`IDN-43`）；`HttpControlService` 的转述也在同样的 6 KB 之内写。设得高于 8 KB 时启动时以 `WARN` 写出：网关之后的每个服务都要把 `cosec.pipeline.identity.max-size` 调到至少这么大。 |
| `cosec.gateway.identity.forward-authorization` | boolean | `false` | 客户端的凭证是否仍然发往下游：`Authorization` 头、API key 头（`cosec.pipeline.api-key-header`）、`authorization` 查询参数和 `authorization` cookie。关闭时，网关从它转发的每个请求中移除它们（cookie 从每个 `Cookie` 头中移除，其他 cookie 保留）：其后的服务不需要凭证。打开时，它们只发往本会接收身份的路由（`lb://`，或 `cosec-identity: true`），无论 `cosec.gateway.identity.enabled` 是否打开，并且只在管道接受了它们时：被拒绝的令牌（过期、吊销、无效）即使公开路由以匿名身份放行请求，也留在网关。只对要再次校验令牌或代表用户调用其他 API 的服务打开。 |

永不过期的凭证（没有 `expires-at` 的 API key）无法被转发：它的放行得到 `500`。

## 限流 {#rate-limiting}

限流器每次调用有 `cosec.pipeline.timeout` 的 10 %；超时后由规则的 `strictFailure` 决定
（[由计算得出，而非配置](#computed-not-configured)）。

限流规则是文档的一部分（[限流](../policies/rate-limiting.md)）。有 `ReactiveStringRedisTemplate` bean 时限流器是
`ReactiveRedisRateLimiter`，否则是按实例计数的 `LocalRateLimiter`。Redis 计数器的 key 前缀是固定的
（[Redis key](./storage.md#redis-keys)）。你自己的 `RateLimiter` bean 会替换两者。

## 快照 {#snapshot}

`cosec.authorization.snapshot.*`：实例如何读取并持有平台文档、应用文档和租户文档
（[实例如何读取文档](./storage.md#how-instances-read-documents)）。

| 配置项 | 类型 | 默认值 | 作用 |
|---|---|---|---|
| `cosec.authorization.snapshot.revalidate-interval` | duration | `10s` | 多久开始一轮，用条件读向 Redis 确认每个已装入的文档；上一轮还在进行时，下一轮在它结束后立即开始，两轮从不重叠。失效消息丢失的变化，由它可读之后第一个到达该文档的一轮装上（`SNP-6`）。至少为 `1s`、不超过 `5m`，配置了 `fail-closed.tenants` 时还要小于 `fail-closed.max-lag`；否则启动失败。文档超过 6 个间隔未被确认时以 `WARN` 记录，超过 30 个时以 `ERROR` 记录为陈旧（[由计算得出，而非配置](#computed-not-configured)）。每一轮在 Redis 上每份文档只花几微秒，与文档大小无关（[存储](./storage.md#what-revalidation-costs-redis)）。 |
| `cosec.authorization.snapshot.fail-closed.tenants` | 租户 id 集合 | 空 | 不得基于旧文档决策的租户：这类租户的请求读取的最旧文档，若上次确认距今超过 `max-lag`，请求得到 `503`（`SourceUnavailable`），除非有 DENY 匹配。`*` 表示所有租户：租户多到无法一一列出的宿主，可以借此为所有租户选择新鲜度而非可用性。其他租户继续基于已装入的文档决策。 |
| `cosec.authorization.snapshot.fail-closed.max-lag` | duration | `30m` | 上述租户超过这个滞后即失败即拒绝。不能为负。 |
| `cosec.authorization.snapshot.prewarm-apps` | 应用 id 列表 | 空 | 启动时在平台文档（总会加载）之后加载的应用文档。在平台文档和列出的每个文档都装入之前，就绪状态拒绝流量；存活状态不受影响。 |
| `cosec.authorization.snapshot.prewarm-host-apps` | boolean | `true` | 启动时像 `prewarm-apps` 一样加载本主机指定的应用并持有它们（`SNP-20`）：它的 `cosec.authorization.scope.app-id`，网关上还有每条路由的 `cosec-app-id`。就绪等待每一个，直到 Redis 回答有文档或没有文档。网关的路由刷新时，路由第一次指定的应用在那时加载，不在请求路径上。被持有的应用文档在发布后几秒内被替换（失效消息或下一轮重新确认），与平台文档相同。关闭时，这些应用在第一个请求时加载；`prewarm-apps` 两种情况下都照常工作。 |
| `cosec.authorization.snapshot.prewarm-tenants` | 租户 id 列表 | 空 | 启动时加载的租户文档，同上。 |
| `cosec.authorization.snapshot.eviction-check` | `fail`、`warn` | `fail` | Redis 某个节点的 `maxmemory-policy` 不是 `noeviction`，或读不到（`INFO memory` 失败或被拒绝，CoCache 后端被包装或是自定义的）时，启动怎么办。`fail` 终止启动。`warn` 照常启动，并记录一条以 `!!!` 开头的 `WARN`（[Redis 要求](./storage.md#redis-requirements)）。CoCache 的内存后端总是通过。无论哪种，实例都会每个 `revalidate-interval` 再次读取该策略，Redis 可能驱逐时 `cosecSnapshotEviction` 健康指示器为 `DOWN`；读不到策略时，`fail` 下为 `DOWN`，`warn` 下为 `UP`，详情 `eviction: unknown`（[故障排查](./troubleshooting.md#cosecsnapshoteviction-is-down)）。 |

## 影子窗口 {#shadow-windows}

`cosec.authorization.shadow.*`：数据面在控制面影子窗口中承担的部分，需要 `cosec-cocache`。窗口如何工作见
[测试变更](../policies/testing.md)。

| 配置项 | 类型 | 默认值 | 作用 |
|---|---|---|---|
| `cosec.authorization.shadow.enabled` | boolean | `true` | 对抽样的请求在暂存的候选上再求值一次，并把本实例的报告写入 Redis。关闭后，本实例的流量在窗口中不计数，它编译不了的候选也不会阻塞窗口。无论开关，状态照写（关闭时为 `shadows: false`，`SNP-25`）：每个带 `cosec-cocache` 的进程都把自己报告为存储的读方。 |
| `cosec.authorization.shadow.sample-rate` | double，`0` 到 `1` | `0.1` | 在候选上再求值的请求比例，不在请求路径上执行。 |
| `cosec.authorization.shadow.instance-id` | string | 随机 UUID | 本实例在报告和状态中的 id 的前缀：id 为 `<instance-id>.<后缀>`，后缀每次启动都换新，所以 id 对每次进程启动唯一。重启后的进程因此绝不会替换前一个进程的报告，否则它记下的 `CANDIDATE_ERROR` 会消失，被它阻塞的窗口就会解除阻塞。ACL 用 `<instance-id>.*` 把实例限制在自己的 key 上（[存储](./storage.md#who-may-write-which-keys)）。只能包含字母、数字、`.`、`_` 和 `-`，因为它是 Redis key 的结尾。其他 id 使启动失败。 |

## 认证 {#authentication}

| 配置项 | 类型 | 默认值 | 作用 |
|---|---|---|---|
| `cosec.authentication.revocation.skew` | duration | `5s` | 签发方的时钟可以比本实例快多少。签发时间比主体吊销晚不超过这个时长的令牌仍被该吊销覆盖；令牌的签发时间（`iat`）和生效时间（`nbf`）可以比本实例的时钟晚这么多（`IDN-29`）；令牌的过期时间没有这样的余量。 |
| `cosec.authentication.revocation.fail-closed` | boolean | `false` | 吊销无法读取时，是否拒绝请求的令牌（`503`）而不是接受它（[已写明的例外](../guide/security-model.md#the-two-documented-exceptions)）。无论如何，此时刷新都会失败。 |
| `cosec.authentication.token-cache.enabled` | boolean | `true` | CoSec 自己的 `JwtTokenVerifier` 校验过一次的请求令牌，是否在过期前直接从内存作答，而不再校验签名（[已校验令牌缓存](../integration/authentication.md#the-verified-token-cache)，`IDN-32`）。无论哪种方式，吊销检查和保留属性检查在每个请求上都会运行。从不用于你自己的 `TokenVerifier` Bean。 |
| `cosec.authentication.login.refresh.path` | string | 未设置 | starter 提供刷新路由的位置：`POST` 令牌对（`IDN-23`，[构建客户端](../integration/clients.md#what-your-application-serves)）。未设置时不提供。文档必须允许匿名 `POST` 它。在网关上、在不提供 HTTP 的宿主上、登录或 JWT 关闭时设置，或设置为一个普通绝对路径以外的值，启动失败。 |
| `cosec.authentication.login.logout.path` | string | 未设置 | starter 提供登出路由的位置：`POST` 令牌对，应答 `204`（`IDN-24`）；其余同 `refresh.path`，且不能是同一路径。 |

## JWT {#jwt}

| 配置项 | 类型 | 默认值 | 作用 |
|---|---|---|---|
| `cosec.jwt.secret` | string | 无 | 启用 JWT 时 **必填**；为空或短于算法所需长度时启动失败：`hmac256` 需要 32 字节（按 UTF-8 计），`hmac384` 需要 48 字节，`hmac512` 需要 64 字节（RFC 7518 §3.2）。使用来自密钥存储的长随机值。HMAC 是对称的：**每个持有该密钥的进程都能为任意租户、主体和角色签发令牌**，包括 `(platform)` 管理员，所以只把它交给你愿意让它签发令牌的进程。轮换会让用旧密钥签发的每个令牌失效：滚动重启结束之前，仍用旧密钥的实例和已用新密钥的实例对彼此的令牌各自返回 `401` `token-invalid`，所有会话都要重新登录（[选择部署方式](./topologies.md#what-every-topology-shares)）。 |
| `cosec.jwt.algorithm` | `hmac256`、`hmac384`、`hmac512` | `hmac256` | 签名算法。签发方和校验方必须一致。 |
| `cosec.jwt.token-validity.access` | duration | `10m` | 访问令牌有效期。 |
| `cosec.jwt.token-validity.refresh` | duration | `7d` | 刷新令牌有效期。吊销记录在 Redis 中保留它与 `token-validity.access` 中较长的那个，再加 `cosec.authentication.revocation.skew` 和一秒：比它能指向的每个令牌都活得长。这是算出来的，不是配置的，启动时会记录。 |
| `cosec.jwt.session.lifetime` | duration | `30d` | 会话从登录起持续多久，无论刷新多少次（[会话](../integration/authentication.md#sessions)）；之后用户需要重新登录。也是令牌中携带的角色变更最迟生效的时间。 |
| `cosec.jwt.session.rotation-leeway` | duration | `30s` | 刷新之后，被它替换的那一对在多长时间内会得到一对当前一代的令牌，而不是结束会话：客户端重试响应丢失的刷新的窗口，两个标签页同时刷新时也都能保留一对令牌。请覆盖客户端的超时加一次重试。在窗口内得到应答的副本会在窗口之后的下一次刷新时被发现。 |
| `cosec.jwt.session.memberships-on-refresh` | string | 未设置 | 没有声明 `MembershipRefresh<RefreshTokenCredentials>` Bean 时，starter 的刷新路由怎样给刷新出的令牌成员关系（角色和附加策略）。没有默认值：提供刷新路由（`cosec.authentication.login.refresh.path`）时，启动失败，直到它写成 `from-token`（不区分大小写；未设置、空值、`true` 和其他任何值都失败），即你声明刷新出的令牌保留旧令牌的成员关系，所以被移除的角色最迟在成员下一次登录时、即 `cosec.jwt.session.lifetime` 之内生效。声明 `MembershipRefresh` Bean 则每次刷新重新读取角色，不会被问到（[被移除的角色还能用多久](../integration/authentication.md#how-long-a-removed-role-lives)，`STA-8`）。 |

启用 JWT 时，除非吊销和会话都能被记录和读取，否则启动失败：需要 `cosec-cocache`，或你自己的 `TokenStore`、
`RevocationReader` 和 `TokenFamilyStore` bean。只校验另一个服务所签发令牌的服务读取签发方的吊销（[校验另一个服务所签发令牌的服务](../scenarios/resource-server.md)）。

## API key {#api-keys}

| 配置项 | 类型 | 默认值 | 作用 |
|---|---|---|---|
| `cosec.api-key.store` | `memory`、`redis` | `memory` | `memory`：下面配置的 key。`redis`：所有实例共享的 key，位于 `<cosec.key-prefix>:api-key` 下；需要 `cosec-cocache`、一个 `StringRedisTemplate` 和一个 `ReactiveStringRedisTemplate`。 |
| `cosec.api-key.keys[n].*` | list | 空 | `memory` 存储的 key；使用 `redis` 时忽略。 |

请求头由 [`cosec.pipeline.api-key-header`](#pipeline) 决定。API key 需要一个 `MembershipProvider` Bean，否则应用无法启动（`IDN-6`，[API key](../integration/authentication.md#api-keys)）。`cosec.api-key.keys` 的每一项如下，任何其他字段都会导致启动失败：

| 字段 | 类型 | 默认值 | 含义 |
|---|---|---|---|
| `id` | string | 无 | **必填。** key 的 id；id 必须唯一。 |
| `hash` | string | 无 | **必填。** key 的 SHA-256，64 个小写十六进制字符。绝不要配置 key 本身。两项的哈希相同会使启动失败：它们是同一个 key。 |
| `principal-id` | string | 无 | **必填。** key 认证成的主体。 |
| `tenant-id` | string | 无 | **必填。** 主体所在的租户。 |
| `app` | string | 无 | key 所属的应用（[应用](../integration/authentication.md#apps)）。省略时不声明应用，配置了应用的宿主会拒绝它。 |
| `roles` | set | 无 | 上限：key 只拥有其主体角色中的这些（`role`、`role@space`），没有附加的策略或主体绑定；`[]` 只留下 `Anyone` 绑定给予的。设置它或 `uncapped`。 |
| `uncapped` | boolean | `false` | `true` 表示 key 拥有其主体拥有的一切。`roles` 与 `uncapped: true` 必须恰好设置其一，否则应用无法启动。 |
| `expires-at` | instant | 无 | 过了这个时刻 key 被拒绝。 |
| `enabled` | boolean | `true` | 停用的 key 被拒绝。 |

## 缓存 {#cache}

`cosec.authentication.revocation.cache.*`：已吊销令牌和已吊销主体的缓存，在启用 JWT 且有 `cosec-cocache` 时创建。快照文档有自己的
配置项（[快照](#snapshot)）。

| 配置项 | 类型 | 默认值 | 作用 |
|---|---|---|---|
| `cosec.authentication.revocation.cache.*` | [本地缓存设置](#local-cache-settings) | `local-max-age: 30s` | 吊销查询的本地副本（`RevokedTokenCache` 和 `RevokedSubjectCache`）。`local-max-age` 最多 `30s`：更长的值会让启动失败，因为失效消息丢失后，它会让本地一直保留已被提高的吊销所替换的旧吊销（`IDN-26`）。只有实例在最近 30 秒内见过的令牌或主体才有条目，未命中就是请求路径上的一次 Redis 读取。每张表容纳多少条不是配置项：堆的八分之一，按每个令牌 290 字节、每个主体 230 字节计数（[由计算得出，而非配置](#computed-not-configured)、[为 SaaS 网关定容量](./deployment.md#what-a-replica-holds)）。 |

### 本地缓存设置 {#local-cache-settings}

| 配置项 | 类型 | 默认值 | 作用 |
|---|---|---|---|
| `local-max-age` | duration（不带单位的数字表示秒） | `30s` | 本地副本最多存活多久：失效消息丢失时陈旧程度的上限。 |

这项设置只决定本地副本的寿命。吊销记录在 Redis 中的寿命在写入时确定。

## 审计 {#audit}

| 配置项 | 类型 | 默认值 | 作用 |
|---|---|---|---|
| `cosec.audit.kafka.topic` | string | `cosec-audit` | 审计事件的 Kafka topic。 |
| `cosec.audit.kafka.delivery` | `best-effort`、`required` | `best-effort` | Kafka 审计监听器的投递方式。`required` 等待 broker 的确认，因此无法审计的放行会得到 `503`；生产者请配置 `acks=all`。为 `required` 而缺少 `cosec-kafka` 时启动失败（[STA-1](./troubleshooting.md#startup-fails-on-a-missing-module)）。 |

## 决策监听器 {#decision-listeners}

`cosec.observability.listener.*`：`BEST_EFFORT` 决策监听器的队列。`REQUIRED` 决策监听器的时限和关闭时的排空时间都是[计算](#computed-not-configured)得出的（[决策监听器](./observability.md#decision-listeners)）。

它们都不是配置项：每个 `BEST_EFFORT` 监听器的队列容纳堆的六十四分之一中属于它的一份，`REQUIRED` 监听器有 `cosec.pipeline.timeout` 的 20 %，关闭时队列在关闭阶段的六分之一内排空。

## 控制面 {#control-plane}

`cosec.control.*`，需要 `cosec-control` 和 `cosec-cocache`（[发布文档](./storage.md#publishing-documents)）。

控制面按数据面管道读取吊销的方式核查每一位审批人：没有 `RevocationReader` bean，也没有 CoSec 的令牌加 `cosec-cocache` 时启动失败。只有在审批人的凭证从不吊销时，才声明 `RevocationReader.NONE`。

| 配置项 | 类型 | 默认值 | 作用 |
|---|---|---|---|
| `cosec.control.enabled` | boolean | `true` | 当 `cosec-control` 和 `cosec-cocache` 在 classpath 上时，本实例是否运行控制面。`false` 去掉它的一切（它的存储、它自己的快照源、它的变更监听器、维护任务和路由），实例以只读方式读取策略文档和候选，所以它的 Redis 用户对它们只需要读权限（[谁可以写哪些 key](./storage.md#who-may-write-which-keys)）；它在启动时记录 `Control plane off on this instance`。两种角色共用一个镜像的部署在数据面角色上设置它，通常写作 `COSEC_CONTROL_ENABLED=false`。关闭时，对控制面路由的请求由管道像应用不提供的任何路径一样判定（`401`、`403`）；只有某个文档允许该路径时，才会得到框架的 `404`。关闭期间不会拒绝其他 `cosec.control.*` 键。只能是 `true` 或 `false`：其他值会使启动失败；在没有 `cosec-control` 或 `cosec-cocache` 时写明 `true` 也会使启动失败，并指出缺少的制品（STA-1）。 |
| `cosec.control.analysis.route-maps` | string | 未设置 | 各服务的路由映射，逗号分隔的资源位置，读取与拒绝方式和 `cosec.authorization.routes.location` 相同。设置后，变更会带有 `ROUTES` 警告，列出候选中被已映射路由绕开的 `http:` DENY 语句与限流规则（[路由映射](../scenarios/route-maps.md)）。未设置时不做比较，含有这类语句的变更会说明这一点。每个宿主在安装文档时给出的警告只需要它自己的路由映射，不需要这个属性。 |
| `cosec.control.app-id` | string | `cosec-control` | 控制面动作在哪个应用中授权。 |
| `cosec.control.service-url` | URI | 未设置 | 控制面宿主服务端口上控制 API 的基地址，例如 `http://control:8082/cosec/control/v1`，供调用控制面而非内嵌控制面的应用使用：此时 starter 的 `ControlService` 是 `HttpControlService`（`cosec-control-http`；缺少时启动失败并指出它，STA-1），它在 `CoSec-Identity` 中声明每个调用方（[从代码中修改策略](../integration/checks.md#changing-policies-from-your-code)）。它的客户端是 JDK 默认的，不出示客户端证书：服务端口为双向 TLS 时，请声明应用自己的 `ControlService` bean 并使用它自己的 `HttpClient`。宿主在哪里无法计算得出。在运行控制面的实例上设置它会导致启动失败（STA-11）：一个应用只有一个 `ControlService`。 |
| `cosec.control.http.base-path` | string | `/cosec/control` | 控制 API 的路径。路由位于 `{base-path}/v1` 之下，因此移动 API 时版本不会丢失。 |
| `cosec.control.http.enabled` | boolean | `true` | 本实例是否提供控制 API 的路由（`CTL-58`）：`false` 一个也不提供，用于内嵌控制面、只在进程内调用它的应用。只能是 `true` 或 `false`。 |
| `cosec.control.http.service-port` | int | 未设置 | 给直接调用控制面的服务用的独立端口，提供控制 API 的**服务范围**（`CTL-58`）：租户与应用文档（有哪些、读取，以及对租户文档的 `:apply`）和不需要人参与的变更流程（检查并提出租户文档的变更、读取、rebase、abandon、运行或跳过影子窗口、发布）。其余路由（平台文档、审批、回滚、break-glass 和各种查询）在该端口上都是 `404`，按 id 指定的非租户文档的变更、非租户文档变更的列表以及控制 API 之外的任何路径也是；按状态列出时只显示租户文档的变更。控制面门面（`ControlService`）触及的正是这些路由。它从不扩大调用方能做的事：每条路由都按调用方声明的主体授权。只支持 WebFlux；不能是应用端口或管理端口（`0` 绑定一个临时端口，以 `local.control.service.port` 公布）。有服务端口的宿主声明 `only-trusted-callers-can-reach=true`：此时 `only-gateway-can-reach` 启动失败，因为该端口放行服务。未设置则没有这个端口。它就是应用自己的服务器换一个端口（`CTL-71`）：TLS 与客户端认证（`server.ssl.*`）、绑定地址（`server.address`）、HTTP/2、请求头与请求体的上限、超时和转发头处理都是应用的，没有自己的属性；所以用双向 TLS 让 `only-trusted-callers-can-reach` 成立的宿主，服务端口也是双向 TLS，绑定在某个地址的宿主，这个端口也只绑在那里。停止时先解绑，在 `spring.lifecycle.timeout-per-shutdown-phase` 内等待在途请求，再关闭所有仍打开的连接。 |
| `cosec.control.revisions.max-count` | int | `50` | 每个文档总是保留的修订数；更早的修订在同时超过 `min-age` 后被回收。未关闭变更所依赖的修订会被保留。 它同时限定一份文档的未结束变更数（`CTL-83`）：未结束变更会保住它所依赖的修订，所以一份文档的未结束变更达到你保留的修订数后不再接受新变更（在写入之前计数：同一时刻提出的变更可能都会通过）。 |
| `cosec.control.revisions.min-age` | duration | `7d` | 比这年轻的修订会保留，但不超过一个文档能保留的量：记录合计（包括最近 `max-count` 个）至多 `max-count` 乘以文档上限，在最近的之外至多 26,214 条索引项（`CTL-84`）。 |
| `cosec.control.changes.expire-after` | duration | `7d` | 未关闭的变更请求在提出后这么久过期，并离开未关闭变更列表。必须为正：为零时启动失败。 |
| `cosec.control.approval.expire-after` | duration | `72h` | 一次审批的有效期；必须为正，为零时启动失败。长于令牌吊销的保留时长（`cosec.jwt.token-validity.access` 与 `.refresh` 中较长的那个，再加 `cosec.authentication.revocation.skew`）时启动失败：审批会比其令牌的吊销记录活得更久。 |
| `cosec.control.approval.four-eyes` | boolean | `false` | 是否也分析在该文档上持有 `cosec:approve` 的平台主体（信任根）的变更：分析无法证明受限的部分随之需要另一位平台主体审批。升级权限的变更无论如何都需要。 |
| `cosec.control.break-glass.max-duration` | duration | `4h` | 一个 break-glass 绑定最长持续多久。超过 `24h`，或不为正，启动失败。 |
| `cosec.control.shadow.min-duration` | duration | `15m` | 影子窗口最早在这之后、并且有了 `min-samples` 时关闭。控制面每隔它的十五分之一查看一次未关闭的窗口。数据面实例也读取它，但只作为节奏：配置里有它的实例每隔它的五分之一写一次影子报告（至少一秒、至多 10 秒），配置里没有它的实例每 10 秒报告一次。数据面的启动日志会说明是哪一种（[由计算得出，而非配置](#computed-not-configured)）。 |
| `cosec.control.shadow.min-samples` | long | `1000` | 窗口在 `max-duration` 之前关闭所需的已比较样本数。`0` 让窗口只按时间关闭，没有任何请求时也没有任何样本：此时影子步骤什么也证明不了，启动时会以 `WARN` 说明。 |
| `cosec.control.shadow.max-duration` | duration | `24h` | 窗口到这个年龄时即使样本不足也关闭，作为发布者必须确认的证据不足。不得小于 `min-duration`。 |
| `cosec.control.audit.kafka.enabled` | boolean | `true` | Kafka 变更监听器（需要 `cosec-kafka` 和一个 `KafkaOperations` bean）。 |
| `cosec.control.audit.kafka.topic` | string | `cosec-control-audit` | 变更事件的 Kafka topic。 |
| `cosec.control.audit.kafka.delivery` | `best-effort`、`required` | `best-effort` | `required` 使发布和 break-glass 等待 broker 确认。设为 `required` 却无法创建 Kafka 变更监听器时，启动失败。 |

## Id {#ids}

`cosec.cosid.*`，需要 `cosec-cosid` 和使用 CosId 5 的应用（[Id](../architecture/extending.md#ids)）。

| 配置项 | 类型 | 默认值 | 作用 |
|---|---|---|---|
| `cosec.cosid.generator` | string | `default` | CoSec 取用其 id 的 CosId 生成器，连同它的编解码器：请求 id、决策事件 id、令牌 id 和变更 id。生成的 id 不是 1 到 64 个 `A-Z a-z 0-9 . _ -` 字符的生成器会导致启动失败。设置了它却没有 `cosec-cosid` 时，启动失败并给出这个制品（[故障排查](./troubleshooting.md#startup-fails-on-a-missing-module)）；设置了它而 CoSec 的 id 并不来自它（没有 `CosIdRuntime` bean，或应用自己有 `IdGenerator` bean）时，启动也失败。 |

## 社交登录 {#social-login}

`cosec.authentication.login.social.registration.<name>.*` 为每个 `<name>` 配置一个 OAuth 提供方：

```yaml
cosec:
  authentication:
    login:
      social:
        registration:
          github:
            type: github           # 一个 JustAuth AuthDefaultSource
            client-id: ${GITHUB_CLIENT_ID}
            client-secret: ${GITHUB_CLIENT_SECRET}
            redirect-uri: https://app.example.com/oauth/github/callback
```

`type`（一个 JustAuth `AuthDefaultSource`）和 `client-id` 必填。其余字段与 JustAuth 的 `AuthConfig` 一一对应：
`client-secret`、`redirect-uri`、`alipay-public-key`、`union-id`、`stack-overflow-key`、`agent-id`、`usertype`、
`domain-prefix`、`http-config`、`ignore-check-state`、`scopes`、`device-id`、`client-os-type`、`pack-id`、`pkce`、
`auth-server-id`、`ignore-check-redirect-uri`、`tenant-id`、`kid`、`team-id`、`login-type`（默认 `CorpApp`）、`lang`
（默认 `zh`）、`ding-talk-org-type`、`ding-talk-corp-id`、`ding-talk-exclusive-login` 和
`ding-talk-exclusive-corp-id`。布尔值默认 `false`，其余默认无；`ignore-check-state: true` 会让启动失败，因为 state
正是挡住伪造回调的东西。`ignore-check-redirect-uri: true` 可以启动，并以 `WARN` 指名该注册：它只是让 JustAuth 不再检查注册自己的 `redirect-uri` 是否为 http 或 https URL（这是你写下的值，不是请求带来的，所以它不拦任何回调），自定义协议的重定向需要关掉它。任何其他字段（例如拼错的 `pcke`）也会让启动失败。社交登录通过 `StringRedisTemplate` 把 OAuth 状态保存在 Redis 中。

## 影响 CoSec 的 CoCache 配置项 {#cocache-properties-that-affect-cosec}

有 `cosec-cocache` 时，CoSec 经 CoCache 8 的 `CoCacheFactory` 创建它的缓存，所以 CoCache 的配置分层像作用于其他缓存
一样作用于它们。CoCache 配置项的完整列表见 [CoCache 文档](https://cocache.ahoo.me/guide/configuration)。CoCache 的每个
时长都要带单位（`2s`、`10m`），只写数字会使启动失败。

| 配置项 | 对 CoSec 的影响 |
|---|---|
| `cocache.backend` | `redis`（默认）或 `memory`。使用 `memory` 时实例之间不共享任何内容，驱逐检查总是通过，每个实例启动时都没有文档：仅用于本地开发和测试。 |
| `cocache.defaults.cache.*`、`cocache.defaults.store.*` | 只填补缓存的声明没有写出的字段。CoSec 的缓存声明了它们依赖的字段，所以这些配置影响不大：CoSec 的缓存都属于 `store`（[优先级](#precedence)）。 |
| `cocache.overrides.cache.*`、`cocache.overrides.store.*` | 收紧所有缓存的陈旧界限（`local-max-age`、`absent-ttl`）与 `read-failure`，CoSec 锁定的字段除外。 |
| `cocache.caches.[<CacheName>].*` | 按上面的名字设置单个缓存的策略。设置 CoSec 锁定的字段会使启动失败（[优先级](#precedence)）。设置 CoCache 不认识的键或不适用于该缓存的键（通常是拼写错误）同样启动失败，除非 `cocache.caches-validation: warn`（[故障排查](./troubleshooting.md#startup-fails-on-a-locked-cache-setting)）。CoSec 公布它可能创建的每个缓存名，所以为本实例不创建的 CoSec 缓存写的条目（没有运行控制面的服务上的控制面缓存、关闭 JWT 时的吊销表）照常启动。8.0 预览版的共享成员关系缓存 `MembershipCache` 已不再是缓存：任何 `cocache.caches.MembershipCache.*` 都会使启动失败，并指出 `cosec.authorization.membership.ttl`。 |
| `cocache.key-prefix` | 无：CoSec 锁定自己的前缀 [`cosec.key-prefix`](#key-prefix)。 |
| `cocache.redis.command-timeout` | 一条 Redis 命令最多用多久（默认 `2s`）。超时的快照读取算作读取失败（[Redis 不可用时](./storage.md#when-redis-is-unavailable)）。 |
| `cocache.redis.channel-mode` | `pubsub` 或 `sharded` 失效。所有实例以及控制面必须一致。 |
| `cocache.redis.assume-maxmemory-policy` | 读不到 `INFO memory` 时 CoCache 自己的驱逐检查假定的策略。CoSec 的文档和记录是 `Store`，所以 `allkeys-*`、或读不到策略又没有设置此项时，CoCache 拒绝启动；`cosec.authorization.snapshot.eviction-check=warn` 改变不了这一点（[Redis 要求](./storage.md#redis-requirements)）。 |
| `cocache.redis.store-eviction-check` | `volatile-*` 策略遇到策略中 `ttl` 有限的 `Store`（影子缓存）时 CoCache 怎么做：`warn`（默认）、`fail` 或 `off`。吊销表的条目各带自己的寿命，它也会计入，但要等实例写入或读到过一个这样的条目，所以启动时不计入；CoSec 自己的检查从启动起就只接受 `noeviction`（[Redis 要求](./storage.md#redis-requirements)）。 |
| `cocache.redis.store-eviction-check-interval` | CoCache 多久重读一次策略，用于它的日志与 `storeEviction` 健康详情。CoSec 自己每个 `revalidate-interval` 重读一次，用于 `cosecSnapshotEviction`。 |
| `spring.data.redis.*` | CoCache 连接的 Redis，也是限流器和 Redis API key 存储使用的 Redis。 |

控制面的缓存和影子缓存以与快照存储相同的锁定创建，同样的配置规则也适用于它们。

## 优先级 {#precedence}

每个 CoSec 缓存都由 CoCache 的分层逐字段组装；后一步覆盖前一步：

1. CoCache 的类型默认值（`store`：没有 `ttl`，`local-max-age` 30 s；`cache`：`ttl` 1 h）；
2. `cocache.defaults.cache.*` 或 `cocache.defaults.store.*`，只作用于 CoSec 的声明没有写出的字段；
3. CoSec 的声明：快照存储的本地最长存活期取 3 × `cosec.authorization.snapshot.revalidate-interval`，吊销表取
   `cosec.authentication.revocation.cache.*`；
4. 应用的 CoCache `CacheSpecCustomizer` bean；
5. `cocache.overrides.*`，只能收紧；
6. `cocache.caches.[<CacheName>].*`；
7. CoSec 的约束，最后执行，在 `unlock` 之后也执行。

CoSec 声明的值无论取何值都优先于 `cocache.defaults.*`，与 CoCache 自身默认值相等的值（如 `30s` 的 `local-max-age`）也一样。
因此 `cocache.caches.[<CacheName>].*` 配置项优先于对应的 `cosec.authentication.revocation.cache.*` 配置项。CoSec 锁定部分字段
（CoCache 的 `lock`）：全局层跳过它们，设置了它们的 `cocache.caches` 条目使启动失败（除非该条目在 `unlock` 中列出它，
即 CoCache 的破窗开关），修改它们的定制器抛出异常。其中一些还受到约束（第 7 步），连 `unlock` 也改变不了：

| 缓存 | 锁定 | 约束 | 原因 |
|---|---|---|---|
| `PolicySnapshotCache` 以及控制面与影子窗口的权威存储（`RevisionRecordCache`、`RevisionIndexCache`、`ControlLeaseCache`、`ControlListCache`、`ControlAppListCache`、`ChangeRequestCache`、`StageCache`、`CandidateCache`） | `ttl`、`unknown-read`；快照存储还有 `local-max-age` | `ttl` 永不过期，`unknown-read: throw` | Redis 是权威存储（[存储](./storage.md#redis-is-the-store-of-record)）：过期、或把读取失败当作“不存在”，都会悄悄丢掉一个文档，连同它的 DENY 语句。作为 CoCache 的 `Store`，它们从不回收读不懂的内容，失败的删除直接抛出，而不是稍后重试、删掉更新的写入。 |
| `ReferenceIndexCache`、`ControlDocumentSetCache`、`ControlChangeSetCache`、`CandidateStagedCache`（控制面的集合型权威存储：反向引用、文档列表、未完成的变更和暂存列表） | `ttl`、`local-max-age`、`degraded-local-max-age` | `ttl` 永不过期；两个本地最长保留时间都是 1 ns | Redis 也是它们的权威存储；删除检查若读到失效消息丢失后留下的本地副本，就可能放过某个引用者本应阻止的删除（`CTL-42`）。CoCache 8.1 没有为 `SetStore` 提供跳过本地副本的读取，也不接受为零的本地最长保留时间；它以毫秒保存本地过期时间，只在该时间仍晚于其时钟时才使用副本，所以只保留 1 ns 的副本从不被使用，即使在它被填入的那一毫秒之内也不会。`SetStore` 的读取失败总是抛出。 |
| `ShadowReportCache`、`ShadowReporterCache`、`InstanceStatusCache`、`InstanceIndexCache` | `unknown-read`、`ttl` | `unknown-read: throw`；`ttl` 为声明的 8 天（报告、报告者）或 2 分钟（状态；实例列表仍是 8 天） | 故障不能读成“没有样本”或“没有实例”，实例的样本也不能从它报告过的窗口中过期。 |
| `TokenFamilyCache` | `unknown-read` | `unknown-read: throw` | 无法读取的会话会拒绝刷新（`503`），绝不读成不存在。每个条目都带着它所属会话的剩余寿命写入。 |
| `RevokedTokenCache`、`RevokedSubjectCache` | `read-timeout`、`unknown-read`、`absent-ttl`、`local-maximum-size` | `read-timeout`：存储的命令超时；`unknown-read: throw`；`absent-ttl: 30s`；`local-maximum-size`：吊销表在堆中的份额（`IDN-33`） | “未吊销”的答案在本地最多保留 30 秒：更长的 `absent-ttl` 会在失效消息丢失之后的那么长时间里接受已吊销的令牌，`local-max-age` 只能缩短它。作为 `Store`，它们从不回收读不懂的吊销记录，否则其令牌会重新有效。读取失败是“未知”，绝不是“未吊销”：读成不存在会让刷新在一次失败的读取上签发令牌（`IDN-14`）。超时的读取是“无法读取”，流水线校验令牌时会接受它，所以任何一层，包括 `cocache.defaults.store.read-timeout`，都不能让它更早超时。校验时是否接受由 `cosec.authentication.revocation.fail-closed` 决定。 |
| 每个 CoSec 缓存 | key 前缀、命名空间、key 编码器、编解码器、key 过滤器、`ttl` 函数、数据来源 | — | 存储布局由 CoSec 决定，每个实例与控制面都在那里找它。 |

**下一步：** 文档存在哪里、实例如何读取它们，见[存储与缓存](./storage.md)。
