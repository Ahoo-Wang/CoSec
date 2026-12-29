---
title: "Authentication"
description: "How CoSec reads credentials, and how to issue, refresh and revoke tokens, accept API keys, and log users in through social providers."
---

# Authentication

For developers building the login and credential side of an application protected by CoSec. This page covers JWT tokens,
authenticators, verified-token caching, roles and spaces, memberships, login, sessions, refresh, logout and revocation,
API keys, tenants and tenant switching, apps, social login, and running behind a gateway. Every property and default is
listed in [Configuration](../operations/configuration.md).

## Tokens

A login produces a **composite token**: a short-lived access token and a longer-lived refresh token, both JWTs signed
with `cosec.jwt.secret` (HMAC-SHA256 by default; also HMAC-SHA384/512). With JWT enabled (default everywhere except
`cosec.pipeline.mode=gateway`), startup fails unless `cosec.jwt.secret` is set and at least as long as the algorithm's
hash: 32 UTF-8 bytes for HMAC-SHA256, 48 for HMAC-SHA384, and 64 for HMAC-SHA512 (RFC 7518 §3.2).

The access token carries the principal's claims so request authentication needs no lookup beyond revocation:

| Claim | Content |
|---|---|
| `jti` | Token id, used for [revocation](#logout-and-revocation). |
| `sub` | Principal id. |
| `roles` | Role ids written as `role` or `role@space` ([Roles and spaces](#roles-and-spaces)). Omitted when empty. |
| `policies` | Policy ids attached to the principal. Omitted when empty. |
| `attributes` | Free-form principal attributes (`subject.attributes.<name>`). `apiKeyId` is reserved for [API keys](#api-keys): a token carrying it is rejected as `token-invalid`, and `JwtTokenConverter` refuses to issue one. |
| `tenantId` | Principal's tenant ([Tenants](#tenants)). Non-strings or invalid tenant ids (empty/blank, `*`, containing `:`, `/`, or control characters, or > 128 characters) make the token invalid. |
| `aud` | App the token belongs to ([Apps](#apps)): one valid app id (string or single-element string array, same rules as `tenantId`). Omitted when issued for no app. |
| `cosec.membership` | `"provider"` instead of `roles` and `policies` when memberships come from a `MembershipProvider` ([Memberships](#memberships)). Omitted otherwise. |
| `iat`, `exp` | Issued-at and expiry times. Tokens without `exp` are rejected; `iat` governs [principal-wide revocation](#revoking-every-token-of-a-principal). |
| `sid`, `auth_time`, `cosec.generation` | [Session](#sessions) metadata: session id, sign-in time (epoch seconds), and rotation generation. Present on both tokens of a pair. |

The refresh token carries only its own `jti`, `iat`, `exp`, `cosec.token: "refresh"`, the session claims, and `sub` set
to the paired access token's `jti`. Token ids come from your `IdGenerator` bean (e.g., CosId) or `RandomIdGenerator`
([Ids](../architecture/extending.md#ids)). Lifetimes default to `cosec.jwt.token-validity.access` (10 minutes) and
`cosec.jwt.token-validity.refresh` (7 days), capped by the session lifetime. Custom durations passed to
`toToken(subject, access, refresh)` may be shorter than the configured properties, never longer—otherwise the token
would outlive its revocation retention, so `JwtTokenConverter` refuses and names the property to raise.

Key token invariants:

- **Rejected tokens fall back to anonymous:** expired, malformed, or revoked tokens evaluate as anonymous so public
  routes keep working; if denied, the response is `401` with `token-expired`, `token-revoked`, or `token-invalid`
  ([Responses and status codes](./web.md#responses-and-status-codes)).
- **Valid text only:** unpaired UTF-16 surrogates (e.g., `"beta\uD800"`) in `sub`, `tenantId`, `jti`, `roles`, or
  `policies` are rejected as `token-invalid` before any revocation lookup (preventing `?` substitution collisions in
  Redis keys), and `JwtTokenConverter` refuses to sign them in any claim including `attributes`. Surrogate pairs (emoji)
  are allowed.
- **Reserved prefix `(` and blank `sub` refused:** tokens with missing `sub`/`jti`, blank `sub`, or `sub` starting with
  `(` (reserved for `(0)` and `(platform)`) are `token-invalid` on both request and refresh paths, and
  `JwtTokenConverter` refuses to sign them. Ids are never trimmed (`" alice "` is distinct from `"alice"`).
- **Refresh tokens cannot authenticate requests:** any token carrying `cosec.token` (written as `"refresh"` on refresh
  tokens) is `token-invalid` wherever an access token is expected. Only `TokenVerifier.refresh` accepts refresh tokens.
- **Delegation tokens refused:** tokens carrying an [RFC 8693](https://www.rfc-editor.org/rfc/rfc8693) `act` claim are
  rejected as `token-invalid` (audited as `DELEGATION_UNSUPPORTED` on deny, or recorded in `subject.rejected` on
  anonymous permit) because CoSec does not evaluate delegation. `may_act` is ignored.

## Authenticators

The pipeline extracts credentials and asks a single `Authenticator` bean. The starter wires a `CompositeAuthenticator`
combining:

- **`TokenAuthenticator`:** verifies tokens via the `TokenVerifier` bean (CoSec's `JwtTokenVerifier` unless you declare
  your own; refresh and logout share the same bean), then checks revocation via `RevocationReader`. `JwtTokenVerifier`
  tolerates `iat`/`nbf` up to `cosec.authentication.revocation.skew` (5 seconds) ahead of the local clock (refusing
  further-ahead tokens as `token-invalid`), with zero skew on `exp`. Construct it manually with
  `JwtTokenVerifier(signing, skew)` over `JwtSigning` (`JwtSigning.hmac256(secret)`, `hmac384`, `hmac512`). CoSec has
  no API to read claims without signature verification.
  - Token authentication activates whenever either a `TokenVerifier` bean or `cosec.jwt.secret` is present. A custom
    `TokenVerifier` without a secret verifies external tokens (no login/refresh routes or converter are wired) and still
    requires a `RevocationReader` bean or `cosec-cocache`. With neither (`cosec.jwt.enabled=false`), presented tokens
    return `token-invalid`.
  - **Custom `TokenVerifier` beans are treated as external issuers**—even if wrapping `JwtTokenVerifier`: their tokens
    carry credential method `token`, have no session (cannot switch tenants or forward a session behind a gateway), and
    never qualify for [break-glass](../guide/security-model.md#break-glass). Only CoSec's own `JwtTokenVerifier` enables
    sessions and break-glass.
  - **JWS `crit` header:** after verifying the signature, `JwtTokenVerifier` inspects `crit` on access and refresh
    tokens across pipeline, refresh, tenant switch, and logout. CoSec understands no critical header parameters: any
    named parameter fails with `503` `unavailable` (`TokenNotUnderstoodException`, signaling the client to retain its
    session and retry against an upgraded instance); a malformed `crit` (non-array, empty, duplicates, missing header,
    or registered JOSE parameter) fails with `401` `token-invalid`; unlisted extension headers are ignored. Custom
    refresh, logout, or tenant-switch endpoints and custom `TokenVerifier` beans must likewise throw/map
    `TokenNotUnderstoodException` to `503` (not `401`), catching any underlying library error for unknown `crit`.
  - CoSec's `JwtTokenVerifier` uses [the verified-token cache](#the-verified-token-cache) on the request path.
- **`ApiKeyAuthenticator`:** active only when `cosec.api-key.enabled=true` ([API keys](#api-keys)).

When API keys are enabled and a request carries the API key header, CoSec evaluates the key only—a rejected key never
falls back to a token in the same request.

**Credential extraction order for tokens:**

1. `Authorization` header (optional exact `Bearer ` prefix, stripped by CoSec's verifier).
2. `authorization` query parameter (only if `cosec.pipeline.allow-query-token=true`; off by default to avoid URL leaks
   in access logs and `Referer`).
3. `authorization` cookie (only if `cosec.pipeline.allow-cookie-token=true`; off by default because browsers attach
   cookies cross-site and CoSec does not provide CSRF protection—if enabled, enforce `SameSite` plus anti-CSRF tokens
   or `Origin` checks on state-changing requests).

Blank values are skipped. API keys are read only from `cosec.pipeline.api-key-header` (default `X-API-Key`).

**Failure handling:** an authenticator that throws, returns `AuthnResult.Unavailable`, or exceeds the authentication
timeout (20 % of `cosec.pipeline.timeout`, 1 second by default) returns `503`. The sole exception is an unavailable
revocation store during request verification, which accepts verified tokens unless
`cosec.authentication.revocation.fail-closed=true` ([Logout and revocation](#logout-and-revocation)).

To replace the starter's authenticator, declare a non-blocking `suspend` `Authenticator` bean
([Extending CoSec](../architecture/extending.md)).

### The verified-token cache

Signature verification and claim parsing dominate request authentication cost. On the request pipeline, CoSec's
`JwtTokenVerifier` caches verified tokens in memory (`cosec.authentication.token-cache.*`, on by default;
[Configuration](../operations/configuration.md#authentication)):

- **Exact equivalence:** entries record the clock bounds (`exp`, `iat`/`nbf` skew) and serve hits only while live
  re-verification would succeed; outside those bounds the token is re-verified normally.
- **Safe keys:** keyed by SHA-256 of the entire token including signature (raw tokens are never retained; only valid
  tokens are cached).
- **Revocation always runs:** revocation and reserved-attribute checks execute on every request regardless of cache hit
  or miss.
- **Request path only:** refresh, tenant switch, logout, and custom `TokenVerifier` beans never use this cache.
- **Heap-derived size:** bounded to 1/16 of JVM heap, weighing each entry on insertion as `tokenLength * 5` bytes
  (128 MiB on a 2 GiB heap, holding over 16,384 tokens of ~7.3 KB each;
  [Computed, not configured](../operations/configuration.md#computed-not-configured)). Hits, misses, and evictions are
  exposed as metrics ([Observability](../operations/observability.md)) and summarized at startup
  (`token-cache=on (max-bytes=134217728)`).

## Roles and spaces

Write each role in a token as:

- `role` — role in the default space (requests without `CoSec-Space-Id`);
- `role@space` — role in `space` only (e.g., `admin@team-a`, `admin@team-b`).

Values are matched verbatim (no trimming or case folding). Malformed roles (empty role or space, multiple `@`, or
`role@*`) apply in no space.

- **Role bindings** match strictly by space: `CoSec-Space-Id: team-a` uses only `…@team-a` roles, and no header uses
  only unsuffixed roles ([Role permissions](../policies/role-permissions.md)).
- **Conditions** read current-space roles via `scope.roles` or all-space roles via `subject.roles`
  ([Roles in conditions](../guide/security-model.md#roles-in-conditions)).

Clients select `CoSec-Space-Id` only from spaces present in the principal's memberships; other spaces are rejected. Only
issue `role@space` after verifying membership in that space. Because roles travel inside the token, removals take effect
at next login or next [refresh](#refreshing-tokens) (if `MembershipRefresh` is configured; see
[How long a removed role lives](#how-long-a-removed-role-lives)), immediately upon
[revoking the principal's tokens](#revoking-every-token-of-a-principal), or via a `MembershipProvider`.

## Memberships

CoSec reads `roles` and `policies` as the principal's **memberships** (preserving claim order; tokens without `tenantId`
use default tenant `(0)`).

**Large or fast-changing memberships:** instead of embedding `roles` and `policies`, a token may carry
`cosec.membership: "provider"`, causing the pipeline to query your `MembershipProvider` bean with `(tenant, principal)`
on every request. `JwtTokenConverter` emits this marker automatically when configured with a `membershipClaimLimit`
(unlimited by default on the starter's converter). Refreshed tokens preserve the marker unless `MembershipRefresh`
overrides it.

**Implementing or caching a provider:** `MembershipProvider` is a non-blocking `suspend` SPI returning
`MembershipAnswer.Known` (with `source = PROVIDER` and `active = true/false`) or `MembershipAnswer.Unknown`, and
throwing on lookup failure.

- `InMemoryMembershipProvider` is provided for tests and local development (returns `Unknown` for unregistered
  principals).
- `cosec-cocache` provides `CoCacheMembershipProvider`, which caches your `MembershipLoader` results in **local process
  memory only**—never in Redis—so another process cannot forge role grants in Redis. Call `invalidate(tenant, principal)`
  on membership changes to evict locally and broadcast invalidation over Redis; entries also expire after
  [`cosec.authorization.membership.ttl`](../operations/configuration.md#authorization) (1 minute). Unknown principals
  are cached locally for a fixed 5 seconds (preventing loader floods from removed-member tokens); failed or timed-out
  loads are never cached. The starter auto-wires `CoCacheMembershipProvider` whenever you declare a `MembershipLoader`
  bean and no custom `MembershipProvider`, bounding each load to the membership timeout (10 % of
  `cosec.pipeline.timeout`). A principal uses either token claims or a provider, never both.

**Unknown or deactivated principals are refused:** if the provider returns `Unknown` or `active = false`, a marked token
or [API key](#api-keys) is rejected (evaluated as anonymous; denial returns `401` `token-invalid`; decision event sets
`subject.rejected` to `API_KEY_INVALID` or `TOKEN_INVALID` and identifies the principal and credential in
`subject.refused`). Deactivating a principal therefore disables all its API keys once `invalidate` runs or TTL expires.
Claim-carrying tokens do not consult the provider and remain valid until expiry or
[revocation](#revoking-every-token-of-a-principal).

**Failure returns `503`:** CoSec never falls back to "no memberships" (which would bypass role-bound `DENY`s). Requests
return `503` when:

- a credential requests the provider but no `MembershipProvider` bean exists;
- the provider throws, returns a source other than `PROVIDER`, or exceeds the membership timeout (10 % of
  `cosec.pipeline.timeout`, default 500 ms);
- `cosec.membership` has a value other than `"provider"`, or coexists with `roles` or `policies`.

## Logging in

CoSec does not ship a login endpoint—you verify credentials and CoSec issues tokens:

1. Implement `Authentication<C>` (from `me.ahoo.cosec.login`, provided by `cosec-login`) as a bean returning a
   `TokenSubject` (`me.ahoo.cosec.login.token`). The starter registers each bean by its `credentialsType`.
2. Call `TokenCompositeAuthentication.authenticateAsToken(credentials)` (`suspend`) from your login endpoint. It
   dispatches by exact type or unique supertype (ambiguous supertypes fail) and returns a `CompositeToken`.

```kotlin
data class PasswordCredentials(val username: String, val password: String) : LoginCredentials

@Component
class PasswordAuthentication(private val users: UserService) :
    Authentication<PasswordCredentials> {
    override val credentialsType = PasswordCredentials::class.java

    override suspend fun authenticate(credentials: PasswordCredentials): TokenSubject {
        val user = users.verify(credentials.username, credentials.password)
        return TokenSubject(id = user.id, kind = Kind.PERSON, app = "order", roles = user.rolesIn("order"))
    }
}

@RestController
class LoginController(private val authentication: TokenCompositeAuthentication) {
    @PostMapping("/auth/login")
    suspend fun login(@RequestBody credentials: PasswordCredentials): CompositeToken =
        authentication.authenticateAsToken(credentials)
}
```

- **Required `kind` (`Identity.Credential.Kind`):** declare `Kind.PERSON` for human sign-ins and workload kinds for
  machine/service accounts. Workloads never approve control-plane changes, are never the trust root, and never get
  break-glass. CoSec writes `cosec.kind` into the access token, reads it back on verification, and preserves it across
  refresh and tenant switch regardless of hook output. Tokens without `cosec.kind` read as workload tokens (including
  across refreshes) until the user signs in again. In `TokenSubject`, `tenant` precedes `app`—prefer named arguments
  after `id`.
- **Non-blocking & error handling:** `authenticate` rejects logins by throwing; no token is issued on failure or client
  cancellation. Wrap blocking user stores (e.g., JDBC) in `runInterruptible(myDispatcher) { ... }`. Spring MVC `suspend`
  controllers require `kotlinx-coroutines-reactor` on the classpath (or call `runBlocking { ... }`).
- **Configuration & sessions:** `cosec.authentication.login.enabled` (default `true`) toggles login beans, social login,
  and starter-served refresh/logout routes (setting their paths while login is off fails startup), without affecting
  pipeline authentication. Permit anonymous access to your login route via an `Anyone` binding
  ([Quick start](../guide/quick-start.md#write-a-first-policy)). `authenticateAsToken` starts a [session](#sessions);
  calling `TokenConverter.toToken(subject)` directly issues an unrefreshable pair unless you first bind a session via
  `converter.toToken(subject.inSession(tokenFamilies.start(tenant, principal)))`. Outside Spring Boot, construct login
  with `TokenCompositeAuthentication.of(authentications, tokenConverter, tokenFamilies)`.

### A service that only issues tokens

If a service logs users in and issues tokens without enforcing business policies, note what each switch actually does:

| Setting | Behavior |
|---|---|
| `cosec.enabled=false` | Disables every CoSec bean—including `TokenConverter`, `TokenVerifier`, and `TokenCompositeAuthentication` (login controllers fail startup). |
| `cosec.jwt.enabled=false` | Disables JWT issuing, verifying, and revoking (`TokenConverter` is not registered). |
| `cosec.pipeline.mode=gateway` + `cosec.jwt.enabled=true` | Login and token issuing work with no policy documents. **Trusts any `CoSec-Identity` header**—use only behind a CoSec gateway ([Services behind the gateway](./web.md#services-behind-the-gateway)). |
| Default (`enforce`) + permit-all platform document | Login, issuing, and token verification work; all policy-evaluated requests proceed (ambiguous `CoSec-*` still return `400`, anonymous space claims `401`). Requires Redis and a published document (`503` until published). |

Both working options require revocation storage (`cosec-cocache` or custom beans;
[Logout and revocation](#logout-and-revocation)). For an internet-facing issuer, publish this platform document
([Quick start](../guide/quick-start.md#publish-the-platform-document)) and omit `cosec-control`:

<<< @/examples/token-issuer/documents/platform.json [documents/platform.json]

(The scenarios in
[`wiki/examples/token-issuer`](https://github.com/Ahoo-Wang/CoSec/tree/main/wiki/examples/token-issuer/scenarios) verify
that both anonymous and authenticated requests proceed.) For the inverse case—a service that only verifies tokens from
an external issuer—see [A resource server](../scenarios/resource-server.md).

## Sessions

Each login starts a **session** (token family) identified by `sid`, `auth_time` (sign-in timestamp), and
`cosec.generation`, carried on both access and refresh tokens. Sessions are stored in Redis under
`<cosec.key-prefix>:token:family:<sid>` ([Storage](../operations/storage.md#redis-keys)) with TTL equal to the shorter of
remaining session lifetime and refresh token validity (ended sessions are marked rather than deleted for the same
duration). Sessions are touched only on login, tenant switch, refresh, and logout—never on regular requests.

- **Max 64 sessions per principal per tenant:** fixed constant keeping the 64 most recently started sessions. A new login
  or switch beyond 64 evicts the earliest session (active, logged out, or ended); its next refresh fails with
  `401 token-invalid` while its access token remains valid until expiry. Bound login velocity with
  [rate limiting](../policies/rate-limiting.md).
- **Rotation and retry leeway:** only the current generation advances the session. Presenting the just-replaced pair
  within `cosec.jwt.session.rotation-leeway` (default 30 seconds, fixed window from rotation) returns a new pair of the
  current generation without advancing again—handling lost network responses and concurrent browser tabs. Set leeway to
  cover client timeout plus one retry (anyone holding the replaced pair can request pairs while the window is open).
- **Replay detection:** presenting any older generation—or the just-replaced pair after leeway expires—revokes the
  entire session so all future refreshes fail with `token-revoked` (copies issued during leeway are caught the same way
  once the second holder refreshes after leeway).
- **Absolute lifetime:** sessions last at most `cosec.jwt.session.lifetime` (30 days) from login and require refreshing
  before each refresh token expires (`cosec.jwt.token-validity.refresh`, 7 days); no token outlives its session.
- **Short access tokens & fail closed:** because requests do not read sessions, older-generation access tokens remain
  valid until `exp`—keep `cosec.jwt.token-validity.access` short, or call
  [revocation](#logout-and-revocation). Unreadable or unwritable session stores fail closed (`503`); unknown sessions
  return `401 token-invalid`.

## Refreshing tokens

`TokenVerifier.refresh(compositeToken)` verifies that:

- the refresh token is validly signed, unexpired, and marked `cosec.token: "refresh"` (an access token in its place is
  refused);
- the access token (which may be expired) is validly signed with the same key;
- the pair matches: refresh `sub` equals access `jti`, both share `iat` and session claims, and neither is a delegation
  token (`DelegationUnsupportedException`).

Verification failures throw `TokenVerificationException` (or subclass `RefreshTokenMismatchException` for mismatched
pairs).

**Starter-served refresh route.** Set `cosec.authentication.login.refresh.path` on WebMvc or WebFlux (with login and JWT
enabled; disallowed on Spring Cloud Gateway) to have the starter expose the refresh endpoint
([wire contract](./clients.md#what-your-application-serves)):

- Uses your `RefreshTokenAuthentication<RefreshTokenCredentials>` bean if declared (taking precedence over any
  `MembershipRefresh` bean; custom credential subclasses cannot back the starter route and fail startup if the path is
  set).
- Otherwise wires the default `RefreshTokenAuthentication` with your `MembershipRefresh<RefreshTokenCredentials>` bean,
  or requires `cosec.jwt.session.memberships-on-refresh=from-token` ([below](#how-long-a-removed-role-lives)).
- Because requests carry an expired access token, your policy must permit anonymous access to the refresh path (the
  starter logs a `WARN` if a document denies its served route).

**Custom refresh endpoint.** Register `RefreshTokenAuthentication` as a bean and authenticate `RefreshTokenCredentials`
through `TokenCompositeAuthentication`. It verifies the pair, checks access-token and principal revocations, runs your
`MembershipRefresh` hook, rotates `TokenFamilies`, and issues the next generation without blocking:

```kotlin
@Bean
fun refreshTokenAuthentication(
    tokenVerifier: TokenVerifier,
    tokenRevocation: TokenRevocation,
    tokenFamilies: TokenFamilies,
) = RefreshTokenAuthentication(tokenVerifier, tokenRevocation, tokenFamilies, MembershipRefresh.CLAIMS)

data class RefreshCredentials(override val accessToken: String, override val refreshToken: String) :
    RefreshTokenCredentials

@PostMapping("/auth/refresh")
suspend fun refresh(@RequestBody credentials: RefreshCredentials): CompositeToken =
    authentication.authenticateAsToken(credentials)
```

Error mapping for custom endpoints:

- `TokenRevokedException` (ended session / replay) → `401` `token-revoked`
- `TokenExpiredException` (expired refresh token or session lifetime) → `401` `token-expired`
- `TokenVerificationException` (invalid / sessionless pair) → `401` `token-invalid`
- `RevocationUnavailableException` / `SessionStoreUnavailableException` → `503` `unavailable` (never ends the client
  session; rotation-write failures are covered by retry leeway)
- Any other exception → `500` `internal-error`

`MembershipRefresh.CLAIMS` keeps the old token's claims (`RefreshTokenAuthentication` has no default). To reload
current roles/policies on refresh, pass a `MembershipRefresh` lambda (returning `null` keeps old claims; returning a
different app throws `IllegalArgumentException` / `500`; throw `TokenVerificationException` or `TokenRevokedException`
to refuse with `401`, spending no generation):

```kotlin
@Bean
fun refreshTokenAuthentication(
    tokenVerifier: TokenVerifier,
    tokenRevocation: TokenRevocation,
    tokenFamilies: TokenFamilies,
    users: Users,
) = RefreshTokenAuthentication(tokenVerifier, tokenRevocation, tokenFamilies) { token, _ ->
    val user = users.active(token.principal) ?: throw TokenRevokedException("User [${token.principal}] is disabled.")
    TenantMembership(roles = user.rolesIn(token.tenant, token.app))
}
```

To inspect extra request data (such as a trusted device id) without casting, define a custom `RefreshTokenCredentials`
class and pass it to `RefreshTokenAuthentication`:

```kotlin
data class Renew(
    override val accessToken: String,
    override val refreshToken: String,
    val deviceId: String,
) : RefreshTokenCredentials

@Bean
fun refreshTokenAuthentication(
    tokenVerifier: TokenVerifier,
    tokenRevocation: TokenRevocation,
    tokenFamilies: TokenFamilies,
    devices: TrustedDevices,
) = RefreshTokenAuthentication(tokenVerifier, tokenRevocation, tokenFamilies, Renew::class.java) { token, renew ->
    if (!devices.trusts(token.principal, renew.deviceId)) {
        throw TokenVerificationException("Sign in again on this device.")
    }
    null
}

@PostMapping("/auth/refresh")
suspend fun refresh(@RequestBody pair: CompositeToken, security: SecurityContext): CompositeToken =
    authentication.authenticateAsToken(Renew(pair.accessToken, pair.refreshToken, security.deviceId))
```

On WebFlux, obtain the context via `exchange.requireSecurityContext()` instead of the Spring MVC `SecurityContext`
parameter.

## How long a removed role lives {#how-long-a-removed-role-lives}

When memberships (`roles` and `policies` claims) travel inside the token, refresh behavior determines how long a removed
role or attached policy continues to work. A host serving `cosec.authentication.login.refresh.path` without a
`MembershipRefresh<RefreshTokenCredentials>` bean fails startup until you state your choice explicitly:

| Configuration | When a removed role or attached policy stops working | Where configured |
|---|---|---|
| Declare a `MembershipRefresh<RefreshTokenCredentials>` bean that reloads current roles and attached policies | At the next refresh: within `cosec.jwt.token-validity.access` (10 minutes) | The bean |
| Keep the replaced token's memberships on refresh | At the next sign-in: up to `cosec.jwt.session.lifetime` (30 days) while refreshed within `cosec.jwt.token-validity.refresh` (7 days) | `cosec.jwt.session.memberships-on-refresh=from-token` (`COSEC_JWT_SESSION_MEMBERSHIPSONREFRESH`) |
| Construct `RefreshTokenAuthentication` manually | According to the `MembershipRefresh` you pass (`MembershipRefresh.CLAIMS` matches the row above) | Your code (no default) |

Any other value for `cosec.jwt.session.memberships-on-refresh` (including blank or `true`) fails startup. When set to
`from-token`, startup logs one `INFO` line stating the implied session lifetime; with a bean, nothing extra is logged.
Hosts without a refresh route (gateways, `gateway`-mode services, login-disabled hosts) are not prompted.

In every case, [`TokenRevoker.revokeSubject`](#revoking-every-token-of-a-principal) invalidates all of a principal's
tokens immediately.

## Logout and revocation

Revocation is always enabled when JWT is on—there is no off switch. It requires `cosec-cocache` or custom `TokenStore`,
`RevocationReader`, and `TokenFamilyStore` beans (startup fails if any is missing). Token-verifying services must point
to the **issuer's** revocation store ([A resource server](../scenarios/resource-server.md)). `RevocationReader.NONE` is
solely for tokens that are never revoked anywhere and logs a `WARN` at startup.

**Starter-served logout route:** set `cosec.authentication.login.logout.path` (WebMvc or WebFlux, not Gateway) and
permit anonymous `POST` to that path in your policies. It accepts a `CompositeToken` body (even with an expired access
token) and returns `204` on success or already-ended session, `400` on malformed body, `401` on invalid pair/expired
refresh token, and `503` on store failure.

**Custom logout endpoint:** call `TokenRevoker.revoke(accessToken)` (or `TokenRevoker.revoke(compositeToken)` when the
access token may be expired—the refresh token is verified as a pair). Both suspend without blocking:

- Verifies the token, ends the root login session if switched ([Switching tenant and app](#switching-tenant-and-app)),
  ends the current session, and records the access token's `jti` in Redis for the refresh token's lifetime.
- Treat `TokenRevokedException` as idempotent success (`204`); map `SessionStoreUnavailableException` to `503` so the
  client keeps its pair and retries.
- Rejects that access token and blocks every refresh of the session (including earlier copied pairs). Older-generation
  access tokens stay valid until `exp`; other sessions stay active unless you call
  [`revokeSubject`](#revoking-every-token-of-a-principal).

**Runtime revocation check behavior:**

- **Local "not revoked" cache ≤ 30 seconds:** `cosec.authentication.revocation.cache.local-max-age` can only shorten it.
  `TokenRevoker` broadcasts invalidation across instances immediately; if a message is lost or Redis is written
  externally, an instance may accept the token for at most 30 seconds.
- **Unreadable Redis during request verification (documented exception):** if the revocation store is unreachable or
  exceeds the revocation read timeout (30 % of authentication timeout, default 300 ms), `TokenAuthenticator` accepts
  already-verified tokens by default, counts `cosec.revocation.unchecked`
  ([Metrics](../operations/observability.md#metrics)), and logs `WARN` at most every 10 seconds
  ([The two documented exceptions](../guide/security-model.md#the-two-documented-exceptions)). Keep access tokens short
  or set `cosec.authentication.revocation.fail-closed=true` to return `503` instead. Custom `TokenAuthenticator`
  constructors require an explicit third parameter `acceptUnavailableRevocations` (no default), and custom
  `RevocationReader` beans must enforce their own timeout (stalling past the authentication timeout returns `503`
  regardless of `fail-closed`; [Authenticators](../architecture/extending.md#authenticators)).
- **Unreadable Redis during refresh always fails closed:** `RefreshTokenAuthentication` never issues a token when
  revocations cannot be read—it throws `RevocationUnavailableException` (`503`).
- **Any other error returns `503`:** corrupt revocation records or unexpected `RevocationReader` errors never accept a
  token.

### Revoking every token of a principal

Call `TokenRevoker.revokeSubject(tenant, principal, issuedBefore)` (`issuedBefore` defaults to now; default tenant is
`(0)`) to revoke every access and refresh token of that principal in that tenant issued before `issuedBefore`:

- Tokens issued in the same whole second as `issuedBefore`—and up to `cosec.authentication.revocation.skew` (5 seconds)
  after it—are also rejected on both requests and refresh (handling issuers whose clock runs ahead); tokens without
  `iat` are always rejected once revoked. Users who re-login inside that 5-second window must sign in again.
- Entries persist past `issuedBefore` for `max(accessValidity, refreshValidity) + skew`; concurrent calls with earlier
  timestamps never shorten retention.
- Requires the same revocation store (`UnsupportedOperationException` if a custom `TokenStore` does not implement it;
  `SessionStoreUnavailableException` → `503` on store failure) and follows the same 30-second cache and request-vs-refresh
  availability rules above.

## Verifying a token outside the pipeline

Prefer routing token-bearing entry points (internal ports, WebSocket handshakes) through `Pipeline.evaluate`
([Pipeline outside the adapters](../architecture/extending.md#pipeline-outside-the-adapters)). If you must verify a
token manually, call **both** `TokenVerifier.verify` and `TokenRevocation.check` (the first alone accepts revoked
tokens):

```kotlin
suspend fun principalOf(token: String): String? = try {
    val verified = verifier.verify(token)
    revocation.check(verified)
    verified.principal
} catch (_: TokenVerificationException) {   // expired, invalid, delegating, and TokenRevokedException
    null
} catch (_: RevocationUnavailableException) {
    null
}
```

`TokenRevocation` (`me.ahoo.cosec.runtime.token`, auto-registered when JWT is on) applies the pipeline's reader and
skew. Decide explicitly how to handle `RevocationUnavailableException` (refusing, as above, is safest; never swallow it
inside a broad `catch (Exception)`). Note that these two calls do not check `VerifiedToken.app`, resolve memberships, or
evaluate policies.

## API keys

Enable API keys with `cosec.api-key.enabled=true` (off by default; only strict `true`/`false` values are accepted) to
authenticate machine clients via `cosec.pipeline.api-key-header` (default `X-API-Key`).

**Keys only narrow their principal—never grant on their own:** an API key inherits memberships from its principal's
[`MembershipProvider`](#memberships) and must explicitly specify either a role cap (`roles`) or `uncapped: true`:

| Key setting | Effective permissions |
|---|---|
| `uncapped: true` | Everything the principal holds (roles, attached policies, principal bindings). |
| `roles: [billing, auditor@team-a]` | Only the intersection with the principal's roles, matched strictly by space. Principal bindings and attached policies grant nothing; their `DENY`s still apply. |
| `roles: []` | Only `Anyone` bindings minus the principal's `DENY`s (no roles, no attached/principal grants). |

Security rules for API keys:

- **Caps never lift `DENY`s:** principal-bound and attached `DENY`s apply to every key of that principal.
- **No break-glass:** API keys never receive break-glass ([Break-glass](../guide/security-model.md#break-glass)).
- **Attributes:** API keys carry only `apiKeyId` (no token `attributes`); write key-applicable `DENY`s using roles or
  `apiKeyId` rather than `subject.attributes.*` with `onMissing: nomatch`.
- **Rejection & hashing:** requests with an API key are evaluated by that key alone (no fallback to JWT). Unknown,
  disabled, expired, or provider-deactivated/unknown keys evaluate as anonymous (`401` `token-invalid` on deny), so
  disabling a service account disables all its keys. CoSec stores and compares only SHA-256 hashes (`ApiKeys.hash`).
- **`MembershipProvider` required:** in `enforce` mode, `cosec.api-key.enabled=true` fails startup without a
  `MembershipProvider` bean (add `cosec-cocache` + `MembershipLoader`, or a custom provider). `gateway`-mode services do
  not read keys and do not need one.

**In-memory store (configuration):** generate secrets with `ApiKeys.generate()`, give the plaintext once to the client,
and store only `ApiKeys.hash(key)`:

```yaml
cosec:
  api-key:
    enabled: true
    keys:
      - id: billing-sync
        hash: <SHA-256 hex of the key, from ApiKeys.hash(key)>
        principal-id: svc-billing
        tenant-id: acme
        app: order                        # app the key belongs to; omit for none
        roles: [billing, billing-admin@eu]
        expires-at: 2027-01-01T00:00:00Z
      - id: billing-admin
        hash: <SHA-256 hex of the other key>
        principal-id: svc-billing
        tenant-id: acme
        uncapped: true                    # holds everything svc-billing holds
```

Every configured key requires unique `id`, unique 64-char lowercase hex `hash`, `principal-id`, `tenant-id`, and
**exactly one** of `roles` or `uncapped: true` (unknown fields like `policies` or `attributes` fail startup). In code,
`ApiKey` has no defaults for `app` or `roles`. Keys used behind a gateway must set `expires-at`, or the gateway fails
closed with `500` on identity-forwarding routes ([Forwarding the identity](./web.md#forwarding-the-identity)). Rotate by
adding the new key, switching clients, then removing the old key.

**Redis store:** set `cosec.api-key.store: redis` (requires `cosec-cocache`; stored under `<cosec.key-prefix>:api-key`,
default `cosec:api-key`). The pipeline reads non-blockingly via `RedisApiKeyReader`; manage keys off the event loop via
the blocking `RedisApiKeyStore` bean:

| Call | Effect |
|---|---|
| `issue(apiKey)` | Generates a key, stores only its hash, and returns the plaintext once (unrecoverable afterward). |
| `save(hash, apiKey)` | Replaces the record (e.g., disable via `enabled = false` or update `roles`). |
| `revoke(hash)` | Deletes the key immediately. |

Redis API key lookups fail closed (`503` on Redis outage). Records use `format: 3` (`{"format":3,"id":…,"principalId":…,
"tenantId":…,"app":…|null,"roles":[…]|null,"expiresAt":…|null,"enabled":…}`); any other format returns `503` (migrate
older records with `cosec-migrate api-keys`, see
[Upgrading](../operations/upgrading.md#api-keys-narrow-and-memberships-decide)).

**Custom store:** declare a non-blocking `ApiKeyReader` bean (throwing on read failure). Startup fails if API keys are
enabled with neither a built-in store nor an `ApiKeyReader`.

## Tenants

`TokenSubject.tenant` populates `tenantId` (omitted = default tenant `(0)`). Invalid `tenantId` claims (non-string,
empty/blank, `*`, containing `:`, `/`, control characters, or > 128 characters) are `token-invalid` and refused by
`JwtTokenConverter`; API keys with invalid tenant ids fail to load (`503`). Conditions read `subject.tenant` or
`scope.tenant`. See [Tenant isolation](../guide/security-model.md#tenant-isolation) for isolation guarantees.

### Switching tenant and app

For two-step sign-in (authenticate first, then pick tenant and app) or switching tenant/app later, register
`SwitchTenantAuthentication` with `TokenVerifier`, `TokenFamilies`, `TokenRevocation`, your `SwitchTenantCredentials`
class, and a `TenantSwitch` callback returning `TenantMembership` (or `TenantMembership.fromProvider()`):

```kotlin
class SelectTenant(
    override val targetTenantId: String,
    override val targetAppId: String?,
    override val context: SecurityContext,
    override val accessToken: String,
    override val refreshToken: String,
) : SwitchTenantCredentials

@Bean
fun selectTenantAuthentication(
    tokenVerifier: TokenVerifier,
    families: TokenFamilies,
    revocation: TokenRevocation,
    members: Members,
    devices: TrustedDevices,
) = SwitchTenantAuthentication(tokenVerifier, families, revocation, SelectTenant::class.java) { credentials ->
    val app = requireNotNull(credentials.targetAppId) { "Name the app to work in." }
    val member = requireNotNull(members.find(credentials.context.principal.id, credentials.targetTenantId, app)) {
        "Not a member of this tenant's $app."
    }
    require(devices.trusts(credentials.context.principal.id, credentials.context.deviceId)) {
        "Sign in again on this device."
    }
    TenantMembership(roles = member.rolesIn(app), app = app)
}

@PostMapping("/auth/select/{tenant}/{app}")
suspend fun select(
    @PathVariable tenant: String,
    @PathVariable app: String,
    @RequestBody pair: CompositeToken,
    security: SecurityContext,
): CompositeToken =
    authentication.authenticateAsToken(SelectTenant(tenant, app, security, pair.accessToken, pair.refreshToken))
```

The request sends the current access token in `Authorization` and the full pair (`{"accessToken": "...",
"refreshToken": "..."}`) in the body. Read the device from `context.deviceId` (already validated by CoSec). On WebFlux,
read `exchange.requireSecurityContext()` instead of the Spring MVC parameter.

Key semantics:

- **Fresh tenant membership & app control:** the new token carries only the target tenant and the `TenantMembership`
  returned by your callback (no roles, policies, or attributes leak from the previous tenant). Its app is
  `TenantMembership.app` (falling back to the previous token's app if omitted); `targetAppId` is only a client hint.
- **Root session binding:** the switched session records its root login session and preserves the original `auth_time`
  (so the user does not extend login lifetime). Every refresh or further switch checks and refreshes the root's TTL; if
  the root login ends or is revoked, switched sessions fail with `401 token-revoked` at their next refresh or switch
  (existing access tokens live until `exp`). Custom `TokenFamilyStore` beans must persist `TokenFamily.root`.
- **Logging out a switched session ends the root login:** revoking a switched session (via the served logout route or
  `TokenRevoker.revoke`) conditionally revokes the root first, then the switched session, then records `jti`. If any
  step fails, it returns `503` (`SessionStoreUnavailableException`) so the client retries cleanly—never reporting
  success while the root login survives. (If the switched session was already evicted from the 64-session cap, its root
  cannot be located.) To terminate all sessions across all tenants, call
  [`revokeSubject`](#revoking-every-token-of-a-principal) in each target tenant.
- **Strict live-session verification before your callback:** `context` must come from CoSec's pipeline for a CoSec JWT
  session (API keys cannot switch → `token-invalid`), and the body pair must match the request's access token and pass
  refresh-grade checks:
  - Revocations are checked strictly (`RevocationUnavailableException` / `SessionStoreUnavailableException` → `503`,
    even if the request itself bypassed an unavailable revocation store).
  - The session must still be live (`TokenRevokedException` → `401 token-revoked`; expired lifetime →
    `TokenExpiredException` → `401 token-expired`).
  - The pair must be the current generation or within rotation leeway (older pairs revoke the session as replay).
    Switching does not advance the source session.
- **Behind a gateway:** services in `gateway` mode can host tenant switching by setting `cosec.jwt.enabled=true` with
  the gateway's `cosec.jwt.secret`, `cosec.jwt.algorithm`, Redis, and `cosec.key-prefix`
  ([Services behind the gateway](./web.md#services-behind-the-gateway)).

**Testing a switch.** Use `PermittedRequest.withToken` (`cosec-testkit`) to build a real pipeline `SecurityContext`
backed by the same in-memory `TokenFamilies`:

```kotlin
class SelectTenantTest {
    private val signing = JwtSigning.hmac256("test-secret-test-secret-test-secret")
    private val verifier = JwtTokenVerifier(signing)
    private val families = TokenFamilies(InMemoryTokenFamilyStore())
    private val revocation = TokenRevocation(RevocationReader.NONE)
    private val members = testMembers() // your own directory, alice a clerk of globex's order
    private val devices = testDevices() // alice trusts her "phone"
    private val login = TokenCompositeAuthentication.of(
        listOf(
            passwordAuthentication,
            SelectTenantConfiguration().selectTenantAuthentication(verifier, families, revocation, members, devices),
        ),
        JwtTokenConverter(IdGenerator { UUID.randomUUID().toString() }, signing),
        families,
    )

    @Test
    fun `a member of globex switches into it with the app she has there`() = runTest {
        val pair = login.authenticateAsToken(PasswordCredentials("alice", "secret"))
        val request = PermittedRequest.withToken(
            pair.accessToken,
            verifier,
            RevocationReader.NONE,
            headers = mapOf("CoSec-Device-Id" to listOf("phone")),
        )

        val switched = login.authenticateAsToken(
            SelectTenant("globex", "order", request, pair.accessToken, pair.refreshToken),
        )

        val token = verifier.verify(switched.accessToken)
        token.tenant.assert().isEqualTo("globex")
        token.app.assert().isEqualTo("order")
    }
}
```

`withToken` validates `headers` with CoSec's real parameter rules (rejecting `Authorization`, `X-API-Key`,
`CoSec-Identity`, or conflicting `CoSec-Device-Id` values). To test authorization decisions, use `PipelineFixture` and
[`PolicyTestKit`](../policies/testing.md).

## Apps

A credential belongs to one app: a token's `aud` (`TokenSubject.app`) or an API key's `app`. **Clients never declare the
app.** `ScopeResolver` matches the credential's app against the host's app (`cosec.authorization.scope.app-id`, or route
metadata `cosec-app-id` on a gateway):

| Host's app | Credential's app | Result |
|---|---|---|
| `order` | `order` | Request evaluated in `order` |
| `order` | `billing` | Rejected (`403` `scope-rejected`) |
| `order` | none | Rejected (`403` `scope-rejected`) |
| none | `order` | Request evaluated in `order` |
| none | none | No app; no app document is read |

Anonymous requests inherit the host's app. Multi-app logins issue one token per app with only that app's roles; refresh
preserves the app; tokens operating the control plane target `cosec.control.app-id`. Multi-valued, non-string, or
malformed `aud` claims (blank, `*`, `:`, `/`, control chars, or > 128 chars) are `token-invalid`.

**Shared role namespace with `MembershipProvider`:** because `MembershipProvider` is queried by `(tenant, principal)`
without an app (including for all API keys), a provider role named `admin` applies in every app that defines `admin`.
Prefix roles (e.g., `wms.admin`, `pos.admin`) when apps share principals and a provider.

**Privileged platform tenant `(platform)`:** only `(platform)` principals can hold `cosec:root` via break-glass or
manage platform/app documents in the control plane ([Break-glass](../guide/security-model.md#break-glass)). Never let
user-controlled input choose `(platform)`.

## Social login

With `cosec-social`, `SocialAuthentication` integrates [JustAuth](https://github.com/justauth/JustAuth) providers
configured under `cosec.authentication.login.social.registration.<name>` (`type`, client id, secret, redirect URI;
[Configuration](../operations/configuration.md)). Custom non-JustAuth providers are not a public SPI.

1. **Start sign-in (`socialAuthentication.authorize("<name>")`):** suspending call returning `SocialAuthorization(url,
   binding)`. Both OAuth `state` and `binding` are 128 random bits from `SecureRandom` (never `IdGenerator`). Set the
   binding cookie via `Set-Cookie: <authorization.setCookie(path)>` (`cosec_oauth_binding`,
   `HttpOnly; Secure; SameSite=Lax`, 3-minute TTL scoped to the callback path) and redirect to `url`. CoSec stores
   `state` + `SHA-256(binding)` in Redis for 3 minutes via `cosec-cocache`'s non-blocking client (or custom
   `SocialStateStore` + JustAuth `AuthStateCache`).
   - Concurrency is bounded to 64 in-flight starts per provider, and total Redis state memory to 1/64 of reported Redis
     memory at 512 bytes per sign-in ([Storage](../operations/storage.md#redis-keys)); excess starts throw
     `SocialAuthenticationException` immediately (answer `429` or `503`; memory-cap refusals log `WARN` at most once
     per minute). Rate-limit start routes at your edge.
2. **Handle callback:** bind callback query parameters (`code`, `state`, …) into
   `JustAuthCredentials("<name>", bindingCookieOrEmpty)` and pass to `TokenCompositeAuthentication.authenticateAsToken`.
   CoSec atomically consumes `state` from Redis (`GETDEL`) before contacting the provider and verifies the binding hash
   in constant time—defeating login CSRF (`ignore-check-state: true` fails startup). Callback completions are bounded
   per provider to 64 in-flight across a dedicated 16-thread dispatcher (separate from start threads; excess throws
   `SocialAuthenticationException`); rate-limit both start and callback routes by IP
   ([Rate limiting](../policies/rate-limiting.md)).
3. **Map principal (`SocialUserPrincipalConverter`):** the default `DirectSocialUserPrincipalConverter` issues for
   `cosec.authorization.scope.app-id` (or none) with principal id `<providerUserId>@<name>`, attributes
   `cosec_oauth_provider` and `cosec_oauth_user_id`, and **no roles, policies, or tenant** (mutable provider profile
   fields like name/email are intentionally excluded from signed claims). Declare your own
   `SocialUserPrincipalConverter` bean to map to local accounts and roles. Only provider user id is mandatory (missing
   username defaults to user id, gender to `UNKNOWN`, `rawInfo` to empty; missing user id throws
   `SocialAuthenticationException`).

Blocking JustAuth I/O runs on each provider's isolated 16-thread dispatcher while Redis state calls suspend
non-blockingly, so calling `authorize` or callback authentication from an event loop is safe, slow providers isolate
failure, and request cancellation interrupts the call.

## Behind a gateway

A service behind a CoSec gateway chooses between trusting the gateway or re-enforcing independently (never trusting an
unverified token):

- **Trust forwarded identity (`cosec.pipeline.mode=gateway`):** the gateway verifies credentials, checks revocation, and
  forwards `CoSec-Identity`. The service needs no secret, documents, or Redis unless it issues tokens (set
  `cosec.jwt.enabled=true` with shared secret/stores). Must be reachable only from the gateway
  ([Services behind the gateway](./web.md#services-behind-the-gateway)).
- **Enforce independently (default `enforce`):** enable `cosec.gateway.identity.forward-authorization=true` on the
  gateway so accepted credentials are forwarded to identity-eligible routes
  ([Forwarding the identity](./web.md#forwarding-the-identity)). Share `cosec.jwt.secret`, `cosec.jwt.algorithm`, Redis,
  and `cosec.key-prefix` with the gateway; set each service's `cosec.authorization.scope.app-id` and
  `cosec.authorization.remote-ip.max-trusted-index` (counting the gateway;
  [Trust boundaries](../guide/security-model.md#trust-boundaries)). The gateway forwards `CoSec-Request-Id` so audit
  records correlate.

**Next:** ask for decisions from your own code, in [Checks in code](./checks.md).
