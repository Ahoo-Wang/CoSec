# AGENTS.md: TypeScript packages

These rules apply under `typescript/`. Root [`AGENTS.md`](../AGENTS.md) governs Kotlin, Gradle, the wiki and
everything else.

CoSec's TypeScript packages are the client of a CoSec application and its React hooks. What a client may rely on is
[`wiki/integration/clients.md`](../wiki/integration/clients.md), and CoSec owns it.

## Packages

| Directory        | Package                    | Built on                                                       |
| ---------------- | -------------------------- | -------------------------------------------------------------- |
| `cosec-fetcher/` | `@ahoo-wang/cosec-fetcher` | `@ahoo-wang/fetcher`, eventbus and storage packages (from npm) |
| `cosec-react/`   | `@ahoo-wang/cosec-react`   | `cosec-fetcher` and React                                      |

Both are published. A new package is a `cosec-*` directory (the glob in `pnpm-workspace.yaml` takes it). Add it here, to
`published` in `TypeScriptWorkspaceTest` (`:architecture`), the labeler, the bug report template (with
`ProjectListTest`) and `llms.txt`, and to `PUBLISH_ORDER` in `scripts/release.mjs` and the pack loops of
`package-deploy.yml` and `ci.yml`, or a release leaves it out silently. Create its npm trusted publisher just before the
first release: unused for two days, it lapses.

## Workspace

A pnpm workspace of its own, apart from `wiki/` (whose lockfile and toolchain stay separate):

- `package.json`: private root (scripts and shared dev tooling only; pins `packageManager`).
- `pnpm-workspace.yaml`: members, dependency catalog, `allowBuilds`, `minimumReleaseAge`.
- `pnpm-lock.yaml`: the only JavaScript lockfile in this workspace.
- `tsconfig.base.json`, `eslint.config.js`, `.prettierrc`: shared configs.

```bash
cd typescript
pnpm install              # CI runs pnpm install --frozen-lockfile
pnpm build                # packages import each other through dist
pnpm lint                 # eslint --max-warnings 0, then inside each package
pnpm format:check         # prettier --check . (includes .md files)
pnpm typecheck
pnpm test
pnpm check:package        # publint + packed tarball resolution
```

- External dependencies go in `catalog` (`pnpm-workspace.yaml`) via `catalog:`; sibling packages use `workspace:`.
- Never add another lockfile, a nested `pnpm-workspace.yaml` or `shamefully-hoist`. A package declares what it uses.
- A dependency's install script runs only when `allowBuilds` names it. Versions published to npm less than a day ago
  are refused (`minimumReleaseAge`).

## Dependency direction

- CoSec's packages depend on fetcher's, never the other way. Every `@ahoo-wang/fetcher*` package comes from npm via
  the catalog as a peer dependency of published packages. Nothing here depends on `@ahoo-wang/fetcher-cosec`.
- Fetcher peer range accepts 6.1.x and 8.x (`^6.1.1 || ^8.0.0-rc.1` in `catalogs.peers`). The workspace develops on
  the lockfile's fetcher 6; CI runs every step of both TypeScript jobs again on the newest fetcher 8
  (`scripts/fetcher-line.mjs`), enforced by `TypeScriptWorkspaceTest`.
- `minimumReleaseAge` has one exemption: on the fetcher 8 CI legs only, the three fetcher packages at the exact
  versions `scripts/fetcher-line.mjs` picks (`minimumReleaseAgeExclude` written into that checkout with
  `minimumReleaseAgeStrict`, so younger transitive dependencies still fail). The committed workspace sets no exemption,
  and fetcher 6 legs install the lockfile as-is.
- Workspace siblings depend on each other as peers (`workspace:~`, rewritten to `~x.y.z` on publish).

## Versions

- One version source: `version` in root `gradle.properties`. Every `package.json` must match it
  (`TypeScriptWorkspaceTest` fails on mismatch). Maven and npm release together under one tag.
- Peer ranges of published packages are a contract: widened by hand or Renovate, never narrowed.

## Code

- Every package's `lint` script must be `eslint --max-warnings 0 .` over sources and tests alike, and no ESLint config
  may ignore a test file (`TypeScriptWorkspaceTest`). Source files carry the Apache 2.0 header; `pnpm format:check`
  checks Prettier across the workspace (including Markdown). Kotlin structure rules (400 lines/file, one type/file) do
  not apply here.
- **Public API report per package** (`test/api/<package>.api.md`, api-extractor): like `api/<project>.api` in Kotlin,
  any changed line is a public change and a removed or changed one is breaking (`!` in the PR title). `pnpm test:api`
  checks it against the build; `pnpm test:api -u` rewrites it, committed on purpose.
- Unit tests may use a fake server and clock for controlled-clock or controlled-failure cases (30s leeway, lost
  response). **Whatever the model asserts about CoSec's answers must also be asserted against `test/client-host`**;
  where they disagree, the host is right and the model is fixed (`wiki/integration/clients.md` defines CoSec's bodies).

## Tests against a real host

`test/client-host` (Gradle project, test sources only) is a real CoSec 8 WebFlux app with in-memory CoCache (no
Redis), serving login, refresh (`cosec.authentication.login.refresh.path`), logout (`logout.path`), and `/test`
switches (counters, header echo, session end, expired login, `503` revocation outage, `500` refresh error). It listens
on `127.0.0.1` only (`localhost` is used as the other origin for trust cases). Never an example of a production host.

```bash
pnpm test:host     # builds test/client-host with Gradle, starts it, runs every package's host tests, stops it
```

- Host tests are `test-host/*.host.ts(x)` with `vitest.host.config.ts`; shared HTTP helpers are in
  `test-host/hostApi.ts` via relative import (no package depends on another's tests or exports it). Apart from
  `pnpm test` (need JVM/Gradle). CI's `typescript-host` job in `.github/workflows/ci.yml` runs them when selected by
  `scripts/ci/plan.py` (`run_typescript_host == 'true'`: PRs changing `typescript/`, `contract/`, or anything
  `client-host` depends on, plus non-PR/fallback runs).
- `scripts/with-host.mjs` owns the host process (`READY <port>`, sets `COSEC_HOST_URL`, stops host when stdin closes).
  On a shared machine: `GRADLE_ARGS="--no-daemon --max-workers=2" pnpm test:host`.
- **No case waits for a token, and none races its lifetime.** `/test/login-expired` issues an already-expired access
  token with live session and refresh tokens; behind-clock tests fake only `Date`
  (`vi.useFakeTimers({ toFake: ['Date'] })`). Assert paths from the wire (`recordWire`: `<path> <status>` in order) and
  host counters, never from timing; no `earlyPeriod` trick.
- Add a host case whenever a unit test asserts what CoSec answers; `:client-host:check` guards the host.

## Tests against a deployed CoSec

The system test (`test/system-test`, [README](../test/system-test/README.md)) runs CoSec as a Docker Compose
deployment (gateway image, backend services, Redis), with `cosec-fetcher` as one scenario.

```bash
COSEC_SYSTEM_GATEWAY_URL=http://127.0.0.1:8080 pnpm test:system   # stack already running
```

- Cases live in `cosec-fetcher/test-system/*.system.ts` with `vitest.system.config.ts`, reusing
  `cosec-fetcher/test-host/support.ts` and `test-host/hostApi.ts` via `scripts/with-system.mjs`.
- `pnpm test:system` starts nothing: only `.github/workflows/system-test.yml` starts the stack and runs it after the
  Kotlin scenarios. Neither `typescript` nor `typescript-host` in `ci.yml` runs it.
- Same rules as host tests: assert paths from the wire, never timing; use login's `accessSeconds` for expired tokens
  so no case waits.

## Releasing

Publishing GitHub release `vX.Y.Z` publishes to npm from `npm-publish` in `.github/workflows/package-deploy.yml`:

1. Prints and asserts Node >= 22.14 and npm >= 11.5.1 (trusted publishing).
2. Asserts the release tag, `gradle.properties`, and every `package.json` carry one version before building
   (`node scripts/release.mjs check <tag>`).
3. Frozen install, build, tests; `pnpm pack` writes tarballs (publish refuses any remaining `workspace:` or
   `catalog:`), `scripts/package-check.mjs --tarballs` checks them, and **those tarballs** are published in order:
   `@ahoo-wang/cosec-fetcher`, then `@ahoo-wang/cosec-react`.
4. Dist-tag follows the version: `-alpha.n` -> `alpha`, `-beta.n` -> `beta`, `-rc.n` -> `rc`, none -> `latest`. A
   pre-release never gets `latest`, and unknown or uppercase pre-releases (e.g. `-RC1`, which sorts below `-beta.9`)
   fail.
5. A version already on npm is skipped only with positive evidence (`npm view <name>@<version> version` prints that
   exact version); `E404` means unpublished; anything else fails the job. `npm view <name> dist-tags` is logged
   afterward (not asserted: the registry can lag).

No npm token is used: each package has an npm **trusted publisher** bound to this repository, `package-deploy.yml`,
and the `npm-publish` environment, with provenance. Renaming the file or environment requires updating npm first.
`scripts/release.mjs` checks each package's `repository.url` (`git+https://github.com/Ahoo-Wang/CoSec.git`, matching
`GITHUB_REPOSITORY` with GitHub's case) and `repository.directory` (`typescript/<package>`).

When `scripts/ci/plan.py` sets `run_typescript == 'true'` (PRs changing `typescript/` or `contract/`, plus non-PR and
fallback runs), `ci.yml`'s `typescript` job rehearses publishing: packs both packages, checks the tarballs, and runs
`npm publish --dry-run` via `scripts/release.mjs` (skipping dry-run if the version is already on npm, while still
checking the tarballs).

## Supply chain

CI jobs use `contents: read`, no secrets, frozen lockfile, and actions pinned by commit SHA. Nothing is published
except by a maintainer-created release in `npm-publish` via OIDC from tarballs that job packed and checked itself
([Releasing](#releasing)).

`Analyze (javascript-typescript)` in `.github/workflows/codeql.yml` (`.github/codeql/codeql-javascript.yml`) runs
CodeQL's `security-and-quality` queries over `typescript/` without a build. On PRs it is gated by
`scripts/ci/codeql_needed.py --language javascript-typescript` (runs when `typescript/` or CodeQL files change, or
when `java-kotlin` skips so the required `CodeQL` check still reports); on `main` and scheduled runs it always runs.
Both it and `CodeQL` are required checks on `main`. Fix alerts in code; never dismiss them.
