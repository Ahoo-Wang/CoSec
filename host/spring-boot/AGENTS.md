# AGENTS.md — `cosec-spring-boot`

Module rules for `host/spring-boot/`. Universal invariants, boundaries, and feedback commands live in the root
[`AGENTS.md`](../../AGENTS.md).

## Wiring & module checks

- `cosec-spring-boot` brings `cosec-runtime`, `cosec-login`, and `cosec-jwt`, and auto-configures every other module it
  finds on the classpath (`compileOnly` in its build, `@ConditionalOnClass`): applications add technology modules
  directly.
- **`CoSecModuleCheckAutoConfiguration` (`STA-1`)**: fails startup, naming the artifact, when an enabled feature lacks
  its required module (web stack adapter, Redis API keys, required Kafka audit, etc.). Update it and
  `wiki/guide/introduction.md#modules` whenever wiring a new module or feature requirement.
- **CosId**: **only** `cosec-cosid` and `cosec-spring-boot` (which wires it) may reference or bring CosId
  (`DependencyRules.COSID_OWNERS`).

## Properties & environment variables

- Follow **Computed, not configured** (root [`AGENTS.md`](../../AGENTS.md)): every `cosec.*` property or default change
  updates `wiki/operations/configuration.md`, and a PR adding a new property **must** state why the value cannot be
  computed.
- **`COSEC_*` environment variable spelling**: Spring joins hyphenated property words (`eviction-check` becomes
  `..._EVICTIONCHECK`, not `..._EVICTION_CHECK`). `EnvironmentVariableSpellingTest` scans `wiki/`, `skills/`, `k8s/`,
  `platform/`, `test/system-*`, root `*.md`, `llms.txt`, and starter main string literals and fails on any `COSEC_*`
  variable that is not a property the starter reads.

## Startup & manifest guards

- Snapshot/control Redis stores lock `ttl` forever and throw on failed reads (`unknown-read: throw`) and deletes via
  `CoSecCacheSpecs.locks`, and verify Redis `maxmemory-policy noeviction` (`SNP-3`).
- `ReplicaReads` fails startup when a Lettuce factory behind the Redis templates CoSec injects reads from replicas.
  CoCache's own client, which reads the snapshot and control documents, is not checked: **never** set a `ReadFrom` on
  it.
- `ControlManifestsTest` validates `k8s/control/` ports, probes, NetworkPolicies, boundary-check Job, and that `newTag`
  matches `k8s/base/kustomization.yaml`.
- `WebAdapterParityTest` checks parity across WebFlux, WebMvc, and Gateway adapters (including `cosec-testkit`'s web
  bindings).

## Verification & docs

`:spring-boot:check` requires Redis on `localhost:6379` (pass `--rerun` to bypass a cached test run). Integration-step
changes also update `wiki/guide/quick-start.md` and `skills/cosec-integration`.
