# Authenticator, DecisionListener, RateLimiter, IdGenerator, ProblemRenderer and Gateway Plugins

## Authenticator and TokenVerifier

```kotlin
fun interface Authenticator {
    suspend fun authenticate(credentials: Credentials): AuthnResult
}
```

- `Credentials` holds `token` (`Authorization` header, or query/cookie when enabled) and `apiKey`.
- Return `AuthnResult.Authenticated(AuthenticatedPrincipal(id, tenant, memberships, attributes, credential), Identity.Method("name"))`,
  `Anonymous` (no credentials), `Rejected(reason)` (401 `token-*` on deny), or `Unavailable(cause)` (503).
- **Blank id (`IDN-38`):** `PrincipalId(" ")` throws (503); return `Rejected` for a credential naming no one. Ids are
  not trimmed.
- **Memberships:** pass `Memberships.Source.CLAIMS` (`MembershipClaims.parse(roles, policies)`) or `null` to ask
  `MembershipProvider`.
- **Replacing the default:** an `Authenticator` bean replaces `CompositeAuthenticator` (JWT + API keys) and every
  `cosec.authentication.revocation.*` wiring. Compose `CompositeAuthenticator(myTokenAuthenticator, apiKeyAuthenticator)`
  if you still need API keys. A `TokenAuthenticator(verifier, revocations, acceptUnavailableRevocations, ...)` you build
  requires its third parameter (`PIP-7`): pass `!failClosed` read from `cosec.authentication.revocation.fail-closed`,
  never a constant `true`.
- **Credential kind (`IDN-44`, `IDN-46`, `BRK-8`):** set `credential = Identity.Credential(method, kind, id, expiresAt)`
  (never the raw credential value). `kind` is required: `Kind.PERSON` for human sign-ins (SSO, SAML, LDAP) and
  `Kind.WORKLOAD` for machine clients (client credentials, mTLS, service accounts). Workloads never approve changes, are
  never the trust root, and never get break-glass. `API_KEY` and `SERVICE` are workloads by construction; `JWT` is
  reserved for CoSec's `JwtTokenVerifier` (`BRK-8`). On a gateway, a principal without `credential` is not forwarded,
  and `expiresAt = null` answers 500.
- **Custom `TokenVerifier` (`IDN-47`, `IDN-4`):** pure computation (no I/O, no blocking). Check JWS `crit` after
  signature verification (`java-jwt` ignores `crit`): throw `TokenNotUnderstoodException` (answers 503 so client keeps
  session) for any unknown `crit` param, `TokenVerificationException` for malformed `crit`, and
  `DelegationUnsupportedException` if an `act` claim is present (`IDN-4`).
- **Stores (`spi.token`, `spi.apikey`):**
  - `TokenStore`: `revoke(tokenId, ttl)` takes `jti` (`VerifiedToken.id`), never the raw token; `revokeSubject` throws
    if unsupported.
  - `TokenFamilyStore`: atomic `create`/`read`/`replace` over version; keep `SESSIONS_PER_PRINCIPAL` newest (`IDN-35`)
    and persist `root` (`IDN-36`).
  - `RevocationReader`: throws `RevocationUnavailableException` on unreadable store (never "not revoked"); bound its
    own read timeout.
  - `ApiKeyReader`: `findByHash(hash): ApiKey?`, returns `null` for unknown key, throws on store failure (503).

## DecisionListener and BridgeContextContributor

```kotlin
@Bean
fun denyAlerts(alerts: Alerts): DecisionListener = object : DecisionListener {
    override val name = "deny-alerts"
    override suspend fun onDecision(event: DecisionEvent) {
        if (event.decision is Decision.Deny && event.subject.authenticated) alerts.record(event.requestId, event.by)
    }
}
```

- `BEST_EFFORT` (default): queued off the request path into a bounded queue (drops when full). All `BEST_EFFORT` queues
  share 1/64 of the heap (1 KB/event, 8 KB traced) and drain on shutdown for up to 1/6 of
  `spring.lifecycle.timeout-per-shutdown-phase` (5s at default).
- `Delivery.REQUIRED`: runs before the response within 20% of `cosec.pipeline.timeout` (1s default); failure or timeout
  turns a permit into 503. Make it idempotent by `event.id`. Required for break-glass permits.
- Events carry decision, `by`, `via`, `breakGlass`, snapshot revisions, subject, scope, action, resource, attribute
  statuses (never values), trace ids, and `evaluationTrace` when `cosec.pipeline.trace-level` is not `off`. Never carry
  tokens, headers or external attribute values.
- Built-ins: audit log (`cosec.audit.enabled`), Kafka (`cosec-kafka`), Micrometer, OpenTelemetry, shadow. Any
  `AuditEventSink` bean is wrapped as `AuditListener.of(sink, beanName)` (`BEST_EFFORT`). Gateway-mode services register
  no listeners.
- `BridgeContextContributor`: captures thread-local context (logging MDC, tracing) into the coroutine context once per
  request when adapters bridge into the pipeline.

## RateLimiter

```kotlin
fun interface RateLimiter {
    suspend fun tryAcquire(ruleId: String, bucket: String, limit: RateLimitSpec): RateLimitResult
}
```

Implement `me.ahoo.cosec.spi.ratelimit.RateLimiter`. Rules stay in documents; the limiter only counts. Return
`RateLimitResult(allowed, limit, remaining, resetAfter)` using `limit.limitPerWindow`, `limit.windowMillis`, and
`limit.resultOf(...)` (`me.ahoo.cosec.spi.ratelimit.resultOf`) for sliding-window parity with built-ins
(`ReactiveRedisRateLimiter`, `LocalRateLimiter`). Throw on store failure so the rule's `strictFailure` decides (skip
or 503).

## IdGenerator

Core depends on no id library. For CosId 5, add `cosec-cosid` (`cosec.cosid.generator`, default `default`). Otherwise
declare `IdGenerator { ... }`: runs on every request on the event loop, must never block or throw, must be unique
across instances and 1–64 chars of `[A-Za-z0-9._-]`. Not for secrets (OAuth `state` and API keys never use it).

## ProblemRenderer (`PIP-34`)

One `ProblemRenderer` bean writes the body of every refusal across all three adapters and served login routes (two fail
startup). Receives `Problem` only (`type`, `requestId`, `traceId`), never the decision or principal. Status and headers
(`Content-Type: application/problem+json`, `CoSec-Request-Id`, `Retry-After`, `RateLimit-*`) stay CoSec's. Runs on the
event loop: never block, escape every value via a JSON library (`requestId` may be client-supplied). If it throws or
returns empty bytes, CoSec falls back to its own body and increments `cosec.problem.render.failed`.

**Keep CoSec's `type` and `code`** and add your catalog's identifiers as extension members, or `@ahoo-wang/cosec-fetcher`
cannot recognize refusals:

```kotlin
@Bean
fun problemRenderer(): ProblemRenderer {
    val json = JsonMapper.builder().build()
    return ProblemRenderer { problem ->
        json.writeValueAsBytes(
            linkedMapOf(
                "type" to problem.type.uri, "title" to problem.type.title, "status" to problem.status,
                "code" to problem.type.code, "requestId" to problem.requestId,
                "appCode" to if (problem.status == 401) "app.auth.unauthenticated" else "app.error.${problem.type.slug}",
            ),
        )
    }
}
```

## Shipping extensions into `cosec-gateway-server` (8.1+)

Mount extension jars (CoSec SPIs, custom `GatewayFilter`, `HttpHeadersFilter`, `LoadBalancerClientSpecification`, or
`ReactorServiceInstanceLoadBalancer`) into `/opt/cosec-gateway-server/plugins` (`COSEC_PLUGINS_DIR`). Follow gateway
filter order (https://cosec.ahoo.me/integration/web#filter-order) and read the verified `SecurityContext` via
`ServerWebExchanges.securityContextOrNull()` (in filters) or
`ServerWebExchanges.securityContextOrNull(requestData.attributes)` (in `ReactorServiceInstanceLoadBalancer`, enforcing
`PIP-27` in memory with zero header decoding).
