# Contributing to CoSec

Thanks for helping improve CoSec. This guide describes how work flows from an issue to a release, and the
quality bar every change has to meet. For a tour of the codebase and the invariants every change must keep, read the
[architecture overview](https://cosec.ahoo.me/architecture/overview).

**Read [AGENTS.md](AGENTS.md) before you change code.** It is the contributor's reference, for people as much as for
coding agents: the commands to run ([Feedback loop](AGENTS.md#feedback-loop): one module's `check`, the conformance
suite, the ABI dump, the benchmarks, the TypeScript packages), the invariants a change must keep, and
[Where a change has to land](AGENTS.md#where-a-change-has-to-land): for each kind of change, the pages, schemas, skills
and guard tests that change with it. A pull request that changes behavior and none of those is incomplete.

## 1. Start from an issue

Every change is traceable to an issue that states the requirement:

- **Bugs**: use the *Bug report* form: version, expected vs. actual behavior, and steps to reproduce.
- **Features**: use the *Feature request* form: the problem, the proposed behavior, and **acceptance
  criteria** that the change must satisfy.
- **Skills**: use the *A skill is wrong* form when an installed agent skill says something wrong or was not loaded.
- **Security vulnerabilities**: do **not** open a public issue. Follow [SECURITY.md](SECURITY.md).

Small fixes (typos, docs) may go straight to a pull request.

## 2. Branching model

CoSec uses trunk-based development, with maintenance branches for earlier major versions:

| Branch | Line | Takes |
|---|---|---|
| `main` | The 8.x line | All changes; always releasable |
| `7.x` | 7.x, cut at `v7.0.0` | Security and critical fixes only, until 2027-05-26 (6 months after 8.0.0, released 2026-11-26) |
| `release/6.1.x` | 6.1.x | Security fixes only |

- Work happens on short-lived topic branches named after the change type, e.g. `feat/tenant-scoped-cache`
  or `fix/remote-ip-resolution`.
- Changes reach every branch only through pull requests, never by direct push.
- Keep a branch current by merging `main` into it. Do not rewrite history that others have reviewed.
- **A fix needed on more than one line goes to `main` first.** After it merges, backport it with a cherry-pick pull
  request into each maintenance branch that needs it (`7.x`, `release/6.1.x`), titled like the original. Do not
  open the fix against a maintenance branch first.

## 3. Commits and pull request titles

Pull request titles follow [Conventional Commits](https://www.conventionalcommits.org/). A check enforces
this because the title drives labels, release notes, and the next version number:

```
<type>(<optional scope>)<optional !>: <description>
```

| Type | Use for | Release notes |
|---|---|---|
| `feat` | new behavior | 🎉 New Features |
| `fix` | bug fixes | 🐛 Bug Fixes |
| `perf` | performance improvements | ⚡ Performance Improvements |
| `docs` | documentation only | 📚 Documentation Updates |
| `refactor`, `test`, `build`, `ci`, `chore`, `style`, `revert` | everything else | 🔨 Maintenance |
| `fix(deps)` / `chore(deps)` | dependency updates | 🤖 Dependency Updates |

Mark breaking changes with `!` after the type (`feat!: ...`) or a `BREAKING CHANGE:` paragraph in the
description. They are listed under 💥 Breaking Changes and require a major version.

**ABI dumps and `!`.** Every published library module keeps its public ABI in `api/<project>.api` (see section 4).
From 8.0.0 on, a pull request that removes or changes a line of a dump is a breaking change and its title carries `!`.
The one exception is a line of an `@ExperimentalCoSecApi` declaration: removing or changing it is not a breaking change
and needs no `!`; the description names the experimental declarations it changes. A dump change that only adds lines
needs no `!` either. Nothing checks the title against the dumps: the author and the reviewer do.

## 4. Coding conventions

- Kotlin 2.x targeting Java 21; formatting follows [.editorconfig](.editorconfig).
- [Detekt](config/detekt/detekt.yml) with `detekt-formatting` runs as part of `check`. It auto-corrects
  formatting locally, so commit the corrected files.
- Every source file starts with the Apache-2.0 license header in
  [config/detekt/license.template](config/detekt/license.template). Detekt fails the build otherwise.
- Public contracts are interfaces in `cosec-api`, extension points (ports) in `cosec-spi`; documents and schemas live
  in `cosec-document`, the pipeline and snapshots in `cosec-runtime`, and each technology in its own module. See the [architecture overview](https://cosec.ahoo.me/architecture/overview).
- Each public declaration has a [stability level](https://cosec.ahoo.me/architecture/extending#stability-levels): an
  interface applications implement carries `@CoSecSpi`, API that may still change in a minor release
  `@ExperimentalCoSecApi`, and what only CoSec's own modules call `@InternalCoSecApi`.
- `check` fails when a module's public ABI no longer matches its dump, `api/<project>.api`. When the change is
  intended, regenerate the dump with `./gradlew :<project>:updateKotlinAbi` and commit it with the change, so the
  reviewer sees every signature that changed.

## 5. Tests and coverage

A change is done when `check` passes for every module it touches and for the modules that depend on them; the
[Feedback loop](AGENTS.md#feedback-loop) lists the commands and says which checks belong on CI rather than on a
laptop (the stress, mutation and full benchmark runs). The documentation has its own checks, `pnpm check:docs` and
`pnpm build` in `wiki/`, described in [`wiki/AGENTS.md`](wiki/AGENTS.md).

```bash
./gradlew check                                   # tests + detekt for all modules
./gradlew :document:test --tests "me.ahoo.cosec.document.*"
./gradlew :code-coverage-report:codeCoverageReport
```

- **Unit tests**: JUnit 6 (Jupiter), MockK and FluentAssert, next to the code they cover.
- **Dependencies** resolve from Maven Central only, so that your build and CI's resolve the same jars. To test CoSec
  against a library you published to `~/.m2` (a local CoCache or CosId, say), pass `-Pcosec.mavenLocal` or set it in
  `~/.gradle/gradle.properties`: then `mavenLocal()` comes first, and whoever sets it knows the local jar wins.
- **Integration tests** run against real infrastructure. The Redis-backed modules (`REDIS` in `scripts/ci/plan.py`:
  `cocache`, `social`, `spring-boot`, `migrate`, `e2e`, `compat`) expect Redis on `localhost:6379`:
  `docker run -d --name cosec-redis -p 6379:6379 redis:7`.
- **Coverage gates** (Codecov): changed lines need **≥ 80 %** coverage, and overall project coverage
  must not drop by more than 1 %.
- **Performance claims** come with a JMH benchmark (`src/jmh`), e.g.
  `./gradlew :engine:jmh -PjmhIncludes=EngineAuthorizationBenchmark`.
  That task runs one short iteration; for a before/after comparison run the benchmark jar as described in
  [Measuring](https://cosec.ahoo.me/architecture/overview#measuring), including
  `-jvmArgsAppend -Dlogback.configurationFile=…`, or the forked JVMs log at DEBUG and skew the results.

## 6. Pull requests and code review

- Fill in the pull request template: linked issue, what changed, and how it was tested.
- All CI checks must pass: `CI` (affected project groups' tests and detekt, workflow lint, docs, Kubernetes manifests,
  and TypeScript workspace/host checks, selected by `scripts/ci/plan.py`), Codecov, CodeQL, and the semantic title check.
- Approving reviews are not required: only maintainers can merge, and [CODEOWNERS](.github/CODEOWNERS) are
  requested as reviewers automatically. Review conversations must be resolved before merging.
- Reviewers check correctness (including fail-closed behavior for security decisions), tests, public API
  compatibility (the diff of the `api/*.api` dumps), and documentation.
- Labels are applied automatically from changed paths and the PR title.

## 7. Releases and semantic versioning

CoSec follows [Semantic Versioning](https://semver.org/):

- **MAJOR**: breaking changes to public APIs, configuration properties, or authorization semantics.
- **MINOR**: backwards-compatible features.
- **PATCH**: backwards-compatible fixes.

To release, bump `version` in [gradle.properties](gradle.properties) via a pull request on the branch of that
line (`main` for 8.x, `7.x` for 7.x patches), then publish a GitHub release tagged `vX.Y.Z` from that branch.
On `main`, the same pull request sets `newTag` in [k8s/base/kustomization.yaml](k8s/base/kustomization.yaml) and in
[k8s/control/kustomization.yaml](k8s/control/kustomization.yaml) to the new version: the gateway and the control images are
tagged with release versions, never with a `-SNAPSHOT` one (`ControlManifestsTest` holds the two tags equal).
Release candidates (`vX.Y.Z-rc.n`) are released the same way, and only with the maintainer's confirmation. A pre-release is spelled in lowercase, `-alpha.n`, `-beta.n` or `-rc.n`: semantic versioning orders pre-release identifiers in ASCII, so an uppercase `-RC1` would sort below `-beta.9` for npm, whose packages carry the same version (`TypeScriptWorkspaceTest` holds the spelling). Publishing the release triggers the
[Packages Deploy](.github/workflows/package-deploy.yml) workflow (Maven Central and GitHub Packages).
Publishing the release also publishes the TypeScript packages (`@ahoo-wang/cosec-fetcher`, `@ahoo-wang/cosec-react`) to npm under the same version: the `npm-publish` job of that workflow fails before it builds anything unless the tag, `gradle.properties` and both `package.json` files agree, and a pre-release goes to the `alpha`, `beta` or `rc` dist-tag, never `latest` ([`typescript/AGENTS.md`](typescript/AGENTS.md#releasing)).
Then move `cosec-previous` to the release ([`test/compat/AGENTS.md`](test/compat/AGENTS.md#rules)).
Release notes are generated from pull request labels ([.github/release.yml](.github/release.yml)).

## 8. License

By contributing, you agree that your contributions are licensed under the
[Apache License 2.0](LICENSE).
