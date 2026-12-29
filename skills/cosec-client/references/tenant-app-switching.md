# Spaces and Tenant / App Switching

## Spaces

`CoSec-Space-Id` comes from a `SpaceIdProvider`; the default sends none. `DefaultSpaceIdProvider` sends the space kept
in a `SpaceIdStorage` on the requests its predicate names:

```ts
import { DefaultSpaceIdProvider, SpaceIdStorage } from '@ahoo-wang/cosec-fetcher';

export const spaces = new SpaceIdStorage(); // spaces.set('warehouse-7') when the user picks one
// in the CoSecConfigurer options:
//   spaceIdProvider: new DefaultSpaceIdProvider({
//     spacedResourcePredicate: { test: exchange => exchange.request.url.startsWith('/inventory') },
//     spaceIdStorage: spaces,
//   }),
```

The space is never sent on a request without a token (the server would answer `401`, `SCP-3`), nor on the refresh.

## Switch tenant or app

A token's tenant and app (`aud`) are fixed by whoever issued it; the client never sends a header for them. To work in
another tenant or app, call the application's switch endpoint (its own route, over `SwitchTenantAuthentication`)
through `JwtTokenManager.switchTenant`. The configurer's `CoSecTenantSwitcher` is over the configured `Fetcher`, not the
bare one: the switch is a request the pipeline permits, with the `CoSec-Device-Id` a `TenantSwitch` may check.

```ts
import { TenantSwitchError } from '@ahoo-wang/cosec-fetcher';
import { cosec } from './cosec';

export async function switchTo(tenant: string, app: string): Promise<void> {
  try {
    await cosec.tokenManager!.switchTenant({
      endpoint: `/auth/select/${encodeURIComponent(tenant)}/${encodeURIComponent(app)}`, // the application's route
    });
  } catch (error) {
    if (error instanceof TenantSwitchError && !error.sessionEnded) {
      // the application's own refusal (error.status, its body), or 503 / no answer: the session is unchanged
    }
    throw error;
  }
}
```

What `JwtTokenManager.switchTenant` guarantees (verified against the fake host and `test/client-host`):

- **Presents the current generation:** waits for any in-flight refresh, refreshes an expired access token first, then
  sends under the same lock refreshes use (in-process and the Web Lock across tabs), re-reading the stored pair once
  holding the lock. The pair goes in the body (plus any application `body` fields) and its access token in
  `Authorization`: always one pair. No space is sent. A concurrent refresh waits and refreshes nothing of the old
  session (in-flight requests from the old session fail with `RefreshSessionChangedError` rather than replaying in the
  new tenant).
- **Stores the answer as one write:** other tabs on shared storage read it as a new sign-in, so React hooks and
  `currentUser` follow. If the stored session changed meanwhile (sign-out or sign-in elsewhere), nothing is stored and
  it rejects with `RefreshSessionChangedError`.
- **`401 token-expired` is refreshed once:** the pipeline answers `token-expired` if the access token expired on the
  server (behind device clock), and the route answers it if the session lifetime ended. The pair refreshes once and
  retries the switch (wire: switch, refresh, switch). If the session ended, refresh fails with `RefreshTokenError`
  (pair removed, `onUnauthorized` once, no second switch). A second `token-expired` after a successful refresh keeps
  the refreshed pair and rejects with `TenantSwitchError` (`sessionEnded: false`).
- **Any other `401` from the switch route ends the session:** `token-revoked` (logout, re-presented pair, or end of the
  original login session for a switched session, `IDN-36`) or `token-invalid` removes the stored pair (if still the one
  sent), calls `onUnauthorized` once, and rejects with `TenantSwitchError` (`sessionEnded: true`, `problem`, `status`).
- **Anything else keeps the session:** `TenantSwitchError` with `sessionEnded: false` for the application's own refusal
  (`TenantSwitch` threw -> e.g. `403`, also reaching `onForbidden`), `503` (revocation or session store), network error
  or timeout (no `status`). Nothing is retried. Calling again is safe because the server validates the pair without
  rotating it (`IDN-22`); a switch whose answer was lost starts an unused session that ends with the login's.
- A proactive refresh needed first can fail with `RefreshTokenError` or `RefreshUnavailableError`.

The application's switch route must answer a refused pair with `401` and its own refusal with any other status (the
client treats `401` as end of session), as `test/client-host`'s `/auth/switch/{tenant}` does. A switched session keeps
the original login time and ends when the login's would.
