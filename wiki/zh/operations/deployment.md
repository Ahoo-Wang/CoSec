---
title: "部署网关服务"
description: "运行 cosec-gateway-server 与 cosec-control-server 镜像、在 Kubernetes 上部署、规划内存容量，以及使用 JDK 25 AOT 缓存加速启动。"
---

# 部署网关服务 {#deploying-the-gateway-server}

面向通过 Docker 镜像或在 Kubernetes 上运行 `cosec-gateway-server`（集成 CoSec 的 Spring Cloud Gateway）或
`cosec-control-server`，以及构建派生镜像的运维人员。本指南说明镜像内容、外部插件、身份转发、就绪与关闭、独立控制面宿主、
Kubernetes 清单、容量规划、CI 校验及 JDK 25 AOT 缓存。所有 `cosec.*` 配置项及默认值见[配置](./configuration.md)。

## 镜像 {#the-image}

CI 基于 [`platform/gateway-server/Dockerfile`](https://github.com/Ahoo-Wang/CoSec/blob/main/platform/gateway-server/Dockerfile)
为 `linux/amd64` 和 `linux/arm64` 构建 `cosec-gateway-server`，并发布到 `ahoowang/cosec-gateway`、
`ghcr.io/ahoo-wang/cosec-gateway` 与 `registry.cn-shanghai.aliyuncs.com/ahoo/cosec-gateway`。该网关服务是独立应用，
仅以容器镜像发布，不作为库发布。

**标签策略。** 分支推送（`main`、`7.x`）、PR 标签（`pr-<编号>`）与每晚构建会随每次构建移动，切勿用于生产环境。版本标签
（`v8.1.2`）发布不可变标签（`8.1.2`）；稳定版同时推进 `<主版本>.<次版本>`（`8.1`）。CoSec 8 不发布 `latest`（该标签保留
给 7.x，防止拉取 `latest` 的 7.x 部署因存储格式不兼容而中断）。生产环境请固定确切版本标签或镜像摘要
（`ahoowang/cosec-gateway@sha256:...`）。[`k8s/`](#kubernetes) 清单在 `k8s/base/kustomization.yaml` 中固定发布标签。

- **JDK。** CoSec 库面向 Java 21；容器镜像运行在 JDK 25（Alibaba Dragonwell 25，`dragonwell:25-ubuntu`）以启用
  [AOT 缓存](#aot-cache)。
- **必需配置。** `COSEC_JWT_SECRET`（无默认值；见[认证](../integration/authentication.md)）和 Redis 地址（如
  `SPRING_DATA_REDIS_URL`）。
- **目录结构。** 应用位于 `/opt/cosec-gateway-server`，以非特权用户 `appuser`（uid `999`）运行，仅对 `logs/` 与 `data/`
  拥有写权限；jar、启动脚本、`plugins/` 与 AOT 缓存均归 `root` 所有且对运行用户只读。挂载 `config/application.yaml` 可
  逐键覆盖镜像默认值（`routes` 等列表会整体替换）。默认 JVM 参数在 `bin/cosec-gateway-server` 中（ZGC、2 GiB 堆），
  `JAVA_OPTS` 追加在其后生效（[内存](#memory)）。默认不启动 JMX agent；如需开启，请在 `JAVA_OPTS` 中绑定回环地址
  （`-Dcom.sun.management.jmxremote -Dcom.sun.management.jmxremote.port=5555 -Dcom.sun.management.jmxremote.host=127.0.0.1 -Djava.rmi.server.hostname=127.0.0.1 -Dcom.sun.management.jmxremote.authenticate=false -Dcom.sun.management.jmxremote.ssl=false`），
  再经 `kubectl port-forward` 或 `docker exec` 访问（`jcmd` 无需 JMX）。
- **内置模块与默认值。** 内置网关过滤器、`cosec-cocache`、OpenTelemetry 追踪、`cosec-kafka`、`cosec-ip2region`、
  `cosec-micrometer` 及 `/actuator/prometheus` 指标导出。镜像默认值
  （[`application.yaml`](https://github.com/Ahoo-Wang/CoSec/blob/main/platform/gateway-server/src/main/resources/application.yaml)）
  关闭 Kafka 审计（`cosec.audit.kafka.enabled: false`）、登录（`cosec.authentication.login.enabled: false`）和 ip2region
  （`cosec.ip2region.enabled: false`——若文档读取 `ext.ip2region.*`，需设置 `COSEC_IP2REGION_ENABLED=true`）。网关镜像不含
  控制面（请通过 `cosec-migrate` 或[控制面宿主](#the-control-plane-host)发布），也未内置 `MembershipProvider` Bean，因此启用
  `cosec.api-key.enabled=true` 需通过派生镜像或插件提供该 Bean。
- **端口与指标。** **8080** 端口提供网关路由以及 `/livez`、`/readyz`（Spring Boot 探针分组，不受 CoSec 拦截，可在发布
  文档前验证客户端监听端口：存活 `200`、就绪 `503`）。**8081** 端口提供 actuator（`/actuator/health`、
  `/actuator/health/liveness`、`/actuator/health/readiness`、`/actuator/prometheus`）。CoSec 不对 8081 端口做授权，仅应
  向监控网络暴露（`-p 8080:8080` 只暴露网关端口）。CoSec 指标仅使用有界标签（绝不含租户、主体、路径或令牌；见
  [可观测性](./observability.md#metrics)）。
- **Docker `HEALTHCHECK`。** 每 30 秒探测 `http://localhost:8080/livez`（不探测 `/actuator/health`，因平台文档安装前
  后者为 `DOWN`；见[就绪](#readiness)）。

```bash
docker run -d -p 8080:8080 \
  -e SPRING_DATA_REDIS_URL=redis://redis:6379 \
  -e COSEC_JWT_SECRET=... \
  ahoowang/cosec-gateway:<version>
```

### 外部插件 {#external-plugins}

`cosec-gateway-server` 默认从 `/opt/cosec-gateway-server/plugins`（`$APP_HOME/plugins`）加载外部扩展 jar；镜像已预先
建好该空目录，归 `root` 所有并对 `appuser` 只读（权限 `0755`）。设置 `COSEC_PLUGINS_DIR` 可覆写插件目录。

- **启动脚本级环境变量，非 Spring 配置项。** `bin/cosec-gateway-server` 在 `exec` 启动 JVM 之前读取并清除（`unset`）
  `COSEC_PLUGINS_DIR`，因此 Spring Boot 的[未知配置项检查](./configuration.md#unknown-properties)不会看到或拒绝它。
- **保留 AOT 缓存。** 当插件目录不存在或不含 `.jar` 文件时，启动脚本保持 `CLASSPATH` 逐字节不变，镜像自带的 JDK 25
  [AOT 缓存](#aot-cache)继续生效。存在 `.jar` 文件时，脚本按确定性顺序追加到 `CLASSPATH`；在默认 `-XX:AOTMode=auto` 下，
  JVM 忽略预训练缓存并按常规方式启动，若要在带插件时恢复 AOT 加速，可在派生镜像中[训练自定义缓存](#training-your-own-cache)。
- **自动装配。** 任何在 `META-INF/spring/org.springframework.boot.autoconfigure.AutoConfiguration.imports` 中声明自动配置
  的 Spring Boot 或 Spring Cloud Gateway 扩展 jar，无需 fork 或重建镜像即可自动生效——如自定义
  `ReactorServiceInstanceLoadBalancer`、服务发现 Starter、`MembershipProvider`、`AttributeProvider` 或 `DecisionListener`
  审计插件（[扩展 CoSec](../architecture/extending.md)）。自定义网关过滤器与负载均衡器遵循[过滤器顺序](../integration/web.md#filter-order)，
  并按[访问安全上下文](../integration/web.md#accessing-the-security-context)读取已校验的上下文。

在 Kubernetes 上，可通过 `initContainer` 将插件复制到 `emptyDir` 卷并只读挂载到 `/opt/cosec-gateway-server/plugins`
（兼容只读根文件系统）：

```yaml
initContainers:
  - name: install-plugins
    image: registry.example.com/platform/gateway-plugins:1.0.0
    command: ["sh", "-c", "cp /plugins/*.jar /target/"]
    volumeMounts:
      - name: plugins
        mountPath: /target
containers:
  - name: gateway
    image: ghcr.io/ahoo-wang/cosec-gateway:<version>
    volumeMounts:
      - name: plugins
        mountPath: /opt/cosec-gateway-server/plugins
        readOnly: true
volumes:
  - name: plugins
    emptyDir: {}
```

> [!CAUTION]
> **Kubernetes 服务发现插件的最小权限 RBAC。** 挂载 Kubernetes 服务发现插件（例如 Spring Cloud Kubernetes Discovery）以
> 解析 `lb://` 路由时，**严禁**向面向公网的网关 `ServiceAccount` 授予 `pods`、`secrets` 或 `configmaps` 的 `get`、`list`、
> `watch` 权限：边缘 Pod 失陷将暴露集群环境变量与完整拓扑。只读 `Role` / `ClusterRole` 必须严格收口到
> `discovery.k8s.io/endpointslices` 与 `services`（`get`、`list`、`watch`）。

- **生产调优。** 镜像在 JDK 25 上启用分代 ZGC（`-XX:+UseZGC`）并使用 Netty 原生 Linux 传输（`netty-all`），请协同配置
  堆与直接内存（[内存](#memory)）。若网关直接终止 TLS，可引入 `netty-tcnative-boringssl-static` 借助原生 OpenSSL/BoringSSL
  卸载开销。自定义 `GatewayFilter`、`ReactorServiceInstanceLoadBalancer`、`AttributeProvider` 与 `REQUIRED` 监听器应保持
  非阻塞与本地化（[每个扩展都遵守的规则](../architecture/extending.md#rules-every-extension-follows)），仅在需要跨实例计数
  的路由启用分布式 Redis 限流，让热路径授权留在本地快照内存中完成。

## 网关授权范围 {#what-the-gateway-authorizes}

CoSec 作为 Spring Cloud Gateway 全局过滤器运行于 `http` 命名空间下的所有被路由请求（不加载路由映射；路由配置在
`spring.cloud.gateway.server.webflux.routes` 下）。网关自身 actuator 端点不经 CoSec 授权，且应用端口暴露 `health` 以外
actuator 端点时拒绝启动（[网关上的 actuator](../integration/web.md#actuator-on-a-gateway)）。

对被放行的路由请求，网关向后端转发：

- **`CoSec-Identity`**：对已认证主体且发往符合条件的路由（`lb://`、`lb:http://`、`lb:https://`、`lb:ws://`、`lb:wss://` 或路由
  元数据 `cosec-identity: true`），网关会先于所有过滤器剥离客户端伪造的 `CoSec-Identity`，转发前再次清理并写入已验证
  身份（[转发身份](../integration/web.md#forwarding-the-identity)）。可通过 `cosec.gateway.identity.enabled=false` 关闭。
- **不转发客户端凭证**（`Authorization` 头、API key 头、`authorization` 查询参数与 cookie），除非在接收身份的路由上开启
  `cosec.gateway.identity.forward-authorization=true`；其他 cookie 原样透传。
- **`CoSec-Request-Id`**：网关生成的请求 id。

永不过期的凭证（无 `expires-at` 的 API key）不会被转发：在接收身份的路由上返回 `500`，并记录
`Request [<requestId>]: the identity cannot be forwarded.`

## 网关后面的服务 {#services-behind-the-gateway}

下游服务既可自行决策（默认 `cosec.pipeline.mode=enforce`），也可设为 `cosec.pipeline.mode=gateway` 信任网关决策，仅从
`CoSec-Identity` 读取调用方，无需密钥、文档、Redis、路由映射或决策监听器
（[网关后面的服务](../integration/web.md#services-behind-the-gateway)；参考
[`k8s/examples/gateway-mode-service-networkpolicy.yaml`](https://github.com/Ahoo-Wang/CoSec/blob/main/k8s/examples/gateway-mode-service-networkpolicy.yaml)）。

运行控制面的 `enforce` 宿主（独立宿主或内嵌于 IAM 服务）使用
[`cosec.pipeline.caller=forwarded-identity`](./configuration.md#pipeline)：装配快照与控制面，不校验凭证而信任
`CoSec-Identity`，跳过 Web 适配器的 `http:` 决策，依赖网关做 HTTP 授权、由控制面策略决策每个控制操作。

```mermaid
flowchart LR
    C([客户端]) -->|令牌或 API key| G[cosec-gateway-server<br>用文档做决策]
    G -->|CoSec-Identity| S1[服务<br>mode=gateway]
    G -->|CoSec-Identity| S2[服务<br>mode=gateway]
    G --- R[(Redis)]
```

**网络边界要求。** `gateway` 模式（或 `caller=forwarded-identity`）服务无条件信任收到的 `CoSec-Identity`，必须在网络层
（`NetworkPolicy`、专有网络或双向 TLS）确保只有网关（或显式授权的可信调用方）能访问它，并显式声明该边界——该配置无默认
值，设为 `true` 以外任何值都会启动失败（[故障排查](./troubleshooting.md#startup-fails-because-the-network-boundary-is-not-stated)）：

```yaml
cosec:
  pipeline:
    mode: gateway
    identity:
      only-gateway-can-reach: true   # 或 COSEC_PIPELINE_IDENTITY_ONLYGATEWAYCANREACH=true
```

该声明不执行签名；维护网络边界属实是运维方的责任（为请求头签名计划在后续 8.x 版本中提供；见
[信任边界](../guide/security-model.md#trust-boundaries)）。

**禁止在网关后启用 hidden-method 过滤器。** 网关会在所有转发请求上剥离 `X-HTTP-Method-Override`、`X-HTTP-Method` 和
`X-Method-Override`（不区分大小写与分隔符，如 `X_HTTP_Method_Override`），但无法移除表单请求体中的 `_method`。若
`gateway` 模式（或 `caller=forwarded-identity`）服务开启了 `spring.mvc.hiddenmethod.filter.enabled`、
`spring.webflux.hiddenmethod.filter.enabled`，或注册了 `HiddenHttpMethodFilter` Bean / `FilterRegistrationBean`，启动
将直接失败。非 CoSec 后端（如 Rails、Laravel）须自行关闭请求体/查询参数方法覆写，防止绕过 `http:DELETE` 的 `DENY`。

此外，`cosec.pipeline.mode` 取值无效，或在 Spring Cloud Gateway 宿主上设为 `gateway` 时同样启动失败。

## 第一个请求之前 {#before-the-first-request}

在每个环境承接流量前，请确认：

1. **Redis 满足持久化与驱逐要求。** 配置 `maxmemory-policy noeviction`、持久化、高可用故障转移和备份
   （[Redis 要求](./storage.md#redis-requirements)）。若托管 Redis 禁用 `INFO`，需同时配置
   `COSEC_AUTHORIZATION_SNAPSHOT_EVICTIONCHECK=warn` 与 `cocache.redis.assume-maxmemory-policy=noeviction`。
2. **初始化文档与首位管理员。** 在相同 Redis 与 `cosec.key-prefix` 下运行 `cosec-migrate publish` 和
   `cosec-migrate bootstrap`（[最初的文档](./storage.md#the-first-documents)）。
3. **按实例设置实例 id（若启用按 Pod Redis ACL）。** 为每个 Pod 设置 `COSEC_AUTHORIZATION_SHADOW_INSTANCEID`
   （[键写入权限](./storage.md#who-may-write-which-keys)）。
4. **全集群注册一致的 `AttributeProvider`。** 所有网关、数据面服务与控制面宿主必须声明相同的 `AttributeProvider` 与
   `ext.*` 类型，否则控制面接受的变更可能在缺少提供者的实例上编译失败（影子窗口报 `CANDIDATE_ERROR`，或跳过影子直接发布
   后返回 `503`）。

## 就绪 {#readiness}

实例仅在装入平台文档以及 [`prewarm-apps` 和 `prewarm-tenants`](./configuration.md#snapshot) 指定的全部文档（宿主声明的
应用也会通过 `prewarm-host-apps` 预热）后才转为就绪（`ACCEPTING_TRAFFIC`）。建议预热首请求不能等待、或编译耗时接近
[冷加载超时](./configuration.md#computed-not-configured)（2 秒，占 5 秒管道超时的 40%）的应用与租户；不要列出全部租户，
任何预热失败的文档都会导致 Pod 持续未就绪（[故障排查](./troubleshooting.md#instance-is-not-ready)）。

- **按宿主类型选择探针。** `cosec-gateway-server` 在 8080 端口探测 `/livez` 和 `/readyz`。WebMvc 应用在管理端口做存活
  探测；自行决策的 WebFlux 应用在应用端口使用 `tcpSocket` 存活探针（发布平台文档前 HTTP 探针会返回 `503`）；`gateway` 或
  `forwarded-identity` 模式的 WebFlux 宿主可在管理端口使用 HTTP 探针
  （[应用上的 actuator](../integration/web.md#actuator-on-an-application)）。
- **健康指示器。** `cosecSnapshot` 在必需文档全部装入后报告 `UP`（附 `platform`、`prewarmed`、`missing` 及编译失败时的
  `invalid`/`invalidFirst`）。如需在就绪端点查看详情，可将其加入 readiness 分组：

```yaml
management:
  endpoint:
    health:
      group:
        readiness:
          include: readinessState,cosecSnapshot
```

请勿将 `cosecSnapshotEviction` 放入就绪探针（它属于监控告警，放入就绪会导致 Redis 策略变更时所有实例同时摘流）。负载
均衡器切勿探测聚合的 `/actuator/health`（会受 `cosecSnapshot` 和 `cosecSnapshotEviction` 影响变为 `DOWN`），应探测
readiness 分组或排除 `cosecSnapshotEviction`（[可观测性](./observability.md)）。

## 关闭 {#shutdown}

关闭时，决策监听器停止接收新事件，在最多 `spring.lifecycle.timeout-per-shutdown-phase` 的 1/6（默认 5 秒）内排空
`BEST_EFFORT` 监听器队列（审计日志、Kafka、指标），超时丢弃剩余事件；随后 Kafka 审计监听器再获得同样时长刷新在途发送。
请设置足够长的 `terminationGracePeriodSeconds` 以覆盖 `preStop`、Spring 优雅关闭与两倍排空时长。

## 控制面宿主 {#the-control-plane-host}

可将控制面作为独立容器镜像运行（`ahoowang/cosec-control`、`ghcr.io/ahoo-wang/cosec-control`、
`registry.cn-shanghai.aliyuncs.com/ahoo/cosec-control`），由
[`platform/control-server/Dockerfile`](https://github.com/Ahoo-Wang/CoSec/blob/main/platform/control-server/Dockerfile)
构建，沿用与网关镜像相同的标签规则、多架构支持、JDK 25 与 [AOT 缓存](#aot-cache)（也可内嵌到 IAM 服务中；见
[部署拓扑](./topologies.md#the-control-plane)）。

- **内置模块与默认值。** 包含 starter、`cosec-control`、`cosec-cocache`、WebFlux、Kafka 审计（默认关）、ip2region
  （默认关——若网关开启，此处也须设置 `COSEC_IP2REGION_ENABLED=true`）、追踪及 8081 端口 Prometheus 指标
  （[`application.yaml`](https://github.com/Ahoo-Wang/CoSec/blob/main/platform/control-server/src/main/resources/application.yaml)）。
  运行于 `cosec.pipeline.mode=enforce` 与 `cosec.pipeline.caller=forwarded-identity`，不校验也不签发令牌（无需
  `COSEC_JWT_SECRET`）。可将自定义覆盖挂载到 `/opt/cosec-control-server/config/application.yaml`。
- **拒绝启动的配置。** 若设置 `cosec.enabled=false`、`cosec.control.enabled=false`、`cosec.control.http.enabled=false`、
  `cosec.pipeline.mode=gateway`、`cosec.pipeline.caller=credential`，或将 `cosec.jwt.enabled`、`cosec.api-key.enabled`、
  `cosec.authentication.login.enabled` 设为 `true`，宿主均会拒绝启动（需要同时提供登录或令牌校验请使用自建应用）。
- **必需的边界声明。** 默认启用服务端口（8082）时，须在网络策略到位后设置
  `COSEC_PIPELINE_IDENTITY_ONLYTRUSTEDCALLERSCANREACH=true`（启用服务端口时不允许使用 `only-gateway-can-reach`；同样
  拒绝 hidden-method 过滤器）。

本机回环试用示例（仅因绑定 `127.0.0.1` 才满足边界前提）：

```bash
docker run -d -p 127.0.0.1:8080:8080 \
  -e SPRING_DATA_REDIS_URL=redis://redis:6379 \
  -e COSEC_PIPELINE_IDENTITY_ONLYTRUSTEDCALLERSCANREACH=true \
  ahoowang/cosec-control:<version>
```

### 端口与访问控制 {#control-plane-ports}

| 端口 | 用途 | 允许访问的来源 |
|---|---|---|
| **8080** | 运维人员 API（`/cosec/control/**`，`cosec.control.http.base-path`，完整[控制 API](../policies/testing.md#the-control-plane)） | 仅网关 Pod |
| **8082** | 服务 API（`cosec.control.http.service-port`）：供业务服务直接调用的窄接口（拥有 `doc/tenant` 或 `doc/app` 的 `cosec:read` 时可调 `GET /documents?kind=`，以及租户/应用文档变更流程；见[从代码修改策略](../integration/checks.md#changing-policies-from-your-code)）；其他路由均返回 `404` | 仅显式点名的业务服务 Pod |
| **8081** | 管理端口（`/actuator/health/liveness`、`/readiness`、`/prometheus`）；放行无身份头的探针，拒绝畸形 `CoSec-Identity`，控制 API 返回 `404` | 仅监控系统 |

端口分流基于实际 TCP 连接端口（忽略 `X-Forwarded-Port`/`X-Forwarded-Host`），8082 共享主服务器的 TLS/mTLS 配置。切勿
对外暴露 8081。

- **控制面边缘不做 `http:` 决策。** 8080 与 8082 均不执行 `http:` 策略或边缘限流（运维请求已在网关完成 `http:` 决策与限流；
  8082 依赖网络准入与调用方自身约束）。但每项控制操作仍按声明主体由策略决策。
- **服务端口的信任边界。** 获准访问 8082 的服务可以声明任意主体并独立发布该主体声明角色所拥有的权限（或凭
  `cosec:manage-roles` 投影角色）；超出授出分析证明范围的任何变更仍须在网关后的 8080 端口经人工审批（在 8080 就绪的变更
  若经 8082 发布也会重新分析）。只向可托付对应角色的服务开放 8082。
- **网关路由与服务客户端。** 为网关指向 8080 的路由配置 `cosec-app-id: cosec-control`，拒绝其他应用的身份：

```yaml
spring:
  cloud:
    gateway:
      server:
        webflux:
          routes:
            - id: control
              uri: lb://cosec-control
              predicates:
                - Path=/cosec/control/**
              metadata:
                cosec-app-id: cosec-control   # 与 cosec.control.app-id 一致
```

业务服务通过 `HttpControlService`（`cosec-control-http`，配置 `cosec.control.service-url`）调用 8082，自动写入
`CoSec-Identity`（缺少身份返回 `401`，忽略 Bearer 令牌）。以终端用户身份转述调用（`ControlCaller.of`）时，用户的全部
令牌属性、所有空间角色及附加策略 id 都会随请求转发，保证 `DENY` 规则与进程内判定一致——受 6 KB 请求头上限约束（单字符串
上限 1,024 字符），超限时在发送前直接失败，绝不静默丢弃属性或成员关系。`ControlCaller.service` 不携带属性。

由于能触达控制面的工作负载可声明任意主体（包括平台管理员并自审变更），[`k8s/control/`](#kubernetes) 中的三条按端口
`NetworkPolicy` 是核心安全控制手段（[控制面信任什么](./topologies.md#what-the-control-plane-trusts)）。

### 存储、就绪与副本 {#control-plane-store}

- **独立 Redis 账户。** 为控制面宿主分配专属读写用户（覆盖 `<s>:` 以及自身的 `<s>:shadow:status:<instance>`、
  `<s>:shadow:resident:<instance>`、`<s>:shadow:instances:*`），网关保持快照与候选只读（[键写入权限](./storage.md#who-may-write-which-keys)）。
- **不参与影子窗口。** 镜像默认 `cosec.authorization.shadow.enabled: false`：副本上报 `shadows: false`（仍计入
  `propagation`），不会阻塞影子窗口。
- **就绪状态。** 平台文档装入且 `cosecControlStoreFormat` 为 `UP` 时就绪（镜像已将 `cosecControlStoreFormat` 加入
  readiness 分组；若存在未迁移的旧控制列表，Pod 会保持未就绪直到运行 `cosec-migrate repair-references`；见
  [快照健康](./observability.md#snapshot-health)）。存活探针与 Docker `HEALTHCHECK` 均探测 8081 的
  `/actuator/health/liveness`。
- **副本与升级。** 常规运维负载单副本即足够；支持双副本（维护任务靠 Redis 租约互斥、变更靠 CAS 推进，并已由
  [系统测试](#the-system-test)覆盖），建议配合 `PodDisruptionBudget` 保障节点排空不断流。Kubernetes 清单默认采用
  `strategy: Recreate`，以便存储格式维护时先停旧实例再启新实例。
- **内存。** 控制面将文档占用的 1/4 堆均分为三份：自身管道快照源、控制面快照源，以及 `simulate`/`explain`/`analyze` 与
  锁死检查共用的编译缓存（2 GiB 堆每个源约容纳 4,800 个典型租户）。镜像默认 `-Xms512M -Xmx2048M`（其余 ZGC、metaspace
  与直接内存参数与网关一致）；`k8s/control/` 开发环境为 768 MiB 堆 / `1536Mi` 限额，生产 overlay 为 2 GiB 堆 / `3200Mi`
  限额（[内存](#memory)）。

## Kubernetes {#kubernetes}

[`k8s/`](https://github.com/Ahoo-Wang/CoSec/tree/main/k8s) 提供 [Kustomize](https://kustomize.io/) 的 base 与 overlay。
部署时请始终使用 overlay，不要直接应用 base。

| 目录 | 角色 | 内容 |
|---|---|---|
| `base/` | 网关 base | Deployment（768Mi、256 MiB 堆）、Service（80 → 8080，不暴露 8081）、带内容哈希的 `application.yaml` ConfigMap（替换其中的演示 CORS/发现/路由）、固定版本的 `ghcr.io/ahoo-wang/cosec-gateway` 标签 |
| `control/` | 控制面 base | Deployment（`strategy: Recreate`、1 副本、探针在 8081）、Service `cosec-control`（80 → 8080）与 `cosec-control-service`（80 → 8082）、ConfigMap、**三条按端口 NetworkPolicy**、无头 Service `cosec-control-pods` 及 Job `cosec-control-boundary-check`。刻意不设置 `COSEC_PIPELINE_IDENTITY_ONLYTRUSTEDCALLERSCANREACH=true`，由实际部署的 overlay 配合边界检查一并声明 |
| `overlays/dev/` | 个人集群试用（**共享集群不安全**） | 命名空间 `cosec-dev`，网关 + 控制面宿主（1536Mi、768 MiB 堆）+ 无密码 Redis 7.4（`noeviction`、`emptyDir`——删除 Pod 即清空数据）。若集群 CNI 不强制执行 `NetworkPolicy`，该 overlay 的边界声明不成立（`cosec-control-boundary-check` 会检出失败） |
| `overlays/production/` | 生产模板 | 命名空间 `cosec`，外部 Redis ConfigMap（`cosec-gateway-redis`、`cosec-control-redis`）与 Secret（`cosec-redis-secret`、`cosec-control-redis-credentials`）、网关 HPA（2–10 副本，目标 1 CPU 的 70%）、网关与控制面 PDB、网关 NetworkPolicy（8080 全开放、8081 仅允许 `monitoring`）、单 Pod 3200Mi / 2 GiB 堆、跨节点分布与控制面边界补丁 |

### 部署 {#deploying}

1. **创建命名空间与密钥**（仓库不含任何密钥）：

   ```bash
   kubectl create namespace cosec-dev
   kubectl -n cosec-dev create secret generic cosec-jwt-secret --from-literal=secret="$(openssl rand -base64 48)"
   ```

   `production`（命名空间 `cosec`）还需创建 `cosec-redis-secret`（`password`，可选 `username`）与
   `cosec-control-redis-credentials`（`username`、`password`）。
2. **生产环境：配置 Redis 与路由。** 在 `cosec-gateway-redis` 和 `cosec-control-redis` 中填入 Redis 地址（Redis Cluster
   使用 `SPRING_DATA_REDIS_CLUSTER_NODES`），并在自有 overlay 中替换 `cosec-gateway-config`（`behavior: replace`）与镜像标签。
3. **应用 overlay**（先删除 `cosec-control-boundary-check`，确保不可变 Job 模板更新并重新执行）：

   ```bash
   kubectl -n cosec-dev delete job cosec-control-boundary-check --ignore-not-found
   kubectl apply -k k8s/overlays/dev
   ```

   若网关先于 Redis 就绪，首次部署出现 1 次重启属正常失败即拒绝行为
   （[故障排查](./troubleshooting.md#a-gateway-restarts-once-right-after-it-is-deployed)）。
4. **发布平台文档。** 平台文档发布前网关不加入 Service（`kubectl rollout status` 保持等待）。在 `dev` 中转发
   `svc/redis 6379` 并执行 `cosec-migrate publish --to-redis redis://localhost:6379 --in <dir>`
   （[最初的文档](./storage.md#the-first-documents)）。
5. **验证请求**：通过 `kubectl -n cosec-dev port-forward svc/cosec-gateway 8080:80` 访问。
6. **生产环境：每次应用后校验控制面网络边界**：

   ```bash
   kubectl -n cosec delete job cosec-control-boundary-check --ignore-not-found
   kubectl apply -k k8s/overlays/production
   kubectl -n cosec wait --for=condition=complete job/cosec-control-boundary-check --timeout=900s
   ```

   若 Job 失败，`kubectl logs job/cosec-control-boundary-check` 会输出可连端口——请在 CNI 强制执行 `NetworkPolicy` 前从
   overlay 中移除边界声明（停掉控制面宿主）。若 10 分钟内未监听或 CNI 拒绝而非丢包导致无法判定，请手工复核。

### 清单配置说明 {#what-the-manifests-set}

- **关闭 Service 环境变量注入**（`enableServiceLinks: false`），避免注入 `COSEC_GATEWAY_SERVICE_HOST` 或
  `COSEC_GATEWAY_PORT_80_TCP_ADDR`（[未知配置项检查](./configuration.md#unknown-properties)本就会跳过它们；服务发现使用 DNS）。
- **符合 `restricted` Pod 安全标准。** 以 `appuser`（uid/gid `999`）运行，只读根文件系统、`allowPrivilegeEscalation: false`、
  丢弃全部 capability、`RuntimeDefault` seccomp、不挂载 ServiceAccount 令牌。仅写入 `logs/`、`data/` 与 `/tmp` 三个
  `emptyDir` 卷（AOT 缓存只读）。
- **探针与 Actuator。** 网关在 8080 端口用 `/livez` 做启动/存活探针、`/readyz` 做就绪探针（不探测 `/actuator/health`）。
  8081 端口仅暴露 `health` 与 `prometheus`，关闭 `gateway` 端点（`management.endpoint.gateway.access: none`），并在生产
  环境仅对 `monitoring` 命名空间开放。
- **优雅关闭。** `preStop` 休眠 5 秒 + `terminationGracePeriodSeconds: 45`，覆盖 Spring 30 秒优雅关闭与监听器排空
  （[关闭](#shutdown)）。
- **控制面网络策略。** 三条按端口策略（`cosec-control-operators`、`cosec-control-services`、`cosec-control-management`）。
  **默认 `cosec-control-services` 指向不存在的命名空间与标签，不放行任何服务**——请为每个获准直连控制面的服务添加一个
  `from` 条目。清单未设置出站策略。
- **JVM 参数**：通过 `JAVA_OPTS` 传入 `JVM_MEMORY_OPTS`、`-XX:+ExitOnOutOfMemoryError` 与
  `-Djava.net.preferIPv4Stack=true`（见 [netty#16082](https://github.com/netty/netty/issues/16082)）。

### 内存 {#memory}

| 项 | `dev`（base） | `production` |
|---|---|---|
| 内存请求与限制 | `768Mi` | `3200Mi` |
| 堆（`-Xms` = `-Xmx`） | `256 MiB` | `2 GiB` |
| 直接内存（`-XX:MaxDirectMemorySize`） | 最多 `64 MiB` | 最多 `256 MiB` |
| 原生内存（AOT 类数据 ~105 MiB、JIT、metaspace、GC、线程） | 约 `220 MiB` | 约 `250 MiB` |
| 页缓存与峰值余量 | 约 `230 MiB` | 约 `650 MiB` |
| CPU 请求 / 限制 | `250m` / `1` | `1` / `2` |

- **ZGC 启动即提交整块堆内存**（以共享内存计入容器），限额不足会在数秒内 OOM。
- **显式 `-Xmx` 决定 CoSec 的推导预算。** CoSec 根据 `Runtime.maxMemory()`（启动日志打印 `heap <n> MiB (Runtime.maxMemory())`）
  分配缓存与队列份额。请始终通过 `JVM_MEMORY_OPTS` 显式设置 `-Xms`/`-Xmx`（覆盖 `-XX:MaxRAMPercentage` 及启动脚本默认的
  `-Xms2048M -Xmx2048M -XX:MaxMetaspaceSize=256M -XX:MaxDirectMemorySize=512M`；`JAVA_TOOL_OPTIONS` 先生效因而无法覆盖）。
  容器限额按 `堆 + 直接内存 + 约 250 MiB + 25% 余量` 计算，并与 `JVM_MEMORY_OPTS` 同步调整。
- **直接内存与 CPU。** 直接内存为上限，随 Netty 缓冲流量动态分配；可通过 `jvm_buffer_memory_used_bytes{id="direct"}` 或
  `jcmd <pid> VM.native_memory` 观察。JVM 按 CPU 限制设置 GC、JIT 和 Netty 线程池，HPA 按 CPU 请求扩缩容。
- **文档容量。** 已编译文档占用 1/4 堆（其中 1/16 用于每条 512 字节的无文档 id：2 GiB 堆容纳 65,280 个租户 id 与 256 个
  应用 id）。常驻文档在每轮重新确认及驱逐前按动态重量计算上限（通过 `cosec.snapshot.bound` 与 `cosec.snapshot.installed`
  观测）。**2 GiB 堆约可常驻 14,500 个典型租户文档**（估算 34.6 KB、实占 29.5 KB）；如需 ~18,200 个请配置 2.5 GiB 堆
  （`-Xmx2560m`）。可在 Full GC 后用 `jvm_memory_used_bytes{area="heap"}` 或 `jcmd <pid> GC.heap_info` 实测自有文档
  （[Pod 内存耗尽](./troubleshooting.md#a-pod-runs-out-of-memory)）。

在容器镜像上实测（`linux/arm64`、只读根文件系统、约 45,000 次请求）：容器稳定占用 471 MiB（`dev`）和 1,277 MiB
（`production`），无 OOM。

## 为 SaaS 网关定容量 {#sizing-a-saas-gateway}

当网关为多租户平台统一决策、下游服务以 `gateway` 模式运行时，只有网关副本持有文档并向 Redis 重新确认。以下数据基于
10,000 和 50,000 个租户、12 个应用（每个 12 个系统角色、100 项权限目录）以及含 5 个自定义角色（各 20 项权限）和 20 条
角色绑定的租户文档实测得出。

### 单个副本持有的内存 {#what-a-replica-holds}

| 条目 | 堆内存占用 |
|---|---|
| 典型租户文档（3.5 KB JSON） | 约 30 KB |
| 无租户文档的租户 | 约 470 字节 |
| 典型应用文档（14 KB JSON） | 约 235 KB（12 个约 2.8 MB） |
| 已驱逐文档的墓碑记录（保留末次修订号以检测回退） | 约 130 字节 |
| 令牌“未吊销”缓存条目（保留 30 秒） | 约 290 字节 |
| 主体“未吊销”缓存条目（保留 30 秒） | 约 230 字节 |

2 GiB 堆的文档份额（512 MiB）可容纳约 14,500 份典型租户文档 + 65,280 个无文档租户（满载约 510 MB），两张吊销表共享堆的
1/8（各 516,222 条，满载约 260 MB），合计存活数据约 780 MB。堆按 `2 × 存活数据 + 256 MiB` 规划以给 ZGC 留出回收空间，
容器限额按[内存](#memory)公式推导。已被驱逐的租户再次请求时会重读 Redis（有文档时另需约 55 µs 编译 CPU）：在 50,000 个均
有文档的租户间均匀分布请求时，上限 16,384 会使约 670/1,000 次请求访问 Redis。

### 单轮重新确认耗时 {#how-long-a-revalidation-pass-takes}

每轮并发确认 16 个条目（约 `条目数 × 单次条件读耗时 ÷ 16`：81,920 条在 0.3 ms 时约 1.5 秒，1 ms 时约 5.1 秒）。按每次
条件读消耗 Redis 7–13 µs 计算（[重新确认对 Redis 的开销](./storage.md#what-revalidation-costs-redis)）：

| 每副本条目数 | `revalidate-interval` | 5 副本 | 10 副本 | 20 副本 | 50 副本 |
|---|---|---|---|---|---|
| 10,000 | 10 s | 5,000 次/秒（占 Redis 4–7%） | 10,000/s（7–13%） | 20,000/s（14–26%） | 50,000/s（35–65%） |
| 50,000 | 10 s | 25,000/s（18–33%） | 50,000/s（35–65%） | 100,000/s（70–130%） | 250,000/s（175–325%） |
| 50,000 | 30 s | 8,300/s（6–11%） | 16,700/s（12–22%） | 33,000/s（23–43%） | 83,000/s（58–108%） |

当 `副本数 × 条目数 ÷ 间隔 × 10 µs` 接近单个 Redis 主节点的 50% 时调大 `revalidate-interval`（Redis Cluster 按主节点数
分摊）。

### 参考配置 {#settings-to-copy}

| 租户数 | 含租户文档比例 | 30 秒活跃令牌数 | 推导容量（文档 + 无文档 id） | `revalidate-interval` | 存活条目 + 吊销副本 | `-Xms` = `-Xmx` | 内存限制 |
|---|---|---|---|---|---|---|---|
| 10,000 | 10% | ≤ 150,000 | 10,924 + 48,960 | `10s` | 34 + 80 MB | `1536m` | `2560Mi` |
| 10,000 | 100% | ≤ 150,000 | 10,924 + 48,960 | `10s` | 300 + 80 MB | `1536m` | `2560Mi` |
| 50,000 | 10% | ≤ 500,000 | 10,924 + 48,960 | `10s` | 170 + 200 MB（每表 387,166 条吊销缓存） | `1536m` | `2560Mi` |
| 50,000 | 100% | ≤ 500,000 | 58,264 + 261,120 | `30s` | 1.49 GB + 260 MB | `8g` | `11Gi` |

50,000 租户（100% 含租户文档）配置示例：

```yaml
cosec:
  authorization:
    snapshot:
      revalidate-interval: 30s
```

同时将 `JVM_MEMORY_OPTS` 设为 `-Xms8g -Xmx8g -XX:MaxDirectMemorySize=256m -XX:MaxMetaspaceSize=256m`，内存请求与限制设为
`11Gi`（4 GiB 堆约容纳 29,100 份此类文档，约 417/1,000 次请求需重读 Redis）。

### 新副本冷启动开销 {#what-a-new-replica-costs}

新启动的副本在就绪前已预热平台文档、路由指定应用（`prewarm-host-apps`）及 `prewarm-apps`/`prewarm-tenants`，对其余
租户则处于冷态。每个冷租户首请求需要一次 Redis 读取与编译（Redis 0.3 ms RTT 时共约 0.6 ms，上限 2 秒冷加载超时）。可将
最繁忙租户加入 `prewarm-tenants`。

冷启动突发期间，被已满编译队列（默认 64）拒绝的文档会每隔数毫秒重试，直至 2 秒冷加载超时才返回 `503`。在 4 核共享 vCPU
上实测（`ColdBurstBenchmark`，每份租户文档含 30 条策略和 60 条绑定）：

| 并发冷租户数 | 全部完成耗时（零拒绝） |
|---|---|
| 100 | 13 ms |
| 500 | 67 ms |
| 2,000 | 620 ms |

吞吐瓶颈在于编译线程池（每 2 核 1 线程，最多 4 线程；4 vCPU 上约 3,000–3,500 份/秒），而非队列深度：

| 编译队列容量 | 满队列内存 | 2,000 并发 | 10,000 并发（截止时间前完成 / 超时拒绝） |
|---|---|---|---|
| 64（默认） | 约 0.9 MB | 571 ms（全部完成） | 5,517 / 4,483 |
| 1,024 | 约 15 MB | 525 ms（全部完成） | 5,499 / 4,501 |
| 16,384 | 约 240 MB | 487 ms（全部完成） | 8,361 / 1,639 |

### 网关上的成员关系 {#memberships-at-the-gateway}

默认镜像不含 `MembershipProvider`，角色来自访问令牌的 `roles` 声明（默认空间为 `roleId`，其他空间为 `roleId@space`；见
[角色与空间](../integration/authentication.md#roles-and-spaces)）。令牌中的角色 id 不带应用前缀，请按应用命名角色（如
`wms.clerk`）。

| 持有角色数 | 角色 id 形式 | `roles` 声明大小 | 完整访问令牌（HS256） |
|---|---|---|---|
| 12 个应用各 1 个（默认空间） | 短 id（`app07.role03`） | 181 B | 572 B |
| 12 个应用 × 5 个空间（60 个） | 短 id（`app07.role03@space-0001`） | 1.6 KB | 2.4 KB |
| 12 个应用 × 5 个空间（60 个） | 两侧各约 25 字符 | 3.3 KB | 4.7 KB |

需注意请求头预算：Reactor Netty 默认限制总请求头为 `server.max-http-request-header-size`（8 KB，约 100 个长
`role@space` 条目）；网关转发的 `CoSec-Identity` 携带全部角色与附加策略 id，上限为 `cosec.gateway.identity.max-size`
（6 KB，超出时返回 `500`，绝不截断转发）；下游服务默认接受 8 KB（`cosec.pipeline.identity.max-size`），并据此推导
16 KB 服务端请求头上限（除非显式覆盖）。

单次请求开销与租户成员总数无关。若 30 秒内活跃的不同令牌数超过吊销缓存份额（2 GiB 堆每表 516,222 条），
`RevokedTokenCache` / `RevokedSubjectCache` 的 `cocache.misses`（`cocache_misses_total`）将升高，请相应增加堆内存。
被移除角色的生效时效（经 `MembershipRefresh`、`from-token` 或立即调用 `TokenRevoker.revokeSubject`）见
[被移除的角色还能用多久](../integration/authentication.md#how-long-a-removed-role-lives)与
[吊销一个主体的所有令牌](../integration/authentication.md#revoking-every-token-of-a-principal)。

## CI 镜像验证 {#how-ci-checks-the-image}

镜像推送后，[`docker-deploy.yml`](https://github.com/Ahoo-Wang/CoSec/blob/main/.github/workflows/docker-deploy.yml) 的
`aot-smoke` 作业针对 Redis 7 运行
[`aot-smoke.sh`](https://github.com/Ahoo-Wang/CoSec/blob/main/platform/gateway-server/aot-smoke.sh)：用
`cosec-migrate publish` 发布平台文档、以 `-XX:AOTMode=on` 启动网关、添加 `/smoke/**` 路由，校验 `/livez`（`200`）、匿名
请求（`401` `problem+json`）、有效 HS256 令牌（`200`）与命中 `DENY`（`403` `problem+json`），并确认 Docker `HEALTHCHECK`
报告健康。

## 系统测试 {#the-system-test}

[`system-test.yml`](https://github.com/Ahoo-Wang/CoSec/blob/main/.github/workflows/system-test.yml) 在 Docker Compose 上
端到端验证完整多进程部署（`main` 每晚运行、相关 PR 触发及按需手动触发，耗时约 5 分钟）：

```bash
gh workflow run system-test.yml --ref main -f ref=<commit>
```

传入 `-f image=ghcr.io/ahoo-wang/cosec-gateway:<tag>` 可测试已发布网关镜像（控制面镜像始终从 `ref` 构建）。产物
`system-test-<leg>-<run id>-<attempt>`（以及 `system-test-kind-<run id>-<attempt>`）包含容器日志、JUnit 报告及完整请求/响应记录。

测试套件针对 `noeviction` Redis 运行两套完整栈——双副本 `cosec-control-server` 位于双网关之后 + 第三台吊销失败即拒绝网关 +
gateway 模式后端 + IAM + 自决策 Spring MVC 服务，以及第二套内嵌控制面的 IAM 栈——通过真实网络验证：

- 冷启动（发布前 `503`/未就绪，`publish` + `bootstrap` 后就绪）、身份转发与剥离、
  [`contract/`](https://github.com/Ahoo-Wang/CoSec/tree/main/contract) 中的 problem 类型与路径边界。
- 单网关多应用路由、租户隔离、拒绝优先、热更新与宿主应用预热。
- 完整控制面流程（拒绝非法变更、跨双控制面副本的实时影子窗口与副本停机容错、审批、发布、回滚、自助租户开通、服务端口隔离与
  Kafka 审计、内嵌 SDK 调用）。
- 令牌/主体吊销、刷新轮换与重用、时钟超前、跨网关 Redis 限流、API key、Redis 故障与恢复、流量下副本重启、
  `@ahoo-wang/cosec-fetcher` 与决策指标。
- 第二个 [kind](https://kind.sigs.k8s.io/) 作业验证 [`k8s/`](https://github.com/Ahoo-Wang/CoSec/tree/main/k8s) 的 dev
  overlay、探针、管理端口 Prometheus 抓取、示例 `NetworkPolicy`，以及 `cosec-control-boundary-check` 的通过与失败双向校验。

该套件不测性能（[JMH](../architecture/overview.md#measuring)）、跨版本混跑、Redis Cluster、TLS 或按实例 ACL。其缩短超时
配置 [`profile/shortened-bounds.yaml`](https://github.com/Ahoo-Wang/CoSec/blob/main/test/system-test/profile/shortened-bounds.yaml)
仅限 CI 测试使用，切勿复制到生产环境。

## AOT 缓存 {#aot-cache}

两个应用镜像均内置 JDK 25 AOT 缓存（[JEP 483](https://openjdk.org/jeps/483)、[JEP 514](https://openjdk.org/jeps/514)、
[JEP 515](https://openjdk.org/jeps/515)）：将启动期加载的类预先链接并记录训练期方法 profile，JVM 启动时直接映射文件，无需
修改代码，也不涉及 Spring AOT。

**当前不支持 Spring AOT 与 GraalVM 原生镜像。** CoSec 构建不执行 `processAot` 也未测试原生镜像，计划在后续 8.x 版本提供
支持。请使用本节的 JDK AOT 缓存加速启动；若强行尝试原生构建，因缺少完整配置元数据资源，将在
[未知配置项检查](./configuration.md#unknown-properties)处失败即拒绝。

### AOT 缓存的影响 {#what-it-changes}

- **加快启动与预热。** 到 `Started GatewayServerKt` 的耗时减少约 25%（[启动实测](#measured-startup)），方法 profile
  也能缩短 JIT 预热时间。
- **不改变峰值吞吐。** JIT 编译热点路径后，稳态吞吐与无缓存一致（[性能](../architecture/overview.md#performance)）。
- **内存与镜像体积。** 镜像增加约 104 MiB；启动后常驻内存（RSS）计入已映射的文件页（容器内多约 26 MiB，原生多约 66 MiB，
  不占堆内存）。

### 镜像如何使用 AOT 缓存 {#how-the-image-uses-it}

各镜像 `Dockerfile` 在最终阶段通过 [`platform/aot-train.sh`](https://github.com/Ahoo-Wang/CoSec/blob/main/platform/aot-train.sh)
针对最终 jar 与路径训练缓存（网关写入 `/opt/cosec-gateway-server/aot/cosec-gateway-server.aot`）：

1. **记录（`-XX:AOTMode=record`）。** 使用生产 JVM 参数、临时端口（支持多架构并行训练）及 `cocache.backend=memory`（无需
   Redis）启动，等待 `/actuator/health/liveness` 响应后发送本地 HTTP 与 actuator 请求以覆盖 Netty/WebFlux/actuator 类，
   再以 `SIGTERM` 退出。
2. **创建（`-XX:AOTMode=create`）。** 从记录的配置生成 `.aot` 缓存文件。
3. **验证（`-XX:AOTMode=on -Dspring.context.exit=onRefresh`）。** 确保运行时参数能够映射该缓存，否则构建失败。

仅在连接 Redis（Lettuce 路径）或真实策略决策时才加载的类不在缓存中，首次使用时按常规加载。镜像通过 `JDK_JAVA_OPTIONS`
（而非 `JAVA_OPTS`）传入 `-XX:AOTCache=…`，因此设置 `JAVA_OPTS` 不会丢掉缓存；在容器内运行 `java -version` 等工具命令
产生的 `[aot]` 提示无害，可忽略。

### 缓存失效与回退 {#when-the-cache-is-not-used}

在默认 `-XX:AOTMode=auto` 下，缓存不匹配（文件缺失或截断、jar 路径/大小/修改时间变化、JDK 构建不同或更换 GC 如
`-XX:+UseG1GC`）时，JVM 忽略缓存并正常启动，日志输出类似：

```text
[error][aot] An error has occurred while processing the AOT cache. Run with -Xlog:aot for details.
[error][aot] Unable to map shared spaces
```

**生产环境绝不要设置 `-XX:AOTMode=on`**（不匹配会直接终止启动）。在 `JAVA_OPTS` 中添加 `-Xlog:aot` 可确认命中情况；
设置 `-e JDK_JAVA_OPTIONS=` 可关闭缓存。

修改 `config/application.yaml` 或环境变量不会令缓存失效。空目录或不存在的 `plugins/` 保持 `CLASSPATH` 不变；挂载外部插件
jar 会改变 `CLASSPATH`，并在 `-XX:AOTMode=auto` 下平滑回退至常规启动（[外部插件](#external-plugins)）。

### 训练自定义缓存 {#training-your-own-cache}

jar、插件、JDK 或 GC 变更后需重新训练。在派生镜像的最终阶段以 `root` 身份运行 `aot-train.sh`，随后切回 `appuser`：

```dockerfile
FROM ahoowang/cosec-gateway
USER root
COPY application.yaml config/application.yaml
RUN aot-train.sh /opt/cosec-gateway-server /opt/cosec-gateway-server/aot/cosec-gateway-server.aot
USER appuser
```

自有 JDK 25 Spring Boot 应用使用生产类路径、工作目录和 JVM 参数分两步训练：

```bash
# 1. 记录：运行有代表性的负载，然后正常停止 JVM（SIGTERM 即可）。
java -XX:AOTMode=record -XX:AOTConfiguration=app.aotconf -cp "$CLASSPATH" com.example.App
# 2. 创建：不需要负载，会自行退出。
java -XX:AOTMode=create -XX:AOTConfiguration=app.aotconf -XX:AOTCache=app.aot -cp "$CLASSPATH" com.example.App
# 生产
java -XX:AOTCache=app.aot -cp "$CLASSPATH" com.example.App
```

- **就地训练**：缓存记录了类路径与每个 jar 的修改时间，须在最终阶段 jar 就位后训练。
- **采用两步而非一步**：训练以 `SIGTERM` 结束，两步法让创建阶段的退出码独立，不被 `143` 掩盖。
- **勿在训练中使用真实密钥**：使用一次性凭证，避免将密钥写入构建层或日志。
- **多平台构建**：缓存绑定 CPU 架构，QEMU 模拟较慢时可调大 `AOT_TRAIN_TIMEOUT`（默认 `300` 秒）。

### 启动实测 {#measured-startup}

在 Apple M4（10 核）上交替以全新 JVM 测量至 `Started GatewayServerKt` 的耗时及启动 1 秒后的 RSS（原始数据见
[`docs/perf/gateway-aot-cache`](https://github.com/Ahoo-Wang/CoSec/tree/main/docs/perf/gateway-aot-cache)）：

**容器内**（Dragonwell 25.0.4，`linux/arm64`，Redis 7 容器，各 15 次，高负载 4.4–6.7）：

| | 中位数 | 最快 | 四分位距 | RSS（中位数） |
|---|---|---|---|---|
| 无缓存 | 3.45 s | 2.46 s | 2.60 – 3.70 s | 524 MiB |
| 有缓存 | 2.53 s | 1.83 s | 2.37 – 2.77 s | 550 MiB |

**原生 macOS**（OpenJDK 25.0.5，`cocache.backend=memory`，各 7 次，负载 3.2–3.8）：

| | 中位数 | 范围 | RSS（中位数） |
|---|---|---|---|
| 无缓存 | 2.41 s | 2.40 – 2.45 s | 453 MiB |
| 有缓存 | 1.84 s | 1.80 – 1.88 s | 519 MiB |

两种环境下启动均快约 25%（容器内中位数快 27%、最快一次快 26%，原生快 24%），83% 的已加载类来自 AOT 缓存（15,884 个中的
13,127 个）。

**下一步：** 查看所有配置项及默认值，见[配置](./configuration.md)。
