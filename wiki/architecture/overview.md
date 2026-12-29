---
title: "Architecture Overview"
description: "How CoSec 8.x is built: modules and their dependency rules, the request pipeline, the flat engine, policy snapshots, the control plane, invariants and performance."
---

# Architecture Overview

For contributors changing CoSec and integrators who want to understand its internals. This page explains module
layering, how a request moves through the coroutine pipeline, how the engine compiles and evaluates policies, how
snapshots reach instances, how the control plane publishes revisions, and which invariants every change must preserve.
For what a decision *means* (deny-first, default deny, fail closed, break-glass), see the
[security model](../guide/security-model.md).

## Design goals

- **One decision, many transports.** WebFlux, WebMvc and Spring Cloud Gateway must answer identically, so every
  decision and HTTP status is produced once in transport-independent code.
- **Pure evaluation.** The engine is a synchronous function over a request and an immutable snapshot — no I/O, no
  clock, no threads. All I/O (credentials, memberships, attributes, rate limits, audit) lives around it in the pipeline.
- **Deny wins, errors deny.** Adding a policy never widens access past a matching deny, and unreadable data never
  permits.
- **Event-loop safe.** Requests satisfied from memory finish on the calling thread without thread switches or timers;
  requests needing I/O suspend and never block.
- **One writer.** Policy documents change only through the control plane (or `cosec-migrate`, using the same store) as
  checked, compiled, optionally shadowed revisions.
- **Pay for what you use.** Applications pull in only the integrations they need.

## Module layering

Modules live in group directories: `api/` (`annotations`, `api`), `core/` (`model`, `engine`, `spi`, `document`,
`runtime`, `control`, `control-sdk`), `backends/` (`cocache`), `edge/` (`webflux`, `webmvc`, `gateway`, `openapi`),
`extensions/` (`jwt`, `social`, `login`, `ip2region`, `micrometer`, `opentelemetry`, `cosid`, `kafka`, `control-http`),
`host/` (`spring-boot`), `migration/` (`migrate`), `test/` (`testkit`, `conformance`, `architecture`, `compat`, `e2e`,
`client-host`, `system-test`, `system-behind`, `system-auth`, `system-enforcer`, `code-coverage-report`), `bom/`
(`bom`, `dependencies`) and `platform/` (`gateway-server`, `control-server`). Gradle projects are named after their
directory (`:engine`, `:spring-boot`); published artifacts carry the `cosec-` prefix.

```mermaid
flowchart BT
    annotations[cosec-annotations]
    api[cosec-api]
    model[cosec-model]
    engine[cosec-engine] --> model
    spi[cosec-spi] --> model & api
    document[cosec-document] --> engine & spi
    runtime[cosec-runtime] --> document & engine & spi & annotations
    controlsdk[cosec-control-sdk] --> document & spi & api
    control[cosec-control] --> runtime & document & controlsdk
    controlhttp[cosec-control-http] --> controlsdk & runtime
    cocache[cosec-cocache] --> spi & document
    kafka[cosec-kafka] --> spi & runtime
    login[cosec-login] --> runtime
    jwt[cosec-jwt] --> login
    social[cosec-social] --> login
    openapi[cosec-openapi] --> document
    listeners[cosec-opentelemetry<br>cosec-micrometer<br>cosec-ip2region] --> runtime
    cosid[cosec-cosid] --> spi
    webflux[cosec-webflux] --> runtime
    webmvc[cosec-webmvc] --> runtime
    gateway[cosec-gateway] --> webflux
    starter[cosec-spring-boot] --> runtime & login & jwt
    starter -. on the classpath .-> webflux & webmvc & gateway & cocache & control & controlhttp & kafka & social & listeners & openapi & cosid
    migrate[cosec-migrate] --> cocache & control & document
    testkit[cosec-testkit] --> runtime
    server[cosec-gateway-server] --> starter
    controlserver[cosec-control-server] --> starter & control & cocache
```

Arrows point to dependencies; dotted arrows are modules wired conditionally by `cosec-spring-boot`. Layer rules:

- **`cosec-model` and `cosec-engine`** (`core/model/`, `core/engine/`): pure core — ids, bindings, memberships,
  condition AST, scopes, decisions, pattern compilation and the flat evaluator. Depends on Kotlin stdlib and
  `cosec-annotations` only (`EnginePurityTest`, `DependencyRulesTest`). `ScopeConstructionTest` ensures only
  `ScopeResolver` constructs a resolved `Scope`.
- **`cosec-api`** (`api/api/`): public contracts (`CoSecPrincipal`, `CompositeToken`, `SecurityContext`, `AuditEvent`),
  stdlib only.
- **`cosec-annotations`** (`api/annotations/`): stability markers (`@InternalCoSecApi` error-level opt-in,
  `@ExperimentalCoSecApi` warning-level opt-in, `@CoSecSpi`; [Stability levels](./extending.md#stability-levels)).
  `SourceRulesTest` forbids `@InternalCoSecApi` opt-ins outside CoSec's own sources.
- **`cosec-spi`** (`core/spi/`): ports under `me.ahoo.cosec.spi.*` with value types and in-memory implementations
  (`SnapshotDocumentStore`, `MembershipProvider`, `TokenVerifier`, `RevocationReader`, `TokenStore`, `TokenRevoker`,
  `TokenFamilyStore`, `ApiKeyReader`, `RateLimiter`, `AttributeProvider`, `Authenticator`, `AuditEventSink`,
  `IdGenerator` / `RandomIdGenerator`, `SocialStateStore`, plus internal shadow ports `CandidateStore`,
  `ShadowReportSink`, `ShadowReportReader`). Depends on `cosec-model`, `cosec-api`, `cosec-annotations` and
  `kotlinx-coroutines` only. Layer-specific ports stay in their layer (`DecisionListener`, `RequestGate` in
  `cosec-runtime`; `ChangeListener` in `cosec-control`).
- **`cosec-document`** (`core/document/`): document formats (`PolicyDocumentCodec`, `PolicyDocumentCompiler`,
  `RoleExpansion`, schema format descriptors `document.format`, route maps `document.route`, `CoSec-Identity` codec
  `document.identity`, internal `CoSecJson`). Depends on `cosec-engine`, `cosec-spi` and Jackson only so format tools
  like `cosec-openapi` do not pull in the request path. No Jackson type appears in public `api/` or `core/` signatures
  (`JacksonSignatureTest`).
- **`cosec-runtime`** (`core/runtime/`): data plane — coroutine `Pipeline`, `StatusMapping`, `AuthorizationChecker`,
  `SnapshotSource`, token verification, built-in authenticators and logging audit sink. Internally layered from
  `runtime.http` (adapter contract) through `runtime.stage` to root assembly (`PackageDependencyTest` / `PackageLedger`).
  `RuntimeBoundaryTest` forbids `reactor.*`, Spring, Servlet API, coroutine bridges (`runBlocking`), `GlobalScope`,
  `Dispatchers.IO` and `runCatching` in `runtime/` and lower layers.
- **`cosec-control-sdk`** (`core/control-sdk/`): `ControlService`, `ControlCaller`, `ControlRefusedException` (`CTL-65`)
  and typed `ControlClient` (`CTL-76`). Depends on `cosec-document`, `cosec-spi` and `cosec-api` only.
- **`cosec-control-http`** (`extensions/control-http/`): `HttpControlService`, calling a control-plane host's service
  port via JDK `HttpClient` over the shared route table in `cosec-control-sdk` and forwarding `CoSec-Identity` via
  `IdentityIssuer` / `ServiceIdentity` (`CTL-77`, wired when `cosec.control.service-url` is set, `STA-11`).
- **`cosec-control`** (`core/control/`): revisions, changes, shadow windows, approvals, break-glass, simulation, grant
  analysis and in-process `LocalControlService`. `ControlBoundaryTest` forbids Spring, `reactor.*`, Redis clients,
  `runBlocking`, `Dispatchers.IO` and `GlobalScope`.
- **Single-technology adapters & extensions**: web stacks (`cosec-webflux`, `cosec-webmvc`, `cosec-gateway`), Redis via
  CoCache (`cosec-cocache`), Kafka (`cosec-kafka`), login (`cosec-login`), JWT (`cosec-jwt`), OAuth (`cosec-social`),
  OpenAPI (`cosec-openapi`), CosId 5 (`cosec-cosid`) and observers (`cosec-opentelemetry`, `cosec-micrometer`,
  `cosec-ip2region`). Adapters translate; they never decide.
- **`cosec-spring-boot`** (`host/spring-boot/`): wires `cosec-runtime`, `cosec-login` and `cosec-jwt`, and activates
  optional modules via `@ConditionalOnClass`. Startup checks (`STA-1`,
  [`CoSecModuleCheckAutoConfiguration`](https://github.com/Ahoo-Wang/CoSec/blob/main/host/spring-boot/src/main/kotlin/me/ahoo/cosec/spring/boot/CoSecModuleCheckAutoConfiguration.kt))
  fail fast when an enabled feature's module is missing ([Modules](../guide/introduction.md#modules)).
- **`cosec-testkit`** (`test/testkit/`): JUnit 6 (Jupiter) scenario runner (`cosec-runtime` + `junit-jupiter-api`), sharing the
  engine scenario format with `conformance`.
- **Tools, applications and test modules (unpublished)**: `cosec-migrate` (CLI), `cosec-gateway-server` and
  `cosec-control-server` (server images), plus test modules `conformance`, `architecture`, `compat` (cross-version
  fixture running `cosec-previous` in a separate classloader against this build over one Redis for `MIX-*` rules),
  `e2e`, `client-host` (real WebFlux host for TypeScript `pnpm test:host`), `system-test` / `system-behind` /
  `system-auth` / `system-enforcer` (Docker Compose system tests run by `system-test.yml`), and `code-coverage-report`.

`architecture` (`test/architecture/`) enforces cross-module structural rules (RFC 0011 §5):

- **`DependencyRulesTest`**: checks declared and resolved main dependencies from `architectureFacts` — no outward
  dependencies (except reviewed entries in `DependencyRules`), stdlib-only core, no Reactor/Spring/Servlet/Redis in
  `runtime`/`control`, no `cosec-runtime` in backends, and CosId confined strictly to `cosec-cosid` and starter.
- **`SourceRulesTest`**: scans compiled bytecode — Reactor only in `edge/`, `host/` and `cosec-cocache` internals; no
  Spring/Servlet/Redis in `api/` or `core/`; backends never reference `cosec-runtime` and reach `cosec-control` only
  via listed ports; single-module package ownership; internal opt-ins only in CoSec sources.
- **`JacksonSignatureTest`**, **`ApiVariantTest`** (`java-api` variant completeness), **`SpiMarkerTest`**
  (`@CoSecSpi` coverage against [Extending](./extending.md#extension-points)), **`ProjectListTest`** and **`CatalogTest`**.

Public ABI is enforced by `checkKotlinAbi` against `api/<project>.api` in every published library module except
`cosec-migrate`. `@InternalCoSecApi` declarations are omitted. From 8.0 GA onward, removing or changing a stable line
is a breaking change.

## Request path

`Pipeline.evaluate` in
[`Pipeline.kt`](https://github.com/Ahoo-Wang/CoSec/blob/main/core/runtime/src/main/kotlin/me/ahoo/cosec/runtime/Pipeline.kt)
is a single `suspend` function from `HttpFacts` to `Outcome`. Within its deadline it executes the `runtime.stage`
pipeline sequentially over one `RequestState`: `ReadRequest`, `Authenticate`, `ResolveMembers`, `ResolveScope`,
`LoadView`, `FetchAttributes`, `Evaluate`, `RunObligations`, `Respond` (`StageOrderTest`, `RequestStateWriterTest`),
followed by gateway identity forwarding and `REQUIRED` then `BEST_EFFORT` listeners.

Web adapters (`PipelineWebFilter`, `PipelineServletFilter`, `PipelineGatewayFilter`) depend only on `RequestGate`:
either `Pipeline` (enforce mode) or `IdentityGate` (`cosec.pipeline.mode=gateway`, trusting `CoSec-Identity` without
running authenticators, snapshots or the engine). Both build outcomes exclusively through `StatusMapping`
([Trust boundaries](../guide/security-model.md#trust-boundaries)).

```mermaid
sequenceDiagram
    autonumber
    participant A as Web adapter
    participant P as Pipeline
    participant N as Authenticator
    participant X as Attribute providers
    participant M as MembershipProvider
    participant S as Snapshot source
    participant E as Flat engine
    participant R as RateLimiter
    participant L as Decision listeners
    A->>P: evaluate(HttpFacts)
    P->>P: normalize the path, read CoSec-* parameters, resolve the route
    P->>N: authenticate(credentials)
    par stage A
        P->>X: stage-A attributes, such as the blacklist
    and memberships
        P->>M: memberships, only when the token asks for the provider
    end
    P->>P: ScopeResolver, tenant, app, space and roles
    P->>S: view(scope), from memory or loaded on a miss
    P->>E: plan(request, view)
    P->>X: stage-B attributes the plan names
    P->>E: evaluate(request, view)
    P->>R: rate limit obligations of a Permit
    P->>L: REQUIRED listeners
    P-->>A: Outcome from StatusMapping
    A->>A: write the problem, or continue with the security context
    P-)L: BEST_EFFORT listeners, off the request path
```

- **Read (1).** Adapter reads method, raw path, query, headers, cookies, client IP (read once per forward-headers
  strategy, `PIP-16`) and host into `HttpFacts`. WebFlux/Gateway start on the event loop without dispatch and resume
  on `Dispatchers.Default` only after real suspension; WebMvc bridges via `runBlocking` on the servlet thread.
- **Route (2).** Invalid paths or ambiguous `CoSec-*` parameters fail with `400`. A
  [route map](./extending.md#route-maps) yields `service:verb` on a typed resource; unmapped requests are
  `http:<METHOD>` on `http:path:<path>`.
- **Authenticate (3).** `Authenticator` verifies token or API key; rejected credentials continue as anonymous, while
  authenticator errors/timeouts answer `503`.
- **Memberships & Stage A (4–5).** Stage-A attributes (such as blacklist) run concurrently with membership resolution
  (token claims, or `MembershipProvider` for API keys and provider-marked tokens, narrowed by any key cap). Unknown or
  deactivated principals reject the credential; provider failures/timeouts answer `503`.
- **Scope (6).** `ScopeResolver` checks tenant, app (host app or route `cosec-app-id` vs. credential app) and space
  membership; rejected scopes are Deny ([Trust boundaries](../guide/security-model.md#trust-boundaries)).
- **Snapshot view (7).** `SnapshotSource` returns platform, app and tenant documents from memory or loads misses
  (blocked requests read platform only).
- **Stage B (8–9).** `Engine.plan` computes the exact external attributes needed by candidate statements, policy
  conditions, rate-limit rules and tenant boundaries (`ATR-8`); stage-B providers run in parallel with individual
  timeouts, and failures isolate to that provider's attributes. `AuthorizationChecker` plans and fetches both stages.
- **Decide (10).** Engine returns `Permit` (with obligations), `Deny` or `Indeterminate`.
- **Obligations (11).** Rate-limit obligations run in order; first exhaustion answers `429`; limiter failures answer
  `503` if `strictFailure`, else skip.
- **REQUIRED listeners (12).** Run before returning the outcome; failure turns only Permit into `503`. Break-glass
  permits require at least one REQUIRED listener.
- **Status mapping & response (13–14).** `StatusMapping` constructs status, headers, `problem+json` body and gateway
  `CoSec-Identity` forwarding headers; the adapter writes the refusal or proceeds with the security context
  ([Web integration](../integration/web.md)).
- **BEST_EFFORT listeners (15).** Audit log, metrics, tracing, shadow listener and default Kafka receive the final
  event via bounded queues off the request path.

Every SPI call passes through one timeout/error wrapper (applying `StageBudgets` fractions of `cosec.pipeline.timeout`,
or cold-load timeout for snapshot loads) that preserves external cancellation. Timers are armed lazily only on real
suspension; unmodelled exceptions answer `500`; client disconnects cancel the coroutine without writing a response.

`AuthorizationChecker` reuses the second half (view, attributes, engine) for
[in-code checks](../integration/checks.md) without running obligations or listeners, and never permits via break-glass
alone.

## The flat engine

[`Engine.kt`](https://github.com/Ahoo-Wang/CoSec/blob/main/core/engine/src/main/kotlin/me/ahoo/cosec/engine/Engine.kt)
evaluates a request against one `SnapshotView` (compiled platform document, tenant document, and app document when the
scope has roles in an app or the tenant document binds an app permission policy to `Anyone` or a principal). It reads
no clock and does no I/O, and refuses any view not matching the request's tenant and app.

### Candidate order

[`CandidateOrder.kt`](https://github.com/Ahoo-Wang/CoSec/blob/main/core/engine/src/main/kotlin/me/ahoo/cosec/engine/CandidateOrder.kt)
enumerates applicable policies in fixed order:

| # | Candidates |
|---|---|
| 0 | Built-in `cosec:blacklist` DENY. |
| 1 | Platform `Anyone` bindings, by policy id. |
| 2 | Tenant `Anyone` bindings, by policy id. |
| 3 | Authenticated principal: attachments in claim order, then platform and tenant principal bindings by binding id. For role-capped credentials, DENY pass only. |
| 4 | App role bindings, then tenant role bindings: by scope roles in claim order, then document order. |
| 5 | Authenticated principal: break-glass bindings, last. |

Bindings apply only in matching app/space and before `expiresAt`. Missing or ambiguous policies (same id defined with
different content in tenant and platform) are recorded rather than silently dropped.

### Evaluation

Decision kind depends strictly on the candidate set, never on order:

1. Check all candidate DENY statements first; first match decides `Deny`.
2. Without a matching DENY, any failed DENY or unresolved input (missing/ambiguous policy, unreadable document or
   attribute) decides `Indeterminate`.
3. Check ALLOW statements; first match decides `Permit`, else implicit `Deny`.
4. If the tenant has a platform boundary, a Permit survives only if a boundary statement matches.

Full semantics live in the [security model](../guide/security-model.md). Large policies are indexed by action, resource
and condition keys. Within one document, a policy bound multiple times is evaluated once per pass via a lazily
allocated bitset (`ALG-9`). Path patterns are bounded per document (`DOC-4`,
[path pattern bounds](../policies/language.md#path-pattern-bounds)). Traced evaluation (`cosec.pipeline.trace-level`
and `explain`) runs in a separate evaluator class so the untraced hot path carries zero trace overhead.

## Policy snapshots

Documents (platform, per app, per tenant) are stored as schema-2 JSON, compiled once per revision and held as immutable
compiled objects. Each `SnapshotView` references one revision of each needed document (`SNP-1`,
`SnapshotConsistencyPropertyTest`). Short-form roles and permissions expand via
[`RoleExpansion.effective`](https://github.com/Ahoo-Wang/CoSec/blob/main/core/document/src/main/kotlin/me/ahoo/cosec/document/RoleExpansion.kt)
before compilation, grant analysis, indexing and diffing (`ROL-1`, `ROL-2`).

[`SnapshotSource`](https://github.com/Ahoo-Wang/CoSec/blob/main/core/runtime/src/main/kotlin/me/ahoo/cosec/runtime/snapshot/SnapshotSource.kt)
manages loading and caching:

- **Hot path:** `peek` is synchronous in-memory lookup (no future, no I/O, event-loop safe); only misses call `load`.
- **Single flight & bounded compile pool:** concurrent loads for one key share one read and compile on a bounded pool
  (1 thread per 2 cores, max 4). Full queues retry reloads while keeping installed documents, and retry cold loads until
  cold-load timeout so cold-replica bursts queue rather than immediately answering `503`
  ([What a new replica costs](../operations/deployment.md#what-a-new-replica-costs)). Installs occur in load-start order
  (`SNP-2`, `SnapshotInstallOrderPropertyTest`).
- **Bounded memory:** platform document loads at startup and never evicts. App and tenant documents evict LRU beyond
  heap-derived bounds (a quarter of heap, recomputed from resident size, `SNP-24`); selected keys can prewarm. Absent
  keys sit in a separate fixed slice of that quarter (`SNP-7`).
- **Revalidation:** installed documents revalidate every `revalidate-interval` (default `10s`, max `5m`, cannot be
  disabled, `SNP-6`) via conditional read (no body transferred when digest matches), bounding lost invalidations;
  change notifications trigger reloads sooner. Cold reads confirm via immediate conditional read.
- **Fail closed:** reload failures keep the installed revision and report lag; undecodable/uncompilable documents
  install as *failed*; cold-load failures/timeouts return *failed*; a previously present key reading absent fails
  closed. Failed or missing platform documents are unresolved (`Indeterminate` unless a DENY matches).

With `cosec-cocache`, `SnapshotDocumentStore` is
[`RedisSnapshotDocumentStore`](https://github.com/Ahoo-Wang/CoSec/blob/main/backends/cocache/src/main/kotlin/me/ahoo/cosec/cocache/snapshot/RedisSnapshotDocumentStore.kt)
(Redis store of record, CoCache local copy up to `local-max-age`, conditional reads bypassing local copies, CoCache
invalidation channel). Without it, the starter uses an in-memory store. See [Storage](../operations/storage.md) and
[Configuration](../operations/configuration.md).

## Control plane

`cosec-control` is the sole policy writer; data-plane instances are read-only. It runs behind the same request pipeline
under `cosec.control.http.base-path`.

```mermaid
sequenceDiagram
    autonumber
    participant O as Operator
    participant C as Control plane
    participant R as Redis
    participant D as Data-plane instances
    O->>C: propose a change on revision n
    C->>C: authorize, analyze grants, check and compile the candidate
    O->>C: start the shadow window
    C->>R: stage the candidate
    D->>R: read the candidate
    D->>D: evaluate sampled requests on it too
    D->>R: report outcome counts
    C->>R: read the reports, close the window
    O->>C: approve, when the change needs it
    O->>C: publish, acknowledging the shadow numbers
    C->>C: check and compile again on the current heads
    C->>R: write revision n+1, then move the head if it is still n
    R-)D: change notification
    D->>R: conditional read, install revision n+1
```

Safety mechanisms:

- **Revisions:** publish writes an immutable revision record first, then atomically advances head only if it still
  matches the change's base. History, diff and rollback follow the parent chain.
- **Changes:** entry-level edits compiled with the data-plane compiler; a moved head marks the change `CONFLICTED`
  until rebased. Each document has one staging slot.
- **Authorization:** every action is re-authorized as the operator (`cosec:*` on document resources) against confirmed
  current heads, re-checked at the end so large changes confirm documents a handful of times rather than per binding
  (`CTL-8`). Unproven grants escalate for second-person approval.
- **Shadow windows:** sampled live requests (`cosec.authorization.shadow.sample-rate`) also evaluate against staged
  candidates and report diffs (`SAME`, `WIDENED`, `NARROWED`, …). Staged platform limits/attributes never affect live
  enforcement (`SNP-10`). Compile or evaluation failures on any instance block publishing, so control and data hosts
  must register identical `AttributeProvider`s. Publishing requires acknowledging non-trivial diffs or low sample counts.
- **Break-glass:** created only via the control plane with second approver, expiry and a `REQUIRED` change listener.
- **Maintenance:** `ControlMaintenanceScheduler` reclaims old revisions and closes expired shadow windows using
  `ControlStore` leases (`acquireLease` / `releaseLease`) so one instance handles each unit of work
  ([Revisions, history and rollback](../operations/storage.md#revisions-history-and-rollback)).

Workflow details are in [Testing policies](../policies/testing.md).

## Invariants

Every invariant is test-guarded. Never weaken a guard to make a change pass. Normative rules live in
[`test/conformance/src/test/resources/rules/`](https://github.com/Ahoo-Wang/CoSec/tree/main/test/conformance/src/test/resources/rules),
and `:conformance:mutationCheck` injects faults
([`test/conformance/mutants/`](https://github.com/Ahoo-Wang/CoSec/tree/main/test/conformance/mutants)) to prove each
guard catches regressions.

| Invariant | Why | Guard |
|---|---|---|
| **Deny first.** No ALLOW wins over a matched DENY, whatever document, binding or order it comes from. | Otherwise adding a policy can widen access. | `EnginePropertyTest` (`P1'`, pseudocode oracle), `ALG-1` scenarios |
| **Fail closed.** Missing or unreadable data never permits; errors answer `503` or `500`, never `200` (exceptions in [Security model](../guide/security-model.md#the-two-documented-exceptions)). | Outages must not open access. | `EnginePropertyTest` (`P9`), `PipelineTest`, `CoCacheRevocationReaderTest`, `SafeDefaultsTest` |
| **One decision path.** Status codes and problem bodies come only from `StatusMapping`; adapters never see `Decision`. | Three adapters must answer identically. | `OneDecisionPathTest`, `WebAdapterParityTest` |
| **No event-loop blocking.** Data-plane SPIs suspend; store reads and digests run off the caller thread; `peek` does no I/O. | Blocking a Netty thread stalls every request on it. | `SnapshotStoreBlockHoundTest`, `RedisSnapshotDocumentStoreTest`, `PipelineBlockHoundTest`, `SuspendingRedisRateLimitingTest`, `RuntimeBoundaryTest` |
| **Pure engine & post-Permit obligations.** Engine does no I/O or state; denied requests never spend rate-limit permits. | Fast, predictable, explainable; denied traffic cannot drain quotas. | `EnginePurityTest`, `RateLimitObligationTest` |
| **Snapshot caches never expire and throw on failed reads**, regardless of CoCache overrides. | Redis is the store of record; expiry or swallowed errors silently drop policies. | `CacheTtlPolicyTest`, `StrictCacheFailureTest` |
| **One revision per document per evaluation**, installed in load order. | Never mix two revisions of one document in one decision. | `SnapshotConsistencyPropertyTest`, `SnapshotInstallOrderPropertyTest` |
| **Hot-path changes include JMH before/after.** | Authorization runs on every request. | `EngineAuthorizationBenchmark`, `PipelineBenchmark` (review) |
| **Shared Redis layout frozen in 8.x** (`FrozenLayout`: keys, script fields, invalidation channels; new formats use new key space). | Mixed-version deployments must share revocations, counters and documents cleanly. | `FrozenLayoutTest`, `FrozenScriptsTest`, `RedisAuthStateCacheTest`, `SNP-26` |
| **Public signatures change only on purpose.** Published library modules match `api/<project>.api`. | Prevents accidental binary/source breaks for callers and SPI implementors. | `checkKotlinAbi`, `SpiMarkerTest` |

## Performance

Three JMH suites measure the hot path:

- **`EngineAuthorizationBenchmark`** (`core/engine/src/jmh`): pure engine across `global`, `role`, `none` and
  `role-heavy` scenarios (3 global policies, 2 attached policies, 50 app permissions), with 0, 1 or 8 boundary
  statements.
- **`PipelineBenchmark`** (`test/e2e/src/jmh`): end-to-end `Pipeline.evaluate` over warm CoCache/Redis snapshots across
  `global`, `role`, `none`, `anonymous`, `blacklist`, `blocked`, `listener` and `routed` (with route-map lookup).
- **`EdgeRequestBenchmark`** (`test/e2e/src/jmh`): adapter overhead for a realistic request (14 headers, bearer token,
  2 cookies, 3-hop `X-Forwarded-For`) through `HttpFacts` (zero-copy header/cookie views, `PIP-32`), WebFlux filter,
  Servlet filter and `gatewayFilters` (strip, pipeline, last-hop forwarding). On a 4-vCPU CI runner, view-based
  reading holds adapter allocation to ~2.4 kB for `HttpFacts`, ~10.0 kB for WebFlux, ~19.5 kB for Servlet and ~19.9 kB
  for `gatewayFilters`.

8.x must remain at least as fast as 7.x in every comparable scenario, gated by
[`jmh-v7-v8.yml`](https://github.com/Ahoo-Wang/CoSec/blob/main/.github/workflows/jmh-v7-v8.yml) (median 8.x/7.x ratio
≥ 100 %; the 8.0 admission run measured 364–601 % on the engine and 126–219 % on the pipeline). On an Apple M4 (1
thread), a warm request through the full pipeline takes **under 2 µs** and allocates **3–5 kB** in `global`, `role`,
`none` and `anonymous`. Full results live in
[`docs/perf/`](https://github.com/Ahoo-Wang/CoSec/tree/main/docs/perf).

### What checking a change costs {#what-checking-a-change-costs}

The control plane validates changes off the request path, bounded by [entry budgets](../policies/language.md#entry-budgets)
(defaults at the 10k row), the 8 MB document cap and the 50,000 derived role-binding limit. Measured in memory on one
machine (`DocumentBudgetMeasurement` in `core/control`):

| Policies, statements, bindings | Stored | Compile | Propose (trust root) | Propose (tenant admin) | Rebase | Publish |
|---|---|---|---|---|---|---|
| 1k, 2k, 1k | 275 KB | 8 ms | 99 ms | 89 ms | 97 ms | 96 ms |
| 10k, 20k, 10k | 2.7 MB | 41 ms | 591 ms | 495 ms | 502 ms | 478 ms |
| 30k, 60k, 30k | 8.3 MB | 59 ms | 1,124 ms | 1,403 ms | 1,480 ms | 1,166 ms |
| 100k, 200k, 100k | 27.9 MB | 181 ms | 3,800 ms | 4,682 ms | 5,323 ms | 4,025 ms |

For roles and catalogs bounded by the 8 MB cap and 50,000 derived bindings:

| Document | Stored | Compile | Propose (trust root) | Propose (tenant admin) | Rebase | Publish |
|---|---|---|---|---|---|---|
| Tenant: 50,000 roles, no permissions | 2.2 MB | 5 ms | 751 ms | 880 ms | 954 ms | 748 ms |
| Tenant: 150,000 roles, no permissions | 6.8 MB | 11 ms | 2,186 ms | 2,689 ms | 3,129 ms | 2,239 ms |
| Tenant: 500 roles × 100 permissions (50,000 derived) | 309 KB | 14 ms | 72 ms | 126 ms | 37 ms | 84 ms |
| Tenant: 1 role × 50,000 permissions | 428 KB | 16 ms | 100 ms | 197 ms | 24 ms | 135 ms |
| App: catalog of 150,000 permissions | 5.8 MB | 148 ms | 317 ms | | 504 ms | 383 ms |
| App: catalog of 50,000 + system role `*` | 1.9 MB | 73 ms | 198 ms | | 81 ms | 150 ms |

Grant analysis skips unchanged policies/statements (`CTL-50`), indexes grantor ALLOWs by action service, and caps each
analysis at 4,000,000 comparisons before escalating remaining fragments as `TOO_LARGE` (`CTL-49`,
`SaasAppChangeMeasurement`):

| Change (20,000-statement policy, 1,200–20,000 grantor ALLOWs) | Before | After |
|---|---|---|
| Unrelated change leaving the 20,000-statement policy untouched | 33.4 s | 1 ms |
| Widening its last statement | 33.4 s | 9 ms |
| 12 roles × 100 permissions granted by a holder of the same | | 15 ms (60,600 comparisons) |
| 2,000 fragments vs. 20,000 held ALLOWs of one action | ~15 s | 1.4 s, then `TOO_LARGE` |

#### The store at many tenants

Tenant publishes do not scale with tenant count: policy back-references are sets with one member per referrer/revision,
and each publish updates only its own members (`CTL-44`, `SaasScaleMeasurement`, 5 custom roles × 20 app permissions +
20 role bindings per tenant):

| Tenant documents | One back-reference set | New tenant publish | Dropping 2 references | App removing shared permission | One reclamation pass |
|---|---|---|---|---|---|
| 10,000 | 10,000 members, 146 KB | 21 members (~15 B each) + own index/record/head: ~10 KB | 2 members removed (~20 KB), no set read | 1 set read, 146 KB, 6 ms | 10,000 index/head reads, no write, 43 ms |
| 50,000 | 50,000 members, 732 KB | same | same | 1 set read, 732 KB, 12 ms | 50,000 index/head reads, no write, 155 ms |

App/platform deletion checks read one set and zero tenant documents, 50 concurrent tenant publishes all succeed without
lost conditional writes, and each member change is one command plus one invalidation to control-plane instances
([Storage](../operations/storage.md#redis-keys)).

### Measuring

Run a smoke benchmark through Gradle (1 fork × 1 warmup × 1 measurement by default; override via
`-PjmhWarmupIterations`, `-PjmhIterations`, `-PjmhFork`, `-PjmhProfilers`, `-PjmhJavaVersion`):

```bash
./gradlew :engine:jmh -PjmhIncludes=EngineAuthorizationBenchmark
./gradlew :e2e:jmh -PjmhIncludes=PipelineBenchmark      # needs Redis on localhost:6379
```

For real comparisons, build and run the JMH jar directly:

```bash
./gradlew :e2e:jmhJar
java -jar test/e2e/build/libs/e2e-*-jmh.jar 'PipelineBenchmark.evaluate' \
  -f 3 -wi 5 -i 10 -w 2s -r 2s -prof gc -rf json -rff jmh.json \
  -jvmArgsAppend "-Dlogback.configurationFile=$PWD/config/logback-jmh.xml"
```

**Always pass `-jvmArgsAppend -Dlogback.configurationFile=…` when running a jar directly.** Without it, Logback
defaults to `DEBUG` and measures logging rather than authorization (the Gradle `jmh` task passes it automatically).

On CI, `jmh-ab.yml` compares two refs as head/base ratios
([`scripts/jmh-ab/README.md`](https://github.com/Ahoo-Wang/CoSec/blob/main/scripts/jmh-ab/README.md)) and
`jmh-v7-v8.yml` compares 8.x with 7.x.

- **Avoid noisy machines:** run before/after back-to-back on an idle host with the **same JDK**, and treat differences
  smaller than the error margin as noise. On shared CI runners, compare only ratios from the same job.

**Next:** add your own authenticators, attribute providers, listeners and stores, in [Extending CoSec](./extending.md).
