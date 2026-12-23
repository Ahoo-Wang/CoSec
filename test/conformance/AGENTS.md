# AGENTS.md — `test/conformance`

Module rules for `test/conformance/` (`./gradlew :conformance:check`). Universal invariants, boundaries, and feedback
commands live in the root [`AGENTS.md`](../../AGENTS.md).

## Normative rule registry & scenarios

- Every normative RFC rule ("must / must not / always", RFC 0008 §3.2) has one JSON file at
  `src/test/resources/rules/<FAMILY>/<ID>.json`. Guard references name the Gradle project (`runtime:SnapshotRecompileTest`,
  `architecture:EnginePurityTest`).
- Every rule that is not `pending` or `superseded` **must** have both a positive and a negative scenario, except
  `build`, `startup`, and `timing` rules, whose named enabled test guards are reviewed in the rule's own file (no
  separate list is kept beside the registry). `verifyRuleCoverage` (in `:conformance:check`) fails if a rule loses its
  coverage.
- The engine level of the scenario format lives in `test/testkit/` and is reused here: change the format in
  `test/testkit/`, not in `test/conformance/`.

## Documentation examples

- Samples for `wiki/scenarios/` live under `wiki/examples/<scenario>/` and are included by both English and Chinese
  pages.
- `DocumentationExamplesTest` compiles their documents, runs their scenarios, decodes their change bodies, and loads
  their route maps (`SchemaConformanceTest` validates them against `schema/<line>/`). Change a sample and its wiki page
  together, and express any claim about a decision as a scenario file.

## Mutation testing (`:conformance:mutationCheck`)

- Patches live in `test/conformance/mutants/`. `:conformance:mutationCheck` is not part of `check`: run a subset
  locally (`./gradlew :conformance:mutationCheck -Pmutants=a,b`) in PRs adding or changing a security property and list
  killed mutants in the PR.
- Each patch is applied sequentially in a shared temporary worktree and requires a failing test that passes again once
  reverted (the control). A local run leaves a Gradle daemon alive for two minutes.
- **Verdict rules**: **only** a failed test in a result file on a build showing the patched code compiled
  (`Recompilation`) counts as a kill.
  - `BUILD_FAILED`: build failed otherwise — re-run.
  - `FAILS_WITHOUT_PATCH`: tests fail without the patch too — fix the flaky test or wrong header.
  - `NOT_RECOMPILED`: patched project's compilation stayed up to date — no kill.
- **Header rules (`MutationCheckTest`)**:
  - A `--tests` name in a header **must** match a test class of its task's project: move test classes and headers
    together.
  - A patch changing code its callers inline (a non-private `inline fun`'s body or defaults, or a non-private
    `const val`) **must** carry `# Inlined: <what>`: its builds compile from source without the build cache so
    incremental compilation does not leave callers with stale bytecode.
- **Refactoring & compiler/lint changes**: `:conformance:check` (`MutationCheckTest`) requires every patch to apply
  cleanly — if refactoring moves code a mutant breaks, rewrite the patch to break the same property where the code now
  lives (its header states what it tests) and run it. Because `check` proves patches apply but **not** that the patched
  tree compiles, any change to compiler flags or lint rules requires a full CI mutation run
  (`gh workflow run mutation.yml --ref <branch>`).
- **Full run**: `gh workflow run mutation.yml` runs on CI **only**, **never** locally (~1 hour, sharded per rule family;
  weekly and on demand; `-f mutants=a,b` for a branch subset; `-f parallel=16` at a release gate **only**). A mutant it
  reports not killed is either a wrong patch or a missing test.
