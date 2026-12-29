---
title: "Troubleshooting"
description: "Find out why a request was denied, allowed, refused or failed, and why an instance does not start, starting from the symptom."
---

# Troubleshooting

For developers and operators diagnosing an unexpected decision, a startup failure, or a control-plane error. Start from
the symptom; each section gives the log signature, cause, and fix, linking to the canonical page for full details.
Quoted messages match what CoSec logs or returns verbatim; `<...>` marks substituted values. Every problem body uses
`type: https://cosec.ahoo.me/problems/<slug>`, with one section per slug below.

## Find out what decided

Response bodies expose only what the client can act on. Diagnose using the audit event and `explain`:

1. Read the `CoSec-Request-Id` response header (also `requestId` in every problem body).
2. Locate its audit event in `me.ahoo.cosec.audit` (denials, `429`, `503`, and `500` log at `WARN`/`ERROR`): check
   `authorization.reasonCode`, `authorization.reason`, `authorization.source`, `binding`, and `snapshotVersion`
   ([Audit events](./observability.md#audit-events)).
3. Use the control plane's `explain` API to inspect every statement evaluated
   ([Explaining a decision](../integration/checks.md)). With `cosec-opentelemetry`, the deciding statement also appears
   on the `cosec.authorize` span ([Tracing](./observability.md#tracing)).

## By status code

| Status | Problem `code` | Go to |
|---|---|---|
| `400` | `INVALID_REQUEST` | [`invalid-request`](#invalid-request) |
| `401` | `UNAUTHORIZED` | [`unauthorized`](#unauthorized) |
| `401` | `TOKEN_INVALID`, `TOKEN_EXPIRED`, `TOKEN_REVOKED` | [`token-invalid`](#token-invalid), [`token-expired`](#token-expired), [`token-revoked`](#token-revoked) |
| `403` | `FORBIDDEN` | [`forbidden`](#forbidden) |
| `403` | `SCOPE_REJECTED` | [`scope-rejected`](#scope-rejected) |
| `429` | `TOO_MANY_REQUESTS` | [`too-many-requests`](#too-many-requests) |
| `503` | `UNAVAILABLE` | [`unavailable`](#unavailable) |
| `500` | `INTERNAL_ERROR` | [`internal-error`](#internal-error) |

A `5xx` without a `type` under `https://cosec.ahoo.me/problems/` did not come from CoSec
([gateway error](#a-permitted-request-answers-500-with-the-gateways-own-error-body)). Explicit and implicit denies share
the same HTTP response; check the audit event to distinguish them. For status mapping rules, see
[Web integration](../integration/web.md); for control-plane statuses, see [Control-plane errors](#control-plane-errors).

### `invalid-request` {#invalid-request}

Refused before authentication because the request cannot be read unambiguously (`kind: BAD_REQUEST` in audit):

- **Ambiguous path:** contains `.` or `..` segments, a malformed percent-escape, an interior empty segment (`//`), an
  encoded separator (`%2F`), or a backslash (`\`, `%5C`). A trailing `/` is allowed.
- **Encoded `;` or control characters in path:** contains `%3B`, raw control characters, or `%00`–`%1F` / `%7F`. Check
  `request.path` in the audit or access log for these sequences. Move the value to query/body or double-encode `%`
  (`%253B`). Trailing `.` or spaces and `%25` are allowed.
- **Conflicting scope/device headers:** `CoSec-Space-Id` or `CoSec-Device-Id` sent multiple times with different values
  (including blank alongside non-blank).
- **Route map capture** alters resource id segments.
- **Conflicting policy-read header:** a header read by any condition, boundary, or rate-limit rule in the request's
  documents arrived multiple times with different values (checked once documents are resolved, regardless of statement
  effect or whether the statement matches). Common with multi-hop proxies appending separate `X-Forwarded-For` lines:
  combine them into one header, or read `environment.ip` instead.
- **Gateway mode:** unreadable `CoSec-Identity` header
  ([A service behind the gateway refuses requests](#a-service-behind-the-gateway-refuses-requests)).

Fix the client ([Web integration](../integration/web.md)). On the control API, `400` includes `detail`
([Control-plane errors](#control-plane-errors)).

### `unauthorized` {#unauthorized}

The caller is anonymous and the request was denied (including scope rejection of an anonymous caller).

1. **Check credential placement:** `Authorization` header, `authorization` query parameter
   (`cosec.pipeline.allow-query-token=true`), `authorization` cookie (`cosec.pipeline.allow-cookie-token=true`), or
   [`cosec.pipeline.api-key-header`](./configuration.md#pipeline) with `cosec.api-key.enabled=true`.
2. **Check intent:** bind an allow statement for anonymous callers if public access is intended; otherwise send a
   credential.

### `token-invalid` {#token-invalid}

The token or API key was rejected and the resulting anonymous evaluation was denied. (If an allow permits anonymous
callers, a rejected credential proceeds as anonymous.)

- **Secret/algorithm mismatch or JWT off:** issuer and verifier must share
  [`cosec.jwt.secret` and `cosec.jwt.algorithm`](./configuration.md#jwt); `cosec.jwt.enabled=false` rejects all tokens.
- **Invalid claim shape:** `tenantId` is empty or non-string; `roles`/`policies` is not a string array; `attributes` is
  not an object or contains reserved `apiKeyId` ([Authentication](../integration/authentication.md#tokens)).
- **Unpaired UTF-16 surrogate in an id:** `sub`, `tenantId`, `jti`, `roles`, or `policies` contains an unpaired
  surrogate (e.g. `"beta\uD800"`). CoSec's issuer refuses to sign one (`Principal [alice\uD800] holds an unpaired UTF-16
  surrogate ...`). Fix the issuer or user store.
- **Blank subject:** `sub` is whitespace-only. CoSec's issuer logs `A token has a subject that is not blank (IDN-38).`.
  Ids are never trimmed (`" alice "` is distinct from `alice`).
- **Slash in tenant or app id:** `tenantId` or `aud` contains `/` (e.g. `acme/west`), which is invalid because tenant
  and app ids are single path segments ([Upgrading](./upgrading.md#tenant-and-app-ids-hold-no-slash)).
- **Clock skew at second boundaries:** intermittent failures logging
  `Token refused as not valid yet: The token's iat is later than this instance's clock` (`subject.rejected`:
  `TOKEN_NOT_YET_VALID`). Issuer clock leads this host by more than
  [`cosec.authentication.revocation.skew`](./configuration.md#authentication) (5 s). Sync clocks with NTP; raise skew
  only for a known bounded drift.
- **Delegation token:** token carries an `act` claim (`reasonCode: DELEGATION_UNSUPPORTED`). Use a direct principal
  token ([Authentication](../integration/authentication.md#tokens)).
- **API key:** SHA-256 hash not stored, disabled, or expired ([API keys](../integration/authentication.md#api-keys)).
  Requests carrying an API key ignore any bearer token.
- **Unknown or deactivated principal:** `MembershipProvider` returned `Unknown` or `active = false` for an API key or
  a `cosec.membership: provider` token (`subject.rejected` is `API_KEY_INVALID` or `TOKEN_INVALID`; `subject.refused`
  names principal and credential). Ensure the principal exists and is active; call `invalidate` on
  `CoCacheMembershipProvider` to bypass TTL. (A known active principal with empty roles yields `forbidden`, not
  `token-invalid`.)
- **Behind a gateway:** wrong `CoSec-Identity` version, missing `auth.exp`, or future issue time
  ([A service behind the gateway refuses requests](#a-service-behind-the-gateway-refuses-requests)).

### `token-expired` {#token-expired}

Access token lifetime expired: refresh it ([Authentication](../integration/authentication.md)) or check clocks and
[`cosec.jwt.token-validity.access`](./configuration.md#jwt). Behind a gateway, the forwarded identity may also exceed
`max-age` ([A service behind the gateway refuses requests](#a-service-behind-the-gateway-refuses-requests)).

A refresh returning `token-expired` means the session lifetime expired
([`cosec.jwt.session.lifetime`](./configuration.md#jwt), default 30 days) — sign in again.

**Every refresh returns `401 token-expired` (or `unauthorized`) and clients sign out on expiry:** no policy permits an
anonymous `POST` to the refresh route (expired tokens authenticate as anonymous). Check `WARN`
`cosec.authentication.login.refresh.path=<path>: no statement permits an anonymous POST of it` (or `a DENY statement
matches` / `the tenant's platform boundary does not cover it`) and `cosecLoginRoutes` health (`denied since`). Permit
`http:POST` on the refresh and logout paths for anyone
([What your application serves](../integration/clients.md#what-your-application-serves)).

### `token-revoked` {#token-revoked}

The token was revoked on logout or by a subject revocation (including tokens issued within
[`cosec.authentication.revocation.skew`](./configuration.md#authentication), 5 s, after a subject revocation) — sign in
again. On refresh, `token-revoked` also fires when a session ended due to logout or refresh-token reuse past
`cosec.jwt.session.rotation-leeway` (30 s): look for two clients sharing a session or a delayed retry.

If a logged-out token still works briefly on another replica, local negative caching (30 s) bounds missed invalidations;
during Redis outages, token verification accepts tokens without revocation checks
([When Redis is unavailable](./storage.md#when-redis-is-unavailable)).

### `forbidden` {#forbidden}

Caller is authenticated, but denied. Check audit `reasonCode` (`EXPLICIT_DENY`, `IMPLICIT_DENY`, or `BOUNDARY`) and run
`explain` ([Find out what decided](#find-out-what-decided)):

- **`EXPLICIT_DENY`:** a `DENY` overrides all allows ([Security model](../guide/security-model.md)). Note that a
  principal's `DENY` bindings/attachments apply to all of its API keys regardless of key cap
  ([API keys](../integration/authentication.md#api-keys)).
- **`IMPLICIT_DENY`:** verify action/resource (route-mapped action/resource when a route map is active), condition, and
  binding scope ([Policy language](../policies/language.md), [Role permissions](../policies/role-permissions.md)).
  Membership updates apply after issuing a new token or once the membership cache refreshes.
- **`BOUNDARY`:** an allow matched, but the tenant's platform boundary does not cover the request.

### `scope-rejected` {#scope-rejected}

The requested scope cannot be granted:

- The credential's app (`aud`) does not match the host's app (gateway route metadata `cosec-app-id`, else
  [`cosec.authorization.scope.app-id`](./configuration.md#authorization)), is absent when required, or is not a valid
  app id (blank, `*`, contains `:`, `/`, control characters, or > 128 chars; [Apps](../integration/authentication.md#apps)).
- `CoSec-Space-Id` names a space in which the principal holds no role.

Send the host's app (or none where unscoped) and a space the principal belongs to
([Trust boundaries](../guide/security-model.md#trust-boundaries)).

### `too-many-requests` {#too-many-requests}

A permitted request exhausted a rate-limit rule (`RateLimit-*` and `Retry-After` headers; audit `reasonCode:
TOO_MANY_REQUESTS`; [Rate limiting](../policies/rate-limiting.md)).

- **Unrelated callers share a limit:** the rule's bucket `key` resolves to the same value for them.
- **Effective limit is N× configured:** without a `ReactiveStringRedisTemplate` bean, `LocalRateLimiter` counts per
  instance ([Rate limiting](./configuration.md#rate-limiting)).
- **Rule never triggers:** denied requests never spend permits, and a failing limiter skips non-strict rules
  (`Rate limiter unavailable: rule [<id>] is skipped.` at `WARN`).

### `unavailable` {#unavailable}

CoSec failed closed because no decision could be made (`decision: INDETERMINATE`; `503` never carries `Retry-After`).
Match `authorization.reason` / metric `cause`:

| `reason` / metric `cause` | Cause | Fix |
|---|---|---|
| `INDETERMINATE: SourceUnavailable` / `source_unavailable` (every request) | No platform document published (`cosec-migrate bootstrap` writes only the platform tenant document) or Redis lost it. Readiness latches open after first load, so a later loss returns `503` while `cosecSnapshot` goes `DOWN` ([Instance is not ready](#instance-is-not-ready)). | Publish a platform document with `cosec-migrate publish` ([The first documents](./storage.md#the-first-documents)). |
| `INDETERMINATE: SourceUnavailable` / `source_unavailable` (specific tenants) | Tenant is in [`cosec.authorization.snapshot.fail-closed.tenants`](./configuration.md#snapshot) and lag passed `fail-closed.max-lag` (`Snapshot lag [<lag>] exceeds the fail-closed bound [<max>] of tenant [<tenant>].`). | Restore Redis; see [Decisions use an old revision](#decisions-use-an-old-revision). |
| `INDETERMINATE: SourceUnavailable` / `source_unavailable` (general) | Cold load timed out or failed, value undecodable, or previously seen document disappeared (`Loading snapshot document [<doc>] failed.`, `Snapshot document [<doc>] disappeared from the store; failing closed.`). | Restore Redis or publish a readable revision ([When Redis is unavailable](./storage.md#when-redis-is-unavailable)). |
| `INDETERMINATE: DocumentInvalid` / `document_invalid` | Stored document fails to compile on this instance (e.g. written by a newer release during a rolling upgrade, written outside the control plane, or invalidated by a platform `limits`/`attributes` change). Logged once at `ERROR`: `Snapshot document [<doc>] revision <n> does not compile against the limits and attributes of platform revision <p>; every request that needs it fails closed (503) until a revision that compiles is published.` (`... compiles; it is decided with again.` at `INFO` on recovery). Listed in `cosecSnapshot` `invalid` / `invalidFirst`. | Complete the rolling upgrade or publish a valid revision through the control plane. |
| `cosec-migrate publish` prints `Refused: [<p>:meta:cocache8] marks a CoCache 6 to 8 upgrade...` | Stale migration marker key `<p>:meta:cocache8` remains in Redis. | Verify every listed document is published, then delete the marker key. |
| `INDETERMINATE: MissingPolicies`, `AmbiguousPolicy` / `missing_policies` | Binding or attachment references an undefined policy, or both platform and tenant define the same policy id. | Fix the document via the control plane. |
| `INDETERMINATE: MembershipUnavailable` / `membership` | `MembershipProvider` failed or exceeded 10 % of `cosec.pipeline.timeout` (`The membership loader did not answer within ...`), or returned an id with an unpaired UTF-16 surrogate (`The membership provider answered an id with an unpaired UTF-16 surrogate for principal [<id>].`). | Fix the provider/store or remove the invalid surrogate character. |
| `INDETERMINATE: AttributeUnavailable` / `attribute` | External attribute provider failed or exceeded 6 % of `cosec.pipeline.timeout` (`<provider> failed to fetch [...]` at `WARN`, at most every 10 s per provider). For IPv6-only failures on `ext.ip2region.*`, startup logs `ip2region databases: [IPv4]. The IPv6 addresses are unavailable: ...`. | Fix the provider, tune `AttributeProvider.timeout` / `cosec.pipeline.timeout`, or load an IPv6 DB via [`cosec.ip2region.ipv6-location`](./configuration.md#feature-switches) (or set `onMissing: nomatch` if intended). |
| `INDETERMINATE: MatcherFailed` / `matcher` | A `DENY` statement's condition (or its policy condition) failed evaluation. (Failing `ALLOW` simply does not match; conflicting policy-read headers fail earlier with `400` [`invalid-request`](#invalid-request).) | Fix the failing condition. |
| `INDETERMINATE: BoundaryUnavailable` / `boundary` | Tenant boundary statement failed evaluation on a permitted request (e.g. external attribute error). | Fix the boundary or attribute provider. |
| `INDETERMINATE: RateLimiterUnavailable` / `rate_limiter` | Strict rule could not count (`Rate limiter unavailable: rule [<id>] refuses the request.` at `ERROR`), or `LocalRateLimiter` hit its bucket bound (`The local rate limiter holds its maximum of buckets (rule [<id>]: <n> of <max>, all: <n> of <max>).`). | Restore Redis, drop `strictFailure`, or key local rules on bounded values / move to Redis ([The local limiter is bounded](../policies/rate-limiting.md#the-local-limiter-is-bounded)). |
| `INDETERMINATE: RequiredListenerFailed` / `required_listener` | `REQUIRED` decision listener failed/timed out on a permit (`REQUIRED decision listener [<name>] failed on request [<id>].`), or break-glass permitted without any `REQUIRED` listener (`Request [<id>] permitted through break-glass, but no REQUIRED listener is registered.`). | Fix the listener's backend or register a `REQUIRED` listener ([Decision listeners](./observability.md#decision-listeners)). |
| `AUTHENTICATOR_UNAVAILABLE` / `authenticator` | Authenticator failed or exceeded 20 % of `cosec.pipeline.timeout` (e.g. Redis API-key store unreachable). Also triggered by: unknown JWS `crit` header from a newer issuer (`TokenNotUnderstoodException`, `The <route> route was given a token whose crit header names what this version does not understand`); custom authenticator claiming reserved method `jwt` (`The authentication method [jwt] is CoSec's own token's ...`); unpaired surrogate or blank id in principal/API key (`Principal [<id>] of tenant [<tenant>] holds an id with an unpaired UTF-16 surrogate ...`, `A principal id is not blank.`, `API key [<id>] has a blank principal.`); or unsupported API key format (`API key format [null] is not 3.`). | Restore store; upgrade reader for newer `crit`; rename custom auth method; fix bad ids; convert 7.x API keys ([Upgrading](./upgrading.md#api-keys-narrow-and-memberships-decide)) or reissue keys in any other format. |
| `DEADLINE_EXCEEDED` / `deadline` | Total pipeline duration exceeded [`cosec.pipeline.timeout`](./configuration.md#pipeline). | Inspect the trace for the slow stage. |

A matching `DENY` still wins (`401`/`403`) even when another document is unavailable.

### `internal-error` {#internal-error}

An unmodelled exception (defect in CoSec or an extension). Logged at `ERROR` with stack trace as
`Request [<requestId>] failed with an unmodelled exception.` (never exposed in the response body).

Gateway-specific `500` causes:

- **Identity cannot be forwarded** (`Request [<requestId>]: the identity cannot be forwarded.`):
  - `The credential of [<subject>] never expires: a service could not bound the identity.`: add `expires-at` to the API
    key (or `exp` to the token), or set route metadata `cosec-identity: false`.
  - `The identity of [<subject>] is <n> bytes encoded, over the limit of <max>: ...`, `Claim [<name>] is <n> characters,
    over 1024.`, or `Claim [<name>] is a <type>, not a string, number or boolean.`: trim roles or
    [`cosec.gateway.identity.claims`](./configuration.md#gateway-identity), or raise `max-size` on both gateway and
    downstream services.
- **Invalid route `cosec-app-id` metadata:** `The cosec-app-id of route [<routeId>] cannot be an app id: ...` or
  `The cosec-app-id of route [<routeId>] is a <type>, not a string: ...`. Fix the route metadata to a valid quoted app
  id string ([Gateway](../integration/web.md#gateway)).

## A permitted request answers 500 with the gateway's own error body {#a-permitted-request-answers-500-with-the-gateways-own-error-body}

CoSec permitted the request, then the gateway failed to reach the upstream target. The response is Spring Boot's default
error JSON (no `type` under `https://cosec.ahoo.me/problems/`), and `AbstractErrorWebExceptionHandler` logs e.g.
`500 Server Error for HTTP GET "<path>"` with `java.net.UnknownHostException: Failed to resolve '<host>'`. Fix the
route's `uri` or DNS/Service target rather than CoSec policies.

If instead the log shows `IllegalStateException: Not sent: since CoSec permitted this request`, a `Retry` filter retried
a request taken over by another route — place `Retry` on the target route instead
([Forwarding the identity](../integration/web.md#forwarding-the-identity)).

## Request allowed unexpectedly

1. Check `source.policy`, `binding`, and `breakGlass` in the audit event or `explain` output.
2. **Broad allow:** narrow `*`/`**` actions, resources, or `*` subjects, or add a condition/`DENY`.
3. **Unmatched deny:** use `explain` to verify which of action, resource, or condition missed.
4. **Break-glass:** `breakGlass: true` with `source.policy: cosec:root` — revoke via the control plane if no longer
   needed.
5. **Stale revision:** compare `snapshotVersion` against the published head
   ([Decisions use an old revision](#decisions-use-an-old-revision)).
6. **Mapped route:** `http:*` platform denies/rate limits do not match paths mapped by a route map. Look for `WARN`
   `[<doc>] revision <n>: <count> mapped route(s) escape its http: statements …` and add rules for the mapped actions
   ([What CoSec warns about](../scenarios/route-maps.md#what-cosec-warns-about)).

## A check in code answers false though the documents permit it {#a-check-answers-false}

`AuthorizationChecker.check` returns `false` (`decide` returns `Deny(null)`) before reading policies when:

- **Request already ended:** the `SecurityContext` outlived the response (stored in a field, cache, async job, or Spring
  MVC `ERROR` dispatch). Check within the request ([Checks in code](../integration/checks.md#how-a-check-relates-to-the-request-pipeline)).
- **Non-pipeline context:** hand-built or mocked `SecurityContext`. Adapter readers ignore it (`securityContextOrNull()`
  returns `null`, logging `A SecurityContext is bound … that CoSec's pipeline did not make, and it is ignored` at `WARN`
  at most once per minute). In tests, use `PipelineFixture.securityContext` or `PermittedRequest`.
- **Invalid action or path:** action lacks `:`, uses a lower-case `http` method, or uses a path enforcement rejects.

Logger `me.ahoo.cosec.runtime.AuthorizationChecker` logs each caller mistake at `WARN` (at most once/min per kind) and
every occurrence at `DEBUG`:

| Message starts with | Fix |
|---|---|
| `Check denied before any policy was read: the SecurityContext is not one the pipeline made` | Use the adapter-bound context (or `PipelineFixture` / `PermittedRequest` in tests). |
| `Check denied before any policy was read: its request has ended` | Check before closing the response/transport `Outcome`. |
| `Check denied before any policy was read: the action is not` | Use `service:verb` or `http:<UPPERCASE_METHOD>`. |

Rejected paths are not logged because they may be client-controlled.

## A published revision is no longer the head {#a-published-revision-is-no-longer-the-head}

`HEAD_LOST` change event, `cosec.control.revisions.lost` increment, or `ERROR` from `me.ahoo.cosec.control.lifecycle`:
`[<doc>] revision <n> (<digest>) was published and is not on the head's chain, now at revision <m>`. A Redis failover
with asynchronous replication dropped the head write while keeping the index entry, so the change is not in effect (e.g.
a revoked binding grants again). Republish the change on the current head (or roll back), and configure
`min-replicas-to-write` on Redis ([Redis requirements](./storage.md#redis-requirements)). Data-plane nodes that had
installed the lost revision log a regression and follow the head back.

## Revisions reclaimed within min-age {#revisions-reclaimed-within-min-age}

`cosec.control.revisions.reclaimed-young` rises and `me.ahoo.cosec.control.store` logs `WARN`
`records younger than ... reclaimed` naming the document: total retained bytes exceeded `max-count` × document cap, or
the index held > 26,214 entries beyond `max-count`. The latest `max-count` revisions, the head, and open-change bases
are always kept, but rollbacks to older revisions may return `410`. Identify the client publishing large documents in a
loop from change audit events and rate-limit it per tenant ([Control API rate limiting](../policies/rate-limiting.md#the-control-api)).

## Decisions use an old revision

`snapshotVersion` (audit) or `cosec.snapshot.version` (span) lags the published head:

- **Redis unreachable:** logs `Snapshot document [<doc>] revision <n> has not been confirmed for <lag>.` (`WARN` at 6
  intervals / 60 s) and `... is stale: not confirmed for <lag>.` (`ERROR` at 30 intervals / 5 min). Restore Redis.
- **Missed invalidation:** periodic revalidation catches up within [`revalidate-interval`](./configuration.md#snapshot)
  (default 10 s, max 5 min). If lag exceeds that with Redis healthy, inspect revalidation errors in the log.
- **Mismatched namespace:** verify every instance and control host share [`cosec.key-prefix`](./configuration.md#key-prefix)
  and the same Redis.
- **Slow compile:** `Compiling snapshot document [<doc>] revision <n> did not end within <budget>; ...` (`ERROR`) keeps
  the prior revision ([A compilation does not end](#a-compilation-does-not-end)).
- **Lost write after failover:** `Snapshot document [<doc>] regressed from revision <a> to <b>; ...` (`ERROR`) —
  republish the change and run [`cosec-migrate verify-chain`](./upgrading.md#verify-the-revision-chains).

Check `GET /documents/<doc>/revisions/<n>/propagation`, `cosec.snapshot.lag`, `cosec.snapshot.lagging`, and
`cosec.snapshot.regressions` ([Snapshot metrics](./observability.md#snapshot-metrics)).

## `propagation` answers `unknown` above 0

`GET /documents/{key}/revisions/{rev}/propagation` counts live instances whose resident-document record cannot be read
in `unknown`. Until `unknown == 0`, an instance may still hold an older revision. Causes:

- **Failing resident writes:** the instance logs `Writing the resident documents failed; the next cycle writes it
  again.` (`WARN`) every report interval — typically missing Redis ACL `~<s>:shadow:resident:<instance>*`
  ([Redis keys](./storage.md#redis-keys)).
- **Undecodable resident record:** control host logs `The resident documents of instance [<instance>] do not read:
  propagation counts it unknown (<why>).` (`WARN`, at most every 5 s). A newer format in `<why>` means the data-plane
  instance is newer than the control host (upgrade control plane); otherwise corrupt data — restart that instance to
  overwrite it.

## A record a later version wrote {#a-record-a-later-version-wrote}

During a rolling upgrade, an older instance logs (`WARN`, at most once/min)
`The session store could not <operation>: a later CoSec wrote the session record (members [<path>] in its crit) ...` (or
on a control host, `Control API <method> <path> (request <id>) is 503: a later CoSec wrote a stored record (the <record>
record), members [<path>] in its crit ...`), returns `503` without modifying the record, and increments
`cosec.stored.refused{reason="later"}`. Upgrade the instance so every node runs the newer version
([What is not supported](./upgrading.md#what-is-not-supported); check versions via `GET /instances`).

If `cosec.stored.refused{reason="malformed"}` rises instead, corrupt or foreign data was written to CoSec's Redis keys
([Record formats](./storage.md#record-formats)).

## A service behind the gateway refuses requests

A service in [`cosec.pipeline.mode=gateway`](./configuration.md#pipeline) trusts `CoSec-Identity` from the gateway (no
header = anonymous; an invalid header is never treated as anonymous):

| Status | Cause | Fix |
|---|---|---|
| `400` `invalid-request` | Malformed base64url v1 JSON or `crit`, missing fields, unpaired surrogate, blank `sub`/`tenant`/`rid`, invalid tenant id (e.g. `/`), exceeds [`cosec.pipeline.identity.max-size`](./configuration.md#pipeline), duplicate header, or unresolvable scope. | Ensure only CoSec gateway sets the header, and service `max-size` ≥ gateway `cosec.gateway.identity.max-size`. |
| `401` `token-invalid` | Unsupported identity version, missing `auth.exp`, or future issue time past [`cosec.authentication.revocation.skew`](./configuration.md#authentication). | Upgrade gateway and service together; sync clocks. |
| `503` `unavailable` | Unknown `crit` member written by a newer gateway/service (`cosec.identity.refused{problem="unavailable"}`). | Upgrade the service. |
| `401` `token-expired` | Credential expired or identity older than [`cosec.pipeline.identity.max-age`](./configuration.md#pipeline) + skew. | Sync clocks; raise `max-age` if hops are slow; in tests, mint a fresh [`IdentityHeader`](../integration/web.md#services-behind-the-gateway) per request. |
| `431` (Netty/Jetty) or `400` without CoSec body (Tomcat) | Total HTTP headers exceeded the web server's request-header limit. Starter derives 16 KB by default when `server.max-http-request-header-size` is unset; check startup log (`derived from`, `below ... as the operator set it`, or `not derived` if another bean/customizer mutated `ServerProperties`). Inspect bound `ServerProperties.maxHttpRequestHeaderSize`, not raw `Environment`. | Unset `server.max-http-request-header-size` or raise it to at least the derived size. |

Exact causes are never returned to clients; check logger `me.ahoo.cosec.runtime.identity.IdentityGate` (`WARN` at most
once/min per problem, `DEBUG` for every refusal):

```text
Request [<id>]: the forwarded identity is refused (<status> <problem>), <reason>.
```

Counted in [`cosec.identity.refused{problem}`](./observability.md#web-and-identity-meters).

**Every request arrives as anonymous:** the gateway forwards `CoSec-Identity` only on load-balanced `lb` scheme routes
(`lb://`, `lb:http://`, `lb:https://`, `lb:ws://`, `lb:wss://`) or routes with metadata `cosec-identity: true` (never
plain `http://`/`https://` without it or `cosec-identity: false`). Set `cosec-identity: true` for your own upstream
services; add `cosec.gateway.identity.forward-authorization=true` if the service also verifies the bearer token
([Forwarding the identity](../integration/web.md#forwarding-the-identity)).

## A refusal is answered with CoSec's body though a renderer is declared {#a-refusal-is-answered-with-cosecs-body-though-a-renderer-is-declared}

```text
Request [<id>]: the ProblemRenderer [<class>] failed with <exception>, so the <status> <slug> refusal is answered with CoSec's own body (PIP-34). ...
```

Your `ProblemRenderer` threw or returned no bytes; CoSec kept its own status/headers and fell back to its default body
(`WARN` at most once/min, `DEBUG` every time, counted in `cosec.problem.render.failed`). Ensure the renderer handles
every `ProblemType` (including future ones via a default branch). If no such line appears and your renderer is never
used, verify it is registered as a single Spring bean ([Problem renderer](../architecture/extending.md#problem-renderer)).

## Instance is not ready

Readiness stays `DOWN` until the platform document and all [`prewarm-apps` / `prewarm-tenants`](./configuration.md#snapshot)
documents are installed (liveness is unaffected):

- **No platform document:** logs `No platform document under [cosec:snapshot:platform] in Redis <host:port/db>: this
  instance is not ready ...` at startup and every 6 revalidation intervals. Publish one with `cosec-migrate publish`, or
  fix mismatched `cosec.key-prefix` / Redis DB.
- **Prewarm document failed to load/compile:** check `Loading snapshot document [<doc>] failed.` — fix/publish it or
  remove it from the prewarm list.
- **Redis unreachable:** retries automatically every 1–30 s (`Snapshot prewarm failed for [...]; retrying in ...` at
  `WARN`) and becomes ready once Redis answers.

Check `cosecSnapshot` health (`platform`: `installed`/`invalid`/`failed`/`absent`/`loading`, `prewarmed`, `missing`).
Include it in readiness with `management.endpoint.health.group.readiness.include=readinessState,cosecSnapshot`.

### `cosecSnapshotEviction` is DOWN {#cosecsnapshoteviction-is-down}

```text
Redis may evict CoSec's policy snapshot: maxmemory-policy is {<node>=<policy>}, not noeviction: an instance that loads an app or tenant document Redis evicted reads it as absent, and its DENY statements silently stop applying. Set maxmemory-policy to noeviction.
```

`EvictionPolicyMonitor` polls every Redis node's `maxmemory-policy` every `revalidate-interval` and logs `ERROR` when
any node allows eviction (`cosecSnapshotEviction` goes `DOWN`; recovers to `UP` with `Redis no longer evicts CoSec's
policy snapshot.` at `INFO`). Set `maxmemory-policy noeviction` on every node.

If the detail says `Cannot tell whether Redis may evict ...`, grant `+info` on the Redis user, or set
[`cosec.authorization.snapshot.eviction-check=warn`](./configuration.md#snapshot) once you have verified `noeviction`
out of band (`UP` with `eviction: unknown`; [Redis requirements](./storage.md#redis-requirements)). Keep
`cosecSnapshotEviction` out of readiness groups.

On the **control-plane host** (`cosec-control` image), readiness also includes `cosecControlStoreFormat`: an unrepaired
legacy control store leaves it unready with `format` naming `cosec-migrate repair-references`. Stop the host, run
`cosec-migrate repair-references`, and restart ([Control-plane store](./deployment.md#control-plane-store)). Probe on
management port `8081`, not `8080`.

## A pod runs out of memory {#a-pod-runs-out-of-memory}

| Symptom | Cause | Fix |
|---|---|---|
| `java.lang.OutOfMemoryError: Java heap space` (heap dump in `data/`) | Compiled documents + runtime exceed heap | Verify startup heap (`heap <n> MiB (Runtime.maxMemory())`; snapshots cap at 1/4 of heap) and raise `-Xmx` + container limit ([Memory](./deployment.md#memory)) |
| `java.lang.OutOfMemoryError: Direct buffer memory` | Netty buffers reached `-XX:MaxDirectMemorySize` | Raise direct memory + container limit; inspect `jvm_buffer_memory_used_bytes{id="direct"}` |
| `OOMKilled` (exit `137`) with no Java error | Container limit is below heap + direct + ~250 MiB JVM native overhead | Raise container limit or lower `-Xmx` / `MaxDirectMemorySize` ([Memory](./deployment.md#memory)) |

## Probes answer 401 or 503, or pods restart before the first publish {#probes-answer-401-or-503}

In `enforce` mode with `caller: credential`, HTTP probes on the application port (and on WebFlux's management port) pass
through the CoSec pipeline: `503` before the first platform document, `401` after unless permitted. (Hosts using
`gateway` mode or `caller: forwarded-identity` without `CoSec-Identity`, such as `cosec-control`, pass probes straight
to Spring; [Actuator on an application](../integration/web.md#actuator-on-an-application).)

- **HTTP readiness probe:** permit anonymous `GET` on the probe paths in the platform policy (`503` before first publish
  is the expected unready response).
- **Liveness/startup probe:** on WebMvc, target `management.server.port` (outside CoSec). On WebFlux, use a `tcpSocket`
  probe on the application port — never an HTTP liveness probe on an enforced port.
- **Control/login routes returning `404`:** on WebFlux, CoSec's control API and login routes listen only on the
  application port (and control service port), returning `404` on the management port. If they return `404` on the
  application port with a `WARN` about a `WebFilter` replacing the request, update that filter to use
  `ServerHttpRequestDecorator` or `request.mutate()`.

## A condition does not compile

- `` `<path>` is a credential header, which no attribute reference may read ``: policies cannot read `authorization`,
  `proxy-authorization`, `cookie`, `set-cookie`, `x-api-key`, `cosec-identity`, or `cosec.pipeline.api-key-header`. Use
  principal attributes or scope instead ([Headers](../policies/language.md#headers)).
- `` `<path>` is not a header name: a header name is an ASCII token (RFC 9110) ``: invalid characters after
  `http.header.`.
- **Undeclared `ext.*` attribute:** declare it in the platform document or deploy the `AttributeProvider` on the control
  host.
- `` is not a day of the week: `<value>` ``: `daysOfWeek` accepts only `MON`–`SUN` (uppercase 3-letter codes).
- **Path pattern cost bound exceeded** ([Path pattern bounds](../policies/language.md#path-pattern-bounds)):
  `the pattern is <n> characters, more than 2048`, `segment [<s>] has <n> parts (...), more than 16`, or `... more than
  2048` across mixed glob segments (segments after a leading `**` count twice). Split globs into whole `*`/`{name}`
  segments or simplify patterns.

## A pattern does not compile after an upgrade {#a-pattern-does-not-compile-after-an-upgrade}

- `` '<c>' is reserved for a future pattern syntax; write \<c> for the character ``: unescaped `[ ] ( ) | ! ^ $ \`.
  Escape with a backslash (`\$`, doubled in JSON; [Reserved characters](../policies/language.md#reserved-characters)).
  Scan stored documents before upgrading with [`cosec-migrate check-patterns`](./upgrading.md#check-the-patterns-before-an-upgrade).
- `` \<c> escapes nothing ``: backslash precedes a character outside `[ ] ( ) | ! ^ $ \ * ? { }`.
- `` a request path holds no backslash ``, `` hold no ';' ``, `` holds no control character ``, `` holds no dot segment ``,
  or `` more than the 256 a request path's segment holds ``: pattern cannot match any normalized path the pipeline
  admits; rewrite to match the normalized path. The same rules apply to route maps.
- **Changed match behavior on patterns containing `\`:** `\` is an escape character in patterns; use
  `cosec-migrate check-patterns` to find literal backslashes that need escaping (`\\`) and republish them.

## A compilation does not end {#a-compilation-does-not-end}

`Compiling snapshot document [<doc>] revision <n> did not end within <budget>; the load fails, and the revision is not
compiled again while that compilation runs.` (`ERROR`): compilation exceeded 2 s (cold load) or 30 s (reload). Cold
loads fail `503`; reloads keep the installed revision while lag grows (triggering lag alerts at 6/30 intervals and `503`
for `fail-closed.tenants` past `fail-closed.max-lag`). Each stuck compile holds a compile thread (derived as 1 per 2
cores, clamped to `[1, 4]`); if all threads are held, other loads time out fail-closed.

Validated documents compile in sub-millisecond time — look for a document written directly to Redis outside the control
plane and publish a corrected revision. Track stuck compiles via `cosecSnapshot` (`compileTimedOut`,
`compileTimedOutFirst`) and `cosec.snapshot.compile.duration{result="failure"}`.

## Shadow window waiting for an instance

Control plane logs `Shadow window <w> of change <c> is waiting for [<instances>]`: instances that previously reported on
the window stopped reporting (stopped, scaled down, or report lost in Redis failover). Live instances rewrite reports
within the report interval (10 s). Gone instances hold the window until `cosec.control.shadow.max-duration`, when it
closes *insufficient* listing them in `vanished` — publish with acknowledgement, or abandon and re-stage
([Shadow mode](../policies/testing.md#trying-changes-in-shadow-mode)).

## Shadow window waiting for an acknowledgement

Control plane logs `Shadow window <w> of change <c> is waiting for the acknowledgement of [<instances>]` (also in
`shadow.waitingFor` on `GET /changes/{id}`): the window waits for every live shadowing instance (status written in the
last minute, `shadows: true`) to acknowledge it.

- **Older-version instance:** sends no acknowledgements; wait 1 min after replacing old instances.
- **Cannot read staged list:** instance logs `The staged list cannot be read since it was at <instant>` and
  `cosec.shadow.staged.age` rises. Grant read ACL on `<s>:candidate-staged:all` ([Redis keys](./storage.md#redis-keys)).
  If *no* instance acknowledges, verify `<s>:candidate-staged:all` has its `.kept` marker (written on next stage or
  shadow pass).
- **Newly started instance:** acknowledges within a few report intervals once compiled.
- **Unreadable instance status:** control host logs `The status of instance [<instance>] does not read: it counts as
  live and acknowledging no shadow window until it reads, or until a minute after its last write, which its key's
  remaining life tells (<why>).` (`WARN`, once/min per instance; counted in `cosec.control.shadow.status.unreadable`).
  A newer format in `<why>` means upgrade control hosts; otherwise stop/restart the corrupt instance.

Hosts with `cosec.authorization.shadow.enabled=false` (like `cosec-control`) or a custom `CandidateSource` report
`shadows: false` and never block windows. If `waitingFor` is empty, the window is waiting for traffic samples until
`cosec.control.shadow.max-duration`.

## Shadow window blocked by a candidate error

Any instance reporting `CANDIDATE_ERROR` blocks the shadow window because it could not compile the candidate — most
often an `ext.*` `AttributeProvider` deployed on the control host but missing (or with a different type) on a data-plane
instance. Deploy identical attribute providers everywhere before shadowing ([Testing changes](../policies/testing.md)).

## The typed control client does not read a document {#the-typed-control-client-does-not-read-a-document}

`ControlClient` throws `SnapshotFormatException`: `The control plane's answer does not read: a <entry> has members this
version does not know`. The control host is newer than `cosec-control-sdk`; the typed client refuses rather than drop
unknown members on `:apply`. Upgrade `cosec-control-sdk` to match the control host, or read JSON via `ControlService` in
the meantime ([Changing policies from your code](../integration/checks.md#changing-policies-from-your-code)). Unknown
enum values (change state, conflict) do not trigger this error.

## Social sign-in is refused: too many sign-ins in progress {#social-sign-in-is-refused-too-many-sign-ins-in-progress}

`authorize` throws `SocialAuthenticationException`
(`The [<provider>] provider has too many sign-ins in progress: try again shortly.`) and logs (`WARN`, once/min)
`Refused <n> [<provider>] sign-in start(s) since the last such line: <n> social sign-ins are in progress ...`. Active
OAuth states reached the deployment cap (1/64 of Redis memory at 512 B/state, or 100,000 if Redis reports no maxmemory;
10,000 for `InMemorySocialStateStore`; check startup line `Social sign-in states: ...`). Rate-limit the anonymous
sign-in start route at your edge; in-progress sign-ins are unaffected.

## Startup failures

### Startup fails on an unknown property

```text
CoSec does not read <n> cosec.* properties, which would do nothing:
  cosec.authentication.enabled
Remove or rename them: https://cosec.ahoo.me/operations/upgrading#removed-and-renamed-properties
```

A `cosec.*` key no module reads (typo or removed/renamed property;
[Removed and renamed properties](./upgrading.md#removed-and-renamed-properties)). Rename or remove it — this check
cannot be disabled ([Unknown properties](./configuration.md#unknown-properties)).

**Kubernetes service links:** for Services named `cosec` or `cosec-*`, Kubernetes injects env vars such as
`COSEC_GATEWAY_SERVICE_HOST` and `COSEC_GATEWAY_PORT`. CoSec skips those exact service-link variables in the process
environment, while mistyped env vars such as `COSEC_JWT_SECRT` or the same keys in `application.yaml` / system
properties still fail startup. Set `enableServiceLinks: false` in the pod spec to prevent injection altogether
([What the manifests set](./deployment.md#what-the-manifests-set)).

### Startup fails on the pipeline mode

- `cosec.pipeline.mode=gateway on a Spring Cloud Gateway host: ...`: remove `cosec.pipeline.mode=gateway` from the
  gateway (it always runs in `enforce` mode; `gateway` mode is for downstream services).
- Binding failure: value must be `enforce` or `gateway`.

### Startup fails because the network boundary is not stated {#startup-fails-because-the-network-boundary-is-not-stated}

```text
cosec.pipeline.mode=gateway: this service believes any CoSec-Identity header it receives, and the header carries no signature, so whoever can reach this service is whoever they claim to be ... State it once it is true: cosec.pipeline.identity.only-gateway-can-reach=true (the environment variable COSEC_PIPELINE_IDENTITY_ONLYGATEWAYCANREACH=true). It is not set (STA-7, ...).
```

Hosts trusting unsigned `CoSec-Identity` headers (`cosec.pipeline.mode=gateway`, `cosec.pipeline.caller=forwarded-identity`,
or a custom `IdentityGate` bean) require an explicit boundary attestation after network isolation is actually enforced
(Kubernetes `NetworkPolicy`, mTLS, or private network; see
[`k8s/examples/gateway-mode-service-networkpolicy.yaml`](https://github.com/Ahoo-Wang/CoSec/blob/main/k8s/examples/gateway-mode-service-networkpolicy.yaml)
and [`k8s/control/`](https://github.com/Ahoo-Wang/CoSec/tree/main/k8s/control)):

- Only the gateway can reach the host: `cosec.pipeline.identity.only-gateway-can-reach=true`
  (`COSEC_PIPELINE_IDENTITY_ONLYGATEWAYCANREACH=true`).
- Trusted services also call the host directly (required when the control service port is enabled):
  `cosec.pipeline.identity.only-trusted-callers-can-reach=true`
  (`COSEC_PIPELINE_IDENTITY_ONLYTRUSTEDCALLERSCANREACH=true`).

`It is [false]` (or `1`, `on`, empty) means the value is not literal `true`. Never set the flag before the network
boundary is in place.

### The control host's boundary check fails {#the-control-hosts-boundary-check-fails}

```text
FAIL reached the control host at 10.244.0.7:8080 from a pod no NetworkPolicy admits (curl exit 0): the cluster does not enforce the policies, and COSEC_PIPELINE_IDENTITY_ONLYTRUSTEDCALLERSCANREACH=true is false. Whoever reaches the host can state any principal.
```

The `cosec-control-boundary-check` Job ([`k8s/control/`](https://github.com/Ahoo-Wang/CoSec/tree/main/k8s/control))
reached the control host from an unauthorized pod, proving your CNI does not enforce `NetworkPolicy`. Remove the
attestation from your overlay until the CNI enforces the policies, then delete the Job and re-apply (never delete the
Job to hide the failure).

`FAIL could not tell` means no connection succeeded for 10 minutes: check `kubectl logs deploy/cosec-control` to ensure
the host is listening, or verify manually if your CNI actively rejects rather than drops blocked traffic.

### Startup fails on the control-plane image's settings {#startup-fails-on-the-control-plane-images-settings}

```text
cosec-control-server verifies no credential and issues no token: it believes the CoSec-Identity header it is sent, under the statement that nothing but the gateway and the services you name can reach it. cosec.jwt.enabled=true would wire verification or a login that nothing here uses ... (STA-10)
```

`cosec-control-server` rejects `cosec.jwt.enabled=true`, `cosec.api-key.enabled=true`,
`cosec.authentication.login.enabled=true`, `cosec.control.enabled=false`, `cosec.enabled=false`,
`cosec.control.http.enabled=false`, `cosec.pipeline.mode=gateway`, and `cosec.pipeline.caller=credential`. Remove the
offending key; if you need a control plane that verifies tokens or serves login, embed `cosec-control` in your own
application.

### Startup fails on two control services {#startup-fails-on-two-control-services}

```text
This instance runs the control plane, and cosec.control.service-url names a control-plane host as well: an application has one ControlService. ... (STA-11)
```

Choose one: remove `cosec.control.service-url` to run the in-process control plane, or set `cosec.control.enabled=false`
(or remove `cosec-control`) to call the remote host. `cosec.control.service-url needs cosec-control-http`: add
`me.ahoo.cosec:cosec-control-http`.

### Startup fails on the identity header limit {#startup-fails-on-the-identity-header-limit}

```text
cosec.pipeline.identity.max-size is 4096 bytes, below the 6144 bytes HttpControlService relays this host's callers within: it would relay identity headers larger than its own gate admits (IDN-43). Set cosec.pipeline.identity.max-size to at least 6144 bytes.
```

Raise `cosec.pipeline.identity.max-size` to at least `6144` bytes (or unset it to use the 8 KB default).

### A control call over HTTP fails on its client or its answer {#a-control-call-over-http-fails-on-its-client-or-its-answer}

```text
The control API's client follows redirects: a redirect is a refusal, and one followed would send CoSec-Identity where it points. ...
The control plane's answer is over 20971520 bytes (... read or declared): no answer of the control API is that large, so it is not read.
```

- **Redirects:** configure your `HttpClient` with `followRedirects(HttpClient.Redirect.NEVER)` (the JDK default).
- **Oversized response (> 20 MB):** verify `cosec.control.service-url` and any intermediate proxy — a control host never
  returns bodies that large.

### Startup fails on two problem renderers {#startup-fails-on-two-problem-renderers}

```text
PIP-34: 2 ProblemRenderer beans of the application, [first, second]: a refusal has one body, so CoSec takes one renderer. Declare one.
```

Register a single `ProblemRenderer` bean (or one delegating bean;
[Problem renderer](../architecture/extending.md#problem-renderer)).

### Startup fails on a hidden-method filter behind a gateway {#startup-fails-on-a-hidden-method-filter-behind-a-gateway}

```text
cosec.pipeline.mode=gateway: spring.mvc.hiddenmethod.filter.enabled=true. The gateway decided the method of the request line, but this service would run a POST as the method a form field `_method` names ... (STA-6).
```

Remove `spring.mvc.hiddenmethod.filter.enabled`, `spring.webflux.hiddenmethod.filter.enabled`, and any
`HiddenHttpMethodFilter` bean in `gateway` mode so a form `_method` cannot bypass gateway `http:DELETE` denies.

### Startup fails because the memberships on refresh are not chosen {#startup-fails-because-the-memberships-on-refresh-are-not-chosen}

```text
cosec.authentication.login.refresh.path=/auth/refresh serves the refresh route, and nothing says how a refreshed token gets its memberships. Without a choice it would copy the memberships of the token it replaces: a role removed from a member keeps working until that member signs in again, up to cosec.jwt.session.lifetime=30d as long as they refresh within cosec.jwt.token-validity.refresh=7d. Choose one: declare a MembershipRefresh<RefreshTokenCredentials> bean ... or state that refreshed tokens keep the memberships of the token they replace ... To keep the token's memberships add cosec.jwt.session.memberships-on-refresh=from-token ... It is not set (STA-8, ...).
```

Either declare a `MembershipRefresh<RefreshTokenCredentials>` bean to re-read memberships on each refresh, or explicitly
set `cosec.jwt.session.memberships-on-refresh=from-token` (`It is [<other>]` means an invalid value). A bean typed over
another credentials class is ignored ([How long a removed role lives](../integration/authentication.md#how-long-a-removed-role-lives)).

### Startup fails on an unreadable switch

```text
CoSec cannot read 2 cosec.* switches; a value it cannot read would switch the feature off without a word:
  cosec.enabled=[1]: write true or false
  cosec.pipeline.mode=[]: write enforce or gateway
Set each to one of its values, or remove it to take its default: https://cosec.ahoo.me/operations/configuration
```

A switch (`*.enabled`, `cosec.pipeline.mode`, `cosec.pipeline.caller`, `cosec.api-key.store`) has an invalid value
(`1`, `on`, `yes`, empty string, or padded spaces). Write the exact allowed value or remove the key.

### The log says CoSec is off {#the-log-says-cosec-is-off}

`CoSec is off: cosec.enabled=false. This application authorizes no request and nothing is protected by CoSec.` (`WARN`):
nothing CoSec wires is active (though a gateway still strips client `CoSec-Identity`). Remove `cosec.enabled=false` or
set it to `true` unless disabling CoSec is intentional.

### Startup fails on the gateway's own handlers {#startup-fails-on-the-gateways-own-handlers}

```text
This is a Spring Cloud Gateway host: CoSec decides the requests of gateway routes only. n handler(s) of the application itself are served outside the gateway's routes and would be answered with no CoSec decision (no authentication, no policy, no rate limit): ... (STA-13, ...)
```

Move application controllers/handlers to a service behind the gateway, or—if protected by another layer—list their exact
bean names (no `*` wildcards) in `cosec.gateway.unprotected-handlers` (`COSEC_GATEWAY_UNPROTECTEDHANDLERS`;
[The gateway's own handlers](../integration/web.md#the-gateways-own-handlers)).

### Startup fails on a missing module

```text
A Spring MVC host needs cosec-webmvc (me.ahoo.cosec:cosec-webmvc) on the classpath: add it to the application's dependencies (STA-1).
```

The starter refuses to start if an enabled feature lacks its required module or bean (runs even with
`spring.main.lazy-initialization=true`):

| Message starts with | Fix |
|---|---|
| `A Spring MVC host needs cosec-webmvc` | Add `cosec-webmvc` |
| `A WebFlux host needs cosec-webflux` | Add `cosec-webflux` |
| `A Spring Cloud Gateway host needs cosec-gateway` | Add `cosec-gateway` (checked even with `cosec.enabled=false`) |
| `cosec.api-key.store=redis needs cosec-cocache` | Add `cosec-cocache` ([Modules](../guide/introduction.md#modules)), or use `store=memory` |
| `cosec-cocache needs a CacheRuntime bean` | Add `me.ahoo.cocache:cocache-spring-boot-starter` |
| `cosec-cocache needs a ReactiveStringRedisTemplate bean` | Add `spring-boot-data-redis` and `spring.data.redis.*` |
| `cosec.audit.kafka.delivery=required needs cosec-kafka` | Add `cosec-kafka` + `spring-boot-starter-kafka`, or set `delivery=best-effort` |
| `cosec.audit.kafka.delivery=required, but no Kafka audit listener was created` | Provide a `KafkaOperations` bean and keep `cosec.audit.enabled=true` & `cosec.audit.kafka.enabled=true` |
| `cosec.cosid.generator needs cosec-cosid` | Add `cosec-cosid` + `cosid-spring-boot-starter` 5.x, or remove the property |
| `cosec.cosid.generator is set, but CoSec's ids do not come from CosId` | Provide `CosIdRuntime` (and no overriding custom `IdGenerator` bean), or remove the property |
| `cosec.metrics.enabled=true needs cosec-micrometer` | Add `cosec-micrometer`, or unset the property |
| `cosec.control.enabled=true needs cosec-control` (or `cosec-cocache`) | Add the named artifact, or unset the property |
| `cosec.control.enabled=true, but cosec.pipeline.mode=gateway` | Run the control plane in `enforce` mode, or unset `cosec.control.enabled` |
| `Social sign-in, whose states are kept in Redis ..., needs cosec-cocache` | Add `cosec-cocache`, declare a `SocialStateStore` bean, or set `cosec.authentication.login.social.enabled=false` |
| `CoSec is on (cosec.enabled), but this web host registers none of its gates (PipelineServletFilter, PipelineWebFilter, PipelineGatewayFilter)...` | Keep `CoSecPipelineWebAutoConfiguration`, register CoSec's filter bean/registration, or set `cosec.enabled=false` |

### Startup fails on the refresh route's authentication {#startup-fails-on-the-refresh-routes-authentication}

```text
cosec.authentication.login.refresh.path is set, but the RefreshTokenAuthentication bean refreshes <your credentials class>, not the pair the served route presents ... (IDN-25).
```

Either serve refresh from your own route and unset `cosec.authentication.login.refresh.path`, or declare
`RefreshTokenAuthentication` over `RefreshTokenCredentials` ([Refreshing tokens](../integration/authentication.md#refreshing-tokens)).

### Startup fails on an exposed actuator endpoint

```text
Actuator endpoints [gateway] are exposed over HTTP on the gateway's application port, where CoSec does not authorize them: anyone who reaches the gateway reaches them, and [gateway] writes its routes. ... (STA-2, https://cosec.ahoo.me/operations/troubleshooting#startup-fails-on-an-exposed-actuator-endpoint).
cosec.gateway.unprotected-endpoints lists [gateway], which it never accepts: that endpoint writes the gateway's routes. ...
```

CoSec authorizes only gateway routes, not actuator endpoints on the application port. Either move actuator to
`management.server.port=8081`, restrict `management.endpoints.web.exposure.include=health`, or list externally
protected read-only endpoints in [`cosec.gateway.unprotected-endpoints`](./configuration.md#gateway) (`gateway` is
never accepted there; [Actuator on a gateway](../integration/web.md#actuator-on-a-gateway)).

### Startup fails on the client address

```text
server.request.header.forwarded.strategy=framework: Spring's ForwardedHeaderFilter and ForwardedHeaderTransformer make the leftmost X-Forwarded-For entry, which the client writes, the remote address ... (https://cosec.ahoo.me/operations/troubleshooting#startup-fails-on-the-client-address).
cosec.authorization.remote-ip.max-trusted-index is set, but Tomcat's RemoteIpValve resolves the client address on this host ...
cosec.authorization.remote-ip.max-trusted-index=0 reads the connection's peer, but with the web-server forwarded-header strategy ... the peer cannot be read. ...
The web-server forwarded-header strategy is on (configured or inferred from the cloud platform), but CoSec cannot tell how this host's server resolves the client address ...
```

CoSec requires a single, unambiguous client-IP source (note: Spring Boot auto-enables `web-server` on Kubernetes/cloud
platforms; full matrix in [Client IP behind proxies](../integration/web.md#client-ip-behind-proxies)):

- `framework` (or a rewriting `ForwardedHeaderFilter`/`ForwardedHeaderTransformer`; `removeOnly` is allowed): switch to
  `web-server` with server proxy config, or `none` with `cosec.authorization.remote-ip.max-trusted-index`.
- Tomcat + `web-server`: unset `max-trusted-index` and configure `server.tomcat.remoteip.*`, or set strategy to `none`.
- Netty/Jetty + `web-server` + `max-trusted-index=0`: set index to your proxy count, or set strategy to `none` if
  clients connect directly.
- Unknown container (e.g. external WAR): set strategy to `none` and configure `max-trusted-index`.

If `max-trusted-index` is left at default `1`, set it to `0` on hosts reached directly by clients so they cannot spoof
`X-Forwarded-For`.

### Startup fails on the eviction check

```text
Redis may evict CoSec's policy snapshot: maxmemory-policy is {<node>=<policy>}, not noeviction, so a global DENY could silently vanish (cosec.authorization.snapshot.eviction-check).
Cannot tell whether Redis may evict CoSec's policy snapshot (Redis refused INFO (...): grant the Redis user +info), so a global DENY could silently vanish (cosec.authorization.snapshot.eviction-check).
Cannot tell whether Redis may evict CoSec's policy snapshot (Redis did not answer INFO memory in 5 attempts (last: ...): a timeout or a connection failure, not a missing permission; ...), so a global DENY could silently vanish (cosec.authorization.snapshot.eviction-check).
```

- **Non-`noeviction` policy:** set `maxmemory-policy noeviction` on every Redis node.
- **`Redis refused INFO`:** grant `+info`, or set [`cosec.authorization.snapshot.eviction-check=warn`](./configuration.md#snapshot)
  after confirming `noeviction` yourself (`warn` starts with a `!!!` `WARN` line).
- **`Redis did not answer INFO memory in 5 attempts` / `INFO memory failed (...)`:** transient network/CPU startup
  issue, not an ACL error — verify Redis connectivity and startup CPU headroom.

CoCache 8 runs an independent check on its authoritative `Store`s (not affected by `eviction-check=warn`):

```text
Cannot read maxmemory-policy (INFO memory) to check that the authoritative caches [...] keep their only copy in Redis: Redis refused INFO (...). Grant the Redis user +info, or assume the policy of your deployment. Set it with cocache.redis.assume-maxmemory-policy.
Authoritative caches [...] keep their only copy in Redis, but maxmemory-policy {...} can evict them when memory is full. Use noeviction, or a volatile-* policy when they have no ttl.
```

Grant `+info` or set `cocache.redis.assume-maxmemory-policy: noeviction` (an `allkeys-*` policy is never accepted;
[Redis requirements](./storage.md#redis-requirements)).

### Startup fails on a locked cache setting

- `Cache[PolicySnapshotCache] - ... locked by cosec ...`: a `cocache.caches.*` property or `CacheSpecCustomizer` tried
  to change a CoSec-locked field (`ttl`, `unknown-read`, `absent-ttl`, `key-prefix`). Remove it or exclude CoSec caches
  in `supports(cacheName)` ([Precedence](./configuration.md#precedence)).
- `cocache.caches sets unknown keys [...]` / `cocache.caches configures undeclared caches [...]`: fix the misspelled
  cache or property name.
- `CoSec reads PolicySnapshotCache read-only in this process, which does not run the control plane: a cocache.* property or customizer cannot make it read-write (SNP-18).`:
  remove any `read-only` override on `PolicySnapshotCache` or `CandidateCache` — the classpath and
  `cosec.control.enabled` determine read-only vs. read-write ([Who may write which keys](./storage.md#who-may-write-which-keys)).

### Startup fails on a Redis permission {#startup-fails-on-a-redis-permission}

CoCache validates Redis ACLs on startup ([Who may write which keys](./storage.md#who-may-write-which-keys)):

| Message contains | Add to Redis ACL user |
|---|---|
| `Read-only store of Keyspace(...): Redis denied the command [evalsha_ro]: allow [+evalsha_ro]` | `+evalsha_ro +eval_ro` (for restricted command ACL users) |
| `allow the key pattern [%R~<s>:snapshot:*]` (or `<s>:candidate:*`) | read permission on snapshot/candidate keys |
| `allow the channel pattern [&<s>:inv:*]` | invalidation channels: `&<s>:*` |

If `Redis denied publishing to the invalidation channel[cosec:inv:snapshot]...` appears on a data-plane instance, the
image includes `cosec-control` with a read-only Redis user: either set `cosec.control.enabled=false`
(`COSEC_CONTROL_ENABLED=false`) / remove `cosec-control`, or give a control host a user with write access to `<s>:*`.
`cosec.control.enabled must be true or false, not [...]`: write literal `true` or `false`.

### Startup fails on overlapping cache keys

```text
Cache[PolicySnapshotCache] - its storage keys (cosec:snapshot:…) overlap those of Cache[<other>] (cosec:…): one prefix starts the other, ...
```

An application CoCache cache shares or nests under CoSec's [`cosec.key-prefix`](./configuration.md#key-prefix). Move the
application cache to a distinct prefix/namespace (changing `cosec.key-prefix` requires moving all CoSec instances, the
control plane, and `cosec-migrate` together).

### Startup fails on a channel permission

```text
Redis denied publishing to the invalidation channel[<channel>] of <cache>: allow the channel pattern [<pattern>] in the ACL of this connection's user (atomic broadcast also needs the key pattern [~<prefix>*]). Without it every write would fail at its broadcast after changing L1. Redis replied: <Redis's error>
```

Allow invalidation channels under your `cosec.key-prefix` (default: `&cosec:inv:*`, `&cosec:token:inv:*`,
`&cosec:token:subject:inv:*`, `&cosec:control:inv:*`, `&cosec:shadow:inv:*`, or simply `&cosec:*`) plus CoCache's
`pubsub` probe ([Redis requirements](./storage.md#redis-requirements)).

### Startup fails because Redis is read from replicas {#startup-fails-because-redis-is-read-from-replicas}

```text
CoSec's Redis template [stringRedisTemplate] reads from replicas (ReadFromReplicaPreferred): a replica lags the primary, and CoSec reads Redis as its store of record. ...
```

Remove `spring.data.redis.lettuce.read-from` (or set it to `upstream`) and remove replica `ReadFrom` customizers on the
primary `StringRedisTemplate` / `ReactiveStringRedisTemplate` connection factory. Use a separate non-`@Primary` template
for replica reads of non-CoSec data ([Redis requirements](./storage.md#redis-requirements)).

### Startup fails on macOS with extended TCP keepalive options {#startup-fails-on-macos-with-extended-tcp-keepalive-options}

```text
Extended TCP keepalive options could not be applied. Native transports (io_uring or epoll) or a compatible NIO transport are required.
```

macOS only: Lettuce's kqueue transport does not support extended TCP keepalive options (Linux epoll/io_uring is
unaffected). Force NIO with `-Dio.lettuce.core.kqueue=false` (e.g. `JAVA_TOOL_OPTIONS=-Dio.lettuce.core.kqueue=false`).
Do not disable keepalive options.

### Startup fails on the revalidation interval

```text
cosec.authorization.snapshot.revalidate-interval (PT0S) must be positive: the periodic revalidation cannot be turned off.
```

Periodic revalidation cannot be disabled: keep it between `1s` and `5m`, and below `fail-closed.max-lag` when
`fail-closed.tenants` is configured ([Snapshot configuration](./configuration.md#snapshot)).

### Startup fails on the key prefix {#startup-fails-on-the-key-prefix}

```text
cosec.key-prefix [cosec:prod] holds ':': a key prefix is letters, digits, '_', '.' and '-' (cosec), or such a string wrapped whole in braces, a Redis Cluster hash tag ({cosec}), so that no deployment's prefix nests inside another's (SNP-9). ...
```

Use only `[A-Za-z0-9_.-]` (optionally wrapped as a single `{...}` Redis Cluster hash tag). Remove any trailing `:`
(`cosec:` -> `cosec`), or migrate keys if an internal `:` was used.

### Startup fails on a removed key prefix

```text
CoSec does not read 1 cosec.* property, which would do nothing:
  cosec.authorization.snapshot.key-prefix
Remove or rename them: https://cosec.ahoo.me/operations/upgrading#removed-and-renamed-properties
```

`cosec.authorization.snapshot.key-prefix`, `cosec.authorization.cache.key-prefix`, and `cosec.api-key.key-prefix` were
unified into [`cosec.key-prefix`](./configuration.md#key-prefix). Before removing the old properties, `COPY` or `RENAME`
any revocations and API keys stored under separate prefixes into the unified `cosec.key-prefix` keyspace so active
revocations are never orphaned.

### Startup fails without a token store

```text
CoSec's tokens are on, but TokenStore, RevocationReader, TokenFamilyStore are missing. Verifying and refreshing tokens needs three stores: a TokenStore records revoked tokens, a RevocationReader reads them for every token verified, a TokenFamilyStore keeps the refresh token families. Add cosec-cocache, which brings all three, or a bean of each missing one, or set cosec.jwt.enabled=false. RevocationReader.NONE accepts revoked tokens until they expire: use it only where no one revokes a token, on this service or on the one that issued it.
```

Add `cosec-cocache`, provide custom `TokenStore`/`RevocationReader`/`TokenFamilyStore` beans, or set
`cosec.jwt.enabled=false`. A service declaring only a custom `TokenVerifier` bean needs only a `RevocationReader`
(`A TokenVerifier bean turns token authentication on, and every token it verifies is checked against revoked tokens, but
no RevocationReader is available.`). Using `RevocationReader.NONE` logs a startup `WARN`
(`Tokens are verified against RevocationReader.NONE: ...`) and is appropriate only where tokens are never revoked
([Resource server scenario](../scenarios/resource-server.md)).

### Startup fails with a JWT secret error

- `Property [cosec.jwt.secret] must not be blank when JWT is enabled.`: set a random secret or `cosec.jwt.enabled=false`.
- `Property [cosec.jwt.secret] has <n> bytes, and HMAC256 needs at least 32 (RFC 7518 §3.2).`: provide at least 32 UTF-8
  bytes for `hmac256`, 48 for `hmac384`, or 64 for `hmac512` across issuer and verifiers.

### Startup fails on the route map

- `classpath:cosec-routes.json exists but cosec.authorization.routes.location is not set...`: set
  [`cosec.authorization.routes.location`](./configuration.md#authorization) explicitly to the path, or empty to run
  without a route map.
- `The route map [<location>] (cosec.authorization.routes.location) does not exist...`: create the file (e.g. from
  `cosecServiceGenerator/routes`), fix the path, or set it empty.
- Parse errors or `<location> $.routes: has no routes`: fix the JSON. Startup logs either `Route map [<location>]:
  service [<service>], <n> routes.` or `No route map: requests are authorized as http:<METHOD> on http:path:<path>.`

### Startup fails on the shadow instance id

`An instance id has only letters, digits, '.', '_' and '-': [<id>].`: fix
[`cosec.authorization.shadow.instance-id`](./configuration.md#shadow-windows) or leave it unset for a generated id.

### Startup fails on API keys

- `API keys are enabled, but no ApiKeyReader is available for the store <class>...`: add `cosec-cocache` + Spring Data
  Redis, or register an `ApiKeyReader`.
- `cosec.api-key.enabled=true needs a MembershipProvider bean: an API key's memberships are its principal's ... (IDN-6).`:
  add `cosec-cocache` + a `MembershipLoader` bean, or declare a `MembershipProvider` (enforced only in `enforce` mode;
  the stock `cosec-gateway-server` image ships none, so build a derived image with a `MembershipProvider`).
- Missing hash/principal/tenant or duplicate ids (`API key [<id>] needs ...`, `Duplicate API key ids: [...]`) or
  missing/both `roles` and `uncapped: true`: fix [`cosec.api-key.keys`](./configuration.md#api-keys).
- `cosec.api-key.enabled=[<value>] is neither true nor false.`: write `true` or `false`.
- Binding error on `.policies` or `.attributes`: remove them; narrow keys with `roles`
  ([Upgrading](./upgrading.md#api-keys-narrow-and-memberships-decide)).

### A gateway restarts once right after it is deployed {#a-gateway-restarts-once-right-after-it-is-deployed}

A single pod restart after `kubectl apply -k` whose `--previous` log ends in
`RedisConnectionException: Unable to connect to redis/<unresolved>:6379` is normal when the gateway starts before Redis
is ready: startup fails closed until Redis answers. Persistent restarts mean Redis is unreachable (check
`cosec-gateway-redis` ConfigMap, credentials, or `NetworkPolicy`). To avoid the initial restart, add an init container
waiting for Redis.

### Other startup failures

| Message | Fix |
|---|---|
| `STA-5: <n> CorsConfigurationSource beans of the application: the CORS filter before CoSec takes one.` | Keep one `CorsConfigurationSource` or declare your own `CorsFilter` bean ([CORS](../integration/web.md#cors)). |
| `cosec.audit.kafka.delivery=[<value>] is neither required nor best-effort.` | Use `required` or `best-effort` ([Audit](./configuration.md#audit)). |
| `Decision listener <name> is registered twice.` | Give each `DecisionListener` a unique `name`. |
| `CoSec's <CacheName> is the store of record: a Store.` | Do not override CoSec's cache specs. |
| `revalidateInterval ...` and other snapshot option checks | Fix [`cosec.authorization.snapshot.*`](./configuration.md#snapshot). |
| `Invalid change options.`, `Invalid shadow window options.` | Fix [`cosec.control.*`](./configuration.md#control-plane) (`break-glass.max-duration ≤ 24h`, `shadow.max-duration ≥ shadow.min-duration`). |
| `cosec.control.audit.kafka.delivery=required, but no Kafka change listener was created: ...` | Add `cosec-kafka`, `KafkaOperations`, and `cosec.control.audit.kafka.enabled=true`, or use `best-effort`. |
| `The control plane checks its approvers' revocations, but no revocation reader is available: ...` | Enable CoSec JWT + `cosec-cocache`, or provide a `RevocationReader` (`RevocationReader.NONE` only if approver credentials are never revoked). |
| `A token revocation is kept for <d>: ... shorter than cosec.control.approval.expire-after (<d>): ...` | Increase token validity or lower `cosec.control.approval.expire-after` so revocations outlive approvals. |
| `cosec.authentication.login.refresh.path is set on a Spring Cloud Gateway host. ...` | Unset it on the gateway; configure it on the downstream auth service. |
| `... is set, but this application serves no HTTP ...` / `... login or JWT is off ...` / `... not one plain absolute path ...` / `... name one path ...` | Unset the [login route path](./configuration.md#authentication) or satisfy the missing requirement. |

## A control call is 503 with Retry-After {#a-control-call-is-503-with-retry-after}

`503` with `Retry-After: 1`, `cosec.control.work.refused` increments, and host logs (`INFO`)
`... is 503: [<tenant>]'s work of <n> bytes is refused`. Unlike store outages (no `Retry-After`, logs `the store did not
answer` at `WARN`), this means the control host's per-host work memory budget (1/8 of heap) was saturated by concurrent
large documents for half the pipeline timeout. Retry the call; if frequent, increase control-host heap or stagger large
`POST /changes` / `:apply` requests (a single busy tenant is capped at half the budget while others wait).

## Control-plane errors

Control API requests pass through the host's pipeline first (`401`/`403`/`429`/`503`), then the control plane
authorizes the action in [`cosec.control.app-id`](./configuration.md#control-plane). `400`, `409`, `410`, `412`, `422`,
and `428` include `detail`; `401`, `403`, `404`, `500`, and `503` omit `detail` and log the reason at `INFO` under
`me.ahoo.cosec.control.api`:
`Control API <method> <path> by <tenant>/<principal> is <status> (request <requestId>): <reason>`.

| Status / symptom | Cause | Fix |
|---|---|---|
| `401` | Anonymous or unauthenticated caller (body not read). | Send a credential permitted to reach `cosec.control.http.base-path`. |
| `403` | Missing control-plane role/policy, or hard rule (author self-approving, non-author rebasing, or non-author abandoning an active break-glass revoke). | Bind the required control policy (`cosec:platform-admin`, `cosec:tenant-admin`, etc.; [Testing changes](../policies/testing.md)). |
| `400` | Invalid JSON/fields/types; body > 10 MB (document routes) or > 64 KB (non-document routes on both WebFlux and WebMvc); invalid `simulate`/`explain` tenant or repeated policy-read headers; invalid `http` path or oversized id; or unpaired UTF-16 surrogate (`The request holds a string with an unpaired UTF-16 surrogate, which no id may hold (IDN-10).`). | Fix the request per `detail` (or `INFO` log `Control API <method> <path> (request <requestId>) is 400: <reason>`). |
| `404` | Unknown route/document/change, trailing `/` or `//`, or not visible to the operator. | Use the exact route path. |
| `409` | Base moved (`[<doc>] is at revision <n>, not <m>`), wrong state, staging slot busy ([Taking a busy slot](../policies/testing.md#taking-a-busy-slot)), shadow window open/blocked, `:apply` `REPLACE` stale base, or break-glass revoke did not take effect (`binding [<id>] still grants: change <id> is <state>`). | Rebase, refresh head revision, wait/acknowledge shadow window, or retry revoke. |
| `422` (lockout) | `publishing change <id>: after this change <principal>@<tenant> could not reach the control plane: …` | Adjust the change, or pass `"lockout": true` for an intentional handover ([Publishing and rolling back](../policies/testing.md#publishing-and-rolling-back)). |
| All control calls return `401`/`403` after platform publish | Platform document locked out all operators. | Run `cosec-migrate restore --document platform --revision <last-good>` then `--confirm` ([Recovering from a lock-out](./storage.md#recovering-from-a-lock-out)). Do not flush Redis. |
| `503` on one change, or `Could not read the open changes; no revision is reclaimed this pass.` | An undecodable change record (invalid app id or malformed record) blocks reclamation. | Remove `<key-prefix>:control:change:<id>` from Redis. |
| Document missing from `GET /documents` (`The documents list names [tenant:<id>], which is no document key: left out.`) or `503` naming an id with `/` (`Change [<id>] does not read: ...`, `The back-reference set of ... does not read: ...`) | Stored record uses a tenant or app id containing `/` (rejected whole and fail-closed). | Republish under the renamed id without `/` and remove the invalid keys from Redis. |
| `503` / startup `ERROR` `The control store was written before 8.0.0-beta.5`, `The back-reference set of [<doc>] policy [<id>] is of the format before 8.0.0-beta.5 (...)`, `The open-change sets are not kept (a list of the format before 8.0.0-beta.5 is there)...`, or `cosecControlStoreFormat` `DOWN` | Control store still contains legacy single-value back-references or legacy open-change/document lists. | Stop any older control instances and run `cosec-migrate repair-references` (fix or remove any `FAILED change [<id>] does not read` entries if reported, then re-run). |
| `The back-reference set is malformed` | Malformed back-reference set at `<p>:control:refs:<doc>:<policyId>`. | Stop control plane, delete the malformed set key, run `cosec-migrate repair-references`, and restart. |
| `A document holds binding [<id>] in app [<app>], which no document key can name` | Document head contains a binding targeting an invalid app id. | Remove that binding from the document before publishing or repairing references. |
| `422` `REFERENCES`: `[<id>] is referred to by [<doc>]` (stale) | Previous publish of `<doc>` indexed a reference then lost its head write. | Run [`cosec-migrate repair-references`](./upgrading.md#repair-the-back-reference-index) (publish `<doc>` first if its head is behind the indexed revision). |
| `422` `REFERENCES`: `[<id>] changes between a policy and a boundary...` / `is a boundary of the platform, and a boundary is not bound` | Policy/boundary kind changed while referenced, or a binding targeted a boundary. | Remove references first, or reference boundaries via tenant `boundary` instead of bindings. |
| `422` `V2`: `[<id>]: an entry's id has no [/]` | Policy, binding, role, or rate-limit id contains `/` (allowed only in `perm:<app>/<id>`). | Rename the entry. |
| `410` | Requested revision was reclaimed. | Read an existing revision or the current head. |
| `428` | Shadow window counts require acknowledgement. | Retry publish with the window's `ack`. |
| `503` | Authorization indeterminate, Redis unreachable, approver revocations unreadable (`the revocations of the approver could not be read`), or `REQUIRED` change listener failed/missing (`break-glass needs a REQUIRED change listener, and none is configured`). | Restore Redis or the change listener ([Control-plane change log](./observability.md#control-plane-change-log)). |
| `500` | Undecodable stored document/record (`Control API <method> <path> (request <requestId>): a stored value does not decode.`, e.g. written by a newer release during upgrade) or defect (`... failed (request <requestId>).`). | Finish rolling upgrade so all control hosts match the newest writer, or inspect stack trace. |

Failed validation checks leave the change in `DRAFT` with `findings` (`422` or `412`), not an HTTP error:

- **Policy id collision (`V2`):** `[<id>] is a policy id [tenant:...] already use` (platform change), `[<id>] is a platform policy's id, and this policy is not an exact copy of it` (tenant change), or `[<id>] is copied by [tenant:...]: change it only after their copies are removed` (platform change). Rename the policy or remove tenant copies first ([Partition plan](./upgrading.md#partition-plan)).
- **`REVIEW_NEEDED` after publish:** another checked document moved before the write (or comparison timed out: `DETECTION_TIMED_OUT`); review the published change ([What a publish compares](./storage.md#what-a-publish-compares)).
- **`[<doc>] revision <n> is published; its index or the references it dropped could not be updated` (`WARN`):** the head write succeeded; `history` rebuilds the index automatically. If settling the change failed, publishing it again completes post-write steps and returns `PUBLISHED`.
- **Removal-only platform/app change waits in `AWAITING_APPROVAL`:** removing a `DENY` (including via role removal) emits `NOT_ANALYZED` (`it removes a DENY: only the trust root does it alone`); get approval from another platform principal with `cosec:approve` ([Approval](../policies/testing.md#approval)).
- **Approval invalidated at publish or `:approve` returns `403`:** `APPROVAL` findings (`the token the approver approved with is revoked`, `the approver's tokens are revoked`, `the approver no longer holds cosec:approve on the document`, `only a platform principal approves a boundary change`, `under four-eyes, only a platform principal approves a platform principal's change`, `the approval does not say its approver was a person: approve the change again`, or `the approval does not say what credential its approver approved with`) require a new approval. `403` logging `a workload's credential (an API key, a service) cannot approve` or `an approval names the approver's credential, and this one names none`: approve with a person's token that carries a credential id. If a person's token is treated as a workload (missing `cosec.kind: person` or issued with `Kind.WORKLOAD`), have them sign in again with a person session and check any custom login code.
- **Service change waits for human approval despite platform-admin identity:** calls through `ControlService` or the service port are never the trust root (`NOT_ANALYZED` on app catalog, `CROSS_TENANT` on tenant grants). Approve via operator routes, or grant the service `cosec:manage-roles` for tenant-scoped roles ([The role class](../policies/testing.md#the-role-class)).
- **Publish `FAILED` on slot contention:** `another change took the staging slot before the head write`, `the document moved before the head write`, `revision <n> was published over the same base first, by <id>`, or `conflicted by <id>, which did not take the slot` — rebase and retry.
- **Break-glass revoke failures (`DELETE /break-glass/{bindingId}`):**
  - `503`: `REQUIRED` change listener failed; revoke stays `READY` in the slot — retry once the listener recovers (and revoke the principal's tokens meanwhile). Only the revoke's author may abandon it (`403` otherwise, `503` without `REQUIRED` listener).
  - `409` `binding [<id>] still grants: change <id> is <state>`: retry on `CONFLICTED`, inspect `findings` on `DRAFT`.
  - `409` `binding [<id>] is not a break-glass binding`: remove it with a normal change.
  - `409` `[platform] is at revision <n>, not <m>`: check `GET /documents/platform` and retry if still present.
  - `404`: binding does not exist (on retry after a timeout, check platform revision history — it was likely already removed; host logs `the platform document has no binding [<id>]` at `INFO`).
- **`409` `conflict: OPEN_LIMIT`:** document reached `cosec.control.revisions.max-count` open changes (default 50; `heldBy` names the oldest). Abandon (`POST /changes/{id}:abandon`), publish, or wait for `cosec.control.changes.expire-after`.
- **`404` on ended change `GET /changes/{id}`:** reclaimed past `max-count` and `min-age`; inspect `provenance` on `GET /documents/{key}/revisions/{revision}` or change audit logs.
- **`TOO_LARGE` escalation on tenant change:** grant analysis hit its 4M-comparison limit (or 80,000 granted fragments for `change of tenant:<t>`). Split the change into smaller changes.
- **Every cross-app tenant grant waits with `UNREADABLE`:** `WARN` `The app list is missing or incomplete: run cosec-migrate repair-references; ...` (also `The app list misses...` / `has an entry that names no app document`). Run [`cosec-migrate repair-references`](./upgrading.md#repair-the-back-reference-index) once all instances are upgraded.

## Snapshot log lines are missing

Instance logs `Snapshot housekeeping since its last summary: refused <n> tasks, full or stopped …` (`WARN`) and
`cosec.snapshot.housekeeping.refused` rises: the single housekeeping thread's 4,096-task queue filled up because a
synchronous log appender was slower than log generation (usually during mass load failures). Switch to an asynchronous
appender (`AsyncAppender` in Logback, async loggers in Log4j 2). Request latency and decisions are unaffected; dropped
evictions retry on the next load. `meter failures` in the same summary reports exceptions thrown by the `MeterRegistry`.

## A log line names an id with `\u` escapes {#a-log-line-names-an-id-with-u-escapes}

CoSec escapes control characters and unpaired UTF-16 surrogates in ids as `\uXXXX` (e.g. `Tenant id [beta\uD800] ...`)
so logs cannot be forged and surrogates cannot collide with `?` ids. Such ids are rejected at entry
([`token-invalid`](#token-invalid), [`unavailable`](#unavailable), [Control-plane errors](#control-plane-errors));
trace and fix the upstream issuer, user store, membership provider, or script sending them. Rate-limit keys containing
unpaired surrogates are isolated in escaped buckets (`e:<value>`).

## Audit events are missing

1. Confirm `cosec.audit.enabled=true` (default).
2. `PERMIT` events log at `DEBUG`: raise `me.ahoo.cosec.audit` to `DEBUG` to see permits.
3. Check for queue drops (`Dropping decision events: the queue of listener [<name>] is full; <n> dropped since the last report.`,
   `cosec.listener.dropped`) or listener errors (`Decision listener [<name>] failed.`).
4. Kafka: check `Failed to publish audit event to Kafka topic [<topic>]: <n> failed since the last report.`,
   `The Kafka audit queue of [<topic>] is full.` (`is closed.` during shutdown), and `cosec.audit.kafka.failures`
   ([Audit log and Kafka](./observability.md#audit-log-and-kafka)).
5. Shutdown drain: queued events drain for up to one-sixth of `spring.lifecycle.timeout-per-shutdown-phase` (default
   5 s), after which remaining events are dropped (`Decision listeners did not deliver every queued event within <timeout>; <n> were dropped, and no listener call starts any more.`).

**Next:** move an existing deployment to a newer version, in [Upgrading](./upgrading.md).
