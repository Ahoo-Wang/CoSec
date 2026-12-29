---
title: "Building a client"
description: "What a client of a CoSec 8 application can rely on: application-served endpoints, problem-type handling, refresh under rotation, readable claims, CoSec-* headers, and CORS."
---

# Building a client

For developers building any client (browser app, mobile app, or service) against a CoSec-protected application. This page
defines the client-side contract—endpoint shapes, problem-type handling, token rotation, readable JWT claims, `CoSec-*`
headers, and CORS—without tying you to one client library. Server-side setup lives in [Authentication](./authentication.md)
and [Web integration](./web.md#responses-and-status-codes).

Machine-readable fixtures live in [`contract/`](https://github.com/Ahoo-Wang/CoSec/tree/main/contract): problem
statuses/headers/bodies, `CoSec-*` headers and request-id grammar, token pairs, JWT claims (`token/claims.json`), and
served refresh/logout responses. Both server tests and `@ahoo-wang/cosec-fetcher` tests assert against these files, and
doc checks verify [the claims table](#the-claims-a-client-may-read) against `contract/token/claims.json`.

## What your application serves

CoSec serves neither login nor tenant switch—your application implements those over CoSec's classes
([Logging in](./authentication.md#logging-in)). The starter serves refresh and logout automatically when their paths are
configured; otherwise your application implements them too.

| Endpoint | Who serves it | Wire shape |
|---|---|---|
| Login | Application (`TokenCompositeAuthentication.authenticateAsToken`) | Your credentials in → `CompositeToken` out |
| Refresh | Starter at `cosec.authentication.login.refresh.path` (requires a `MembershipRefresh` bean or `cosec.jwt.session.memberships-on-refresh=from-token`); unset → application over `RefreshTokenAuthentication` | `{"accessToken": "...", "refreshToken": "..."}` in → `CompositeToken` out |
| Logout | Starter at `cosec.authentication.login.logout.path`; unset → application (`TokenRevoker.revoke(accessToken)` or `revoke(compositeToken)` when access token expired) | Served route: pair in → `204` out (ends server session) |
| Tenant / app switch | Application (`SwitchTenantAuthentication`, from a live session's pair) | Current access token in `Authorization` + pair (`accessToken`, `refreshToken`) and custom fields in body → `CompositeToken` out |

`CompositeToken` serializes strictly as `{"accessToken":"<jwt>","refreshToken":"<jwt>"}`. Applications may add extra
fields to login responses (clients must ignore unknown fields), but clients must send **only** the pair back to refresh
and logout—extra fields return `400 invalid-request`. `cosec-fetcher` retains only `accessToken` and `refreshToken`.

**Served refresh route responses** (every response includes `Cache-Control: no-store`):

| Request / outcome | Status | Body |
|---|---|---|
| `POST`, `Content-Type: application/json`, exact pair, ≤ 32 KiB | `200` | `CompositeToken` |
| Extra/missing/empty member, wrong media type, > 32 KiB, invalid JSON | `400` | `invalid-request` |
| Session lifetime elapsed (`cosec.jwt.session.lifetime`) or refresh token expired | `401` | `token-expired`: sign in again |
| Session ended (logout or replayed pair) | `401` | `token-revoked`: sign in again |
| Invalid, sessionless, or mismatched pair | `401` | `token-invalid`: sign in again |
| Revocation or session store unavailable (nothing issued) | `503` | `unavailable`: keep pair and retry |
| Any other error | `500` | `internal-error`: keep pair |

Non-token bodies use the standard [problem format](#on-this-problem-type-a-client-does-this) (with `requestId` matching
`CoSec-Request-Id`, no `traceId`). The served logout route returns `204` when it ends the session or finds it already
ended (making retries idempotent), and the same `400`/`401`/`503`/`500` otherwise.

Because the served routes read credentials from JSON bodies and set no cookies, they are not CSRF targets. Gateways do
not serve them (configuring a path on a gateway fails startup): the session-issuing service behind the gateway serves
them. Custom refresh routes should map `RefreshTokenAuthentication` exceptions identically:

| Exception | Response |
|---|---|
| `TokenExpiredException`, `TokenRevokedException`, other `TokenVerificationException` (`RefreshTokenMismatchException`, `DelegationUnsupportedException`) | `401` with matching problem type above |
| `RevocationUnavailableException`, `SessionStoreUnavailableException` | `503` (nothing issued) |
| Anything else | `500` |

**Login and refresh must permit anonymous callers.** Because an expired access token evaluates as anonymous, denying
anonymous access to the refresh route causes refresh itself to return `401 token-expired`. Starter-served routes are not
exempted from the pipeline (the starter logs a `WARN` and flags `cosecLoginRoutes` health if a document denies them):

<<< @/examples/clients/documents/platform.json [documents/platform.json: the statement of the routes a client needs]

Scenarios verifying refresh with an expired access token (with and without that statement):

<<< @/examples/clients/scenarios/refresh-is-permitted-to-an-expired-access-token.json [scenarios/refresh-is-permitted-to-an-expired-access-token.json]

<<< @/examples/clients/scenarios-closed/refresh-is-denied-without-a-statement.json [scenarios-closed/refresh-is-denied-without-a-statement.json, the same request without the statement]

## On this problem type, a client does this

Refused requests return `application/problem+json` with `type`, `title`, `status`, `code`, `requestId` (plus optional
`traceId`) and nothing else ([Responses and status codes](./web.md#responses-and-status-codes)). Branch on `code` (or
the final segment of `type`), never on `title`. Because minor releases may add new problem types, handle unknown types
by their HTTP status class:

| `code` | Status | Meaning | Client action |
|---|---|---|---|
| `INVALID_REQUEST` | `400` | Malformed request: conflicting `CoSec-*` headers, rejected path, or unreadable forwarded identity | Client bug. Do not retry or refresh |
| `UNAUTHORIZED` | `401` | No credential, or anonymous caller declared `CoSec-Space-Id` | Sign in (or verify the token was sent) |
| `TOKEN_EXPIRED` | `401` | Access token expired | Refresh once with the pair and retry the request once; if refresh returns `401`, sign in |
| `TOKEN_REVOKED` | `401` | Token or principal revoked | Sign in (refresh cannot recover an ended session) |
| `TOKEN_INVALID` | `401` | Unaccepted credential: bad signature/claims, refresh token used as access token, delegation token, or deactivated/unknown provider principal | Sign in (refresh will not help) |
| `FORBIDDEN` | `403` | Authenticated caller denied by policy | Do not retry; refreshing rarely helps unless the app reloads memberships. Inform the user |
| `SCOPE_REJECTED` | `403` | App mismatch, space where principal holds no role, or reserved space starting with `(` | Do not retry and never silently switch spaces (avoiding unintended writes). Prompt the app/user to choose a valid space or sign in for the host's app; stop sending the rejected space |
| `TOO_MANY_REQUESTS` | `429` | Permitted, but a [rate limit rule](../policies/rate-limiting.md) has no permits left | Wait `Retry-After` seconds and retry. Never sign out (including on refresh) |
| `UNAVAILABLE` | `503` | No decision possible (fail closed) | Back off and retry; keep the session. `503` never carries `Retry-After` |
| `INTERNAL_ERROR` | `500` | Unmodelled CoSec failure | Do not retry blindly; report `requestId` |

Response headers:

- **`CoSec-Request-Id`** (every response, including `400`): echoes a valid client id or a generated id, matching
  `requestId` in the problem body. Log it for audit/trace correlation.
- **`RateLimit-Limit`, `RateLimit-Remaining`, `RateLimit-Reset`**: present on `429` and on permitted responses that
  spent a permit; `Retry-After` appears on `429` only and equals `RateLimit-Reset`
  ([Responses and headers](../policies/rate-limiting.md#responses-and-headers)).
- CoSec does not set `WWW-Authenticate`.

**Expired tokens on public routes return `200`** (evaluated as anonymous). To refresh proactively before expiry, read
the token's `exp` claim instead of waiting for `401`.

## A host that renders its own problems

A host may customize refusal bodies via `ProblemRenderer` ([Problem renderer](../architecture/extending.md#problem-renderer))
while keeping CoSec's status and headers. **`cosec-fetcher` identifies CoSec refusals solely by `type`**
(`https://cosec.ahoo.me/problems/<slug>`) and reads `code` only when `type` matches. If a host replaces `type`:

- every `401` triggers a single refresh attempt (revoked/invalid tokens do not end the session; unauthenticated requests
  refresh pointlessly);
- `onUnauthorized` and `onForbidden` receive no parsed problem, hiding the distinction between `TOKEN_EXPIRED` vs.
  `TOKEN_REVOKED`, and `FORBIDDEN` vs. `SCOPE_REJECTED`.

To keep clients working, preserve CoSec's `type` and `code` and attach your catalog's fields as extension members; if
you must replace `type`, supply custom client status handling.

## Refreshing under rotation

Only the newest pair of a session refreshes ([Sessions](./authentication.md#sessions)):

- **Serialize refresh across all copies of a pair:** tabs, windows, and processes sharing a pair must coordinate under
  one lock and re-read storage after acquiring it. Two copies refreshing independently trigger replay detection and end
  the session.
- **Persist the new pair before using it**, and discard the old one.
- **Retry timeouts only within rotation leeway:** if a refresh answer is lost, re-sending the same pair within
  `cosec.jwt.session.rotation-leeway` (default 30s, server-side setting) returns a current-generation pair without
  advancing; re-sending after leeway ends the whole session on every tab and device. Configure client retry windows ≤
  server leeway, or do not retry late.
- **Distinguish refresh outcomes:** `401` ends the session (discard pair and sign in); `503`, network errors, timeouts,
  and non-`401` `4xx` (such as `429` or `400`) are **not** session verdicts—keep the pair.
- **Respect refresh token `exp`:** no token outlives `cosec.jwt.session.lifetime`; skip refreshing once the refresh
  token's `exp` has passed.

**Browser storage trade-off:** `cosec-fetcher` defaults to `localStorage` so all tabs share one lock and one pair. Any
script on the page's origin can read `localStorage` (and `sessionStorage`/memory do not stop same-origin scripts while
breaking cross-tab refresh coordination). Protect tokens by keeping untrusted scripts off the origin with a strict
Content-Security-Policy and vetted dependencies.

## The claims a client may read

Clients cannot verify JWT signatures—claims are for UI display and refresh scheduling only, never authorization
decisions ([Tokens](./authentication.md#tokens)):

| Claim | A client may use it for | When it is missing |
|---|---|---|
| `exp` | Deciding when to refresh. A token without `exp` is rejected, so it is always there | |
| `iat` | When the token was issued | |
| `sub` | The principal id, to show or to fill a path | |
| `tenantId` | The tenant, to show or to fill a path | The principal is in the default tenant; a token from a first sign-in step names none |
| `aud` | The app the token is for, one string | The token is for no app: it reads no app document |
| `attributes` | Display data the application put there | Empty |
| `roles`, `policies` | Nothing about what the user may do: they are left out when empty and **when `cosec.membership` is `"provider"`**, and a change takes effect at the next login or refresh | Does not mean "no roles" |
| `jti` | An id | |
| `sid`, `auth_time` | The session's id and the time its user signed in (seconds) | Not a session: the pair is never refreshed |
| `cosec.generation`, `cosec.token`, `cosec.membership`, `cosec.kind` | Nothing: a client must not depend on them | |

On refresh tokens, read only `exp`; the remaining claims are internal to the server.

## The CoSec request headers

Send these as HTTP headers only (query parameters are ignored; [App and space](./web.md#app-and-space)):

| Header | What to send | Server behavior |
|---|---|---|
| `Authorization` | `Bearer <access token>` | Credential; expired tokens on refresh evaluate as anonymous |
| `CoSec-Space-Id` | Single value, only for authenticated requests in a space where the principal holds a role. **Never send on login, refresh, or unauthenticated requests** (returns `401`) | Anonymous + space → `401`; unheld or `(`-prefixed space → `403 scope-rejected`; empty/blank → default space |
| `CoSec-Device-Id` | Single value, stable per installation | Recorded for authenticated requests; available to policies and blacklists |
| `CoSec-Request-Id` | Single value, 1–64 chars of `A-Z a-z 0-9 . _ -`, fresh per request | Echoed back; invalid values replaced with a generated id |

Conflicting duplicate values (including ASCII-blank alongside non-blank) return `400 invalid-request`. No header
declares an app.

**Origin trust:** send these headers—and interpolate token-derived `{tenantId}`/`{ownerId}`—**only** to trusted origins
(your API's origin and the page's origin). Third-party pagination links, download URLs, or callbacks must never receive
credentials, and their `401` must never trigger refresh or sign-out. `@ahoo-wang/cosec-fetcher` enforces this by default
(`isTrusted`, defaulting to `sameOriginTrust`). Refresh, logout, and tenant-switch endpoints are validated against
`isTrusted` on the outgoing `POST` (resolved against `Fetcher`'s `baseURL`) before sending and never follow redirects
(preventing `307`/`308` body leaks; CoSec routes never redirect). A refresher or revoker bound to its own `Fetcher`
trusts that `Fetcher`'s `baseURL`.

## The app comes from the token

Clients never choose the app via a header: the app is the token's `aud` claim. A host serving a specific app
(`cosec.authorization.scope.app-id` or gateway `cosec-app-id`) rejects tokens for any other app (or no app) with
`403 scope-rejected`. To act in another app, call your application's switch endpoint and store the new pair
([Apps](./authentication.md#apps)).

## Logout and switching

- **Logout calls the server first, then clears local storage:** dropping the pair locally leaves the session
  refreshable. Call the logout endpoint (which ends the session, its root login if switched, and revokes the access
  token; `cosec-fetcher`'s `JwtTokenManager.logout()` handles both steps and waits for any in-flight refresh so it
  revokes the latest pair), then discard the pair locally even if the server failed (`503`/`500`/network error)—while
  informing the user the server session may remain active until expiry. Use local-only removal (`signOut` in
  `cosec-react`, vs. `logout` with `tokenManager`) only when the session is already known to be over.
- **Tenant/app switch returns a new pair:** present the current pair (body + `Authorization` header), persist the
  returned pair, and drop the old one. Switching requires a live current-generation pair (or one within rotation leeway;
  an older pair revokes the session), preserves login `auth_time`, and does not advance the source session—so retrying a
  lost switch response is safe (the orphaned session ends with the root login). Handle `401 token-expired` on a switch
  by refreshing once and retrying the switch (distinguishing an expired access token from an expired session); other
  `401`s end the session, `503` keeps the pair, and other refusals leave the session intact. `cosec-fetcher`'s
  `JwtTokenManager.switchTenant({ endpoint })` (with `CoSecTenantSwitcher`) implements this whole flow under the refresh
  lock.

## CORS

CoSec sets no `Access-Control-*` headers. Browser clients need the application to declare a `CorsConfigurationSource`
bean (WebMvc/WebFlux) or configure `globalcors` (Gateway) so preflights succeed and refusals include CORS headers—and to
expose `CoSec-Request-Id`, `RateLimit-Limit`, `RateLimit-Remaining`, `RateLimit-Reset`, and `Retry-After`
([CORS](./web.md#cors)). A browser reporting a network error where you expect `401` usually indicates missing CORS
headers on refusals.

## Coming from `@ahoo-wang/fetcher-cosec`

CoSec 8's TypeScript packages are `@ahoo-wang/cosec-fetcher` and `@ahoo-wang/cosec-react`, replacing
`@ahoo-wang/fetcher-cosec` and the CoSec hooks of `@ahoo-wang/fetcher-react`. Install alongside `@ahoo-wang/fetcher`
6.1.x (≥ 6.1.1) or 8.x ([fetcher migration guide](https://fetcher.ahoo.me/guides/integrations/cosec)):

```bash
pnpm add @ahoo-wang/fetcher @ahoo-wang/fetcher-eventbus @ahoo-wang/fetcher-storage \
  @ahoo-wang/cosec-fetcher @ahoo-wang/cosec-react
```

Pin the client package to your server's CoSec release version when the two must stay in lockstep (e.g.,
`@ahoo-wang/cosec-fetcher@8.1.2`). Update package names in `package.json` and move hook imports from
`@ahoo-wang/fetcher-react` to `@ahoo-wang/cosec-react`. Behavioral changes:

| `@ahoo-wang/fetcher-cosec` (7.x) | `@ahoo-wang/cosec-fetcher` (8.x) |
|---|---|
| Sent tokens and `CoSec-*` headers to every absolute URL and interpolated `{tenantId}`/`{ownerId}` everywhere | Sends them only to `baseURL`'s origin and the page's origin (`isTrusted`, default `sameOriginTrust`); add extra origins explicitly. Third-party `401`s never refresh or sign out |
| Sent `CoSec-App-Id` from `appId` option | No `appId` option and never sends `CoSec-App-Id`: the app comes from the token ([The app comes from the token](#the-app-comes-from-the-token)) |
| Refreshed on every `401` | Inspects problem type: refreshes once on `token-expired` (or non-CoSec bodyless `401`); skips refresh on `unauthorized`; removes pair on `token-revoked` / `token-invalid` |
| Ended session on any refresh failure | Ends session only on `401` from refresh (`400`/`403`/`404`/`429`/`5xx`/network errors keep the session; customizable via `isRefreshRejected`; 10s refresh timeout) |
| Sent every `403` to `onForbidden` | Routes `403 scope-rejected` to `onScopeRejected` (falling back to `onForbidden`), passing the parsed problem as second argument |
| Attached token pair to `RefreshTokenError` and `RefreshUnavailableError` | Never attaches tokens to errors (refresh/logout errors retain only error name and message; scrub `Authorization` from your own request `exchange` before error reporting) |

See the package README for the full list of removed symbols.
