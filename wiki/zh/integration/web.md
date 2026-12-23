---
title: "Web 集成"
description: "把 CoSec 接入 Spring WebFlux、Spring MVC 或 Spring Cloud Gateway，把路由映射为动作，并在代码中读取它的决策。"
---

# Web 集成 {#web-integration}

面向把 CoSec 接入 Web 应用或网关的开发者。本页介绍如何选择适配器、请求经过 CoSec 时发生了什么、路由映射、CoSec 写出的响应、它读取的 `CoSec-*` 参数，以及如何在处理器中拿到安全上下文。本页是状态码映射和 problem 类型的唯一出处。

## 选择适配器 {#choosing-an-adapter}

按技术栈在 `cosec-spring-boot` 旁边添加相应模块来选择适配器。三个适配器都把请求交给同一个 `Pipeline`，因此对每个请求的回应逐字节一致，区别只在接入方式。

| 技术栈 | 模块 | starter 注册的过滤器 | 顺序 |
|---|---|---|---|
| Spring WebFlux | `cosec-webflux` | `PipelineWebFilter`（`WebFilter`） | `1000` |
| Spring MVC | `cosec-webmvc` | `PipelineServletFilter`（Servlet `Filter`，所有 URL） | `-9999` |
| Spring Cloud Gateway | `cosec-gateway` | `PipelineGatewayFilter`（`GlobalFilter`） | `HIGHEST_PRECEDENCE + 10` |

在两种 Web 栈上，CoSec 都在 Spring Boot 改写请求的过滤器之后运行，因此授权的就是将被执行的请求：隐藏方法过滤器（`spring.mvc.hiddenmethod.filter.enabled`，`-10000`）把带 `_method=DELETE` 的 `POST` 变成 DELETE，它先运行，CoSec 判定的就是这个 DELETE。你自己改写方法或路径的过滤器也必须排在 CoSec 之前：排在它之后，就改变了 CoSec 已经授权过的请求。在 Spring Cloud Gateway 上不存在这个问题：网关自己关闭了响应式隐藏方法过滤器（`spring.webflux.hiddenmethod.filter.enabled=false`，优先于其他所有属性来源），所以它从不改写所转发请求的方法。

每个适配器都需要它的模块、`cosec-cocache`（快照文档和令牌吊销都存放在 Redis 中）和 JWT 密钥；WebFlux 或 WebMvc 宿主还可以加载路由映射，没有它时请求按 HTTP 方法和路径判定（[路由映射](#route-maps)）。只读取网关转发的身份的服务一样都不需要（[网关之后的服务](#services-behind-the-gateway)）。依赖写法见[快速开始](../guide/quick-start.md#add-the-dependency)；下面只说明不同之处。

**Spring WebFlux。** 过滤器在事件循环上启动管道，不切换线程。真正挂起之后（例如一次 Redis 读取），请求在 `Dispatchers.Default` 上继续，绝不会留在客户端库的 I/O 线程上。

**Spring MVC。** Servlet 过滤器阻塞它的请求线程直到得出结果，这是常规的 Servlet 模型。它授权 `REQUEST` 分派，也就是客户端请求产生的那一次。容器对这个请求的其他分派不会再次授权：处理器发起的 `forward:` 或 include（目标按 CoSec 已放行的请求运行）、恢复它的 `ASYNC` 分派，以及渲染错误页的 `ERROR` 分派。这些分派都不会到达客户端自选的处理器，但转发到其他路径的处理器，等于自己决定了目标可以运行。

**Spring Cloud Gateway。** 类路径上有网关的 `GlobalFilter` 时，starter 注册 `PipelineGatewayFilter`，不注册 `PipelineWebFilter`。差异见[网关](#gateway)。

starter 在启动时检查适配器（STA-1）：缺少 `cosec-webmvc` 的 Spring MVC 宿主、缺少 `cosec-webflux` 的 WebFlux 宿主、缺少 `cosec-gateway` 的 Spring Cloud Gateway 宿主都无法启动，报错信息会给出制品名。即使 `cosec.enabled=false` 也会检查网关宿主，因为剥离客户端 `CoSec-Identity` 头的网关过滤器随 `cosec-gateway` 提供。各模块还需要什么，见[模块列表](../guide/introduction.md#modules)。所有 bean 创建完后，它还检查门本身：开启了 CoSec 的 Web 宿主如果三种过滤器一个都没注册（既没有该类型的 bean，也没有包着它的 `FilterRegistrationBean`），就无法启动（[信息](../operations/troubleshooting.md#startup-fails-on-a-missing-module)）。应用可以用同一种过滤器的自己的实例替换适配器的 bean；别的类型的过滤器不算门。

## 请求的处理过程 {#how-a-request-is-handled}

每个适配器把请求一次性读入 `HttpFacts`，交给 `Pipeline.evaluate`，后者以一个 `Outcome` 结束，出错时也一样。只有客户端已离开的请求没有结果：它被取消，什么也不写出。适配器只负责写出这个结果，自己从不做任何决策。

```mermaid
sequenceDiagram
    autonumber
    participant C as 客户端
    participant A as 适配器<br>(WebFlux、MVC、Gateway)
    participant P as Pipeline
    participant E as 引擎
    C->>A: HTTP 请求
    A->>P: evaluate(HttpFacts)
    P->>P: 规范化路径，读取 CoSec-* 参数，<br>解析路由
    P->>P: 认证，解析成员关系，<br>解析作用域，读取快照视图
    P->>E: evaluate(request, view)
    E-->>P: Permit、Deny 或 Indeterminate
    P->>P: 执行义务，映射为 Outcome
    P-->>A: Outcome
    alt 继续处理
        A->>A: 绑定安全上下文
        A->>C: 进入处理器或路由
    else 被拒绝
        A->>C: 状态码、响应头、problem+json 响应体
    end
```

1. 适配器收到请求。
2. 它读取方法、原始路径（不含 context path）、查询串、请求头、Cookie 和[客户端 IP](#client-ip-behind-proxies)，交给管道。
3. 管道对无法无歧义读取的路径或 `CoSec-*` 参数以 `400` 拒绝（[请求路径](#the-request-path)、[应用与空间](#app-and-space)），并把[路由](#route-maps)解析为动作和资源。
4. 它认证凭证（[认证](./authentication.md)），解析主体的成员关系，检查作用域，并读取请求所需的快照文档。
5. 引擎按[安全模型](../guide/security-model.md#evaluation-order)所述做出决策。
6. 返回 Permit、Deny 或 Indeterminate。
7. 执行 Permit 的限流义务（[限流](../policies/rate-limiting.md)），决策变成一个 `Outcome`（[响应与状态码](#responses-and-status-codes)）。
8. 管道把结果返回给适配器。
9. 对 Permit，适配器把安全上下文绑定到你的代码能读取的位置（[访问安全上下文](#accessing-the-security-context)）。
10. 请求继续进入你的处理器，或路由的下游服务。
11. 其他结果得到相应的状态码、响应头和 problem 响应体，永远不会到达你的处理器。

为什么只有一条决策路径，见[架构概览](../architecture/overview.md)。

**无论哪种服务器，每个适配器都这样读取。** Tomcat、Jetty 和 Reactor Netty（servlet 或 reactive）在少数地方交出的请求不同；适配器在所有这些服务器上都以同样的方式读取（`RealServerFactsParityTest`）：

- 一个请求头发送多次、无论大小写如何，就是它发送时的每个值，按顺序，各一次。
- 被双引号包住的 Cookie 值读作去掉引号的值（`q="v"` 即 `v`）：Tomcat 保留引号，其他服务器去掉。`authorization` Cookie 中的令牌两种写法读起来都一样。
- 后面什么都没有的 `?` 不算查询串，与没有 `?` 一样。

请求头和 Cookie 在管道需要时从服务器自己的请求中读取，而不是先复制一份。响应之后没有任何东西读取服务器的请求（`PIP-32`）：servlet 容器在响应写完后可能复用它的请求对象，Tomcat 会拒绝读取已回收的请求。比请求活得更久的东西带着它被决策时的内容：

- 决策事件，以及监听器从中保留的内容和由它生成的审计记录，以值而非视图的形式持有方法、路径、客户端地址和设备 id。
- 影子监听器的重放读取的是请求被决策时做好的请求头副本。
- 你的应用保留的安全上下文从值中给出它的主体、作用域、请求 id 和设备 id。请求期间用它做的检查，即使在你自己的线程上，也会在请求结束前复制它可能读取的请求头；请求结束后每个检查都会被拒绝（`PIP-26`）。

## 请求路径 {#the-request-path}

CoSec 授权的路径是应用内的请求路径：

| 适配器 | 路径 |
|---|---|
| Spring MVC | 去掉 Servlet context path（`server.servlet.context-path`）后的请求 URI。它保留 `DispatcherServlet` 的映射前缀：设置 `spring.mvc.servlet.path=/api` 时，`/api/admin/users` 按 `/api/admin/users` 授权。context path 按段去掉，不论客户端怎么写它（context path 为 `/app` 时，`/%61pp/orders` 是 `/orders`）；不以它开头的 URI 是 `400`（`PIP-20`）。 |
| WebFlux、Gateway | 应用内的路径，不含 `spring.webflux.base-path`。 |

在其他一切之前，`PathNormalizer` 会检查它。在所有适配器上，路径：

- **去掉 `;` 路径参数**，与 Spring 的路由方式一致：`/orders;jsessionid=1/42` 按 `/orders/42` 授权；
- **不解码**：未映射请求的资源就是收到的路径，包括百分号转义。模式如何匹配编码后的路径，见[策略语言](../policies/language.md)；
- **在认证之前以 `400` `invalid-request` 拒绝**的情况：去掉路径参数并解码一次之后，含有 `.` 或 `..` 段（包括编码后的 `;`）；含有格式错误的百分号转义；按收到时（百分号编码后）的长度超过 2048 个字符；或某一段解码后超过 256 个字符（按 UTF-16 单元计，即匹配器看到的样子）。因此 Servlet 容器会解析成 `/admin` 的 `/public/..;/admin` 会被拒绝，而 29 个汉字组成的段（编码后 261 个字符）不会：段的上限在任何文字下都相同，而路径的上限按收到的内容计，所以单个由汉字组成的段最多 227 个字符。`decodeAndParseSegments: false` 的模式按收到的原文读取各段，所以它不匹配任何按收到时含有超过 256 个字符的段的路径；
- **同样被拒绝**的情况：结尾之前含有空段（`//admin`、`/admin//x`，或去掉路径参数后变成 `//admin` 的 `/;x/admin`），含有编码后的分隔符（`%2F` 或 `%2f`），或者含有反斜杠（`\`、`%5C` 或 `%5c`）。模式把它们读成单独的段或某一段的一部分，所以 `/admin` 之下的 `DENY` 匹配不到它们，而会合并斜杠、解码分隔符或把 `\` 当作 `/` 的后端却按 `/admin/...` 提供服务。路径参数里的也一样（`/public;a%2F..%2Fadmin`）：它不属于被判定的路径，网关却仍会转发它；所以矩阵参数不能带编码后的 `/`，请编码两次，或放进查询串。编码两次的分隔符（`%252F`、`%255C`）只解码一次，成为文本，照常决定；
- **同样被拒绝**的情况：含有编码后的 `;`（`%3B`）或编码后的控制字符（`%00` 到 `%1F`、`%7F`），十六进制数字大小写均可，出现在路径任何位置，包括路径参数之内（`PIP-30`）。CoSec 把它们读成某一段里的文本，但网关之后先解码、再去掉路径参数的后端会把 `/admin%3Bx/users` 当作 `/admin/users` 提供服务，在 NUL 处截断或丢掉控制字符之后内容的后端又会提供另一个路径。`%25` 是段里的数据：`%253B` 只解码一次，成为文本 `%3B`，照常决定；结尾的 `.` 或空格也一样。未编码的控制字符同样被拒绝，尽管 CoSec 运行的服务器已经会在任何过滤器之前拒绝它。有的服务器自己也会拒绝其中一部分编码写法：Jetty 拒绝所有编码后的控制字符（以及 `%25`），Tomcat 拒绝 `%00`；
- **保留末尾的 `/`**：对 ALLOW 而言，`/admin/` 是一条独立的路径，与 Spring 的路由一致：写成 `/admin` 的模式不放行它，`/admin/**` 放行它。在拒绝方向上末尾的一个 `/` 不算数（`PIP-35`）：写在 `/orders/{id}` 上的 DENY 或限流规则也覆盖 `/orders/123/`，写在 `/orders/` 上的也覆盖 `/orders`，因为后端可能把两种写法当作同一条路径服务（非 strict 路由的 Express、Rails、ASP.NET Core、开启 `useTrailingSlashMatch` 的 Spring 5）。在有路由映射的宿主上，映射不上、换成另一种写法后能映射的路径（路由 `/orders/{id}` 时的 `/orders/123/`，或路由 `/orders/` 时的 `/orders`），在认证之前以 `400` `invalid-request` 拒绝：把它放在 `http` 命名空间里决策会绕过该路由的 DENY，而映射它又会放宽它的 ALLOW。以 `/` 结尾的路由照常加载。

## 路由映射 {#route-maps}

路由映射为服务的每条路由指定一个动作和一个类型化资源，策略因此可以说 `order/42` 上的 `order:read`，而不是 `GET /orders/42`。WebFlux 和 WebMvc 宿主加载 `cosec.authorization.routes.location` 中列出的路由映射（可用逗号分隔多个；未设置时不加载）：

```json
{
  "service": "order",
  "routes": [
    { "method": "GET",  "path": "/orders/{orderId}",        "action": "order:read",   "resource": "order/{orderId}" },
    { "method": "POST", "path": "/orders/{orderId}/cancel", "action": "order:cancel", "resource": "order/{orderId}" }
  ]
}
```

- 路由匹配方法与其 `method` 完全相同、路径匹配其 `path` 模式的请求；`HEAD` 请求取 `HEAD` 路由，没有时取 `GET` 路由，因为服务器用 `GET` 的处理器响应 `HEAD`（`PIP-18`）。资源模板中的 `{变量}` 取自路径的捕获值。
- 没有路由匹配的请求保留动作 `http:<METHOD>`（`HEAD` 请求为 `http:GET`）和资源 `http:path:<path>`。针对 `service:verb` 动作的语句永远覆盖不到它：没有任何路由会退回通配符。反过来也一样：`http:` 上的语句或限流规则永远覆盖不到已映射的请求，平台写的也不例外（[按业务动作授权](../scenarios/route-maps.md)）。
- 路由映射要么整体加载，要么不加载。位置不存在、文件格式错误（未知或缺失的字段、重复的 key、类型错误的值）、文件没有路由、路由格式错误，或者两条路由可能匹配同一个请求（方法相同且路径不能证明互斥），都会使启动失败并指出位置。
- 该配置项未设置时宿主不加载路由映射，除非 `classpath:cosec-routes.json` 存在：这时启动失败，直到配置项指明该文件，或设为空值以明确不使用路由映射。启动日志会写明加载的每份映射、它的服务和路由条数，或者没有映射。
- 为空或含有 `/`（解码后的 `%2F`）的捕获值不能作为类型化资源 id 的一段：请求以 `400` `invalid-request` 拒绝，绝不会被当作另一个资源求值。

代码中的检查（[代码中的权限检查](./checks.md)）不应用路由映射：它决策传给它的动作和资源，因此即使某条路由映射了该请求，`check(security, "http:POST", path)` 也按 `http:POST` 决策。要检查已映射的路由，用它的动作和类型化资源（[检查与已映射的路由](./checks.md#a-check-and-a-mapped-route)）。

Spring Cloud Gateway 宿主不加载路由映射：每个网关请求都位于 `http` 命名空间。

使用 `cosec-openapi`、springdoc 和 Spring Boot Actuator 时，端点 `cosecServiceGenerator/routes` 根据 springdoc 扫描到的 OpenAPI 文档生成路由映射，`cosecServiceGenerator/app` 生成对应的、通过控制面发布的应用文档（[角色权限](../policies/role-permissions.md)）。

## 响应与状态码 {#responses-and-status-codes}

每个状态码都来自管道中的 `StatusMapping`；适配器只负责把它写进响应。只有 Permit 的请求才会进入你的处理器。

| 状态码 | problem 类型 | 何时出现 |
|---|---|---|
| `200`（继续处理） | 无，由处理器回应 | 决策为 Permit，且每条限流义务都还有许可。 |
| `400` | `invalid-request` | 路径无法无歧义地读取（[请求路径](#the-request-path)）、方法含小写字母（`PIP-18`）、某个 `CoSec-*` 参数的值相互冲突（[应用与空间](#app-and-space)），路由捕获了不能作为资源 id 段的值（[路由映射](#route-maps)），或某个请求头以不同的值发送而请求所依据的文档读取它，无论读取它的语句效果是什么（[请求头](../policies/language.md#headers)、`PIP-12`）。引擎根本看不到这个请求。在网关之后：无法读取的 `CoSec-Identity`（[网关之后的服务](#services-behind-the-gateway)）。 |
| `401` | `unauthorized` | Deny，且调用方是匿名的：没有凭证。包括作用域被拒绝，例如声明了 `CoSec-Space-Id` 的匿名请求。 |
| `401` | `token-invalid` | Deny，且凭证因无效被拒绝：令牌校验不通过，或 API key 未知、已停用或已过期。在网关之后：版本未知、来自未来或没有凭证有效期的 `CoSec-Identity`。 |
| `401` | `token-expired` | Deny，且令牌已过期。在网关之后：`CoSec-Identity` 或其凭证过旧。 |
| `401` | `token-revoked` | Deny，且该令牌或其主体的全部令牌已被吊销。 |
| `403` | `forbidden` | Deny，且调用方已认证：显式 DENY、隐式拒绝或平台边界。 |
| `403` | `scope-rejected` | 调用方已认证，且作用域被拒绝：凭证声明了与宿主不同的应用，或宿主有应用而凭证未声明，或声明的应用不能作为应用 id；主体在声明的空间中没有角色；或声明的空间是 `*`，或空间 id 以 `(` 开头（两者都归 CoSec 所有）。 |
| `429` | `too-many-requests` | Permit，但某条匹配的[限流规则](../policies/rate-limiting.md)已没有许可。 |
| `503` | `unavailable` | 无法做出决策：Indeterminate；认证器或成员关系提供者失败或超时；快照源失败；严格的限流规则无法计数；Permit 时某个 REQUIRED 决策监听器失败；只有 break-glass 放行却没有 REQUIRED 监听器；或超过了 `cosec.pipeline.timeout`。 |
| `500` | `internal-error` | 未被建模的异常：CoSec 的缺陷。在网关上，还包括身份无法转发的 Permit（[转发身份](#forwarding-the-identity)）。 |

被拒绝的凭证不是错误。请求按匿名主体求值：Permit 照常继续（公开路径带着过期令牌也能访问），只有 Deny 才会指出凭证的问题。显式拒绝和隐式拒绝都是 `forbidden`（或 `unauthorized`），因此响应永远不会告诉调用方某条 DENY 存在。为什么出错时拒绝，见[失败即拒绝](../guide/security-model.md#fail-closed)；各状态码的常见原因见[故障排查](../operations/troubleshooting.md)。

### problem 响应体 {#problem-bodies}

每个不继续处理的响应都带有 RFC 9457 响应体，内容类型为 `application/problem+json`：

```json
{"type":"https://cosec.ahoo.me/problems/forbidden","title":"Forbidden","status":403,"code":"FORBIDDEN","requestId":"0ef3c9d2a4b14d7e","traceId":"4bf92f3577b34da6a3ce929d0e0e4736"}
```

| 成员 | 内容 |
|---|---|
| `type` | `https://cosec.ahoo.me/problems/<slug>`，对应上表的每一行。 |
| `title` | `Invalid Request`、`Unauthorized`、`Token Invalid`、`Token Expired`、`Token Revoked`、`Forbidden`、`Scope Rejected`、`Too Many Requests`、`Service Unavailable`、`Internal Server Error`。 |
| `status` | HTTP 状态码。 |
| `code` | slug 的大写下划线形式：`INVALID_REQUEST`、`UNAUTHORIZED`、`TOKEN_INVALID`、`TOKEN_EXPIRED`、`TOKEN_REVOKED`、`FORBIDDEN`、`SCOPE_REJECTED`、`TOO_MANY_REQUESTS`、`UNAVAILABLE`、`INTERNAL_ERROR`。 |
| `requestId` | 与 `CoSec-Request-Id` 响应头的值相同。 |
| `traceId` | 追踪 id，仅当适配器处捕获到追踪时出现。 |

成员总是按这个顺序出现，响应体不含任何其他内容：没有策略、语句、绑定、原因或异常信息。它由一个手写的编码器（`ProblemEncoder`）写出，因此无论宿主的 JSON 配置如何，三个适配器写出的字节都相同。响应体是 ASCII：请求 id 中的所有非 ASCII 字符和控制字符都会被转义。这套词汇也以 `schema/8.0/problem.schema.json` 发布。

有自己的 problem 目录的宿主框架，可以用一个 `ProblemRenderer` bean 改为渲染这个响应体（`PIP-34`，[Problem 渲染器](../architecture/extending.md#problem-renderer)）：在三个适配器和 starter 提供的登录路由后面都一样。状态码和头仍是 CoSec 的，失败的渲染器会被这个响应体替代。请保留这里的 `type` 和 `code`，否则 CoSec 自己的客户端读不懂这些拒绝（[客户端](./clients.md#a-host-that-renders-its-own-problems)）。

### 响应头 {#response-headers}

- **`CoSec-Request-Id`**，出现在每个结果上，包括 `400`：如果调用方自己发送的 `CoSec-Request-Id` 请求头是一个普通 id（1 到 64 个 `A-Z a-z 0-9 . _ -` 字符），就用它，否则生成一个。网关会把它转发给下游。
- **`RateLimit-Limit`、`RateLimit-Remaining`、`RateLimit-Reset`**，在匹配的限流规则被计数时出现：继续处理的响应上（取剩余许可最少的规则）以及 `429` 上。`429` 还带有 `Retry-After`。它们的取值见[响应与响应头](../policies/rate-limiting.md#responses-and-headers)。
- `503` 从不带 `Retry-After`。

## 应用与空间 {#app-and-space}

客户端通过请求头发送 `CoSec-*` 参数。同名查询参数不会被读取：URL 中的作用域会进入访问日志和 `Referer` 头。

| 参数 | 含义 | 条件中的读取方式 |
|---|---|---|
| `CoSec-Space-Id` | 应用中的空间。仅当主体在该空间有角色时接受；为空表示默认空间。 | `scope.space`（以及该空间中的角色 `scope.roles`） |
| `CoSec-Device-Id` | 调用方的设备。除非策略或黑名单读取它，否则仅供参考。 | `environment.device` |
| `CoSec-Request-Id` | 仅限请求头：请求 id（[响应头](#response-headers)）。 | |

在代码中，这些请求头的名字是 `CoSecParameters.SPACE_ID`、`DEVICE_ID` 和 `REQUEST_ID`（`me.ahoo.cosec.runtime.http`），供你自己发送或转发它们的客户端或过滤器使用。

客户端不声明请求属于哪个应用：`scope.app` 来自凭证和宿主（[应用](./authentication.md#apps)）。

读取规则：

- 请求头名称匹配时忽略大小写。
- 同一参数可以发送多次，只要所有值都相同。所有值都为空白（空字符串，或只有 ASCII 空白字符）时，视为没有发送该参数。
- 两个不同的值会让请求有歧义：管道和你的处理器可能读到不同的作用域。这样的请求以 `400` `invalid-request` 拒绝。空白值与非空白值同时出现也算不同：读到空白值的处理器会处在默认空间。空白只指 ASCII 空白字符，因此由 Unicode 空格组成的值（例如不换行空格，`trim()` 会保留它）是一个值。
- 永远不读取请求体：授权过滤器不读取请求体。

`ScopeResolver` 如何检查应用和空间，以及客户端因此能控制什么，见[信任边界](../guide/security-model.md#trust-boundaries)。令牌如何携带 `role@space` 见[角色与空间](./authentication.md#roles-and-spaces)，角色绑定如何限定到应用和空间见[角色权限](../policies/role-permissions.md)。请从[安全上下文](#accessing-the-security-context)读取已校验的作用域，而不是读请求头：请求头只是客户端的声明。

## 访问安全上下文 {#accessing-the-security-context}

对继续处理的请求，适配器绑定一个根据管道结果构建的 `SecurityContext`（`me.ahoo.cosec.api.context`）。被拒绝的请求永远不会到达你的处理器。它的 `principal` 是 `CoSecPrincipal`（`me.ahoo.cosec.api.principal`），`scope` 是 `SecurityScope`（`me.ahoo.cosec.api.context`）。要让被测处理器拿到这样的上下文，见[测试你的应用](../policies/testing.md#testing-your-application)。

| 成员 | 内容 |
|---|---|
| `principal.id` | 主体；匿名调用方为 `(0)`。 |
| `principal.authenticated` | 主体是否由凭证证明。 |
| `tenantId` | 作用域的租户：主体的租户，匿名调用方为 `(0)`。 |
| `principal.attributes` | 凭证的属性（令牌的 `attributes` 声明；API key 则有 `apiKeyId`）。在网关之后：转发来的 `claims`。 |
| `scope.appId`、`scope.spaceId`、`scope.roles` | `ScopeResolver` 校验后的作用域：应用、空间（默认空间为空）以及该空间中的角色，用裸名称表示（`editor`，而不是 `editor@team-a`）。主体在其他空间中的角色和附加给它的策略不在上下文中。 |
| `forwardedIdentity` | 在网关后面时为网关的请求 id 和调用方凭证的 id；否则为 null。 |
| `requestId` | CoSec 在审计记录、span 和 problem 响应中使用的请求 id：客户端发送了可接受的 `CoSec-Request-Id` 时就是它，否则是 CoSec 生成的 id，任何请求头里都没有。 |
| `deviceId` | 客户端在 `CoSec-Device-Id` 中声明的设备，未声明时为空。由客户端声明：CoSec 只检查其形式（只能有一个值，否则 `400`），所以它不能证明是哪台设备。 |

上下文是只读的：应用设置的任何内容都不会影响决策。下面的每个读取入口都只返回 CoSec 管道构造的上下文（`PIP-27`）：应用的过滤器或某个库放在 exchange、Reactor 上下文或 Servlet 请求中 `SecurityContext.KEY` 下的其他任何东西，都读作没有上下文，绝不会被当作已认证的调用者。

**WebFlux 和网关**：从 exchange 属性中读取，或从请求的 Reactor 上下文中读取。

**请求的 `java.security.Principal`** 在三个栈上都是：当且仅当 CoSec 认证了请求时，它才是 CoSec 的（`PIP-28`）：

- **CoSec 认证了的请求**携带 CoSec 的主体，与上下文的 `principal` 是同一个对象：WebFlux 和网关上是 `exchange.getPrincipal()`，Spring MVC 上是 `getUserPrincipal()`（`getRemoteUser()` 是它的 id），两者上都可以用 `java.security.Principal` 处理器参数。它替换容器或前面的过滤器已设置的任何东西，因为是 CoSec 决策了这个请求。
- **CoSec 视为匿名的请求**不携带 CoSec 的主体：请求原有的保持原样。

在把 CoSec 与 Spring Security 或容器登录一起使用的主机上，CoSec 视为匿名的请求上的 principal 是另一层的用户，不是 CoSec 的：CoSec 对调用方所知道的是 `SecurityContext`，应读取的就是它（`principal.authenticated`、`principal.id`）。在 Spring MVC 上，对 CoSec 认证了的请求，`isUserInRole` 返回 `false`，`getAuthType()` 返回 `null`：CoSec 的角色按空间划分，不是容器的角色，而容器的角色会是另一个用户的。通过 `SecurityContext` 和检查向 CoSec 询问角色（[代码中的权限检查](./checks.md)），而不是通过 `isUserInRole`。异步请求的 ASYNC 分派上同样有这个主体；容器在请求结束之后渲染的错误页不携带 CoSec 的主体。

```kotlin
import me.ahoo.cosec.webflux.ReactiveSecurityContexts.requireSecurityContext
import me.ahoo.cosec.webflux.ServerWebExchanges.securityContextOrNull

fun currentUser(): Mono<String> =
    Mono.deferContextual { context -> Mono.just(context.requireSecurityContext().principal.id) }

// 手头有 exchange 时；CoSec 没有处理该请求时为 null
val securityContext = exchange.securityContextOrNull()
```

两个栈上的每个读取入口都有两种形式，名字说明是哪一种（UA-7）：`requireSecurityContext()` 在 CoSec 没有处理该请求时抛出 `IllegalStateException`，说明该怎么做（注册过滤器）以及还能从哪里读取上下文；`securityContextOrNull()` 返回 `null`，调用方必须把它当作“没有上下文”，绝不能当作“没有限制”。读取入口是 `ReactiveSecurityContexts`（Reactor `ContextView`）、`ServerWebExchanges`（exchange）、`ServletRequests`（Servlet 请求）和 `CoSecSecurityContextHolder`（请求线程），都带 `@JvmStatic`，供 Java 调用：`ServletRequests.requireSecurityContext(request)`。

**网关过滤器与负载均衡器。** 在运行于 `PipelineGatewayFilter` 之后的自定义 `WebFilter` 或 Spring Cloud Gateway `GatewayFilter` 中（[过滤器顺序](#filter-order)），使用 `ServerWebExchanges.securityContextOrNull()` 或 `requireSecurityContext()` 读取已校验的安全上下文（绑定的属性在 `exchange.mutate()...build()` 之后仍然保留）。在 Spring Cloud LoadBalancer 扩展（`ReactorServiceInstanceLoadBalancer`）中，`ReactiveLoadBalancerClientFilter` 会把 `exchange.attributes` 传入 `RequestData`；请使用 `ServerWebExchanges.securityContextOrNull(requestData.attributes)`（Kotlin 中为 `requestData.attributes.securityContextOrNull()`）从内存直接读取已校验的安全上下文，而不要使用原始强转 `requestData.attributes[SecurityContext.KEY] as? SecurityContext`。该入口零解码请求头，并强制执行与从 exchange 读取时相同的 `PIP-27` 信任来源校验，拒绝任何被放入 `SecurityContext.KEY` 下的伪造或手工构造的 `SecurityContext`：

```kotlin
import me.ahoo.cosec.webflux.ServerWebExchanges.securityContextOrNull

val securityContext = requestData.attributes.securityContextOrNull()
```

**Spring MVC**：在处理器中声明一个 `SecurityContext` 参数。starter 注册了它的解析器（`SecurityContextArgumentResolver`），它从请求中读取上下文，所以在各种处理器中（阻塞的、`suspend` 的、异步的），这个参数都是处理器自己那个请求的上下文。CoSec 没有处理该请求时，可空的参数为 null。参数的类型就是 `SecurityContext` 本身：你自己的子类型的参数交给你自己的解析器。

```kotlin
@GetMapping("/orders/{id}")
suspend fun order(@PathVariable id: String, security: SecurityContext): Order = orders.find(security.tenantId, id)
```

在其他地方，从 Servlet 请求中读取；在请求线程上的阻塞代码中，也可以从绑定到线程的持有者中读取：

```kotlin
import me.ahoo.cosec.webmvc.CoSecSecurityContextHolder
import me.ahoo.cosec.webmvc.ServletRequests.securityContextOrNull

val securityContext = httpServletRequest.securityContextOrNull()
// 仅限请求线程上的阻塞代码
val securityContext = CoSecSecurityContextHolder.requireSecurityContext()
```

持有者是一个 thread-local，过滤器为请求所在的线程绑定它，并在请求完成时清除。`suspend` 处理器不是阻塞代码：Spring 在 `Dispatchers.Unconfined` 上运行它，所以挂起之后，由哪个线程恢复它，它就在哪个线程上继续，而那个线程可能正在服务另一个请求（共享的 `Mutex`、`Channel` 或延迟值，单飞的缓存加载）。因此持有者是：

- **被恢复的**：classpath 上有 Micrometer 的 `io.micrometer:context-propagation` 并设置了 `spring.reactor.context-propagation=auto` 时，Spring 每次恢复都会连同它的其他 thread-local 一起恢复持有者；
- **未绑定的**：其他情况下，处理器运行之前就解绑（`PIP-22`）：`requireSecurityContext()` 会立即失败，不论在挂起之前还是之后，消息会指出应使用参数；`securityContextOrNull()` 为 `null`，调用方必须把它当作“没有上下文”，绝不能当作“没有限制”。处理器之后在该请求的线程上运行的代码同样看不到它：其他拦截器的 `postHandle` 和 `afterCompletion`，以及过滤器链返回之后的过滤器。还剩一种情况：在一个处理器是阻塞的请求的线程上恢复的 `suspend` 处理器，会在那里看到**那个请求的**上下文，所以只在这样的恢复之后、从不在挂起之前读取持有者的代码，会读到另一个请求的主体。

启动日志中以 `CoSecSecurityContextHolder in suspend handlers` 开头的一行说明宿主属于哪一种。异步处理器（`Callable`、`DeferredResult`）和你自己启动的线程看不到持有者，消息相同。在这些情况下，都请使用参数或请求。

这个上下文正是 `AuthorizationChecker` 接受的上下文，用于在请求进行期间询问同一主体能否做别的事：适配器结束请求之后，对它的上下文的检查为 `false`（[代码中的权限检查](./checks.md#how-a-check-relates-to-the-request-pipeline)，`PIP-26`）。它是管道为该请求解析出的结果，从不会因吊销或角色变化而被重新检查，所以不要保存它，也不要把它交给请求之后运行的工作（[不是请求的工作](./checks.md#work-that-is-not-the-request)）。在 Spring MVC 上，过滤器只接管 REQUEST 分派：错误页在请求结束之后的 ERROR 分派中渲染，它仍读得到上下文，但在那里对它的每次检查都为 `false`。

## 代理后的客户端 IP {#client-ip-behind-proxies}

策略、限流键、黑名单和审计事件看到的客户端 IP 是 `environment.ip`。CoSec 只读取它一次，且只从它信任的一方读取（`PIP-16`）；
读取方式取决于服务器是否已经解析了转发头：`server.request.header.forwarded.strategy`（或已弃用的前身
`server.forward-headers-strategy`，其 `native` 即 `web-server`），Spring Boot 在 Kubernetes、Cloud Foundry、Heroku
以及它识别出的其他云平台上会自行设为 `web-server`。启动日志中以 `(PIP-16)` 结尾的一行说明了采用的读取方式。

| 服务器与策略 | 客户端 IP 的来源 | `cosec.authorization.remote-ip.max-trusted-index` |
|---|---|---|
| 任意服务器，没有策略（`none`，云平台之外的默认值） | `X-Forwarded-For` 右侧数起该位置的条目；没有该请求头时用连接的对端 | 宿主前面的代理数量（默认 `1`）；`0` 只读取对端 |
| Tomcat，`web-server`（设置了 `server.tomcat.remoteip.remote-ip-header` 或 `protocol-header` 时也是） | Tomcat 的 `RemoteIpValve` 解析出的地址；CoSec 不再读取该请求头 | 不要设置：Tomcat 信任的代理由 `server.tomcat.remoteip.internal-proxies` 和 `trusted-proxies` 配置。设置它会导致启动失败 |
| Reactor Netty 或 Jetty，`web-server` | `X-Forwarded-For` 右侧数起该位置的条目，绝不使用服务器从客户端可写的请求头里取出的地址；没有该请求头时地址未知 | 至少为 `1`；`0` 会导致启动失败 |
| `framework`，或会改写请求的 `ForwardedHeaderFilter`、`ForwardedHeaderTransformer` bean | 启动失败：Spring 的过滤器把客户端所写的最左侧条目作为远端地址 | |
| CoSec 无法判断的服务器上的 `web-server`，例如部署在外部容器中的 war | 启动失败：设置 `server.request.header.forwarded.strategy=none` 和该索引 | |

从右侧数起的那一条是你最外层代理追加的，因此客户端写在该请求头左侧的值永远不会被使用。条目数少于该值时，使用最左侧的条目。
多行 `X-Forwarded-For` 按收到的顺序视为一个列表，因此客户端自己写的那一行位于你的代理那一行的左侧。没有该请求头的请求使用连接的对端；在 `native` 下的 Reactor Netty 或 Jetty 上则没有地址。
带端口、方括号或 zone 的条目（`192.0.2.1:8080`、`[2001:db8::1]:443`、`fe80::1%en0`）按其中的地址读取。不是地址的条目（`unknown`）使 `environment.ip` 取不到：读取它的 DENY 返回 `503`，黑名单也无法为它查询（`PIP-17`）。服务器不报告对端时（例如监听 Unix 域套接字的 Reactor Netty），读到的同样是 `unknown`，而不是空地址：每个请求都有对端，服务器不报告就是读不到，因此按地址的 DENY 或黑名单返回 `503`，而不是被跳过，三个适配器一致。这样的主机只有在写 `X-Forwarded-For` 的代理之后、并把该索引设为 `1` 或更大时，才能按地址决策。IP 永远不会通过反向 DNS 解析。

CoSec 只读取 `X-Forwarded-For`。它前面的代理必须向该请求头追加，或覆盖它；只写 `Forwarded`（RFC 7239）、却把客户端的
`X-Forwarded-For` 原样转发的代理，会让客户端自选地址，所以要把它配置为覆盖或删除 `X-Forwarded-For`。在客户端可直接访问的宿主上，
请把该索引设为 `0`（且不设策略），否则客户端可以在该请求头里写入任意地址。没有写这个配置项时，说明读取方式的启动日志会指出默认值 `1` 正在生效，以及它的风险。

## 请求属性 {#request-attributes}

除了凭证、作用域、动作和资源，条件还可以读取 HTTP 请求携带的内容（`http.header.<name>`、`http.origin`、`http.referer` 及其主机），它们由客户端写入；以及**请求属性** `request.attributes.<name>`，它们由适配器设置，客户端无法设置。网关过滤器会设置 `request.attributes.cosec.audit.routeId`，即匹配到的路由 id；还会设置 `request.attributes.cosec.identity.forward`：在[接收身份](#forwarding-the-identity)的路由上为 `true`，在其他路由上为 `false`。属性名称，以及多次发送的请求头如何读取，见[策略语言](../policies/language.md)；其中哪些由客户端控制，见[信任边界](../guide/security-model.md#trust-boundaries)。

请求本身不携带的信息，由 `AttributeProvider` Bean 以**外部属性** `ext.<provider>.<name>` 提供，并且只在候选语句读取时才获取（[外部属性缺失](../guide/security-model.md#missing-external-attributes)）。内置的外部属性：

| 属性 | 由谁添加 | 值 |
|---|---|---|
| `ext.ip2region.country`、`.province`、`.city`、`.isp` | `cosec-ip2region`，需开启 `cosec.ip2region.enabled`（默认开启） | 客户端 IP 的归属地，来自内嵌的 [ip2region](https://github.com/lionsoul2014/ip2region) 数据库：IPv4 的随附，IPv6 的来自 `cosec.ip2region.ipv6-location`。没有数据库覆盖的地址（没有 IPv6 数据库时的 IPv6 地址，或不是地址）是取不到；数据库不知道的字段（私有地址的国家）是缺失。 |
| `ext.blacklist.principal`、`.ip`、`.device` | 你的 `BlacklistAttributeProvider` Bean | 请求是否被拦截（[黑名单](../guide/security-model.md#blacklist)）。 |

```json
{ "eq": ["ext.ip2region.country", "中国"] }
```

地域封锁是针对这些属性的 DENY，至于无法定位的地址如何处理，由作者决定。写成 `DENY when country in [...]` 时，数据库不知道国家的客户端（私有地址）不会被封锁，完全无法定位的客户端（没有 IPv6 数据库时的 IPv6 地址）使请求返回 `503`，绝不会被放行。若要封锁名单之外的所有人，把 DENY 写成 `not in [允许的国家]`，缺失的国家也会匹配；若要放行无法定位的客户端，把 DENY 标为 `onMissing: nomatch`（[缺失的外部属性](../guide/security-model.md#missing-external-attributes)）。

要添加自己的外部属性，声明一个 `AttributeProvider` Bean（[扩展 CoSec](../architecture/extending.md)）。

## CORS {#cors}

CoSec 自己不设置任何 `Access-Control-*` 头。浏览器客户端需要应用自己配置 CORS，而配置在哪里，决定了浏览器看到什么。
预检请求是不带凭证的 `OPTIONS` 请求，所以在没有更多配置时，管道把它按动作 `http:OPTIONS`、匿名调用方来判定：除非有语句让匿名调用方做这件事，否则是 `401`。
在 Spring MVC 和 WebFlux 上，应用自己的 CORS 配置（`@CrossOrigin`、`addCorsMappings`）运行在处理器映射中，位于 CoSec 的过滤器之后，
所以默认情况下它没有机会回答预检请求。**应用声明了 `CorsConfigurationSource` bean 时，启动器会在 CoSec 之前注册一个 CORS 过滤器**
（`STA-5`，见下），预检请求随即被回答，不再被判定。

| 栈 | 没有 `CorsConfigurationSource` bean 时的 CORS 处理 | 预检请求 | 被拒绝请求的 CORS 头 |
|---|---|---|---|
| Spring MVC | 在 `DispatcherServlet` 中，位于 CoSec 之后 | 由 CoSec 判定：`http:OPTIONS`，匿名时为 `401` | 没有：浏览器读不到问题体 |
| WebFlux | 在处理器映射中，位于 `PipelineWebFilter` 之后 | 与 MVC 一样，由 CoSec 判定 | 没有 |
| 网关 | `spring.cloud.gateway.server.webflux.globalcors`，路由匹配时，在网关过滤器之前 | 由网关回应，从不判定 | 在 CoSec 回答之前加上 |

浏览器能接受什么，在 Tomcat（MVC）和 Reactor Netty（WebFlux）上用一个预检请求和一个跨域 `GET` 试过：

| 配置 | 预检请求 | 被拒绝的请求（`401`） |
|---|---|---|
| 什么都没有 | `401`，没有 CORS 头：浏览器拦下请求 | 没有 CORS 头 |
| 一条让任何人做 `http:OPTIONS` 的语句，**没有** CORS 配置 | `200`，但**没有** `Access-Control-*` 头：浏览器同样拦下 | 没有 CORS 头 |
| 该语句加上 Spring 自己的 CORS 配置 | `200` 并带这些头，通过 CoSec 之后由 Spring 回答 | 仍然没有：只有被许可的请求带这些头 |
| **一个 `CorsConfigurationSource` bean**（启动器的过滤器），或任何在 CoSec 之前的 CORS 过滤器 | `200` 并带这些头，任何路径都一样，既不被判定，也不会到达 CoSec 或处理器 | 同样带 CORS 头，脚本能读到这个 `401` 和它的 problem |

允许 `http:OPTIONS` 的语句只是让预检请求通过 CoSec：它不是 CORS 配置，仍然需要别的东西来设置这些头。CoSec 之前的过滤器，是同时服务预检请求和拒绝响应的做法，
各个栈上的安排是一样的：

- **Spring MVC 和 WebFlux，用启动器：** 声明所在栈的 source，这个 bean 就是开关（没有属性）。WebFlux 上是
  `org.springframework.web.cors.reactive.CorsConfigurationSource`，Spring MVC 上是 `org.springframework.web.cors.CorsConfigurationSource`；
  Spring MVC 自己的 `HandlerMappingIntrospector` 也是一个，但不算。启动器注册顺序为 `999` 的 `OrderedCorsWebFilter`，正好在 `PipelineWebFilter`
  （`1000`）之前；或者在 CoSec 的 servlet 过滤器前一位注册 `CorsFilter`（顺序 `-10000`，与 Boot 的 hidden-method 过滤器同位，后者只作用于 `POST`）。
  应用自己声明了 `CorsFilter` 或 `CorsWebFilter` 时，启动器不注册：那一个由应用自己排顺序。

```kotlin
@Bean
fun corsConfigurationSource(): CorsConfigurationSource = UrlBasedCorsConfigurationSource().apply {
    registerCorsConfiguration("/**", CorsConfiguration().apply {
        allowedOrigins = listOf("https://app.example")
        allowedMethods = listOf("GET", "POST", "PUT", "DELETE")
        allowedHeaders = listOf("Authorization", "Content-Type", "CoSec-Device-Id", "CoSec-Space-Id", "CoSec-Request-Id")
        exposedHeaders = listOf("CoSec-Request-Id", "RateLimit-Limit", "RateLimit-Remaining", "RateLimit-Reset", "Retry-After")
    })
}
```

- **网关：** `globalcors`，网关在自己的过滤器之前应用它。

过滤器对管道意味着什么（`STA-5`）：

- **预检请求**（带 `Origin` 和 `Access-Control-Request-Method` 的 `OPTIONS`）仅凭 source 由过滤器回答，不被判定：策略、限流、黑名单、审计、判定事件和指标都看不到它。
  没有 `Access-Control-Request-Method` 的 `OPTIONS` 不是预检请求，照旧被判定。
- **不是预检的请求**照旧被判定，每个响应（包括拒绝）都带 CORS 头。source 不允许的 origin 由过滤器在管道之前用一个普通的 `403` 拒绝：没有 problem 体、
  没有 `CoSec-Request-Id`、没有判定事件。
- **`@CrossOrigin` 和 `addCorsMappings`** 作用于预检之后的那个请求，不作用于预检请求：把浏览器会用到的每个 origin、方法和请求头都写进这个 bean。
- **没有这个 bean** 时什么都不变：不注册过滤器，第一张表就是描述。

过滤器背后的配置要允许客户端发送的请求头（`Authorization`、`Content-Type`、`CoSec-Device-Id`、`CoSec-Space-Id`、`CoSec-Request-Id`），并暴露客户端要读的响应头
（`CoSec-Request-Id`、`RateLimit-Limit`、`RateLimit-Remaining`、`RateLimit-Reset`、`Retry-After`）：浏览器只把 CORS 安全响应头和被暴露的响应头交给脚本。
客户端一侧见[构建客户端](./clients.md#cors)。

下面的场景判定表中第二行的语句，以及没有它的文档：

<<< @/examples/clients/scenarios/a-preflight-is-permitted-where-a-statement-says-so.json [scenarios/a-preflight-is-permitted-where-a-statement-says-so.json]

<<< @/examples/clients/scenarios-closed/a-preflight-is-denied-without-a-statement.json [scenarios-closed/a-preflight-is-denied-without-a-statement.json]

## 网关 {#gateway}

在 Spring Cloud Gateway 上，`PipelineGatewayFilter` 在任何路由过滤器运行之前授权请求。它与 WebFlux 过滤器有三点不同：

- 它只作用于网关路由：没有路由匹配的请求，以及网关自己的 actuator 端点，都不经 CoSec 授权，因此在应用端口上暴露了 `health` 以外 actuator 端点的网关无法启动（[网关上的 actuator](#actuator-on-a-gateway)）；
- 它不加载路由映射，因此每个请求都是 `http:path:<path>` 上的 `http:<METHOD>`（`HEAD` 为 `http:GET`）；
- 它把结果中的 `CoSec-Request-Id` 转发给下游服务，替换客户端发送的任何值，使后端日志与网关共享同一个请求 id。Permit 时它还把校验过的身份转发给接收身份的路由（[转发身份](#forwarding-the-identity)），并且除非设置了 `cosec.gateway.identity.forward-authorization=true`，它会移除客户端的凭证，无论它在请求头、查询参数还是 cookie 中。

**路由的应用。** 路由元数据 `cosec-app-id` 指定该路由上请求所属的应用，优先于 `cosec.authorization.scope.app-id`：在这条路由上，声明了其他应用或未声明应用的凭证被拒绝（`403` `scope-rejected`），属于路由应用的凭证获得该应用的角色绑定和 DENY（[应用](./authentication.md#apps)）。一个网关面向多个应用时，为每条路由指定它的应用；原因见[信任边界](../guide/security-model.md#trust-boundaries)。它的值必须是字符串：数字、布尔值、列表或映射不会按其文本读取，因此名为 `2024` 的应用要写成 `cosec-app-id: "2024"`。`cosec-app-id` 不是字符串、或不是合法应用 id 时，该路由的每个请求都会失败（`500`）。

```yaml
spring:
  cloud:
    gateway:
      server:
        webflux:
          routes:
            - id: billing
              uri: lb://billing
              predicates:
                - Path=/billing/**
              metadata:
                cosec-app-id: billing
```

网关后面的服务要么信任网关转发的身份（[网关之后的服务](#services-behind-the-gateway)），要么运行自己的管道并再次校验令牌（[网关之后](./authentication.md#behind-a-gateway)）。

**开箱即用的网关。** `cosec-gateway-server` 是一个集成了 CoSec、从 Redis 读取文档的 Spring Cloud Gateway 应用，以容器镜像发布：

```bash
docker run -p 8080:8080 -e SPRING_DATA_REDIS_URL=redis://redis:6379 -e COSEC_JWT_SECRET=... ahoowang/cosec-gateway:<version>
```

镜像同时以 `ghcr.io/ahoo-wang/cosec-gateway` 发布。请先发布它的平台文档（[快速开始](../guide/quick-start.md#publish-the-platform-document)）；在此之前每个经路由的请求都是 `503`。路由和 CoSec 通过标准 Spring 配置设置；镜像读取 `config/application.yaml`，默认值在 jar 中，见 [`application.yaml`](https://github.com/Ahoo-Wang/CoSec/blob/main/platform/gateway-server/src/main/resources/application.yaml)；挂载的 `config/application.yaml` 被追加读取并逐 key 覆盖。Kubernetes 的 Kustomize 清单在 [`k8s/`](https://github.com/Ahoo-Wang/CoSec/tree/main/k8s) 中：用于试用 CoSec 的 `dev` overlay，和作为起点的 `production` overlay（[Kubernetes](../operations/deployment.md#kubernetes)）。镜像把 actuator 放在管理端口（`8081`：`health` 和 `prometheus`），从不放在网关的端口上，探针 `/livez` 和 `/readyz` 在网关自己的端口上。

### 应用上的 actuator {#actuator-on-an-application}

在应用（WebFlux 或 WebMvc）上，actuator 端点与其他请求一样：CoSec 的过滤器所在之处，没有任何路径不经策略就放行，第一份平台文档安装之前每个请求都是 `503`。过滤器管辖什么，取决于是哪个服务器，在 WebFlux 上还取决于它运行的是什么（`STA-4`；各格由 `ManagementPortTest` 在真实服务器上断言，转发身份那一行由 `ControlServerTest` 断言）：

| 服务器 | 应用端口 | 独立的 `management.server.port` |
|---|---|---|
| WebFlux，做判定的管道（`enforce` 且 `caller: credential`） | 经 CoSec：第一份平台文档之前探针是 `503`，之后匿名调用方是 `401` | 同样经 CoSec：Spring Boot 的管理服务器会收集应用的 `WebFilter` 和 `RouterFunction`，所以管道在它前面，应用自己的函数式路由在那里提供，经过它（应用的控制器是 `404`）；CoSec 自己的路由，控制 API 和登录路由，在那里是 `404`（`CTL-69`）。绝不要用 HTTP 探测它：给它 `tcpSocket` 探针 |
| WebFlux，转发身份的闸门（`gateway` 模式，或 `caller: forwarded-identity`，如控制面镜像） | CoSec 的闸门，与管理端口相同 | 同样是 CoSec 的闸门，按上面的方式收集：不带 `CoSec-Identity` 的请求按匿名通过，闸门什么也不判定，所以探针按 Spring 自己的方式回答（存活 `200`；在持有文档的宿主上，如控制面镜像，文档安装之前就绪为 `503`；`gateway` 模式的服务不持有文档，就绪也不等待文档）；畸形、重复、超大或过期的身份头，或宿主不认识的 `crit`，仍然被拒绝（`400`、`401`、`503`）。这里可以用 HTTP 探测；CoSec 自己的路由在那里是 `404`（`CTL-69`） |
| WebMvc | 经 CoSec，同 WebFlux | 不经 CoSec：actuator 的端点是 Spring 自己的（存活 `200`；就绪在文档安装之前是 `503`，之后 `200`），控制器、函数式路由、控制 API 和登录路由都是 `404` |
| 网关（[单独一节](#actuator-on-a-gateway)） | 只有网关的路由 | 不经 CoSec：actuator 的端点是 Spring 自己的，网关的路由不在那里提供；控制 API 也不在 |

只有一个端口，或 `management.server.port` 与应用端口相同时，每一行都是应用端口那一列。

- **通过 HTTP 的就绪探针需要一条语句。** 平台文档安装之后，匿名探针得到 `401`，除非有一条语句允许它的路径。下面这条允许任何人对两个探针路径发 `GET`，actuator 的其他部分都不允许：

  <<< @/examples/probes/documents/platform.json [probes policy and binding]

  第一份文档发布之前，探针仍然回答 `503`，这正是“未就绪”该有的回答。Spring Boot 4 在任何平台上都提供探针：`management.endpoint.health.probes.enabled` 默认为 `true`。
- **存活与启动探针不能依赖平台文档。** 应用的应用端口上的 HTTP 存活探针在第一份文档发布之前回答 `503`，kubelet 会在它能就绪之前就重启 pod。WebMvc 上把它指向管理端口，它不经 CoSec。WebFlux 的管理端口同样经 CoSec，所以对应用端口使用 `tcpSocket` 探针。
- **管理端口不只是 actuator。** 在 WebFlux 上，Spring Boot 的管理服务器也提供应用自己的 `RouterFunction`，在 CoSec 的管道之后（`STA-4`）。这是 Spring Boot 的行为，不由 CoSec 改变：不该在那里应答某条路由的应用，自己检查端口，而且不要用 `ServerHttpRequest.localAddress`：转发头会把它改写成调用方发来的值（Reactor Netty 上的 `X-Forwarded-Port`，在 Kubernetes 上不需要任何设置；Spring 的 `ForwardedHeaderTransformer` 下的 `Forwarded: by=`）。请读服务器自己的请求，在 Reactor Netty 上是 `HttpServerRequest.connectionHostAddress()`。CoSec 自己的路由只在应用端口上应答（控制 API 还有它的服务端口）：在宿主的任何其他端口上，包括管理端口，它们都是 `404`（`CTL-69`），因为相信所述身份的宿主，否则会把控制 API 提供给任何能访问该端口的人。CoSec 从连接读出端口，所以请求的任何头都改变不了它。包装请求的 `WebFilter` 必须继承 `ServerHttpRequestDecorator` 或使用 `request.mutate()`：换成别的请求类型，CoSec 就看不出端口，会对自己的路由答 `404`，并记一条 `WARN`。
- **管理端口上不经 CoSec 的内容由网络保护**，与网关相同：只在那里暴露你愿意让能访问该端口的任何人访问的东西。

### 网关自己的处理器 {#the-gateways-own-handlers}

网关过滤器决策网关路由。应用自己的控制器或函数式路由（`RouterFunction` bean）映射在所有网关路由之前（Spring WebFlux 的注解控制器映射顺序为 `0`，router-function 映射为 `-1`，网关的路由映射为 `1`），所以对它们的请求不经任何 CoSec 决策就被应答：没有认证、没有策略、没有限流。应用自己的 `HandlerMapping` bean（比如 WebSocket 端点的 `SimpleUrlHandlerMapping`）映射的请求也一样，无论它排在网关路由之前还是之后：它由网关应用自己提供。Spring 的、网关的和 actuator 的映射不算应用的。所以在 enforce 模式下，带有这类应用自己处理器的网关宿主不会启动，信息里逐个指明它们（`STA-13`，[信息](../operations/troubleshooting.md#startup-fails-on-the-gateways-own-handlers)）。把这些处理器移到网关之后的服务中，由路由来决策；或者把由其他手段保护的那些按 bean 名列在 `cosec.gateway.unprotected-handlers` 中：这是一项声明，说明 CoSec 不决策它们，启动时会用一行 INFO 复述。带 `*` 的名字会被拒绝，因为每个不经决策就提供的处理器都要点名；对不上任何处理器的名字被忽略。

### 网关上的 actuator {#actuator-on-a-gateway}

网关过滤器授权的是网关的路由，因此网关自己的 actuator 端点不受 CoSec 管辖。它们暴露在应用端口上时，任何能访问网关的人都能访问；`gateway` 端点甚至能修改路由，任何人都可以把用户请求的路由连同他们的身份指向自己选择的主机。所以，按策略决策的网关宿主在应用端口上通过 HTTP 暴露了 `health` 以外的 actuator 端点时（`management.server.port` 未设置，或与 `server.port` 相同），无法启动（`STA-2`；[故障排查](../operations/troubleshooting.md#startup-fails-on-an-exposed-actuator-endpoint)）。

- 用 `management.server.port` 把 actuator 放到单独的端口上，并置于网络策略之后；在那里可以暴露任何端点。给这个端口一个确定的号码：用随机端口（`0`）时，Spring Cloud Gateway 分辨不出管理端口，会在那里也提供它的路由，由 CoSec 像在应用端口上一样授权。
- 或者只暴露 `health`（`management.endpoints.web.exposure.include`，也是 Spring Boot 的默认值）。
- 或者在 `cosec.gateway.unprotected-endpoints` 中列出应用端口上已由其他手段保护的端点。它从不接受 `gateway`。

### 过滤器顺序 {#filter-order}

`cosec-gateway` 注册了三个具有固定顺序契约的过滤器：

| 过滤器 | 类型 | 顺序 | 职责 |
|---|---|---|---|
| `IdentityStripFilter` | `GlobalFilter` | `Ordered.HIGHEST_PRECEDENCE` | 先于其他任何过滤器，无条件剥离客户端发来的 `CoSec-Identity`，无论 `cosec.pipeline.mode` 或 `cosec.enabled` 如何设置。 |
| `PipelineGatewayFilter` | `GlobalFilter` | `Ordered.HIGHEST_PRECEDENCE + 10` | 严格先于 Spring Cloud Gateway 的 `RouteToRequestUrlFilter`（`10000`）和 `ReactiveLoadBalancerClientFilter`（`10150`）授权请求，剥离凭证（除非 `forward-authorization=true`）与方法覆盖头，绑定已校验的 `SecurityContext`（[访问安全上下文](#accessing-the-security-context)），并设置 `CoSec-Request-Id` 与 `CoSec-Identity`。 |
| `IdentityHeadersFilter` | `HttpHeadersFilter`（`REQUEST`） | 最后一跳（路由过滤器） | 在所有全局与路由过滤器之后、Netty 或 WebSocket 构建出站请求时运行，确保后端只收到管道转发的 `CoSec-Identity` 值，或不带该请求头；网关负责的请求头的其他写法（`CoSec_Identity`）也不会发出去。 |

由于 `PipelineGatewayFilter` 运行在路由解析与负载均衡之前，未认证（`401`）、被拒绝（`403`）和触发限流（`429`）的请求会在此立即短路，绝不会到达任何下游 `GatewayFilter` 或负载均衡器。

### 转发身份 {#forwarding-the-identity}

对已认证主体的 Permit，网关在 `CoSec-Identity` 请求头中告诉接收身份的路由的下游服务它校验了谁。这样服务自己不需要密钥、key、文档或 Redis。默认开启（`cosec.gateway.identity.enabled`）。

**哪些路由接收身份。** 元数据为 `cosec-identity: true` 的路由；没有该元数据时，URI scheme 为 `lb` 的已注册服务路由（`lb://`、`lb:http://`、`lb:https://` 或 `lb:ws://`）：运行服务发现中注册服务的人在你的信任边界之内。转发判定基于匹配到的路由，不受下游负载均衡器改写目标 URI 的影响。其他路由都不接收身份，运行时新增的路由也一样，其后端看到的是匿名请求：指向你自己服务的 `http://` 或 `https://` 路由需要 `cosec-identity: true`。`cosec-identity: false` 让任何路由都不接收身份，`lb://` 路由也一样；`true` 以外的任何值都按 `false` 处理：

```yaml
spring:
  cloud:
    gateway:
      server:
        webflux:
          routes:
            - id: orders
              uri: https://orders.internal.example.com
              predicates:
                - Path=/orders/**
              metadata:
                cosec-identity: true
            - id: partner
              uri: https://partner.example.com   # 没有元数据：不接收身份
              predicates:
                - Path=/partner/**
```

**客户端无法伪造它。** 每个网关宿主都会在任何其他过滤器运行之前移除客户端发送的 `CoSec-Identity`（`IdentityStripFilter`），并在最后一跳、所有路由过滤器之后再移除一次（`IdentityHeadersFilter`；[过滤器顺序](#filter-order)），只发送管道为这条路由转发的值。无论 `cosec.pipeline.mode` 或 `cosec.enabled` 如何设置，两者都会运行，因此添加该请求头的路由过滤器也无法转发身份。按策略决策（`cosec.pipeline.mode=enforce`）的 WebFlux 或 Spring MVC 宿主也会在处理器看到请求之前移除它，因此调用网关之后服务的服务无法转递客户端写的身份。读取 `http.header.cosec-identity` 的条件无法编译。

**不转发身份的情况**：匿名的 Permit、被拒绝的请求、不接收身份的路由、认证器没有给出凭证的主体（CoSec 的令牌和 API key 认证器总会给出），或设置了 `cosec.gateway.identity.enabled=false`。

**由路由决定，而不是最终的 URL。** 请求是否接收身份，按它的路由来读：路由的元数据，或它的 `lb://` URI。之后改写 URL 的路由过滤器（Spring Cloud Gateway 的 `RequestHeaderToRequestUri`，其 URL 来自客户端的头；`SetRequestUri`；或你自己的过滤器）会把身份、以及开启 `forward-authorization` 时的凭证，发往 URL 现在指向的任何地方。不要把这类过滤器与接收身份的路由一起使用。

**第二条路由单独判定**（`IDN-7`、`PIP-31`）。熔断器的 `fallbackUri: forward:/...`，以及 URI 为 `forward:` 的路由，会让 Spring Cloud Gateway 把请求再送过第二条路由。这条路由会重新判定，绝不会收到第一条路由的身份。此时网关已经移除了调用方的凭证，所以请求在那里是匿名的，`lb://` 的降级路由也收不到 `CoSec-Identity`。有两种例外：第一条路由接收身份且打开了 `forward-authorization`；或者第一条路由的过滤器自己设置了凭证，第二条路由就按这个凭证的主人判定。

第二条路由接手之后，网关不再发送第一条路由的请求：重复发送会到第二条路由，哪怕 CoSec 已经拒绝了它。所以：

- **`Retry` 写在 URI 为 `forward:` 的路由上**，重试时以 `500` 结束。请把它写在被转发到的那条路由上。
- **`Retry` 写在 `CircuitBreaker` 前面**，降级之后的重试不会再到第一个后端：熔断器多记一次失败，再降级一次，并重新判定。请把 `CircuitBreaker` 写在 `Retry` 前面。`Retry` 是第一个默认过滤器时，它会排在每个熔断器之前：请把它移到各条路由里。
- **有两种情形不在保护之内：** `fn:` 和 `stream:` 路由，它们不运行 `HttpHeadersFilter`；以及把自己的 `ServerWebExchange` 类型传下去的过滤器。请用 `exchange.mutate()`，或继承 `ServerWebExchangeDecorator`。

**这些请求头的其他写法不会发出去**（`PIP-31`）。把请求头转成 CGI 变量的服务器（Puma 上的 Rack、uWSGI、一些 PHP 和 Python 服务器）会把 `CoSec_Identity` 读成 `CoSec-Identity`。所以 `CoSec-Identity`、`CoSec-Request-Id`、`CoSec-Space-Id`、`CoSec-Device-Id`、API key 头和方法覆盖头，只要有 `-` 换成了别的字符，最后一跳就会移除它，不论是谁写的：路由的 `AddRequestHeader=X_API_Key, ...` 到不了后端，`X-API-Key` 可以。`cosec.enabled=false` 时只对 `CoSec-Identity` 这样做。CoSec 不动其他请求头，包括 `X-Forwarded-For` 和你自己的：会折叠名字的后端同样不能信任它们。其他库的自动配置带来的、没有指定顺序的 `HttpHeadersFilter` 可能在它之后运行，并以那个过滤器的结果为准。

**缓存的响应只属于它的调用方**（`IDN-8`）。Spring Cloud Gateway 的 `LocalResponseCache` 靠 `Authorization` 请求头和 cookie 区分调用方，而 CoSec 在那之前已经移除了它们。所以 CoSec 把它判定的调用方加进缓存键：租户、主体、凭证、应用、空间和角色；每条路由都如此，不论它是否接收身份；在第二条路由上，还会加上第一条路由的调用方。匿名调用方共用一份响应。认证器没有给出凭证的主体不与任何请求共用。缓存作答之前，CoSec 仍会判定每个请求，但响应头是缓存里那一份的，包括生成它的那个请求的 `CoSec-Request-Id` 和 `RateLimit-*`。如果你自己构造 `ResponseCacheManagerFactory`，请把 `CacheKeyGenerator` bean 交给它，不要新建一个。

**参数里的方法覆盖会到达后端。** 网关按请求行的方法判定，并去掉方法覆盖头（`PIP-31`），但 `_method` 查询参数或表单参数会被放过：`POST /orders/1?_method=DELETE` 按 `http:POST` 判定，而运行 Spring hidden-method 过滤器的后端会把它当作 `DELETE` 来处理。网关之后的 CoSec 服务在启动时拒绝这个过滤器（`STA-6`）；在其他后端里请关掉它（`spring.mvc.hiddenmethod.filter.enabled=false`，默认就是关的）。

**它携带的内容。** 值是紧凑 JSON 的 base64url 编码（无填充），格式版本 1；JSON Schema 是 [`schema/8.0/cosec-identity.schema.json`](https://cosec.ahoo.me/schema/8.0/cosec-identity.schema.json)。

| 成员 | 内容 |
|---|---|
| `v` | `1`。 |
| `tenant`、`sub` | 网关校验的租户和主体。 |
| `scope` | `{app, space}`，即网关解析出的应用和空间。 |
| `roles` | 主体在该空间中的角色，用裸名：决策所用的角色。这是作用域的角色，而不是令牌的全部角色（令牌的 `roles` 声明以 `role@space` 列出所有空间的角色）。 |
| `memberships` | `{spaces, attachments}`（`IDN-39`）：主体另外还属于什么。`spaces` 按空间 id 列出它在其他每个空间中的角色（默认空间的 key 为空串），从不包含作用域自己的空间；`attachments` 是它附加的策略的 id，按其成员关系列出的顺序。网关总是写出，没有更多时为 `{"spaces":{},"attachments":[]}`：它的存在本身表示成员关系是全的。`HttpControlService` 转述请求的调用方时，只在它转述的身份写了它时才写（`IDN-42`）：任何一跳都不声称它没收到的东西。按身份做策略判定的宿主（`cosec.pipeline.caller=forwarded-identity`：控制面宿主、服务端口）拒绝没有它的请求头，并用它的全部内容判定，所以附加到主体的 DENY、或读取它在另一个空间所持角色（`subject.roles`）的 DENY，在那里和在网关一样生效。 |
| `auth` | `{method, kind, jti, exp, iat, capped, session}`：主体的认证方式（`jwt` 和 `api-key` 是 CoSec 自带的；其他任何非空名称都按原样读取，因此使用其他认证器的网关也能工作，并且不决定任何事）、凭证属于谁（`kind`：`person`，其他任何值或没有时是工作负载的，从不审批、从不是信任根、没有 break-glass，`IDN-44`；CoSec 的写方总写它，把 `api-key` 或 `service` 凭证声明为人的请求头以 `400` 拒绝）、令牌的 `jti` 或 key 的 id、凭证的过期时间，以及凭证的签发时间（`iat`，凭证不说明时没有，且绝不晚于 `exp`）；`session` 只出现在 CoSec 自己的令牌（`jwt`）上：它的 `sid`、`auth_time`（用户登录的时间）和 `generation`，使网关之后的服务知道登录时间，并让那里的[租户切换](./authentication.md#switching-tenant-and-app)可以从它签发；`capped: true` 只出现在带角色上限的凭证上，此时在网关之后，主体绑定和附加策略同样不授予它任何东西（它们的 DENY 照样生效）。只有人的 `jwt` 能得到 break-glass，网关只为 CoSec 自己的令牌转发它。绝不包含凭证本身。 |
| `iat` | 网关生成该请求头的时间，单位为 epoch 秒。 |
| `rid` | 网关的请求 id。 |
| `claims` | 只包含 `cosec.gateway.identity.claims` 中列出的主体属性（令牌的 `attributes` 声明；API key 只提供 `apiKeyId`）：字符串、布尔值和数字。`Byte`、`Short`、`Int`、`Long`，以及 `Long` 范围内的 `BigInteger` 作为整数传递；有限的 `Float` 或 `Double`，以及 `Double` 能精确表示的 `BigDecimal` 作为数字传递。 |
| `crit` | 读方必须理解的成员的路径（`IDN-41`），例如 `"auth.kind"`。读方忽略它不认识的任何成员，不论在哪一层，除非这个列表点了它的名；点了名而它不认识的，以 `503` `unavailable` 拒绝，因为那是更新的版本写的。8.0 的写方都不写它：8.0 的每个成员都是 8.x 的每个读方认识的。 |

它绝不携带令牌、API key、cookie 或其他请求头、策略的内容（只有主体所附加策略的 id）、匹配的语句、外部属性值或客户端 IP。

**失败即拒绝。** 以下情况请求返回 `500` `internal-error` 并记录日志，不做任何截断：身份大于 `cosec.gateway.identity.max-size`（6 KB）；列出的某个声明不是字符串、布尔值或上述数字（头不能精确表示的数字、`NaN` 和无穷大都算），或长于 1024 个字符；凭证永不过期（例如没有 `expires-at` 的 [API key](./authentication.md#api-keys)）：服务无法为这样的身份设定边界。

**凭证。** 网关不转发客户端的任何凭证，无论在请求头、查询参数还是 cookie 中：它从转发的每个请求中移除 `Authorization` 请求头、API key 请求头（`cosec.pipeline.api-key-header`，无论它把名称设成什么）、`authorization` 查询参数，以及（无论网关自己是否读取它，见 `cosec.pipeline.allow-cookie-token`）每个 `Cookie` 头中的 `authorization` cookie（名称比较不区分大小写；不再剩下任何 cookie 的头不发送），也从后续过滤器或 `forward:` 路由的处理器读取的 cookie 中移除它。因此被攻破的服务永远看不到可以拿回网关重放的令牌或 key。其他 cookie 原样转发，每个键值对逐字节不变；令牌的键值对连同一个 `;` 一起移除，因此不会留下空的键值对，只剩空键值对的头不发送。结果开头的空白会去掉，因为字段值不能以空白开头。开头的 `$Version` 键值对用 `,` 藏了令牌的头，或保留下来的 `$Version` 键值对会被挪到开头的头，整个移除，连同从它读出的 cookie，因为它的其他键值对会被读成别的样子。只有当后面的服务要再次校验令牌，或要代表用户调用其他 API 时，才设置 `cosec.gateway.identity.forward-authorization=true`：这时凭证发往本会接收身份的路由（`lb://`、`lb:http://`、`lb:https://` 或 `lb:ws://` 路由，或标为 `cosec-identity: true` 的路由），无论 `cosec.gateway.identity.enabled` 是否转发身份，不发往其他路由，并且只在管道接受了它们时：被拒绝的令牌（过期、吊销、无效）即使公开路由以匿名身份放行请求，也留在网关，所以再次校验令牌的服务永远看不到网关拒绝过的令牌。

### 网关之后的服务 {#services-behind-the-gateway}

网关之后的服务设置 `cosec.pipeline.mode=gateway`（默认为 `enforce`）。它只需要自己的 Web 适配器（`cosec-webflux` 或 `cosec-webmvc`）。这个模式下 JWT 默认关闭；也签发令牌的服务设置 `cosec.jwt.enabled=true`：

```yaml
cosec:
  pipeline:
    mode: gateway
    identity:
      only-gateway-can-reach: true   # 你的声明：确实如此；没有它服务不会启动
```

在这个模式下，适配器通过 `IdentityGate` 读取转发来的身份，starter 不装配认证器、快照、路由映射、限流、控制面、`AuthorizationChecker` 或 Redis。仍留在 classpath 上的 `cosec-cocache` 不会被使用，因此不需要 Redis template 和 CoCache starter；设置 `cosec.jwt.enabled=true` 后，它用于保存本服务所签发令牌的吊销记录，此时启动要求两者都具备（[模块](../guide/introduction.md#modules)）。服务不基于策略做任何决策：决策已由网关做出。它相信收到的任何 `CoSec-Identity`，因此**只有网关能访问到它**：上面的声明、如何保证这一点以及启动时的检查（这里也不能有 hidden-method 过滤器：网关决策的是请求行的方法，并从转发的请求中移除方法覆盖头），见部署指南中的[网关后面的服务](../operations/deployment.md#services-behind-the-gateway)。

| 请求 | 回应 |
|---|---|
| 没有 `CoSec-Identity` | 作为匿名主体 `(0)` 继续；由你的代码决定它能看到什么。 |
| 有效的身份 | 以该主体、在该作用域中继续。 |
| 无法读取（不是 base64url、不符合格式、有重复的成员、`crit` 不合格式、角色重复、`iat` 或 `exp` 超过 9999 年）、发送了不止一次、大于 `cosec.pipeline.identity.max-size`（8 KB），或作用域在本服务无法解析（例如应用不是 `cosec.authorization.scope.app-id`） | `400` `invalid-request` |
| 在按身份做策略判定的宿主上（`cosec.pipeline.caller=forwarded-identity`），没有 `memberships`（`IDN-39`）：旧网关写的请求头、应用写时没带上它，或被转述的调用方自己的请求头里就没有（`IDN-42`）。控制面的进程内门面对这样的调用方同样拒绝 | `400` `invalid-request` |
| 未知版本、`iat` 在未来，或没有 `auth.exp` | `401` `token-invalid` |
| `crit` 点了名、而本服务不认识的成员（`IDN-41`）：更新版本的网关写的。计入 `cosec.identity.refused{problem=unavailable}`，日志写出该成员；升级本服务 | `503` `unavailable` |
| `auth.exp` 已过，或 `iat` 早于 `cosec.pipeline.identity.max-age`（60 秒） | `401` `token-expired` |

这些时间检查为网关的时钟留出 `cosec.authentication.revocation.skew`（5 秒）的偏差。最大时长限制了在网络内部重放截获的请求头：吊销只在网关检查。响应带有网关的 `CoSec-Request-Id`。

**Web 服务器的请求头上限。** 超过服务器请求头上限的请求，在 CoSec 读取之前就被服务器拒绝：Reactor Netty 与 Jetty 返回 `431`，Tomcat 返回不带 CoSec 问题体的 `400`。
在读取身份的宿主上，你没有设置 `server.max-http-request-header-size` 时，starter 推导出这个上限：`cosec.pipeline.identity.max-size` 加上其余各头的 8 KB，默认时为 16 KB（`IDN-43`）。
生效值是 `ServerProperties.maxHttpRequestHeaderSize`，启动日志报告的就是它；环境里没有这个值，所以
`environment.getProperty("server.max-http-request-header-size")` 是 null，回退到 Spring Boot 的 8 KB 是错的。请读取绑定后的 `ServerProperties`（[为什么它不是属性](../operations/configuration.md#computed-not-configured)）。

继续处理的请求的[安全上下文](#accessing-the-security-context)包含：

| 成员 | 内容 |
|---|---|
| `principal.id`、`tenantId` | `sub` 和 `tenant`；没有身份时两者都是 `(0)`。 |
| `scope.roles` | `roles`。 |
| `principal.attributes` | `claims`。 |
| `scope.appId`、`scope.spaceId` | `scope.app` 和 `scope.space`。 |
| `forwardedIdentity.gatewayRequestId`、`forwardedIdentity.credentialId` | 网关的请求 id 和凭证的 id（`auth.jti`）。 |
| `requestId` | 本服务的请求 id：即网关的请求 id，网关以 `CoSec-Request-Id` 发送它。 |
| `deviceId` | 请求的 `CoSec-Device-Id`，按与网关之前相同的规则读取（只能有一个值，否则 `400`）。 |

CoSec 令牌的会话和签发时间（`auth.session`、`auth.iat`）在这里与在网关上一样属于该主体：租户切换从这个会话签发，且只在它仍然有效时签发（`IDN-22`）。没有它们的身份（API key 的，或来自更早版本网关的）照旧读取，但不能从它切换。服务严格读取身份，因此比网关旧的服务会拒绝这些成员（`400`）：请先升级网关之后的服务，再升级网关。

转发的身份在这里就是凭证，它的应用就是它声明的应用：配置了应用的服务会拒绝声明其他应用或未声明应用的身份（`400` `invalid-request`）。

**测试这样的服务**时没有网关在前，或在开发中从本地客户端调用它，都需要网关会发送的那个头。`cosec-testkit` 中的 `IdentityHeader`（稳定：无需 opt-in）用 CoSec 自己的编码器写出它，并在返回前像服务那样把它读回一遍。输入有误时会抛出异常，并指出是哪个成员有误：

```kotlin
// 网关为 CoSec 自己的令牌转发的内容：jti、auth.iat、iat、rid 和会话由 CoSec 填写。
val header = IdentityHeader.forSubject("alice", tenant = "acme", app = "order", roles = setOf("clerk"))
webTestClient.get().uri("/orders/1").header(IdentityHeader.NAME, header).exchange()
```

- `IdentityHeader.of(identity)` 写出任意一个 `Identity`（`cosec-spi`）：API Key 的、带角色上限的、带声明的。
- `IdentityHeader.withToken(token, verifier, revocations, claims)` 写出网关为一个真实令牌转发的内容，经由 CoSec 自己的认证器和身份签发器。`forSubject` 写出的会话是编造的（随机 id，代数为 1）。当服务要从会话签发时（例如租户切换），请用 `withToken` 并传入 CoSec 签发的令牌。
- **一个头只在一分钟内有效。** 服务拒绝签发时间早于 `cosec.pipeline.identity.max-age`（60 秒，另加 5 秒时钟偏差）的身份，不论凭证的有效期（`validFor`）有多长。每个请求生成一个头；为整个测试类只生成一次的头会开始以 `401` `token-expired` 失败。

它是测试与开发工具，不是网关：`gateway` 模式的服务相信任何发来这个头的人。不要把 `cosec-testkit` 放进生产类路径，并且只让网关能访问这个服务。

## 控制面路由 {#control-plane-routes}

启用 `cosec-control`（以及 `cosec-cocache`）时，starter 在 WebFlux 或 WebMvc 宿主上以函数式路由在 `{cosec.control.http.base-path}/v1`（默认 `/cosec/control/v1`）下提供控制面的 HTTP API。API 的功能见[策略测试](../policies/testing.md)和[解释一个决策](./checks.md#explaining-a-decision)；它的请求按以下方式处理：

- **先经过管道。** 控制请求对宿主来说是普通请求：你的文档必须放行它（例如对已认证调用方放行 `http:path:/cosec/control/v1/**` 上的 `http:POST`），否则它会像其他请求一样被拒绝。在平台文档发布之前，每个请求（包括控制路由）都是 `503`，因此第一份平台文档要通过 `cosec-migrate publish` 发布（[快速开始](../guide/quick-start.md#publish-the-platform-document)）。
- **再经过控制面自己的检查。** 每次调用都以请求的主体身份，在应用 `cosec.control.app-id`（默认 `cosec-control`）的默认空间中、基于已确认为最新的文档再次授权。匿名请求返回 `401`，两种栈上都在读取请求体之前。租户隔离最先检查，而且不是策略：租户的主体只能操作自己租户的文档。
- **请求体大小。** 在 WebMvc 上最多读取文档上限再加 2 MB（10 MB）；更大的请求体返回 `400` `invalid-request`，且不会被读取。在 WebFlux 上，请求体受 Spring 的 `spring.codec.max-in-memory-size`（默认 256 KB）限制：在接收大文档的控制面宿主上请调大它。
- **网关宿主。** 网关的全局过滤器只作用于网关路由，因此 starter 额外添加一个只作用于基础路径的 `PipelineWebFilter`。控制路由像在 WebFlux 宿主上一样被授权；网关的路由仍由网关过滤器处理。

控制 API 以相同格式回应 problem，类型除上文所列外还有它自己的：`not-found`（`404`）、`conflict`（`409`）、`gone`（`410`）、`precondition-failed`（`412`）、`unprocessable`（`422`）和 `precondition-required`（`428`）。`400`、`409`、`410`、`412`、`422` 和 `428` 会在 `detail` 成员中解释调用方自己的请求；`401`、`403`、`404`、`500` 和 `503` 不带任何细节，因此拒绝永远不会透露某个文档、变更或 DENY 是否存在。`400` 的 `detail` 是控制面自己的某项检查，或者点名解析不了的字段，从不带异常消息；存储的文档或记录解码失败是 `500`。

**下一步：** 签发、刷新和吊销适配器读取的令牌，见[认证](./authentication.md)。
