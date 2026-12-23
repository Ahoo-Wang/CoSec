# AGENTS.md — `cosec-runtime`

Module rules for `core/runtime/`. Universal invariants, boundaries, and feedback commands live in the root
[`AGENTS.md`](../../AGENTS.md).

## Ownership & assembly

- Owns the coroutine `Pipeline`, `SnapshotSource` (`runtime/snapshot/`), token verification, API key and token
  authenticators, identity forwarding, decision events, audit, and shadow recording over `cosec-document`.
- `Pipeline.builder` builds a pipeline either over a `SnapshotDocumentStore` (experimental, for applications; options
  via settings blocks; `awaitDocuments()` returns documents not yet installed) or over a `SuspendingSnapshotSource`
  (`@InternalCoSecApi`, for CoSec's own hosts). Both assemble in one place and `PipelineComponents` is internal.
- `DocumentReadiness` is the single readiness question used by `awaitDocuments`, the starter's readiness probe, and its
  health indicator.
- The adapter contract (`RequestGate`, `HttpFacts`, `Outcome`, `Problem`, `ProblemType`, `RequestSecurity`,
  `StatusMapping`) lives in one package, `runtime/http/`. Outcomes and status codes come **only** from `StatusMapping`,
  and refusal bodies come **only** through `ProblemBodies` (`OneDecisionPathTest`).

## Coroutine, snapshot & budget rules

- **Coroutine & host boundary (`RuntimeBoundaryTest`, `PackageDependencyTest`)**: `runtime/` (and `document/`) **never**
  reference `reactor.*`, Spring, Servlet API, `kotlinx.coroutines.reactor`, `runBlocking`, `GlobalScope`,
  `Dispatchers.IO`, or `runCatching` (which swallows `CancellationException`). Data-plane SPI signatures **never** carry
  Reactor types. Internal package edges obey `PackageLedger`.
- **Snapshots (`SnapshotSource`)**: one load per key at a time, installs in load order, conditional revalidation,
  bounded lag, fail closed on unreadable documents. `SnapshotSource.peek` is the hot path and **never** does I/O.
  Per-family capacity is derived by `DocumentBudget` (`SNP-24`) from the documents' heap share and resident documents,
  recomputed on revalidation and before eviction — nothing configures it.
- **Stage timeouts (`PIP-33`)**: add a stage timeout or any value derived from `cosec.pipeline.timeout` as a named
  fraction in `StageBudgets`, update the startup line and `wiki/operations/configuration.md#computed-not-configured`;
  **never** add a new timeout property.
- **Memory bounds (`STA-12`)**: add any cache size or queue capacity held for performance as a share in `HeapBudget`
  (the sum **must** stay at or under half the heap; the documents' quarter is divided by `DocumentBudget`), back it with
  a measured entry-size test, update the startup line and `wiki/operations/configuration.md#computed-not-configured`;
  **never** add a count property, and measure nothing on the request path.
- **Workload vs person (`IDN-44`..`IDN-46`, `WorkloadCredentialTest`)**: read whether a principal is a person or a
  workload through `AuthenticatedPrincipal.workload` (backed by closed `Identity.Credential.kind`, `TokenSubject.kind`,
  `VerifiedToken.kind`), **never** the authentication method name (which is a label) or `apiKey` alone; anything other
  than `person` is treated as a workload.

## Client contract (`PIP-25`)

Any change to what a client receives (problem types, statuses, headers, bodies, `CoSec-*` headers, token pair, token
claims, served refresh/logout routes) **must** update:

- `contract/` via `./gradlew :runtime:updateClientContract :jwt:updateClientContract`,
- `wiki/integration/clients.md` (its claims table is held to `contract/token/claims.json` by `pnpm check:docs`),
- `typescript/cosec-fetcher` in the same PR (its contract and host tests fail otherwise), and
- `skills/cosec-client` where it states the answer.

Removing or changing a member, value, status, or header in `contract/` requires `!` in the PR title.

## Verification & docs

Run `./gradlew :runtime:check :spring-boot:check :e2e:check` after changes here (Redis required for `:spring-boot` and
`:e2e`). Update the matching wiki pages in the same PR: `wiki/architecture/overview.md` (pipeline/invariants),
`wiki/integration/web.md` (status codes/adapters/context), `wiki/integration/checks.md` (`AuthorizationChecker`),
`wiki/operations/observability.md` (decision listeners/audit/metrics/spans), `wiki/policies/rate-limiting.md`
(`RateLimit-*`/`Retry-After` headers), and `wiki/operations/storage.md` (snapshots/Redis keys).
