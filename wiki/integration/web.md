---
title: "Web Integration"
description: "Wire CoSec into Spring WebFlux, Spring MVC or Spring Cloud Gateway, map routes to actions, and read its decisions in your code."
---

# Web Integration

For developers wiring CoSec into a web application or gateway. This page covers choosing an adapter, how requests move
through CoSec, route maps, HTTP responses and problem bodies, `CoSec-*` headers, reading the security context, client
IP resolution, CORS, gateway forwarding, and control-plane routes. It is the canonical home of CoSec's HTTP status
mapping and problem vocabulary.

## Choosing an adapter

Add the adapter module for your stack alongside `cosec-spring-boot`. All three adapters delegate to the same `Pipeline`,
so they return byte-for-byte identical responses for the same request.

| Stack | Module | Filter registered by starter | Order |
|---|---|---|---|
| Spring WebFlux | `cosec-webflux` | `PipelineWebFilter` (`WebFilter`) | `1000` |
| Spring MVC | `cosec-webmvc` | `PipelineServletFilter` (servlet `Filter`, all URLs) | `-9999` |
| Spring Cloud Gateway | `cosec-gateway` | `PipelineGatewayFilter` (`GlobalFilter`) | `HIGHEST_PRECEDENCE + 10` |

On WebMvc and WebFlux, CoSec runs after Spring Boot's request-rewriting filters so it authorizes the request that will
actually execute (for example, `spring.mvc.hiddenmethod.filter.enabled` at `-10000` rewrites `POST` with
`_method=DELETE` to `DELETE` before CoSec evaluates it). Any custom filter that rewrites the HTTP method or path must
also run before CoSec. Spring Cloud Gateway disables `spring.webflux.hiddenmethod.filter.enabled=false` ahead of all
other property sources so forwarded methods are never rewritten.

Every enforcing adapter requires its adapter module, `cosec-cocache` (for Redis-backed snapshots and revocations), and a
JWT secret; WebFlux and WebMvc hosts optionally load a [route map](#route-maps). Services that only consume a gateway's
forwarded identity need none of these ([Services behind the gateway](#services-behind-the-gateway)). See
[Quick start](../guide/quick-start.md#add-the-dependency) and the [module list](../guide/introduction.md#modules) for
dependency setup.

- **Spring WebFlux:** starts the pipeline on the event loop without a thread switch. After a real suspension (such as a
  Redis read), execution resumes on `Dispatchers.Default`, never on a client library's I/O thread.
- **Spring MVC:** blocks the servlet request thread until the `Outcome` is ready. It authorizes only the initial
  `REQUEST` dispatch; container-initiated `FORWARD`/`INCLUDE`, `ASYNC`, and `ERROR` dispatches are not re-authorized
  (a handler that forwards to another path is responsible for permitting that target).
- **Spring Cloud Gateway:** when `GlobalFilter` is on the classpath, the starter registers `PipelineGatewayFilter`
  instead of `PipelineWebFilter` ([Gateway](#gateway)).

**Startup guard.** The starter verifies that the active stack has its matching adapter module (`cosec-webmvc`,
`cosec-webflux`, or `cosec-gateway`) and fails startup with the missing artifact name otherwise. Gateway hosts are
checked even when `cosec.enabled=false` because `cosec-gateway` ships the filter that strips client-supplied
`CoSec-Identity` headers. Once beans are wired, any web host with CoSec enabled that registers none of the three filters
(either directly or via `FilterRegistrationBean`) fails startup
([troubleshooting](../operations/troubleshooting.md#startup-fails-on-a-missing-module)). You may replace the starter's
filter bean with your own instance of the same CoSec filter class, not a different type.

## How a request is handled

Each adapter reads the request once into `HttpFacts` and passes it to `Pipeline.evaluate`, which always returns an
`Outcome` (errors included). Only a cancelled request whose client disconnected yields no response. The adapter never
makes authorization decisions—it only translates the `Outcome` (see [Architecture overview](../architecture/overview.md)).

```mermaid
sequenceDiagram
    autonumber
    participant C as Client
    participant A as Adapter<br>(WebFlux, MVC, Gateway)
    participant P as Pipeline
    participant E as Engine
    C->>A: HTTP request
    A->>P: evaluate(HttpFacts)
    P->>P: normalize path, read CoSec-* parameters,<br>resolve route
    P->>P: authenticate, resolve memberships,<br>resolve scope, read snapshot view
    P->>E: evaluate(request, view)
    E-->>P: Permit, Deny or Indeterminate
    P->>P: run obligations, map to Outcome
    P-->>A: Outcome
    alt proceeds
        A->>A: bind security context
        A->>C: continue to the handler or route
    else refused
        A->>C: status, headers, problem+json body
    end
```

1. The adapter receives the HTTP request.
2. It reads the method, raw application path, query, headers, cookies, and [client IP](#client-ip-behind-proxies), then
   calls the pipeline.
3. The pipeline rejects ambiguous paths or `CoSec-*` headers with `400` ([The request path](#the-request-path),
   [App and space](#app-and-space)) and resolves any [route map](#route-maps).
4. It authenticates the credential ([Authentication](./authentication.md)), resolves memberships and scope, and loads
   the required snapshot view.
5. The engine evaluates the request per [Evaluation order](../guide/security-model.md#evaluation-order).
6. It returns `Permit`, `Deny`, or `Indeterminate`.
7. On `Permit`, post-Permit [rate-limit obligations](../policies/rate-limiting.md) run, and the result maps to an
   `Outcome` ([Responses and status codes](#responses-and-status-codes)).
8. The pipeline returns the `Outcome` to the adapter.
9. On `Permit`, the adapter binds the [security context](#accessing-the-security-context).
10. The request continues to your handler or downstream gateway route.
11. Every other outcome writes its status, headers, and problem+json body, and never reaches your handler.

**Cross-server parity.** Across Tomcat, Jetty, and Reactor Netty (servlet and reactive), the adapters normalize server
differences identically:

- Repeated headers (in any case) preserve every value in order.
- Double-quoted cookie values are unquoted (`q="v"` reads as `v`), matching `authorization` cookies across Tomcat and
  other servers.
- A bare `?` with no query string reads as absent.

Headers and cookies are read lazily during evaluation and never accessed from the server request after the response is
written (avoiding recycled servlet request objects):

- Decision events and audit records retain method, path, client IP, and device id by value.
- Shadow-window replay uses a header copy captured during evaluation.
- A retained `SecurityContext` reads principal, scope, request id, and device id by value; in-flight programmatic checks
  copy needed headers before request completion, and every check after completion is refused.

## The request path

CoSec authorizes the application-relative path:

| Adapter | Path authorized |
|---|---|
| Spring MVC | Request URI with `server.servlet.context-path` removed segment by segment regardless of percent-encoding (`/%61pp/orders` under `/app` becomes `/orders`; a URI not starting with the context path returns `400`). The `DispatcherServlet` prefix (`spring.mvc.servlet.path`) is kept (`/api/admin/users` stays `/api/admin/users`). |
| WebFlux, Gateway | Application path without `spring.webflux.base-path`. |

Before authentication, `PathNormalizer` enforces uniform path rules on every adapter:

- **Matrix parameters stripped:** `;` path parameters are removed to match Spring routing (`/orders;jsessionid=1/42` is
  authorized as `/orders/42`).
- **Not decoded for resources:** unmapped requests keep percent-escapes in the resource string (pattern matching rules
  are in [Policy language](../policies/language.md)).
- **Traversal and length rejected (`400` `invalid-request`):** rejected before authentication if stripping parameters
  and decoding once produces a `.` or `..` segment (including encoded `;`, such as `/public/..;/admin`), contains a
  malformed percent-escape, exceeds 2048 characters as received (percent-encoded), or has any segment longer than 256
  UTF-16 units once decoded. Because the total path cap counts encoded bytes, a single CJK segment holds at most 227
  characters (29 CJK characters = 261 encoded bytes is accepted because the decoded length is 29). Patterns with
  `decodeAndParseSegments: false` read raw segments and never match a raw segment over 256 characters.
- **Ambiguous separators rejected (`400` `invalid-request`):** empty internal segments (`//admin`, `/admin//x`,
  `/;x/admin`), encoded slashes (`%2F`, `%2f`), or backslashes (`\`, `%5C`, `%5c`) anywhere in the path—including inside
  matrix parameters (`/public;a%2F..%2Fadmin`), which gateways forward. Double-encoded separators (`%252F`, `%255C`)
  decode once to literal text and are evaluated normally.
- **Encoded `;` and control characters rejected (`400` `invalid-request`):** `%3B`, `%00`–`%1F`, and `%7F` (any hex
  case) anywhere in the path or matrix parameters, as well as raw control characters. `%25` is treated as segment data
  (`%253B` decodes once to `%3B`), as are trailing dots or spaces. (Servers may reject some spellings earlier: Jetty
  rejects all encoded control characters and `%25`; Tomcat rejects `%00`.)
- **Trailing `/` handling:** for `ALLOW`, `/admin/` is distinct from `/admin` (matching Spring routing: `/admin` does
  not permit `/admin/`, while `/admin/**` does). For `DENY` and rate limits, a trailing `/` is ignored so rules on
  `/orders/{id}` also cover `/orders/123/` (and vice versa) against backends that treat both spellings alike. On hosts
  with a route map, an unmapped path whose alternate trailing-slash spelling would match a route is rejected with `400`
  `invalid-request` before authentication so it neither bypasses the route's `DENY`s nor widens its `ALLOW`s. Routes
  declared with a trailing `/` still load.

## Route maps

A route map translates HTTP routes into business actions and typed resources (e.g. `order:read` on `order/42` instead of
`GET /orders/42`). WebFlux and WebMvc hosts load comma-separated locations from `cosec.authorization.routes.location`
(none when unset):

```json
{
  "service": "order",
  "routes": [
    { "method": "GET",  "path": "/orders/{orderId}",        "action": "order:read",   "resource": "order/{orderId}" },
    { "method": "POST", "path": "/orders/{orderId}/cancel", "action": "order:cancel", "resource": "order/{orderId}" }
  ]
}
```

- **Matching:** matches exact `method` and `path` pattern; `HEAD` matches a `HEAD` route or falls back to the `GET`
  route. `{variables}` in `resource` come from path captures.
- **Strict namespace separation:** unmapped requests stay in the `http` namespace (`http:<METHOD>`, with `HEAD` as
  `http:GET`, on `http:path:<path>`). `service:verb` statements never match unmapped requests, and `http:` statements or
  rate limits never match mapped requests ([Authorizing business actions](../scenarios/route-maps.md)).
- **Atomic startup validation:** missing locations, malformed JSON (unknown/missing fields, duplicate keys, wrong
  types), empty route lists, invalid routes, or overlapping routes (same method, paths not provably disjoint) fail
  startup and name the file.
- **Default file guard:** if `cosec.authorization.routes.location` is unset and `classpath:cosec-routes.json` exists,
  startup fails until you either configure the location or explicitly set it empty. Startup logs each loaded map
  (service and route count) or reports none.
- **Invalid captures:** a captured value that is empty or contains `/` (a decoded `%2F`) is rejected with `400`
  `invalid-request`.

Programmatic checks ([Checks in code](./checks.md#a-check-and-a-mapped-route)) do not apply route maps: pass the mapped
business action and typed resource directly. Spring Cloud Gateway loads no route map—every gateway request uses the
`http` namespace.

With `cosec-openapi`, springdoc, and Spring Boot Actuator, the Actuator endpoints `cosecServiceGenerator/routes` and
`cosecServiceGenerator/app` generate a route map and matching app document from your OpenAPI spec
([Role permissions](../policies/role-permissions.md)).

## Responses and status codes

Every HTTP status originates from `StatusMapping` in the pipeline; adapters only copy it to the response. Only a
`Permit` (with all rate-limit obligations satisfied) proceeds to your handler.

| Status | Problem type | When |
|---|---|---|
| `200` (proceeds) | none (handler answers) | Decision is `Permit` and all matching rate-limit obligations had permits left. |
| `400` | `invalid-request` | Ambiguous path ([The request path](#the-request-path)), HTTP method with a lower-case letter, conflicting `CoSec-*` header values ([App and space](#app-and-space)), invalid route capture ([Route maps](#route-maps)), or a multi-valued header with differing values read by any active document regardless of statement effect ([Headers](../policies/language.md#headers)). Engine never runs. Behind a gateway: unreadable `CoSec-Identity` ([Services behind the gateway](#services-behind-the-gateway)). |
| `401` | `unauthorized` | `Deny` for an anonymous caller (no credential), including anonymous scope rejection such as sending `CoSec-Space-Id`. |
| `401` | `token-invalid` | `Deny` with a rejected credential: invalid/not-yet-valid token, unsupported delegation token, or unknown/disabled/expired API key. Behind a gateway: unknown `CoSec-Identity` version, future `iat`, or missing credential expiry. |
| `401` | `token-expired` | `Deny` with an expired token. Behind a gateway: expired `CoSec-Identity` or expired underlying credential. |
| `401` | `token-revoked` | `Deny` with a revoked token or revoked principal. |
| `403` | `forbidden` | `Deny` for an authenticated caller: explicit `DENY`, default deny, or platform boundary. |
| `403` | `scope-rejected` | Authenticated caller whose scope is rejected: credential app does not match the host (or is missing when host requires one, or invalid), space where the principal holds no role, or reserved space (`*` or starting with `(`). |
| `429` | `too-many-requests` | `Permit`, but a matching [rate limit rule](../policies/rate-limiting.md) has no permits left. |
| `503` | `unavailable` | No decision could be made: `Indeterminate`, authenticator/membership provider/snapshot source failure or timeout, strict rate-limiter failure, `REQUIRED` listener failure on `Permit`, break-glass `Permit` without a `REQUIRED` listener, or `cosec.pipeline.timeout` exceeded. |
| `500` | `internal-error` | Unmodelled exception (CoSec defect). At a gateway, also a `Permit` whose identity cannot be forwarded ([Forwarding the identity](#forwarding-the-identity)). |

A rejected credential is not an error: evaluation continues as anonymous so public routes still succeed (e.g., with an
expired token), and only a `Deny` reports the credential problem. Explicit and default denies both return `forbidden`
(or `unauthorized`), never revealing whether a `DENY` rule exists. See [Fail closed](../guide/security-model.md#fail-closed)
and [Troubleshooting](../operations/troubleshooting.md) for rationale and diagnosis.

### Problem bodies

Every refused response returns an RFC 9457 `application/problem+json` body:

```json
{"type":"https://cosec.ahoo.me/problems/forbidden","title":"Forbidden","status":403,"code":"FORBIDDEN","requestId":"0ef3c9d2a4b14d7e","traceId":"4bf92f3577b34da6a3ce929d0e0e4736"}
```

| Member | Content |
|---|---|
| `type` | `https://cosec.ahoo.me/problems/<slug>`, matching the table above. |
| `title` | `Invalid Request`, `Unauthorized`, `Token Invalid`, `Token Expired`, `Token Revoked`, `Forbidden`, `Scope Rejected`, `Too Many Requests`, `Service Unavailable`, `Internal Server Error`. |
| `status` | HTTP status code. |
| `code` | Upper snake case of the slug: `INVALID_REQUEST`, `UNAUTHORIZED`, `TOKEN_INVALID`, `TOKEN_EXPIRED`, `TOKEN_REVOKED`, `FORBIDDEN`, `SCOPE_REJECTED`, `TOO_MANY_REQUESTS`, `UNAVAILABLE`, `INTERNAL_ERROR`. |
| `requestId` | Same value as the `CoSec-Request-Id` response header. |
| `traceId` | Trace id, present only when tracing captured one at the adapter. |

Members always appear in this order with no extra fields (no policy, statement, binding, cause, or exception message).
`ProblemEncoder` emits ASCII JSON (escaping non-ASCII and control characters in `requestId`), producing identical bytes
across all adapters regardless of host JSON settings. The vocabulary is published as `schema/8.1/problem.schema.json`.

To adapt refusal bodies to a host framework's problem catalog, register a `ProblemRenderer` bean
([Problem renderer](../architecture/extending.md#problem-renderer)); it applies to all three adapters and served login
routes while keeping CoSec's status and headers (falling back to the default body if rendering fails). Preserve `type`
and `code` if CoSec's clients read these responses ([Clients](./clients.md#a-host-that-renders-its-own-problems)).

### Response headers

- **`CoSec-Request-Id`** (every outcome, including `400`): echoes the caller's `CoSec-Request-Id` when it is 1–64
  characters of `A-Z a-z 0-9 . _ -`, otherwise a generated id. Gateways forward this value downstream.
- **`RateLimit-Limit`, `RateLimit-Remaining`, `RateLimit-Reset`**: present whenever a matching rate-limit rule was
  counted, on both proceeding responses (tightest remaining rule) and `429` responses; `429` also includes
  `Retry-After` ([Rate limiting](../policies/rate-limiting.md#responses-and-headers)).
- A `503` response never includes `Retry-After`.

## App and space

Clients pass `CoSec-*` parameters as HTTP headers only (query parameters of the same name are ignored so scope values do
not leak into access logs or `Referer` headers).

| Parameter | Meaning | Condition attribute |
|---|---|---|
| `CoSec-Space-Id` | Space within the app; accepted only if the principal holds a role there (empty = default space). | `scope.space` (and `scope.roles`) |
| `CoSec-Device-Id` | Caller's declared device (informational unless a policy or blacklist reads it). | `environment.device` |
| `CoSec-Request-Id` | Header only: request id ([Response headers](#response-headers)). | |

In code, header names are defined on `CoSecParameters` (`SPACE_ID`, `DEVICE_ID`, `REQUEST_ID` in
`me.ahoo.cosec.runtime.http`). Clients do not choose the app: `scope.app` comes from the credential and the host
([Apps](./authentication.md#apps)).

Reading rules:

- Header names match case-insensitively.
- Repeated headers are accepted only when every value is identical. All-blank values (empty or ASCII whitespace only)
  read as absent.
- Conflicting values—including a blank value alongside a non-blank value—are rejected with `400` `invalid-request`.
  Unicode whitespace (e.g., no-break space) counts as non-blank because `trim()` preserves it.
- Request bodies are never read during authorization.

See [Trust boundaries](../guide/security-model.md#trust-boundaries), [Roles and spaces](./authentication.md#roles-and-spaces),
and [Role permissions](../policies/role-permissions.md) for how scopes are validated. Always read the validated scope
from the [security context](#accessing-the-security-context), never directly from request headers.

## Accessing the security context

On a `Permit`, the adapter binds a read-only `SecurityContext` (`me.ahoo.cosec.api.context`) holding a `CoSecPrincipal`
(`me.ahoo.cosec.api.principal`) and `SecurityScope` (`me.ahoo.cosec.api.context`). For unit tests, see
[Testing your application](../policies/testing.md#testing-your-application).

| Member | Content |
|---|---|
| `principal.id` | Principal id; `(0)` when anonymous. |
| `principal.authenticated` | Whether a credential authenticated the principal. |
| `tenantId` | Scope's tenant id, or `(0)` when anonymous. |
| `principal.attributes` | Credential attributes (token `attributes` claim; `apiKeyId` for an API key; forwarded `claims` behind a gateway). |
| `scope.appId`, `scope.spaceId`, `scope.roles` | Validated app, space (empty for default space), and bare role names in that space (`editor`, not `editor@team-a`). Roles in other spaces and attached policies are omitted. |
| `forwardedIdentity` | Behind a gateway: gateway request id and caller credential id; otherwise `null`. |
| `requestId` | Request id used in audit logs, spans, and problem bodies (caller's valid `CoSec-Request-Id` or CoSec's generated id). |
| `deviceId` | Client-declared `CoSec-Device-Id` (empty when absent). Only its single-value form is checked, not device authenticity. |

Every reader below accepts only contexts produced by CoSec's pipeline: any foreign object placed under
`SecurityContext.KEY` on an exchange, Reactor context, or servlet request reads as absent, never as an authenticated
caller.

**`java.security.Principal` integration.** Across all three stacks, the request's `java.security.Principal` is CoSec's
if and only if CoSec authenticated the request:

- **Authenticated by CoSec:** `exchange.getPrincipal()` (WebFlux/Gateway), `getUserPrincipal()` / `getRemoteUser()`
  (Spring MVC), and `java.security.Principal` handler parameters return CoSec's `principal`, replacing any earlier
  container or filter principal.
- **Anonymous in CoSec:** left untouched so an external layer (such as Spring Security or container login) is not
  clobbered. Always check `SecurityContext` (`principal.authenticated`, `principal.id`) for CoSec's view of the caller.
- On Spring MVC, `isUserInRole` returns `false` and `getAuthType()` returns `null` for CoSec-authenticated requests;
  query CoSec roles through `SecurityContext` or [Checks in code](./checks.md). On async dispatches, the principal
  remains bound; on `ERROR` dispatches after request completion, CoSec binds none.

**Two reader forms everywhere.** Every reader (`ReactiveSecurityContexts`, `ServerWebExchanges`, `ServletRequests`,
`CoSecSecurityContextHolder`—all `@JvmStatic` for Java) exposes:

- `requireSecurityContext()`: throws `IllegalStateException` with guidance if CoSec did not handle the request.
- `securityContextOrNull()`: returns `null`, which callers must treat as "no context", never "unrestricted".

**WebFlux and Gateway:** read from the Reactor `ContextView` or `ServerWebExchange`:

```kotlin
import me.ahoo.cosec.webflux.ReactiveSecurityContexts.requireSecurityContext
import me.ahoo.cosec.webflux.ServerWebExchanges.securityContextOrNull

fun currentUser(): Mono<String> =
    Mono.deferContextual { context -> Mono.just(context.requireSecurityContext().principal.id) }

// with an exchange at hand; null if CoSec did not handle the request
val securityContext = exchange.securityContextOrNull()
```

**Gateway filters and load balancers.** In a custom `WebFilter` or Spring Cloud Gateway `GatewayFilter` running after
`PipelineGatewayFilter` ([Filter order](#filter-order)), read the verified context with
`ServerWebExchanges.securityContextOrNull()` or `requireSecurityContext()` (the bound attribute survives
`exchange.mutate()...build()`). In a Spring Cloud LoadBalancer extension (`ReactorServiceInstanceLoadBalancer`),
`ReactiveLoadBalancerClientFilter` passes `exchange.attributes` into `RequestData`; read the verified context directly
in memory with `ServerWebExchanges.securityContextOrNull(requestData.attributes)` (or
`requestData.attributes.securityContextOrNull()` in Kotlin) instead of a raw
`requestData.attributes[SecurityContext.KEY] as? SecurityContext` cast. It avoids header decoding and enforces the same
pipeline-origin trust check as exchange reads, rejecting any forged or hand-crafted `SecurityContext` placed under
`SecurityContext.KEY`:

```kotlin
import me.ahoo.cosec.webflux.ServerWebExchanges.securityContextOrNull

val securityContext = requestData.attributes.securityContextOrNull()
```

**Spring MVC:** declare a `SecurityContext` handler parameter (resolved by `SecurityContextArgumentResolver` across
blocking, `suspend`, and async handlers; nullable when CoSec did not handle the request; custom subtypes are left to
your own resolvers):

```kotlin
@GetMapping("/orders/{id}")
suspend fun order(@PathVariable id: String, security: SecurityContext): Order = orders.find(security.tenantId, id)
```

Outside handlers, read from `HttpServletRequest` or—in blocking code on the request thread only—from
`CoSecSecurityContextHolder`:

```kotlin
import me.ahoo.cosec.webmvc.CoSecSecurityContextHolder
import me.ahoo.cosec.webmvc.ServletRequests.securityContextOrNull

val securityContext = httpServletRequest.securityContextOrNull()
// blocking code on the request thread only
val securityContext = CoSecSecurityContextHolder.requireSecurityContext()
```

`CoSecSecurityContextHolder` is a `ThreadLocal` cleared when the request ends. Because Spring runs `suspend` handlers on
`Dispatchers.Unconfined`, resumption may occur on another request's thread:

- With `io.micrometer:context-propagation` on the classpath and `spring.reactor.context-propagation=auto`, Spring
  restores the holder across resumptions.
- Otherwise, the holder is unbound before the `suspend` handler runs (`requireSecurityContext()` fails immediately and
  points to the parameter; `securityContextOrNull()` returns `null`), and stays unbound for post-handler interceptors
  and filters on that request. Note that if a `suspend` handler resumes on a thread serving a blocking request, reading
  the holder only after suspension would see that other request's context—always prefer the parameter or request.

Startup logs `CoSecSecurityContextHolder in suspend handlers` stating which mode is active. Async handlers (`Callable`,
`DeferredResult`) and custom threads also see no holder; use the parameter or `HttpServletRequest`.

The bound context is valid for [`AuthorizationChecker`](./checks.md#how-a-check-relates-to-the-request-pipeline) only
while the request is in flight: once the adapter finishes the request (including Spring MVC's `ERROR` dispatch), every
check on it returns `false`. Never cache it or pass it to background work
([Work that is not the request](./checks.md#work-that-is-not-the-request)).

## Client IP behind proxies

Policies, rate-limit keys, blacklists, and audit events read the client IP as `environment.ip`. CoSec reads it once from
one trusted source, selected from `server.request.header.forwarded.strategy` (or the deprecated
`server.forward-headers-strategy`, where `native` = `web-server`; Spring Boot automatically sets `web-server` on
Kubernetes, Cloud Foundry, Heroku, and other detected cloud platforms). The startup log reports the selected reading in
a line ending with `(PIP-16)`.

| Server and strategy | Source of client IP | `cosec.authorization.remote-ip.max-trusted-index` |
|---|---|---|
| Any server, `none` (default off cloud platforms) | `X-Forwarded-For` entry counted from the right; connection peer if header absent | Number of proxies in front (default `1`); `0` reads peer only |
| Tomcat, `web-server` (or `server.tomcat.remoteip.remote-ip-header` / `protocol-header` set) | Address resolved by Tomcat's `RemoteIpValve`; CoSec does not re-read headers | Must stay unset (configure Tomcat's `internal-proxies` / `trusted-proxies`); setting it fails startup |
| Reactor Netty or Jetty, `web-server` | `X-Forwarded-For` entry counted from the right (never the server's client-writable address); unavailable if header absent | At least `1`; `0` fails startup |
| `framework`, or a rewriting `ForwardedHeaderFilter` / `ForwardedHeaderTransformer` bean | Startup fails (Spring's filter trusts the client-controlled leftmost entry) | |
| `web-server` on an unrecognized server (e.g., WAR in external container) | Startup fails: set strategy to `none` and configure the index | |

- Counting from the right selects the entry appended by your outermost proxy, ignoring client-spoofed leftmost entries
  (multiple `X-Forwarded-For` headers concatenate in order; fewer entries than the index selects the leftmost).
- Ports, brackets, and IPv6 zones (`192.0.2.1:8080`, `[2001:db8::1]:443`, `fe80::1%en0`) are stripped to the bare
  address. Reverse DNS is never performed.
- Non-address values (`unknown`) or a missing peer (e.g., Reactor Netty on a Unix domain socket without
  `X-Forwarded-For` and index ≥ `1`) leave `environment.ip` unavailable—never empty—so a `DENY` or blacklist check on IP
  fails closed with `503`.
- CoSec reads `X-Forwarded-For` only. Proxies that emit only RFC 7239 `Forwarded` must strip or overwrite any client
  `X-Forwarded-For`. On hosts directly reachable by clients, set `max-trusted-index=0` (with strategy `none`); when the
  default `1` is active, the startup log warns of this risk.

## Request attributes

Conditions can read client-supplied HTTP attributes (`http.header.<name>`, `http.origin`, `http.referer`, and their
hosts) and adapter-supplied **request attributes** (`request.attributes.<name>`), which clients cannot forge. The
gateway filter sets `request.attributes.cosec.audit.routeId` (matched route id) and
`request.attributes.cosec.identity.forward` (`true` on routes that [receive the identity](#forwarding-the-identity),
`false` otherwise). Attribute names and multi-header rules live in [Policy language](../policies/language.md); client
control boundaries live in [Trust boundaries](../guide/security-model.md#trust-boundaries).

External facts come from `AttributeProvider` beans as `ext.<provider>.<name>`, fetched lazily only when a candidate
statement reads them ([Missing external attributes](../guide/security-model.md#missing-external-attributes)):

| Attributes | Provided by | Value |
|---|---|---|
| `ext.ip2region.country`, `.province`, `.city`, `.isp` | `cosec-ip2region` (`cosec.ip2region.enabled`, default `true`) | Embedded [ip2region](https://github.com/lionsoul2014/ip2region) lookup (IPv4 bundled; IPv6 via `cosec.ip2region.ipv6-location`). Uncovered addresses (IPv6 without DB, or missing IP) are unavailable; unknown fields (e.g., private IP country) are absent. |
| `ext.blacklist.principal`, `.ip`, `.device` | Your `BlacklistAttributeProvider` bean | Whether the request is blacklisted ([Blacklist](../guide/security-model.md#blacklist)). |

```json
{ "eq": ["ext.ip2region.country", "中国"] }
```

For geo-blocking `DENY` rules, `country in [...]` ignores private addresses (absent country) and returns `503` for
unlocatable addresses (e.g., IPv6 without an IPv6 database). To allow only listed countries, use `not in [allowed]`
(which also matches absent); to let unlocatable clients through, set `onMissing: nomatch`
([Missing external attributes](../guide/security-model.md#missing-external-attributes)). To add custom providers, see
[Extending CoSec](../architecture/extending.md).

## CORS

CoSec sets no `Access-Control-*` headers. Because a CORS preflight is an unauthenticated `OPTIONS` request, without a
CORS filter ahead of CoSec the pipeline evaluates it as anonymous `http:OPTIONS` (`401` unless a statement allows it),
and Spring MVC/WebFlux handler-level CORS (`@CrossOrigin`, `addCorsMappings`) runs too late to answer preflights or add
CORS headers to CoSec refusals.

**Declare a `CorsConfigurationSource` bean** (on WebMVC or WebFlux) and the starter automatically registers a CORS
filter ahead of CoSec—answering preflights directly and adding CORS headers to refused responses too:

| Configuration | Preflight (`OPTIONS` + `Origin` + `Access-Control-Request-Method`) | Refused request (`401`) |
|---|---|---|
| None | `401`, no CORS headers (blocked by browser) | No CORS headers |
| Statement permitting anonymous `http:OPTIONS`, no CORS config | `200`, no `Access-Control-*` headers (blocked by browser) | No CORS headers |
| That statement + handler-level CORS (`@CrossOrigin` / `addCorsMappings`) | `200` with CORS headers | No CORS headers (script cannot read problem body) |
| **`CorsConfigurationSource` bean** (starter's filter) or Gateway `globalcors` | `200` with CORS headers on any path; bypasses CoSec pipeline | Includes CORS headers so browser scripts can read the refusal |

- **Spring MVC and WebFlux:** declare `org.springframework.web.cors.CorsConfigurationSource` (MVC; Spring's
  `HandlerMappingIntrospector` is excluded) or `org.springframework.web.cors.reactive.CorsConfigurationSource`
  (WebFlux). The starter registers `OrderedCorsWebFilter` at order `999` (ahead of `PipelineWebFilter` at `1000`) or
  `CorsFilter` at `-10000` (ahead of `PipelineServletFilter` at `-9999`), unless you already declare your own
  `CorsFilter` / `CorsWebFilter` bean (in which case you own its ordering).
- **Spring Cloud Gateway:** configure `spring.cloud.gateway.server.webflux.globalcors`, which runs at route matching
  before `PipelineGatewayFilter`.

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

Behavior with the starter's CORS filter active:

- **Preflights** are answered directly from `CorsConfigurationSource` and never enter the pipeline (no policy, rate
  limit, blacklist, audit, or metrics). An `OPTIONS` without `Access-Control-Request-Method` is not a preflight and is
  evaluated normally.
- **Non-preflight requests** go through the pipeline and carry CORS headers on every response, refusals included.
  Disallowed origins are rejected before the pipeline with a plain `403` (no problem body, `CoSec-Request-Id`, or
  decision event).
- Put every origin, method, and header browsers need in `CorsConfigurationSource`: `@CrossOrigin` and `addCorsMappings`
  apply only to the post-preflight request. Allow `Authorization`, `Content-Type`, `CoSec-Device-Id`, `CoSec-Space-Id`,
  and `CoSec-Request-Id`, and expose `CoSec-Request-Id`, `RateLimit-Limit`, `RateLimit-Remaining`, `RateLimit-Reset`,
  and `Retry-After` ([Client CORS](./clients.md#cors)).

Scenarios illustrating policy-level `http:OPTIONS` handling (with and without an allowing statement):

<<< @/examples/clients/scenarios/a-preflight-is-permitted-where-a-statement-says-so.json [scenarios/a-preflight-is-permitted-where-a-statement-says-so.json]

<<< @/examples/clients/scenarios-closed/a-preflight-is-denied-without-a-statement.json [scenarios-closed/a-preflight-is-denied-without-a-statement.json]

## Gateway

On Spring Cloud Gateway, `PipelineGatewayFilter` authorizes routed requests ahead of all route filters. Compared to
`PipelineWebFilter`:

- It runs on gateway routes only; unmatched requests and gateway Actuator endpoints bypass it, so exposing non-`health`
  Actuator endpoints on the application port fails startup ([Actuator on a gateway](#actuator-on-a-gateway)).
- It loads no route map: every request evaluates as `http:<METHOD>` (`http:GET` for `HEAD`) on `http:path:<path>`.
- It forwards the pipeline's `CoSec-Request-Id` downstream (replacing any client value), forwards `CoSec-Identity` to
  eligible routes on `Permit` ([Forwarding the identity](#forwarding-the-identity)), and strips client credentials from
  headers, query, and cookies unless `cosec.gateway.identity.forward-authorization=true`.

**Per-route app.** Route metadata `cosec-app-id` sets the route's app ahead of `cosec.authorization.scope.app-id`,
enforcing app-scoped credentials (`403` `scope-rejected` on mismatch) and applying that app's role bindings and `DENY`s
([Apps](./authentication.md#apps), [Trust boundaries](../guide/security-model.md#trust-boundaries)). The value must be a
string (quote numeric ids such as `"2024"`); non-string or invalid app ids fail every request on that route with `500`.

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

Downstream services either trust the forwarded identity ([Services behind the gateway](#services-behind-the-gateway)) or
run their own enforcing pipeline and re-verify tokens ([Behind a gateway](./authentication.md#behind-a-gateway)).

**Ready-to-run gateway.** `cosec-gateway-server` is published as `ahoowang/cosec-gateway:<version>` and
`ghcr.io/ahoo-wang/cosec-gateway`:

```bash
docker run -p 8080:8080 -e SPRING_DATA_REDIS_URL=redis://redis:6379 -e COSEC_JWT_SECRET=... ahoowang/cosec-gateway:<version>
```

Publish the platform document first ([Quick start](../guide/quick-start.md#publish-the-platform-document)); until then
routed requests return `503`. Defaults live in
[`application.yaml`](https://github.com/Ahoo-Wang/CoSec/blob/main/platform/gateway-server/src/main/resources/application.yaml)
(a mounted `config/application.yaml` overrides key by key), and Kustomize manifests live in
[`k8s/`](https://github.com/Ahoo-Wang/CoSec/tree/main/k8s) ([Kubernetes](../operations/deployment.md#kubernetes)). The
image serves Actuator (`health`, `prometheus`) on management port `8081` and `/livez` + `/readyz` on the gateway port.

### Actuator on an application {#actuator-on-an-application}

Where CoSec's filter fronts Actuator endpoints, requests are ordinary HTTP requests (`503` before the first platform
document, then policy-governed). Coverage depends on the stack and port layout:

| Server | Application port | Separate `management.server.port` |
|---|---|---|
| WebFlux, enforcing (`enforce` + `caller: credential`) | Fronted by CoSec (`503` before first platform doc, `401` anonymous after) | Also fronted by CoSec: Spring Boot's management server collects application `WebFilter`s and `RouterFunction`s (controllers return `404`); CoSec's own control/login routes return `404`. Use a `tcpSocket` probe, never HTTP. |
| WebFlux, forwarded-identity gate (`gateway` mode or `caller: forwarded-identity`, e.g. control-plane image) | Fronted by CoSec's identity gate | Also fronted by the gate: requests without `CoSec-Identity` pass as anonymous so Spring probes answer normally (liveness `200`; readiness `503` until docs load on doc-holding hosts, immediately ready in `gateway` mode). Invalid/expired/unknown-`crit` headers are still refused (`400`/`401`/`503`). CoSec's own routes return `404`. |
| WebMvc | Fronted by CoSec | Outside CoSec: Actuator runs as Spring's own (liveness `200`, readiness `503` until docs load then `200`); app controllers, functional routes, control API, and login routes return `404`. |
| Gateway ([Actuator on a gateway](#actuator-on-a-gateway)) | Gateway routes only | Outside CoSec: Actuator is Spring's own; gateway routes and control API are not served. |

With one port (or `management.server.port` equal to `server.port`), every row behaves like the application port column.

- **HTTP readiness probes need a policy:** Spring Boot 4 enables probes by default
  (`management.endpoint.health.probes.enabled=true`). Permit anonymous `GET` on the two probe paths (which still return
  `503` until the first platform document loads):

  <<< @/examples/probes/documents/platform.json [probes policy and binding]

- **Decouple liveness/startup from documents:** HTTP liveness on an enforcing application port returns `503` before the
  first document is published, causing kubelet restart loops. Use the management port on WebMvc or a `tcpSocket` probe
  on WebFlux.
- **WebFlux management port exposes `RouterFunction`s:** Spring Boot serves application `RouterFunction`s on the
  management port behind CoSec's pipeline. If a functional route must not answer there, check the connection port (on
  Reactor Netty, `HttpServerRequest.connectionHostAddress()`), never `ServerHttpRequest.localAddress` (which forwarded
  headers can rewrite). CoSec's own control and login routes check the connection port and return `404` on any other
  port (custom `WebFilter`s wrapping the request must extend `ServerHttpRequestDecorator` or use `request.mutate()`,
  otherwise CoSec cannot determine the port, returns `404` on its own routes, and logs a `WARN`).
- **Protect unfronted management ports at the network layer:** expose only what callers reaching that port should access.

### The gateway's own handlers {#the-gateways-own-handlers}

`PipelineGatewayFilter` decides gateway routes only. Application controllers (order `0`), `RouterFunction` beans (order
`-1`), and custom `HandlerMapping` beans (such as WebSocket `SimpleUrlHandlerMapping`) are served by the gateway itself
without passing through `PipelineGatewayFilter` (order `1` for gateway route mapping).

In `enforce` mode, a gateway host with any such application-owned handler fails startup and lists each one
([troubleshooting](../operations/troubleshooting.md#startup-fails-on-the-gateways-own-handlers)). Either move those
handlers behind a gateway route, or explicitly list bean names protected by another mechanism in
`cosec.gateway.unprotected-handlers` (logged at `INFO` on startup; `*` wildcards are refused; unmatched names are
ignored).

### Actuator on a gateway

Because `PipelineGatewayFilter` covers only gateway routes, Actuator endpoints exposed on the gateway's application port
are unguarded—and the `gateway` endpoint can alter routes and redirect forwarded identities. An enforcing gateway
therefore fails startup if any HTTP Actuator endpoint other than `health` is exposed on the application port
(`management.server.port` unset or equal to `server.port`;
[troubleshooting](../operations/troubleshooting.md#startup-fails-on-an-exposed-actuator-endpoint)).

Resolve this by doing one of:

- Put Actuator on a fixed, network-isolated `management.server.port` (avoid random port `0`, where Spring Cloud Gateway
  serves gateway routes on the management port too).
- Expose only `health` via `management.endpoints.web.exposure.include` (Spring Boot default).
- List externally protected endpoints in `cosec.gateway.unprotected-endpoints` (never accepts `gateway`).

### Filter order

`cosec-gateway` registers three filters with a fixed ordering contract:

| Filter | Kind | Order | Role |
|---|---|---|---|
| `IdentityStripFilter` | `GlobalFilter` | `Ordered.HIGHEST_PRECEDENCE` | Unconditionally removes any client-supplied `CoSec-Identity` before any other filter runs, regardless of `cosec.pipeline.mode` or `cosec.enabled`. |
| `PipelineGatewayFilter` | `GlobalFilter` | `Ordered.HIGHEST_PRECEDENCE + 10` | Authorizes strictly before Spring Cloud Gateway's `RouteToRequestUrlFilter` (`10000`) and `ReactiveLoadBalancerClientFilter` (`10150`), strips credentials (unless `forward-authorization=true`) and method-override headers, binds the verified `SecurityContext` ([Accessing the security context](#accessing-the-security-context)), and sets `CoSec-Request-Id` and `CoSec-Identity`. |
| `IdentityHeadersFilter` | `HttpHeadersFilter` (`REQUEST`) | Last hop (routing filter) | Runs after every global and route filter when Netty or WebSocket builds the outbound request, ensuring only the pipeline's `CoSec-Identity` (or none) goes out and removing alternate spellings (`CoSec_Identity`) of CoSec-owned headers. |

Because `PipelineGatewayFilter` runs ahead of routing and load balancing, `401`, `403`, and `429` responses short-circuit
immediately and never invoke downstream `GatewayFilter`s or load balancers.

### Forwarding the identity

On a `Permit` for an authenticated principal, the gateway forwards the verified caller to eligible downstream routes in
the `CoSec-Identity` header (enabled by default via `cosec.gateway.identity.enabled`), so downstream services need no
JWT secret, policy documents, or Redis.

**Eligible routes.** A route receives `CoSec-Identity` if its metadata sets `cosec-identity: true`, or—when that
metadata is absent—its URI scheme is `lb` (`lb://`, `lb:http://`, `lb:https://`, `lb:ws://`, or `lb:wss://`, indicating a registered
internal service). Eligibility is determined from the matched route, not a URL rewritten later by a load balancer. Any
other route (including dynamically added routes) receives no identity, and `cosec-identity: false` (or any value other
than `true`) suppresses forwarding even on `lb://` routes:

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
              uri: https://partner.example.com   # no metadata: no identity
              predicates:
                - Path=/partner/**
```

**Anti-spoofing.** `IdentityStripFilter` strips client-sent `CoSec-Identity` before all other filters, and
`IdentityHeadersFilter` enforces at the last hop that only the pipeline's value (or none) leaves the gateway—even when
`cosec.enabled=false` or a route filter tries to add it. Enforcing WebFlux/WebMvc hosts also strip `CoSec-Identity`
before handlers see it. Conditions referencing `http.header.cosec-identity` do not compile.

**When no identity is forwarded:** anonymous `Permit`, any refusal, ineligible routes, authenticators that declare no
credential (CoSec's token and API key authenticators always declare one), or `cosec.gateway.identity.enabled=false`.

**Routing and filter caveats:**

- **Route decides, not rewritten URLs:** do not combine `cosec-identity: true` or `lb://` with URL-rewriting filters
  such as `RequestHeaderToRequestUri` or `SetRequestUri`, which would send identity (and credentials under
  `forward-authorization`) to the rewritten destination.
- **Second routes (`forward:` / `CircuitBreaker` fallbacks):** dispatched through the pipeline anew and never inherit
  the first route's identity. Because credentials were already stripped, the second route sees an anonymous caller
  (even on an `lb://` fallback) unless the first route both receives identity and enables `forward-authorization`, or a
  filter sets its own credential. Once a second route takes over, repeating the first route is blocked: put `Retry` on
  the forwarded target route (not on a `forward:` route, which ends in `500`), and order `CircuitBreaker` before `Retry`
  (move default `Retry` filters onto routes). Note that `fn:` / `stream:` routes bypass `HttpHeadersFilter`, and custom
  filters must use `exchange.mutate()` or `ServerWebExchangeDecorator` rather than unrelated `ServerWebExchange` types.
- **Alternate header spellings:** at the last hop, `IdentityHeadersFilter` also strips underscore or other separator
  variants (`CoSec_Identity`, `X_API_Key`, `X_HTTP_Method_Override`) of `CoSec-Identity`, `CoSec-Request-Id`,
  `CoSec-Space-Id`, `CoSec-Device-Id`, the API key header, and method-override headers (`X-HTTP-Method-Override`,
  `X-HTTP-Method`, `X-Method-Override`) to protect CGI-style backends (only `CoSec-Identity` when `cosec.enabled=false`).
  Other headers (`X-Forwarded-For`, custom headers) are untouched; unordered third-party `HttpHeadersFilter` beans may
  run after CoSec's.
- **Response caching (`LocalResponseCache`):** because CoSec removes `Authorization` and cookies before caching runs,
  CoSec contributes tenant, principal, credential, app, space, and roles (plus the first route's caller on second
  routes) to Spring Cloud Gateway's cache key on every route. Anonymous callers share entries; credentials without an id
  do not. CoSec still authorizes every request before returning a cached response (whose cached headers include the
  original `CoSec-Request-Id` and `RateLimit-*`). If constructing `ResponseCacheManagerFactory` manually, pass CoSec's
  `CacheKeyGenerator` bean.
- **Query/form `_method`:** the gateway strips method-override headers, but `_method` query/form parameters still reach
  backends. CoSec services behind a gateway refuse Spring's hidden-method filter at startup; keep
  `spring.mvc.hiddenmethod.filter.enabled=false` (the default) on all other backends.

**Format.** Unpadded base64url of compact JSON (format version `1`; schema at
[`schema/8.1/cosec-identity.schema.json`](https://cosec.ahoo.me/schema/8.1/cosec-identity.schema.json)):

| Member | Content |
|---|---|
| `v` | `1`. |
| `tenant`, `sub` | Verified tenant and principal ids. |
| `scope` | `{app, space}` resolved by the gateway. |
| `roles` | Bare role names in that space used for the decision (not the token's full `role@space` list). |
| `memberships` | `{spaces, attachments}`: roles in all other spaces (default space key is `""`, never duplicating `scope.space`) and attached policy ids in membership order. Always written by the gateway (`{"spaces":{},"attachments":[]}` when empty) to certify completeness. `HttpControlService` relays it only when received. Hosts that decide on forwarded identities (`cosec.pipeline.caller=forwarded-identity`, such as control-plane hosts) require `memberships` so principal-attached `DENY`s and cross-space `subject.roles` checks apply identically to the gateway. |
| `auth` | `{method, kind, jti, exp, iat, capped, session}`: authentication method (`jwt`, `api-key`, or custom non-empty name), credential `kind` (`person`, or workload for any other/missing value—workloads never approve, are never trust root, and get no break-glass; declaring `api-key` or `service` as `person` is rejected `400`), `jti` or key id, credential `exp` and optional `iat` (never after `exp`); `session` (`sid`, `auth_time`, `generation`) for CoSec `jwt` tokens only (supporting login time and [tenant switching](./authentication.md#switching-tenant-and-app)); `capped: true` when role-capped (suppresses principal/attachment grants downstream while preserving `DENY`s). Only a person's `jwt` qualifies for break-glass. Never contains the credential itself. |
| `iat` | Header issue time in epoch seconds. |
| `rid` | Gateway's `CoSec-Request-Id`. |
| `claims` | Only attributes listed in `cosec.gateway.identity.claims` (from token `attributes` or API key's `apiKeyId`): strings, booleans, and exact JSON numbers (`Byte`/`Short`/`Int`/`Long`, `Long`-range `BigInteger`, finite `Float`/`Double`, exact `Double`-representable `BigDecimal`). |
| `crit` | Paths of members a reader must understand (e.g., `"auth.kind"`). Unknown members are ignored unless named in `crit`, in which case the reader fails closed with `503` `unavailable`. Absent from 8.1 writers. |

Never carried: tokens, API keys, cookies or other headers, policy contents, matched statements, external attributes, or
client IP.

**Fail closed on encoding.** If the encoded header exceeds `cosec.gateway.identity.max-size` (default 6 KB), a listed
claim has an unsupported type/inexact number/`NaN`/infinity or exceeds 1024 characters, or the credential has no expiry
(e.g., an [API key](./authentication.md#api-keys) without `expires-at`), the gateway returns `500` `internal-error` and
logs the failure—never truncating.

**Credential stripping.** By default, the gateway strips all client credentials from forwarded requests: `Authorization`
header, the API key header (`cosec.pipeline.api-key-header`), the `authorization` query parameter, and the
case-insensitive `authorization` cookie from `Cookie` headers (and from parsed cookies seen by later filters or
`forward:` handlers, regardless of `cosec.pipeline.allow-cookie-token`). Other cookies pass through byte-for-byte;
stripped token pairs remove one `;`, drop empty resulting `Cookie` headers and leading whitespace, and remove an entire
`Cookie` header if a leading `$Version` hides the token behind `,` or a remaining `$Version` would become first.

Set `cosec.gateway.identity.forward-authorization=true` only when downstream services must re-verify tokens or act on
the user's behalf: credentials are then forwarded **only** to identity-eligible routes (`lb://`, `lb:http://`,
`lb:https://`, `lb:ws://`, `lb:wss://`, or `cosec-identity: true`, regardless of `cosec.gateway.identity.enabled`) and **only** when
the pipeline accepted them—rejected tokens (expired, revoked, invalid) stay at the gateway even on anonymous-permitted
routes.

### Services behind the gateway

Configure downstream services with `cosec.pipeline.mode=gateway` (default is `enforce`) and their web adapter
(`cosec-webflux` or `cosec-webmvc`). JWT is off by default in this mode; set `cosec.jwt.enabled=true` if the service
also issues tokens:

```yaml
cosec:
  pipeline:
    mode: gateway
    identity:
      only-gateway-can-reach: true   # required acknowledgement; startup fails without it
```

In `gateway` mode, `IdentityGate` reads `CoSec-Identity` and the starter wires no authenticator, snapshots, route map,
rate limiter, control plane, `AuthorizationChecker`, or Redis (a `cosec-cocache` jar on the classpath is unused unless
`cosec.jwt.enabled=true`, in which case Redis and CoCache are required for revocations; see
[Modules](../guide/introduction.md#modules)). Because the service trusts any `CoSec-Identity` it receives, **only the
gateway may reach it**—see [Services behind the gateway](../operations/deployment.md#services-behind-the-gateway) for
network isolation and startup checks (including refusal of Spring's hidden-method filter).

| Request | Response |
|---|---|
| No `CoSec-Identity` | Proceeds as anonymous principal `(0)`; your code decides visibility. |
| Valid identity | Proceeds as that principal and scope. |
| Unreadable (invalid base64url/JSON, duplicate keys, malformed `crit`, duplicate role, `iat`/`exp` past year 9999), repeated header, exceeds `cosec.pipeline.identity.max-size` (default 8 KB), or app mismatch with `cosec.authorization.scope.app-id` | `400` `invalid-request` |
| Missing `memberships` on a policy-enforcing forwarded-identity host (`cosec.pipeline.caller=forwarded-identity` or in-process control facade) | `400` `invalid-request` |
| Unknown version, future `iat`, or missing `auth.exp` | `401` `token-invalid` |
| Unknown member listed in `crit` (counted as `cosec.identity.refused{problem=unavailable}` and logged; upgrade service) | `503` `unavailable` |
| `auth.exp` elapsed, or `iat` older than `cosec.pipeline.identity.max-age` (default 60s) | `401` `token-expired` |

Time checks allow `cosec.authentication.revocation.skew` (default 5s) for clock skew. `max-age` bounds replay inside the
network (revocation runs at the gateway only). Responses echo the gateway's `CoSec-Request-Id`.

**Request-header size limit.** Requests exceeding the server's header limit fail before CoSec (`431` on Reactor Netty
and Jetty; plain `400` on Tomcat). When `server.max-http-request-header-size` is unset on a host that reads
`CoSec-Identity`, the starter computes `cosec.pipeline.identity.max-size` + 8 KB (16 KB by default) and sets
`ServerProperties.maxHttpRequestHeaderSize` (reported at startup; read the bound `ServerProperties` bean rather than
`Environment`, see [Computed, not configured](../operations/configuration.md#computed-not-configured)).

The bound [security context](#accessing-the-security-context) contains:

| Member | Content |
|---|---|
| `principal.id`, `tenantId` | `sub` and `tenant` (`(0)` when no identity header is present). |
| `scope.roles` | `roles`. |
| `principal.attributes` | `claims`. |
| `scope.appId`, `scope.spaceId` | `scope.app` and `scope.space`. |
| `forwardedIdentity.gatewayRequestId`, `forwardedIdentity.credentialId` | Gateway `rid` and credential id (`auth.jti`). |
| `requestId` | Gateway's `CoSec-Request-Id`. |
| `deviceId` | Request's `CoSec-Device-Id` (same single-value rule, else `400`). |

`auth.session` and `auth.iat` are preserved so tenant switching can issue from a live session; identities without them
(API keys or older gateways) read normally but cannot be switched from. Services read `CoSec-Identity` strictly, so
always upgrade downstream services before upgrading the gateway. On a service with `cosec.authorization.scope.app-id`,
an identity naming another app (or none) is refused with `400` `invalid-request`.

**Testing downstream services.** Use `IdentityHeader` from `cosec-testkit` (stable, no opt-in) to generate valid headers
for local tests; it encodes and round-trip validates input, throwing with the offending field on error:

```kotlin
// Matches what a gateway forwards for a CoSec token (jti, auth.iat, iat, rid, and session filled in).
val header = IdentityHeader.forSubject("alice", tenant = "acme", app = "order", roles = setOf("clerk"))
webTestClient.get().uri("/orders/1").header(IdentityHeader.NAME, header).exchange()
```

- `IdentityHeader.of(identity)` encodes any `Identity` (`cosec-spi`), including API keys, role-capped credentials, and
  claims.
- `IdentityHeader.withToken(token, verifier, revocations, claims)` runs CoSec's authenticator and issuer on a real token
  (use this instead of `forSubject`'s synthetic session when testing session-backed flows such as tenant switching).
- **One-minute validity:** headers expire after `cosec.pipeline.identity.max-age` (60s + 5s skew) regardless of
  `validFor`; build a fresh header per request rather than sharing one across a test class.

Keep `cosec-testkit` off production classpaths and restrict network access to the gateway only.

## Control-plane routes

With `cosec-control` and `cosec-cocache`, the starter mounts the control-plane HTTP API as functional routes under
`{cosec.control.http.base-path}/v1` (default `/cosec/control/v1`) on WebFlux and WebMvc hosts. API operations are
covered in [Testing policies](../policies/testing.md) and [Explaining a decision](./checks.md#explaining-a-decision).

- **Pipeline first:** control routes pass through the host's normal pipeline, so your documents must permit them (e.g.,
  `http:POST` on `http:path:/cosec/control/v1/**` for authenticated callers). Before the first platform document is
  published via `cosec-migrate publish` ([Quick start](../guide/quick-start.md#publish-the-platform-document)), every
  request returns `503`.
- **Control-plane authorization second:** each call is re-authorized as the requesting principal in
  `cosec.control.app-id` (default `cosec-control`, default space) against confirmed-current documents. Anonymous
  requests return `401` before reading the body on both stacks. Tenant isolation is enforced unconditionally ahead of
  policies: a tenant principal can operate only on its own tenant document.
- **Request body limits:** WebMvc reads up to the document cap plus 2 MB (10 MB) and rejects larger bodies unread with
  `400` `invalid-request`. WebFlux uses `spring.codec.max-in-memory-size` (default 256 KB)—raise it on hosts accepting
  large documents.
- **Gateway hosts:** because `PipelineGatewayFilter` covers gateway routes only, the starter mounts a `PipelineWebFilter`
  scoped to the control base path.

In addition to the standard problem types above, the control API returns `not-found` (`404`), `conflict` (`409`), `gone`
(`410`), `precondition-failed` (`412`), `unprocessable` (`422`), and `precondition-required` (`428`). Client-actionable
errors (`400`, `409`, `410`, `412`, `422`, `428`) include a `detail` member describing the request issue (never raw
exception messages); `401`, `403`, `404`, `500`, and `503` carry no `detail` so refusals never disclose whether a
document, change, or `DENY` exists. Corrupt stored documents or records return `500`.

**Next:** issue, refresh and revoke the tokens the adapter reads, in [Authentication](./authentication.md).
