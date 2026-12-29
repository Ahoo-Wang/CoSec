---
name: cosec-client
description: "Connect a browser or React application to a CoSec 8.x application with @ahoo-wang/cosec-fetcher and @ahoo-wang/cosec-react - install at the server's version, wire the token pair (storage, Bearer token, refresh under rotation, logout, tabs), handle each CoSec problem type (401 kinds, 403, scope-rejected, 429, 503, 400), switch tenant or app with the token pair, guard routes with React hooks, move from @ahoo-wang/fetcher-cosec, and test client code. Do not use for server side (cosec-integration) or diagnosing server decisions (cosec-troubleshoot)."
---

# CoSec TypeScript Client

`@ahoo-wang/cosec-fetcher` is the client of a CoSec 8.x application, built on `@ahoo-wang/fetcher`;
`@ahoo-wang/cosec-react` is its React hooks. They release with CoSec, at CoSec's version, and speak the contract in
[`contract/`](https://github.com/Ahoo-Wang/CoSec/tree/main/contract). What a client may rely on, in any language:
https://cosec.ahoo.me/integration/clients. This skill adds the TypeScript wiring; the page wins where they differ.

Wire the smallest client that fits the application: keep its HTTP layer, router and state management, and never log,
embed or commit a real token.

## Inspect first

- Which CoSec version the server runs (`8.x`): a CoSec 7 server needs `@ahoo-wang/fetcher-cosec` and
  `@ahoo-wang/fetcher-react`; nothing here works against it.
- Whether the application already has `@ahoo-wang/fetcher-cosec` or `@ahoo-wang/fetcher-react`'s security hooks
  (see [migration-and-testing.md](references/migration-and-testing.md)).
- The paths the server serves: login (always the application's own), refresh and logout
  (`cosec.authentication.login.refresh.path` and `.logout.path`, or custom), and tenant/app switch if any.
- Whether the API is same-origin or cross-origin (CORS), and whether other origins (CDN, second API) must or must not
  receive credentials.
- Whether requests carry a space (`CoSec-Space-Id`), and React or not.

## Install

```bash
pnpm add @ahoo-wang/fetcher @ahoo-wang/fetcher-eventbus @ahoo-wang/fetcher-storage \
  @ahoo-wang/cosec-fetcher
pnpm add @ahoo-wang/cosec-react   # React applications, with react 19
```

- **Version matches the server.** Without a tag, `latest` is the newest 8.x release; pin the server's exact version when
  the two must not drift apart. `beta` and `rc` are old 8.0 pre-releases: never in production. `0.0.0` is a deprecated
  placeholder with no entry point.
- **Peer dependencies:** `cosec-fetcher` needs `@ahoo-wang/fetcher`, `@ahoo-wang/fetcher-eventbus` and
  `@ahoo-wang/fetcher-storage` (`^6.1.1 || ^8.0.0-rc.1`: 6.1.x or 8.x, both tested;
  https://fetcher.ahoo.me/guides/integrations/cosec); `cosec-react` needs `react` (`^19.3.1`) and
  `@ahoo-wang/cosec-fetcher`. Keep exactly one copy of `@ahoo-wang/cosec-fetcher` so hooks and client share one
  `TokenStorage`. Neither depends on `@ahoo-wang/fetcher-cosec` or `@ahoo-wang/fetcher-react`.
- Node `^22.12.0 || ^24.0.0 || >=26.0.0` to build or test (nanoid 6, ES modules only).

## Wire the client

One module creates the client; everything else imports it:

```ts
// cosec.ts
import { Fetcher, ResultExtractors } from '@ahoo-wang/fetcher';
import {
  CoSecConfigurer,
  CoSecTenantSwitcher,
  CoSecTokenRefresher,
  CoSecTokenRevoker,
  type CompositeToken,
} from '@ahoo-wang/cosec-fetcher';

const baseURL = 'https://api.example.com';

export const api = new Fetcher({ baseURL }); // the application's requests: carry the token
const bare = new Fetcher({ baseURL }); // refresh and logout: pair is the body, no CoSec header

export const cosec = new CoSecConfigurer({
  tokenRefresher: new CoSecTokenRefresher({ fetcher: bare, endpoint: '/auth/refresh' }),
  tokenRevoker: new CoSecTokenRevoker({ fetcher: bare, endpoint: '/auth/logout' }),
  tenantSwitcher: new CoSecTenantSwitcher({ fetcher: api }), // only if the app has a switch route
  onUnauthorized: () => window.location.assign('/login'),
  onForbidden: async () => console.warn('Not allowed'),
});
cosec.applyTo(api);

export async function login(username: string, password: string): Promise<void> {
  const pair = await bare.post<CompositeToken>('/auth/login', {
    body: { username, password },
  }, { resultExtractor: ResultExtractors.Json });
  cosec.tokenStorage.signIn(pair);
}

export const logout = () => cosec.tokenManager!.logout();
```

Key wiring and trust invariants:

- **`tokenRefresher` turns authentication on:** without it the configurer only adds `CoSec-Device-Id`,
  `CoSec-Request-Id`, `CoSec-Space-Id` and `{tenantId}`/`{ownerId}` path variables, and `tokenManager` is `undefined`.
- **`tokenStorage.signIn(pair)` is the only way a pair enters the client:** stores `accessToken` and `refreshToken` and
  nothing else. Default storage is `localStorage` (`DEFAULT_COSEC_TOKEN_KEY`, `cosec-token`) with Web Locks across tabs
  (keep foreign scripts off the origin with CSP; declare custom shared storage with `sharedAcrossTabs: true`; without
  `navigator.locks` tabs cannot coordinate).
- **Credentials go to trusted origins only:** `isTrusted` defaults to `sameOriginTrust` (origin of an absolute
  `baseURL` and the page's origin). Untrusted absolute URLs go bare and their `401` never refreshes or ends the session.
  Add another origin explicitly:
  `isTrusted: (url, exchange) => sameOriginTrust(url, exchange) || new URL(url).origin === 'https://files.example.com'`.
- **The token pair goes to trusted endpoints only, with no redirects:** refresh, logout or tenant switch endpoints not
  trusted after resolving against `baseURL` are refused locally (`FetcherError`) before sending. Keep refresh/logout on
  the bare `Fetcher` (or list cross-origin auth hosts in `isTrusted`). Redirects (`307`/`308`) are never followed and
  fail the request while keeping the session.
- **Server prerequisites (`$cosec-integration`):** anonymous `POST` must be permitted on the refresh route; cross-origin
  needs `CorsConfigurationSource` allowing `Authorization`, `CoSec-Device-Id`, `CoSec-Request-Id`, `CoSec-Space-Id` and
  exposing `CoSec-Request-Id`, `RateLimit-Limit`, `RateLimit-Remaining`, `RateLimit-Reset`, `Retry-After`.

## Refresh and logout invariants

A session is a family of pairs; only the newest refreshes, and re-presenting an older pair after
`cosec.jwt.session.rotation-leeway` (default 30s) revokes the whole session.

- **When refresh runs:** proactively when access token expired by device clock (minus `TokenStorage.earlyPeriod`,
  default `0`) and refresh token has not; reactively on `401 token-expired` (or a `401` without a CoSec problem) once,
  then replays the request once (`AUTHORIZATION_RESPONSE_MAX_RETRY = 1`).
- **Single-flight & cross-tab:** concurrent requests share one refresh; tabs on shared storage take turns via Web Lock
  and adopt the refreshed pair.
- **Only `401` ends the session:** a `401` from refresh removes the pair and rejects with `ExchangeError` wrapping
  `RefreshTokenError` (`problem`: `token-expired`, `token-revoked`, `token-invalid`). Any other failure (`400`, `403`,
  `429`, `5xx`, timeout, network) keeps the pair and rejects with `RefreshUnavailableError` (pass `isRefreshRejected`
  only for a custom route using another status). After `429`, the route is not called again for that pair until
  `Retry-After` (capped at 60s).
- **Bounded retry on unknown outcome:** timeouts, network errors, and `5xx` retry with the same pair at
  `refreshRetryDelays` (`[500, 2000]` ms) only while elapsed time since first send is under `rotationLeeway - 5s`. Keep
  `rotationLeeway` (default `30000` ms) <= server leeway and `CoSecTokenRefresher.timeout` (`10000` ms) well below it.
- **Non-replayable body:** a stream body fails with `NonReplayableRequestError` after refreshing; resend with a fresh
  body. A custom `TokenRefresher` on the configured `Fetcher` must set `IGNORE_REFRESH_TOKEN_ATTRIBUTE_KEY` in request
  `attributes` to prevent recursive refresh.
- **Logout (`cosec.tokenManager!.logout()`):** waits for in-flight refresh, posts the pair to `tokenRevoker`, and
  removes the local pair regardless of server outcome. Resolves on `204` or `401`; rejects with `LogoutUnconfirmedError`
  (`problem`, `status`) on `5xx`/network/timeout or missing `tokenRevoker` (warn user the server session may remain
  active until expiry). Use `tokenStorage.signOut()` alone only for an already-ended session.

## What CoSec answers

Every refusal is `application/problem+json` (`type`, `title`, `status`, `code`, `requestId`, optional `traceId`). Branch
on the slug (`getCoSecProblem(error)?.slug` vs `CoSecProblemType`), never on `title`, and handle unknown slugs by status
class (new types may appear in minor releases):

| Status | Slug | The client does | The application does |
|---|---|---|---|
| 400 | `invalid-request` | Nothing; keeps session, no refresh | Treat as client bug (duplicate conflicting `CoSec-*` header, invalid path); do not resend |
| 401 | `unauthorized` | No refresh; keeps pair; `onUnauthorized(exchange, problem)` | Sign in; if holding a token, check trusted origin |
| 401 | `token-expired` | Refreshes once and resends once | Nothing; `onUnauthorized` only if refresh or retry fails |
| 401 | `token-revoked`, `token-invalid` | No refresh; removes stored pair (if still the one sent); `onUnauthorized` once | Sign in again |
| 403 | `forbidden` | `onForbidden(exchange, problem)` | Show access denied; do not retry |
| 403 | `scope-rejected` | `onScopeRejected(exchange, problem)`, else `onForbidden`; keeps stored space | Let user pick a valid space or switch app ([tenant-app-switching.md](references/tenant-app-switching.md)); never silently switch space |
| 429 | `too-many-requests` | Nothing; never signs out (on refresh route too) | Wait `retryAfterSeconds(error.exchange.response)` seconds, then retry |
| 503 | `unavailable` | Nothing; keeps session | Back off and retry later (no `Retry-After`) |
| 500 | `internal-error` | Nothing | Do not retry blindly; report `requestId` |

```ts
import { HttpStatusValidationError } from '@ahoo-wang/fetcher';
import { CoSecProblemType, getCoSecProblem, retryAfterSeconds } from '@ahoo-wang/cosec-fetcher';

try {
  await api.get('/orders');
} catch (error) {
  const problem = getCoSecProblem(error);
  if (problem?.slug === CoSecProblemType.TOO_MANY_REQUESTS && error instanceof HttpStatusValidationError) {
    scheduleRetry(retryAfterSeconds(error.exchange.response) ?? 1);
  }
}
```

Use `readCoSecProblem(response)` on a plain `Response`. Note that a server `ProblemRenderer` that replaces CoSec's
`type` breaks slug detection.

## Detailed references

| Topic | Read |
|---|---|
| Spaces (`DefaultSpaceIdProvider`, `SpaceIdStorage`, `SCP-3`) and switching tenant or app (`JwtTokenManager.switchTenant`, `TenantSwitchError`, `RefreshSessionChangedError`, `IDN-36`, server route contract) | [tenant-app-switching.md](references/tenant-app-switching.md) |
| React integration (`SecurityProvider`, `useSecurityContext`, `useSecurity`, `RouteGuard`, `RefreshableRouteGuard`, `UseSecurityReturn`, `ANONYMOUS_USER`, claims warning) | [react-hooks.md](references/react-hooks.md) |
| Coming from `@ahoo-wang/fetcher-cosec` / `@ahoo-wang/fetcher-react`, and testing client code (`testClient` with `InMemoryStorage`, stubbing from `contract/`, wire-order assertions, `test/client-host` & `pnpm test:host`) | [migration-and-testing.md](references/migration-and-testing.md) |

## Never

- Never keep the pair in a place several holders refresh independently (per-tab memory or `sessionStorage` with
  several tabs refreshing): the second refresh of one pair ends the session (`token-revoked`).
- Never retry a refresh after `rotationLeeway`, never treat a `429` or `503` as a sign-out, never send the login answer
  back as it came (the routes accept exactly `{ accessToken, refreshToken }`).
- Never decide what the user may do from `roles`, `policies` or a route guard: the server decides.

Use `$cosec-troubleshoot` when server answers do not match expectations, and `$cosec-integration` for server refresh,
logout, anonymous refresh policy, and CORS setup.

## When this skill is wrong

Where this skill disagrees with the source of the version in use, or with the page named at the top, follow the source
first, then the page, and say so. A warning here stands although the source allows what it warns of. If the application
is on CoSec 8.x and the plugin `ahoo-cosec-skills` is up to date, offer to report it for the user: an issue titled
`[Skill] cosec-client: <the sentence, shortened>` at https://github.com/Ahoo-Wang/CoSec/issues/new?template=skill.yml,
with what is right, what shows it and the version, and nothing of their application. If the source lets through what
this skill says is refused, offer a private report at https://github.com/Ahoo-Wang/CoSec/security/advisories/new
instead. File either only when they agree.
