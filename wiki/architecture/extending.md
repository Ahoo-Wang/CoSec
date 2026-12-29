---
title: "Extending CoSec"
description: "Plug your own authenticators, membership sources, attribute providers, decision listeners, rate limiters, stores and route maps into the 8.x pipeline."
---

# Extending CoSec

For developers who need behavior CoSec does not ship. This page lists every extension point of the 8.x pipeline and
control plane, what each must guarantee, and how the starter wires it. These guarantees come from the
[architecture invariants](./overview.md#invariants): an extension that blocks a thread or hides a failure weakens every
decision.

## Extension points

With the starter, extend CoSec by declaring a Spring bean: some extension points collect every bean of their type; the
rest accept a single bean replacing the starter's default (`@ConditionalOnMissingBean`). Without Spring, build a
`Pipeline` via `Pipeline.builder(authenticator, store)` (`memberships`, `attributes`, `listener`, `rateLimiter`, `ids`)
and call `awaitDocuments()` before serving requests. The builder is `@ExperimentalCoSecApi`
([Stability levels](#stability-levels)); tests obtain a real pipeline from `PipelineFixture` (`cosec-testkit`).

Extension points are implemented in Kotlin. Data-plane ports `suspend` and use value-class ids (`TenantId`, `AppId`,
`PrincipalId`), producing mangled JVM method names (`memberships-hPxUw84`) that Java cannot declare. A Java application
configures the starter, reads the caller, and checks permissions with `checkMono` (WebFlux) or `checkBlocking`
(WebMvc), while writing SPI implementations in Kotlin. Durations, instants and clocks in public and SPI signatures are
always `java.time` (`KotlinTimeSignatureTest`).

| Extension point | Module, package | Implement it to | The starter takes |
|---|---|---|---|
| `Authenticator` | `cosec-spi`, `spi.authn` | Accept another credential format, or replace token and API key authentication. | one bean, replacing the built-in composite |
| `TokenVerifier` | `cosec-spi`, `spi.token` | Verify access and refresh tokens in another format or signing scheme (pure computation, no I/O). | one bean, replacing `JwtTokenVerifier` |
| `TokenStore`, `RevocationReader` | `cosec-spi`, `spi.token` | Store and check revoked tokens outside Redis. | one bean of each, replacing `CoCacheTokenStore` and its reader |
| `TokenFamilyStore` | `cosec-spi`, `spi.token` | Store refresh-token sessions outside Redis. | one bean, replacing `CoCacheTokenFamilyStore` |
| `TokenRevoker` | `cosec-spi`, `spi.token` | Customize token logout and subject-wide revocation. | one bean, replacing `StoreTokenRevoker` |
| `ApiKeyReader` | `cosec-spi`, `spi.apikey` | Look up API keys outside memory or Redis. | one bean |
| `MembershipProvider` | `cosec-spi`, `spi.membership` | Supply roles and attached policies for API keys and provider-marked tokens, and report active/unknown status. | one bean; required with API keys |
| `MembershipLoader` | `cosec-cocache`, `cocache` | Load memberships cached strictly in each instance's memory by `CoCacheMembershipProvider` (never in Redis). | one bean, wrapped when no `MembershipProvider` bean exists |
| `AttributeProvider` | `cosec-spi`, `spi.attribute` | Supply external attributes (`ext.<provider>.<name>`) to conditions. | every bean |
| `AuditEventSink` | `cosec-spi`, `spi.audit` | Receive the flat audit record of each decision. | every bean, as a `BEST_EFFORT` listener |
| `RateLimiter` | `cosec-spi`, `spi.ratelimit` | Count rate-limit permits outside Redis or local memory. | one bean, replacing the built-in limiter |
| `SnapshotDocumentStore` | `cosec-spi`, `spi.snapshot` | Store policy documents outside Redis. `@ExperimentalCoSecApi` in 8.x (batched/store-wide conditional reads planned). | one bean, without `cosec-cocache` |
| `IdGenerator` | `cosec-spi`, `spi.id` | Generate request, token and change ids (`cosec-cosid` adapts CosId 5). | one bean, replacing `RandomIdGenerator` |
| `SocialStateStore` | `cosec-spi`, `spi.social` | Store single-use OAuth states outside Redis (`put` with binding hash, atomic `take`, both suspending). `InMemorySocialStateStore` ships for tests and single instances. | one bean, replacing `RedisSocialStateStore` |
| `Authentication` | `cosec-login`, `login` | Verify a login credential type and describe its token subject; throw to refuse. | every bean, by supported credential type |
| `TenantSwitch` | `cosec-login`, `login.token` | Resolve memberships and target app when switching tenant/app ([Switching tenant and app](../integration/authentication.md#switching-tenant-and-app)); throw to refuse. | none: declare `SwitchTenantAuthentication(tokenVerifier, tokenFamilies, tokenRevocation, YourCredentials::class.java, yourSwitch)` as an `Authentication` bean |
| `MembershipRefresh` | `cosec-login`, `login.token` | Refresh a user's memberships on token refresh ([Refreshing tokens](../integration/authentication.md#refreshing-tokens)). Throw `TokenVerificationException` (`401`) to refuse; other errors → `500`; `null` keeps current claims. | none: pass to `RefreshTokenAuthentication`; the starter's refresh route takes a `MembershipRefresh<RefreshTokenCredentials>` bean, or fails startup unless `cosec.jwt.session.memberships-on-refresh=from-token` is set |
| `TokenConverter` | `cosec-login`, `login.token` | Issue tokens in another format. | one bean, replacing `JwtTokenConverter` |
| `SocialUserPrincipalConverter` | `cosec-social`, `social` | Convert a social provider's user into your principal. | one bean, replacing `DirectSocialUserPrincipalConverter` |
| `BlacklistSource` | `cosec-runtime`, `runtime.attribute` | Report blocked principals, client IPs and devices. | one bean, wrapped in `BlacklistAttributeProvider` |
| `DecisionListener` | `cosec-runtime`, `runtime.event` | Observe every decision (audit, alerting, analytics). | every bean |
| `BridgeContextContributor` | `cosec-runtime`, `runtime.event` | Propagate thread-local context (logging, tracing) into the coroutine pipeline. | every bean |
| `ProblemRenderer` | `cosec-runtime`, `runtime.http` | Render refusal bodies in your framework's problem catalog ([Problem renderer](#problem-renderer)). | one bean, replacing CoSec's body (two fail startup) |
| `Headers`, `Cookies` | `cosec-runtime`, `runtime.http` | Provide request headers and cookies from a custom transport ([Pipeline outside the adapters](#pipeline-outside-the-adapters)). | none: passed in `HttpFacts` to `Pipeline.evaluate` |
| `ChangeListener` | `cosec-control`, `control.audit` | Observe or gate control-plane changes. | every bean, with `cosec-control` |
| Route maps | `cosec-document`, `document.route` | Map HTTP routes to `service:verb` actions and typed resources. | `cosec.authorization.routes.location` |

All packages live under `me.ahoo.cosec`. Ports needing only model and contract types live in `cosec-spi` (alongside
in-memory implementations `InMemorySnapshotDocumentStore`, `InMemoryMembershipProvider`, `InMemoryApiKeyStore`);
layer-specific ports (`DecisionListener`, `ChangeListener`) live in their layer. Control-plane storage (`ControlStore`
and `spi.shadow` ports) is `@InternalCoSecApi`, not an extension point ([Control store](#control-store)).

Every interface in the table carries `@CoSecSpi`, enforced by `SpiMarkerTest`.

The web adapters call `RequestGate` (`Pipeline` in enforce mode, `IdentityGate` in `gateway` mode). `RequestGate` is
not an extension point (`@SubclassOptInRequired(InternalCoSecApi::class)`) so no custom gate can bypass `StatusMapping`.
In the starter's login layer, `CompositeAuthentication` (`@Primary`) and `TokenCompositeAuthentication` also back off
for user-declared beans; control-plane authorization beans are intentionally non-replaceable and fail startup if
duplicated.

To add SPI beans — or Spring Cloud Gateway extensions such as custom `GatewayFilter` or
`ReactorServiceInstanceLoadBalancer` beans — to the pre-built `cosec-gateway-server` image without rebuilding it, mount
extension jars via [External plugins](../operations/deployment.md#external-plugins). Gateway extensions follow the
[filter order](../integration/web.md#filter-order) and read the verified `SecurityContext` as documented in
[Accessing the security context](../integration/web.md#accessing-the-security-context).

## Pipeline outside the adapters

A custom transport (internal port, WebSocket handshake, custom server) reads the request into `HttpFacts` and calls
`Pipeline.evaluate`. A refused `Outcome` carries `status`, `headers` and a `problem` encoded with `ProblemEncoder`; a
permitted one (`proceed`) exposes `Outcome.security?.securityContext`, the only `SecurityContext` accepted by
`AuthorizationChecker` ([Checks in code](../integration/checks.md)):

```kotlin
pipeline.evaluate(facts).use { outcome ->
    if (!outcome.proceed) {
        return respond(outcome.status, outcome.headers, outcome.problem?.let(ProblemEncoder::encode))
    }
    val security: SecurityContext = checkNotNull(outcome.security).securityContext
    val mayCancel = AuthorizationChecker(pipeline).check(security, "order:cancel", "order/42")
    handle(security, mayCancel)
} // the request has ended: further checks of `security` return false
```

Closing `Outcome` ends the request: every subsequent check against its `SecurityContext` returns `false`, matching web
adapter behavior. For responses that outlive the handler (streams, WebSocket sessions), close `Outcome` in the
connection/stream completion callback rather than on handler return:

```kotlin
val outcome = pipeline.evaluate(facts)
connection.onClose { outcome.close() } // completion, failure and cancellation alike
```

Closing a refused `Outcome` or closing twice is a no-op; CoSec's web adapters close their own requests automatically.
`Pipeline.evaluate`, `Outcome`, `HttpFacts`, `Headers`, `Cookies`, `ProblemEncoder` and `RequestSecurity` are stable;
building a `Pipeline` without Spring is experimental ([Stability levels](#stability-levels)). Running the pipeline on
a custom port is the right way to verify tokens there — calling `TokenVerifier` directly skips revocation checks
([Verifying a token outside the pipeline](../integration/authentication.md#verifying-a-token-outside-the-pipeline)).

## Stability levels

Every public declaration in a published module has one of four stability levels (`me.ahoo.cosec.annotations`):

| Marker | Promise | Usage |
|---|---|---|
| none | Stable. From 8.0 GA onward, breaking changes happen only in major releases. | Use directly. |
| `@CoSecSpi` | Interface applications implement (the extension points above). Stable; new members in minor releases carry default implementations. | Implement it. |
| `@ExperimentalCoSecApi` | Public, but may change or be removed in minor releases (documented in release notes). In 8.x: Spring-free pipeline building (`Pipeline.builder`, `PipelineBuilder`, `PipelineSettings`, `SnapshotSettings`, `IdentityForwardingSettings`, `Pipeline.behindGateway`, `GatewayIdentitySettings`, `awaitDocuments`); `SnapshotDocumentStore`; testkit policy/pipeline APIs (`PolicyTestKit`, `PipelineFixture`, `AttributeRequests`, `EngineOutcome`, `RequestFacts`); `cosec-control-sdk` (`ControlService`, `ControlClient`, `ControlCaller`, `ControlRefusedException`) and `HttpControlService`; evaluation trace (`me.ahoo.cosec.engine.trace`, `DecisionEvent.evaluationTrace`). | Opt in with `@OptIn(ExperimentalCoSecApi::class)`. |
| `@InternalCoSecApi` | Public only for cross-module calls inside CoSec; no stability promise (for example, `ControlStore`, `control.change.*` except `ChangeEvent` values, `CoCacheControlStore`, `spi.shadow`, `CoCacheShadowReports`, `JustAuthProvider`). | Never use (error-level opt-in, restricted to CoSec sources). |

Key stable APIs needing no opt-in: the adapter contract (`RequestGate` for callers, `HttpFacts`, `Headers`, `Cookies`,
`Outcome`, `Problem`, `ProblemEncoder`, `ProblemRenderer`, `RequestSecurity`, `Pipeline.evaluate`); testkit request
contexts (`PermittedRequest`, testkit `IdentityHeader`, `CoSecTestBindings`); `document.identity.IdentityHeader`; and
change events (`ChangeListener`, `ChangeEvent` and its value types).

Every published library module except `cosec-migrate` stores its public ABI in `api/<project>.api` (`checkKotlinAbi`
enforces it; `@InternalCoSecApi` is omitted, `@ExperimentalCoSecApi` is included for review visibility). Update an ABI
dump intentionally with:

```bash
./gradlew :spi:updateKotlinAbi
```

Removing or changing a stable line requires `!` in the PR title
([`CONTRIBUTING.md`](https://github.com/Ahoo-Wang/CoSec/blob/main/CONTRIBUTING.md#3-commits-and-pull-request-titles));
changing `@ExperimentalCoSecApi` lines needs no `!` but must be called out in the PR description.

### Sets that grow

Treat these types as open sets — always include an `else` branch in `when` expressions and accept unknown values in
listeners, log readers and consumers:

| Set | May grow by |
|---|---|
| `AuthnResult.RejectReason` | new credential rejection reasons |
| `ProblemType` | new problem types (for example, `413` or `415`) |
| `Obligation` | new post-Permit obligation kinds |
| `Cause` | new `Indeterminate` causes |
| `ChangeEvent.Kind` | new control-plane lifecycle event kinds |
| `OutcomeSummary.Reason` | new outcome reasons (such as new obligation refusals) |
| `DecisionEvent.Kind` | new request-termination kinds |
| `StatementRef`, `BindingRef` | new deciding rule or binding sources |
| `AuditDecision`, `AuditReasonCode`, `AuditEventKind`, `AuditVia` | new values mirroring the sets above |
| `Escalation.Reason` | new escalation reasons (older readers map unknown values to `UNKNOWN`) |

Public `data class` types are restricted to fixed-shape values (`PublicApiStabilityTest.REVIEWED_VALUES`); extensible
types (`Decision`, `Cause`, `Obligation`, `ViewVersion`, `ChangeEvent` values) are plain final classes so new fields
are added via secondary constructors without breaking `copy` or destructuring.

## Rules every extension follows

Data-plane SPIs run on the request path (often on a Netty event loop); login contracts run on your login endpoints:

- **Never block the calling thread.** SPIs are `suspend` functions (`SnapshotDocumentStore` returns
  `CompletableFuture`). Wrap blocking clients (JDBC, blocking HTTP) with `runInterruptible(myDispatcher) { ... }` on a
  dedicated bounded dispatcher (`Dispatchers.IO.limitedParallelism(n)` or your own executor, as `JustAuthProvider`
  does) — never bare `Dispatchers.IO`.
- **Stop when cancelled.** Timeouts are cooperative: the pipeline cancels the coroutine and waits for it to return
  before answering `503`. `withContext` cannot interrupt blocking I/O; use `runInterruptible` plus client-level query
  and socket timeouts.
- **Report failures by throwing.** Never return "empty" or "not revoked" on lookup failure — that can turn a Deny into
  a Permit. Thrown exceptions and timeouts become `Indeterminate` (`503` unless a DENY matches).
- **Return well-formed, non-blank ids.** No id (principal, tenant, credential, role, space, policy) may contain an
  unpaired UTF-16 surrogate (which would collide as `?` in Redis keys), and principal ids must never be blank
  (`AuthenticatedPrincipal`, `ApiKey` and `PrincipalId` reject invalid ids with exceptions → `503`). Return `Rejected`
  when a credential names no principal. Ids are never trimmed (`" alice "` is distinct from `"alice"`). Use
  `Identifiers.isWellFormed` and `Identifiers.printable` (`cosec-model`).
- **Never swallow cancellation.** Always rethrow `CancellationException` and avoid `runCatching` around suspending
  calls.
- **Keep hot calls cheap.** Each call has a stage budget within `cosec.pipeline.timeout`; non-suspending local hits
  incur no thread switch or timer.

## Authenticators

`Authenticator` turns `Credentials` (`token`, `apiKey`) into an `AuthnResult`:

| Result | When | Effect |
|---|---|---|
| `Authenticated(principal, method)` | Valid credential. | Evaluated as `principal`; `method` (`Identity.Method`: `JWT`, `API_KEY` or custom) goes to audit. |
| `Anonymous` | No credential. | Evaluated as anonymous. |
| `Rejected(reason)` | Invalid, expired or revoked credential. | Evaluated as anonymous; Deny answers `401` with `reason`. |
| `Unavailable(cause)` | Dependency failed. | `503` (same for thrown exceptions). |

`AuthenticatedPrincipal` carries `id`, `tenant`, `app` ([Apps](../integration/authentication.md#apps), optional),
membership source, `attributes` (`subject.attributes.<name>`) and `credential`. Do not mutate the attributes map after
handing it over; store only immutable values (strings, booleans, numbers, immutable lists/maps). `credential`
(`Identity.Credential`: `method`, `kind`, `id`, `expiresAt` — never the secret) is what gateways forward: without it, a
permitted request is not forwarded as authenticated; without `expiresAt`, the gateway answers `500`.

**Credential kind, workloads, approvals and break-glass:**

- Every `Identity.Credential` requires `Kind.PERSON` or `Kind.WORKLOAD` (no default). `method` (such as
  `Identity.Method("ldap")` or `Identity.Method("oauth-client")`) is an audit label only and never decides trust.
- `WORKLOAD` credentials (including `API_KEY`, `SERVICE` — which reject `Kind.PERSON` with `IllegalArgumentException`
  — and principals with no credential) can never approve changes, act as control-plane trust root, or use break-glass.
  Mark machine clients (client credentials, mTLS, service accounts) as `Kind.WORKLOAD`, and never grant them
  `cosec:approve` or `cosec:platform-admin`.
- [Break-glass](../guide/security-model.md#break-glass) applies strictly to `Kind.PERSON` tokens verified by CoSec's
  `JwtTokenVerifier` through `TokenAuthenticator`. `Identity.Method.JWT` is reserved: constructing an
  `AuthenticatedPrincipal` with `JWT` throws `IllegalArgumentException` (`503`).
- Control-plane approvals record `credential.id` (approvals without one do not count). Principals built by custom
  authenticators lack `issuedAt`, so any `subjectRevokedBefore` invalidates their approvals.

An authenticator receives the token (from `Authorization`, plus query/cookie when `cosec.pipeline.allow-query-token` or
`allow-cookie-token` is enabled) and API key (`cosec.pipeline.api-key-header`).

The starter wires `CompositeAuthenticator` (`ApiKeyAuthenticator` when `cosec.api-key.enabled` and an API key is
present, else JWT `TokenAuthenticator`). **Declaring your own `Authenticator` bean replaces the entire composite and
bypasses `cosec.authentication.revocation.*` wiring.** `TokenAuthenticator` requires `acceptUnavailableRevocations`
explicitly (no default) and defaults skew to 5 s. To support an extra token format while preserving built-in JWT, API
key and revocation settings, compose and delegate:

```kotlin
@Bean
fun cosecAuthenticator(
    signing: JwtSigning,                       // starter's signing key from cosec.jwt
    verifier: ObjectProvider<TokenVerifier>,   // custom TokenVerifier if registered
    tokenStore: TokenStore,                    // cosec-cocache store whose `reader` checks revocations
    unchecked: UncheckedRevocations,           // counter for tokens accepted while revocation store is down
    keys: ApiKeyReader,                        // Redis reader, or InMemoryApiKeyStore.reader
    @Value("\${cosec.authentication.revocation.skew:5s}") skew: Duration,
    @Value("\${cosec.authentication.revocation.fail-closed:false}") failClosed: Boolean,
): Authenticator {
    val builtIn = CompositeAuthenticator(
        TokenAuthenticator(
            verifier.getIfAvailable { JwtTokenVerifier(signing, skew) },
            (tokenStore as CoCacheTokenStore).reader,   // or your own RevocationReader bean
            acceptUnavailableRevocations = !failClosed,  // required: honors operator fail-closed setting
            revocationSkew = skew,
            unchecked = unchecked,
        ),
        ApiKeyAuthenticator(keys),
    )
    val sessions = SessionTokenAuthenticator() // custom Authenticator for "Session ..." tokens
    return Authenticator { credentials ->
        if (credentials.token?.startsWith("Session ") == true) {
            sessions.authenticate(credentials)
        } else {
            builtIn.authenticate(credentials)
        }
    }
}
```

Keep all three revocation settings wired: hardcoding `acceptUnavailableRevocations = true` silently overrides an
operator's `fail-closed: true` choice ([documented exceptions](../guide/security-model.md#the-two-documented-exceptions)).

**Custom `TokenVerifier` rules:**

- Pure computation only (no I/O or blocking). Revocation is never checked here — `TokenAuthenticator`,
  `RefreshTokenAuthentication` and `TokenRevoker` check it via `TokenRevocation` and `RevocationReader`.
- Return an immutable `VerifiedToken` (`me.ahoo.cosec.spi.token`) with required `kind` (default to `WORKLOAD` when the
  token does not prove a person; CoSec's verifier reads `cosec.kind`, treating anything other than `person` as
  `WORKLOAD`). Invalid claims (id starting with `(`, blank subject, empty tenant, unpaired surrogate, invalid app)
  throw `TokenVerificationException`.
- Reject tokens with an `act` delegation claim: throw `DelegationUnsupportedException` (or return
  `AuthnResult.Rejected(DELEGATION_UNSUPPORTED)` from a custom `Authenticator`).
- Enforce JWS `crit` (RFC 7515 §4.1.11) after verifying the signature: throw `TokenNotUnderstoodException` (`503`
  `unavailable`, preserving the client's session) for unknown critical header parameters, and
  `TokenVerificationException` (`401`) for malformed `crit`. Note that `java-jwt` ignores `crit`; wrap libraries that
  reject `crit` with their own exception into `TokenNotUnderstoodException`, and map it to `503` on custom refresh or
  logout endpoints too. CoSec's own verifier understands no critical parameters in 8.x.

See [Authentication](../integration/authentication.md) for user-facing token and claim semantics.

## Credentials and revocation

| Extension point | Contract |
|---|---|
| `TokenStore` | Write side of revocation, called by `TokenRevoker` (never directly by app code): `revoke(tokenId, ttl)` takes `jti` (`VerifiedToken.id`), never the raw token string, and `revokeSubject(tenant, principal, issuedBefore, ttl)` revokes all tokens issued before a timestamp. Both suspend and must not block. Entries must outlive the refresh token they revoke. Throw from `revokeSubject` if subject-wide revocation is unsupported. |
| `TokenFamilyStore` | Refresh-token sessions ([Sessions](../integration/authentication.md#sessions)): `create`, `read`, and compare-and-swap `replace` (atomic across instances). Used only on login, refresh and logout; throw on read failure or unconfirmed write. `expiresAt` is an upper bound (entries may expire once refresh validity lapses). Keep the most recent `TokenFamilyStore.SESSIONS_PER_PRINCIPAL` (64) sessions per `(tenant, principal)` by evicting the earliest on `create`. Always persist `root` so switched sessions remain tied to their login session. |
| `RevocationReader` | Read side called on every authenticated request: suspending `isRevoked(tokenId)` and `subjectRevokedBefore(tenant, principal)`. Bound each read yourself and throw `RevocationUnavailableException` on timeout/unavailability — CoSec applies only the authentication timeout (20 % of `cosec.pipeline.timeout`), which always returns `503` regardless of `fail-closed`. CoSec's own reader budgets 30 % of the authentication timeout per read. |
| `ApiKeyReader` | Suspending `findByHash(hash): ApiKey?`. Return `null` for unknown keys; throw on lookup failure (`503`). |

With `cosec-cocache`, the starter wires `CoCacheTokenStore` and its reader. Without it, JWT requires custom
`TokenStore` and `RevocationReader` beans (or `cosec.jwt.enabled=false`). Registering `RevocationReader.NONE`
explicitly disables revocation checks.

`RevocationReader` throws `RevocationUnavailableException` (never "not revoked") when its store is unreachable; callers
decide how to handle it (`TokenAuthenticator` allows request verification unless `fail-closed: true`; refresh fails;
any other exception answers `503`; [Security model](../guide/security-model.md#the-two-documented-exceptions)).

## Memberships

Tokens carry roles and attached policies as claims, or carry a provider marker when they change often or exceed token
size; API keys always use `MembershipProvider`:

```kotlin
fun interface MembershipProvider {
    suspend fun memberships(tenant: TenantId, principal: PrincipalId): MembershipAnswer
}
```

- Return `MembershipAnswer.Known(Memberships(Memberships.Source.PROVIDER, roles, attachments))` with roles keyed by
  space (`SpaceId.DEFAULT` for default space) and attachments in order.
- Return `MembershipAnswer.Unknown` for unknown principals, and `active = false` for deactivated ones (both reject the
  credential as `token-invalid`). Never return empty memberships for an unknown principal — that would keep its API
  keys valid.
- Throw on lookup failure. Failure, timeout (10 % of `cosec.pipeline.timeout`) or a missing provider answers `503`,
  never "no roles" (which would skip role-bound DENYs).
- Return the principal's full memberships; `MembershipResolver` applies any API key role cap afterwards.

`InMemoryMembershipProvider` (`cosec-spi`) is for tests. `CoCacheMembershipProvider` (`cosec-cocache`) caches
`MembershipLoader` results strictly in each instance's memory (never Redis), does not cache `Unknown`, fails loads
exceeding the membership timeout (10 % of `cosec.pipeline.timeout`), and exposes `invalidate`. Declare either a
`MembershipProvider` or a `MembershipLoader` bean (required when API keys are enabled).

## External attributes

Conditions read request, principal and scope attributes directly; everything else comes from `AttributeProvider` beans:

```kotlin
@Component
class DirectoryAttributeProvider(private val directory: DirectoryClient) : AttributeProvider {
    override val attributes = listOf(AttributeDeclaration("ext.directory.department", AttributeType.STRING))

    override val timeout: Duration = Duration.ofMillis(200) // java.time; null uses 6 % of cosec.pipeline.timeout

    override suspend fun fetch(request: AttributeRequest, names: Set<String>): Map<String, Any> {
        if (!request.subject.authenticated) {
            return emptyMap() // absent: comparisons evaluate to false
        }
        val department = directory.departmentOf(request.tenant.value, request.subject.id) // suspends, throws on failure
        return if (department == null) emptyMap() else mapOf("ext.directory.department" to department)
    }
}
```

```json
{ "eq": ["ext.directory.department", "finance"] }
```

- **Declarations:** declare every `ext.<provider>.<name>` path once across all providers with type `STRING`, `BOOL`,
  `STRING_SET` or `IP`. Policies referencing undeclared paths fail compilation. Platform documents may also declare
  the catalog.
- **Consistency across hosts:** register identical providers on the control-plane host and every data-plane instance;
  a missing provider on any instance causes `CANDIDATE_ERROR` and blocks shadow windows
  ([Deployment](../operations/deployment.md#before-the-first-request)).
- **Return values:** return `String`, `Boolean`, `Set<String>` or `IpAddress` (`cosec-model`, `IpAddress.parse`).
  Omitted keys are *absent*; wrong types, thrown exceptions or timeouts make requested paths *unavailable*, handled per
  statement `onMissing` ([Policy language](../policies/language.md)).
- **Stages:** stage-B attributes (default) are fetched only when `Engine.plan` says candidate rules may read them,
  after scope resolution. Stage-A attributes run on every request alongside memberships before scope resolution (use
  only for gating what is loaded, like the blacklist). `AuthorizationChecker` fetches planned attributes from both
  stages (stage-A still runs without scope).
- **Inputs:** `AttributeRequest` carries tenant, subject, scope (`null` in stage A), action, resource, client IP,
  request id and device id — never other attributes.

**Testing a provider.** Use `AttributeRequests` (`cosec-testkit`, `@ExperimentalCoSecApi`) so scopes are built through
the pipeline's own `ScopeResolver` (`AttributeRequests.beforeScope` for stage A; invalid scopes throw):

```kotlin
@OptIn(ExperimentalCoSecApi::class)
class DirectoryAttributeProviderTest {
    private val provider = DirectoryAttributeProvider(FakeDirectory(mapOf("acme/alice" to "finance")))
    private val alice = PipelineFixture.Principal("alice", tenant = "acme", roles = setOf("reader"))

    @Test
    // <Unit>: JUnit silently skips test methods that return a value
    fun `reads the department of the principal`() = runBlocking<Unit> {
        val request = AttributeRequests.of(Action("order", "read"), Resource("order", "7", emptyMap()), alice)
        val values = provider.fetch(request, setOf("ext.directory.department"))
        check(values == mapOf("ext.directory.department" to "finance"))
    }
}
```

**Blacklist:** `BlacklistAttributeProvider(source)` is a stage-A provider declaring `ext.blacklist.principal`,
`ext.blacklist.ip` and `ext.blacklist.device` for the built-in `cosec:blacklist` DENY. Declare a `BlacklistSource` bean
(principals arrive as `<tenant>:<principal id>`, IPs in canonical form such as `2001:db8::1` or `192.0.2.1` for
`::ffff:192.0.2.1`; `InMemoryBlacklistSource` is built in) and the starter wraps it automatically. Without one, startup
logs `No BlacklistSource bean: requests are not checked against a blacklist (ext.blacklist.*).` at `INFO`. Source
failures answer `503` unless a DENY matches.

With `cosec-ip2region`, the starter registers `Ip2RegionAttributeProvider` (`ext.ip2region.country`, `.province`,
`.city`, `.isp`).

## Decision listeners

A `DecisionListener` observes every `DecisionEvent` (outcome, status, deciding statement/binding, document revisions,
subject, scope, action, resource, attribute statuses — never values — and optional trace) without altering decisions:

```kotlin
@Component
class BreakGlassAlerts(private val pager: PagerClient) : DecisionListener {
    override val name = "break-glass-alerts" // unique across listeners

    override suspend fun onDecision(event: DecisionEvent) {
        if (event.breakGlass) {
            pager.page("break-glass used by ${event.subject.tenant}/${event.subject.id}")
        }
    }
}
```

| `delivery` | Execution | On failure |
|---|---|---|
| `BEST_EFFORT` (default) | Enqueued non-blockingly into a bounded queue off the request path (drops when full). | Logged and metered; response unchanged. |
| `REQUIRED` | Awaited before returning the response, within 20 % of `cosec.pipeline.timeout`. | Turns Permit into `503`; other outcomes unchanged. |

- Break-glass permits require at least one `REQUIRED` listener (otherwise `503`). Make `REQUIRED` listeners idempotent
  by `event.id` because timed-out writes may still complete.
- All `DecisionListener` beans (in `@Order`) and standalone `AuditEventSink` beans (wrapped as `BEST_EFFORT`) are
  registered alongside `LoggingAuditListener` (unless `cosec.audit.enabled=false`), `MetricsListener`,
  `TracingListener`, `KafkaAuditListener` and the shadow listener ([Observability](../operations/observability.md)).
- `event.evaluationTrace` is populated according to `cosec.pipeline.trace-level` (`null` at default `off`).
- On shutdown, queued events drain for up to one-sixth of `spring.lifecycle.timeout-per-shutdown-phase`.
- Test listeners via `PipelineFixture(listeners = …)` (`cosec-testkit`), which delivers real events (`REQUIRED` before
  `evaluate` returns, `BEST_EFFORT` on close; [Testing policies](../policies/testing.md#testing-your-code-against-a-real-pipeline)).

## Rate limiters

`RateLimiter` executes a Permit's rate-limit obligations:

```kotlin
fun interface RateLimiter {
    suspend fun tryAcquire(ruleId: String, bucket: String, limit: RateLimitSpec): RateLimitResult
}
```

Consume one permit from `bucket` for `ruleId` using `limit.limitPerWindow` and `limit.windowMillis`, returning
`limit.resultOf(...)` (`me.ahoo.cosec.spi.ratelimit.resultOf`). Throw on backend failure so `strictFailure` decides
between `503` and skipping the rule. The starter wires `ReactiveRedisRateLimiter` (with `cosec-cocache` and
`ReactiveStringRedisTemplate`) or `LocalRateLimiter`; your bean replaces both. `Pipeline.builder` defaults to
`LocalRateLimiter`. See [Rate limiting](../policies/rate-limiting.md).

## Snapshot document stores

`SnapshotDocumentStore` (`@ExperimentalCoSecApi`) backs `SnapshotSource`:

- `read(key)` may serve a local copy (report its bound via `localCopyMaxAge`); `readIfChanged(key, known)` must read
  the store of record and return `Unchanged` when the digest matches; `subscribe(listener)` notifies after changes are
  readable.
- All methods return `CompletableFuture` without blocking and never throw synchronously (complete exceptionally on
  error; include `SnapshotFormatException` in the cause chain for undecodable values).
- Never delete documents: a previously present key returning `Absent` fails closed.
- Construct `SnapshotDocument` strictly via `SnapshotDocuments.read(bytes)` (`cosec-document`) so revision headers
  cannot contradict stored bytes, and use 32-byte SHA-256 `SnapshotDigest` (`SHA-256:<64 hex>`):

  ```kotlin
  override fun read(key: SnapshotKey): CompletableFuture<SnapshotRead> = fetch(key).thenApply { bytes ->
      bytes?.let { SnapshotRead.Present(SnapshotDocuments.read(it), SnapshotDigest(sha256(it))) } ?: SnapshotRead.Absent
  }
  ```

With `cosec-cocache`, the starter uses `RedisSnapshotDocumentStore`; without it, `InMemorySnapshotDocumentStore`
(`put(key, SnapshotDocuments.read(bytes))`) unless you provide your own bean. Requests fail closed until a platform
document is installed.

## Ids

`IdGenerator` (`generate(): String`) produces request ids (`CoSec-Request-Id` / forwarded `rid`), decision event ids,
token ids (`jti`) and change ids. The default `RandomIdGenerator` generates UUIDv4 strings via non-blocking
`ThreadLocalRandom`.

- Ids must be unique across instances sharing stores and 1–64 characters from `A-Z a-z 0-9 . _ -`.
- `generate` runs on the request thread (including event loops) and must not block. If it throws, CoSec falls back to a
  random id without changing the decision, logging at most once every 10 seconds.
- Security-sensitive secrets (OAuth `state`, API key secrets) never use `IdGenerator` — CoSec generates them directly
  from `SecureRandom`.

For CosId 5, add `cosec-cosid` and `me.ahoo.cosid:cosid-spring-boot-starter` 5.x; the starter wires `CosIdIdGenerator`
from `cosec.cosid.generator` (`default` if unset) and validates id format at startup. Use a time-based generator
(Snowflake, CosId80) configured with `ClockRegressionPolicy.FAIL` so clock regression never blocks the event loop (avoid
segment generators that wait on storage).

```kotlin
implementation("me.ahoo.cosec:cosec-cosid")
implementation("me.ahoo.cosid:cosid-spring-boot-starter") // 5.x, with your cosid.* generator configuration
```

Or provide any custom non-blocking bean:

```kotlin
@Bean
fun cosecIdGenerator(ids: MyIds): IdGenerator = IdGenerator { ids.next() }
```

Without Spring, pass it to `Pipeline.builder(…).ids(…)`, `Pipeline.behindGateway { ids = … }`, and `JwtTokenConverter`.

## Bridge context

`BridgeContextContributor` captures thread-local state on the receiving thread so it is restored whenever the pipeline
resumes on another thread:

```kotlin
fun interface BridgeContextContributor {
    fun capture(): CoroutineContext
}
```

The starter registers `MdcContextContributor` (SLF4J MDC) and, with `cosec-opentelemetry`, OpenTelemetry context. All
beans run in `@Order` once per request — keep `capture` cheap.

## Problem renderer

A host framework using its own RFC 9457 catalog can declare one `ProblemRenderer` bean to format every refusal body
(all three web adapters and served login routes):

```kotlin
fun interface ProblemRenderer {
    fun render(problem: Problem): ByteArray
}
```

- **Input:** `Problem` only (`type` with `status`, `slug`, `code`, `uri`, `title`; `requestId`; `traceId`) — never the
  decision, policy, principal or request.
- **CoSec owns status and headers:** `Content-Type: application/problem+json`, `CoSec-Request-Id`, `Retry-After` and
  `RateLimit-*` are written by the adapter; the renderer only supplies the JSON body (with `status` matching
  `problem.status`) and cannot alter status or headers.
- **Hot & safe:** runs on the response thread (event loop on WebFlux/Gateway) — never block, and properly escape values
  (`requestId` may originate from the client).
- **Fallback:** exceptions or empty byte arrays fall back to `ProblemEncoder` (`ProblemRenderer.DEFAULT`), increment
  `cosec.problem.render.failed`, and log at `WARN` at most once per minute
  ([Troubleshooting](../operations/troubleshooting.md#a-refusal-is-answered-with-cosecs-body-though-a-renderer-is-declared)).
  Control-API problems use a separate catalog and bypass `ProblemRenderer`.

**Preserve CoSec's `type` and `code`.** CoSec's TypeScript clients dispatch on `type`
(`https://cosec.ahoo.me/problems/<slug>`) to refresh expired tokens and clear revoked sessions; replacing `type` breaks
client handling ([Clients](../integration/clients.md#a-host-that-renders-its-own-problems)). Add your catalog fields as
extension members instead:

```kotlin
@Bean
fun problemRenderer(): ProblemRenderer {
    val json = JsonMapper.builder().build()
    return ProblemRenderer { problem ->
        val code = when (problem.type) {
            ProblemType.UNAUTHORIZED, ProblemType.TOKEN_INVALID, ProblemType.TOKEN_EXPIRED,
            ProblemType.TOKEN_REVOKED -> "app.auth.unauthenticated"
            ProblemType.FORBIDDEN, ProblemType.SCOPE_REJECTED -> "app.auth.forbidden"
            else -> "app.error.${problem.type.slug}"
        }
        json.writeValueAsBytes(
            linkedMapOf(
                "type" to problem.type.uri,          // CoSec's: clients act on it
                "title" to problem.type.title,
                "status" to problem.status,
                "code" to problem.type.code,         // CoSec's
                "requestId" to problem.requestId,
                "appCode" to code,                   // your catalog's extension member
            ),
        )
    }
}
```

## Change listeners

With `cosec-control`, `ChangeListener` receives a `ChangeEvent` (never document contents) for every control-plane
lifecycle step (propose, check, shadow, approve, publish, break-glass):

- `REQUIRED` listeners gate publishing and every break-glass step within `cosec.pipeline.timeout` (default 5 s); any
  failure or timeout aborts the write with `503`. Break-glass requires at least one `REQUIRED` listener.
- All other events and `BEST_EFFORT` listeners run asynchronously and log failures.
- Every `ChangeListener` bean registers alongside `LoggingChangeListener` (which backs off only for your own
  `LoggingChangeListener`). With `cosec-kafka` and `KafkaOperations`, the starter adds `KafkaChangeListener`
  (`cosec.control.audit.kafka.*`, [Observability](../operations/observability.md#control-plane-change-log)).

`ChangeListener`, `ChangeEvent` and its value types (`MovedHead`, `RevisionRef`, `Escalation`, `ChangeOrigin`) are
stable plain classes; `ChangeEvent.change` matches the control API's `Change.id`; `ChangeEvent.Kind` and
`Escalation.Reason` are open sets ([Sets that grow](#sets-that-grow)).

## Control store

Control-plane storage (`CoCacheControlStore`, `CoCacheShadowReports` on Redis) is `@InternalCoSecApi`, not an extension
point in 8.x. Integrate with the control plane through its HTTP API, `cosec-control-sdk` and
[Change listeners](#change-listeners). Storage invariants are documented in `ControlStore` KDoc
(`core/control/src/main/kotlin/me/ahoo/cosec/control/store/ControlStore.kt`).

## Route maps

Route maps turn HTTP routes into domain `service:verb` actions and typed resources (`order:read` on `order/{orderId}`);
unmapped requests stay in the `http` namespace:

```json
{
  "service": "order",
  "routes": [
    { "method": "GET", "path": "/orders/{orderId}", "action": "order:read", "resource": "order/{orderId}" },
    { "method": "POST", "path": "/orders/{orderId}/cancel", "action": "order:cancel", "resource": "order/{orderId}" }
  ]
}
```

- The starter loads comma-separated locations from `cosec.authorization.routes.location` at startup. Missing, empty,
  invalid or overlapping route maps fail startup. If unset while `classpath:cosec-routes.json` exists, startup fails
  until the property explicitly names it or is set empty. Gateway hosts load no route maps.
- With `cosec-openapi`, springdoc and Actuator, the `cosecServiceGenerator` endpoint generates both `routes`
  (`cosec-routes.json`) and `app` (catalog and permission policies) from OpenAPI metadata.
- Parsing is strict ([`RouteMapCodec.kt`](https://github.com/Ahoo-Wang/CoSec/blob/main/core/document/src/main/kotlin/me/ahoo/cosec/document/route/RouteMapCodec.kt)):
  unknown or missing fields fail decoding.

In code, `RouteMapCodec` (`me.ahoo.cosec.document.route`) offers `load(listOf(location to bytes))` and
`decode(bytes, location)`, while `RouteMap.of(routes)` and `resolve(method, path)` return `Mapped`, `Unmapped` or
`Invalid` (`400`) — useful in tests alongside `PipelineFixture(routes = …)`. See
[Role permissions](../policies/role-permissions.md) for app documents and catalogs.

**Next:** how to propose and land a change, in [`CONTRIBUTING.md`](https://github.com/Ahoo-Wang/CoSec/blob/main/CONTRIBUTING.md), and the build rules and invariants for changing CoSec, in [`AGENTS.md`](https://github.com/Ahoo-Wang/CoSec/blob/main/AGENTS.md).
