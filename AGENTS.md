# AGENTS.md

CoSec is a multi-tenant authorization framework: Kotlin 2.x, Java 21, Spring Boot 4, Kotlin coroutines, Gradle (Kotlin
DSL). This file is for changing CoSec (using it: `skills/`, https://cosec.ahoo.me). Branching, reviews, releases:
[`CONTRIBUTING.md`](CONTRIBUTING.md). `main` is `8.x` (semver & mixed-version promise from `8.0.0`); `7.x` and
`release/6.1.x` take **only** backported security (on `7.x`, also critical until 2027-05-26) fixes, landing on `main`
first.

CoSec makes security decisions. A plausible change that lets one request through is worse than one that fails to
compile. When unsure, deny, and ask.

## Invariants

**Only** the repository's owner changes, loosens or drops an invariant: ask before you open the pull request. Each is
test-guarded. **Never** weaken a test to pass, or raise a recorded ledger/structure limit without review.

| Invariant | Guard |
|---|---|
| **Deny-first**: no `ALLOW` wins over a matching `DENY`, across any document | `EnginePropertyTest` (`ALG-1`, `P1'`), ALG scenarios |
| **Fail closed**: failing `DENY`, unreadable/uncompilable doc, or failing/slow SPI **never** permit (Indeterminate 503, unmodelled 500). **Only** exceptions: (1) rate limits without `strictFailure`; (2) verifying a request's token while revocation store is unreadable (**never** refresh, `IDN-14`); (3) deciding on installed docs while reload fails (tenants in `fail-closed.tenants`, `*` = all, refused past `max-lag`, `SNP-5`) | `EnginePropertyTest` (`P9`), `PipelineTest` (`PIP-2`, `PIP-4`), `CoCacheRevocationReaderTest` (`PIP-7`), `SafeDefaultsTest` |
| **One decision path**: outcomes/statuses come **only** from `StatusMapping`; adapters translate and **never** see `Decision` | `OneDecisionPathTest`, `WebAdapterParityTest` |
| **No event-loop blocking**: data-plane SPIs `suspend`, over non-blocking clients; Reactor **only** in `edge/`, `host/`, testkit's `webflux` package and internally in `cocache` (**never** its public API); `SnapshotSource.peek` **never** does I/O; local hits stay on caller thread | `SnapshotStoreBlockHoundTest`, `PipelineBlockHoundTest`, `SuspendingRedisRateLimitingTest`, `RuntimeBoundaryTest` |
| **Pure engine & post-Permit obligations**: `model`/`engine` use Kotlin stdlib + `cosec-annotations` **only** (no I/O/state); rate limits run **only** after Permit (denied **never** spend permits) | `EnginePurityTest`, `DependencyRulesTest`, `RateLimitObligationTest`, `ObligationDispatchTest` |
| **Caches never expire**: snapshot/control CoCache `Store`s keep `ttl` forever & throw on failed reads (`unknown-read: throw`) and deletes, locked by `CoSecCacheSpecs.locks`; Redis **must** run `maxmemory-policy noeviction` | `CacheTtlPolicyTest`, `StrictCacheFailureTest`, `CoSecPipelineAutoConfigurationTest` (`SNP-3`) |
| **Hot-path changes include a JMH before/after** | `EngineAuthorizationBenchmark`, `PipelineBenchmark` |
| **Public signatures change only on purpose**: `abiProjects` (`libraryProjects` minus `cosec-migrate`) track ABI in `api/<project>.api` | `checkKotlinAbi`, `SpiMarkerTest` |

Normative RFC rules: one JSON each in `test/conformance/src/test/resources/rules/` (`verifyRuleCoverage`).

## Boundaries

- ⚠️ **Ask first** before changing SPIs (`Authenticator`, `MembershipProvider`, `AttributeProvider`, `DecisionListener`,
  `RateLimiter`, `SnapshotDocumentStore`, `TokenStore`, …), public `cosec-api`, document format, dependency versions, or
  autonomous writers (trust root, `cosec:manage-roles`, `CTL-79`). `SnapshotDocumentStore` stays `@ExperimentalCoSecApi`
  (may gain batched/store-wide reads): still needs approval.
- 🚫 **Never** publish `cosec-gateway-server` or `cosec-control-server` (applications, not libraries).

## Feedback loop

```bash
./gradlew :runtime:check  # or ./gradlew check
./gradlew :conformance:check :architecture:check :compat:check
./gradlew :spi:updateKotlinAbi
./gradlew :runtime:updateClientContract :jwt:updateClientContract :control:updateClientContract
(cd typescript && pnpm install --frozen-lockfile && pnpm build && pnpm lint && pnpm typecheck && pnpm test && pnpm format:check && pnpm check:package)
(cd typescript && pnpm test:host)
```

- **Redis**: `REDIS` in `scripts/ci/plan.py` (`cocache`, `social`, `spring-boot`, `migrate`, `e2e`, `compat`) needs
  `localhost:6379` (`docker run -d -p 6379:6379 redis:7`); `--rerun`/`cleanTest` bypasses cached runs.
- **Gradle, detekt & shared machine**: caches/parallel on in `gradle.properties` (don't capture `Project` in
  `doFirst`/`doLast`; `--no-configuration-cache` bypasses). Shared machine: `nice -n 15 ./gradlew --no-daemon --max-workers=2`,
  one module at a time; **never** run `./gradlew --stop`; run `pnpm build` once (no parallel builds). Detekt
  (`autoCorrect = true`) **rewrites source files** — review & commit.
- **ABI dumps**: unintended → `internal`/`@InternalCoSecApi` (omitted; apps **never** opt in). Intended → `clean` before
  `updateKotlinAbi` after moving/deleting classes, `--rerun-tasks` for opt-in callers, `!` in PR title on removed/changed
  stable lines ([`CONTRIBUTING.md#3-commits-and-pull-request-titles`](CONTRIBUTING.md#3-commits-and-pull-request-titles)).
- **Slow / CI-only**:
  - `ci.yml` plans per-group `:check` via `scripts/ci/plan.py` (CI tests **never** use build cache; `test` always runs;
    `CI` is required). Codecov ≥ 80 % patch coverage. CodeQL (required) scans Kotlin/Java main sources **only**, but
    all of `typescript/`, tests included. A job that runs Gradle without a cache of its own calls
    `.github/actions/dependency-cache`.
  - Full mutation (`mutation.yml`; required for compiler-flag/lint changes) & 1M stress
    (`property-stress.yml -f ref=<branch>`; `--ref` alone tests `main`) run on CI **only**, **never** locally (local:
    `./gradlew propertyStress -PpropertyIterations=1000`, `:conformance:mutationCheck -Pmutants=a,b`).
  - JMH (`:engine:jmh`, `:e2e:jmh`, `:jwt:jmh`; `-PjmhIncludes=<regex>`) runs 1×1 smoke; run `jmhJar` **only** with
    `-jvmArgsAppend -Dlogback.configurationFile=$PWD/config/logback-jmh.xml`
    ([`wiki/architecture/overview.md#measuring`](wiki/architecture/overview.md#measuring)); CI A/B: `jmh-ab.yml`,
    `jmh-v7-v8.yml`. System test: `system-test.yml` (`pnpm test:system` on live stack).
  - Start manual dispatches (`jmh-ab`, `mutation`, `property-stress`) **only** with no PR armed, **except** at a release
    gate.
- **Done**: `check` passes on touched modules + dependents (`runtime` → `:spring-boot:check`, `:e2e:check`; `document` →
  `:runtime:check`, `:control:check`, `:conformance:check`) and updates below land together. A PR adding or changing a
  security property also runs `:conformance:mutationCheck -Pmutants=a,b` and lists the mutants it kills.

## Where a change has to land

One home per fact; update in the same PR.

| You change | Read first & also update |
|---|---|
| `core/document/` (format, schemas, catalogs, roles, rate limits, `StoredMembers`/`IdentityMembers`) | [`core/document/AGENTS.md`](core/document/AGENTS.md) |
| `core/runtime/` (pipeline, snapshots, `StageBudgets`/`HeapBudget`, client `contract/`, workload `kind`) | [`core/runtime/AGENTS.md`](core/runtime/AGENTS.md) |
| `core/control/`, `control-sdk/`, `extensions/control-http/` | [`core/control/AGENTS.md`](core/control/AGENTS.md) |
| `host/spring-boot/` (`cosec.*`, auto-config, `COSEC_*`, `STA-1`) | [`host/spring-boot/AGENTS.md`](host/spring-boot/AGENTS.md) |
| `test/conformance/` (rules, scenarios, mutants, `wiki/examples/`) | [`test/conformance/AGENTS.md`](test/conformance/AGENTS.md) |
| `test/architecture/`, new module, or dependencies | [`test/architecture/AGENTS.md`](test/architecture/AGENTS.md) |
| `test/compat/` or cross-version format (`MIX-*`) | [`test/compat/AGENTS.md`](test/compat/AGENTS.md) |
| `test/system-*/**`, `platform/**`, `k8s/**`, or a value a scenario reads (metric tag, audit field, port, probe path) | [`test/system-test/AGENTS.md`](test/system-test/AGENTS.md) (`system-test.yml` **must** pass) |
| `typescript/**`, `test/client-host/` | [`typescript/AGENTS.md`](typescript/AGENTS.md) ([`cosec-fetcher`](typescript/cosec-fetcher/AGENTS.md), [`cosec-react`](typescript/cosec-react/AGENTS.md)); `wiki/integration/clients.md`, `skills/cosec-client` |
| `wiki/**` | [`wiki/AGENTS.md`](wiki/AGENTS.md) |
| `core/model/`, `core/engine/` | Stdlib + `cosec-annotations` **only**; `Identifiers.isDocumentOwner` owns doc-owner ids; ALG/BND rules & `wiki/guide/security-model.md` |
| `core/spi/` or any SPI | Ports in `cosec-spi` **unless** signature needs layer types; `@CoSecSpi` (`SpiMarkerTest`, [`test/architecture/AGENTS.md`](test/architecture/AGENTS.md)); `wiki/architecture/extending.md`, `skills/cosec-extending` |
| `backends/cocache/` | **Never** depend on/reference `runtime`; reach `control`/`document` **only** via listed ports/helpers (`SourceRulesTest`, [`test/architecture/AGENTS.md`](test/architecture/AGENTS.md)); Redis layout frozen in 8.x (`FrozenLayout`, `SNP-26`: new key space); a stored record's new member: its `*Members` table and `crit` ([`core/document/AGENTS.md`](core/document/AGENTS.md)); `wiki/operations/storage.md`, `wiki/policies/rate-limiting.md`, `contract/control/instances.json` (`CTL-89`) |
| `extensions/jwt/`, `login/`, `social/` | Restrictions in JWS `crit` header param, **never** a new claim (`IDN-47`); verify `crit` after signature & refuse unknown params; what a client receives (claims, token pair, refresh/logout answers): "Client contract" in [`core/runtime/AGENTS.md`](core/runtime/AGENTS.md#client-contract-pip-25), with `!` when one is removed or changed; `wiki/integration/authentication.md`, `wiki/integration/clients.md` |
| `extensions/kafka/`, `micrometer/`, `opentelemetry/`, `cosid/`, `edge/**` | `kafka` → `control` **only** via `ChangeListener`; **only** `cosid` & `spring-boot` use CosId; `openapi` → `document` (**never** `runtime`); `wiki/operations/observability.md`, `wiki/integration/web.md` |
| `test/testkit/` | Reactor/Spring/Servlet **only** in `me.ahoo.cosec.testkit.webflux`/`.webmvc` (`SourceRulesTest`); in prod **only** adapters bind `SecurityContext` (`@InternalCoSecApi` writers); engine scenario format lives here; `wiki/policies/testing.md#testing-your-application` (its samples are the kit's `TestingYourWeb*ApplicationTest`), `skills/cosec-integration` |
| Symptoms / breaking / PRs | `wiki/operations/troubleshooting.md`, `skills/cosec-troubleshoot`; breaking, or an 8.x change an upgrader must act on → release notes and `wiki/operations/upgrading.md` (`upgrading-previews.md` takes nothing new); workflow → [`CONTRIBUTING.md`](CONTRIBUTING.md) |

## Architecture & conventions

Read [`wiki/architecture/overview.md`](wiki/architecture/overview.md) before touching engine, pipeline, adapters,
snapshots, or control plane.

- **Layers & flow**: `model ← engine ← document ← runtime ← {edge, extensions, host}` (`spi` between `model`/`document`;
  `backends` on `spi`/`document`; `control` on `runtime`; `control-sdk` on `document`). Projects are `:<dir>` (artifact
  `me.ahoo.cosec:cosec-<name>`). `Evaluator`: DENYs, Indeterminate, ALLOWs, boundary (candidate order **never** changes
  decision, **only** reported statement). Policies are platform/app/tenant JSON (`schema: 2`) in Redis; **only**
  `cosec-control` writes them.
- **Computed, not configured**: derive sizes/capacities/intervals/thresholds from observable state and log/meter them;
  properties are **only** for what **only** operators know (deployment, trust, address); PRs adding one explain why.
- **Values & structure**: read-only values apps **never** make (`Decision`, `ViewVersion`, `RateLimitResult`,
  `VerifiedToken`, `ApiKey`) are plain final classes with explicit `equals`, `hashCode`, and `toString` (**never**
  `data class` unless in `PublicApiStabilityTest.REVIEWED_VALUES`). Main files ≤ 400 lines, 1 non-private top-level
  type/family; ledgers & structure `@Suppress` need `// B<n>: …` or `// stays: …` above (`DetektSuppressionTest`).
  Comments explain *why*, **only** when not obvious.
- **Tests, deps & PRs**: JUnit 6, MockK, FluentAssert (`me.ahoo.test.asserts.assert`), Reactor Test; real Redis or
  in-memory CoCache (not mocks) for caching/concurrency. Versions **only** in `gradle/libs.versions.toml`; deps from
  Maven Central **only** (plugins Central first, then Plugin Portal for `portalOnly` in `settings.gradle.kts`;
  `-Pcosec.mavenLocal` prepends `mavenLocal()`, `MavenLocalGuardTest`; test repo changes on cached `ci.yml`, not
  **only** cold runs, `.github/scripts/README.md`). Conventional Commits
  (`CONTRIBUTING.md#3-commits-and-pull-request-titles`); `!` for breaking (public API, `cosec.*`, authz semantics).
