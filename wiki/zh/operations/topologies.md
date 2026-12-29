---
title: "选择部署方式"
description: "CoSec 的常见部署方式：单服务自行执行授权、网关与后端服务、校验另一服务所签发令牌的服务、登录服务，以及控制面的两种部署形态（独立宿主或内嵌于 IAM 服务）。说明每种方式的运行组件、所需配置、访问目标与安全前提。"
---

# 选择部署方式 {#choosing-a-deployment}

面向规划进程划分与基础设施依赖的运维人员和架构师。下面每种部署方式都是共享同一个 Redis 的一组 Spring Boot 应用，区别在于由谁决策、由谁校验令牌、由谁持有哪把密钥。请配合[加固清单](../guide/security-model.md#hardening-checklist)阅读：本页说明每种方式依赖的安全前提，清单说明承载流量前必须核对的事项。具体配置见[配置](./configuration.md)，容器镜像与部署清单见[部署](./deployment.md)。

| 部署方式 | 进程 | 谁决策 | 谁校验令牌 | 安全前提 |
|---|---|---|---|---|
| [单服务自行执行授权](#one-service-that-enforces) | 一个应用 | 该服务 | 该服务 | 签名密钥与 Redis |
| [网关与 `gateway` 模式的后端服务](#a-gateway-with-services-behind-it) | 网关及后端服务 | 网关 | 网关 | 网关与后端服务之间的网络隔离 |
| [网关与后端服务各自决策](#a-gateway-and-services-that-decide-again) | 网关及后端服务 | 两者 | 两者 | 每个进程共享签名密钥，以及 Redis |
| [校验另一服务所签发令牌的服务](#a-service-that-verifies-tokens-another-service-issues) | 签发方旁的一个应用 | 服务自身代码 | 该服务 | 签发方的密钥与签发方的 Redis |
| [登录服务](#a-login-service) | 一个应用 | | 负责签发 | 签名密钥 |
| [网关、控制面宿主与 IAM](#control-plane-host) | 网关、`cosec-control` 镜像与 IAM 服务 | 运维请求由网关决策；每次变更由控制面决策 | 宿主不校验，信任收到的身份头 | 仅放行指定调用方的网络隔离，以及 Redis 写权限 |
| [网关与内嵌控制面的 IAM](#control-plane-embedded) | 网关与一个 IAM 应用 | 运维请求由网关决策；每次变更由控制面决策 | IAM 服务签发；网关校验 | 网关作为唯一入口、IAM 自身代码，以及 Redis 写权限 |

## 各部署方式的共同前提 {#what-every-topology-shares}

- **Redis 是权威存储**，保存文档、吊销记录与会话，需启用 `maxmemory-policy noeviction`、持久化、副本与备份（[Redis 要求](./storage.md#redis-requirements)）。同一环境内所有读写 CoSec key 的进程必须使用相同的 `cosec.key-prefix`。
- **`cosec.jwt.secret` 同时用于签名与校验。** HMAC 是对称算法：**任何持有该密钥的进程都可以为任意租户、主体和角色签发令牌**，包括控制面的 `(platform)` 管理员。因此“只校验”的服务在安全等价上也是签发方：只把密钥分发给值得信任的进程，妥善存放在密钥管理服务中，并将密钥泄露视为全部账号失陷。每个部署仅有一把密钥且无密钥 id，轮换期间新旧实例混跑会产生 `401` `token-invalid`，所有会话需重新登录；请在低峰期安排轮换。
- **启动检查兜底接线。** Starter 在启动时校验缺失模块（[模块](../guide/introduction.md#modules)），拒绝未知的 `cosec.*` 配置项和无法识别的功能开关值（[功能开关](./configuration.md#feature-switches)），并输出一行 `INFO` 启动摘要；若 `cosec.enabled=false` 则输出一行 `WARN`（[启动摘要](./observability.md#startup-summary)）。

## 单服务自行执行授权 {#one-service-that-enforces}

快速开始构建的形态：单个 Spring Boot 应用，使用默认的 `cosec.pipeline.mode=enforce`。

| | |
|---|---|
| 运行 | 应用引入 `cosec-spring-boot`、Web 适配器（`cosec-webflux` 或 `cosec-webmvc`）和 `cosec-cocache`（以及 Spring Redis 与 CoCache starter）；按需引入 `cosec-control`、`cosec-kafka`、`cosec-micrometer` |
| 配置 | `cosec.jwt.secret`、`spring.data.redis.*`，按需配置 `cosec.authorization.scope.app-id` 和 `cosec.authorization.remote-ip.max-trusted-index` |
| 访问目标 | Redis（主节点）；启用 Kafka 审计时还需连接 Kafka |
| 安全前提 | 签名密钥；依赖前置代理配置推导出的客户端地址 |
| CoSec 会检查 | 功能所需模块；三个令牌存储；Redis `noeviction`；客户端地址设置；平台文档就绪状态 |
| CoSec 不检查 | Redis 是否开启持久化或副本；不同环境是否使用不同前缀；多进程间密钥是否一致 |

见[快速开始](../guide/quick-start.md)、[Web 集成](../integration/web.md)和[存储](./storage.md)。

## 网关与 `gateway` 模式的后端服务 {#a-gateway-with-services-behind-it}

Spring Cloud Gateway 基于策略文档决策；每个后端服务配置 `cosec.pipeline.mode=gateway`，从网关转发的 `CoSec-Identity` 请求头读取调用方。

| | |
|---|---|
| 运行 | 网关（[镜像](./deployment.md)，或 `cosec-gateway` 加 `cosec-cocache`），以及带 `cosec-webflux` 或 `cosec-webmvc` 的各后端服务 |
| 配置 | 网关：`cosec.jwt.secret`、Redis 与路由；服务：`cosec.pipeline.mode=gateway` 和 `cosec.pipeline.identity.only-gateway-can-reach=true`（无需 Redis 和密钥） |
| 访问目标 | 网关：Redis 与后端服务；服务：无需连接任何 CoSec 基础设施 |
| 安全前提 | **完全依赖网络隔离** |
| CoSec 会检查 | 缺少可达性声明、启用 hidden-method 过滤器或在 Spring Cloud Gateway 宿主上设置 `gateway` 模式时启动失败；启动时记录一行 `INFO` 确认边界声明；每个请求拒绝无法解析、版本未知、过期或超大的请求头 |
| CoSec 不检查 | 实际哪些主体或进程能访问该服务 |

`CoSec-Identity` 是无签名的 base64url JSON。**`gateway` 模式下的服务无条件相信收到的 `CoSec-Identity`**：任何能直连该服务的调用方都可以冒充任意主体（包括平台管理员）。在开放服务访问之前，必须先建立网络隔离：例如仅放行网关 Pod 的 Kubernetes `NetworkPolicy`、私有网络或双向 TLS。Kubernetes 命名空间默认没有网络策略，集群内任意 Pod 都可伪造该请求头。可参考 [`k8s/examples/gateway-mode-service-networkpolicy.yaml`](https://github.com/Ahoo-Wang/CoSec/blob/main/k8s/examples/gateway-mode-service-networkpolicy.yaml)，仅放行网关命名空间中标签为 `app.kubernetes.io/name: cosec-gateway` 的 Pod，并通过其他标签的 Pod 验证网络插件确实执行了策略。`cosec.pipeline.identity.max-age` 只能限制截获头的重放时长，伪造者可将 `iat` 设为当前时间。见[网关后面的服务](./deployment.md#services-behind-the-gateway)和[信任边界](../guide/security-model.md#trust-boundaries)。

## 网关与后端服务各自决策 {#a-gateway-and-services-that-decide-again}

网关认证并决策后转发凭证（`cosec.gateway.identity.forward-authorization: true`，仅发往 `lb://` 路由及标记了 `cosec-identity: true` 的路由），每个后端服务再运行完整管道。

| | |
|---|---|
| 运行 | 同上网关，以及处于 `enforce` 模式的后端服务 |
| 配置 | 每个服务配置与网关一致的 `cosec.jwt.secret`、Redis、相同的 `cosec.key-prefix`，以及各自的 `cosec.authorization.scope.app-id` |
| 访问目标 | 网关与各服务：Redis |
| 安全前提 | 各进程共享的签名密钥（见上）与一致的 key 前缀 |
| CoSec 会检查 | 不做跨进程检查 |
| CoSec 不检查 | 网关与服务是否持有相同的密钥或前缀 |

密钥不一致会在后端服务返回 `401` `token-invalid`；前缀不一致会因读不到平台文档而返回 `503`。文档组织、动作命名与二次决策流程见[网关拓扑](../scenarios/gateway.md)。

## 校验另一服务所签发令牌的服务 {#a-service-that-verifies-tokens-another-service-issues}

位于签发方旁的资源服务器：校验签发方的令牌，并在自身业务代码中执行授权决策。

| | |
|---|---|
| 运行 | 一个 `enforce` 模式的应用，引入 `cosec-cocache`，不启用登录 |
| 配置 | 签发方的 `cosec.jwt.secret` 与 `cosec.jwt.algorithm`；**签发方的 Redis**（`spring.data.redis.*`）与 `cosec.key-prefix`；本地内存中的平台文档 |
| 访问目标 | 签发方的 Redis |
| 安全前提 | 签发方的密钥，以及能够读取签发方的吊销记录 |
| CoSec 会检查 | 启动时校验三个令牌存储；使用 `RevocationReader.NONE` 时记录 `WARN` |
| CoSec 不检查 | 前缀是否与签发方一致：前缀不同会读到空吊销表，导致已吊销的令牌被静默放行 |

完整文档与示例见[校验另一服务所签发令牌的服务](../scenarios/resource-server.md)。

## 登录服务 {#a-login-service}

负责签发令牌的应用（starter 自带 `cosec-login` 和 `cosec-jwt`）。

| | |
|---|---|
| 运行 | 配置了 `cosec.authentication.login.*` 的应用，按需提供刷新与登出路由 |
| 配置 | `cosec.jwt.*` 与 `cosec-cocache`（用于令牌存储）；位于网关之后时需显式设置 `cosec.jwt.enabled=true` |
| 访问目标 | Redis（写入吊销记录和会话） |
| 安全前提 | **签名密钥，即全部账号的信任根** |
| CoSec 会检查 | 启动时校验密钥存在性与长度、令牌存储，以及刷新与登出路由配置 |
| CoSec 不检查 | 网关与各校验方是否持有相同的密钥 |

见[认证](../integration/authentication.md)和[你的应用提供什么](../integration/clients.md#what-your-application-serves)。

## 控制面 {#the-control-plane}

策略文档的唯一写入方：变更需经校验、影子窗口验证与审批后方可发布。控制面仅有以下两种部署方式，运行同一份代码，区别在于部署位置和调用方。

### 网关、控制面宿主与 IAM {#control-plane-host}

控制面以独立进程（`cosec-control` 镜像）运行在网关之后；IAM 服务像其他被放行的服务一样调用其服务端口。

| | |
|---|---|
| 运行 | 同上网关、[`cosec-control` 镜像](./deployment.md#the-control-plane-host)，以及签发令牌并通过服务端口提交程序化变更的 IAM 服务 |
| 配置 | 宿主：`cosec.pipeline.identity.only-trusted-callers-can-reach=true`（不设置则拒绝启动）、具备写权限的 Redis 账户，以及按端口仅放行对应调用方的网络策略；网关：将 `/cosec/control/**` 路由至宿主并标记 `cosec-app-id: cosec-control`；使用 `cosec-migrate bootstrap` 初始化首位管理员 |
| 访问目标 | Redis（写权限），启用变更审计时连往 Kafka；IAM 服务访问宿主的服务端口 |
| 安全前提 | **仅放行网关与指定服务的网络隔离**，以及对 Redis 的写权限。宿主不持有签名密钥，也不校验令牌 |
| CoSec 会检查 | 声明已填写且与端口匹配（启用服务端口时仅声明 `only-gateway-can-reach` 会启动失败）；镜像禁止开启凭证校验、登录或 API key；每个控制动作均按策略针对所声明的主体决策 |
| CoSec 不检查 | 网络隔离声明是否属实；获准访问服务端口的服务是否只声明其所代表的主体 |

首份平台文档仍需通过 `cosec-migrate publish` 安装，安装前宿主处于未就绪状态。运维人员的请求经网关校验令牌并转发 `CoSec-Identity` 到达；后端服务通过 `HttpControlService`（`cosec-control-http`、`cosec.control.service-url`）调用服务端口，由其为每次调用附加 `CoSec-Identity` 请求头（[从代码中修改策略](../integration/checks.md#changing-policies-from-your-code)）。

### 网关与内嵌控制面的 IAM {#control-plane-embedded}

控制面作为库内嵌在网关之后的 IAM 应用中，无需单独部署控制面宿主。

| | |
|---|---|
| 运行 | 同上网关；引入 `cosec-control` 与 `cosec-cocache` 的 IAM 应用，以 `enforce` 模式配合 `cosec.pipeline.caller=forwarded-identity` 运行，在进程内通过 [`ControlService`](../integration/checks.md#changing-policies-from-your-code) 调用控制面 |
| 配置 | `cosec.pipeline.identity.only-gateway-can-reach=true`；具备写权限的 Redis 账户；面向运维人员时在网关将 `/cosec/control/**` 路由至 IAM 并标记 `cosec-app-id: cosec-control`；仅进程内调用、不暴露控制面 HTTP API 时设 `cosec.control.http.enabled=false` |
| 访问目标 | Redis（写权限），启用变更审计时连往 Kafka |
| 安全前提 | **网关作为唯一入口**、IAM 自身代码及 Redis 写权限：该进程代码持有写账户，其声明的执行主体会被直接信任 |
| CoSec 会检查 | 边界声明及未启用 hidden-method 过滤器；每个控制动作按策略针对所声明的主体决策并记录，进程内代码调用在 `via.method` 中记为 `in-process` |
| CoSec 不检查 | 边界声明是否属实；IAM 自身业务路由（使用 `forwarded-identity` 时 Web 适配器不对请求决策，这些路由必须在网关处授权） |

无论谁发起，需要双人审批的变更都会停留在 `AWAITING_APPROVAL`，等待审批人经网关在运维路由上批准。IAM 的每个实例都会运行控制面维护任务（修订回收、关闭影子窗口、对账应用列表与暂存列表），由租约互斥协调，因此可安全运行多副本且同一任务同时仅由一个实例执行。

### 控制面的信任边界 {#what-the-control-plane-trusts}

两种部署都信任收到的无签名 `CoSec-Identity` 请求头。任何能直连控制面宿主或 IAM 服务的调用方，都可以声明为任意主体（包括平台管理员）并发布任意租户的策略。控制面仍会按策略为所声明的主体决策并记录每一步，包括声明的身份、凭证方式与 id、请求 id 以及来源连接地址（[控制面变更日志](./observability.md#control-plane-change-log)）；但这无法防御已被攻破且拥有网络可达性的工作负载（它同样可以冒充第二主体批准自己的变更）。**网络隔离才是真正的边界**：正因如此，宿主在运维明确声明网络可达性之前拒绝启动；一旦网关或获准访问服务端口的任意服务失陷，控制面即告失陷。

在两种部署中，修改平台文档、`(platform)` 租户文档或控制应用文档时，若变更会导致发布者被锁在控制面之外，发布将返回 `422`，除非请求显式携带 `"lockout": true`。已确认的锁定或检查未能发现的锁定，由持有存储凭证的人员通过 `cosec-migrate restore` 恢复（[从锁定中恢复](./storage.md#recovering-from-a-lock-out)）。

见[控制面](../policies/testing.md#the-control-plane)、[存储](./storage.md#publishing-documents)和[之后修改文档](../guide/quick-start.md#change-a-document-later)。

**下一步：**运行网关镜像及其清单，见[部署](./deployment.md)。
