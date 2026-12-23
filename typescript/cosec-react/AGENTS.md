# AGENTS.md — @ahoo-wang/cosec-react

Package-specific rules for `@ahoo-wang/cosec-react`. Workspace setup, dependency catalog, Prettier, versioning,
host tests, and releasing are in [`../AGENTS.md`](../AGENTS.md).

## Build & Run Commands

```bash
# Build this package (needs cosec-fetcher built: packages import each other through dist)
pnpm --filter @ahoo-wang/cosec-react build

# Run tests (and the API report)
pnpm --filter @ahoo-wang/cosec-react test

# Run a single test file
pnpm --filter @ahoo-wang/cosec-react exec vitest run test/cosec/RouteGuard.test.tsx

# Lint and type-check (sources, tests, and host tests)
pnpm --filter @ahoo-wang/cosec-react lint
pnpm --filter @ahoo-wang/cosec-react typecheck

# Rewrite the API report after an intended public signature change
pnpm --filter @ahoo-wang/cosec-react exec pnpm test:api -u

# Clean
pnpm --filter @ahoo-wang/cosec-react clean
```

## Testing & Layout

- Vitest with `globals: true`, `jsdom`, `@vitest/coverage-v8`, and `@testing-library/react`.
- Public hooks and components live in `src/cosec/` (`useSecurity`, `SecurityContext`, `RouteGuard`,
  `RefreshableRouteGuard`); unexported internal hooks (`useLatest`, `useStoredToken` over `useSyncExternalStore`) live
  in `src/internal/`.
- Tests mirror `src/` under `test/cosec/` (`sessionRaces` and `renderPurity` hold race and render-purity tests) and
  `test/internal/`. `pnpm test` runs with `--coverage` and checks `test/api/cosec-react.api.md`.
- Builds with the React compiler (`vite.config.ts`: `@vitejs/plugin-react`, `@rolldown/plugin-babel`, and
  `babel-plugin-react-compiler`).

## Dependencies

- Peer dependencies: `@ahoo-wang/cosec-fetcher` (`workspace:~`) and `react` (19).
- No shared state with another package: must not depend on `@ahoo-wang/fetcher-react` or `@ahoo-wang/fetcher-cosec`
  (`scripts/package-check.mjs` fails when the consumer's tree holds `@ahoo-wang/fetcher-cosec`).

## Lint & Workflow

- `eslint.config.js` enables `eslint-plugin-react-hooks` (`recommended-latest`); the React compiler runs via
  `babel-plugin-react-compiler` in `vite.config.ts`.
- `pnpm lint` runs `eslint --max-warnings 0 .` across sources and tests (zero warnings).
- Conventional commits: `feat(react):`, `fix(react):`, `test(react):`.
- Version is synced manually with root `gradle.properties` (`TypeScriptWorkspaceTest` keeps them equal).

## Boundaries

- ✅ Writing new tests; a new hook that reads only the token storage
- ⚠️ Changing a public signature: changes `test/api/cosec-react.api.md`, and requires `!` in the PR title when breaking
- ⚠️ Anything that decides in the browser what the server decides: the guards are a UI convenience only
- 🚫 A hook that sends a request of its own: requests belong to `@ahoo-wang/cosec-fetcher`
- 🚫 Importing from `@ahoo-wang/fetcher-cosec` or `@ahoo-wang/fetcher-react`
