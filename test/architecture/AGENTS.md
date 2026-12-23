# AGENTS.md — `test/architecture`

Module rules for `test/architecture/` (`./gradlew :architecture:check`, RFC 0011 §5). Universal invariants, boundaries,
and feedback commands live in the root [`AGENTS.md`](../../AGENTS.md).

The root build writes each project's declared and resolved dependency facts via `architectureFacts`.

## Adding a module or dependency

- Adding a Gradle module: register it in `settings.gradle.kts`, `ProjectListTest`, `.github/labeler.yml`, and
  `wiki/architecture/overview.md`.
  - The root `build.gradle.kts` **publishes** every module not in its `testOnlyProjects` or `serverProjects`: put a
    test-only or server module there and in `UNCOVERED` of `scripts/ci/plan.py`.
  - A test-only module goes in `ProjectListTest.UNREPORTED`, any other in `.github/ISSUE_TEMPLATE/bug_report.yml`.
  - A module of `core/`, `backends/`, `edge/`, or `extensions/` goes in `DependencyRules.ALLOWED`, or **nothing** checks
    its edges; a backend or extension that uses Spring names what it uses in `SourceRulesTest.SPRING_TECHNOLOGY`.
  - One whose tests need Redis goes in `REDIS` of `scripts/ci/plan.py`.
- Adding a dependency edge requires updating `DependencyRules.ALLOWED` or adding a reviewed reason in
  `DependencyRules.EXCEPTIONS`.

## Dependency & source boundaries

- **`DependencyRulesTest`**: declared main dependencies point inwards (`DependencyRules.EXCEPTIONS` for reviewed
  exceptions).
  - `annotations`, `api`, `model`, `engine` resolve Kotlin stdlib **only**; `spi` adds coroutines; `document` adds
    Jackson (no SLF4J default on any of these).
  - `runtime`, `control`, `control-sdk` **never** resolve Reactor, Spring, Servlet API, or Redis clients.
  - No backend declares `runtime` or resolves it at run time (compile classpath excluded: `cocache` implements
    `ControlStore` via `compileOnlyApi(:control)`); `openapi` and `control-sdk` are `DOCUMENT_ONLY` (no `runtime`).
  - **Only** `cosid` and `spring-boot` may reference or bring CosId (`DependencyRules.COSID_OWNERS`).
- **`SourceRulesTest`**:
  - Reactor **only** in edge and host, plus `cocache`'s reactive Redis client internally (**never** in its public
    signatures); no Spring, Servlet API, or Redis client in `api/` and `core/`.
  - No backend class references `runtime`. Backends reach `control` **only** through `BACKEND_REACH` ports and
    `document` **only** through `CoSecJson`, `StoredFormat`, `StoredRecord`, `StoredMembers` (record members, never a
    document's), `ShadowCodec`, and `SnapshotDocuments` (header only) — a backend stores bytes and **never** reads what
    a document grants.
  - `kafka` reaches `control` **only** through `me.ahoo.cosec.control.audit.` (`ChangeListener`).
  - `testkit` uses Reactor, Spring, and Servlet API **only** in `me.ahoo.cosec.testkit.webflux` and `.webmvc`
    (`compileOnly` adapters; reviewed exception in `ApiVariantTest`).
  - Opt-ins to `@InternalCoSecApi` are allowed **only** in CoSec's own Kotlin sources (not `platform/`), **never** in
    doc samples. One package belongs to one module.

## API stability, metadata & structure ledgers

- **Signatures & stability**:
  - `JacksonSignatureTest`: no Jackson in `api/`/`core/`/`testkit` public signatures, no Reactor in `cocache`, no
    JWT-library type in `jwt` (`JwtSigning`), no JustAuth in `social` (except reviewed supertype).
  - `SpiMarkerTest`: `@CoSecSpi` on every implementable public interface of `cosec-spi` and every extension point in
    `wiki/architecture/extending.md`, and on nothing else.
  - `KotlinTimeSignatureTest` (no `kotlin.time` in public/SPI signatures), `ConstructibleApiTest`, `AbiDumpTest`,
    `PublicApiStabilityTest` (no public signature names `@InternalCoSecApi`; no stable signature names
    `@ExperimentalCoSecApi`; public `data class`es require a reason in `REVIEWED_VALUES`).
  - `ApiVariantTest` and `PublishedMetadataTest`: no imported platform (`:dependencies` is internal and unpublished),
    every dependency versioned, no test/build tools, POM runtime matches `runtimeElements` (`compileOnlyApi` becomes
    `provided`), no `cosec-runtime` in backend/document-only POMs, exact `cosec-bom`. `CatalogTest` checks unused
    catalog entries and `wiki/guide/introduction.md#what-cosec-needs-from-your-build`.
  - `TypeScriptWorkspaceTest` and `MavenLocalGuardTest` guard the TS workspace and `-Pcosec.mavenLocal`.
- **Structure ledgers (RFC 0013 §8.1)**:
  - `SourceSizeTest` (main file ≤ 400 lines or `SourceSizeLedger`), `TypesPerFileTest` (one non-private top-level type
    or cohesive family, or `TypeLedger` — a port and its impl, or a class and a behavioural helper, are **not** a
    family), `PackageDependencyTest` (`PackageLedger` for `runtime`, `control`, `document`), and `DetektSuppressionTest`
    (`RECORDED`; every structure `@Suppress` requires `// B<n>: …` or `// stays: …` on the line above it).
  - Every ledger fails **both** on unrecorded growth and when code improves without shrinking the ledger: lower caps,
    remove entries/edges, and lower `RECORDED` when cleaning up; **never** raise a recorded limit without review.
