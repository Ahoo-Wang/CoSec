# AGENTS.md — `cosec-control` (and `control-sdk` / `control-http`)

Module rules for `core/control/` (and its facade `core/control-sdk/` and HTTP client `extensions/control-http/`).
Universal invariants, boundaries, and feedback commands live in the root [`AGENTS.md`](../../AGENTS.md).

## Ownership & boundaries

- **Only** `cosec-control` writes policy documents: changes are validated, compiled, shadowed against live traffic, and
  approved before publish, and every write is authorized through the pipeline.
- `ControlBoundaryTest` enforces that every class in `cosec-control` stays under `me.ahoo.cosec.control`, **never**
  references Spring, `reactor.*`, coroutine/Reactive Streams bridges, or Redis clients, **never** calls `runBlocking`,
  `Dispatchers.IO`, or `GlobalScope`, and uses no reflective Jackson binding or AOT-hint-requiring reflection. Internal
  package edges obey `PackageLedger`.
- `LocalControlService` (`control/local/`, `@InternalCoSecApi`) implements `ControlService` in process.
- **`cosec-control-sdk`** (`core/control-sdk/`, `me.ahoo.cosec.control.sdk`, `CTL-65`, `CTL-76`): defines
  `ControlService`, `ControlCaller`, `ControlRefusedException`, and the typed `ControlClient` (strict on document
  entries so applying back what was read **never** drops unknown members; lenient on answers; held to `schema/<line>/`
  and `contract/control/` by `TypedWireTest`). Depends on `api`, `spi`, and `document` — **never** on `runtime` or
  `control` (`DependencyRules.DOCUMENT_ONLY`).
- **`cosec-control-http`** (`extensions/control-http/`, `CTL-77`): implements `ControlService` over HTTP to a
  control-plane host's service port; depends on `control-sdk`, plus `runtime` solely for mapping a request's principal
  into `CoSec-Identity`.
- **Never trust the caller**: a `ControlService` caller states who acts and is **never** trusted for what it may do;
  every call is decided by policies and recorded by the route's own code path.
- **What a document grants** (policies, bindings) is read through `RoleExpansion.effective`, or a role grants through a
  path nothing analyzed (RFC 0012 §6).
- **Person or workload** is read from `AuthenticatedPrincipal.workload` (`IDN-44`), **never** from the credential's
  method name, a label.
- **A new member of a stored record** (`ChangeMembers`): its table says what its absence means and whether an older
  reader ignoring it, or an older writer dropping it, would widen; one that would is added **only** through `crit`
  (`SNP-27`, `SNP-28`).

## Calls, HTTP contracts & autonomous writers

- **Adding or changing a `ControlService` call**: update `RoutedControlService` (the one route table both
  implementations share), `ControlClient`'s typed call, `ControlServiceParityTest`'s script (`CTL-77`, which runs through
  both), and the service profile it belongs to (`CTL-58`, `CTL-65`).
- **Control API contract (`CTL-61`)**: every answer (change members, listing, propagation, closed vocabularies,
  `conflict.json` `CTL-80`, `change-check.json` `CTL-78`, `instances.json` `CTL-89`, route audit kinds) is written
  member-by-member by its codec in `control/api/`, **never** copied from the stored record. Update `contract/control/`
  with `./gradlew :control:updateClientContract`, keep `AnswerJson.CHANGE_READ` / `CHANGE_UNREAD` and closed sets in
  `cosec-control-sdk` exact, and update `wiki/policies/testing.md#what-a-change-answers`. Removing or changing a member
  or closed-set value requires `!` in the PR title.
- **Writing documents without a person (`CTL-79`)**: before changing the trust root, the role class
  `cosec:manage-roles`, or any autonomous writer, **ask first**, prove the bound in `RoleClassBoundsTest` before
  admitting anything, and update `wiki/policies/role-permissions.md`, `wiki/policies/testing.md`, and
  `wiki/guide/security-model.md`.

## Verification

Run `./gradlew :control:check :control-sdk:check :control-http:check :spring-boot:check :conformance:check` after
changes here (Redis required for `:spring-boot:check`). Changed validation, simulate, shadow, approval or analysis:
update `wiki/policies/testing.md`.
