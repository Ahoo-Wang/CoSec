# AGENTS.md — `test/compat`

Module rules for `test/compat/` (`./gradlew :compat:check`, RFC 0014 T). Universal invariants, boundaries, and feedback
commands live in the root [`AGENTS.md`](../../AGENTS.md).

## How the fixture works

- Loads the published previous release (`cosec-previous` in `gradle/libs.versions.toml`) beside this build in its own
  class loader through one side compiled against each (`src/side/kotlin`).
- Both sides read what the other wrote, rewrite it, and share counters on one Redis instance (`localhost:6379`), with
  one `MIX-*` rule per cross-version format.

## Rules

- **`Baseline.from`**: a case that holds **only** from a later release than `cosec-previous` is **not** skipped — it
  **must** still run and fail, so moving `cosec-previous` reports every case that now holds and must be turned on.
- **Adding or changing a cross-version format** (header, token, stored record, document field, Redis key
  layout, counter):
  1. Add or update its `MIX-*` rule in `test/conformance/src/test/resources/rules/MIX/`.
  2. Add a case here through `src/side/kotlin` (using `Baseline.from` when it requires a later reader than
     `cosec-previous`).
  3. Update `wiki/operations/upgrading.md#how-the-promise-is-kept` (and `#what-is-not-supported` when adding an
     unsupported case).
- **After publishing a release**: update `cosec-previous` in `gradle/libs.versions.toml`, copy the side into
  `src/previous/kotlin` if the side changed since, and turn on the cases `Baseline.from` reports.
- **Network-level cross-version test**: `gh workflow run system-test.yml -f previous=<release>` runs that release's
  published gateway and control-plane images in front of this commit's services (`PreviousRelease.LATER` lists, with
  reason, scenarios holding **only** from a later release).

## Verification

`:compat:check` requires Redis on `localhost:6379` (pass `--rerun` to bypass a cached test run).
