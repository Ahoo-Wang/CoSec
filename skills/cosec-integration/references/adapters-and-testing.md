# Route Maps, Adapters, Checks in Code, Testing and Optional Features

## Route maps

On WebFlux and WebMvc hosts, a route map named by `cosec.authorization.routes.location` gives requests their
`service:verb` action and typed resource:

```json
{ "service": "order",
  "routes": [
    { "method": "GET",  "path": "/orders/{orderId}",        "action": "order:read",   "resource": "order/{orderId}" },
    { "method": "POST", "path": "/orders/{orderId}/cancel", "action": "order:cancel", "resource": "order/{orderId}" } ] }
```

It loads all or nothing: overlapping routes for one method, a malformed route, a map with no routes, or a resource
variable the path does not capture fails startup. Requests no route matches stay `http:<METHOD>` on `http:path:<path>`.
With `cosec-openapi` and springdoc, `GET /actuator/cosecServiceGenerator/routes` generates the route map and `/app` the
app document (short-form permissions: catalog entries with `action`).

A request is mapped or not, never both: `http:*` statements, DENYs and rate limit rules never cover a mapped request,
and `service:verb` ones never cover an unmapped one. Tell the policy author which namespace each endpoint is in. A
service that needs no business names (a small service, or a gateway which loads no route map) leaves the property unset
and writes `http` statements ("simple mode", https://cosec.ahoo.me/scenarios/simple-mode). More:
https://cosec.ahoo.me/scenarios/route-maps.

## Adapters and reading `SecurityContext`

The starter registers one filter: `PipelineServletFilter` (MVC), `PipelineWebFilter` (WebFlux) or
`PipelineGatewayFilter` (Gateway). Adapters only translate; status codes and problem+json bodies are decided once, in
the pipeline: 401/403 deny, 429 rate limited, 503 undecidable, 400 ambiguous request.

Read the bound `SecurityContext` with `requireSecurityContext()` (throws) or `securityContextOrNull()`:

- On a `ServerWebExchange`, a Reactor `ContextView`, or an `HttpServletRequest` (extension functions in
  `ServerWebExchanges`, `ReactiveSecurityContexts`, `ServletRequests`), or
  `CoSecSecurityContextHolder.requireSecurityContext()` on the request thread of blocking code.
- In a Spring Cloud LoadBalancer extension (`ReactorServiceInstanceLoadBalancer`, 8.1+): read from
  `RequestData.attributes` via `ServerWebExchanges.securityContextOrNull(requestData.attributes)` (or
  `requestData.attributes.securityContextOrNull()` in Kotlin) instead of a raw map cast. It performs zero header
  decoding and enforces the same `PIP-27` trust check as reading from the exchange.

Web details: https://cosec.ahoo.me/integration/web#accessing-the-security-context.

## Checks in code (`AuthorizationChecker`)

To decide in code **for the request in progress** (UI buttons, object-level checks), inject `AuthorizationChecker` and
pass the `SecurityContext` of that request:

```kotlin
checker.check(securityContext, "order:ship", "order/42")         // suspend
checker.checkMono(securityContext, "order:ship", "order/42")     // cosec-webflux
checker.checkBlocking(securityContext, "order:ship", "order/42") // cosec-webmvc
```

- The resource is `type/id`, or a path (`/orders/42`) for an `http:` action. It uses the principal and scope of the
  permitted request, runs no rate limits and notifies no listener, and returns `false` on any deny, error or outage.
  Keep enforcing on the real request.
- Never use a check for a message consumer, a scheduler, or any work after the request, and never store a
  `SecurityContext`: a check decides with the principal and memberships frozen when the request was permitted, checking
  no age, revocation or role change.
- Once the adapter ends the request every check of its context returns `false` (`PIP-26`). A custom transport ends its
  request by closing the `Outcome` of `Pipeline.evaluate` (`use { }`, or `close()` when a streamed response completes);
  in tests, `PipelineFixture.end(context)` and `PermittedRequest.end(context)`.
- Authorize where the request arrives and carry the decision, not the context, with the work. Run a custom transport
  through `Pipeline.evaluate` (`Outcome.security?.securityContext`) rather than verifying tokens by hand; when you must
  verify a token yourself, call `TokenVerifier.verify` and then `TokenRevocation.check`, which `verify` alone does not
  replace. CoSec decides no work the system starts itself.
- A check applies no route map: `http:POST` on a path decides as `http:POST` even where a route maps it, so check a
  mapped route by its action and typed resource.
- To record what permitted an action, `checker.decide(...)` (suspend) returns the `Decision` (`Decision.Permit.by` names
  the statement and `via` the binding and document). Keep a `Decision` in the process; never put it into a response.
  See https://cosec.ahoo.me/integration/checks.

## Testing handlers with `cosec-testkit`

- Run a handler behind `CoSecTestBindings.filter(fixture.pipeline)` (`cosec-testkit`, `me.ahoo.cosec.testkit.webflux` or
  `.webmvc`) with `fixture.authorization(principal)`.
- A unit test binds `PermittedRequest.forSubject(...)` (enforce mode) or `withIdentity(IdentityHeader.forSubject(...))`
  (behind a gateway) with `CoSecTestBindings.withSecurityContext` / `bind`, which refuse a hand-made context (`PIP-29`).
- A WebFlux/WebMvc slice needs the filter bean, not CoSec's auto-configurations.

## Optional features

- **Audit:** logged under `me.ahoo.cosec.audit` (denies WARN, allows DEBUG) unless `cosec.audit.enabled=false`;
  `cosec-kafka` adds a Kafka listener (`cosec.audit.kafka.*`). Existing `AuditEventSink` beans are picked up as
  `BEST_EFFORT` listeners. Queued events drain on shutdown for up to a sixth of
  `spring.lifecycle.timeout-per-shutdown-phase` (5s at default). Metrics and tracing listeners come with their features.
  https://cosec.ahoo.me/operations/observability.
- **Rate limits:** rules in documents; Redis when a `ReactiveStringRedisTemplate` is present, otherwise per JVM.
- **Shadow windows:** with `cosec-cocache`, replays a sample (`cosec.authorization.shadow.sample-rate`, default 0.1) on
  staged candidates and reports differences to the control plane.
- **Blacklist:** declare a `BlacklistSource` bean and the starter registers the blacklist provider; without one, startup
  logs an INFO line and nothing is blocked.
- **Extension beans:** use `$cosec-extending`. Register the same `AttributeProvider`s on every instance and on the
  control-plane host.
- **Policy tests:** `cosec-testkit` (test scope) runs scenarios against your documents; use `$cosec-policy-author`.

## Worked scenarios

Worked examples with documents and settings that run:
https://cosec.ahoo.me/scenarios/simple-mode (one tenant, no apps), `/scenarios/app` (an app without spaces),
`/scenarios/spaces` (per-app and shared spaces), `/scenarios/service-account` (an API key limited to one space),
`/scenarios/tenant-owner` (an owner by attachment), `/scenarios/gateway` (which action names the gateway and service
use), `/scenarios/resource-server` (a service that verifies another service's tokens and decides in its own code).
Tokens are issued for one app (`TokenSubject.app`): the service's `cosec.authorization.scope.app-id` must match the
token's. The model: https://cosec.ahoo.me/guide/model.
