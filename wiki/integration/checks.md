---
title: "Checks in Code"
description: "Ask CoSec for a decision from your own code, enforce object-level rules, and explain why a decision came out as it did."
---

# Checks in Code

For developers whose authorization logic needs more than route enforcement: showing or hiding UI actions, enforcing
object-level rules on loaded records, explaining why a decision came out as it did, or mutating policies from
application code.

## When to check in code

The [web adapter](./web.md) already authorizes every request before your handler runs. Check in code only when you need
an answer the adapter cannot produce:

- **What may the caller do next?** A UI needs to know which buttons to enable without firing speculative requests.
- **Does this loaded object satisfy the rule?** The decision depends on data fetched inside the handler, such as an
  order's owner or status ([Object-level rules](#object-level-rules)).

Never repeat the current request's own route check inside the handler: the adapter already enforced, audited, and
rate-limited it. A programmatic check is valid **only for the request in progress**, using that request's
`SecurityContext`; for background work, see [Work that is not the request](#work-that-is-not-the-request).

## Checking a permission

The starter registers an `AuthorizationChecker` bean (`me.ahoo.cosec.runtime`). Pass the current request's
`SecurityContext` ([Accessing the security context](./web.md#accessing-the-security-context); in tests, see
[Testing your application](../policies/testing.md#testing-your-application)):

```kotlin
suspend fun check(security: SecurityContext, action: String, resource: String): Boolean
```

- `action`: `service:verb` (e.g., `order:cancel`) or `http:<METHOD>` for unmapped routes. Checks do not consult route
  maps ([A check and a mapped route](#a-check-and-a-mapped-route)). Any string without `:` returns `false`.
- `resource`: typed `type/id` (`order/42`) or an `http` path starting with `/` (`/orders/42`). Path normalization and
  length limits apply identically to HTTP requests ([The request path](./web.md#the-request-path)); invalid paths return
  `false`.

Services in `cosec.pipeline.mode=gateway` hold no policies and have no `AuthorizationChecker` bean
([Services behind the gateway](./web.md#services-behind-the-gateway)); rely on the gateway or run in `enforce` mode.

Adapter modules provide non-suspending helpers:

| Module | Function | Use when |
|---|---|---|
| `cosec-webflux` | `AuthorizationChecker.checkMono(security, action, resource)`: `Mono<Boolean>` | WebFlux and gateway code; starts on the caller thread and resumes off client I/O threads. |
| `cosec-webmvc` | `AuthorizationChecker.checkBlocking(security, action, resource)`: `Boolean` | Servlet request threads (throws on non-blocking threads like Netty event loops). |

```kotlin
// WebFlux, returning a Mono
import me.ahoo.cosec.runtime.AuthorizationChecker
import me.ahoo.cosec.webflux.ServerWebExchanges.requireSecurityContext
import me.ahoo.cosec.webflux.checkMono

@RestController
class OrderActionsController(private val checker: AuthorizationChecker) {
    @GetMapping("/orders/{id}/actions")
    fun actions(@PathVariable id: String, exchange: ServerWebExchange): Mono<Map<String, Boolean>> {
        val security = exchange.requireSecurityContext()
        return Mono.zip(
            checker.checkMono(security, "order:cancel", "order/$id"),
            checker.checkMono(security, "order:delete", "order/$id"),
        ).map { mapOf("cancel" to it.t1, "delete" to it.t2) }
    }
}
```

```kotlin
// WebFlux, a suspend handler: the exchange parameter gives the context, and check suspends
import me.ahoo.cosec.runtime.AuthorizationChecker
import me.ahoo.cosec.webflux.ServerWebExchanges.requireSecurityContext

@RestController
class OrderActionsController(private val checker: AuthorizationChecker) {
    @GetMapping("/orders/{id}/actions")
    suspend fun actions(@PathVariable id: String, exchange: ServerWebExchange): Map<String, Boolean> {
        val security = exchange.requireSecurityContext()
        return mapOf(
            "cancel" to checker.check(security, "order:cancel", "order/$id"),
            "delete" to checker.check(security, "order:delete", "order/$id"),
        )
    }
}
```

```kotlin
// Spring MVC: the SecurityContext parameter, and checkBlocking on the request thread
import me.ahoo.cosec.api.context.SecurityContext
import me.ahoo.cosec.runtime.AuthorizationChecker
import me.ahoo.cosec.webmvc.checkBlocking

@RestController
class OrderActionsController(private val checker: AuthorizationChecker) {
    @GetMapping("/orders/{id}/actions")
    fun actions(@PathVariable id: String, security: SecurityContext): Map<String, Boolean> = mapOf(
        "cancel" to checker.checkBlocking(security, "order:cancel", "order/$id"),
        "delete" to checker.checkBlocking(security, "order:delete", "order/$id"),
    )
}
```

The endpoint itself is an ordinary route that your policies must permit.

### The decision behind a check

`decide` returns the underlying `Decision` (`me.ahoo.cosec.model.decision`); `check` is simply
`decide(...) is Decision.Permit`:

```kotlin
suspend fun decide(security: SecurityContext, action: String, resource: String): Decision
```

| Decision | Meaning | `check` |
|---|---|---|
| `Permit(by)` | An `ALLOW` matched with no matching `DENY`. `by` names `policy`, `index`, `name`, and `via` (`BindingRef.Bound(id, document)` in `PLATFORM`/`APP`/`TENANT`, or `BindingRef.Attached(policy)`). | `true` |
| `Deny(by)` | Matched `DENY` statement, platform boundary (`StatementRef.Boundary`), or default deny (`null`). Also `Deny(null)` for foreign/ended contexts, actions without `:`, or invalid paths/resources. | `false` |
| `Indeterminate(cause)` | No decision could be made: unreadable document (`SourceUnavailable`), failing `DENY`, check failure (`CheckFailed(error)`, logged as a warning), or break-glass-only `Permit`. | `false` |

Use `decide` for in-process logging (e.g., which binding allowed an action). Never expose a `Decision` or its cause in
an HTTP response ([Responses and status codes](./web.md#responses-and-status-codes)); for the same reason, adapters add
no `Mono` or blocking overload of `decide`. Rate-limit obligations on a `Permit` do not run.

### How a check relates to the request pipeline

A check uses the same engine, documents, and [evaluation order](../guide/security-model.md#evaluation-order) as a
request, reusing the request's resolved principal, memberships, scope, and environment (client IP, device):

| Aspect | Request through adapter | `AuthorizationChecker` |
|---|---|---|
| Action and resource | Resolved via route map | Passed directly, validated like a request (normalized `http` path, `http:HEAD` as `http:GET`; lowercase `http` verbs or invalid paths deny) |
| Snapshot documents | Read for the request | Read fresh for the check |
| External attributes | Stage A per request; stage B per plan | Fetched fresh for the check's action and resource (stage-A providers called without scope) |
| Decision listeners (audit, metrics, traces) | Yes | None |
| Rate limits | Spends permits (`429` when exhausted) | Never spends or limits |
| Break-glass-only `Permit` | Proceeds after `REQUIRED` audit | `false` (checks write no audit) |
| Deny, Indeterminate, error | HTTP status | `false` (errors logged as warning) |
| Result | HTTP outcome | `Boolean` (`true` only on `Permit`) or `Decision` |

Checks fail closed: any `SecurityContext` not built by CoSec's pipeline returns `false`. Checks do not re-authenticate,
re-check token expiry/revocation, or reload memberships while the request is live; once the request completes, every
check on its context returns `false`. Never store a `SecurityContext`—authorize on arrival and pass the decision with
the work.

### A check and a mapped route

`AuthorizationChecker` applies no route map: `check(security, "http:POST", "/orders/42/cancel")` evaluates `http:POST`
on `http:path:/orders/42/cancel`, even when a route map maps that endpoint to `order:cancel` on `order/42`
([Route maps](./web.md#route-maps)). Because `http:` and `service:verb` namespaces never overlap, always check mapped
routes using their mapped business action and typed resource (`order:cancel` on `order/42`).

## Work that is not the request

Message consumers, schedulers, retries, and spawned jobs have no active HTTP request:

- **Authorize on arrival, carry the decision:** check what downstream work will do while the request is in flight,
  enqueue only if permitted, and store the principal/tenant id as plain message fields—never pass `SecurityContext`.
  The consumer trusts its message bus's integrity.
- **Run `Pipeline.evaluate` on non-HTTP entry points:** for internal ports, WebSocket handshakes, or token-bearing
  messages, use `Pipeline.evaluate` ([Pipeline outside the adapters](../architecture/extending.md#pipeline-outside-the-adapters))
  rather than ad-hoc verification. If manual verification is unavoidable, call both verification and revocation checks
  ([Verifying a token outside the pipeline](./authentication.md#verifying-a-token-outside-the-pipeline)).
- **System-initiated work** (schedulers, timers, unauthenticated internal jobs) has no request principal for CoSec to
  decide on, and a check without a pipeline context returns `false`. Authorize such work explicitly in your code rather
  than defaulting to allow. (For policy mutations from background services, use `ControlCaller.service` below.)

**Request lifetime of a check.** Each check is bound to its request and ends when the adapter finishes it:

- **In flight:** checks keep working for the entire duration of the request—including streaming/SSE bodies, async
  servlet dispatches, and awaited coroutines—even if the request's token expires mid-flight.
- **After completion:** every check returns `false` (`decide` returns `Deny(null)`). WebFlux and Gateway end the
  context before completing the response/cancellation signal; Spring MVC ends it when the `REQUEST` dispatch returns (or
  when `DeferredResult` / `StreamingResponseBody` / `suspend` completes, fails, or times out; `ASYNC` dispatch stays
  live, while `ERROR` dispatch after request end sees all checks return `false`).
- **Custom transports (`Pipeline.evaluate`):** close the returned `Outcome` (`AutoCloseable`) when the response
  completes (`evaluate(facts).use { ... }` for synchronous responses, or `outcome.close()` in the completion callback
  for streams/WebSockets).
- **Tests:** `cosec-testkit` contexts remain active until `PipelineFixture.end(context)`,
  `PermittedRequest.end(context)`, or closing `Outcome`.

## Object-level rules

When authorization depends on a loaded record (owner, tenant, status), split enforcement into two steps:

1. **Adapter:** authorizes the route on request-level facts (e.g., `order:cancel` on `order/42`).
2. **Handler:** loads the record and checks a synthetic typed resource encoding the needed facts as path segments.

Here `order-of/<owner>/<status>/<orderId>` encodes owner and status so statements bound to `*` capture `{owner}` and
`{status}` into `resource.var.owner` and `resource.var.status`:

<<< @/examples/checks/documents/platform.json [documents/platform.json]

```kotlin
// Spring MVC; orderRepository and Order are yours. In WebFlux, use checkMono, or a suspend handler and check.
import me.ahoo.cosec.api.context.SecurityContext
import me.ahoo.cosec.webmvc.checkBlocking
import org.springframework.http.HttpStatus
import org.springframework.web.server.ResponseStatusException

@PostMapping("/orders/{id}/cancel")
fun cancel(@PathVariable id: String, security: SecurityContext) {
    val order = orderRepository.findById(id)
    val allowed = checker.checkBlocking(security, "order:cancel", "order-of/${order.ownerId}/${order.status}/$id")
    if (!allowed) throw ResponseStatusException(HttpStatus.FORBIDDEN)
    // ... cancel the order
}
```

Verified by [`wiki/examples/checks`](https://github.com/Ahoo-Wang/CoSec/tree/main/wiki/examples/checks/scenarios) on every
build ([Testing decisions](../policies/testing.md#testing-decisions)):

| Check | Caller | Decision |
|---|---|---|
| `order:cancel` on `order-of/alice/pending/42` | `alice` | Permit |
| `order:cancel` on `order-of/alice/pending/42` | `bob` | Deny: `not-the-owner` |
| `order:cancel` on `order-of/alice/shipped/42` | `alice` | Deny: `already-shipped` |

Because `order-of/...` never collides with route resources, these `DENY`s affect only the check; the check also requires
an `ALLOW` covering `order-of/...` (`cancel-an-order`). Segment captures split on `/` without decoding, so never embed
values that may contain `/` ([Policy language](../policies/language.md)). Handlers that skip the check are unprotected.

## Explaining a decision

With `cosec-control` and `cosec-cocache`, `POST <base-path>/explain` (default `/cosec/control/v1/explain`;
[Control-plane routes](./web.md#control-plane-routes)) runs the real scope resolver, compiler, and engine at full trace
against published documents (current heads or specified revisions) without spending rate limits or mutating state:

```bash
curl -X POST localhost:8080/cosec/control/v1/explain \
  -H "Authorization: Bearer $ADMIN_TOKEN" -H 'Content-Type: application/json' -d '{
  "request": {
    "tenant": "acme",
    "principal": "alice",
    "roles": ["clerk", "lead@team-a"],
    "policies": ["orders-readonly"],
    "app": "order",
    "space": "team-a",
    "action": "order:cancel",
    "resource": "order/42"
  }
}'
```

**Input (`request`; nothing is read from a credential):**

| Field | Meaning |
|---|---|
| `tenant` | Required. Principal's tenant. |
| `principal` | Principal id; omit for anonymous. |
| `roles`, `policies` | Membership claims (`role`, `role@space`; [Roles and spaces](./authentication.md#roles-and-spaces)). |
| `app`, `space` | Simulated app (on a host of that app) and `CoSec-Space-Id`. |
| `action` | Required. `service:verb`. |
| `resource` | Required. `type/id`, or an `http` path starting with `/`. |
| `remoteIp` | Client IP. |
| `time` | ISO-8601 instant (defaults to now). |

Optional `at` (`{"platform": 12, "app": 3, "tenant": 7}`) evaluates retained historical revisions (`410` if pruned;
unknown fields return `400`).

**Output:**

```json
{
  "version": { "platform": 12, "app": 3, "tenant": 7 },
  "decision": {
    "decision": "Deny",
    "by": { "policy": "no-cancel", "statement": 0, "name": "no-cancel", "via": "no-cancel", "document": "platform" },
    "trace": {
      "redacted": 1,
      "candidates": [
        { "effect": "DENY", "outcome": "MATCHED",
          "statement": { "policy": "no-cancel", "statement": 0, "name": "no-cancel", "via": "no-cancel", "document": "platform" } }
      ]
    }
  }
}
```

| Field | Meaning |
|---|---|
| `version` | Document revisions evaluated. |
| `decision.decision` | `Permit`, `Deny`, `Indeterminate`, or `Rejected` (scope rejected; `reason` set, no trace). |
| `decision.by` | Deciding statement: `policy`, `statement` index, `name`, `via` (binding id or `attached:<policy>`), and `document`. Absent on default deny or `Indeterminate`. |
| `decision.cause` | `Indeterminate` only: failure kind (`MatcherFailed`, `MissingPolicies`, `AmbiguousPolicy`, `SourceUnavailable`, `DocumentInvalid`, `NotLoaded`, `BoundaryUnavailable`, `AttributeUnavailable`, `CheckFailed`, `MembershipUnavailable`, `RequiredListenerFailed`, or `RateLimiterUnavailable`; never an exception message). |
| `decision.reason` | `Rejected` only: `APP_MISMATCH` or `SPACE_NOT_MEMBER`. |
| `decision.redacted` | `true` if the deciding statement is hidden from the caller. |
| `trace.candidates` | Evaluated statements with effect, reference, and outcome (`MATCHED`, `ACTION_MISS`, `RESOURCE_MISS`, `CONDITION_MISS`, `GUARD_MISS`, `GUARD_ERROR`, `ERROR`, or `NOT_EVALUATED`). |
| `trace.redacted` | Count of candidates omitted due to read permissions. |

**Access and redaction:** authorized in `cosec.control.app-id` as the caller. Requires `cosec:explain` on
`doc/tenant/<tenant>` (tenant principals can only explain their own tenant; built-in `cosec:tenant-viewer` and
`cosec:tenant-admin` grant it on the caller's tenant, `cosec:platform-admin` on all;
[Built-in policies](../guide/security-model.md#built-in-policies)). Each statement is shown only if the caller holds
`cosec:read` on the document defining that policy (attachments require reading both tenant and platform documents);
hidden statements are counted in `redacted` and hidden deciding statements report only `"redacted": true`. Refusals
return `403` (or `503`) with no detail.

**Limitations:** evaluates published heads rather than an instance's locally installed revision
([Storage](../operations/storage.md)); does not fetch external attributes (treated as missing;
[Missing external attributes](../guide/security-model.md#missing-external-attributes)); omits token attributes,
blacklists, and rate limits.

**Simulating a staged change:** `POST <base-path>/simulate` takes the same `request` plus an optional
`"candidate": "<change id>"` and returns `enforced`, `candidate`, and whether they differ (requires `cosec:simulate` on
both the tenant and change documents). See [Testing policies](../policies/testing.md) for staging, shadow windows, and
`/analyze`.

## Changing policies from your code {#changing-policies-from-your-code}

Services that automate tenant onboarding or role projection call the control plane through `ControlService`
(`cosec-control-sdk`; `@ExperimentalCoSecApi`) and typed wrapper `ControlClient(service)`. The starter wires exactly one
`ControlService` bean (having both fails startup):

- **In-process:** when `cosec-control` runs in the same instance (brings `cosec-control-sdk`).
- **Over HTTP:** `HttpControlService` (`cosec-control-http`, brings `cosec-runtime`) when `cosec.control.service-url`
  points to a control host's service port (e.g., `http://control:8082/cosec/control/v1`).

**Identity, transport, and timeouts:**

- Every call passes through the control API's routes under the `ControlCaller`'s principal, producing identical answers,
  audit logs, and refusals in process and over HTTP. Over HTTP, each call sends `CoSec-Identity` to the network-isolated
  service port; request principals without a credential or from an ended request are refused locally before sending
  (`403`, logged at `WARN` at most once per minute)—use `ControlCaller.service` for background work.
- Over HTTP, non-`2xx` statuses throw `ControlRefusedException` (redirects are forbidden on the `HttpClient` so
  unsigned `CoSec-Identity` is never redirected); responses cap at 20 MB (`IOException`); default timeout is 30 seconds
  (`HttpTimeoutException`—re-read state before retrying; stale staged changes are reclaimed after one patience).
- Control calls honor coroutine cancellation (`withTimeout` in process; `timeout` on `HttpControlService`). On WebFlux
  control hosts, cancelling before the document head is written aborts cleanly (change stays `READY`); once the head is
  written, publish finishes. (Servlet hosts do not propagate client disconnect.)
- For mTLS to the service port, declare your own `ControlService` bean with a custom `HttpClient`:

```kotlin
@Bean
fun controlService(sslContext: SSLContext): ControlService = HttpControlService(
    URI("https://control:8082/cosec/control/v1"),
    HttpClient.newBuilder().sslContext(sslContext).build(),
)
```

**Callers, scope, and safety rules:**

- **`ControlCaller.of(securityContext)`** acts as the current request's caller (rejects hand-crafted contexts).
  **`ControlCaller.service("iam", roles)`** acts as a service principal in `(platform)` for background work (validated
  for non-blank id, non-empty roles, no unpaired surrogates). Policies still decide every call.
- **No trust root bypass:** every change through `ControlService`—even by a platform administrator—is analyzed. Pure
  removals and authorized [role-class](../policies/testing.md#the-role-class) projections publish automatically;
  anything else (such as catalogs) stops at `AWAITING_APPROVAL` for a human on operator routes. Platform documents,
  approvals, rollbacks, and break-glass are never reachable through `ControlService` (matching the service-port route
  set of `cosec.control.http.service-port`).
- **Audit origin:** in-process calls record `via.method: in-process`
  ([Control-plane change log](../operations/observability.md#control-plane-change-log)); HTTP `ControlCaller.service`
  calls record credential method `service` (a workload credential that never approves and is never the trust root).

**Typed client (`ControlClient`):** reads and writes `DocumentContent` (`Policy`, `Binding`, `Role`, `Catalog`),
`ChangeRequest` / `ApplyRequest`, `Change`, `DocumentHead`, and `Page` (conditions and rate-limit rules stay raw JSON
via `Condition.of` and `RateLimitRule.of`). Closed enums (`ChangeState`, `Effect`, `ConflictKind`, …) preserve unknown
future values; documents with unknown entry fields or `schema != 2` are refused so read-modify-write never drops data.
`ControlRefusedException.conflict` identifies 409 conflict kinds.

**Automated writes (`proposeAndPublishWithoutShadow`):** proposes against current head, skips the shadow window
(requires `cosec:skip-shadow` plus `cosec:write`), and publishes—retrying on head moves and waiting for active slots
within the given patience. If a crashed writer of the same author left an unapproved, unshadowed `CHECKED`/`SHADOWING`/
`READY` change stale for at least one patience (`ControlRefusedException.heldBy`), it abandons and reclaims the slot
(use the same patience across replicas; approved or shadowed changes are never reclaimed). Proposal rejections (such as
`REFERENCES`) are abandoned immediately and returned as `ABANDONED` with findings; giving up abandons its proposal and
throws.

<<< @/examples/control-sdk/kotlin/AuditorsProjection.kt [AuditorsProjection.kt]

Use `check` for a side-effect-free dry run (same response as `propose`, no storage/slot/event; requires propose
permission). See [Roles from an external source](../scenarios/external-source.md) for a complete projection walkthrough.

Raw JSON calls directly over `ControlService`:

<<< @/examples/control-sdk/kotlin/Onboarding.kt [Onboarding.kt]

<<< @/examples/control-sdk/changes/auditors.json [auditors.json]

Changes requiring human approval stop at `AWAITING_APPROVAL` for operator approval. To invoke another gateway-mode
service as a custom principal, encode `CoSec-Identity` with `IdentityHeader.write(identity)` (`cosec-document`).

**Next:** every property and its default, in [Configuration](../operations/configuration.md); or, to write the rules themselves, [Policy language](../policies/language.md).
