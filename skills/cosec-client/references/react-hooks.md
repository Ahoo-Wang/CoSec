# React Hooks and Route Guards (`@ahoo-wang/cosec-react`)

```tsx
import { RefreshableRouteGuard, SecurityProvider, useSecurityContext } from '@ahoo-wang/cosec-react';
import { cosec } from './cosec';

export function App() {
  return (
    <SecurityProvider
      tokenStorage={cosec.tokenStorage}
      tokenManager={cosec.tokenManager}
      onSignOut={() => window.location.assign('/login')}
    >
      <RefreshableRouteGuard tokenManager={cosec.tokenManager!} fallback={<p>Please sign in</p>}>
        <Profile />
      </RefreshableRouteGuard>
    </SecurityProvider>
  );
}

function Profile() {
  const { currentUser, logout } = useSecurityContext();
  const onLogout = () => logout().catch(() => alert('Signed out here; the server did not confirm.'));
  return <button onClick={onLogout}>Log out {currentUser.sub}</button>;
}
```

| Need | Use | It gives |
|---|---|---|
| Signed-in state for the whole tree | `SecurityProvider` (`tokenStorage`, optional `tokenManager`, `onSignIn`, `onSignOut`) and `useSecurityContext()` | `UseSecurityReturn` (below); `useSecurityContext` throws outside a provider. `SecurityContext` is the raw context |
| Same in one component, without a provider | `useSecurity(tokenStorage, { tokenManager, onSignIn, onSignOut })` | `UseSecurityReturn` |
| Show a page only to a signed-in user | `RouteGuard` (`fallback`, `onUnauthorized`), inside a provider | Children when `authenticated`, else `fallback`; `onUnauthorized` runs after commit, once each time the user becomes (or starts) not signed in |
| Same, refreshing an expired access token first | `RefreshableRouteGuard` (`tokenManager`, `fallback`, `refreshing`) | Children when `authenticated`; `refreshing` (default `<p>Refreshing...</p>`) while refreshing; `fallback` when nothing to refresh or refresh failed (logged via `console.error` by name and message only) |

`UseSecurityReturn`:

- `currentUser`: the access token's claims (even once expired), or `ANONYMOUS_USER` (`sub`: `anonymous`).
- `authenticated`: a pair is stored and its access token has not expired.
- `signIn(pairOrAsyncProvider)`: stores the pair and calls `onSignIn` (a concurrent sign-out or newer sign-in wins).
- `signOut()`: removes the local pair immediately, then calls `onSignOut`.
- `logout()`: calls `JwtTokenManager.logout()` on the `tokenManager` option; removes the local pair either way, fires
  `onSignOut` unless a newer sign-in replaced the session, and rejects with `LogoutUnconfirmedError` on an unconfirmed
  logout or missing `tokenManager`.

A `tokenManager` that manages a different `TokenStorage` than the hook's makes the hook throw (usually caused by
creating a second `TokenStorage` or installing two copies of `@ahoo-wang/cosec-fetcher`).

Switch tenant from a component with `cosec.tokenManager!.switchTenant(...)`
([tenant-app-switching.md](tenant-app-switching.md)); the hooks subscribe to the stored pair so `currentUser` updates
automatically.

The guards are a UI convenience only: CoSec decides on the server. Read claims as
[the claims table](https://cosec.ahoo.me/integration/clients#the-claims-a-client-may-read) specifies: `roles` and
`policies` may be absent for a user who has roles (when `cosec.membership` is `"provider"`), so never hide or show
security-sensitive features from them.
