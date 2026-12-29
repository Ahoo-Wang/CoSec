# Unexpected 401

- Did the request carry credentials? Tokens come from `Authorization`; the query parameter only with
  `cosec.pipeline.allow-query-token=true`, the `authorization` cookie only with
  `cosec.pipeline.allow-cookie-token=true`. API keys from `X-API-Key`
  (`cosec.pipeline.api-key-header`).
- Every refresh `401 token-expired` (or `unauthorized`) and clients signed out at expiry: no statement permits an
  anonymous `POST` of the refresh route (the expired token reads as anonymous, PIP-6). The starter's served route logs
  `WARN ... refresh.path=<path>: no statement permits an anonymous POST of it` and shows `denied since` on the
  `cosecLoginRoutes` health indicator; permit `http:POST` on the path to `*`.
- `token-expired`, `token-revoked` (by token, or every token of the principal issued before a `revokeSubject`, with
  `cosec.authentication.revocation.skew`), `token-invalid` (wrong algorithm or secret: only HMAC256/384/512; or a
  delegation token, one with an `act` claim, which 8.0 refuses: audit `reasonCode` `DELEGATION_UNSUPPORTED`, IDN-4;
  or, intermittently at second boundaries, an issuer's clock ahead by more than `cosec.authentication.revocation.skew`:
  log `Token refused as not valid yet`, decision event `subject.rejected` `TOKEN_NOT_YET_VALID`, IDN-29;
  or a claim CoSec refuses: `tenantId` empty or not a string, `roles` or `policies` not an array of strings, `attributes` not an
  object).
- `token-invalid` for an API key, or a token marked `cosec.membership: provider`, whose principal the
  `MembershipProvider` does not know (answers `MembershipAnswer.Unknown`) or knows as deactivated (`active = false`),
  IDN-3: the decision
  event's `subject.rejected` is `API_KEY_INVALID` or `TOKEN_INVALID`.
- `token-invalid` for a token whose `tenantId` claim is empty or not a string, or whose `attributes` name `apiKeyId` (reserved
  for API keys).
- `token-invalid` for a token whose `sub`, `tenantId`, `jti`, `roles` or `policies` hold an unpaired UTF-16 surrogate,
  which JSON writes as an escape (`"beta\uD800"`), IDN-10: a Redis key would write it as `?` and read another id's
  documents, memberships and revocations. CoSec's own `JwtTokenConverter` refuses to sign one (login fails with
  `holds an unpaired UTF-16 surrogate`). Fix the issuer or the user store; surrogate pairs (emoji) are fine.
- `token-invalid` for a token whose `sub` is white space only (IDN-38): a principal id is never blank. CoSec's own
  `JwtTokenConverter` refuses to sign one (login fails with `A token has a subject that is not blank`); an
  `Authenticator` of your own that makes a blank `PrincipalId` throws, so the request is `503`. An API key record whose
  `principalId` is blank does not load (`503`), and a document binding a blank principal does not compile. Ids are not
  trimmed: `" alice "` is its own id, and a binding of `alice` does not match it.
- `token-invalid` for a token whose `tenantId` or `aud` holds `/` (`acme/west`, SCP-13): a tenant or app id is one path
  segment, so it names neither `acme/west` nor `acme`. Behind a gateway, such a forwarded identity is `400
  invalid-request`; a stored document record under such a tenant or app id is left out of `GET /documents` with a warning. Rename the
  tenant or app; `cosec-migrate convert` lists 7.x ones as `SLASH_IN_ID`.
- Anonymous callers belong to tenant `(0)` and have no roles: a `subject: "*"` ALLOW must not require
  `subject.authenticated`.
