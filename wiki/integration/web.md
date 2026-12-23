---
title: "Web Integration"
description: "Wire CoSec into Spring WebFlux, Spring MVC or Spring Cloud Gateway, map routes to actions, and read its decisions in your code."
---

# Web Integration

For developers wiring CoSec into a web application or gateway. This page covers choosing an adapter, what happens
to a request on its way through CoSec, route maps, the responses CoSec writes, the `CoSec-*` parameters it reads,
and how to reach the security context from your handlers. It is the home of the status mapping and the problem
types.

## Choosing an adapter

Pick the adapter for your stack by adding its module next to `cosec-spring-boot`. All three hand the
request to the same `Pipeline`, so they answer every request byte for byte alike; only the plumbing differs.

| Stack | Module | Filter the starter registers | Order |
|---|---|---|---|
| Spring WebFlux | `cosec-webflux` | `PipelineWebFilter` (`WebFilter`) | `1000` |
| Spring MVC | `cosec-webmvc` | `PipelineServletFilter` (servlet `Filter`, every URL) | `-9999` |
| Spring Cloud Gateway | `cosec-gateway` | `PipelineGatewayFilter` (`GlobalFilter`) | `HIGHEST_PRECEDENCE + 10` |

On both web stacks CoSec runs after Spring Boot's filters that rewrite the request, so it authorizes what is executed:
the hidden-method filter (`spring.mvc.hiddenmethod.filter.enabled`, `-10000`), which turns a `POST` with `_method=DELETE`
into a DELETE, runs first, and the DELETE is what CoSec decides. A filter of your own that rewrites the method or the
path must run before CoSec too: one after it changes the request CoSec has already authorized. On Spring Cloud Gateway
the question does not arise: the gateway turns the reactive hidden-method filter off itself
(`spring.webflux.hiddenmethod.filter.enabled=false`, ahead of every other property source), so it never rewrites the
method it forwards.

Every adapter needs its module, `cosec-cocache` (the snapshot documents and token revocation live in Redis) and a
JWT secret; a WebFlux or WebMvc host also takes a route map, without which its requests are decided on their HTTP method
and path ([Route maps](#route-maps)). A service that only reads the identity its gateway forwards needs none of them
([Services behind the gateway](#services-behind-the-gateway)). The
[Quick start](../guide/quick-start.md#add-the-dependency) shows the dependencies; the snippets below show only what
differs.

**Spring WebFlux.** The filter starts the pipeline on the event loop without a thread switch. After a real
suspension (a Redis read, say) the request continues on `Dispatchers.Default`, never on a client library's I/O
thread.

**Spring MVC.** The servlet filter blocks its request thread until the outcome is known, which is the normal
servlet model. It authorizes the `REQUEST` dispatch, the one a client's request makes. The container's other dispatches
of that request are not authorized again: a `forward:` or include your handler makes (its target runs as the request
CoSec permitted), an `ASYNC` dispatch that resumes it, and the `ERROR` dispatch that renders an error page. None of them
reaches a handler the client chose, but a handler that forwards to another path decides that the target may run.

**Spring Cloud Gateway.** When the gateway's `GlobalFilter` is on the classpath, the starter registers
`PipelineGatewayFilter` and no `PipelineWebFilter`. See [Gateway](#gateway) for what differs.

The starter checks the adapter at startup (STA-1): a Spring MVC host without `cosec-webmvc`, a WebFlux host without
`cosec-webflux` or a Spring Cloud Gateway host without `cosec-gateway` does not start, and the message names the
artifact. A gateway host is checked even with `cosec.enabled=false`, because the gateway filter that strips a client's
`CoSec-Identity` header comes with `cosec-gateway`. The [module list](../guide/introduction.md#modules) names what
each module needs with it. Once every bean exists, it also checks the gate itself: a web host with CoSec on that
registers none of the three filters, neither as a bean of its type nor as a `FilterRegistrationBean` around one, does
not start ([message](../operations/troubleshooting.md#startup-fails-on-a-missing-module)). An application may replace
the adapter's bean with its own instance of the same filter; one of another type is no gate.

## How a request is handled

Every adapter reads the request once into `HttpFacts` and hands it to `Pipeline.evaluate`, which ends in an
`Outcome`, errors included. Only a request whose client goes away has none: it is cancelled, and nothing is written. The
adapter only writes that outcome; it never decides anything itself.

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

1. The adapter receives the request.
2. It reads the method, raw path (without the context path), query, headers, cookies and the
   [client IP](#client-ip-behind-proxies), and hands them to the pipeline.
3. The pipeline rejects a path or a `CoSec-*` parameter it cannot read without ambiguity, with `400`
   ([The request path](#the-request-path), [App and space](#app-and-space)), and resolves the
   [route](#route-maps) into an action and a resource.
4. It authenticates the credential ([Authentication](./authentication.md)), resolves the principal's memberships,
   checks the scope, and reads the snapshot documents the request needs.
5. The engine decides, as the [security model](../guide/security-model.md#evaluation-order) describes.
6. It returns Permit, Deny or Indeterminate.
7. A Permit's rate limit obligations run ([Rate limiting](../policies/rate-limiting.md)), and the decision becomes
   an `Outcome` ([Responses and status codes](#responses-and-status-codes)).
8. The pipeline returns the outcome to the adapter.
9. For a Permit, the adapter binds the security context where your code can read it
   ([Accessing the security context](#accessing-the-security-context)).
10. The request continues to your handler, or to the route's downstream service.
11. Anything else gets its status, its headers and a problem body, and never reaches your handler.

Why there is exactly one decision path is in [Architecture overview](../architecture/overview.md).

**What every adapter reads alike, whatever the server.** Tomcat, Jetty and Reactor Netty, servlet or reactive, hand a
request over differently in a few places; the adapters read it the same way on all of them
(`RealServerFactsParityTest`):

- A header sent more than once, in any letter case, is every value it was sent with, in order, once each.
- A cookie value wrapped in double quotes is read without them (`q="v"` is `v`): Tomcat keeps the quotes, the others
  drop them. A token in the `authorization` cookie reads the same either way.
- A `?` with nothing after it is no query, as no `?` is.

Headers and cookies are read from the server's own request when the pipeline asks, not copied first. Nothing reads the
server's request after the response (`PIP-32`): a servlet container may reuse its request object once the response is
written, and Tomcat refuses to read a recycled one. What outlives a request carries what it was decided on:

- A decision event, and so what a listener keeps of it and the audit record made from it, holds the method, the
  path, the client address and the device id as values, not as views.
- A shadow listener's replay reads a copy of the headers made while the request was decided.
- A security context your application keeps answers its principal, scope, request id and device id from values. A
  check made with it during the request copies the headers it may read before the request ends, even on a thread of
  your own; after the end every check is refused (`PIP-26`).

## The request path

The path CoSec authorizes is the request path within the application:

| Adapter | Path |
|---|---|
| Spring MVC | The request URI without the servlet context path (`server.servlet.context-path`). It keeps the `DispatcherServlet` mapping prefix: with `spring.mvc.servlet.path=/api`, `/api/admin/users` is authorized as `/api/admin/users`. The context path is removed segment by segment, however the client wrote it (`/%61pp/orders` with the context path `/app` is `/orders`); a URI that does not start with it is `400` (`PIP-20`). |
| WebFlux, Gateway | The path within the application, without `spring.webflux.base-path`. |

Before anything else, `PathNormalizer` checks it. On every adapter the path is:

- **without `;` path parameters**, as Spring routes it: `/orders;jsessionid=1/42` is authorized as `/orders/42`;
- **not decoded**: the resource of an unmapped request is the path as received, percent-escapes included. How
  patterns match encoded paths is in [Policy language](../policies/language.md);
- **rejected with `400` `invalid-request`**, before authentication, when after removing path parameters and
  decoding once it has a `.` or `..` segment (also with an encoded `;`), when
  it has a malformed percent-escape, when it is longer than 2048 characters as received (percent-encoded), or when a
  segment is longer than 256 characters once decoded (UTF-16 units, as the matchers see it). So
  `/public/..;/admin`, which a servlet container resolves to `/admin`, is rejected, and a segment of 29 CJK characters
  (261 encoded) is not: the segment bound is the same in every script, while the path bound counts what arrives, so a
  single segment of CJK text holds at most 227 characters. A pattern with `decodeAndParseSegments: false` reads the
  segments as received, so it matches no path with a segment longer than 256 characters as received;
- **rejected the same way** when it has an empty segment before its end (`//admin`, `/admin//x`, or `/;x/admin`, which
  removing the path parameter makes `//admin`), an encoded separator (`%2F` or `%2f`), or a backslash (`\`, `%5C` or
  `%5c`). A pattern reads these as segments of their own or as part of one, so a `DENY` under `/admin` would not match
  them, while a backend that merges slashes, decodes separators or reads `\` as `/` serves them as `/admin/...`. The
  same holds inside a path parameter (`/public;a%2F..%2Fadmin`), which is no part of the path decided and which a
  gateway still forwards, so a matrix parameter cannot carry an encoded `/`: encode it twice or send it in the query. A
  separator encoded twice (`%252F`, `%255C`) decodes once, to text, and is decided;
- **rejected the same way** when it holds an encoded `;` (`%3B`) or an encoded control character (`%00` to `%1F`,
  `%7F`), in either case of the hex digits and anywhere in the path, path parameters included (`PIP-30`). CoSec reads
  them as text of a segment, but a backend behind a gateway that decodes before it strips path parameters serves
  `/admin%3Bx/users` as `/admin/users`, and one that stops at NUL or drops what follows a control character serves
  another path again. `%25` is data of a segment: `%253B` decodes once, to the text `%3B`, and is decided, as is a
  trailing `.` or space. A raw control character is refused too, though the servers CoSec runs on already refuse one
  before any filter. Some servers refuse a few of the encoded spellings themselves as well: Jetty every encoded
  control character (and `%25`), Tomcat `%00`;
- **kept with a trailing `/`**: `/admin/` is its own path, as in Spring's routing, for an ALLOW: a pattern written
  `/admin` does not permit it, and `/admin/**` does. In the deny direction a trailing `/` does not count (`PIP-35`): a
  DENY or a rate limit rule on `/orders/{id}` also covers `/orders/123/`, and one on `/orders/` covers `/orders`, since a
  backend may serve both spellings as one (Express without strict routing, Rails, ASP.NET Core, Spring 5 with
  `useTrailingSlashMatch`). On a host with a route map, a path that maps to no route and maps in its other spelling
  (`/orders/123/` for a route `/orders/{id}`, or `/orders` for a route `/orders/`) is refused `400` `invalid-request`
  before authentication: deciding it in the `http` namespace would step around the route's DENYs, and mapping it would
  widen its ALLOWs. A route written with a trailing `/` still loads.

## Route maps

A route map gives each route of a service an action and a typed resource, so policies speak of `order:read` on
`order/42` rather than `GET /orders/42`. WebFlux and WebMvc hosts load the route maps listed in
`cosec.authorization.routes.location`, a comma-separated list; unset, a host loads none:

```json
{
  "service": "order",
  "routes": [
    { "method": "GET",  "path": "/orders/{orderId}",        "action": "order:read",   "resource": "order/{orderId}" },
    { "method": "POST", "path": "/orders/{orderId}/cancel", "action": "order:cancel", "resource": "order/{orderId}" }
  ]
}
```

- A route matches a request with exactly its `method` whose path matches its `path` pattern; a `HEAD` request takes a
  `HEAD` route, and without one the `GET` route, since servers serve `HEAD` with the `GET` handler (`PIP-18`). The
  resource template's `{variables}` are captures of the path.
- A request no route matches keeps the action `http:<METHOD>` (`http:GET` for a `HEAD` request) on the resource
  `http:path:<path>`. A statement on a
  `service:verb` action never covers it: no route falls back to a wildcard. The reverse holds too: a statement or a
  rate limit rule on `http:` never covers a mapped request, the platform's included
  ([Authorizing business actions](../scenarios/route-maps.md)).
- A route map loads whole or not at all. A location that does not exist, a malformed file (an unknown or missing
  field, a repeated key, a value of the wrong type), a file with no routes, a malformed route, or two routes one
  request could match (same method, paths not provably disjoint) fails startup and names the location.
- With the property unset the host loads no route map, unless `classpath:cosec-routes.json` exists: then startup
  fails until the property names that file or is set to an empty value, which runs without a route map on purpose.
  The startup log names each map loaded, its service and its route count, or says there is none.
- A captured value that is empty or holds a `/` (a decoded `%2F`) cannot be a segment of a typed resource id: the
  request is refused with `400` `invalid-request`, never evaluated as another resource.

A check in code ([Checks in code](./checks.md)) applies no route map: it decides the action and the resource it is
given, so `check(security, "http:POST", path)` is decided as `http:POST` even where a route maps that request. Check a
mapped route by its action and typed resource
([A check and a mapped route](./checks.md#a-check-and-a-mapped-route)).

A Spring Cloud Gateway host loads no route map: every gateway request is in the `http` namespace.

With `cosec-openapi`, springdoc and Spring Boot Actuator, the endpoint `cosecServiceGenerator/routes` generates a
route map from the OpenAPI document springdoc scans, and `cosecServiceGenerator/app` the matching app document to publish through
the control plane ([Role permissions](../policies/role-permissions.md)).

## Responses and status codes

Every status comes from `StatusMapping` in the pipeline; the adapters only copy it to the response. A request
proceeds to your handler only on a Permit.

| Status | Problem type | When |
|---|---|---|
| `200` (proceeds) | none, your handler answers | The decision is Permit and every rate limit obligation had a permit left. |
| `400` | `invalid-request` | The path cannot be read without ambiguity ([The request path](#the-request-path)), the method holds a lower-case letter (`PIP-18`), a `CoSec-*` parameter has conflicting values ([App and space](#app-and-space)), a route captured a value that cannot be a resource id segment ([Route maps](#route-maps)), or a header was sent with different values and a document the request is decided on reads it, whatever the effect of the statement that reads it ([Headers](../policies/language.md#headers), `PIP-12`). The engine never sees the request. Behind a gateway: a `CoSec-Identity` that cannot be read ([Services behind the gateway](#services-behind-the-gateway)). |
| `401` | `unauthorized` | Deny, and the caller is anonymous: no credential. Includes a rejected scope, such as an anonymous request that declares `CoSec-Space-Id`. |
| `401` | `token-invalid` | Deny, and the credential was rejected as invalid: a token that does not verify, or an unknown, disabled or expired API key. Behind a gateway: a `CoSec-Identity` of an unknown version, from the future, or without a credential expiry. |
| `401` | `token-expired` | Deny, and the token had expired. Behind a gateway: a `CoSec-Identity`, or its credential, that is too old. |
| `401` | `token-revoked` | Deny, and the token, or every token of its principal, was revoked. |
| `403` | `forbidden` | Deny, and the caller is authenticated: an explicit DENY, the implicit deny, or the platform boundary. |
| `403` | `scope-rejected` | The caller is authenticated, and the scope was rejected: a credential that declares an app other than the host's, or none on a host with one, or an app that cannot be an app id; a space the principal has no role in; or the space `*`, or a space id beginning with `(`, which are CoSec's. |
| `429` | `too-many-requests` | Permit, but a matching [rate limit rule](../policies/rate-limiting.md) has no permit left. |
| `503` | `unavailable` | No decision could be made: Indeterminate, the authenticator or a membership provider failed or timed out, the snapshot source failed, a strict rate limit rule could not be counted, a REQUIRED decision listener failed on a Permit, a Permit only break-glass gives without a REQUIRED listener, or `cosec.pipeline.timeout` passed. |
| `500` | `internal-error` | An exception nothing modelled: a defect of CoSec. At a gateway, also a Permit whose identity cannot be forwarded ([Forwarding the identity](#forwarding-the-identity)). |

A rejected credential is not an error. The request is evaluated as anonymous: a Permit still proceeds (a public
path works with an expired token), and only a Deny names the credential's problem. Explicit and implicit denies
are both `forbidden` (or `unauthorized`), so a response never tells a caller that a DENY exists. Why errors refuse
is in [Fail closed](../guide/security-model.md#fail-closed); for each status, the
[troubleshooting guide](../operations/troubleshooting.md) lists the usual causes.

### Problem bodies

Every response that does not proceed has an RFC 9457 body with the content type `application/problem+json`:

```json
{"type":"https://cosec.ahoo.me/problems/forbidden","title":"Forbidden","status":403,"code":"FORBIDDEN","requestId":"0ef3c9d2a4b14d7e","traceId":"4bf92f3577b34da6a3ce929d0e0e4736"}
```

| Member | Content |
|---|---|
| `type` | `https://cosec.ahoo.me/problems/<slug>`, one per row of the table above. |
| `title` | `Invalid Request`, `Unauthorized`, `Token Invalid`, `Token Expired`, `Token Revoked`, `Forbidden`, `Scope Rejected`, `Too Many Requests`, `Service Unavailable`, `Internal Server Error`. |
| `status` | The HTTP status. |
| `code` | The slug in upper snake case: `INVALID_REQUEST`, `UNAUTHORIZED`, `TOKEN_INVALID`, `TOKEN_EXPIRED`, `TOKEN_REVOKED`, `FORBIDDEN`, `SCOPE_REJECTED`, `TOO_MANY_REQUESTS`, `UNAVAILABLE`, `INTERNAL_ERROR`. |
| `requestId` | The same value as the `CoSec-Request-Id` response header. |
| `traceId` | The trace id, only when tracing captured one at the adapter. |

The members always come in this order, and the body holds nothing else: no policy, statement, binding, cause or
exception message. One hand-written encoder (`ProblemEncoder`) writes it, so the three adapters produce the same
bytes whatever the host's JSON configuration. The body is ASCII: every non-ASCII and control character of the
request id is escaped. The vocabulary is also published as `schema/8.0/problem.schema.json`.

A host framework with its own problem catalog can render this body instead, with one `ProblemRenderer` bean
(`PIP-34`, [Problem renderer](../architecture/extending.md#problem-renderer)): behind all three adapters and the served
login routes alike. The status and the headers stay CoSec's, and a renderer that fails is replaced by this body. Keep
`type` and `code` as they are here, or CoSec's own clients cannot read those refusals
([Clients](./clients.md#a-host-that-renders-its-own-problems)).

### Response headers

- **`CoSec-Request-Id`**, on every outcome, the `400`s included: the caller's own `CoSec-Request-Id` header when it
  is a plain id (1 to 64 characters of `A-Z a-z 0-9 . _ -`), otherwise a generated id. The gateway forwards it
  downstream.
- **`RateLimit-Limit`, `RateLimit-Remaining`, `RateLimit-Reset`**, when a matching rate limit rule was counted: on
  the proceeding response (for the rule with the fewest permits left) and on a `429`. A `429` also carries
  `Retry-After`. Their values are defined in
  [Responses and headers](../policies/rate-limiting.md#responses-and-headers).
- A `503` never carries `Retry-After`.

## App and space

The client sends the `CoSec-*` parameters as headers. A query parameter of the same name is not read: a scope in a URL
would reach access logs and `Referer` headers.

| Parameter | Meaning | Conditions read it as |
|---|---|---|
| `CoSec-Space-Id` | The space within the app. Accepted only when the principal has a role in it; empty means the default space. | `scope.space` (and `scope.roles`, the roles there) |
| `CoSec-Device-Id` | The caller's device. Informational unless a policy or the blacklist reads it. | `environment.device` |
| `CoSec-Request-Id` | Header only: the request id ([Response headers](#response-headers)). | |

In code, the header names are `CoSecParameters.SPACE_ID`, `DEVICE_ID` and `REQUEST_ID` (`me.ahoo.cosec.runtime.http`),
for a client or a filter of your own that sends or forwards them.

The client does not say which app a request is for: `scope.app` comes from the credential and the host
([Apps](./authentication.md#apps)).

Rules for reading them:

- Header names match ignoring case.
- A parameter may be sent several times, as long as every value is the same. When every value is blank (empty, or
  ASCII whitespace only), the parameter is not sent.
- Two different values make the request ambiguous: the pipeline and your handler could read different scopes. It is
  refused with `400` `invalid-request`. A blank value beside a non-blank one is different too: a handler that read the
  blank one would be in the default space. Blank means ASCII whitespace only, so a value of Unicode spaces, such as a
  no-break space, which `trim()` keeps, is a value.
- A request body is never read: an authorization filter does not read request bodies.

How `ScopeResolver` checks the app and space, and what the client therefore controls, is in
[Trust boundaries](../guide/security-model.md#trust-boundaries). How a token carries `role@space` is in
[Roles and spaces](./authentication.md#roles-and-spaces), and how role bindings are scoped to an app and a space in
[Role permissions](../policies/role-permissions.md). Read the validated scope from the
[security context](#accessing-the-security-context), never from the headers: the headers are what the client
declared.

## Accessing the security context

For a request that proceeds, the adapter binds a `SecurityContext` (`me.ahoo.cosec.api.context`) built from the
pipeline's outcome. A refused request never reaches your handler. Its `principal` is a `CoSecPrincipal`
(`me.ahoo.cosec.api.principal`) and its `scope` a `SecurityScope` (`me.ahoo.cosec.api.context`). To give a handler
under test such a context, see [Testing your application](../policies/testing.md#testing-your-application).

| Member | Content |
|---|---|
| `principal.id` | The principal; `(0)` for an anonymous caller. |
| `principal.authenticated` | Whether a credential proved the principal. |
| `tenantId` | The scope's tenant: the principal's, or `(0)` for an anonymous caller. |
| `principal.attributes` | The credential's attributes (the token's `attributes` claim; `apiKeyId` for an API key). Behind a gateway: the forwarded `claims`. |
| `scope.appId`, `scope.spaceId`, `scope.roles` | The scope `ScopeResolver` validated: app, space (empty for the default space) and the principal's roles there, by their bare names (`editor`, not `editor@team-a`). The principal's roles in other spaces and the policies attached to it are not on the context. |
| `forwardedIdentity` | Behind a gateway, the gateway's request id and the id of the caller's credential; otherwise null. |
| `requestId` | The request's id as CoSec used it in audit records, spans and problem responses: the client's `CoSec-Request-Id` when it sent an acceptable one, else the one CoSec generated, which no request header holds. |
| `deviceId` | The device the client declared in `CoSec-Device-Id`, empty when none. Declared by the client: CoSec checks its form only (one value, else `400`), so it is not proof of a device. |

The context is read-only: nothing an application could set reaches a decision. Every accessor below answers only the
context CoSec's pipeline made (`PIP-27`): anything else under `SecurityContext.KEY`, which an application filter or a
library may have put on the exchange, the Reactor context or the servlet request, reads as no context at all, never as
an authenticated caller.

**WebFlux and the gateway**: from the exchange attributes, or from the Reactor context of the request.

**The request's `java.security.Principal`** is CoSec's if and only if CoSec authenticated the request, on all three
stacks (`PIP-28`):

- **A request CoSec authenticated** carries CoSec's principal, the same object as the context's `principal`:
  `exchange.getPrincipal()` on WebFlux and the gateway, `getUserPrincipal()` on Spring MVC (with `getRemoteUser()` its
  id), and a `java.security.Principal` handler parameter on both. It replaces whatever the container or a filter in
  front had set, since CoSec decided the request.
- **A request CoSec treats as anonymous** carries none of CoSec's: what it already had is left as it was.

On a host that pairs CoSec with Spring Security or container login, a principal on a request CoSec treated as anonymous
is that other layer's user, not CoSec's: what CoSec knows about the caller is the `SecurityContext`, and that is the
thing to read (`principal.authenticated`, `principal.id`). On Spring MVC, `isUserInRole` answers `false` and
`getAuthType()` `null` for a request CoSec authenticated: CoSec's roles are per space and not the container's, and the
container's would be another user's. Ask CoSec about roles through the `SecurityContext` and a check
([Checks in code](./checks.md)), never through `isUserInRole`. On an async request the principal is there on the ASYNC
dispatch too; the error page, which the container renders after the request has ended, carries none of CoSec's.

```kotlin
import me.ahoo.cosec.webflux.ReactiveSecurityContexts.requireSecurityContext
import me.ahoo.cosec.webflux.ServerWebExchanges.securityContextOrNull

fun currentUser(): Mono<String> =
    Mono.deferContextual { context -> Mono.just(context.requireSecurityContext().principal.id) }

// with an exchange at hand; null if CoSec did not handle the request
val securityContext = exchange.securityContextOrNull()
```

Every reader, on both stacks, comes in two forms, and the name says which (UA-7):
`requireSecurityContext()` throws an `IllegalStateException` where CoSec did not handle the request, saying what to
do (register the filter) and where else to read the context; `securityContextOrNull()` answers `null`, which a caller
must treat as "no context", never as "no restriction". The readers are `ReactiveSecurityContexts` (a Reactor
`ContextView`), `ServerWebExchanges` (an exchange), `ServletRequests` (a servlet request) and `CoSecSecurityContextHolder`
(the request thread), each `@JvmStatic` for Java: `ServletRequests.requireSecurityContext(request)`.

**Gateway filters and load balancers.** In a custom `WebFilter` or Spring Cloud Gateway `GatewayFilter` running after
`PipelineGatewayFilter` ([Filter order](#filter-order)), read the verified context with
`ServerWebExchanges.securityContextOrNull()` or `requireSecurityContext()` (the bound attribute survives
`exchange.mutate()...build()`). In a Spring Cloud LoadBalancer extension (`ReactorServiceInstanceLoadBalancer`),
`ReactiveLoadBalancerClientFilter` passes `exchange.attributes` into `RequestData`; read the verified context directly
in memory with `ServerWebExchanges.securityContextOrNull(requestData.attributes)` (or
`requestData.attributes.securityContextOrNull()` in Kotlin) instead of a raw
`requestData.attributes[SecurityContext.KEY] as? SecurityContext` cast. This performs zero header decoding and enforces
the same `PIP-27` trust check as reading from the exchange, rejecting any forged or hand-crafted `SecurityContext`
placed under `SecurityContext.KEY`:

```kotlin
import me.ahoo.cosec.webflux.ServerWebExchanges.securityContextOrNull

val securityContext = requestData.attributes.securityContextOrNull()
```

**Spring MVC**: in a handler, declare a `SecurityContext` parameter. The starter registers its resolver
(`SecurityContextArgumentResolver`), which reads the context from the request, so the parameter is the context of the
handler's own request in every kind of handler: blocking, `suspend` and async. A nullable parameter is null where CoSec
did not handle the request. The parameter's type is `SecurityContext` itself: a parameter of a subtype of your own is
left to your resolver.

```kotlin
@GetMapping("/orders/{id}")
suspend fun order(@PathVariable id: String, security: SecurityContext): Order = orders.find(security.tenantId, id)
```

Elsewhere, read it from the servlet request, or, in blocking code on the request thread, from the thread-bound holder:

```kotlin
import me.ahoo.cosec.webmvc.CoSecSecurityContextHolder
import me.ahoo.cosec.webmvc.ServletRequests.securityContextOrNull

val securityContext = httpServletRequest.securityContextOrNull()
// blocking code on the request thread only
val securityContext = CoSecSecurityContextHolder.requireSecurityContext()
```

The holder is a thread-local, which the filter binds for the request's thread and clears when the request completes.
A `suspend` handler is not blocking code: Spring runs it on `Dispatchers.Unconfined`, so after a suspension it goes on
on whatever thread resumed it, which may serve another request (a shared `Mutex`, `Channel` or deferred value, a
single-flight cache load). So the holder is:

- **restored**, with Micrometer's `io.micrometer:context-propagation` on the classpath and
  `spring.reactor.context-propagation=auto`: Spring restores it with its other thread-locals on every resumption;
- **unbound** otherwise, before the handler runs (`PIP-22`): `requireSecurityContext()` fails at once, before or after
  any suspension, and its message names the parameter; `securityContextOrNull()` is `null`, which a caller must treat as "no context", never
  as "no restriction". It stays unbound for whatever runs after the handler on that request's threads:
  other interceptors' `postHandle` and `afterCompletion`, and filters once the chain returns. One case is left: a `suspend` handler resumed on the thread of a request whose
  handler is blocking finds **that request's** context there, so code that reads the holder only after such a
  resumption, and never before a suspension, reads another request's principal.

The startup log says which a host has, in a line that starts `CoSecSecurityContextHolder in suspend handlers`. An async
handler (`Callable`, `DeferredResult`) and a thread of your own find no holder, with the same message. In all of these,
use the parameter or the request.

The context is the one `AuthorizationChecker` accepts, to ask whether the same principal may do something else,
for as long as the request is in progress: once the adapter has ended the request, a check of its context is `false`
([Checks in code](./checks.md#how-a-check-relates-to-the-request-pipeline), `PIP-26`). It is what the pipeline resolved
for that request, and is never re-checked for revocation or changed roles, so do not store it or hand it to work that
runs after the request ([Work that is not the request](./checks.md#work-that-is-not-the-request)). On Spring MVC the
filter takes the REQUEST dispatch only: an error page, rendered on the ERROR dispatch after the request has ended,
still reads the context, and every check of it there is `false`.

## Client IP behind proxies

Policies, rate limit keys, the blacklist and audit events see the client IP as `environment.ip`. CoSec reads it once,
from one party it trusts (`PIP-16`), and how depends on whether your server already resolves forwarded headers:
`server.request.header.forwarded.strategy` (or its deprecated predecessor `server.forward-headers-strategy`, whose
`native` is `web-server`), which Spring Boot sets to `web-server` by itself on Kubernetes, Cloud Foundry, Heroku and the
other cloud platforms it detects. The startup log names the reading in a line that ends with `(PIP-16)`.

| Server and strategy | Where the client IP comes from | `cosec.authorization.remote-ip.max-trusted-index` |
|---|---|---|
| Any server, no strategy (`none`, the default off a cloud platform) | The `X-Forwarded-For` entry that many places from the right; the connection's peer without the header | The number of proxies in front of the host (default `1`); `0` reads the peer only |
| Tomcat, `web-server` (also when `server.tomcat.remoteip.remote-ip-header` or `protocol-header` is set) | The address Tomcat's `RemoteIpValve` resolved; CoSec does not read the header again | Leave it unset: the proxies Tomcat trusts are `server.tomcat.remoteip.internal-proxies` and `trusted-proxies`. Setting it fails startup |
| Reactor Netty or Jetty, `web-server` | The `X-Forwarded-For` entry that many places from the right, never the address the server took from a header the client writes; unknown without the header | At least `1`; `0` fails startup |
| `framework`, or a `ForwardedHeaderFilter` or `ForwardedHeaderTransformer` bean that rewrites | Startup fails: Spring's filter makes the leftmost entry, which the client writes, the remote address | |
| `web-server` on a server CoSec cannot tell, such as a war in an external container | Startup fails: set `server.request.header.forwarded.strategy=none` and the index | |

The entry counted from the right is the one the outermost of your proxies appended, so a value the client put at the
left of the header is never used. When the header has fewer entries than that, the leftmost one is used. Several
`X-Forwarded-For` lines are one list, in the order received, so a client's own line stays left of your proxy's. A
request without the header uses the connection's peer, and has no address on Reactor Netty or Jetty under `native`.
An entry written with a port, brackets or a zone (`192.0.2.1:8080`, `[2001:db8::1]:443`, `fe80::1%en0`) is read as its
address. One that is no address (`unknown`) makes `environment.ip` unavailable: a DENY that reads it is `503`, and the
blacklist cannot be read for it (`PIP-17`). A server that reports no peer (Reactor Netty listening on a Unix domain
socket, for one) gives the same `unknown`, never an empty address: every request has a peer, so one the server does not
report could not be read, and a DENY or the blacklist on the address answers `503` rather than being skipped, alike
behind the three adapters. Such a host decides on the address only behind a proxy that writes `X-Forwarded-For`, with the
index at `1` or more. The IP is never resolved through reverse DNS.

CoSec reads `X-Forwarded-For` only. A proxy in front of it must append to that header, or overwrite it; one that writes
only `Forwarded` (RFC 7239) and passes a client's `X-Forwarded-For` on lets the client choose the address, so configure
it to overwrite or remove `X-Forwarded-For`. On a host that clients reach directly, set the index to `0` (with no
strategy), or a client can write any address into the header. While the property is not written, the startup line that
names the reading says that the default `1` is in effect and what that risks.

## Request attributes

Besides the credential, the scope, the action and the resource, conditions can read what the HTTP request carries
(`http.header.<name>`, `http.origin`, `http.referer` and their hosts), which the client writes, and **request
attributes**, `request.attributes.<name>`, which the adapter sets and the client cannot. The gateway filter sets
`request.attributes.cosec.audit.routeId`, the id of the matched route, and `request.attributes.cosec.identity.forward`:
`true` on a route that [receives the identity](#forwarding-the-identity), `false` on any other. The attribute names,
and how a header sent more than once is read, are in [Policy language](../policies/language.md); which of them the
client controls is in [Trust boundaries](../guide/security-model.md#trust-boundaries).

Facts the request does not carry come from `AttributeProvider` beans as **external attributes**,
`ext.<provider>.<name>`, fetched only when a candidate statement reads them
([Missing external attributes](../guide/security-model.md#missing-external-attributes)). The built-in ones:

| Attributes | Added by | Value |
|---|---|---|
| `ext.ip2region.country`, `.province`, `.city`, `.isp` | `cosec-ip2region`, with `cosec.ip2region.enabled` (on by default) | The client IP's location from an embedded [ip2region](https://github.com/lionsoul2014/ip2region) database: IPv4's is bundled, IPv6's comes from `cosec.ip2region.ipv6-location`. An address no database covers (IPv6 without one, or no address) is unavailable; a field the database does not know (a private address's country) is absent. |
| `ext.blacklist.principal`, `.ip`, `.device` | Your `BlacklistAttributeProvider` bean | Whether the request is blocked ([Blacklist](../guide/security-model.md#blacklist)). |

```json
{ "eq": ["ext.ip2region.country", "中国"] }
```

A geo block is a DENY on these attributes, and what it does with an address it cannot locate is the author's choice.
Written as `DENY when country in [...]`, a client whose country the database does not know (a private address) is not
blocked, and one it cannot locate at all (IPv6 without an IPv6 database) makes the request `503`, never let through. To
block everyone outside a list instead, write the DENY as `not in [allowed]`, which an absent country also matches; to let
an unlocatable client through, mark the DENY `onMissing: nomatch`
([Missing external attributes](../guide/security-model.md#missing-external-attributes)).

To add your own, declare an `AttributeProvider` bean ([Extending CoSec](../architecture/extending.md)).

## CORS

CoSec sets no `Access-Control-*` header itself. A browser client needs the application to configure CORS, and where that
happens decides what the browser sees. A preflight is an `OPTIONS` request with no credentials, so without more the
pipeline decides it as the action `http:OPTIONS` for an anonymous caller: `401` unless a statement lets one do that. On
Spring MVC and WebFlux the application's own CORS configuration (`@CrossOrigin`, `addCorsMappings`) runs in the handler
mapping, after CoSec's filter, so by default it never gets to answer a preflight. **An application that declares a
`CorsConfigurationSource` bean gets a CORS filter before CoSec's from the starter** (`STA-5`, below), and then the
preflight is answered and not decided.

| Stack | CORS without a `CorsConfigurationSource` bean | A preflight | A refused request's CORS headers |
|---|---|---|---|
| Spring MVC | In `DispatcherServlet`, after CoSec | Decided by CoSec: `http:OPTIONS`, `401` for an anonymous one | None: the browser cannot read the problem |
| WebFlux | In the handler mapping, after `PipelineWebFilter` | Decided by CoSec, as on MVC | None |
| Gateway | `spring.cloud.gateway.server.webflux.globalcors`, when the route is matched, before the gateway filter | Answered by the gateway, never decided | Added before CoSec answers |

What a browser accepts, tried on Tomcat (MVC) and Reactor Netty (WebFlux) with a preflight and a cross-origin `GET`:

| Configuration | A preflight | A refused request (`401`) |
|---|---|---|
| Nothing | `401`, no CORS headers: the browser blocks the request | No CORS headers |
| A statement that lets anyone do `http:OPTIONS`, and **no** CORS configuration | `200` **without** `Access-Control-*` headers: the browser blocks it as well | No CORS headers |
| That statement, and Spring's own CORS configuration | `200` with the headers, answered by Spring once it is past CoSec | Still none: only permitted requests carry them |
| **A `CorsConfigurationSource` bean** (the starter's filter), or any CORS filter before CoSec | `200` with the headers, on any path, never decided and never reaching CoSec or a handler | The CORS headers too, so a script can read the `401` and its problem |

A statement that permits `http:OPTIONS` only lets the preflight through CoSec: it is not a CORS configuration, and
something else must still set the headers. The filter before CoSec is the way that serves both a preflight and a
refusal; on every stack it is the same arrangement:

- **Spring MVC and WebFlux, with the starter:** declare the source of the stack, the bean is the switch (there is no
  property). On WebFlux it is `org.springframework.web.cors.reactive.CorsConfigurationSource`, on Spring MVC
  `org.springframework.web.cors.CorsConfigurationSource`; Spring MVC's own `HandlerMappingIntrospector` is one too and
  does not count. The starter registers an `OrderedCorsWebFilter` at order `999`, just before `PipelineWebFilter`
  (`1000`), or a `CorsFilter` one place before CoSec's servlet filter (order `-10000`, beside Boot's hidden-method
  filter, which only acts on `POST`). It registers none when the application declares a `CorsFilter` or a
  `CorsWebFilter` of its own: that one is then the application's to order.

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

- **Gateway:** `globalcors`, which the gateway applies before its filters.

What the filter changes for the pipeline (`STA-5`):

- **A preflight** (`OPTIONS` with `Origin` and `Access-Control-Request-Method`) is answered by the filter from the
  source alone and is not decided: no policy, rate limit, blacklist, audit, decision event or metric sees it. An
  `OPTIONS` without `Access-Control-Request-Method` is no preflight and is decided as before.
- **A request that is not a preflight** is decided as before, and every response, a refusal included, carries the CORS
  headers. An origin the source does not allow is refused by the filter with a plain `403` before the pipeline: no
  problem body, no `CoSec-Request-Id`, no decision event.
- **`@CrossOrigin` and `addCorsMappings`** apply to the request that follows a preflight, not to the preflight: put every
  origin, method and header a browser may use in the bean.
- **Without the bean** nothing changes: the filter is not registered and the first table is the description.

The configuration behind the filter has to allow the request headers a client sends (`Authorization`, `Content-Type`,
`CoSec-Device-Id`, `CoSec-Space-Id`, `CoSec-Request-Id`) and expose the response headers it reads (`CoSec-Request-Id`,
`RateLimit-Limit`, `RateLimit-Remaining`, `RateLimit-Reset`, `Retry-After`): a browser shows a script only the
safelisted response headers and the exposed ones. A client's side of this is in
[Building a client](./clients.md#cors).

The scenarios decide the statement in the table's second row, and a document without it:

<<< @/examples/clients/scenarios/a-preflight-is-permitted-where-a-statement-says-so.json [scenarios/a-preflight-is-permitted-where-a-statement-says-so.json]

<<< @/examples/clients/scenarios-closed/a-preflight-is-denied-without-a-statement.json [scenarios-closed/a-preflight-is-denied-without-a-statement.json]

## Gateway

On Spring Cloud Gateway, `PipelineGatewayFilter` authorizes the request before any route filter runs. It differs
from the WebFlux filter in three ways:

- it runs on gateway routes only: a request no route matches, and the gateway's own actuator endpoints, are not
  authorized by CoSec, so a gateway that exposes an actuator endpoint other than `health` on its application port does
  not start ([Actuator on a gateway](#actuator-on-a-gateway));
- it loads no route map, so every request is `http:<METHOD>` (`http:GET` for `HEAD`) on `http:path:<path>`;
- it forwards the outcome's `CoSec-Request-Id` to the downstream service, replacing any value the client sent, so
  the backend's logs share the gateway's request id. On a Permit it also forwards the verified identity to a route
  that receives it ([Forwarding the identity](#forwarding-the-identity)), and it removes the client's credentials,
  whether in a header, the query or a cookie, unless `cosec.gateway.identity.forward-authorization=true`.

**The app of a route.** A route's metadata `cosec-app-id` names the app of its requests, ahead of
`cosec.authorization.scope.app-id`: on that route, a credential that declares another app, or none, is
rejected (`403` `scope-rejected`), and one of the route's app gets its role bindings and DENYs
([Apps](./authentication.md#apps)). When one gateway fronts several apps, give each route its app; why is in
[Trust boundaries](../guide/security-model.md#trust-boundaries). The value must be a string: a number, a boolean, a
list or a map is not read as its text, so write `cosec-app-id: "2024"` for an app named `2024`. A `cosec-app-id` that
is not a string, or cannot be an app id, fails every request of its route (`500`).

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

A service behind the gateway either trusts the identity the gateway forwards
([Services behind the gateway](#services-behind-the-gateway)), or runs its own pipeline and verifies the token again
([Behind a gateway](./authentication.md#behind-a-gateway)).

**Ready-to-run gateway.** `cosec-gateway-server` is a Spring Cloud Gateway application with CoSec, reading its
documents from Redis, published as a container image:

```bash
docker run -p 8080:8080 -e SPRING_DATA_REDIS_URL=redis://redis:6379 -e COSEC_JWT_SECRET=... ahoowang/cosec-gateway:<version>
```

The image is also published as `ghcr.io/ahoo-wang/cosec-gateway`. Publish its platform document first
([Quick start](../guide/quick-start.md#publish-the-platform-document)); until then every routed request is `503`.
Configure routes and CoSec through standard Spring configuration; the image reads `config/application.yaml`, whose
defaults, in the jar, are in
[`application.yaml`](https://github.com/Ahoo-Wang/CoSec/blob/main/platform/gateway-server/src/main/resources/application.yaml);
a mounted `config/application.yaml` is read in addition and wins key by key.
Kustomize manifests for Kubernetes are in [`k8s/`](https://github.com/Ahoo-Wang/CoSec/tree/main/k8s): a `dev` overlay
to try CoSec out and a `production` one to start from ([Kubernetes](../operations/deployment.md#kubernetes)). The
image serves the actuator on a management port (`8081`: `health` and `prometheus`), never on the gateway's, and its
probes `/livez` and `/readyz` on the gateway's own port.

### Actuator on an application {#actuator-on-an-application}

On an application, WebFlux or WebMvc, an actuator endpoint is a request like any other: where CoSec's filter stands,
nothing is let through without a policy, and until the first platform document is installed every request is `503`. What
the filter fronts depends on the server, and on WebFlux on what it runs (`STA-4`; the cells are asserted against real servers in `ManagementPortTest`, the forwarded-identity row in `ControlServerTest`):

| Server | The application port | A separate `management.server.port` |
|---|---|---|
| WebFlux, a pipeline that decides (`enforce` with `caller: credential`) | CoSec's: the probes are `503` before the first platform document, `401` for an anonymous caller after it | CoSec's too: Spring Boot's management server collects the application's `WebFilter`s and `RouterFunction`s, so the pipeline fronts it, and the application's own functional routes are served there behind it (an application controller is a `404`); CoSec's own routes, the control API and the login routes, are a `404` there (`CTL-69`). Never probe it over HTTP: give it a `tcpSocket` probe |
| WebFlux, a gate of the forwarded identity (`gateway` mode, or `caller: forwarded-identity`, as the control-plane image) | CoSec's gate, as on the management port | CoSec's gate too, collected as above: a request without `CoSec-Identity` passes as anonymous and the gate decides nothing, so the probes answer as Spring's own (liveness `200`; on a host that holds documents, as the control-plane image, readiness `503` until they are installed; a service in `gateway` mode holds none, so its readiness waits for none); a malformed, repeated, oversized or expired identity header, or a `crit` the host does not know, is still refused (`400`, `401`, `503`). Probes over HTTP work here; CoSec's own routes are a `404` there (`CTL-69`) |
| WebMvc | CoSec's, as on WebFlux | Outside CoSec: actuator's endpoints are Spring's own (liveness `200`; readiness `503` until the documents are installed, then `200`), and a controller, a functional route, the control API and the login routes are a `404` |
| Gateway ([its own section](#actuator-on-a-gateway)) | the gateway's routes only | Outside CoSec: actuator's endpoints are Spring's own and the gateway's routes are not served; neither is the control API |

With one port, or `management.server.port` equal to the application's, every row is the application port.

- **Readiness over HTTP needs one statement.** An anonymous probe is `401` once the platform document is installed, unless
  a statement permits its path. This one permits `GET` on the two probe paths for anyone, and nothing else of actuator:

  <<< @/examples/probes/documents/platform.json [probes policy and binding]

  Before the first document is published the probe still answers `503`, which is the right answer for "not ready". Spring
  Boot 4 serves the probes on every platform: `management.endpoint.health.probes.enabled` is `true` by default.
- **Liveness and startup must not depend on the platform document.** An HTTP liveness probe on the application port of an
  application answers `503` until the first document is published, so the kubelet restarts the pod before it can ever be
  ready. On WebMvc, point it at the management port, which is outside CoSec. On WebFlux the management port is under CoSec
  too, so use a `tcpSocket` probe on the application port.
- **A management port is not only the actuator.** On WebFlux, Spring Boot's management server also serves the
  application's own `RouterFunction`s, behind CoSec's pipeline (`STA-4`). That is Spring Boot's behaviour, not CoSec's to
  change: an application that must not answer a route there checks the port itself, and never by
  `ServerHttpRequest.localAddress`: forwarded headers rewrite it to what the caller sends (`X-Forwarded-Port` on Reactor
  Netty, on Kubernetes without any setting; `Forwarded: by=` under Spring's `ForwardedHeaderTransformer`). Read the
  server's own request, on Reactor Netty `HttpServerRequest.connectionHostAddress()`. CoSec's own routes answer on the
  application's port only (and the control API on its service port): on any other port of the host, the management port
  included, they are a `404` (`CTL-69`), since a host that believes the identity it is stated would otherwise serve the
  control API to whoever can reach that port. CoSec reads the port from the connection, so no header of the request
  changes it. A `WebFilter` that wraps the request must extend `ServerHttpRequestDecorator` or use `request.mutate()`:
  behind another request type CoSec cannot tell the port, answers its own routes with `404`, and logs one `WARN`.
- **What is served on a management port outside CoSec is protected by the network**, as on a gateway: expose there only
  what you would expose to whoever can reach that port.

### The gateway's own handlers {#the-gateways-own-handlers}

The gateway filter decides gateway routes. A controller or a functional route (`RouterFunction` bean) of the
application itself is mapped before any gateway route (Spring WebFlux's annotated-controller mapping has order `0` and
the router-function mapping `-1`; the gateway's route mapping `1`), so the request is answered with no CoSec decision:
no authentication, no policy, no rate limit. So is a request a `HandlerMapping` bean of the application's own maps (a
WebSocket endpoint's `SimpleUrlHandlerMapping`, say), before or after the gateway's routes: it is served by the gateway
application itself. Spring's, the gateway's and the actuator's own mappings are not the application's. So in enforce mode a gateway host that has such a handler of the
application's own does not start, and the message names each (`STA-13`,
[the message](../operations/troubleshooting.md#startup-fails-on-the-gateways-own-handlers)). Move those handlers to a
service behind the gateway, where a route decides them, or list the ones something else protects, by bean name, in
`cosec.gateway.unprotected-handlers`: a statement that CoSec does not decide them, which startup repeats in one INFO line.
A name with `*` is refused, since each handler served without a decision is named; a name that matches no handler is
ignored.

### Actuator on a gateway

The gateway filter authorizes the gateway's routes, so the gateway's own actuator endpoints are not under CoSec. Served
on the application port, they are open to whoever reaches the gateway; the `gateway` endpoint even changes routes, so
anyone could point a route of your users' requests, and their identity, at a host of their choosing. A gateway host
that decides with policies therefore does not start while an actuator endpoint other than `health` is exposed over
HTTP on its application port: `management.server.port` unset, or the same as `server.port` (`STA-2`;
[troubleshooting](../operations/troubleshooting.md#startup-fails-on-an-exposed-actuator-endpoint)).

- Serve actuator on its own port, behind a network policy, with `management.server.port`; there any endpoint may be
  exposed. Give the port a number: with a random one (`0`) Spring Cloud Gateway cannot tell the management port apart and
  serves its routes there too, authorized by CoSec as on the application port.
- Or expose only `health` (`management.endpoints.web.exposure.include`, Spring Boot's default).
- Or list in `cosec.gateway.unprotected-endpoints` the endpoints something else protects on the application port.
  It never accepts `gateway`.

### Filter order

`cosec-gateway` registers three filters with a fixed ordering contract:

| Filter | Kind | Order | Role |
|---|---|---|---|
| `IdentityStripFilter` | `GlobalFilter` | `Ordered.HIGHEST_PRECEDENCE` | Unconditionally removes any client-supplied `CoSec-Identity` before any other filter runs, whatever `cosec.pipeline.mode` or `cosec.enabled` say. |
| `PipelineGatewayFilter` | `GlobalFilter` | `Ordered.HIGHEST_PRECEDENCE + 10` | Authorizes the request strictly before Spring Cloud Gateway's `RouteToRequestUrlFilter` (`10000`) and `ReactiveLoadBalancerClientFilter` (`10150`), strips credentials (unless `forward-authorization=true`) and method-override headers, binds the verified `SecurityContext` ([Accessing the security context](#accessing-the-security-context)), and sets `CoSec-Request-Id` and `CoSec-Identity`. |
| `IdentityHeadersFilter` | `HttpHeadersFilter` (`REQUEST`) | Last hop (routing filter) | Runs after every global and route filter when Netty or WebSocket builds the outbound request, so the backend receives only the `CoSec-Identity` value forwarded by the pipeline, or none, and no other spelling of a header the gateway answers for (`CoSec_Identity`). |

Because `PipelineGatewayFilter` runs ahead of routing and load balancing, unauthenticated (`401`), forbidden (`403`), and
rate-limited (`429`) requests short-circuit immediately and never reach downstream `GatewayFilter`s or load balancers.

### Forwarding the identity

On a Permit for an authenticated principal, the gateway tells the downstream service of a route that receives it who
it verified, in the `CoSec-Identity` header. The service then needs no secret, keys, documents or Redis of its own.
This is on by default (`cosec.gateway.identity.enabled`).

**Which routes receive it.** A route whose metadata says `cosec-identity: true`, and, without that metadata, a route to
a registered service whose URI scheme is `lb` (`lb://`, `lb:http://`, `lb:https://`, or `lb:ws://`): whoever runs a
service registered for discovery is inside your trust boundary. Forwarding is decided from the matched route rather than
from a target URI rewritten later by a load balancer. Any other route receives no identity, a route added at run time
included, so its backend sees an anonymous request: an `http://` or `https://` route to one of your services needs
`cosec-identity: true`. `cosec-identity: false` keeps the identity from any route, `lb://` included, and any value but
`true` reads as `false`:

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

**A client cannot forge it.** Every gateway host removes any `CoSec-Identity` the client sends before any other
filter runs (`IdentityStripFilter`), and again at the last hop, after every route filter (`IdentityHeadersFilter`;
[Filter order](#filter-order)),
which sends only the value the pipeline forwarded for this route. Both run whatever `cosec.pipeline.mode` or `cosec.enabled` say,
so a route filter that adds the header cannot forward one either. A WebFlux or Spring MVC host that decides with
policies (`cosec.pipeline.mode=enforce`) removes it too, before your handler sees the request, so a service that
calls on to services behind a gateway cannot relay one a client wrote. A condition on `http.header.cosec-identity`
does not compile.

**No identity is forwarded** for an anonymous Permit, a refused request, a route that does not receive it, a principal
whose authenticator names no credential (CoSec's token and API key authenticators always name one), or with
`cosec.gateway.identity.enabled=false`.

**The route decides, not the final URL.** Whether a request receives the identity is read from its route: its
metadata, or its `lb://` URI. A route filter that rewrites the URL afterwards (Spring Cloud Gateway's
`RequestHeaderToRequestUri`, whose URL comes from a client header, `SetRequestUri`, or one of your own) sends the
identity, and the credentials when `forward-authorization` is on, wherever the URL now points. Do not combine such a
filter with a route that receives the identity.

**A second route is decided on its own** (`IDN-7`, `PIP-31`). Spring Cloud Gateway sends a request through a second route
for a circuit breaker's `fallbackUri: forward:/...` and for a route whose URI is `forward:`. That route is decided again
and never receives the identity of the first. By then the gateway has removed the caller's credentials, so the request
is anonymous there, and an `lb://` fallback gets no `CoSec-Identity` either. Two things change that: the first route
receives the identity and `forward-authorization` is on, or a filter of the first route sets a credential of its own,
whose owner the second route is then decided for.

Once a second route has taken the request over, the gateway no longer sends the request of the first one: a repeat would
go to the second route, even one CoSec refused. So:

- **`Retry` on a route whose URI is `forward:`** ends in a `500` when it repeats. Put it on the route that is forwarded to.
- **`Retry` before `CircuitBreaker`** does not reach the first backend again after a fallback: the breaker counts one more
  failure and falls back again, and that is decided anew. List `CircuitBreaker` before `Retry`. A `Retry` that is the first
  of the default filters comes before every breaker: move it to the routes.
- **Two cases are not covered:** `fn:` and `stream:` routes, which run no `HttpHeadersFilter`, and a filter that hands on a
  `ServerWebExchange` type of its own. Use `exchange.mutate()` or extend `ServerWebExchangeDecorator`.

**Other spellings of these headers do not go out** (`PIP-31`). A server that hands headers on as CGI variables (Rack on
Puma, uWSGI, some of PHP's and Python's) reads `CoSec_Identity` as `CoSec-Identity`. So the last hop removes
`CoSec-Identity`, `CoSec-Request-Id`, `CoSec-Space-Id`, `CoSec-Device-Id`, the API key header and the method-override
headers wherever another character stands in the place of a `-`, whoever wrote it: a route's
`AddRequestHeader=X_API_Key, ...` does not arrive, `X-API-Key` does. With `cosec.enabled=false` it does so for
`CoSec-Identity` only. CoSec leaves every other header alone,
`X-Forwarded-For` and your own among them: a backend that folds names must not trust those either. An
`HttpHeadersFilter` without an order, from another library's auto-configuration, may run after this one and has the last
word.

**A cached response stays with its caller** (`IDN-8`). Spring Cloud Gateway's `LocalResponseCache` tells callers apart by
the `Authorization` header and the cookies, which CoSec has removed by then. So CoSec adds the caller it decided on to the
cache's key: tenant, principal, credential, app, space and roles, on every route, whether or not it receives the identity,
and on a second route the first one's caller as well. Anonymous callers share a response. A principal whose authenticator
names no credential shares none. CoSec still decides every request before the cache answers it, but the answer then has the
headers of the cached response, the `CoSec-Request-Id` and `RateLimit-*` of the request it was made for among them. If you
build a `ResponseCacheManagerFactory` yourself, give it the `CacheKeyGenerator` bean, not a new one.

**Method overrides in parameters reach the backend.** The gateway decides the request line's method and removes the
method-override headers (`PIP-31`), but a `_method` query or form parameter goes through: `POST /orders/1?_method=DELETE`
is decided as `http:POST`, and a backend that runs Spring's hidden-method filter serves it as `DELETE`. A CoSec service
behind the gateway refuses that filter at startup (`STA-6`); turn it off in any other backend
(`spring.mvc.hiddenmethod.filter.enabled=false`, the default).

**What it carries.** The value is base64url (no padding) of compact JSON, format version 1; the JSON Schema is
[`schema/cosec-identity.schema.json`](https://cosec.ahoo.me/schema/8.0/cosec-identity.schema.json).

| Member | Content |
|---|---|
| `v` | `1`. |
| `tenant`, `sub` | The tenant and principal the gateway verified. |
| `scope` | `{app, space}`, as the gateway resolved them. |
| `roles` | The principal's roles in that space, by their bare names: those the decision used. The scope's roles, not every role of the token (the token's `roles` claim lists the roles of every space as `role@space`). |
| `memberships` | `{spaces, attachments}` (`IDN-39`): what else the principal is a member of. `spaces` holds its roles in every other space, by space id (the default space's key is empty), never the scope's own space; `attachments` the ids of the policies it attaches, in the order its memberships name them. Written by the gateway always, `{"spaces":{},"attachments":[]}` when there is nothing more: its presence says the memberships are whole. `HttpControlService`'s relay of a request's caller writes it only when the identity it relays stated it (`IDN-42`): a hop never states what it did not receive. A host that decides with policies on the identity (`cosec.pipeline.caller=forwarded-identity`: a control host, a service port) refuses a header without it, and decides with all of it, so a DENY attached to the principal, or one that reads a role it holds in another space (`subject.roles`), applies there as at the gateway. |
| `auth` | `{method, kind, jti, exp, iat, capped, session}`: how the principal authenticated (`jwt` and `api-key` are CoSec's own; any other non-empty name is read as it is, so a gateway with another authenticator works, and decides nothing), whose credential it is (`kind`: `person`, or a workload's for any other value or none, which never approves, is never the trust root and has no break-glass, `IDN-44`; CoSec's writers always write it, and a header that declares an `api-key` or `service` credential a person's is refused with `400`), the token's `jti` or the key's id, the credential's expiry, and when it was issued (`iat`, absent when the credential does not say, never after `exp`); `session` only for CoSec's own token (`jwt`): its `sid`, `auth_time` (when the user signed in) and `generation`, so that a service behind the gateway knows the login time and a [tenant switch](./authentication.md#switching-tenant-and-app) there can issue from it; `capped: true` only for a credential with a role cap, which then gets no grant from principal bindings or attachments behind the gateway either (their DENYs still apply). Only `jwt` of a person, which a gateway forwards for CoSec's own token alone, gets break-glass. Never the credential itself. |
| `iat` | When the gateway made the header, in epoch seconds. |
| `rid` | The gateway's request id. |
| `claims` | Only the principal attributes named in `cosec.gateway.identity.claims` (the token's `attributes` claim; an API key gives only `apiKeyId`): strings, booleans and numbers. A `Byte`, `Short`, `Int`, `Long`, or `BigInteger` within a `Long` travels as an integer; a finite `Float` or `Double`, or a `BigDecimal` a `Double` holds exactly, as a number. |
| `crit` | The paths of the members a reader must understand (`IDN-41`), such as `"auth.kind"`. A reader ignores every member it does not know, at any level, unless this list names it; one it names and does not know is refused with `503` `unavailable`, since a later version wrote it. Absent from every 8.0 writer: every 8.0 member is one every 8.x reader knows. |

It never carries the token, the API key, cookies or other request headers, the content of a policy (only the ids of
those the principal attaches), the matched statement, external attribute values or the client IP.

**It fails closed.** The request is `500` `internal-error`, logged, and nothing is truncated, when the identity is
larger than `cosec.gateway.identity.max-size` (6 KB), when a named claim is not a string, boolean or such a number (a
number the header cannot hold exactly, `NaN` or an infinity included) or is longer than 1024 characters, or when the credential never expires (such as an [API key](./authentication.md#api-keys)
without `expires-at`): a service could not bound such an identity.

**Credentials.** The gateway forwards none of the client's credentials, no header, query parameter or cookie: from
every request it forwards it removes the `Authorization` header, the API key header (`cosec.pipeline.api-key-header`,
under whatever name that gives it), the `authorization` query parameter, and, whether or not the gateway itself reads
it (`cosec.pipeline.allow-cookie-token`), the `authorization` cookie from each `Cookie` header, its name matched
ignoring case (a header left with no cookie is not sent), and from the cookies a
later filter or a `forward:` route's handler reads. A compromised service so never sees a token or a key it could
replay at the gateway. Other cookies go downstream as they came, each pair byte for byte; the token's pair goes with
one `;`, so no empty pair is left, and a header left with only empty pairs is not sent. Only the whitespace at the
head of the result goes, since a field value cannot start with it. A header whose leading `$Version` pair hides the
token behind a `,`, or in which a kept `$Version` pair would come to the head, goes whole, with the cookies read from
it, since its other pairs would read differently. Set
`cosec.gateway.identity.forward-authorization=true` only when the services behind it verify the token again or call
other APIs on the user's behalf: the credentials then go to the routes that would receive the identity (an `lb://`,
`lb:http://`, `lb:https://`, or `lb:ws://` route, or one marked `cosec-identity: true`), whether or not
`cosec.gateway.identity.enabled` forwards it, and to no
other, and only when the pipeline accepted them: a rejected token (expired, revoked, invalid) stays at the gateway even
when a public route lets the request through as anonymous, so a service that verifies it again never sees one the
gateway refused.

### Services behind the gateway

A service behind the gateway sets `cosec.pipeline.mode=gateway` (the default is `enforce`). It needs only its web
adapter (`cosec-webflux` or `cosec-webmvc`). JWT is off in this mode; a service that also issues tokens sets
`cosec.jwt.enabled=true`:

```yaml
cosec:
  pipeline:
    mode: gateway
    identity:
      only-gateway-can-reach: true   # your statement that it is so; the service does not start without it
```

In this mode the adapter reads the forwarded identity through `IdentityGate`, and the starter wires no authenticator,
snapshot, route map, rate limits, control plane, `AuthorizationChecker` or Redis. A `cosec-cocache` that stays on the
classpath is not used, so it needs no Redis template and no CoCache starter; with `cosec.jwt.enabled=true` it is used
for the revocations of the tokens the service issues, and startup then requires both
([Modules](../guide/introduction.md#modules)). The service decides nothing with policies: the gateway decided. It believes any `CoSec-Identity` it receives, so **only the gateway may be able to
reach it**: the statement above, how to enforce it, and the startup checks (no hidden-method filter either: the gateway
decided the request line's method and removes the method-override headers from what it forwards) are in
[Services behind the gateway](../operations/deployment.md#services-behind-the-gateway) of the deployment guide.

| Request | Answer |
|---|---|
| No `CoSec-Identity` | Proceeds as the anonymous principal `(0)`; your code decides what it may see. |
| A valid identity | Proceeds as that principal, in that scope. |
| Not readable (not base64url, not the format, a duplicate member, a malformed `crit`, a repeated role, `iat` or `exp` past year 9999), sent more than once, larger than `cosec.pipeline.identity.max-size` (8 KB), or a scope that does not resolve here (such as an app other than `cosec.authorization.scope.app-id`) | `400` `invalid-request` |
| On a host that decides with policies on the identity (`cosec.pipeline.caller=forwarded-identity`), no `memberships` (`IDN-39`): an older gateway's header, one an application wrote without them, or a relayed caller whose own header had none (`IDN-42`). The control plane's in-process facade refuses such a caller alike | `400` `invalid-request` |
| An unknown version, an `iat` in the future, or no `auth.exp` | `401` `token-invalid` |
| A member `crit` names that this service does not know (`IDN-41`): a gateway of a later version wrote it. Counted as `cosec.identity.refused{problem=unavailable}`, and logged naming the member; upgrade the service | `503` `unavailable` |
| `auth.exp` passed, or `iat` older than `cosec.pipeline.identity.max-age` (60 seconds) | `401` `token-expired` |

The time checks allow `cosec.authentication.revocation.skew` (5 seconds) for the gateway's clock. The maximum age
limits replaying a captured header inside the network: revocation is checked at the gateway only. The response
carries the gateway's `CoSec-Request-Id`.

**The web server's request-header limit.** A header larger than the server's request-header limit is refused by the
server before CoSec reads it: `431` on Reactor Netty and Jetty, `400` without CoSec's problem body on Tomcat. On a host
that reads the identity, the starter derives that limit when you do not set `server.max-http-request-header-size`:
`cosec.pipeline.identity.max-size` and 8 KB for the other headers, 16 KB at the defaults (`IDN-43`). The value in effect
is `ServerProperties.maxHttpRequestHeaderSize`, which the startup line reports; the environment does not hold it, so
`environment.getProperty("server.max-http-request-header-size")` is null and a fallback to Spring Boot's 8 KB is wrong.
Read the bound `ServerProperties` instead ([why it is not a property](../operations/configuration.md#computed-not-configured)).

The [security context](#accessing-the-security-context) of a request that proceeds holds:

| Member | Content |
|---|---|
| `principal.id`, `tenantId` | `sub` and `tenant`; `(0)` for both without an identity. |
| `scope.roles` | `roles`. |
| `principal.attributes` | `claims`. |
| `scope.appId`, `scope.spaceId` | `scope.app` and `scope.space`. |
| `forwardedIdentity.gatewayRequestId`, `forwardedIdentity.credentialId` | The gateway's request id and the credential's id (`auth.jti`). |
| `requestId` | This service's request id: the gateway's, which it sends as `CoSec-Request-Id`. |
| `deviceId` | The request's `CoSec-Device-Id`, read under the same rule as in front of the gateway (one value, else `400`). |

The session and the issue time of CoSec's token (`auth.session`, `auth.iat`) are the principal's here, as at the
gateway: a tenant switch issues from that session, only while it is live (`IDN-22`). An identity without them, an API
key's or one from a gateway of an earlier version, reads as before and cannot be switched from. A service reads the
identity strictly, so one older than its gateway refuses these members (`400`): upgrade the services behind a gateway
before the gateway.

The forwarded identity is the credential here, and its app is what it declares: on a service with an app, an identity
that names another app, or none, is refused (`400` `invalid-request`).

**Testing such a service** without a gateway in front, or calling it from a local client during development, needs
the header a gateway would send. `IdentityHeader` in `cosec-testkit` (stable: no opt-in) writes it with CoSec's own encoder,
and reads it back as a service does before returning it. Malformed input throws and names the member at fault:

```kotlin
// What a gateway forwards for CoSec's own token: jti, auth.iat, iat, rid and a session filled in by CoSec.
val header = IdentityHeader.forSubject("alice", tenant = "acme", app = "order", roles = setOf("clerk"))
webTestClient.get().uri("/orders/1").header(IdentityHeader.NAME, header).exchange()
```

- `IdentityHeader.of(identity)` writes any `Identity` (`cosec-spi`): an API key's, a capped one, with claims.
- `IdentityHeader.withToken(token, verifier, revocations, claims)` writes what a gateway forwards for a real token,
  through CoSec's own authenticator and identity issuer. The session `forSubject` writes is made up (random ids,
  generation 1). When the service issues from the session, as a tenant switch does, use `withToken` with a token CoSec
  issued.
- **A header is good for a minute.** The service refuses an identity issued longer ago than
  `cosec.pipeline.identity.max-age` (60 seconds, plus the 5-second skew), whatever the credential's validity
  (`validFor`). Make a header per request; one header built once for a whole test class starts failing with `401`
  `token-expired`.

It is a test and development tool, not a gateway: a service in `gateway` mode believes whoever sends the header. Keep
`cosec-testkit` off production classpaths, and let only the gateway reach the service.

## Control-plane routes

With `cosec-control` (and `cosec-cocache`), the starter serves the control plane's HTTP API under
`{cosec.control.http.base-path}/v1` (default `/cosec/control/v1`) as functional routes on a WebFlux or WebMvc host.
What the API does is in [Testing policies](../policies/testing.md) and
[Explaining a decision](./checks.md#explaining-a-decision); how its requests are handled:

- **The pipeline first.** A control request is an ordinary request to the host: your documents must permit it
  (for example `http:POST` on `http:path:/cosec/control/v1/**` for authenticated callers), or it is refused like any
  other. Until a platform document is published, every request, control routes included, is `503`, so the first
  platform document comes from `cosec-migrate publish`
  ([Quick start](../guide/quick-start.md#publish-the-platform-document)).
- **Then the control plane's own check.** Every call is authorized again as the request's principal, in the app
  `cosec.control.app-id` (default `cosec-control`) and its default space, on documents confirmed current. An
  anonymous request is `401`, on both stacks before any of its body is read. Tenant isolation comes first and is not a policy: a tenant's principal acts only on
  its own tenant's document.
- **Body size.** On WebMvc at most the document cap and 2 MB (10 MB) is read; a larger body is
  `400` `invalid-request`, unread. On WebFlux the body is bounded by Spring's `spring.codec.max-in-memory-size`
  (256 KB by default): raise it on control-plane hosts that receive large documents.
- **Gateway hosts.** The gateway's global filter runs on gateway routes only, so the starter adds a
  `PipelineWebFilter` limited to the base path. The control routes are authorized as on a WebFlux host; the
  gateway's routes keep the gateway filter.

The control API answers problems in the same format, with the types above plus its own: `not-found` (`404`),
`conflict` (`409`), `gone` (`410`), `precondition-failed` (`412`), `unprocessable` (`422`) and
`precondition-required` (`428`). A `400`, `409`, `410`, `412`, `422` or `428` explains the caller's own request in a
`detail` member; a `401`, `403`, `404`, `500` or `503` carries no detail, so a refusal never tells whether a
document, a change or a DENY exists. A `400`'s `detail` is one of the control plane's own checks, or names the field
that does not parse, never an exception's message; a stored document or record that does not decode is a `500`.

**Next:** issue, refresh and revoke the tokens the adapter reads, in [Authentication](./authentication.md).
