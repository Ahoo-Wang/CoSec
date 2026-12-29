# Tokens, Sessions, Memberships and API Keys

Details: https://cosec.ahoo.me/integration/authentication.

## Token extraction and issuance

- Tokens are read from the `Authorization` header; the query parameter only with `cosec.pipeline.allow-query-token=true`,
  and the `authorization` cookie only with `cosec.pipeline.allow-cookie-token=true` (a browser sends a cookie on a
  cross-site request too, so that application defends against CSRF itself).
- Issue tokens with the `TokenConverter` bean, or from a login endpoint with
  `TokenCompositeAuthentication.authenticateAsToken` (suspend), which runs your `Authentication` bean for the
  credentials: `authenticate` is `suspend` and throws to refuse.

## Membership claims vs `MembershipProvider`

- A token's `roles` claim (`role` in the default space, `role@space` elsewhere) and `policies` claim (attached policy
  ids, which must be `attachable`) are the principal's memberships.
- A token with the claim `cosec.membership: "provider"` and no roles or policies takes them from a `MembershipProvider`
  bean instead; a `JwtTokenConverter` bean of your own with `membershipClaimLimit` set issues such tokens when the
  claims would exceed that many bytes (the starter's converter never does). Register the provider before issuing them,
  or those requests answer 503.

## Sessions, refresh and tenant/app switching

- **Sessions:** issue tokens through `TokenCompositeAuthentication`, which starts a session (a token family). Refresh
  with `RefreshTokenAuthentication(verifier, tokenRevocation, tokenFamilies, memberships)`, where `memberships` is
  `MembershipRefresh.CLAIMS` (keeps the old token's memberships: a removed role applies at the next sign-in or after
  `revokeSubject`) or a `MembershipRefresh` that looks the user up again. Only the newest pair refreshes, an older one
  presented again ends the session, and a session lasts `cosec.jwt.session.lifetime` (30 days).
- **Tenant or app switch:** declare
  `SwitchTenantAuthentication(verifier, tokenFamilies, tokenRevocation, YourCredentials::class.java) { credentials -> TenantMembership(...) }`
  as an `Authentication` bean behind your own endpoint. Your credentials implement `SwitchTenantCredentials`: the target
  tenant (and app), the request's `SecurityContext`, and the session's token pair (`accessToken`, `refreshToken`), read
  from the body as the refresh route reads it. An access token alone does not switch; the pair is judged as a refresh's
  (an older one ends the session), and the switch moves nothing of the session it came from (`IDN-22`). A logout of the
  switched session ends that login too (`IDN-40`).
- **Served refresh and logout routes:** set `cosec.authentication.login.refresh.path` and `logout.path` and the starter
  serves them (`POST`, the pair as JSON; `200` pair, `401` token-*, `503` unavailable, `500` error; logout `204`), on
  Spring MVC and WebFlux, never on a gateway. A document must permit an anonymous `POST` of each path, or every refresh
  is `401 token-expired`. A `MembershipRefresh<RefreshTokenCredentials>` bean is used; it refuses by throwing
  `TokenRevokedException`. With no such bean (and no `RefreshTokenAuthentication` of your own) startup fails until
  `cosec.jwt.session.memberships-on-refresh=from-token` states that a refreshed token keeps the old token's memberships
  (`STA-8`): ask the operator which they want (a bean applies a removal within the access token's lifetime, the property
  at the next sign-in, `cosec.jwt.session.lifetime` at the latest) and never write it just to start. Unset, write the
  routes yourself.
- **Logout and emergency revocation:** `TokenRevoker.revoke(accessToken)` ends the session, or `revoke(compositeToken)`
  once the access token has expired. Emergency: `TokenRevoker.revokeSubject(tenant, principal)` revokes every token of a
  principal issued until now (needs the Redis token store).

## API keys

- Enable with `cosec.api-key.enabled=true`: keys in `cosec.api-key.keys[n]` (`id`, `hash` = SHA-256 hex of the key,
  `principal-id`, `tenant-id` (required), exactly one of `roles` and `uncapped: true`, `expires-at`, `enabled`; any
  other field fails startup) or `cosec.api-key.store=redis`. They arrive in `X-API-Key`
  (`cosec.pipeline.api-key-header`).
- A key grants nothing of its own: it acts as its principal with the memberships the `MembershipProvider` gives that
  principal, narrowed to `roles` (`uncapped: true`: no narrowing; `[]`: only what `Anyone` bindings give; under a cap,
  attached policies and principal bindings are dropped). No API key gets break-glass.
- API keys require a `MembershipProvider` bean, or startup fails (`IDN-6`): with `cosec-cocache`, declare a
  `MembershipLoader` and the starter wires `CoCacheMembershipProvider`. A key whose principal the provider does not know
  or knows as deactivated is `token-invalid`. A user's key is a personal access token; a workload principal's key is a
  service account's. Keys stored before 8.0 are converted with `cosec-migrate api-keys`.

## App and space scoping

A token or an API key declares its app (the token's `aud`, set from `TokenSubject.app`; the key's `app`): a host with
`scope.app-id` (or a gateway route's `cosec-app-id`) refuses a credential declaring another or none. Clients never send
an app. They send `CoSec-Space-Id` for a non-default space, once (the query string is not read); a space needs a role
there, or the request is denied (`403` `scope-rejected`; `401` for an anonymous caller).
