# AGENTS.md — `cosec-document`

Module rules for `core/document/` (`me.ahoo.cosec.document`). Universal invariants, boundaries, and feedback commands
live in the root [`AGENTS.md`](../../AGENTS.md).

## Ownership & boundaries

- Holds the formats CoSec stores and exchanges: policy documents with their codec, compiler, and `RoleExpansion`
  (`document/`), format descriptors (`document/format/`), route maps (`document/route/`), the `CoSec-Identity` codec
  (`document/identity/`), the shadow window codec (`document/shadow/`), and `CoSecJson.mapper` (`document/json/`,
  `@InternalCoSecApi`).
- Depends on `engine`, `spi`, and Jackson **only** (`DependencyRulesTest`); the root build leaves out the SLF4J default
  so document readers never bring the request path. `JacksonSignatureTest` keeps Jackson types out of public signatures.
- `PolicyDocumentCompiler` implements `spi.snapshot.SnapshotCompiler`. A format's descriptor and its codec live here
  together.
- `SnapshotDocuments` is the only factory allowed to construct `SnapshotDocument` (reads header from bytes, `SNP-12`,
  `SnapshotDocumentMakersTest`).
- Same coroutine/host boundaries as `runtime/` (`RuntimeBoundaryTest`): no `reactor.*`, Spring, Servlet API,
  `runBlocking`, `GlobalScope`, `Dispatchers.IO`, or `runCatching`. Internal package edges obey `PackageLedger`.

## JSON Schemas (`schema/<line>/`)

- `schema/<line>/*.schema.json` is generated from `DocumentFormats` (`document/format/`), where `<line>` is
  `DocumentFormats.SCHEMA_LINE` (`"8.1"`).
- Run `./gradlew :document:generateSchemas` after changing a format descriptor (`PolicyDocumentFormats`).
  `verifySchemas` (in `check`) fails when stale, `SchemaConformanceTest` fails when descriptor and codec disagree, and
  `SchemaLineTest` holds `SCHEMA_LINE` to the project's major.minor version.
- Every PR changing a document format updates: the codec and compiler here, `PolicyDocumentFormats` + `generateSchemas`,
  `cosec-control-sdk`'s typed entries (`DocumentJson.MEMBERS` and classes; `TypedWireTest` fails otherwise),
  `wiki/policies/language.md` (plus `role-permissions.md` / `rate-limiting.md` when relevant),
  `wiki/operations/upgrading.md#how-the-promise-is-kept`, and `skills/cosec-policy-author`.
- The docs site serves `schema/` at `https://cosec.ahoo.me/schema/<line>/` (each file's `$id`). **A released line's
  directory is never rewritten.** Moving `main` to a new line: set `SCHEMA_LINE`, run `generateSchemas`, commit the new
  directory, and leave the old one untouched.

## Security & evolution rules

- **Attribute references (`CND-5`)**: every place a document reads an attribute (condition operand, rate limit `key`, or
  anything added later) **must** resolve through `ConditionChecker.attribute`, which refuses credential headers; **never**
  call `Attribute.parse` directly.
- **Role expansion (`RFC 0012 §6`)**: roles and short-form permissions (`action` on a catalog entry) stay in short form
  in stored documents. Every reader of what a document grants (policies or bindings, data plane or control plane) **must**
  read through `RoleExpansion.effective`.
- **Stored records & identity header (`SNP-27`, `SNP-28`, `IDN-41`, `IDN-42`, RFC 0014 R1/R2)**: adding a member to a
  stored record or `CoSec-Identity` requires updating its member table (`StoredMembers` / `IdentityMembers`) with what
  absence means and whether ignoring it or an older writer dropping it would widen access; a member that would widen is
  added **only** through `crit`.

## Verification

Run `./gradlew :document:check :runtime:check :control:check :conformance:check` after changes here.
