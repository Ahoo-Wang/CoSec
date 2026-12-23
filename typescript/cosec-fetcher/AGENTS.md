# AGENTS.md — @ahoo-wang/cosec-fetcher

Package-specific rules for `@ahoo-wang/cosec-fetcher`. Workspace setup, dependency catalog, Prettier, versioning,
host/system tests, and releasing are in [`../AGENTS.md`](../AGENTS.md).

## Build & Run Commands

```bash
pnpm --filter @ahoo-wang/cosec-fetcher build
pnpm --filter @ahoo-wang/cosec-fetcher test
pnpm --filter @ahoo-wang/cosec-fetcher exec vitest run test/cosecConfigurer.test.ts
pnpm --filter @ahoo-wang/cosec-fetcher lint
pnpm --filter @ahoo-wang/cosec-fetcher typecheck
pnpm --filter @ahoo-wang/cosec-fetcher exec pnpm test:api -u
pnpm --filter @ahoo-wang/cosec-fetcher clean
```

## Testing

- Vitest with `globals: true` and `@vitest/coverage-v8`.
- Unit tests live in `test/*.test.ts` (mirroring `src/`). `pnpm test` runs with `--coverage` and checks
  `test/api/cosec-fetcher.api.md`.

## Key Concepts & Invariants

- **CoSecConfigurer**: Main entry point wiring all interceptors onto a Fetcher instance (`src/cosecConfigurer.ts`).
- **Authorization & request trust**: Only trusted absolute URLs receive the Bearer token, CoSec headers, and tenant and
  owner path variables. `isTrusted` defaults to `sameOriginTrust` (the origin of an absolute `baseURL` and the page's);
  there is no "trust everything" constant — an application must write `() => true` itself.
- **Error handling**: Reads the CoSec 8.0 `problem+json` type of a refusal (`src/problem.ts`; `resolveCoSecProblem` is
  internal). `token-expired` (and a `401` with no CoSec problem) triggers token refresh + retry; `unauthorized`,
  `token-revoked`, and `token-invalid` are not refreshed (the last two remove the stored pair); `forbidden` goes to
  `onForbidden`, `scope-rejected` to `onScopeRejected`; `429`/`503`/`500`/`400` never touch the session.
- **Error hygiene (`src/errors.ts`)**: `RefreshTokenError` and `RefreshUnavailableError` carry the CoSec problem and
  status. None of the error classes (`RefreshTokenError`, `RefreshUnavailableError`, `RefreshSessionChangedError`,
  `LogoutUnconfirmedError`, `TenantSwitchError`) keeps the underlying error of a refresh or logout request, whose body
  contains the token pair: a cause is copied by name and message only.
- **Refresh under rotation**: Only a `401` from the refresh route ends the session. An attempt whose outcome is unknown
  is retried with the same pair only inside `rotationLeeway` of the first attempt (`IDN-16`); the timestamp is stored
  next to the pair and never slides. After the window, one attempt per call (cannot be made safe). Read the comment on
  `JwtTokenManager.sendRefresh` before changing it.
- **Tenant switch**: `CoSecTenantSwitcher` sends a tenant switch with the pair; `JwtTokenManager.switchTenant` owns the
  lock, the `401`, and the store. It waits for refreshes, refreshes an expired access token, then sends under the
  refresh lock (in-process refreshes wait for it); a `401` removes the pair and notifies once, anything else keeps it,
  and nothing is retried (the server does not rotate a pair presented to switch, `IDN-22`).
- **Multi-tenant & app**: No `CoSec-Space-Id` goes on the refresh call or on a request with no token (an anonymous
  request declaring a space is `401`, `SCP-3`). CoSec 8.0 reads the app from the token's `aud`; there is no `appId`
  option and no `CoSec-App-Id` header is sent.
- **Device ID**: Persistent device identification (`src/deviceIdStorage.ts`) for security tracking.

## Dependencies, Versioning & Workflow

- Peer dependencies (via `catalog:peers`): `@ahoo-wang/fetcher`, `@ahoo-wang/fetcher-eventbus`,
  `@ahoo-wang/fetcher-storage`.
- Version is synced manually with root `gradle.properties` (`TypeScriptWorkspaceTest` fails on mismatch).
- Conventional commits: `feat(cosec):`, `fix(cosec):`, `test(cosec):`.

## Lint

- `pnpm lint` runs `eslint --max-warnings 0 .` over sources and tests.
- `no-console` is an error in `src/` (a library writes nothing to the console).
- No public declaration may use `any`; tests type their mocks (`as unknown as X`, never `any`).

## Boundaries

- ✅ Adding new interceptor types for auth flows, new token storage strategies, and new tests
- ⚠️ Changing token refresh logic — affects all authenticated API calls
- ⚠️ Modifying JWT parsing — security-sensitive, test thoroughly
- 🚫 Breaking `CoSecConfigurer` API
- 🚫 Changing the 401/403 error handling contract — used by `@ahoo-wang/cosec-react`'s `RouteGuard` (callbacks receive
  the exchange, and the problem as a second argument only when there is one)
- 🚫 Sending a refresh again after its `rotationLeeway` window without documenting it: it revokes the session if the
  first attempt was recorded
- 🚫 Removing token refresh retry logic without replacement
