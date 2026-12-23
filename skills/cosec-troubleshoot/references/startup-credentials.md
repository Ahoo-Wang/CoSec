# Startup failures: tokens, sign-in and API keys

- **`CoSec's tokens are on, but <stores> are missing`**: revocation is always on, and the message names every missing
  store of the three (`TokenStore`, `RevocationReader`, `TokenFamilyStore`). Add `cosec-cocache` (all three on Redis),
  or register a bean of each missing one, or set `cosec.jwt.enabled=false` on a service that does not verify tokens.
  **`A TokenVerifier bean turns token authentication on ... no RevocationReader is available`**: a service with its own
  `TokenVerifier` and no `cosec.jwt.secret` has tokens on and needs only the reader: `cosec-cocache` on the issuer's Redis,
  a `RevocationReader` bean, or `RevocationReader.NONE` where no one revokes a token.
  **`Tokens are verified against RevocationReader.NONE`** (`WARN`): revoked tokens are accepted until they expire;
  right only where no one revokes a token. A service verifying an issuer's tokens reads the issuer's revocations
  (`cosec-cocache` on the issuer's Redis, same `cosec.key-prefix`; https://cosec.ahoo.me/scenarios/resource-server).
- **`Property [cosec.jwt.secret] must not be blank`**: set the secret (same algorithm and secret as the issuer).
  **`Property [cosec.jwt.secret] has <n> bytes, and HMAC256 needs at least 32`**: the secret must be at least 32, 48 or
  64 UTF-8 bytes for `hmac256`, `hmac384`, `hmac512` (RFC 7518 §3.2); set a longer one on the issuer and every verifier.
- **`cosec.authentication.login.refresh.path=... serves the refresh route, and nothing says how a refreshed token gets its
  roles ... cosec.jwt.session.memberships-on-refresh=from-token`** (`STA-8`): the starter serves the refresh and needs a
  choice. Ask which the operator wants: a `MembershipRefresh<RefreshTokenCredentials>` bean that reads the member's roles
  again (a removal applies within `cosec.jwt.token-validity.access`), or the property, which keeps the token's roles (a
  removal applies at the next sign-in, `cosec.jwt.session.lifetime` at the latest). `revokeSubject` ends tokens at once in
  both. `It is [<value>]` names a value that is not `from-token`. Never write the property just to start.
- **`cosec.authentication.login.refresh.path is set, but the RefreshTokenAuthentication bean refreshes <class> ... (IDN-25)`**:
  the application's `RefreshTokenAuthentication` takes credentials of its own class, which the served refresh route
  cannot present; serve that refresh from the application's own route and unset the path, or declare it over
  `RefreshTokenCredentials`.
- **`Social sign-in, whose states are kept in Redis ..., needs cosec-cocache`** (STA-1): add `cosec-cocache`, declare
  your own `SocialStateStore` bean, or set `cosec.authentication.login.social.enabled=false`.
- **Sign-in refused with "too many sign-ins in progress: try again shortly", and a WARN `Refused <n> [<provider>]
  sign-in start(s)`**: the deployment holds its bound of sign-ins in progress (a 64th of Redis's memory at 512 bytes a
  sign-in, or 100,000 when Redis reports none). Starting a sign-in is anonymous: rate limit the start route at the edge.
  https://cosec.ahoo.me/operations/troubleshooting#social-sign-in-is-refused-too-many-sign-ins-in-progress
- **`API keys are enabled, but no ApiKeyReader is available`**: `cosec.api-key.store=redis` needs a
  `ReactiveStringRedisTemplate`.
- **`cosec.api-key.enabled=true needs a MembershipProvider bean`** (IDN-6): a key's memberships are its principal's.
  On the `cosec-gateway-server` image the message ends `The cosec-gateway-server image ships none, so as shipped it cannot use API
  keys`: the image has no `MembershipProvider` bean, so API keys need an image derived from it that adds one.
  Add `cosec-cocache` and a `MembershipLoader` bean (the starter then wires `CoCacheMembershipProvider`), or declare a
  `MembershipProvider`. Checked only in `cosec.pipeline.mode=enforce`, where keys are read.
- **`API key [<id>] needs exactly one of roles ... and uncapped: true`**: a configured key states its cap (`roles`,
  `[]` for none) or `uncapped: true`, never neither or both. **`cosec.api-key.enabled=[x] is neither true nor false`**:
  write `true` or `false`.
- **`API key [<id>] needs a tenant-id`**, or a binding error on `cosec.api-key.keys[n].policies`/`.attributes`: keys
  carry only a tenant, a principal and a role cap (`roles`) now; grant roles to the principal through the provider.
- **`API key format [<n>] is not 3.`** (a request with that key is `503`): `null` is a 7.x key, convert it with
  `cosec-migrate api-keys`; `2` is a key an 8.0 pre-release stored, which nothing converts: issue a new key, delete
  the old one. **`[<key>] was stored by an 8.0 pre-release in format <n>`** from `cosec-migrate api-keys`: the same key;
  the run is refused until it is gone. **`its principal [<p>] is named by a DENY or the blacklist, which a principal of its
  own ... would escape (MIG-6)`**: a DENY reads the key's principal by `subject.id` or is bound to it, or `--blacklist`
  blocks it; keep the key on its principal (in place with `--memberships`, or `--grant-to-principal <p>`). Without
  `--blacklist`, block each moved key's `blockIfPrincipalBlocked` value if its principal is blocked. **`[<key>] is not an API key: its <member> is not
  ...`**: the stored record has a member of the wrong type; fix it at the source or delete the key.
