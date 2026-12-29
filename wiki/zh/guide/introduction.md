---
title: "简介"
description: "CoSec 是什么、替你做哪些决策、是否适合你的系统。"
---

# 简介 {#introduction}

面向正在评估 CoSec 的读者：架构师、技术负责人，以及决定是否采用它的开发者。本页说明 CoSec 对每个请求做出什么决策、它在应用中的位置，以及需要哪些模块，让你在写代码之前判断它是否合适。

## CoSec 做什么 {#what-cosec-does}

CoSec 的核心是一个决策函数：

```text
decide(principal, scope, action, resource, environment) -> decision
```

| 输入 | 在 CoSec 中 | 来自 |
|---|---|---|
| principal（主体） | 谁在调用：id、租户、在各空间中的角色、附加策略 | 经过校验的令牌或 API key；角色来自令牌，或来自你的成员关系提供者（API key 总是如此，它只收窄角色） |
| scope（作用域） | 请求所处的租户、应用和空间，以及主体在其中的角色 | 主体的租户、服务绑定的应用（否则是凭证声明的应用）和请求要求的空间，并对照主体的角色检查 |
| action 与 resource（动作与资源） | 作用于 `http:path:/orders/42` 的 `http:GET`；有路由映射时为作用于 `order/42` 的 `order:read` | 请求 |
| environment（环境） | 客户端 IP、时间、设备，以及地区、黑名单等外部属性 | 请求、时钟和你的属性提供者 |
| decision（决策） | `Permit`（可能带有限流义务）、`Deny` 或 `Indeterminate` | |

围绕这个函数，CoSec 提供了在生产环境使用它所需的一切：

- **访问规则即数据。** 策略以及应用策略的绑定都是 JSON 文档：一个平台文档、每个应用一个文档、每个租户一个文档。修改谁能做什么只是一次数据变更，无需重新部署。
- **控制面。** 变更先被提出、检查、编译，在影子窗口中用真实流量试验，授予的权限超出作者独自可授予的范围时需要另一个人审批，然后以修订的形式发布，可以 diff 和回滚。
- **租户、应用与空间。** 主体属于租户，角色在应用内按空间（团队、项目）生效，同一个用户可以在一个空间是管理员、在另一个空间只是只读成员。
- **安全的默认行为。** 没有规则放行就不允许，拒绝永远胜过放行，读不到的数据绝不放行，但有已写明的例外：吊销存储不可读时校验请求令牌（除非 `cosec.authentication.revocation.fail-closed` 为 `true`）、未设置 `strictFailure` 的限流规则，以及重载滞后期间继续按已安装文档决策（`cosec.authorization.snapshot.fail-closed.tenants` 中的租户在超过 `max-lag` 后返回 `503`）（[安全模型](./security-model.md#the-two-documented-exceptions)）。
- **令牌。** JWT 的签发与校验、刷新、登出与吊销，以及面向机器客户端的 API key。
- **运维。** 限流，用于审计、指标和追踪的决策事件，以及对任一请求为何得到某个决策的解释。

术语定义见[核心概念](./concepts.md)，这个函数遵循的规则见[安全模型](./security-model.md)。

### CoSec 不做什么 {#what-cosec-does-not-do}

- **它不是身份提供方。** CoSec 校验令牌，也能为你交给它的主体签发令牌，但校验密码、提供登录页面、联合身份是你的应用（或 IdP）的工作。OAuth 社交登录是可选的附加功能。
- **它不过滤数据。** CoSec 决定请求能否到达处理器。处理器返回哪些行、哪些字段，仍由你的代码决定。策略可以把资源与主体绑定（把资源变量与 `subject.id` 比较），但除非有属性提供者替它获取，它无法查询某条数据库记录归谁所有。
- **没有绑定应用的服务，应用不由 CoSec 来选。** 客户端从不指定应用。绑定了某个应用（`cosec.authorization.scope.app-id`）的服务只接受为该应用签发的凭证；没有绑定的服务按凭证声明的应用决策，所以为应用 A 签发的令牌在应用 B 的服务上仍按 A 决策，没有应用（`aud`）的令牌不读取任何应用文档。空间会被检查：只有主体在某个非默认空间中有角色时，请求才能声明该空间。见[信任边界](./security-model.md#trust-boundaries)。
- **它没有管理界面。** 文档通过控制面的 HTTP API 或 `cosec-migrate` 发布。
- **8.x 不支持 Spring AOT 和 GraalVM 原生镜像。** 支持的是网关镜像与控制面镜像的 JDK AOT 缓存（[AOT 缓存](../operations/deployment.md#aot-cache)）。

## 什么时候用它 {#when-to-use-it}

以下情况适合使用 CoSec：

- 你运行多个 Spring 服务（常常位于 Spring Cloud Gateway 之后），希望访问控制只定义一次；
- 你服务多个租户或团队，它们在不同空间需要不同的角色；
- 访问规则在运行时变化，不能依赖重新部署，且上线前需要评审；
- 你的规则针对请求（`DELETE /orders/**`、`order:cancel`），而不是方法上的注解。

如果你的规则主要取决于返回的数据（请使用数据库的行级安全或领域代码中的规则），或你的服务不运行在 JVM 上，CoSec 就不太合适。

8.x 的 API 是 Kotlin API。Java 应用与其他应用一样配置 starter、编写文档，但 CoSec 的类型是为从 Kotlin 调用而设计的（签名中的值类、挂起的 SPI）；从 Java 直接调用它们不是 8.x 的目标。

## 它在应用中的位置 {#how-it-fits-into-your-application}

CoSec 以过滤器的形式运行在你的处理器之前：WebFlux 中是 `WebFilter`，Spring MVC 中是 Servlet `Filter`，Spring Cloud Gateway 中是 `GlobalFilter`。对每个请求，过滤器把它交给同一条协程 Pipeline，Pipeline 会：

1. 认证令牌或 API key（无效或缺失即为匿名主体）；
2. 解析主体的成员关系和作用域；
3. 从内存中读取编译好的策略快照，请引擎做出决策；
4. 执行 Permit 的义务（限流），并通知决策监听器；
5. 返回结果：被允许的请求继续到达你的处理器，你的代码可以访问安全上下文；其他请求得到 `401`、`403`、`429`、`503` 或 `400`，响应体为 `application/problem+json`。

三种过滤器运行同一条 Pipeline，所以网关和它后面的服务决策一致。CoSec 网关后面的服务也可以改为信任网关的决策（`cosec.pipeline.mode=gateway`）：它从网关转发的 `CoSec-Identity` 头读取已验证的调用方，自己不需要密钥、文档或 Redis，但前提是除网关外没有任何人能访问它（[信任边界](./security-model.md#trust-boundaries)）。你的应用需要提供签发令牌的登录接口。策略通过控制面发布到 Redis，控制面可以运行在你的某个服务中。见 [Web 集成](../integration/web.md)和[架构概览](../architecture/overview.md)。

## 模块 {#modules}

应用依赖 Spring Boot 自动配置 `cosec-spring-boot`，并在它旁边添加所需的模块（见[快速开始](./quick-start.md#add-the-dependency)）。starter 会装配它在类路径上找到的每个模块。每个应用需要一个 Web 适配器；多数还需要 `cosec-cocache`，让 Redis 成为策略快照和已吊销令牌的权威存储。

| 你需要 | 添加 | 同时添加 |
|---|---|---|
| 在 Spring WebFlux 服务中做授权 | `cosec-webflux` | |
| 在 Spring MVC 服务中做授权 | `cosec-webmvc` | |
| 在 Spring Cloud Gateway 中做授权 | `cosec-gateway` | |
| 在 Redis 中存放策略快照、已吊销令牌、API key、影子窗口，以及集群范围的限流 | `cosec-cocache` | `org.springframework.boot:spring-boot-data-redis`、`me.ahoo.cocache:cocache-spring-boot-starter` |
| 控制面：发布、历史、回滚、影子窗口、审批、模拟 | `cosec-control`（会带上 `cosec-control-sdk`） | `cosec-cocache` |
| 调用控制面的代码：`ControlService`、`ControlCaller`、类型化的 `ControlClient` | `cosec-control-sdk`，加一个实现：进程内的是 `cosec-control`，调用控制面宿主的是 `cosec-control-http`（它会带上 `cosec-runtime`） | |
| 通过 OAuth 社交登录 | `cosec-social` | 保存其 OAuth state 的 `cosec-cocache`，或你自己的 `SocialStateStore` |
| 每次决策一个追踪 span | `cosec-opentelemetry` | |
| 按结果统计的每次决策计时器，以及快照源的指标 | `cosec-micrometer` | 一个 `MeterRegistry`（例如 `spring-boot-starter-actuator`） |
| 从 OpenAPI 描述生成路由映射和应用文档 | `cosec-openapi` | `org.springframework.boot:spring-boot-starter-actuator`、`org.springdoc:springdoc-openapi-starter-webflux-api` 或 `-webmvc-api` |
| 把决策事件（以及可选的控制面变更）发送到 Kafka | `cosec-kafka` | `org.springframework.boot:spring-boot-starter-kafka` |
| 把客户端所在地区作为外部属性 | `cosec-ip2region` | |
| CoSec 应用的浏览器或 Node 客户端：登录、轮换下的刷新、登出、problem 类型 | npm 上的 `@ahoo-wang/cosec-fetcher`、`@ahoo-wang/cosec-react`，随 CoSec 一起发布；不是 Gradle 模块 | [构建客户端](../integration/clients.md) |
| 来自 CosId 5 的请求 id、令牌 id 和变更 id | `cosec-cosid` | `me.ahoo.cosid:cosid-spring-boot-starter` 5.x |

控制面也以镜像 `cosec-control` 提供，用于把它作为网关旁边自己的一个进程来运行的部署（[控制面宿主](../operations/deployment.md#the-control-plane-host)）；它不是要添加的模块。内嵌控制面的 IAM 服务则添加 `cosec-control`（[选择部署方式](../operations/topologies.md#the-control-plane)）。

“同时添加”一列是 starter 中该模块的自动配置除模块本身之外还需要的依赖。请像构建里的其他库一样给出它们的版本：CoSec 不管理它们（见[CoSec 对构建的要求](#what-cosec-needs-from-your-build)）。

已开启的功能所需的模块会在启动时检查：缺少模块时应用会快速失败并指明所需制品——例如 Spring MVC 宿主缺少 `cosec-webmvc`、WebFlux 宿主缺少 `cosec-webflux`、Spring Cloud Gateway 宿主缺少 `cosec-gateway`（即使 `cosec.enabled=false`）、`cosec.api-key.store=redis` 缺少 `cosec-cocache`、`cosec.audit.kafka.delivery=required` 缺少 `cosec-kafka`、`cosec.metrics.enabled=true` 缺少 `cosec-micrometer`、`cosec.control.enabled=true` 缺少 `cosec-control` 或 `cosec-cocache`、`cosec.control.service-url` 缺少 `cosec-control-http`、社交登录既无 `cosec-cocache` 又无 `SocialStateStore` Bean，或 `cosec.cosid.generator` 缺少 `cosec-cosid`（[故障排查](../operations/troubleshooting.md#startup-fails-on-a-missing-module)）。

starter 始终引入 `cosec-runtime`（协程请求管道、快照与令牌校验）、`cosec-document`（策略文档、路由映射及其格式）、`cosec-spi`（扩展点）、`cosec-engine` 和 `cosec-model`（纯函数决策引擎）、`cosec-api`（公共契约）、`cosec-annotations`（每个 `@OptIn(ExperimentalCoSecApi::class)` 导入的稳定性标记）、`cosec-login`（登录与签发令牌）以及 `cosec-jwt`（JWT 令牌）。`cosec-bom` 用于对齐应用可以依赖的 CoSec 模块的版本。

`cosec-testkit` 是测试依赖：它用 JUnit 6（Jupiter）针对你自己的策略文档运行场景，方式与 CoSec 的一致性测试套件相同（[策略测试](../policies/testing.md)）。

有三个模块是可运行的工具或服务端应用，而非应用的库依赖：

- `cosec-migrate` 是命令行工具：将 7.x 数据转换为 8.x 文档、发布初始文档，并为控制面绑定第一位平台管理员（`bootstrap`）。见[升级](../operations/upgrading.md)。
- `cosec-gateway-server` 与 `cosec-control-server` 是基于这些模块构建的开箱即用服务端镜像（网关与独立控制面宿主）：直接部署即可，不要将其作为依赖（见[部署](../operations/deployment.md)）。

不使用 Spring Boot 时，用 `Pipeline.builder(authenticator, store)` 在你的文档存储之上构建一个 `Pipeline`，在你自己的传输层中调用它。构建器是 `@ExperimentalCoSecApi`：每加一个端口它就多一个方法，可能在次版本中改变。要用真实管道测试你的代码，请使用 `PipelineFixture`（`cosec-testkit`）。见[扩展 CoSec](../architecture/extending.md)和[测试策略](../policies/testing.md#testing-your-code-against-a-real-pipeline)。

## CoSec 对构建的要求 {#what-cosec-needs-from-your-build}

这里是唯一说明应用的构建要为 CoSec 提供什么、加入 CoSec 会改变构建中什么的地方。

- **JDK 21 或更高版本。**
- **Spring Boot 4.2。** CoSec 在 4.2 的某一个补丁版本上构建和测试。每个使用 Spring 或 Spring Boot 的模块都在自己的元数据里写明该版本的各个版本号，作为它需要的最低版本（Gradle 模块元数据里是 `requires`，POM 里是普通版本）；确切的数字在那里，不在本页。请使用该版本或更新的版本。使用较旧 4.2.x 的应用，在 Gradle 自带的 platform 支持下（Spring Boot BOM 的 `platform(...)`），CoSec 用到的 Spring 和 Spring Boot 模块会被提升到该版本，其余的保持不变。使用 Maven，或 Spring 的依赖管理插件时，由应用导入的 Spring Boot BOM 决定版本，所以保持应用自己的版本。使用 `cosec-gateway` 时，需要 Spring Cloud 2026.0（Spring Cloud Gateway 5.1），即基于 Spring Boot 4.2 构建的发布列车。
- **Kotlin 2。** CoSec 用 Kotlin 2 编写，`kotlin-stdlib` 会像任何库一样被提升到它构建时的版本。
- **CoCache 8，仅在使用 `cosec-cocache` 时。** CoCache 8 与 CoCache 4 的 Maven 坐标相同（`me.ahoo.cocache:cocache-core`），包名却不同（`me.ahoo.cocache`，而不是 `me.ahoo.cache`），所以两者不能共存于同一个类路径。应用自身代码或所用框架基于 CoCache 4 时，不能添加 `cosec-cocache`。其他模块不需要 CoCache。

模块对你的构建做什么：

- **没有任何 CoSec 模块导入 platform。** 它的 POM 和 Gradle 模块元数据只写明它需要的库及各自的版本，别无其他：没有 Spring Boot、Spring Cloud 或 CoCache 的 BOM，也没有测试或构建工具。加入 `cosec-login` 只会改变 `cosec-login` 所需之物的版本，构建中的其他东西都不变。
- **模块写明的版本是最低版本，绝不是严格版本。** 应用有更新的版本时保持它。
- **`cosec-bom` 只对齐 CoSec 自己的模块。** 它列出应用可以依赖的 CoSec 模块（命令行工具 `cosec-migrate` 不是），不管理任何第三方版本。导入它可以让每个 CoSec 模块使用同一个版本，也可以自己给每个模块写同一个版本。
- **只用于编译的依赖不会被带上。** `cosec-cocache` 和 `cosec-kafka` 的 API 中有 `cosec-control`，用于控制面的端口；它们的 POM 把它标为 `provided`，所以 Maven 不会因这两个模块而把 `cosec-control`（以及经由它的 `cosec-runtime`）带到运行时。使用控制面的应用自己添加 `cosec-control`。

CoSec 自己的构建所依据的 platform `cosec-dependencies` 从 8.0 起不再发布：CoSec 的模块用 `cosec-bom` 对齐版本，其余依赖的版本由你自己声明。

## 下一步 {#where-to-go-next}

按你正在做的事选一条路径。路径上的每一页末尾都链接到下一页。

| 你是 | 按顺序阅读 |
|---|---|
| 评估 CoSec 的人 | 本页 → [核心概念](./concepts.md) → [模型](./model.md) → [安全模型](./security-model.md) → [架构概览](../architecture/overview.md) |
| 接入 CoSec 的开发者 | [快速开始](./quick-start.md) → [Web 集成](../integration/web.md) → [认证](../integration/authentication.md) → [代码中的权限检查](../integration/checks.md) → [配置](../operations/configuration.md) |
| 策略作者 | [核心概念](./concepts.md) → [模型](./model.md) → [策略语言](../policies/language.md) → [角色权限](../policies/role-permissions.md) → [限流](../policies/rate-limiting.md) → [测试策略](../policies/testing.md) |
| 跟着完整示例走 | [模型](./model.md) → [简单模式](../scenarios/simple-mode.md) → [不使用空间的应用](../scenarios/app.md) → [系统角色与自定义角色](../scenarios/roles.md) → [使用空间的应用](../scenarios/spaces.md) → [限定在一个空间的服务账号](../scenarios/service-account.md) → [租户所有者](../scenarios/tenant-owner.md) → [外部事实源同步角色](../scenarios/external-source.md) → [按业务动作授权](../scenarios/route-maps.md) → [网关拓扑](../scenarios/gateway.md) |
| 在生产环境运行 CoSec 的人 | [选择部署方式](../operations/topologies.md) → [部署](../operations/deployment.md) → [配置](../operations/configuration.md) → [存储与缓存](../operations/storage.md) → [可观测性](../operations/observability.md) → [故障排查](../operations/troubleshooting.md) → [升级](../operations/upgrading.md) → [加固清单](./security-model.md#hardening-checklist) |
| 构建 CoSec 应用的客户端 | [快速开始](./quick-start.md) → [构建客户端](../integration/clients.md) → `@ahoo-wang/cosec-fetcher` 的 README |
| CoSec 的贡献者 | [架构概览](../architecture/overview.md) → [扩展 CoSec](../architecture/extending.md) → [`CONTRIBUTING.md`](https://github.com/Ahoo-Wang/CoSec/blob/main/CONTRIBUTING.md) |

上线之前，每个人都应该读一遍[安全模型](./security-model.md)，并逐项完成它的[加固清单](./security-model.md#hardening-checklist)。
