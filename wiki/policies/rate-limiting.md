---
title: "Rate Limiting"
description: "Limit how often permitted requests may run, per caller, path or any other key, with rules in the policy documents."
---

# Rate Limiting

For policy authors and operators protecting APIs from overuse. Rate limit rules live in policy documents and run only
after a request is permitted; this guide covers writing rules, choosing a counter backend, and what clients see when a
limit is hit.

A policy decides whether a request is allowed; a rate limit rule decides how often permitted requests may pass. Rules
are *obligations* of a Permit: denied or indeterminate requests spend nothing, so they never consume legitimate
callers' quotas. [Programmatic checks](../integration/checks.md), `simulate`, `explain`, and shadow evaluations spend
nothing either.

```mermaid
flowchart LR
    A[Request] --> B[Decision]
    B -->|Deny| D[401 / 403]
    B -->|Indeterminate| U[503]
    B -->|Permit| C{Matching<br>rate limit rules}
    C -->|none| E[Allowed]
    C -->|permits left| E
    C -->|a rule exhausted| F[429]
    C -->|strict rule cannot count| U
```

## Rules

Every document can hold rules in `rateLimits` ([fields](./language.md#rate-limit-rules)):

```json
{
  "schema": 2,
  "revision": 7,
  "publishedAt": "2026-11-01T08:00:00Z",
  "policies": [],
  "bindings": [],
  "rateLimits": [
    {
      "id": "login-per-ip",
      "action": "http:POST",
      "resource": "http:path:/auth/login",
      "key": "environment.ip",
      "permitsPerSecond": 0.1,
      "windowSeconds": 60,
      "strictFailure": true
    },
    {
      "id": "export-free-tier",
      "action": "http:GET",
      "resource": "http:path:/export/**",
      "condition": { "in": ["free", "scope.roles"] },
      "key": "subject.id",
      "permitsPerSecond": 0.2,
      "windowSeconds": 60
    }
  ]
}
```

A rule matches a permitted request the way a DENY statement does: one of its action patterns, one of its resource
patterns, and its condition. A window allows `permitsPerSecond × windowSeconds` requests, and at least one. A route in a
service's [route map](../integration/web.md#route-maps) is not an `http` request, so an `http:` rule does not limit it:
write a rule for the route's action too
([Authorizing business actions](../scenarios/route-maps.md#a-request-has-one-action)).

Matching rules run in fixed order — **platform**, then **app** (when the request read that app document: the request has
an app, and either the principal holds a role in the request's space or the tenant document binds one of the app's
permission policies to `Anyone` or a principal; see [Role permissions](./role-permissions.md#app-documents)), then
**tenant** — and in document order within each document:

- Each matching rule spends one permit. The first exhausted rule answers `429`; later rules spend nothing, while earlier
  rules keep what they spent.
- Platform rules run first and bound a request before any app or tenant rule spends a permit.
- Rules are additive: an app or tenant rule never replaces or relaxes a platform rule, even with the same `id`. A
  request passes only while every matching rule has permits left.

Each matching rule makes one sequential call to the limiter (one round trip each with Redis). A document holds at most
**64** rules; more fails compilation (and the control plane answers `422` with a `COMPILE` finding). Keep the number
of rules matching one request small; one rule with a `key` replaces many per-target rules.

## Keys

`key` names the `String` or `Ip` attribute from the [attribute catalog](./language.md#attributes) whose value selects
the bucket (for example `environment.ip`, `subject.id`, `scope.tenant`, `subject.attributes.plan`, or
`resource.var.orderId`). A `resource.var.<name>` key must be captured by every resource pattern of the rule; when
several patterns match, the value comes from the first matching pattern in written order whose captures satisfy the
rule's condition ([path variables](./language.md#path-variables)).

| `key` | Buckets |
|---|---|
| absent | One shared bucket (`global`) for every request the rule matches. |
| present | One bucket per value. Requests where the value is absent share one bucket of their own. |

Bucket names are normalized before reaching any limiter:

- **Well-formed text** up to 256 UTF-16 code units: `k:<value>` (written as UTF-8).
- **Unpaired UTF-16 surrogates** (such as a JSON escape `"\uD800"` in a token attribute): `e:<value>` with each `\`
  doubled and each unpaired surrogate written as `\uXXXX`, so it never collides with a value containing `?`.
- **Longer than 256 code units** after the prefix: `h:<sha256>` (66 characters total, SHA-256 hex of the `k:` or `e:`
  form). A client that controls the key value (for example a header) controls how many buckets it creates, never how
  long each bucket name is. Custom `RateLimiter` implementations always receive well-formed text of at most 258
  characters.

Rules of different documents never share buckets: a rule's counter id is `platform/<id>`, `app:<appId>/<id>`, or
`tenant:<tenantId>/<id>`
([`CompiledRateLimit.counterId`](https://github.com/Ahoo-Wang/CoSec/blob/main/core/engine/src/main/kotlin/me/ahoo/cosec/engine/CompiledRateLimit.kt)).
Because a rule `id` cannot contain `:` or `/`, a tenant can never spend or reset platform or app quotas.

Keying on `subject.id` puts all anonymous callers in one shared bucket; limit anonymous callers by `environment.ip` in a
separate rule. The login, refresh, and logout routes are anonymous (refresh carries an expired access token and verifies
its signature and session store), and starter routes have no built-in limiter: protect them with an `environment.ip`
rule as in the [`clients` example](../integration/clients.md#what-your-application-serves).

If a key or condition needs an [external attribute](./language.md#external-attributes-and-onmissing) that cannot be
fetched, `onMissing: "nomatch"` (platform rules only) skips the rule; otherwise `strictFailure` decides as for a
[failing limiter](#failure-behavior).

## Counting and backends

Both built-in limiters use the same sliding window: `previousCount × overlapRatio + currentCount`. A request passes
while the estimate is below `permitsPerSecond × windowSeconds`; refused requests are not counted. A bucket's window
never moves backward: `LocalRateLimiter` reads its clock under the bucket lock (a clock set back still counts in the
current window rather than clearing it), and `ReactiveRedisRateLimiter` uses Redis time.

| Limiter | Used when | Scope |
|---|---|---|
| `ReactiveRedisRateLimiter` | `cosec-cocache` is on the classpath and a `ReactiveStringRedisTemplate` bean exists | Cluster-wide, checked and counted atomically by a non-blocking Lua script. Each bucket is one key, `<cosec.key-prefix>:rate-limiter:<rule>:<bucket>`, storing the current and previous windows and expiring two windows after its last count. Because the script reads Redis time and touches only one key, it works across skewed clocks and on Redis Cluster. |
| `LocalRateLimiter` | otherwise, and in `Pipeline.builder` or testkit `PipelineFixture` unless another limiter is supplied | Per JVM (with N instances, effective quota is N× higher). A bucket is swept once idle for at least one hour and two of its rule's windows. Bounded to 100,000 buckets total, 50,000 per rule, and 25,000 per document ([below](#the-local-limiter-is-bounded)). |

**Counters are client-addressable memory.** By default they live in the same Redis as policy documents, which must run
with `noeviction` ([Storage](../operations/storage.md#redis-requirements)): one key per bucket value, kept for two
windows. A rule keyed on client-chosen input (especially headers) with a long window lets a client fill Redis and block
all writes, including publishes and revocations. That is why `windowSeconds` is capped at one day (`86400`). Key rules
on inputs a client cannot multiply (principal id, trusted-proxy IP) and keep windows short. To isolate counters from
the document Redis altogether, declare a custom `RateLimiter` bean backed by a dedicated Redis
([Extending](../architecture/extending.md#rate-limiters)); the starter then skips creating its own limiter.

### The local limiter is bounded

`LocalRateLimiter` holds at most **100,000** buckets total, **50,000** per rule, and **25,000** per document (platform,
app, or tenant). It never evicts a live bucket to make room, because dropping a count would grant fresh permits. When a
limit is reached, existing buckets keep counting while new buckets cannot be admitted and are handled by the rule's
`strictFailure` ([Failure behavior](#failure-behavior)):

- The log line `Rate limiter unavailable: rule [<id>] ...` includes
  `The local rate limiter holds its maximum of buckets (rule [<id>]: <n> of <max>, its document: <n> of <max>, all: <n> of <max>).`
- `cosec.ratelimit.local.refused` counts refused buckets tagged by document kind
  ([Observability](../operations/observability.md#metrics)).
- Because bucket names are capped at 258 characters ([Keys](#keys)), each bucket retains at most ~1 KB (~25 MB per
  document share, ~100 MB total).

A high-cardinality rule fills only its own rule and document share (one tenant's rules take at most a quarter of the
limiter, so other documents keep admitting buckets; it takes four such documents to fill the whole limiter). Still, a
rule keyed on client-chosen values stops protecting once its share is full, so key local rules on inputs clients cannot
multiply. To customize bounds, register your own `LocalRateLimiter` bean:
`LocalRateLimiter(maximumBuckets = ..., maximumBucketsPerRule = ..., maximumBucketsPerOwner = ...)` (per-rule defaults
to half the total; per-document defaults to a quarter).

Any custom `RateLimiter` bean replaces both built-in limiters ([Extending](../architecture/extending.md#rate-limiters)).
Each limiter call has a timeout of 10 % of `cosec.pipeline.timeout` (`500ms` at the default;
[Configuration](../operations/configuration.md#computed-not-configured)); exceeding it counts as a failure.

## Responses and headers

An exhausted rule returns `429 Too Many Requests` with the `too-many-requests` problem
([Web integration](../integration/web.md)). A permitted request that spent at least one permit carries the headers of
the rule with the fewest permits left; a `429` carries those of the exhausted rule:

| Header | Value |
|---|---|
| `RateLimit-Limit` | Permits per window of that rule, rounded up. |
| `RateLimit-Remaining` | Additional requests the current window would allow right now, rounded up (a fractional permit still admits one). |
| `RateLimit-Reset` | Whole seconds until the current window ends, rounded up, at least `1`. |
| `Retry-After` | Only on `429`: same value as `RateLimit-Reset`. |

A request that matched no rule, or whose rules were all skipped, carries none of these headers.

## Failure behavior

When a limiter fails (Redis unreachable, Lua error, [full local limiter](#the-local-limiter-is-bounded)), times out, is
unconfigured, or an external attribute required for the bucket cannot be fetched, `strictFailure` decides:

| `strictFailure` | Effect |
|---|---|
| `false` (default) | Rule is skipped; subsequent rules still run. Logged at `WARN`. |
| `true` | Request is refused with `503 Service Unavailable` (`unavailable` problem, no `Retry-After`). Logged at `ERROR`. |

If a bucket cannot be read for any reason other than a missing external attribute, the request is refused even when
`strictFailure` is `false`. Failure logs are throttled to at most one every 10 seconds. Skipping lenient rules is one of
the documented exceptions to [fail closed](../guide/security-model.md): enable `strictFailure` on abuse-protection rules
(such as login) and leave it off on load-smoothing rules.

## The control API

The [control API](./testing.md#the-control-plane) runs behind the pipeline, so a platform rule keyed by `scope.tenant`
gives each tenant its own bucket across the compute-heavy routes (`simulate`, `explain`, `analyze`, and `changes` under
`cosec.control.http.base-path` + `/v1`):

```json
{
  "id": "control-per-tenant",
  "action": "http:POST",
  "resource": [
    "http:path:/cosec/control/v1/simulate",
    "http:path:/cosec/control/v1/explain",
    "http:path:/cosec/control/v1/analyze",
    "http:path:/cosec/control/v1/changes",
    "http:path:/cosec/control/v1/changes/*"
  ],
  "key": "scope.tenant",
  "permitsPerSecond": 0.5,
  "windowSeconds": 60
}
```

- Place the rule in the platform document so tenant rules can never relax it.
- Counting happens after pipeline Permit and before control-plane authorization: every principal of the tenant that the
  pipeline lets onto these paths spends the tenant's bucket (and `(platform)` principals spend the platform's). Restrict
  pipeline access to control paths to principals with a control role so other callers cannot starve tenant admins.
- Exhausted buckets return `429` before the control API does any work. The control API serves only these exact paths (a
  trailing `/` is `404`, and the pipeline rejects empty segments `//` with `400`).
- Keep `/break-glass` routes out of this rule (give them a dedicated rule or none) so an exhausted bucket never blocks
  an emergency revoke. Note that `changes/*` still covers `:publish` of an approved break-glass grant, `:publish`
  recovering a stalled revoke, and `:abandon` of a break-glass change — leave headroom in the platform bucket or exclude
  platform principals with `"condition": {"not": {"eq": ["scope.tenant", "(platform)"]}}`.
- You can also include `documents/{key}:apply` and `:rollback`, which propose changes.

Neither CoSec nor `cosec-migrate bootstrap` publishes this rule automatically because appropriate limits depend on
deployment size.

## Publishing rules

Rules are validated and compiled with their document ([Validating policies](./testing.md#validating-policies)): an
invalid or duplicate `id`, more than 64 rules, `permitsPerSecond <= 0`, `windowSeconds` outside `1..86400`, a window
quota (`permitsPerSecond × windowSeconds`) exceeding 2⁶³, a `key` that is not `String` or `Ip`, or a `resource.var.*`
not captured by every resource pattern fails the whole document.

Modify rules through the control plane like any other entry ([Changes](./testing.md#changes)):

- `putRateLimit` (`rateLimit`, optional `ifMatch`) adds a rule or replaces an existing rule in place; `removeRateLimit`
  (`id`, optional `ifMatch`) deletes one.
- `POST /documents/{key}:apply` proposes rule changes from a whole document (`MERGE` puts added/changed rules; `REPLACE`
  also removes omitted ones). Because rule order determines which exhausted rule answers first, a reordered rule is
  removed and re-added; `:rollback` restores the target revision's rules the same way.

Each operation requires `cosec:write` on `doc/<document>/rateLimit/<id>` (for example
`doc/tenant/acme/rateLimit/export-per-user`). Tenant rule changes — tightening or loosening — need no second approver
because they count only in the tenant's buckets and never weaken platform or app rules. Platform and app rule changes
(including removals) require [approval](./testing.md#approval) like any other change to those documents.

Because shadow windows compare authorization decisions and rate limit rules never change decisions, a change touching
only `rateLimits` shows zero differences in shadow mode.

**Next:** catch mistakes before they reach production, in [Testing policies](./testing.md).
