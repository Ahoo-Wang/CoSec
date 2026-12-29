---
title: "可观测性"
description: "看清 CoSec 做出的每个决策以及文档的每次变更：决策监听器、审计事件、追踪、指标和日志。"
---

# 可观测性 {#observability}

面向需要掌握 CoSec 决策结果、原因及规则变更记录的运维与安全团队。本页介绍决策监听器、审计事件、追踪 span、指标、快照健康状况、控制面变更日志及各 logger 的输出。要查看某次决策检查过的每一条语句，请使用控制面的 `explain` 接口（[解释一个决策](../integration/checks.md)）。

## 决策监听器 {#decision-listeners}

经过管道的每个请求最终都会产生一个决策事件，无论结果是放行、拒绝、`429`、`400`、`503`、缺陷（`500`）还是调用方断开。决策监听器接收这些事件；审计日志、Kafka 审计、指标、追踪与影子评估均为监听器。监听器仅作观察，不能改变决策——唯一例外是失败的 `REQUIRED` 监听器会把放行变为 `503`。

| 投递方式 | 运行时机 | 失败后果 |
|---|---|---|
| `REQUIRED` | 在响应返回前与其他 `REQUIRED` 监听器并行运行，每个时限为 `cosec.pipeline.timeout` 的 20 %（默认 1 秒）且不超过剩余管道截止时间；看到的是当前已得出的结果。 | 放行变为 `503` `unavailable`，请求中止。其他结果保持原状态码；失败以 `ERROR` 记录并计数。 |
| `BEST_EFFORT`（默认） | 在结果确定后、请求路径之外异步运行。每个监听器拥有独立队列与消费者，队列配额为堆内存 1/64 的均分：普通事件按 1 KB/条计算，开启 `cosec.pipeline.trace-level` 时按 8 KB/条计算（[由计算得出，而非配置](./configuration.md#computed-not-configured)，例如 2 GiB 堆、四个监听器时每个 8,192 条，追踪时 1,024 条），慢监听器不会拖累其他监听器。看到的是最终结果。 | 不影响请求。队列满时直接丢弃并计数，不阻塞请求线程；报告器在请求线程之外最多每 10 秒以 `WARN` 记录一次 `Dropping decision events: the queue of listener [<name>] is full; <n> dropped since the last report.`。监听器抛异常时最多每 10 秒记录一次 `WARN` 并计数。 |

### 每个输出中的“什么做出了决定” {#what-decided-in-every-output}

决策事件的 `outcome.reason` 定义了决策原因，所有输出共用同一套词汇：span 属性 `cosec.authorize.result` 原样使用，指标 `result` 标签用小写，审计 `decision` 用大写。只有 `explicit_deny` 表示由 `DENY` 语句拒绝了请求。

| `outcome.reason` / span | 指标 `result` | 审计 `decision` | 统计对象 |
|---|---|---|---|
| `PERMIT` | `permit` | `PERMIT` | 放行的请求 |
| `TOO_MANY_REQUESTS` | `too_many_requests` | `TOO_MANY_REQUESTS` | 放行后被耗尽的限流规则拦下的请求（`429`） |
| `EXPLICIT_DENY` | `explicit_deny` | `EXPLICIT_DENY` | 被 `DENY` 语句拒绝的请求 |
| `IMPLICIT_DENY` | `implicit_deny` | `IMPLICIT_DENY` | 无任何语句允许的请求 |
| `SCOPE_REJECTED` | `scope_rejected` | `SCOPE_REJECTED` | 主体无权在目标应用或空间中操作的请求（`403` `scope-rejected`） |
| `BOUNDARY` | `boundary` | `BOUNDARY` | 超出租户平台边界的放行（`403` `forbidden`） |
| `INVALID_REQUEST` | `invalid_request` | `INVALID_REQUEST` | 存在歧义或格式错误、在求值前即被拒绝的请求（`400`） |
| `INDETERMINATE`、`AUTHENTICATOR_UNAVAILABLE`、`DEADLINE_EXCEEDED` | `indeterminate`（由 `cause` 区分） | `INDETERMINATE` | 无法得出决策的请求（`503`） |
| `ERROR` | `error` | `ERROR` | 未建模缺陷（`500`） |
| `CANCELLED` | `cancelled` | `INDETERMINATE`（`kind`：`CANCELLED`） | 完成前断开的调用方 |

`subject.method` 使用与 `CoSec-Identity` 一致的认证方式名：CoSec 令牌为 `jwt`、`api-key`、服务以自身身份调用控制面为 `service`，或自定义校验器指定的名称（默认 `token`）；无凭证主体则由其认证器命名。

starter 自动注册的监听器：

| 监听器（`name`） | 投递方式 | 启用条件 |
|---|---|---|
| `LoggingAuditListener`（`logging-audit`） | `BEST_EFFORT` | `cosec.audit.enabled`（默认 `true`） |
| `KafkaAuditListener`（`kafka-audit`） | [`cosec.audit.kafka.delivery`](./configuration.md#audit)（默认 `BEST_EFFORT`） | `cosec-kafka`、`KafkaOperations` Bean、`cosec.audit.enabled` 与 `cosec.audit.kafka.enabled`（均默认 `true`） |
| `MetricsListener`（`metrics`） | `BEST_EFFORT` | `cosec-micrometer`、`MeterRegistry` Bean（含 Spring Boot 自动配置的）与 `cosec.metrics.enabled`（默认 `true`） |
| `TracingListener`（`tracing`） | `BEST_EFFORT` | `cosec-opentelemetry` |
| `ShadowListener`（`shadow`） | `BEST_EFFORT` | `cosec-cocache` 与 `cosec.authorization.shadow.enabled`（默认 `true`） |

自定义的 `DecisionListener` Bean 会一并加入，名称必须唯一，否则启动失败（[扩展](../architecture/extending.md)）。`AuditEventSink` Bean 会按其 `@Order` 被包装为以 Bean 名命名的 `BEST_EFFORT` 监听器（`AuditListener.of(sink, beanName)`；因 `publish` 无法确认写入，始终为 `BEST_EFFORT`）。同时实现两者的 Bean 仅作为 `DecisionListener` 注册一次。

- **影子监听器仅接收被采样的请求。** 它仅对读取了[暂存列表](./storage.md#redis-keys)中文档的请求按 `cosec.authorization.shadow.sample-rate` 采样。当它是唯一的 `BEST_EFFORT` 监听器且未采样时，不会构造决策事件。`REQUIRED` 及其他监听器接收全部事件。
- **break-glass 必须有 `REQUIRED` 监听器。** 通过 break-glass 绑定放行的请求必须被至少一个、且全部 `REQUIRED` 监听器记录，否则返回 `503`。默认没有 `REQUIRED` 监听器，因此启动时会记录：`No REQUIRED decision listener is registered: break-glass bindings cannot permit (RFC 0006 §9.4.3).`。使用 break-glass 前，请设置 `cosec.audit.kafka.delivery=required` 或注册自定义 `REQUIRED` 监听器。
- **共用事件 `id` 与幂等性。** 同一请求的 `REQUIRED` 与 `BEST_EFFORT` 事件拥有相同 `id`（`BEST_EFFORT` 事件附带 `REQUIRED` 监听器的失败信息），便于审计存储与指标系统关联去重。`REQUIRED` 监听器应按 `id` 实现幂等：超时的写入可能实际已成功。
- **`BEST_EFFORT` 从不导致请求失败。** 事件在得出结果后构造；构造抛异常时计入所有 `BEST_EFFORT` 监听器的 `cosec.listener.dropped`，不影响响应。
- **优雅关闭排空。** 关闭时监听器停止接收新事件，并在 `spring.lifecycle.timeout-per-shutdown-phase` 的 1/6（默认 5 秒）内继续投递队列中的事件。超时后不再发起新的监听器调用（不中断进行中的调用），剩余事件丢弃并计入 `cosec.listener.dropped`，以 `WARN` 记录：`Decision listeners did not deliver every queued event within <timeout>; <n> were dropped, and no listener call starts any more.`。随后 `KafkaAuditListener` 获得相同时限发送排队记录并等待 broker 确认后再关闭 producer；超时则丢弃排队记录、中断进行中的发送，并以 `WARN` 记录：`The Kafka audit queue of [<topic>] did not drain within <timeout>: <n> queued records are dropped and <n> sends are unanswered.`
- **求值追踪。** `DecisionEvent.evaluationTrace` 按 [`cosec.pipeline.trace-level`](./configuration.md#pipeline) 记录引擎检查详情：`off`（默认，零开销）、`full`（列出每个候选的每条语句及其匹配/排除原因，并完成作出决策的那一轮）或 `exhaustive`（即使 `DENY` 轮已决策，也继续求值 `ALLOW` 轮）。`off` 或未进入引擎时为 null；仅自定义监听器可读，不包含在审计事件、span 或指标中。
- **gateway 模式的服务**（`cosec.pipeline.mode=gateway`）不做决策、不注册监听器、不产生决策事件，由前置网关记录决策（[网关后面的服务](./deployment.md#services-behind-the-gateway)）。

## 审计事件 {#audit-events}

审计监听器将每个 `DecisionEvent` 映射为 `AuditEvent`，保留响应体中省略的细节：显式拒绝与隐式拒绝的区别、凭证被拒原因以及 `503` 的具体原因。`kind`、`authorization.decision`、`authorization.reasonCode` 与 `authorization.source.via` 在次版本中可能新增取值，消费方应容忍未知值（[会增长的集合](../architecture/extending.md#sets-that-grow)）。

| 字段 | 内容 |
|---|---|
| `eventId`、`timestamp`、`tenantId` | 事件 id、时间戳与主体所属租户 |
| `kind` | `DECIDED`、`BAD_REQUEST`（`400`）、`AUTHENTICATION_UNAVAILABLE`、`CANCELLED` 或 `ERROR`（`500`） |
| `principal` | `id`、`authenticated`、`roles`（解析后作用域中的角色） |
| `request` | `id`（`CoSec-Request-Id`）、`appId`、`spaceId`、`remoteIp`、`method`、`path`（规范化路径）、`routeId`（网关路由；其他适配器为 null）、`device.id` |
| `authorization.decision`、`authorization.reasonCode` | 见下表 |
| `authorization.reason` | 决策结果，以及 `503` 时稳定的对外原因名（如 `INDETERMINATE: SourceUnavailable`，与影子样本和控制面 `cause` 共用同一张表） |
| `authorization.elapsedNanos` | 请求开始至得出结果的整条管道耗时 |
| `authorization.source` | 决策来源：`via`、`document`、`policy`（id）与 `statement`（`index`、`name`），见下面第二张表 |
| `binding` | 面向运维的标签（勿解析）：绑定 id（角色派生绑定为 `role:<roleId>@<app>:<permission>`）、`attached:<policyId>`、`builtin`（黑名单）或 `boundary:<tenantId>` |
| `snapshotVersion` | 读取的快照修订：`platform`，以及读取了时的 `app` 与 `tenant` |
| `breakGlass` | 是否通过 break-glass 绑定放行 |
| `trace` | 启用追踪时请求 span 的 `traceId` 与 `spanId` |

| 结果 | `decision` | `reasonCode` |
|---|---|---|
| 放行 | `PERMIT` | `PERMIT` |
| `429` | `TOO_MANY_REQUESTS` | `TOO_MANY_REQUESTS` |
| 匹配 `DENY` | `EXPLICIT_DENY` | `EXPLICIT_DENY` |
| 作用域被拒 | `SCOPE_REJECTED` | `SCOPE_REJECTED` |
| 超出租户边界的放行 | `BOUNDARY` | `BOUNDARY` |
| 无语句允许 | `IMPLICIT_DENY` | `IMPLICIT_DENY` |
| 凭证被拒的请求遭拒绝 | 同上 | `TOKEN_EXPIRED`、`TOKEN_REVOKED`、`TOKEN_INVALID`（含 API key）、`DELEGATION_UNSUPPORTED`（带 `act` 声明的令牌，响应为 `token-invalid`）或 `TOKEN_NOT_YET_VALID`（`iat`/`nbf` 超前时钟余量，响应为 `token-invalid`）。主体保持为匿名主体；已知时 `authorization.reason` 指明被拒凭证（与 `subject.refused` 一致） |
| `400` | `INVALID_REQUEST` | `INVALID_REQUEST`（`kind`：`BAD_REQUEST`） |
| `503`（严格限流规则无法计数） | `INDETERMINATE` | `RATE_LIMITER_UNAVAILABLE` |
| 其他 `503` 或已取消请求 | `INDETERMINATE` | `INDETERMINATE` |
| `500` | `ERROR` | `ERROR` |

`authorization.source.via` 与 `document`：

| `via` | `document` | 含义 |
|---|---|---|
| `BINDING` | `PLATFORM`、`APP` 或 `TENANT` | 该文档中的绑定（含角色派生绑定）；`binding` 为其 id。break-glass 放行来自 `cosec:root`，且 `breakGlass: true` |
| `ATTACHMENT` | `null` | 通过主体成员关系附加的策略 |
| `BUILTIN` | `null` | 内置黑名单 |
| `BOUNDARY` | `PLATFORM` | 租户的平台边界拦截了放行；`policy` 为该边界，`statement` 为 `null` |
| `NONE` | `null` | 无语句作出决定（隐式拒绝、作用域被拒或 Indeterminate）；`policy` 与 `statement` 均为 `null` |

### 审计日志与 Kafka {#audit-log-and-kafka}

`LoggingAuditListener` 将每个事件以单行 JSON 写入 logger `me.ahoo.cosec.audit`：`PERMIT` 为 `DEBUG`，各类拒绝（含 `INVALID_REQUEST`）、`TOO_MANY_REQUESTS` 和 `INDETERMINATE` 为 `WARN`，`ERROR` 为 `ERROR`。默认 `INFO` 级别下仅输出拒绝、`429`、`503` 与 `500`。

`KafkaAuditListener` 将相同的 JSON 发送到 [`cosec.audit.kafka.topic`](./configuration.md#audit)（`cosec-audit`），key 为 JSON 数组 `[tenantId, principalId]`。它与 `LoggingAuditListener` 并行运行；若仅需 Kafka，可将 `cosec.audit.enabled=false` 并自行注册监听器。发送在独立线程上执行，发送队列上限为该监听器分得的决策监听器堆配额（[由计算得出，而非配置](./configuration.md#computed-not-configured)）；队列满时立即失败。

- `best-effort`：发送失败最多每 10 秒记录一行：`Failed to publish audit event to Kafka topic [<topic>]: <n> failed since the last report.`。入队后丢失（broker 拒绝或超时）的记录计入 `cosec.audit.kafka.failures`；入队前失败（队列满）计入 `cosec.listener.failures`。
- `required`：请求等待 broker 确认。发送失败、超时或队列满（`The Kafka audit queue of [<topic>] is full.`）会使放行变为 `503`。请为生产者配置 `acks=all`。

## 追踪 {#tracing}

引入 `cosec-opentelemetry` 后，每个决策事件都会通过 `GlobalOpenTelemetry` 生成名为 `cosec.authorize` 的 span（instrumentation `me.ahoo.cosec`，kind `INTERNAL`）。span 在决策完成后按请求起始时间与管道耗时创建，挂在适配器收到请求时的父 span 下（无父 span 时为根 span），因此追踪绝不拖慢或阻断请求。管道发起的 I/O 调用（Redis、成员关系提供者）作为兄弟 span 挂在同一父 span 下。

span 以不透明的 W3C 头字符串形式继承父 span 的 `tracestate`；CoSec 仅将其写入父上下文，绝不写入审计记录、Kafka、日志或指标标签，自定义监听器也不得记录它。被 SDK 拒绝或超过 512 字符的 `tracestate` 会被忽略，但不影响 span 生成。

| 属性 | 值 |
|---|---|
| `cosec.tenant_id`、`user.id`、`cosec.request_id` | 主体租户、主体 id 与请求 id |
| `cosec.app_id`、`cosec.space_id`、`device.id` | 解析出的作用域与设备（非空时记录） |
| `cosec.authorize.result` | `PERMIT`、`TOO_MANY_REQUESTS`、`EXPLICIT_DENY`、`IMPLICIT_DENY`、`SCOPE_REJECTED`、`BOUNDARY`、`INDETERMINATE`、`AUTHENTICATOR_UNAVAILABLE`、`DEADLINE_EXCEEDED`、`INVALID_REQUEST`、`CANCELLED` 或 `ERROR` |
| `cosec.authorize.policy.id`、`cosec.authorize.statement.index`、`cosec.authorize.statement.name` | 做出决定的语句 |
| `cosec.binding.id` | 通过绑定生效时的绑定 id |
| `cosec.snapshot.version` | 读取的修订，格式为 `<platform>/<app>/<tenant>`（未读取的文档记 `-`） |

`500` 会将 span 状态置为 `ERROR`。审计事件与 problem 响应体均携带请求 span 的 `traceId`。

## 启动摘要 {#startup-summary}

所有 Bean 就绪后，starter 会以一行 `INFO` 输出当前生效的运行时配置，例如：

```text
CoSec 8.1.2: mode=enforce, web=servlet-filter, jwt=on (JwtTokenVerifier), token-cache=on (max-bytes=134217728), revocation-reader=the CoCache token store's (CoCacheRevocationReader), login=on, api-keys=off, rate-limiter=ReactiveRedisRateLimiter, listeners=[tracing, logging-audit], route-map=12 routes, status=gateway-1 (release 8.1.2)
```

- `jwt`、`token-cache`、`revocation-reader`：按认证器实际解析的结果输出。`revocation-reader` 指明应用 Bean、CoCache 令牌存储的读取器或 `RevocationReader.NONE`（明确点出，因为此时被吊销的令牌在过期前仍会被接受）；`jwt=off` 时省略。`token-cache` 在禁用或使用自定义 `TokenVerifier` Bean 时为 `off`（[已校验令牌缓存](../integration/authentication.md#the-verified-token-cache)）。
- 应用声明自定义 `Authenticator` Bean 时会替换 starter 默认认证器（[扩展](../architecture/extending.md)）：此行输出 `authenticator=<类名> (replaces CoSec's: tokens, revocation and API keys are its own)`，不再列出 `jwt`、`revocation-reader` 与 `api-keys`。
- `rate-limiter=LocalRateLimiter` 表示按单实例计数（多副本部署下实际限额按实例数倍增）。
- `status`：上报至共享存储的实例 id 与发布版本；未引入 `cosec-cocache` 时为 `none (no shared store: the control plane cannot see this instance)`。
- 显式设为 `false` 的开关会以 `switched-off-by-configuration=[...]` 追加。
- `cosec.enabled=false` 时改为输出一条 `WARN`：`CoSec is off: cosec.enabled=false. This application authorizes no request and nothing is protected by CoSec.`（[日志说 CoSec 已关闭](./troubleshooting.md#the-log-says-cosec-is-off)）。

运行控制面的宿主还会额外输出一行 `INFO`，说明实际绑定的端口与调用方来源，例如 `Control plane: HTTP routes on /cosec/control (port 8080; service port 8082), caller from the forwarded identity (statement: only-trusted-callers-can-reach)`，或 `Control plane: no HTTP routes (cosec.control.http.enabled=false), caller from the credential`。

## 指标 {#metrics}

引入 `cosec-micrometer` 并存在 `MeterRegistry`（例如通过 Spring Boot Actuator）时，每个决策事件都会记录在覆盖整条管道的计时器 `cosec.authorization` 上。所有标签均取自固定小集合——租户、主体、路径或令牌绝不会作为标签——因此时间序列基数严格有界：

| 标签 | 取值 |
|---|---|
| `result` | `permit`、`too_many_requests`、`explicit_deny`、`implicit_deny`、`scope_rejected`、`boundary`、`invalid_request`、`indeterminate`、`cancelled`、`error`（[词汇表](#what-decided-in-every-output)） |
| `source` | `binding`、`attachment`、`builtin`、`boundary`、`scope`、`none` |
| `problem` | `unauthorized`、`token-invalid`、`token-expired`、`token-revoked`、`forbidden`、`scope-rejected`、`too-many-requests`、`invalid-request`、`unavailable`、`internal-error`，放行或取消时为 `none` |
| `cause` | `none`，`indeterminate` 时为 `source_unavailable`、`document_invalid`、`missing_policies`、`membership`、`attribute`、`matcher`、`authenticator`、`required_listener`、`boundary`、`rate_limiter`、`deadline`、`unknown` |

在 `cosec-gateway-server` 镜像上，Prometheus 指标暴露在管理端口 `8081` 的 `/actuator/prometheus`，绝不在网关端口暴露（[镜像](./deployment.md#the-image)）。

### 管道、缓存与运行时指标（`enforce` 模式） {#pipeline-runtime-meters}

| 指标 | 标签 | 含义 |
|---|---|---|
| `cosec.listener.dropped` | `listener` | 因队列满、队列关闭或关闭排空超时而丢弃的事件 |
| `cosec.listener.failures` | `listener` | 抛异常或（`REQUIRED`）超时的监听器调用 |
| `cosec.audit.required.failures` | 无 | 发生在非放行决策（不改变状态码）上的 `REQUIRED` 失败 |
| `cosec.audit.kafka.failures` | `listener` | 入队后丢失（broker 拒绝或超时）的 `best-effort` Kafka 审计记录。任何非零均应告警：broker 故障时丢失先于队列满在此显现 |
| `cosec.revocation.unchecked` | 无 | 吊销存储不可读时未经吊销检查即接受的令牌（[已写明的例外](../guide/security-model.md#the-two-documented-exceptions)）；同时最多每 10 秒以 `WARN` 记录 `Token revocations cannot be read: tokens are accepted without a revocation check (<n> so far).` |
| `cosec.token.cache.hits`、`cosec.token.cache.misses`、`cosec.token.cache.evictions` | 无 | 已校验令牌缓存的命中、未命中与堆配额淘汰；持续淘汰说明配额小于活跃令牌数，应增大堆内存（[已校验令牌缓存](../integration/authentication.md#the-verified-token-cache)） |
| `cosec.token.cache.size` | 无 | 仪表（gauge）：已校验令牌缓存中的条目数 |
| `cosec.shadow.staged.age` | 无 | 仪表（gauge，秒）：距上次读取暂存列表的时长（首次读取前为 `NaN`）。健康时约等于上报间隔（~10 秒）；持续上升说明 Redis 读取失败（退回按键读取候选，并记录一次 `The staged list cannot be read since it was at <instant>`） |
| `cosec.ratelimit.local.refused` | `document`：`platform`、`app`、`tenant`、`other` | `LocalRateLimiter` 因规则、文档或总上限已满而拒绝的新桶（严格规则返回 `503`，宽松规则跳过；最多每 10 秒记一次日志；[限流](../policies/rate-limiting.md#the-local-limiter-is-bounded)） |
| `cosec.stored.refused` | `record`：`session`、`change`、`staging_slot`、`revision_index`、`app_list`、`candidate`、`shadow_report`、`instance_status`、`resident_documents`、`instance_index`、`reporters`；`reason`：`later`、`malformed` | 按读取方格式/关键成员规则拒绝的存储记录：`later` 仅在滚动升级期间由旧实例触发属正常；`malformed` 表明存储中存在损坏或非 CoSec 写入的数据（[存储](./storage.md#record-formats)、[故障排查](./troubleshooting.md#a-record-a-later-version-wrote)） |

CoCache 会在同一 `MeterRegistry` 中注册缓存自身指标（[CoCache 文档](https://cocache.ahoo.me)）。

### Web 与转发身份指标 {#web-and-identity-meters}

| 指标 | 标签 | 生效范围与含义 |
|---|---|---|
| `cosec.problem.render.failed` | 无 | 所有 Web 宿主（`enforce` 或 `gateway` 模式）：自定义 `ProblemRenderer` 抛异常或未返回字节、退回使用 CoSec 默认响应体的拒绝次数（状态码仍由 CoSec 决定）。任何非零速率均应告警并修复渲染器（[故障排查](./troubleshooting.md#a-refusal-is-answered-with-cosecs-body-though-a-renderer-is-declared)） |
| `cosec.identity.refused` | `problem`：`invalid-request`、`token-invalid`、`token-expired`、`unavailable` | 读取 `CoSec-Identity` 的宿主（`cosec.pipeline.mode=gateway` 或 `cosec.pipeline.caller=forwarded-identity`）：被拒绝的每个 `CoSec-Identity` 头（原因按 problem 类型每分钟最多以 `WARN` 记录一次，绝不写入响应）。`unavailable` 表示更新版本的写入方写入了本服务不认识的 `crit` 成员。任何非零速率均说明链路配置有误或存在绕过网关的请求，应立即告警（[故障排查](./troubleshooting.md#a-service-behind-the-gateway-refuses-requests)） |

`cosec.pipeline.mode=gateway` 模式下的服务没有决策管道，因此只注册 `cosec.identity.refused` 与 `cosec.problem.render.failed`，不注册上述管道计时器与计数器。

**建议告警：** 按 `cause` 分组的 `cosec.authorization{result="indeterminate"}` 速率（`cause=source_unavailable` 为存储不可读；`cause=document_invalid` 为已存文档无法编译；[故障排查](./troubleshooting.md#unavailable)）、`result="explicit_deny"` 激增、`cosec.listener.dropped` / `cosec.audit.kafka.failures` / `cosec.revocation.unchecked` / `cosec.problem.render.failed` / `cosec.identity.refused` 的任何上升，以及 `cosec.shadow.staged.age` 超过 3 个上报间隔。

## 快照指标 {#snapshot-metrics}

在相同的 Micrometer 条件下，starter 会计量数据面 `SnapshotSource`（[实例如何读取文档](./storage.md#how-instances-read-documents)）。控制面自身的快照源及手动构造的 `Pipeline` 不参与计量。所有标签均不含应用或租户 id，无论文档数量多少，序列总数固定为 **87 个**（`kind` 取 `platform`、`app` 或 `tenant`）：

| 指标 | 类型 | 标签 | 含义 |
|---|---|---|---|
| `cosec.snapshot.loads` | counter | `kind`、`result` | 触发加载的请求：`cold`（等待加载）、`failed`（加载失败并按失败即拒绝决策）、`timeout`（超出冷加载超时）。命中已安装文档不计数 |
| `cosec.snapshot.compile.duration` | timer | `kind`、`result` = `success`、`failure` | 文档编译耗时；`failure` 涵盖无法编译的文档以及超过加载预算的编译（超时时、后续加载遇到仍在编译的修订时以及编译结束时均会记录） |
| `cosec.snapshot.installs` | counter | `kind` | 安装的文档数（首次加载或新修订） |
| `cosec.snapshot.installed` | gauge | `kind`、`state` | 当前持有的条目数，按状态分类：`present`、`invalid`（本实例无法编译）、`pending`（输入变化，待重编译）、`undecodable`、`absent`、`lost`（曾见过现消失）、`unreadable` |
| `cosec.snapshot.lag` | gauge（秒） | `kind` | 持有的非失败条目中最久未被存储确认的时长 |
| `cosec.snapshot.lagging` | gauge | `kind`、`level` = `warn`、`escalate` | 超过 6 个重新确认间隔（`warn`，含 `escalate`）及超过 30 个间隔（`escalate`）的条目数 |
| `cosec.snapshot.summary.age` | gauge（秒） | 无 | 距上次更新 `installed`、`lag`、`lagging` 的滞后巡检已过去的秒数（首次巡检前为 `NaN`） |
| `cosec.snapshot.lag.exceeded` | counter | `kind`、`level` | 记录滞后告警/升级日志的次数 |
| `cosec.snapshot.regressions` | counter | `kind` | 存储返回了比已安装修订更旧的修订 |
| `cosec.snapshot.lost` | counter | `kind` | 曾见过的文档变为不存在（该键按失败即拒绝处理） |
| `cosec.snapshot.evictions` | counter | `kind`、`state` = `document`、`absent` | 应用或租户族在达到 `cosec.snapshot.bound` 时被淘汰的条目数 |
| `cosec.snapshot.bound` | gauge | `kind`、`state` = `document`、`absent` | 由堆的 1/4 推导出并在每次重新确认和淘汰前重算的各族容量上限 |
| `cosec.snapshot.handoffs.refused` | counter | `to` = `housekeeping`、`caller` | 编译池拒绝的任务数（`caller` 表示由请求线程直接执行） |
| `cosec.snapshot.housekeeping.refused` | counter | `task` = `load-log`、`compile-log`、`install-review`、`effect-log`、`crash-log`、`transition-log`、`prewarm-log`、`pass-log`、`reset-log`、`evict`、`drop`、`lag-report` | 维护线程因 4,096 队列满或已停止而拒绝的任务数。除 `drop` 就地执行外其余均丢弃；`evict` 与 `install-review` 会在后续读取时重试 |

`installed`、`lag` 与 `lagging` 读取上一轮滞后巡检（每个 `revalidate-interval` 一次）的缓存摘要，抓取开销为 O(1)。`summary.age` 远大于 `revalidate-interval` 说明巡检已停滞。等待加载文档的请求占比为 `cosec.snapshot.loads{result="cold"}` 除以 `cosec.authorization` 计数。

| 告警条件 | 原因 |
|---|---|
| `lost` 有任何上升 | 文档从 Redis 中消失，对应键进入失败即拒绝状态 |
| `regressions` 有任何上升 | Redis 丢失了已确认的写入（排查最近一次故障切换） |
| `lag.exceeded{level="escalate"}` 有任何上升 | 实例正依据超过 30 个重新确认间隔未确认的文档做决策 |
| `installed{state="invalid"} > 0` | 存在无法在本实例编译的已存文档（可能存在版本不一致） |
| `handoffs.refused{to="caller"}` 持续非零 | 编译池饱和，请求线程正在执行编译 |
| `housekeeping.refused` 有任何上升 | 日志 appender 过慢导致快照日志丢失（[故障排查](./troubleshooting.md#snapshot-log-lines-are-missing)） |
| `evictions` 持续非零且 `loads{result="cold"}` 上升 | `installed` 顶在 `bound` 上限；请增大堆内存（[为 SaaS 网关定容量](./deployment.md#sizing-a-saas-gateway)） |

## 快照健康状况 {#snapshot-health}

- **`cosecSnapshot`（Actuator 健康指示器）。** 平台文档与全部预热文档安装完成后为 `UP`，此前为 `DOWN`，详情含 `platform`（`installed`、`invalid`、`failed`、`absent`、`loading`）、`prewarmed` 与 `missing`。若有文档编译失败，附加 `invalid`（数量）和 `invalidFirst`（最多 10 项，平台文档在前其余按键排序，如 `["tenant:acme@7"]`，绝不含编译器报错文本）。若有修订编译超过加载预算且仍在运行，以相同格式附加 `compileTimedOut` 与 `compileTimedOutFirst`，不改变健康状态（[编译不结束](./troubleshooting.md#a-compilation-does-not-end)）。就绪状态采用相同条件（[就绪](./deployment.md#readiness)）。
- **`cosecSnapshotEviction`。** 在 Redis 上，只要任一节点的 `maxmemory-policy` 不是 `noeviction` 即为 `DOWN`，并在 `eviction` 详情中说明原因。由独立线程按 `revalidate-interval` 轮询（探针从不直接查 Redis）。读不到策略时，`eviction-check=fail` 下为 `DOWN`，`warn` 下为 `UP`（`eviction: unknown`）。它仅用于告警而非就绪检查：切勿放入就绪组，并从负载均衡探测的健康组中排除（`management.endpoint.health.group.<group>.exclude=cosecSnapshotEviction`；[Redis 要求](./storage.md#redis-requirements)）。
- **`cosecControlStoreFormat`。** 控制面运行在 CoCache 上时，若控制存储仍保留旧的单值反向引用或旧列表格式，指示器为 `DOWN`（`format: written before 8.0.0-beta.5: run cosec-migrate repair-references`），修复后为 `UP`（`format: 8.0.0-beta.5`；首次读取前为 `pending`；读不到时为 `unknown`）。由独立线程每分钟轮询一次，发现旧格式时记录一条 `ERROR`。数据面不要将其纳入就绪组（数据面仍正常决策）；`cosec-control` 镜像已将其纳入就绪组，使未修复的控制存储保持未就绪（[控制面存储](./deployment.md#control-plane-store)）。
- **`cosecLoginRoutes`。** starter 提供刷新或登出路由时始终为 `UP`，以各路由属性名为详情键：默认 `not refused`，一旦文档拒绝匿名 `POST` 则变为 `denied since <time>: <why>` 直到后续请求放行（同时每路由每分钟记录一条 `WARN`；[应用提供的接口](../integration/clients.md#what-your-application-serves)）。
- **滞后与丢失日志。** 未确认文档超过 6 个重新确认间隔记 `WARN`，超过 30 个记 `ERROR`。同时应告警：`Snapshot document [<doc>] disappeared from the store; failing closed.`、`Snapshot document [<doc>] regressed from revision <a> to <b>; ...` 与 `Snapshot prewarm failed for [<docs>]; retrying in <backoff>.`。
- **维护摘要。** 快照日志与淘汰任务在单个维护线程中执行，避免慢 appender 阻塞请求。最多每 10 秒（以及关闭时）若有任务被拒或指标抛异常，记录一条 `WARN`：`Snapshot housekeeping since its last summary: refused <n> tasks, full or stopped (each dropped; drop runs in place): load-log 3 (last: "<text>"), …; meter failures <n> (last: "<text>").` 每条 `last` 截断至 256 字符（不含堆栈）；抛异常的指标仅在此处汇总。
- **传播情况。** `GET /documents/<doc>/revisions/<n>/propagation` 返回最近 1 分钟内活跃实例中已安装且可求值修订 `<n>` 及更新版本的数量（编译失败的实例计入总数但不计入已安装；需开启影子状态上报；[修订、历史与回滚](./storage.md#revisions-history-and-rollback)）。
- **单次决策追踪。** 审计事件中的 `snapshotVersion` 与 span 上的 `cosec.snapshot.version` 记录该次决策实际读取的修订。

## 控制面变更日志 {#control-plane-change-log}

变更的每次状态流转都会发出 `ChangeEvent`：`PROPOSED`、`CHECKED`、`SHADOW_STARTED`、`SHADOWED`、`APPROVED`、`REJECTED`、`PUBLISHING`、`PUBLISHED`、`FAILED`、`BREAK_GLASS_REQUESTED`、`BREAK_GLASS_APPROVED`、`REVOKED`、`HEADS_MOVED`、`REVIEW_NEEDED`、`ABANDONED`、`SHADOW_SKIPPED`、`REBASED` 以及由巡检发现时发出的 `HEAD_LOST`。事件包含变更 id、文档、操作者、基准与候选修订、升级项、确认信息、影子摘要与备注，绝不包含文档正文。

事件同时记录操作者来源 `origin`：`asserted`（宿主信任转发身份而非自行校验凭证时为 true）、`via`（`method`、凭证 id `credential`、请求 id `request`，绝不含凭证密钥）和 `peer`（从 Reactor Netty 通道底层读取的 TCP 对端地址，不受转发头影响；Servlet/WebMvc 宿主不记录）。经进程内门面执行的步骤记为 `via.method: in-process`（无 `peer`）；维护任务无 `origin`。当 `asserted: true` 时，`via.*` 仅代表调用方自述，而非宿主校验过的凭证。

- **默认日志监听器（`me.ahoo.cosec.changelog`）。** 以 `INFO` 输出：`Change <changeId> <kind> on <doc> by <principal>@<tenant>: base=..., candidate=..., escalations=<n>, confirmations=<n>`（有来源时末尾附 `origin=...`）。所有 `ChangeListener` Bean 均为累加注册；仅在应用声明自定义 `LoggingChangeListener` Bean 时才省略默认监听器。若调高了 `me.ahoo.cosec` 的日志级别，请单独将 `me.ahoo.cosec.changelog` 保持在 `INFO`。
- **受控事件（`PUBLISHING`、`BREAK_GLASS_REQUESTED`、`BREAK_GLASS_APPROVED` 以及放弃 break-glass 变更）。** 所有 `REQUIRED` 变更监听器必须在 `cosec.pipeline.timeout`（合计 5 秒）内完成记录，该步骤才会生效，否则控制 API 返回 `503`。其他事件及 `BEST_EFFORT` 监听器在步骤之后投递（失败时记录 `Change listener [<name>] could not record <event>.`）。
- **宁可多报，绝不漏报。** 受控事件可能在步骤最终未生效时已被记录（例如第二个 `REQUIRED` 监听器超时，或后续 CAS 冲突返回 `409`）。消费方应结合 `GET /changes/{id}` 与修订历史核对最终状态。判断操作者必须读取 `operator`，绝不可解析自由文本 `note`。
- **break-glass 必须有 `REQUIRED` 变更监听器。** 缺少时创建、修改或放弃 break-glass 变更会返回 `503`（`break-glass needs a REQUIRED change listener, and none is configured`）。
- **重点事件类型：**
  - `SHADOW_SKIPPED`：通过 `:skip-shadow`（需持有 `cosec:skip-shadow`）或 break-glass 跳过影子窗口时写出（`shadow window skipped: <reason>; <note>`）。
  - `REBASED`：变更变基到当前头修订并重新检查时写出。
  - `HEAD_LOST`：回收巡检或索引重建发现已发布修订不在文档头链上（如 Redis 故障切换丢写）时，每个实例写出一次。该变更未生效，需重新发布或回滚；请对 `cosec.control.revisions.lost` 告警。
  - `ABANDONED`：记录放弃者，并在 `note` 中写明原作者（`author <tenant>/<principal>: <note>`）。
  - `REVOKED`（重试停滞的吊销）：记录新吊销者，并在 `REVOKED` 与 `PUBLISHING` 的 `note` 中追加其原因。
  - `HEADS_MOVED` 与 `REVIEW_NEEDED`：紧跟 `PUBLISHED`，表示变更检查时依赖的其他文档在写入前发生了变化（[一次发布比较什么](./storage.md#what-a-publish-compares)）。`REVIEW_NEEDED` 表示发现未经审批的新升级项、分析失败或比较超时（`DETECTION_TIMED_OUT`），同时以 `WARN` 记录 `Change <changeId> published on [<doc>]: <note>; moved [...].`。
  - `TENANT_BINDINGS` 升级项将放宽权限策略所波及的全部租户汇总为一条（`detail` 中给数量与前 20 个租户文档，仅供参考）。

引入 `cosec-kafka` 且存在 `KafkaOperations` Bean 时（除非 `cosec.control.audit.kafka.enabled=false`），starter 会注册 `KafkaChangeListener`，写入 `cosec.control.audit.kafka.topic`（`cosec-control-audit`），以文档键（`platform`、`app:order`、`tenant:acme`）为 key。设置 `cosec.control.audit.kafka.delivery=required`（生产者配 `acks=all`）可令发布与 break-glass 等待 broker 确认；若设为 `required` 但无法创建监听器，启动将失败（`cosec.control.audit.kafka.delivery=required, but no Kafka change listener was created: ...`）。

### 顺序与队列 {#change-event-order}

每个变更监听器拥有独立队列与消费者，按本实例写入顺序投递同一变更的事件（跨多个控制面主机请按 `time` 与变更记录排序；Kafka 按文档键保持同分区有序）。

- **受控步骤**会在 `cosec.pipeline.timeout` 内等待所有 `REQUIRED` 监听器排空前置事件并记录当前事件，超时返回 `503`。
- **`REQUIRED` 监听器上的非受控步骤：** 队列满时按 FIFO 最多等待 `cosec.pipeline.timeout`（不会令已存储的步骤失败）。若仍无空间或调用失败/超时，该事件**丢失**——计入 `cosec.control.listener.lost` 并以 `ERROR` 记录（`Change event <kind> of change <id> on <doc> was not handed to REQUIRED change listener [<name>]: ...` 或 `... was not recorded by REQUIRED change listener [<name>]: <failure>.`）。**务必在 `cosec.control.listener.lost > 0` 时告警。**
- **`BEST_EFFORT` 监听器**在队列满时丢弃新事件（保证已达事件为有序前缀），计入 `cosec.control.listener.dropped`，每个超时周期最多记录一次 `WARN`。
- **基于堆推导的队列预算。** 所有变更监听器队列合计不超过堆的 1/32，由各监听器平分，启动时输出一条 `INFO`（`Change listeners [...]: their queues hold at most 64.0 MB (the heap's 2048.0 MB / 32), 32.0 MB each`）。
- **停滞监听器**会被持续报告而不切断：每个超时周期最多记录一次 `WARN`，说明队列深度与最早事件等待时长。
- **关闭排空**最长持续 `spring.lifecycle.timeout-per-shutdown-phase` 的 1/6。未投递事件按监听器计数并记录（`Change listener [<name>] never records <n> change events: they were still queued when the drain of <timeout> ended.`，`REQUIRED` 为 `ERROR`，其余为 `WARN`）。排空期间到达的受控步骤返回 `503`。

**控制面与实例状态指标：**

| 指标 | 标签 | 含义 |
|---|---|---|
| `cosec.control.listener.queued`、`cosec.control.listener.queued.bytes` | `listener` | 队列中的变更事件数及其占用的字节数 |
| `cosec.control.listener.oldest.age` | `listener` | 队列中最早事件的等待时长（秒），接收端停滞时最先显现 |
| `cosec.control.listener.dropped` | `listener` | 队列满时丢弃的 `BEST_EFFORT` 变更事件 |
| `cosec.control.listener.lost` | `listener` | `REQUIRED` 监听器错过的已存储步骤事件（队列满或调用失败）——任何非零均应告警 |
| `cosec.control.shadow.status.unreadable` | 无 | 控制面读到的无法解码的实例状态；每个此类实例会在最后一次写入后 1 分钟内阻挡影子窗口（[故障排查](./troubleshooting.md#shadow-window-waiting-for-an-acknowledgement)）——任何非零均应告警 |
| `cosec.instance.status.failed` | 无 | （每个带 `cosec-cocache` 的进程）实例状态写入失败次数，通常是缺少 `<s>:shadow:status:<instance>` 写权限（[存储](./storage.md#who-may-write-which-keys)）——任何非零均应告警。配套提供始终为 `UP` 的 `cosecInstanceStatus` 健康指示器（含 `instance`、`release`、`lastWritten`，失败时附 `failingSince` 与 `failedWrites`；勿放入就绪组） |
| `cosec.control.instances.releases` | 无 | 仪表（gauge）：最近 1 小时内活跃读方运行的不同 CoSec 版本数（每个控制面主机在每次影子巡检时刷新，间隔 ≤ 1 分钟 / ≥ 5 秒，与 `GET /instances` 一致；首次巡检前为 `0`；读取失败保留上次值）。滚动升级结束后仍 > 1 说明存在未升级实例（[实例列表](../policies/testing.md#instances)） |
| `cosec.control.revisions.records`、`cosec.control.revisions.bytes`、`cosec.control.changes.open` | 无 | 由持有回收租约的控制面主机每小时更新（其余主机报 `0`）。**跨实例聚合请取 `max`**（切勿 `sum`，租约换手时可能重复计数）。在 `bytes` 逼近 Redis 容量上限时告警 |
| `cosec.control.revisions.reclaimed-young` | 无 | 计数器：因超出单文档保留上限而在 `min-age` 内被提前回收的修订记录——任何非零均应告警（[故障排查](./troubleshooting.md#revisions-reclaimed-within-min-age)） |
| `cosec.control.revisions.lost` | 无 | 计数器：发现不在文档头链上的已发布修订——任何非零均应告警 |
| `cosec.control.work.held`、`cosec.control.work.refused` | 无 | 按宿主统计的控制调用当前占用工作内存（字节）及因预算不足返回 `503`（带 `Retry-After`）的次数（[故障排查](./troubleshooting.md#a-control-call-is-503-with-retry-after)） |

## 日志 {#logs}

| Logger | 记录内容 |
|---|---|
| `me.ahoo.cosec.audit` | JSON 审计日志（[审计日志与 Kafka](#audit-log-and-kafka)） |
| `me.ahoo.cosec.runtime` | 每个 `500` 的 `Request [<requestId>] failed with an unmodelled exception.`（`ERROR` 附堆栈）；`REQUIRED` 监听器失败；被丢弃事件；属性提供者失败（`<provider> failed to fetch [...]`，`WARN`，每提供者最多每 10 秒一次）；限流器故障；暂存列表不可读时的 `The staged list cannot be read since it was at <instant>: candidates are read by their keys until it can.`（`WARN`，每次故障一次；[存储](./storage.md#redis-keys)） |
| `me.ahoo.cosec.runtime.snapshot` | 文档加载、滞后、丢失与回退（[快照健康状况](#snapshot-health)） |
| `me.ahoo.cosec.spring.boot` | 启动检查（含 `!!!` 驱逐警告）；未声明 `BlacklistSource` 时的 `No BlacklistSource bean: requests are not checked against a blacklist (ext.blacklist.*).`（`INFO`；[黑名单](../guide/security-model.md#blacklist)）；`ip2region databases: [<versions>].`（`INFO`，并指明缺失数据库的 IP 版本）；gateway 模式边界确认日志（`INFO`；[网关后面的服务](./deployment.md#services-behind-the-gateway)） |
| `me.ahoo.cosec.changelog` | 每个控制面变更事件一行 `INFO`（[控制面变更日志](#control-plane-change-log)）；请按 `me.ahoo.cosec.audit` 同样方式归档 |
| `me.ahoo.cosec.control` | 控制面 `500` 的 `Control API <method> <path> failed (request <requestId>).`；以及 `Change listener [<name>] could not record <event>.`（`WARN`） |

使用响应头 `CoSec-Request-Id`（同时也是所有 problem 响应体的 `requestId`）串联响应、日志、审计事件与追踪 span。

**下一步：** 从症状定位原因，见[故障排查](./troubleshooting.md)。
