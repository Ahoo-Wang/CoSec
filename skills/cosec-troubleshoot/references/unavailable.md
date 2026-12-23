# 503, an instance that is not ready, and probes

## Every request is 503, or the instance is not ready

The `cosec-control` image is also unready while its control store is in the format before 8.0.0-beta.5 (`cosecControlStoreFormat`
is in its readiness group, with a `format` detail and one `ERROR` at startup): run `cosec-migrate repair-references`
with the host stopped. Its probes are on the management port 8081, never on 8080, where the pipeline refuses a kubelet.

- No platform document is published yet (the first one comes from `cosec-migrate publish`; `cosec-migrate bootstrap`
  writes only the `(platform)` tenant's document), or it was lost (evicted): an absent platform fails every request
  closed. Readiness refuses traffic until the platform document and every `prewarm-apps`/`prewarm-tenants` document is
  installed; the `cosecSnapshot` health indicator shows `platform` (`installed`, `invalid`, `failed`, `absent`,
  `loading`), `prewarmed` and `invalid`, and only it belongs in the readiness group. Beside it, `cosecSnapshotEviction` is `DOWN` with an
  `eviction` detail while Redis may evict the snapshot (each instance reads `maxmemory-policy` every
  `revalidate-interval` on its own thread, and logs `ERROR` from `EvictionPolicyMonitor` when that starts): an alert,
  never a readiness signal (it also turns the aggregate `/actuator/health` DOWN, so load balancers poll the readiness
  group); requests are still decided, but set `noeviction` again before an app or tenant document is
  evicted. `Cannot tell whether Redis may evict` there is `eviction-check=fail` on a Redis that denies or times out
  `INFO`: allow `+info`, or set `warn` when the operator has set `noeviction`, under which it is `UP` with
  `eviction: unknown`. https://cosec.ahoo.me/operations/troubleshooting#cosecsnapshoteviction-is-down
- A document the request needs does not compile: its new revision is installed as failed, the decision's cause is
  `DocumentInvalid` at that revision (metric `cause=document_invalid`, health `invalid` (the count) and
  `invalidFirst: ["<doc>@<n>", …]` (the first ten)), and every request that needs it fails closed; the previous revision is not kept. The log says it once per revision at `ERROR`:
  `Snapshot document [<doc>] revision <n> does not compile against ...`, caused by a `DocumentCompileException` listing
  JSON paths. Usually a document a newer CoSec wrote during a rolling upgrade, or a direct write to the store. Compile the stored
  document yourself (see "Reproduce narrowly" in [SKILL.md](../SKILL.md)) to see the errors. Documents compile against the platform's `limits` and
  `attributes`, so a platform change can make an app or tenant document stop compiling.
- A compilation does not end (R2D-11): `Compiling snapshot document [<doc>] revision <n> did not end within <budget>`
  at `ERROR`. The load fails at the next revalidation tick (cold: 503; reload: the previous revision is kept); the
  revision is not compiled again while that compilation runs, each such revision holding one compile thread. Usually
  a revision written to Redis outside the control plane: publish a corrected one.
  https://cosec.ahoo.me/operations/troubleshooting#a-compilation-does-not-end
- Redis is unreachable for a document not yet held locally (the cold-load timeout, 2s: 40 % of `cosec.pipeline.timeout`), or the snapshot lags
  beyond `fail-closed.max-lag` for a tenant in `cosec.authorization.snapshot.fail-closed.tenants`.

## One principal, tenant or route gets 503

- **Memberships unavailable**: the token carries `cosec.membership: "provider"` and no `MembershipProvider` bean
  exists, or it failed or exceeded the membership timeout (10 % of `cosec.pipeline.timeout`); or the token has the marker together with
  `roles`/`policies` claims, or an unknown marker.
- **Missing or ambiguous policy**: the token's `policies` claim names a policy that does not exist or is not
  `attachable`; a tenant binding names a platform policy that was removed; or a tenant defines a policy id the platform
  also defines.
- **External attribute unavailable**: a statement reads `ext.<provider>.<name>` with `onMissing: indeterminate`
  (default) and the provider failed, timed out (the attribute timeout, 6 % of `cosec.pipeline.timeout`) or is not registered on this
  instance. A blacklist source failure makes every request 503 unless a DENY matches.
- **Only IPv6 clients get 503, on a statement reading `ext.ip2region.*`**: the host has only the bundled IPv4 ip2region
  database, and an address no loaded database covers is unavailable, not absent (`ATR-9`). Confirm with the startup
  line `ip2region databases: [IPv4]. The IPv6 addresses are unavailable: ...` and the clients' addresses in the audit
  events. Fix: load an IPv6 database with `cosec.ip2region.ipv6-location`, or put `onMissing: nomatch` (with its
  control-plane confirmation) on a DENY where letting an unlocatable client past it is what the policy means.
- **A DENY's condition errored**, or the tenant's boundary statement errored (a condition evaluation error); a failing
  ALLOW simply does not match. (A header read by any document in the view that arrives with different values is rejected
  earlier with `400 invalid-request` before evaluation regardless of ALLOW or DENY, `PIP-12`; one value repeated reads
  as that value.)
- **Rate limiter cannot count** and the matching rule has `strictFailure: true` (on a Redis Cluster, `CROSSSLOT` in
  the log; without Redis, a full `LocalRateLimiter`: for both see "Rate limiting" in [responses.md](responses.md)).
- **A REQUIRED decision listener failed or timed out** (20 % of `cosec.pipeline.timeout`): it turns a permit into 503.
- **The authenticator's dependency failed** (for example the API key or revocation store); a revocation store that
  cannot be read lets the request's token through instead (the documented exception to fail closed), unless
  `cosec.authentication.revocation.fail-closed` is on. A refresh fails then (`RevocationUnavailableException`, `IDN-14`):
  answer it 503 and retry once Redis answers.
- **An id with an unpaired UTF-16 surrogate** (IDN-10, RC1-52): an authenticator gave a principal whose id, tenant,
  credential id or claimed roles hold one (`Principal [<id>] of tenant [<tenant>] holds an id with an unpaired UTF-16
  surrogate`), an API key record names one (`API key [<id>] holds an id ...`), or the `MembershipProvider` answered a
  space, role or policy id with one (`The membership provider answered an id with an unpaired UTF-16 surrogate`). A
  Redis key would hold `?` in its place, sharing another id's key, so the request fails closed. Fix the source: an id
  is Unicode text. Logs write such a surrogate as `\uD800`, never `?`: `beta\uD800` is not the tenant `beta?`.
- **Every request is 503 after upgrading from 8.0.0-alpha** (revoked tokens `503` instead of `401`, the control API
  `500`) and the log says `holds content this cache cannot read (format[1], this node writes format[2]`: the data
  alpha wrote through CoCache 6. Stop every instance and move it with the `cosec-migrate` of 8.0.0-alpha.4 (dry run
  first): 8.0.0's no longer has the command. Never delete those keys by hand: a deleted revocation accepts its token
  again.
- **`cosec-migrate publish` refuses** with `Refused: [<p>:meta:cocache8] marks a CoCache 6 to 8 upgrade`: an
  8.0.0-alpha upgrade stopped after it deleted the documents, which are in its export. Finish it with the 8.0.0-alpha.4
  `cosec-migrate` (`publish --resume`, `--in` on the export the message names), or check every document the marker
  lists is published and delete the key.
- **Every request with one API key is 503** and the log says `API key format [null] is not 3.` (`null`: the record has
  no `format`, as a key written by 7.x; `2`: an 8.0 pre-release key, which must be re-issued and deleted): convert
  the 7.x keys with `cosec-migrate api-keys` (dry run first; grant the report's memberships and role bindings, then run
  it again without `--dry-run`).
- `503` (`AUTHENTICATOR_UNAVAILABLE`) for every token of one issuer, and its served refresh and logout `503` too: the
  issuer runs a later CoSec whose tokens mark a header parameter critical (JWS `crit`), which this version does not
  understand (IDN-47, `TokenNotUnderstoodException`). Upgrade this instance; the same tokens then pass. A malformed
  `crit` is `401` `token-invalid`.
- **A refresh, logout or switch is 503 during a rolling upgrade, logging `a later CoSec wrote the session record`**
  (`SNP-27`): a newer instance wrote a session member this older one must understand (its `crit`); the record is
  refused, never rewritten, and the session kept. Upgrade the instance. `cosec.stored.refused{reason="later"}` counts
  these; `reason="malformed"` means a broken record, not a version. The control API answers such a record of the
  control plane or a shadow window `503` without detail, logging `a later CoSec wrote a stored record`. Outside a
  rolling upgrade the instance is older than the records it meets (a rollback after the newer version wrote them, an
  older image scaled out, an instance cut off from Redis for over an hour): not supported, and it refuses rather than
  permits until it runs the newer version; `GET /instances` names each instance's release
  (https://cosec.ahoo.me/operations/upgrading#what-is-not-supported).

## Probes answer 401 or 503, or pods restart before the first publish

A readiness or liveness probe that answers CoSec's problem+json (`503` before the first platform document, `401` after it)
or pods that restart in a loop on a new deployment: to CoSec a probe is a request like any other (`STA-4`), on the
application port of an application and on a WebFlux application's management port. Readiness over HTTP needs one
statement permitting `GET` on `/actuator/health/readiness` and `/actuator/health/liveness` for anyone (Spring Boot 4 serves the probes on every platform); a
liveness or startup probe must not depend on the platform
document: on WebMvc point it at `management.server.port` (outside CoSec), on WebFlux use a `tcpSocket` probe on the
application port. https://cosec.ahoo.me/operations/troubleshooting#probes-answer-401-or-503
