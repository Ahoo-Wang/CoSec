---
title: "Web 集成"
description: "把 CoSec 接入 Spring WebFlux、Spring MVC 或 Spring Cloud Gateway，把路由映射为动作，并在代码中读取它的决策。"
---

# Web 集成 {#web-integration}

面向把 CoSec 接入 Web 应用或网关的开发者。本页介绍如何选择适配器、请求经过 CoSec 的流程、路由映射、HTTP 响应与 problem 响应体、`CoSec-*` 请求头、安全上下文读取、客户端 IP 解析、CORS、网关转发以及控制面路由。本页是 CoSec HTTP 状态码映射与 problem 词汇的唯一出处。

## 选择适配器 {#choosing-an-adapter}

按技术栈在 `cosec-spring-boot` 旁添加对应适配器模块。三个适配器都委派给同一个 `Pipeline`，对同一请求的响应逐字节一致。

| 技术栈 | 模块 | starter 注册的过滤器 | 顺序 |
|---|---|---|---|
| Spring WebFlux | `cosec-webflux` | `PipelineWebFilter`（`WebFilter`） | `1000` |
| Spring MVC | `cosec-webmvc` | `PipelineServletFilter`（Servlet `Filter`，所有 URL） | `-9999` |
| Spring Cloud Gateway | `cosec-gateway` | `PipelineGatewayFilter`（`GlobalFilter`） | `HIGHEST_PRECEDENCE + 10` |

在 WebMvc 和 WebFlux 上，CoSec 排在 Spring Boot 改写请求的过滤器之后运行，确保授权的就是实际执行的请求（例如 `-10000` 处的 `spring.mvc.hiddenmethod.filter.enabled` 会先把带 `_method=DELETE` 的 `POST` 改写为 `DELETE`，再由 CoSec 求值）。自定义改写方法或路径的过滤器也必须排在 CoSec 之前。Spring Cloud Gateway 会优先于所有属性源将 `spring.webflux.hiddenmethod.filter.enabled=false`，因此不会改写转发请求的方法。

每个执行策略的适配器都需要对应模块、`cosec-cocache`（Redis 快照与令牌吊销）以及 JWT 密钥；WebFlux 和 WebMvc 宿主可按需加载[路由映射](#route-maps)。仅读取网关转发身份的服务不需要上述依赖（[网关之后的服务](#services-behind-the-gateway)）。依赖配置见[快速开始](../guide/quick-start.md#add-the-dependency)和[模块列表](../guide/introduction.md#modules)。

- **Spring WebFlux：** 在事件循环上启动管道，不切换线程；发生真正挂起（如 Redis 读取）后，在 `Dispatchers.Default` 上恢复，绝不停留在客户端库的 I/O 线程上。
- **Spring MVC：** 阻塞 Servlet 请求线程直至得出 `Outcome`。它只授权初始 `REQUEST` 分派；容器发起的 `FORWARD`/`INCLUDE`、`ASYNC` 和 `ERROR` 分派不再重新授权（处理器自行转发到其他路径时，需对目标路径负责）。
- **Spring Cloud Gateway：** 当类路径存在 `GlobalFilter` 时，starter 注册 `PipelineGatewayFilter` 而非 `PipelineWebFilter`（[网关](#gateway)）。

**启动校验。** starter 会校验当前技术栈是否具备对应的适配器模块（`cosec-webmvc`、`cosec-webflux` 或 `cosec-gateway`），缺失时阻止启动并指明制品名。网关宿主即使在 `cosec.enabled=false` 时也会执行该校验，因为剥离客户端 `CoSec-Identity` 头的过滤器由 `cosec-gateway` 提供。Bean 装配完成后，启用 CoSec 的 Web 宿主若未注册上述三种过滤器中的任意一个（直接注册或通过 `FilterRegistrationBean` 包装），同样会启动失败（[故障排查](../operations/troubleshooting.md#startup-fails-on-a-missing-module)）。你可以用同一种 CoSec 过滤器类的自定义实例替换 starter 的 bean，但不能替换为其他类型。

## 请求的处理过程 {#how-a-request-is-handled}

每个适配器将请求一次性读入 `HttpFacts` 并交给 `Pipeline.evaluate`，后者始终返回 `Outcome`（包括错误）。只有客户端断开导致的取消请求不会写出响应。适配器从不做授权决策，只负责写出 `Outcome`（见[架构概览](../architecture/overview.md)）。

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

1. 适配器收到 HTTP 请求。
2. 读取方法、应用内原始路径、查询串、请求头、Cookie 与[客户端 IP](#client-ip-behind-proxies)，交给管道。
3. 管道对存在歧义的路径或 `CoSec-*` 头返回 `400`（[请求路径](#the-request-path)、[应用与空间](#app-and-space)），并解析[路由映射](#route-maps)。
4. 认证凭证（[认证](./authentication.md)）、解析成员关系与作用域，并加载所需快照视图。
5. 引擎按[求值顺序](../guide/security-model.md#evaluation-order)对请求求值。
6. 返回 `Permit`、`Deny` 或 `Indeterminate`。
7. 若为 `Permit`，执行 Permit 后的[限流义务](../policies/rate-limiting.md)，并将结果映射为 `Outcome`（[响应与状态码](#responses-and-status-codes)）。
8. 管道将 `Outcome` 返回给适配器。
9. 若为 `Permit`，适配器绑定[安全上下文](#accessing-the-security-context)。
10. 请求继续进入处理器或下游网关路由。
11. 其他所有结果均写出对应状态码、响应头和 problem+json 响应体，绝不到达处理器。

**跨服务器一致性。** 在 Tomcat、Jetty 与 Reactor Netty（Servlet 及响应式）上，适配器统一消除了服务器差异：

- 重复发送的请求头（不区分大小写）按原始顺序保留全部值。
- 双引号包裹的 Cookie 值自动去引号（`q="v"` 读作 `v`），保证 `authorization` Cookie 在 Tomcat 与其他服务器上表现一致。
- 后面无参数的裸 `?` 视作无查询串。

请求头与 Cookie 在求值期间按需读取，响应写出后绝不再访问服务器请求对象（避免读取已回收的 Servlet 请求）：

- 决策事件与审计记录按值保存方法、路径、客户端 IP 和设备 id。
- 影子窗口重放使用求值期间复制的请求头副本。
- 保留的 `SecurityContext` 按值提供主体、作用域、请求 id 和设备 id；请求期间的代码检查会在请求结束前复制所需请求头，请求结束后所有检查均被拒绝。

## 请求路径 {#the-request-path}

CoSec 授权的是应用内相对路径：

| 适配器 | 授权路径 |
|---|---|
| Spring MVC | 逐段剥离 `server.servlet.context-path` 后的请求 URI，不受百分号编码写法影响（context path 为 `/app` 时，`/%61pp/orders` 变为 `/orders`；不以 context path 开头返回 `400`）。保留 `DispatcherServlet` 映射前缀（`spring.mvc.servlet.path`），如 `/api/admin/users` 保持不变。 |
| WebFlux、Gateway | 不含 `spring.webflux.base-path` 的应用内路径。 |

认证之前，`PathNormalizer` 在所有适配器上强制执行统一的路径规范：

- **剥离矩阵参数：** 与 Spring 路由一致，移除 `;` 路径参数（`/orders;jsessionid=1/42` 按 `/orders/42` 授权）。
- **资源不解码：** 未映射请求的资源保留原始百分号转义（模式匹配规则见[策略语言](../policies/language.md)）。
- **路径穿越与超长拒绝（`400` `invalid-request`）：** 在认证之前，若剥离路径参数并解码一次后出现 `.` 或 `..` 段（包括编码的 `;`，如 `/public/..;/admin`）、存在非法百分号转义、收到的编码路径超过 2048 字符，或任意一段解码后超过 256 个 UTF-16 单元，均直接拒绝。由于总长度上限按收到时的编码字符计，单个汉字段最多容纳 227 个汉字（29 个汉字编码为 261 字符时不会被拒，因为解码长度仅为 29）。`decodeAndParseSegments: false` 的模式按原始段匹配，不会匹配任何原始长度超过 256 字符的段。
- **歧义分隔符拒绝（`400` `invalid-request`）：** 路径任意位置（包括网关会转发的矩阵参数内，如 `/public;a%2F..%2Fadmin`）出现末尾之外的空段（`//admin`、`/admin//x`、`/;x/admin`）、编码斜杠（`%2F`、`%2f`）或反斜杠（`\`、`%5C`、`%5c`）时均拒绝。双重编码的分隔符（`%252F`、`%255C`）仅解码一次为普通文本，正常求值。
- **编码 `;` 与控制字符拒绝（`400` `invalid-request`）：** 路径或矩阵参数任意位置出现 `%3B`、`%00`–`%1F`、`%7F`（十六进制大小写不限）或原始控制字符时均拒绝。`%25` 视作段内普通数据（`%253B` 解码一次为 `%3B`），末尾的 `.` 或空格同理。（部分服务器会更早拦截某些编码：Jetty 拒绝所有编码控制字符与 `%25`，Tomcat 拒绝 `%00`。）
- **末尾 `/` 处理：** 对 `ALLOW` 而言，`/admin/` 与 `/admin` 是两条不同路径（与 Spring 路由一致：`/admin` 不放行 `/admin/`，`/admin/**` 放行）。对 `DENY` 和限流规则而言，末尾 `/` 不计入差异，因此 `/orders/{id}` 上的规则同样覆盖 `/orders/123/`（反之亦然），防止后端宽松路由绕过。在配置了路由映射的宿主上，若未映射路径切换末尾 `/` 后可匹配某条路由，则在认证前直接返回 `400` `invalid-request`，避免绕过该路由的 `DENY` 或放宽其 `ALLOW`。以 `/` 结尾的路由照常加载。

## 路由映射 {#route-maps}

路由映射将 HTTP 路由转换为业务动作与类型化资源（例如将 `GET /orders/42` 映射为 `order/42` 上的 `order:read`）。WebFlux 和 WebMvc 宿主从 `cosec.authorization.routes.location` 读取逗号分隔的文件位置（未设置时不加载）：

```json
{
  "service": "order",
  "routes": [
    { "method": "GET",  "path": "/orders/{orderId}",        "action": "order:read",   "resource": "order/{orderId}" },
    { "method": "POST", "path": "/orders/{orderId}/cancel", "action": "order:cancel", "resource": "order/{orderId}" }
  ]
}
```

- **匹配规则：** 精确匹配 `method` 与 `path` 模式；`HEAD` 优先匹配 `HEAD` 路由，不存在时回退到 `GET` 路由。`resource` 中的 `{变量}` 取自路径捕获值。
- **命名空间严格隔离：** 未映射请求留在 `http` 命名空间（动作 `http:<METHOD>`，`HEAD` 记为 `http:GET`，资源 `http:path:<path>`）。`service:verb` 语句绝不匹配未映射请求，`http:` 语句或限流规则也绝不匹配已映射请求（[按业务动作授权](../scenarios/route-maps.md)）。
- **启动原子校验：** 位置不存在、JSON 格式错误（未知/缺失字段、重复键、类型错误）、空路由列表、非法路由，或两条路由可能重叠（同方法且路径不能证明互斥），均会导致启动失败并指明文件位置。
- **默认文件保护：** 若未配置 `cosec.authorization.routes.location` 但存在 `classpath:cosec-routes.json`，启动会失败，直到你显式指定该文件或将属性设为空值以确认不加载路由映射。启动日志会输出每份已加载映射的服务名与路由数量（或注明无映射）。
- **非法捕获值：** 捕获值为空或包含 `/`（解码后的 `%2F`）时，返回 `400` `invalid-request`。

代码中的权限检查（[检查与已映射的路由](./checks.md#a-check-and-a-mapped-route)）不经过路由映射：请直接传入映射后的业务动作与类型化资源。Spring Cloud Gateway 不加载路由映射，所有网关请求均处于 `http` 命名空间。

搭配 `cosec-openapi`、springdoc 与 Spring Boot Actuator 时，可通过 Actuator 端点 `cosecServiceGenerator/routes` 和 `cosecServiceGenerator/app` 从 OpenAPI 文档生成路由映射及对应的应用文档（[角色权限](../policies/role-permissions.md)）。

## 响应与状态码 {#responses-and-status-codes}

所有 HTTP 状态码均来自管道中的 `StatusMapping`，适配器仅原样写出。只有决策为 `Permit` 且满足所有限流义务的请求才会到达处理器。

| 状态码 | problem 类型 | 触发条件 |
|---|---|---|
| `200`（继续处理） | 无（由处理器应答） | 决策为 `Permit`，且所有匹配的限流义务均有剩余许可。 |
| `400` | `invalid-request` | 路径存在歧义（[请求路径](#the-request-path)）、HTTP 方法含小写字母、`CoSec-*` 头存在冲突值（[应用与空间](#app-and-space)）、路由捕获值非法（[路由映射](#route-maps)），或请求携带了多值且互异的请求头并被生效文档读取（无论语句效果为何，见[请求头](../policies/language.md#headers)）。引擎不会运行。网关之后：无法解析的 `CoSec-Identity`（[网关之后的服务](#services-behind-the-gateway)）。 |
| `401` | `unauthorized` | 匿名调用方（无凭证）收到 `Deny`，包括匿名请求声明 `CoSec-Space-Id` 导致的作用域拒绝。 |
| `401` | `token-invalid` | 凭证被拒时的 `Deny`：无效或尚未生效的令牌、不支持的委派令牌，或未知/已停用/已过期的 API key。网关之后：`CoSec-Identity` 版本未知、`iat` 在未来或缺少凭证过期时间。 |
| `401` | `token-expired` | 令牌已过期时的 `Deny`。网关之后：`CoSec-Identity` 或其底层凭证已过期。 |
| `401` | `token-revoked` | 令牌或其主体全部令牌已被吊销时的 `Deny`。 |
| `403` | `forbidden` | 已认证调用方收到 `Deny`：显式 `DENY`、默认拒绝或平台边界。 |
| `403` | `scope-rejected` | 已认证调用方的作用域被拒绝：凭证应用与宿主不匹配（或宿主有应用但凭证未声明，或应用 id 非法）、主体在声明的空间中没有角色，或声明了保留空间（`*` 或以 `(` 开头）。 |
| `429` | `too-many-requests` | 决策为 `Permit`，但某条匹配的[限流规则](../policies/rate-limiting.md)已无剩余许可。 |
| `503` | `unavailable` | 无法得出决策：`Indeterminate`、认证器/成员关系提供者/快照源失败或超时、严格限流规则计数失败、`Permit` 时某个 `REQUIRED` 决策监听器失败、仅凭 break-glass 放行却无 `REQUIRED` 监听器，或超出 `cosec.pipeline.timeout`。 |
| `500` | `internal-error` | 未建模异常（CoSec 缺陷）。在网关上，也包括 `Permit` 后身份无法转发的情况（[转发身份](#forwarding-the-identity)）。 |

凭证被拒本身不是错误：管道会按匿名主体继续求值，因此公开路径在携带过期令牌时仍可访问，只有决策为 `Deny` 时才会指明凭证问题。显式拒绝与默认拒绝均返回 `forbidden`（或 `unauthorized`），绝不泄露 `DENY` 规则是否存在。原因与排查见[失败即拒绝](../guide/security-model.md#fail-closed)和[故障排查](../operations/troubleshooting.md)。

### problem 响应体 {#problem-bodies}

所有被拒绝的响应均返回 RFC 9457 格式的 `application/problem+json` 响应体：

```json
{"type":"https://cosec.ahoo.me/problems/forbidden","title":"Forbidden","status":403,"code":"FORBIDDEN","requestId":"0ef3c9d2a4b14d7e","traceId":"4bf92f3577b34da6a3ce929d0e0e4736"}
```

| 成员 | 内容 |
|---|---|
| `type` | `https://cosec.ahoo.me/problems/<slug>`，与上表逐行对应。 |
| `title` | `Invalid Request`、`Unauthorized`、`Token Invalid`、`Token Expired`、`Token Revoked`、`Forbidden`、`Scope Rejected`、`Too Many Requests`、`Service Unavailable`、`Internal Server Error`。 |
| `status` | HTTP 状态码。 |
| `code` | slug 的大写下划线形式：`INVALID_REQUEST`、`UNAUTHORIZED`、`TOKEN_INVALID`、`TOKEN_EXPIRED`、`TOKEN_REVOKED`、`FORBIDDEN`、`SCOPE_REJECTED`、`TOO_MANY_REQUESTS`、`UNAVAILABLE`、`INTERNAL_ERROR`。 |
| `requestId` | 与 `CoSec-Request-Id` 响应头一致。 |
| `traceId` | 追踪 id，仅当适配器捕获到追踪上下文时出现。 |

字段始终按固定顺序输出，绝不包含策略、语句、绑定、原因或异常信息。`ProblemEncoder` 直接输出 ASCII JSON（转义 `requestId` 中的非 ASCII 字符与控制字符），保证三个适配器在任意宿主 JSON 配置下写出完全一致的字节。该词汇同步发布为 `schema/8.1/problem.schema.json`。

若宿主框架使用自有 problem 目录，可注册一个 `ProblemRenderer` bean 接管响应体渲染（[Problem 渲染器](../architecture/extending.md#problem-renderer)），统一作用于三个适配器与登录路由，同时保留 CoSec 的状态码与响应头（渲染失败时回退到默认响应体）。若使用 CoSec 官方客户端，请务必保留 `type` 和 `code`（[客户端](./clients.md#a-host-that-renders-its-own-problems)）。

### 响应头 {#response-headers}

- **`CoSec-Request-Id`**（所有结果均携带，包括 `400`）：调用方传入 1–64 位 `A-Z a-z 0-9 . _ -` 的合法 id 时原样回显，否则由 CoSec 生成。网关会将此值转发给下游。
- **`RateLimit-Limit`、`RateLimit-Remaining`、`RateLimit-Reset`**：当有匹配的限流规则完成计数时，放行响应（取剩余许可最少的规则）与 `429` 响应均携带；`429` 另带 `Retry-After`（[响应与响应头](../policies/rate-limiting.md#responses-and-headers)）。
- `503` 响应从不携带 `Retry-After`。

## 应用与空间 {#app-and-space}

客户端仅通过 HTTP 请求头发送 `CoSec-*` 参数（同名查询参数会被忽略，防止作用域信息泄露到访问日志和 `Referer` 头）。

| 参数 | 含义 | 条件属性 |
|---|---|---|
| `CoSec-Space-Id` | 应用内的空间；仅当主体在该空间拥有角色时接受（为空表示默认空间）。 | `scope.space`（及 `scope.roles`） |
| `CoSec-Device-Id` | 调用方声明的设备（除非策略或黑名单读取，否则仅供参考）。 | `environment.device` |
| `CoSec-Request-Id` | 仅请求头：请求 id（[响应头](#response-headers)）。 | |

代码中可通过 `CoSecParameters`（`me.ahoo.cosec.runtime.http` 的 `SPACE_ID`、`DEVICE_ID`、`REQUEST_ID`）引用这些请求头名。客户端不指定应用：`scope.app` 由凭证和宿主共同决定（[应用](./authentication.md#apps)）。

读取规则：

- 请求头名称不区分大小写。
- 允许重复发送同一请求头，前提是所有值完全相同；全部为空白（空串或仅 ASCII 空白）时视作未发送。
- 出现冲突值（包括空白值与非空白值并存）时，以 `400` `invalid-request` 拒绝。Unicode 空白字符（如不换行空格）因 `trim()` 会保留，视作非空白值。
- 授权过滤器绝不读取请求体。

作用域校验与客户端可控范围见[信任边界](../guide/security-model.md#trust-boundaries)、[角色与空间](./authentication.md#roles-and-spaces)和[角色权限](../policies/role-permissions.md)。业务代码应始终从[安全上下文](#accessing-the-security-context)读取已校验的作用域，切勿直接信任请求头。

## 访问安全上下文 {#accessing-the-security-context}

请求放行时，适配器绑定只读的 `SecurityContext`（`me.ahoo.cosec.api.context`），包含 `CoSecPrincipal`（`me.ahoo.cosec.api.principal`）与 `SecurityScope`（`me.ahoo.cosec.api.context`）。单元测试中的上下文注入见[测试你的应用](../policies/testing.md#testing-your-application)。

| 成员 | 内容 |
|---|---|
| `principal.id` | 主体 id；匿名调用方为 `(0)`。 |
| `principal.authenticated` | 主体是否经凭证认证。 |
| `tenantId` | 作用域的租户 id；匿名调用方为 `(0)`。 |
| `principal.attributes` | 凭证属性（令牌的 `attributes` 声明；API key 为 `apiKeyId`；网关之后为转发的 `claims`）。 |
| `scope.appId`、`scope.spaceId`、`scope.roles` | 已校验的应用、空间（默认空间为空串）及该空间内的裸角色名（`editor`，而非 `editor@team-a`）。不包含其他空间的角色和附加策略。 |
| `forwardedIdentity` | 网关之后为网关请求 id 与调用方凭证 id；其他情况为 `null`。 |
| `requestId` | CoSec 在审计记录、span 与 problem 响应体中使用的请求 id（客户端合法的 `CoSec-Request-Id` 或 CoSec 生成的 id）。 |
| `deviceId` | 客户端在 `CoSec-Device-Id` 中声明的设备（未传时为空）。仅校验单值形式，不代表设备真实性。 |

以下所有读取入口仅认可 CoSec 管道构造的上下文：其他过滤器或库写入 exchange、Reactor 上下文或 Servlet 请求 `SecurityContext.KEY` 的任意外部对象均视作无上下文，绝不会当作已认证主体。

**`java.security.Principal` 集成。** 在三个技术栈上，请求的 `java.security.Principal` 当且仅当 CoSec 认证了请求时才由 CoSec 提供：

- **经 CoSec 认证的请求：** `exchange.getPrincipal()`（WebFlux/网关）、`getUserPrincipal()` / `getRemoteUser()`（Spring MVC）以及处理器参数 `java.security.Principal` 均返回 CoSec 的 `principal`，覆盖容器或前置过滤器写入的原值。
- **CoSec 视作匿名的请求：** 保留请求原有状态，不覆盖外部安全层（如 Spring Security 或容器登录）的身份。判断 CoSec 视角下的调用方请始终读取 `SecurityContext`（`principal.authenticated`、`principal.id`）。
- 在 Spring MVC 上，经 CoSec 认证的请求调用 `isUserInRole` 返回 `false`、`getAuthType()` 返回 `null`；请通过 `SecurityContext` 或[代码中的权限检查](./checks.md)查询角色。异步分派（`ASYNC`）保留主体；请求结束后的 `ERROR` 分派不携带 CoSec 主体。

**统一的双形态读取入口。** 所有读取入口（`ReactiveSecurityContexts`、`ServerWebExchanges`、`ServletRequests`、`CoSecSecurityContextHolder`，均带 `@JvmStatic` 供 Java 调用）都提供两种方法：

- `requireSecurityContext()`：若 CoSec 未处理该请求，抛出带指引信息的 `IllegalStateException`。
- `securityContextOrNull()`：返回 `null`，调用方必须按“无上下文”处理，绝不可视作“无限制”。

**WebFlux 与网关：** 从 Reactor `ContextView` 或 `ServerWebExchange` 读取：

```kotlin
import me.ahoo.cosec.webflux.ReactiveSecurityContexts.requireSecurityContext
import me.ahoo.cosec.webflux.ServerWebExchanges.securityContextOrNull

fun currentUser(): Mono<String> =
    Mono.deferContextual { context -> Mono.just(context.requireSecurityContext().principal.id) }

// 手头有 exchange 时；CoSec 未处理该请求时返回 null
val securityContext = exchange.securityContextOrNull()
```

**网关过滤器与负载均衡器。** 在排在 `PipelineGatewayFilter` 之后的自定义 `WebFilter` 或 Spring Cloud Gateway `GatewayFilter` 中（[过滤器顺序](#filter-order)），使用 `ServerWebExchanges.securityContextOrNull()` 或 `requireSecurityContext()` 读取已校验的安全上下文（绑定属性在 `exchange.mutate()...build()` 后保持不变）。在 Spring Cloud LoadBalancer 扩展（`ReactorServiceInstanceLoadBalancer`）中，`ReactiveLoadBalancerClientFilter` 会将 `exchange.attributes` 传入 `RequestData`；请使用 `ServerWebExchanges.securityContextOrNull(requestData.attributes)`（Kotlin 中为 `requestData.attributes.securityContextOrNull()`）直接从内存读取已校验的安全上下文，切勿强转 `requestData.attributes[SecurityContext.KEY] as? SecurityContext`。该入口零解码请求头，并执行与读取 exchange 相同的管道来源信任校验，拒绝任何放入 `SecurityContext.KEY` 的伪造或手工构造对象：

```kotlin
import me.ahoo.cosec.webflux.ServerWebExchanges.securityContextOrNull

val securityContext = requestData.attributes.securityContextOrNull()
```

**Spring MVC：** 在处理器中直接声明 `SecurityContext` 参数（由 starter 注册的 `SecurityContextArgumentResolver` 解析，兼容阻塞、`suspend` 与异步处理器；可空参数在 CoSec 未处理该请求时为 `null`；自定义子类型交由你自己的解析器）：

```kotlin
@GetMapping("/orders/{id}")
suspend fun order(@PathVariable id: String, security: SecurityContext): Order = orders.find(security.tenantId, id)
```

处理器之外可从 `HttpServletRequest` 读取；仅在请求线程的阻塞代码中，也可从 `CoSecSecurityContextHolder` 读取：

```kotlin
import me.ahoo.cosec.webmvc.CoSecSecurityContextHolder
import me.ahoo.cosec.webmvc.ServletRequests.securityContextOrNull

val securityContext = httpServletRequest.securityContextOrNull()
// 仅限请求线程上的阻塞代码
val securityContext = CoSecSecurityContextHolder.requireSecurityContext()
```

`CoSecSecurityContextHolder` 基于 `ThreadLocal`，请求结束时自动清除。由于 Spring 在 `Dispatchers.Unconfined` 上运行 `suspend` 处理器，挂起恢复后可能切换至其他请求的线程：

- 当类路径包含 `io.micrometer:context-propagation` 且开启 `spring.reactor.context-propagation=auto` 时，Spring 会在每次恢复时还原持有者。
- 否则，在进入 `suspend` 处理器前持有者即被解绑（`requireSecurityContext()` 立即报错并提示改用参数，`securityContextOrNull()` 返回 `null`），且该请求后续拦截器与过滤器也保持未绑定。注意：若 `suspend` 处理器在某个阻塞请求的线程上恢复，仅在挂起后读取持有者会读到另一个请求的上下文——因此请始终优先使用参数或 `HttpServletRequest`。

启动日志中以 `CoSecSecurityContextHolder in suspend handlers` 开头的行会指明当前模式。异步处理器（`Callable`、`DeferredResult`）及自定义线程同样没有持有者，请使用参数或 `HttpServletRequest`。

绑定的上下文仅供请求进行期间的 [`AuthorizationChecker`](./checks.md#how-a-check-relates-to-the-request-pipeline) 使用：适配器结束请求后（包括 Spring MVC 的 `ERROR` 分派），对其发起的所有检查都返回 `false`。切勿缓存该上下文或传递给后台任务（[不是请求的工作](./checks.md#work-that-is-not-the-request)）。

## 代理后的客户端 IP {#client-ip-behind-proxies}

策略、限流键、黑名单和审计事件通过 `environment.ip` 读取客户端 IP。CoSec 仅从单一可信来源读取一次，具体方式取决于 `server.request.header.forwarded.strategy`（或已弃用的 `server.forward-headers-strategy`，其中 `native` 等价于 `web-server`；Spring Boot 在 Kubernetes、Cloud Foundry、Heroku 等云平台上会自动设为 `web-server`）。启动日志中以 `(PIP-16)` 结尾的一行会打印生效的读取方式。

| 服务器与策略 | 客户端 IP 来源 | `cosec.authorization.remote-ip.max-trusted-index` |
|---|---|---|
| 任意服务器，`none`（非云平台默认） | `X-Forwarded-For` 从右数第 N 个条目；无该头时取连接对端 | 前置代理数量（默认 `1`）；`0` 仅读取对端 |
| Tomcat，`web-server`（或配置了 `server.tomcat.remoteip.remote-ip-header` / `protocol-header`） | Tomcat `RemoteIpValve` 解析出的地址；CoSec 不再读取请求头 | 必须留空（由 Tomcat 的 `internal-proxies` / `trusted-proxies` 控制）；设置会导致启动失败 |
| Reactor Netty 或 Jetty，`web-server` | `X-Forwarded-For` 从右数第 N 个条目（绝不取服务器从客户端可写头解析的地址）；无该头时取不到 | 至少为 `1`；设为 `0` 导致启动失败 |
| `framework`，或会改写请求的 `ForwardedHeaderFilter` / `ForwardedHeaderTransformer` bean | 启动失败（Spring 过滤器会信任客户端可控的最左侧条目） | |
| CoSec 无法识别的服务器上的 `web-server`（如外部容器中的 WAR） | 启动失败：请设为 `none` 并配置该索引 | |

- 从右侧计数可精准定位最外层代理追加的地址，忽略客户端在左侧伪造的值（多行 `X-Forwarded-For` 按顺序合并；条目数不足时取最左侧）。
- 带端口、方括号或 IPv6 zone 的地址（`192.0.2.1:8080`、`[2001:db8::1]:443`、`fe80::1%en0`）会提取纯地址；绝不执行反向 DNS 查询。
- 非法地址（`unknown`）或服务器未报告对端（如监听 Unix 域套接字的 Reactor Netty 且未通过代理传入 `X-Forwarded-For` 及索引 ≥ `1`）会使 `environment.ip` 不可用（而非空串），从而让读取 IP 的 `DENY` 或黑名单失败即拒绝，返回 `503`。
- CoSec 只读 `X-Forwarded-For`。仅写 RFC 7239 `Forwarded` 头的代理必须覆盖或剥离客户端的 `X-Forwarded-For`。客户端直连的宿主须将 `max-trusted-index` 设为 `0`（配合 `none`）；默认值 `1` 生效时，启动日志会提示该风险。

## 请求属性 {#request-attributes}

条件既可读取客户端写入的 HTTP 属性（`http.header.<name>`、`http.origin`、`http.referer` 及其主机），也可读取适配器写入、客户端无法伪造的**请求属性**（`request.attributes.<name>`）。网关过滤器会设置 `request.attributes.cosec.audit.routeId`（匹配的路由 id）和 `request.attributes.cosec.identity.forward`（在[接收身份](#forwarding-the-identity)的路由上为 `true`，其余为 `false`）。属性名称与多值请求头规则见[策略语言](../policies/language.md)，客户端可控边界见[信任边界](../guide/security-model.md#trust-boundaries)。

请求之外的事实由 `AttributeProvider` bean 作为**外部属性** `ext.<provider>.<name>` 提供，仅在候选语句读取时按需获取（[缺失的外部属性](../guide/security-model.md#missing-external-attributes)）：

| 属性 | 提供方 | 值 |
|---|---|---|
| `ext.ip2region.country`、`.province`、`.city`、`.isp` | `cosec-ip2region`（`cosec.ip2region.enabled`，默认开启） | 内嵌 [ip2region](https://github.com/lionsoul2014/ip2region) 归属地查询（内置 IPv4 库；IPv6 通过 `cosec.ip2region.ipv6-location` 指定）。未被数据库覆盖的地址（无 IPv6 库时的 IPv6 或无 IP）为不可用；未知字段（如私网地址的国家）为缺失。 |
| `ext.blacklist.principal`、`.ip`、`.device` | 自定义 `BlacklistAttributeProvider` bean | 请求是否命中黑名单（[黑名单](../guide/security-model.md#blacklist)）。 |

```json
{ "eq": ["ext.ip2region.country", "中国"] }
```

地域封锁使用针对上述属性的 `DENY`：`country in [...]` 不会封锁私网地址（国家缺失），而无法定位的地址（如无 IPv6 库时的 IPv6）会返回 `503`。若要仅放行白名单国家，请改写为 `not in [允许列表]`（同时匹配缺失）；若需放行无法定位的客户端，为 `DENY` 声明 `onMissing: nomatch`（[缺失的外部属性](../guide/security-model.md#missing-external-attributes)）。自定义提供者见[扩展 CoSec](../architecture/extending.md)。

## CORS {#cors}

CoSec 本身不设置 `Access-Control-*` 响应头。浏览器预检请求是不带凭证的 `OPTIONS` 请求；若 CoSec 之前没有 CORS 过滤器，管道会将其按匿名 `http:OPTIONS` 求值（无放行语句即返回 `401`），而 Spring MVC/WebFlux 处理器映射级的 CORS（`@CrossOrigin`、`addCorsMappings`）运行在 CoSec 之后，既拦截不到预检，也无法为 CoSec 拒绝响应补充 CORS 头。

**声明一个 `CorsConfigurationSource` bean**（WebMVC 或 WebFlux），starter 就会自动在 CoSec 之前注册 CORS 过滤器，直接应答预检请求并为拒绝响应附加 CORS 头：

| 配置方式 | 预检请求（`OPTIONS` + `Origin` + `Access-Control-Request-Method`） | 被拒绝的请求（`401`） |
|---|---|---|
| 无配置 | `401`，无 CORS 头（浏览器拦截） | 无 CORS 头 |
| 放行匿名 `http:OPTIONS` 的语句，但无 CORS 配置 | `200`，无 `Access-Control-*` 头（浏览器同样拦截） | 无 CORS 头 |
| 上述语句 + 处理器级 CORS（`@CrossOrigin` / `addCorsMappings`） | `200` 且带 CORS 头 | 无 CORS 头（脚本无法读取 problem 响应体） |
| **`CorsConfigurationSource` bean**（starter 过滤器）或网关 `globalcors` | 任意路径均返回 `200` 及 CORS 头，不经过 CoSec 管道 | 同样带 CORS 头，脚本可读取拒绝详情 |

- **Spring MVC 与 WebFlux：** 声明 `org.springframework.web.cors.CorsConfigurationSource`（MVC，排除 Spring 自带的 `HandlerMappingIntrospector`）或 `org.springframework.web.cors.reactive.CorsConfigurationSource`（WebFlux）。starter 会自动在 `PipelineWebFilter`（`1000`）前注册 `OrderedCorsWebFilter`（`999`），或在 `PipelineServletFilter`（`-9999`）前注册 `CorsFilter`（`-10000`）。若应用自行声明了 `CorsFilter` 或 `CorsWebFilter` bean，starter 不再重复注册，顺序由应用自理。
- **Spring Cloud Gateway：** 配置 `spring.cloud.gateway.server.webflux.globalcors`，它会在路由匹配阶段先于 `PipelineGatewayFilter` 生效。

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

启用 starter 的 CORS 过滤器后：

- **预检请求**由过滤器直接依据 `CorsConfigurationSource` 应答，不进入管道（不触发策略、限流、黑名单、审计或指标）。不带 `Access-Control-Request-Method` 的普通 `OPTIONS` 仍经管道决策。
- **非预检请求**照常经管道决策，所有响应（包括拒绝）均附加 CORS 头。未被允许的 origin 会在进入管道前被过滤器以普通 `403` 拒绝（无 problem 响应体、`CoSec-Request-Id` 或决策事件）。
- 将浏览器所需的所有 origin、方法和请求头写入 `CorsConfigurationSource`：`@CrossOrigin` 与 `addCorsMappings` 仅对预检后的实际请求生效。需允许 `Authorization`、`Content-Type`、`CoSec-Device-Id`、`CoSec-Space-Id`、`CoSec-Request-Id`，并暴露 `CoSec-Request-Id`、`RateLimit-Limit`、`RateLimit-Remaining`、`RateLimit-Reset`、`Retry-After`（[客户端 CORS](./clients.md#cors)）。

以下场景展示了策略层对 `http:OPTIONS` 的处理（有/无放行语句）：

<<< @/examples/clients/scenarios/a-preflight-is-permitted-where-a-statement-says-so.json [scenarios/a-preflight-is-permitted-where-a-statement-says-so.json]

<<< @/examples/clients/scenarios-closed/a-preflight-is-denied-without-a-statement.json [scenarios-closed/a-preflight-is-denied-without-a-statement.json]

## 网关 {#gateway}

在 Spring Cloud Gateway 上，`PipelineGatewayFilter` 先于所有路由过滤器授权经路由的请求。与 `PipelineWebFilter` 的区别：

- 仅作用于网关路由；未匹配任何路由的请求及网关自身的 Actuator 端点不经它处理，因此在应用端口暴露 `health` 以外的 Actuator 端点会阻止启动（[网关上的 actuator](#actuator-on-a-gateway)）。
- 不加载路由映射，所有请求均为 `http:path:<path>` 上的 `http:<METHOD>`（`HEAD` 为 `http:GET`）。
- 向下游转发管道的 `CoSec-Request-Id`（覆盖客户端传值），在 `Permit` 时向接收身份的路由转发 `CoSec-Identity`（[转发身份](#forwarding-the-identity)），并在未开启 `cosec.gateway.identity.forward-authorization=true` 时剥离请求头、查询参数与 Cookie 中的所有客户端凭证。

**路由级应用。** 路由元数据 `cosec-app-id` 优先于 `cosec.authorization.scope.app-id` 指定该路由所属应用，拒绝应用不匹配的凭证（`403` `scope-rejected`）并启用对应应用的角色绑定与 `DENY`（[应用](./authentication.md#apps)、[信任边界](../guide/security-model.md#trust-boundaries)）。其值必须为字符串（纯数字应用名须加引号如 `"2024"`）；非字符串或非法应用 id 会使该路由的所有请求返回 `500`。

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

下游服务既可信任网关转发的身份（[网关之后的服务](#services-behind-the-gateway)），也可运行自己的执行管道重新校验令牌（[网关之后](./authentication.md#behind-a-gateway)）。

**开箱即用的网关。** `cosec-gateway-server` 已发布镜像 `ahoowang/cosec-gateway:<version>` 与 `ghcr.io/ahoo-wang/cosec-gateway`：

```bash
docker run -p 8080:8080 -e SPRING_DATA_REDIS_URL=redis://redis:6379 -e COSEC_JWT_SECRET=... ahoowang/cosec-gateway:<version>
```

请先发布平台文档（[快速开始](../guide/quick-start.md#publish-the-platform-document)），否则所有路由请求返回 `503`。默认配置见 [`application.yaml`](https://github.com/Ahoo-Wang/CoSec/blob/main/platform/gateway-server/src/main/resources/application.yaml)（挂载的 `config/application.yaml` 逐键覆盖），Kubernetes Kustomize 清单见 [`k8s/`](https://github.com/Ahoo-Wang/CoSec/tree/main/k8s)（[Kubernetes](../operations/deployment.md#kubernetes)）。镜像在管理端口 `8081` 暴露 `health` 与 `prometheus`，在网关端口提供 `/livez` 与 `/readyz`。

### 应用上的 actuator {#actuator-on-an-application}

在 CoSec 过滤器覆盖的范围内，Actuator 端点与普通请求无异（首个平台文档加载前为 `503`，之后受策略管控）。具体覆盖范围取决于技术栈与端口布局：

| 服务器 | 应用端口 | 独立 `management.server.port` |
|---|---|---|
| WebFlux，执行策略（`enforce` + `caller: credential`） | 经 CoSec（首份平台文档前 `503`，之后匿名 `401`） | 同样经 CoSec：Spring Boot 管理服务器会收集应用的 `WebFilter` 与 `RouterFunction`（控制器返回 `404`）；CoSec 自带的控制/登录路由返回 `404`。请使用 `tcpSocket` 探针，切勿用 HTTP 探测。 |
| WebFlux，转发身份闸门（`gateway` 模式或 `caller: forwarded-identity`，如控制面镜像） | 经 CoSec 身份闸门 | 同样经闸门：不带 `CoSec-Identity` 的请求以匿名放行，Spring 探针正常应答（存活 `200`；持有文档的宿主就绪前为 `503`，`gateway` 模式立即就绪）。非法/过期/含未知 `crit` 的身份头仍会被拒（`400`/`401`/`503`）。CoSec 自带路由返回 `404`。 |
| WebMvc | 经 CoSec | 不经 CoSec：Actuator 为 Spring 原生响应（存活 `200`，文档加载前就绪为 `503`，之后 `200`）；应用控制器、函数式路由、控制 API 与登录路由均返回 `404`。 |
| 网关（[网关上的 actuator](#actuator-on-a-gateway)） | 仅网关路由 | 不经 CoSec：Actuator 为 Spring 原生响应；不提供网关路由与控制 API。 |

单端口或 `management.server.port` 与 `server.port` 相同时，所有行均按“应用端口”列行为运行。

- **HTTP 就绪探针需策略放行：** Spring Boot 4 默认开启探针（`management.endpoint.health.probes.enabled=true`）。用以下策略允许匿名 `GET` 探针路径（首个平台文档发布前仍返回 `503`）：

  <<< @/examples/probes/documents/platform.json [probes policy and binding]

- **存活/启动探针不得依赖文档：** 执行策略的应用端口在首份文档发布前对 HTTP 存活探针返回 `503`，会导致 kubelet 循环重启。WebMvc 请指向管理端口，WebFlux 请在应用端口使用 `tcpSocket` 探针。
- **WebFlux 管理端口会暴露 `RouterFunction`：** Spring Boot 会在管理端口上于 CoSec 管道之后提供应用自己的 `RouterFunction`。若某函数式路由不应在管理端口响应，请检查底层连接端口（Reactor Netty 为 `HttpServerRequest.connectionHostAddress()`），切勿读取可被转发头改写的 `ServerHttpRequest.localAddress`。CoSec 自带的控制与登录路由均校验连接端口，在其他端口一律返回 `404`（包装请求的自定义 `WebFilter` 必须继承 `ServerHttpRequestDecorator` 或使用 `request.mutate()`，否则 CoSec 无法识别端口，自带路由返回 `404` 并记录 `WARN`）。
- **不经 CoSec 的管理端口须依靠网络隔离：** 仅暴露允许触达该端口的调用方访问的内容。

### 网关自己的处理器 {#the-gateways-own-handlers}

`PipelineGatewayFilter` 仅决策网关路由。应用自身的控制器（顺序 `0`）、`RouterFunction` bean（顺序 `-1`）以及自定义 `HandlerMapping` bean（如 WebSocket 的 `SimpleUrlHandlerMapping`）会绕过网关路由（顺序 `1`）由网关直接应答，未经任何 CoSec 授权。

在 `enforce` 模式下，带有此类应用自建处理器的网关宿主会启动失败并逐一列出（[故障排查](../operations/troubleshooting.md#startup-fails-on-the-gateways-own-handlers)）。请将它们迁至网关后的服务由路由保护，或在 `cosec.gateway.unprotected-handlers` 中显式列出已由其他机制保护的 bean 名称（启动时以 `INFO` 记录；拒绝 `*` 通配符；未匹配的名称忽略）。

### 网关上的 actuator {#actuator-on-a-gateway}

因 `PipelineGatewayFilter` 只覆盖网关路由，暴露在应用端口的 Actuator 端点不受 CoSec 保护，而 `gateway` 端点甚至可以改写路由、将用户身份导向攻击者主机。因此执行策略的网关若在应用端口上暴露 `health` 以外的 HTTP Actuator 端点（`management.server.port` 未设置或等于 `server.port`），将拒绝启动（[故障排查](../operations/troubleshooting.md#startup-fails-on-an-exposed-actuator-endpoint)）。

任选以下方案之一：

- 使用固定且网络隔离的 `management.server.port`（切勿设为随机端口 `0`，否则 Spring Cloud Gateway 会在管理端口也提供网关路由）。
- 通过 `management.endpoints.web.exposure.include` 仅暴露 `health`（Spring Boot 默认值）。
- 在 `cosec.gateway.unprotected-endpoints` 中声明已由外部保护的端点（永不接受 `gateway`）。

### 过滤器顺序 {#filter-order}

`cosec-gateway` 注册三个具有固定顺序契约的过滤器：

| 过滤器 | 类型 | 顺序 | 职责 |
|---|---|---|---|
| `IdentityStripFilter` | `GlobalFilter` | `Ordered.HIGHEST_PRECEDENCE` | 先于其他任何过滤器，无条件剥离客户端发来的 `CoSec-Identity`，无论 `cosec.pipeline.mode` 或 `cosec.enabled` 如何配置。 |
| `PipelineGatewayFilter` | `GlobalFilter` | `Ordered.HIGHEST_PRECEDENCE + 10` | 严格先于 Spring Cloud Gateway 的 `RouteToRequestUrlFilter`（`10000`）和 `ReactiveLoadBalancerClientFilter`（`10150`）授权请求，剥离凭证（除非 `forward-authorization=true`）与方法覆盖头，绑定已校验的 `SecurityContext`（[访问安全上下文](#accessing-the-security-context)），并设置 `CoSec-Request-Id` 与 `CoSec-Identity`。 |
| `IdentityHeadersFilter` | `HttpHeadersFilter`（`REQUEST`） | 最后一跳（路由过滤器） | 在所有全局与路由过滤器之后、Netty 或 WebSocket 构建出站请求时运行，确保后端只收到管道转发的 `CoSec-Identity`（或不带该头），并剥离 CoSec 负责请求头的其他分隔符写法（如 `CoSec_Identity`）。 |

由于 `PipelineGatewayFilter` 运行在路由解析与负载均衡之前，`401`、`403` 与 `429` 会立即短路返回，绝不会进入下游 `GatewayFilter` 或负载均衡器。

### 转发身份 {#forwarding-the-identity}

对已认证主体的 `Permit`，网关默认通过 `CoSec-Identity` 头向符合条件的下游路由转发已校验身份（`cosec.gateway.identity.enabled` 默认开启），下游服务无需自备 JWT 密钥、策略文档或 Redis。

**接收身份的路由。** 元数据声明 `cosec-identity: true` 的路由，或未声明该元数据且 URI scheme 为 `lb` 的已注册内部服务路由（`lb://`、`lb:http://`、`lb:https://`、`lb:ws://` 或 `lb:wss://`）会接收身份。判定依据匹配到的路由本身，不受负载均衡器后续改写目标 URI 影响。其他路由（含运行时动态添加的路由）均不接收身份；设置 `cosec-identity: false`（或 `true` 以外的任意值）可在包括 `lb://` 在内的任意路由上禁止转发：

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
              uri: https://partner.example.com   # 无元数据：不接收身份
              predicates:
                - Path=/partner/**
```

**防伪造。** `IdentityStripFilter` 在最前剥离客户端发来的 `CoSec-Identity`，`IdentityHeadersFilter` 在最后一跳确保只有管道写入的值（或无值）发往后端——即便 `cosec.enabled=false` 或某路由过滤器试图添加该头也是如此。执行策略的 WebFlux/WebMvc 宿主同样会在处理器前剥离 `CoSec-Identity`。引用 `http.header.cosec-identity` 的条件无法编译。

**不转发身份的情形：** 匿名 `Permit`、被拒绝的请求、不接收身份的路由、认证器未给出凭证的主体（CoSec 的令牌与 API key 认证器总会给出），或 `cosec.gateway.identity.enabled=false`。

**路由与过滤器注意事项：**

- **由路由决定而非改写后的 URL：** 切勿在接收身份的路由上叠加改写目标 URL 的过滤器（如 `RequestHeaderToRequestUri`、`SetRequestUri`），否则身份（及 `forward-authorization` 下的凭证）会被发往改写后的目标地址。
- **第二条路由（`forward:` / `CircuitBreaker` 降级）：** 会经管道重新决策且绝不继承第一条路由的身份。由于凭证已被剥离，第二条路由会视作匿名请求（哪怕是 `lb://` 降级路由），除非第一条路由同时满足接收身份且开启 `forward-authorization`，或过滤器自行写入凭证。第二条路由接管后将禁止重发第一条路由：请将 `Retry` 写在被转发的目标路由上（写在 `forward:` 路由上重试会返回 `500`），并将 `CircuitBreaker` 排在 `Retry` 之前（默认过滤器中的 `Retry` 请迁至具体路由）。注意 `fn:` / `stream:` 路由不执行 `HttpHeadersFilter`，自定义过滤器必须使用 `exchange.mutate()` 或 `ServerWebExchangeDecorator`，不可替换为无关的 `ServerWebExchange` 实现。
- **请求头变体写法：** 最后一跳的 `IdentityHeadersFilter` 还会剥离 `CoSec-Identity`、`CoSec-Request-Id`、`CoSec-Space-Id`、`CoSec-Device-Id`、API key 头以及方法覆盖头（`X-HTTP-Method-Override`、`X-HTTP-Method`、`X-Method-Override`）将 `-` 换为其他字符的写法（如 `CoSec_Identity`、`X_API_Key`、`X_HTTP_Method_Override`），防止 CGI 风格后端折叠头名（`cosec.enabled=false` 时仅处理 `CoSec-Identity`）。其他头（如 `X-Forwarded-For`）保持原样；未指定顺序的第三方 `HttpHeadersFilter` 可能排在 CoSec 之后。
- **响应缓存（`LocalResponseCache`）：** 因 CoSec 在缓存前已剥离 `Authorization` 与 Cookie，CoSec 会将租户、主体、凭证、应用、空间与角色（在第二条路由上叠加第一条路由的调用方）并入所有路由的缓存键。匿名调用方共享缓存，无凭证 id 的主体不共享。每次请求仍先经 CoSec 决策，命中缓存时返回缓存中保留的响应头（含原 `CoSec-Request-Id` 与 `RateLimit-*`）。手动构造 `ResponseCacheManagerFactory` 时，请传入 CoSec 的 `CacheKeyGenerator` bean。
- **查询/表单 `_method` 参数：** 网关剥离方法覆盖头，但 `_method` 参数仍会透传至后端。网关后的 CoSec 服务启动时会拒绝 Spring 隐藏方法过滤器；其他后端请保持 `spring.mvc.hiddenmethod.filter.enabled=false`（默认）。

**格式。** 紧凑 JSON 的无填充 base64url 编码（版本 `1`，Schema 见 [`schema/8.1/cosec-identity.schema.json`](https://cosec.ahoo.me/schema/8.1/cosec-identity.schema.json)）：

| 成员 | 内容 |
|---|---|
| `v` | `1`。 |
| `tenant`、`sub` | 网关校验的租户与主体 id。 |
| `scope` | 网关解析出的 `{app, space}`。 |
| `roles` | 该空间中参与决策的裸角色名（非令牌中全部 `role@space`）。 |
| `memberships` | `{spaces, attachments}`：主体在其余各空间的角色（默认空间键为 `""`，不重复 `scope.space`）及按成员关系顺序排列的附加策略 id。网关总是写出（无内容时为 `{"spaces":{},"attachments":[]}`）以证明完整性；`HttpControlService` 仅在收到时转述。按转发身份执行策略的宿主（`cosec.pipeline.caller=forwarded-identity`，如控制面宿主）强制要求 `memberships`，确保主体附加 `DENY` 与跨空间 `subject.roles` 检查与网关一致生效。 |
| `auth` | `{method, kind, jti, exp, iat, capped, session}`：认证方式（`jwt`、`api-key` 或自定义非空名）、凭证种类 `kind`（`person`，其余或缺失视作工作负载——工作负载从不审批、非信任根、无 break-glass；将 `api-key` 或 `service` 标为 `person` 以 `400` 拒绝）、`jti` 或 key id、凭证 `exp` 及可选 `iat`（不晚于 `exp`）；仅 CoSec `jwt` 携带 `session`（`sid`、`auth_time`、`generation`，用于登录时间与[切换租户与应用](./authentication.md#switching-tenant-and-app)）；角色受限时带 `capped: true`（在下游同样屏蔽主体绑定与附加策略授权，保留 `DENY`）。仅 `person` 的 `jwt` 具备 break-glass。绝不含凭证本身。 |
| `iat` | 网关生成该请求头的 epoch 秒时间。 |
| `rid` | 网关的 `CoSec-Request-Id`。 |
| `claims` | 仅包含 `cosec.gateway.identity.claims` 中列出的属性（来自令牌 `attributes` 或 API key 的 `apiKeyId`）：字符串、布尔值和精确 JSON 数字（`Byte`/`Short`/`Int`/`Long`、`Long` 范围内的 `BigInteger`、有限 `Float`/`Double`、可被 `Double` 精确表示的 `BigDecimal`）。 |
| `crit` | 读取方必须理解的成员路径列表（如 `"auth.kind"`）。未列于此的未知成员会被忽略；列入 `crit` 且不认识的成员会导致失败即拒绝，返回 `503` `unavailable`。8.1 写入方不写此字段。 |

绝不携带：令牌、API key、Cookie 或其他请求头、策略正文、命中语句、外部属性值或客户端 IP。

**编码失败即拒绝。** 若编码结果超过 `cosec.gateway.identity.max-size`（默认 6 KB）、所列声明类型不支持/数值无法精确表示/`NaN`/无穷大或超过 1024 字符，或凭证永不过期（如未设 `expires-at` 的 [API key](./authentication.md#api-keys)），网关返回 `500` `internal-error` 并记录日志，绝不截断。

**凭证剥离。** 默认情况下，网关从所有转发请求中移除客户端凭证：`Authorization` 头、API key 头（`cosec.pipeline.api-key-header`）、`authorization` 查询参数，以及 `Cookie` 头（及后续过滤器或 `forward:` 处理器读取的 Cookie，不受 `cosec.pipeline.allow-cookie-token` 影响）中不区分大小写的 `authorization` Cookie。其余 Cookie 逐字节保留；移除令牌项时连带移除一个 `;`，清空后不再发送该 `Cookie` 头并去除开头空白；若开头 `$Version` 借 `,` 隐藏了令牌，或剩余 `$Version` 会移至开头，则整个移除该头及其解析结果。

仅当下游服务需要重新校验令牌或代表调用方访问其他 API 时，才开启 `cosec.gateway.identity.forward-authorization=true`：此时凭证**仅**发往接收身份的路由（`lb://`、`lb:http://`、`lb:https://`、`lb:ws://`、`lb:wss://` 或 `cosec-identity: true`，与 `cosec.gateway.identity.enabled` 无关），且**仅**在管道接受了该凭证时转发——过期、吊销或无效的令牌即使在匿名放行的公开路由上也不会离开网关。

### 网关之后的服务 {#services-behind-the-gateway}

下游服务配置 `cosec.pipeline.mode=gateway`（默认为 `enforce`）并引入对应 Web 适配器（`cosec-webflux` 或 `cosec-webmvc`）。此模式下 JWT 默认关闭；若服务同时签发令牌，需设置 `cosec.jwt.enabled=true`：

```yaml
cosec:
  pipeline:
    mode: gateway
    identity:
      only-gateway-can-reach: true   # 必填确认项；未配置时拒绝启动
```

在 `gateway` 模式下，`IdentityGate` 读取 `CoSec-Identity`，starter 不装配认证器、快照、路由映射、限流、控制面、`AuthorizationChecker` 或 Redis（类路径上的 `cosec-cocache` 不会被使用，除非开启 `cosec.jwt.enabled=true` 以保存吊销记录，此时需同时具备 Redis 与 CoCache，见[模块](../guide/introduction.md#modules)）。由于服务无条件信任收到的 `CoSec-Identity`，**必须确保仅网关能够访问它**——网络隔离及启动检查（含拒绝 Spring 隐藏方法过滤器）见[网关后面的服务](../operations/deployment.md#services-behind-the-gateway)。

| 请求 | 响应 |
|---|---|
| 无 `CoSec-Identity` | 按匿名主体 `(0)` 继续；由业务代码决定可见范围。 |
| 有效身份 | 按该主体及作用域继续。 |
| 无法解析（非法 base64url/JSON、重复键、畸形 `crit`、重复角色、`iat`/`exp` 超过 9999 年）、重复发送、超过 `cosec.pipeline.identity.max-size`（默认 8 KB），或应用与 `cosec.authorization.scope.app-id` 不符 | `400` `invalid-request` |
| 在按转发身份执行策略的宿主（`cosec.pipeline.caller=forwarded-identity` 或进程内控制面门面）上缺少 `memberships` | `400` `invalid-request` |
| 未知版本、`iat` 在未来，或缺少 `auth.exp` | `401` `token-invalid` |
| `crit` 包含本服务不认识的成员（计入 `cosec.identity.refused{problem=unavailable}` 并记日志；请升级服务） | `503` `unavailable` |
| `auth.exp` 已过期，或 `iat` 早于 `cosec.pipeline.identity.max-age`（默认 60 秒） | `401` `token-expired` |

时间校验允许 `cosec.authentication.revocation.skew`（默认 5 秒）时钟偏差。`max-age` 用于限制内网重放（吊销只在网关检查）。响应回显网关的 `CoSec-Request-Id`。

**请求头大小上限。** 超出服务器请求头上限的请求在进入 CoSec 前即被拒绝（Reactor Netty 与 Jetty 返回 `431`，Tomcat 返回不带 CoSec problem 的 `400`）。在读取 `CoSec-Identity` 的宿主上若未配置 `server.max-http-request-header-size`，starter 会自动按 `cosec.pipeline.identity.max-size` + 8 KB（默认 16 KB）设置 `ServerProperties.maxHttpRequestHeaderSize`（启动日志会打印生效值；请读取绑定后的 `ServerProperties` bean 而非 `Environment`，见[计算得出，而非配置](../operations/configuration.md#computed-not-configured)）。

放行请求的[安全上下文](#accessing-the-security-context)包含：

| 成员 | 内容 |
|---|---|
| `principal.id`、`tenantId` | `sub` 与 `tenant`（无身份头时均为 `(0)`）。 |
| `scope.roles` | `roles`。 |
| `principal.attributes` | `claims`。 |
| `scope.appId`、`scope.spaceId` | `scope.app` 与 `scope.space`。 |
| `forwardedIdentity.gatewayRequestId`、`forwardedIdentity.credentialId` | 网关 `rid` 与凭证 id（`auth.jti`）。 |
| `requestId` | 网关的 `CoSec-Request-Id`。 |
| `deviceId` | 请求的 `CoSec-Device-Id`（同样遵循单值规则，否则 `400`）。 |

`auth.session` 与 `auth.iat` 会原样保留，供下游基于有效会话执行租户切换；不含这些字段的身份（API key 或旧版网关）可正常读取但无法切换。下游服务严格校验身份格式，因此升级时请先升级下游服务再升级网关。配置了 `cosec.authorization.scope.app-id` 的服务会拒绝声明其他应用或未声明应用的身份（`400` `invalid-request`）。

**测试下游服务。** 本地测试可使用 `cosec-testkit` 中的 `IdentityHeader`（稳定 API，无需 opt-in）；它会编码并回读校验，输入有误时抛异常并指明出错字段：

```kotlin
// 模拟网关为 CoSec 令牌转发的请求头（自动填充 jti、auth.iat、iat、rid 与会话）。
val header = IdentityHeader.forSubject("alice", tenant = "acme", app = "order", roles = setOf("clerk"))
webTestClient.get().uri("/orders/1").header(IdentityHeader.NAME, header).exchange()
```

- `IdentityHeader.of(identity)` 可编码任意 `Identity`（`cosec-spi`），包括 API key、角色受限凭证和自定义声明。
- `IdentityHeader.withToken(token, verifier, revocations, claims)` 通过 CoSec 认证器与签发器从真实令牌生成请求头（测试租户切换等依赖真实会话的流程时请用此方法，而非 `forSubject` 构造的模拟会话）。
- **一分钟有效期：** 无论 `validFor` 多长，身份头超过 `cosec.pipeline.identity.max-age`（60 秒 + 5 秒时钟偏差）即失效；请按请求生成，勿在测试类间复用。

切勿将 `cosec-testkit` 引入生产类路径，并确保仅网关可访问该服务。

## 控制面路由 {#control-plane-routes}

引入 `cosec-control` 与 `cosec-cocache` 后，starter 在 WebFlux 和 WebMvc 宿主上以函数式路由于 `{cosec.control.http.base-path}/v1`（默认 `/cosec/control/v1`）挂载控制面 HTTP API。接口操作见[策略测试](../policies/testing.md)与[解释一个决策](./checks.md#explaining-a-decision)。

- **先经管道：** 控制请求作为普通请求通过宿主管道，文档需先放行它（例如允许已认证调用方在 `http:path:/cosec/control/v1/**` 上执行 `http:POST`）。在通过 `cosec-migrate publish` 发布首份平台文档前（[快速开始](../guide/quick-start.md#publish-the-platform-document)），所有请求均返回 `503`。
- **再经控制面授权：** 每次调用按请求主体在 `cosec.control.app-id`（默认 `cosec-control`，默认空间）基于已确认为最新的文档再次授权。两种栈上匿名请求均在读取请求体前返回 `401`。租户隔离先于策略无条件生效：租户主体只能操作本租户文档。
- **请求体上限：** WebMvc 最多读取文档上限加 2 MB（10 MB），超限时直接返回 `400` `invalid-request` 且不读请求体；WebFlux 受 `spring.codec.max-in-memory-size`（默认 256 KB）限制，接收大文档的宿主请按需调大。
- **网关宿主：** 因 `PipelineGatewayFilter` 仅覆盖网关路由，starter 会额外挂载一个仅限控制面基础路径的 `PipelineWebFilter`。

除前文标准 problem 类型外，控制 API 还返回 `not-found`（`404`）、`conflict`（`409`）、`gone`（`410`）、`precondition-failed`（`412`）、`unprocessable`（`422`）和 `precondition-required`（`428`）。客户端可修正的错误（`400`、`409`、`410`、`412`、`422`、`428`）在 `detail` 字段说明请求问题（绝不泄露原始异常信息）；`401`、`403`、`404`、`500` 与 `503` 不含 `detail`，绝不透露文档、变更或 `DENY` 是否存在。存储文档或记录损坏时返回 `500`。

**下一步：** 签发、刷新和吊销适配器读取的令牌，见[认证](./authentication.md)。
