# Migration from `@ahoo-wang/fetcher-cosec` and Client Testing

## Coming from `@ahoo-wang/fetcher-cosec`

The old package and the security hooks of `@ahoo-wang/fetcher-react` speak CoSec 7's contract and do not work against
an 8.x server. Replace the package in `package.json` and every import: `@ahoo-wang/fetcher-cosec` becomes
`@ahoo-wang/cosec-fetcher`, and `SecurityProvider`, `useSecurity`, `useSecurityContext`, `RouteGuard`,
`RefreshableRouteGuard`, `ANONYMOUS_USER` come from `@ahoo-wang/cosec-react` (same behaviour as in
`@ahoo-wang/fetcher-react` 6.1.0; guards return `ReactNode`; `CompositeTokenProvider` is exported).

What behaves differently:

| Before | Now |
|---|---|
| The token and CoSec headers went to every absolute URL | Only to trusted origins (`isTrusted`, default `sameOriginTrust`); add extra origins in your predicate, or write `() => true` and own that |
| An `appId` option sent an app header | No `appId`, no header (`CoSecConfig.appId`, `CoSecRequestOptions.appId`, `AppIdCapable`, `CoSecHeaders.APP_ID` are gone): the app is the token's `aud` |
| Every `401` refreshed | Only `token-expired` or a `401` without a CoSec body; `token-revoked`/`token-invalid` remove the pair; `unauthorized` keeps it |
| Any failed refresh ended the session | Only a `401` of the refresh route; `isRefreshRejected` for another status; refresh times out after 10 s |
| Every `403` went to `onForbidden` | `scope-rejected` goes to `onScopeRejected` first; callbacks receive the problem as their second argument |
| `RefreshTokenError`/`RefreshUnavailableError` carried the pair | No error carries a token; their `cause` is a plain `Error` by name and message. Request errors still hold `exchange` (with `Authorization`): scrub before reporting |
| `TokenStorage.setCompositeToken`, `CoSecOptions`, `AuthorizeResult(s)` | `signIn`; removed; removed |
| `JwtTokenManager.refreshBlocked`/`refreshInProgress` | Private |

Both packages can coexist on one page during migration: they share no registry (`Symbol.for` keys under
`@ahoo-wang/cosec-fetcher/...`). The server side (`logout.path`, anonymous refresh route, CORS) is `$cosec-integration`.

## Testing client code

What a test needs comes from the packages and their peers, with no browser storage:

```ts
import { Fetcher } from '@ahoo-wang/fetcher';
import { SerialTypedEventBus } from '@ahoo-wang/fetcher-eventbus';
import { InMemoryStorage } from '@ahoo-wang/fetcher-storage';
import { CoSecConfigurer, CoSecTokenRefresher, DeviceIdStorage, TokenStorage } from '@ahoo-wang/cosec-fetcher';

const store = (key: string) => ({
  key,
  storage: new InMemoryStorage(),
  eventBus: new SerialTypedEventBus<never>(key),
});

export function testClient(fetch: typeof globalThis.fetch) {
  const tokens = new TokenStorage(store('test-tokens'));
  const devices = new DeviceIdStorage(store('test-devices'));
  const api = new Fetcher({ baseURL: 'https://api.test', fetch });
  const cosec = new CoSecConfigurer({
    tokenStorage: tokens,
    deviceIdStorage: devices,
    refreshRetryDelays: [0, 0],
    tokenRefresher: new CoSecTokenRefresher({ fetcher: api, endpoint: '/auth/refresh' }),
  });
  cosec.applyTo(api);
  return { api, cosec, destroy: () => [tokens, devices].forEach(storage => storage.destroy()) };
}
```

- **Answer from the contract, not from memory:** a stub `fetch` answers refusals as `contract/problems/<slug>.json`
  states (`new Response(JSON.stringify(file.body), { status: file.status, headers: file.headers })`), refresh/logout as
  `contract/routes/*.json`, and pairs with the exact members of `contract/token/composite-token.json` from the server's
  CoSec tag. The client does not verify signatures, so a test token can be an unsigned JWT with the claims of
  `contract/token/claims.json` (`exp`, `iat`, `jti`, `sub` are always present).
- **Decide from the wire, never from timing:** record `<path> <status>` of each call the stub answers and assert order
  (one `/auth/refresh` between two requests, none on `429`). For expiry, sign in with an already-expired access token
  or fake only `Date` (`vi.useFakeTimers({ toFake: ['Date'] })`); never sleep for a token.
- **Against a real CoSec:** the packages' host tests run against `test/client-host` in the CoSec repository (starter
  over WebFlux with in-memory CoCache, login, served refresh/logout routes, and fault switches). Use it as the model for
  application end-to-end tests: where unit stubs and the host disagree, the host is right. In a CoSec checkout:
  `cd typescript && pnpm test:host`.
- Destroy storages after each test (`destroy()`), and use distinct keys per test.
