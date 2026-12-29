---
title: "Observability"
description: "See every decision CoSec makes and every change to the documents: decision listeners, audit events, traces, metrics and logs."
---

# Observability

For operators and security teams who need to know what CoSec decided, why, and who changed the rules. This page covers
decision listeners, the audit events, spans and metrics they produce, snapshot health and metrics, the control plane's
change log, and loggers. To inspect every statement a decision checked, use the control plane's `explain` API
([Explaining a decision](../integration/checks.md)).

## Decision listeners

Every request through the pipeline ends in one decision event, regardless of outcome: permit, deny, `429`, `400`, `503`,
defect (`500`), or client cancellation. Decision listeners receive these events; the audit log, Kafka audit, metrics,
tracing and shadow evaluation are all listeners. A listener only observes — it never changes a decision, except that a
failing `REQUIRED` listener turns a permit into `503`.

| Delivery | When the listener runs | What a failure does |
|---|---|---|
| `REQUIRED` | Before the response, together with the other `REQUIRED` listeners, each within 20 % of `cosec.pipeline.timeout` (1 s at the default) and within the remaining pipeline deadline. Sees the outcome decided so far. | A permit becomes `503` `unavailable`; the request does not proceed. Any other outcome keeps its status; the failure is logged at `ERROR` and counted. |
| `BEST_EFFORT` (default) | After the response is decided, off the request path. Each listener has its own queue — its share of 1/64 of the heap at 1 KB per event, or 8 KB when `cosec.pipeline.trace-level` traces ([Computed, not configured](./configuration.md#computed-not-configured); e.g. 8,192 events each for four listeners on a 2 GiB heap, 1,024 traced) — and its own consumer, so a slow listener never drops another's events. Sees the final outcome. | No effect on the request. A full queue drops and counts the event without blocking the request thread; a reporter logs `Dropping decision events: the queue of listener [<name>] is full; <n> dropped since the last report.` at `WARN` at most every 10 s. A listener that throws is logged at `WARN` at most every 10 s and counted. |

### What decided, in every output {#what-decided-in-every-output}

The decision event's `outcome.reason` names what decided, and every output uses the same vocabulary: the span attribute
`cosec.authorize.result` as-is, the metric `result` tag in lower case, and audit's `decision` in upper case. Only
`explicit_deny` means a `DENY` statement refused the request.

| `outcome.reason` / span | Metrics `result` | Audit `decision` | Counts |
|---|---|---|---|
| `PERMIT` | `permit` | `PERMIT` | permitted requests |
| `TOO_MANY_REQUESTS` | `too_many_requests` | `TOO_MANY_REQUESTS` | permits stopped by an exhausted rate limit (`429`) |
| `EXPLICIT_DENY` | `explicit_deny` | `EXPLICIT_DENY` | requests refused by a `DENY` statement |
| `IMPLICIT_DENY` | `implicit_deny` | `IMPLICIT_DENY` | requests nothing allowed |
| `SCOPE_REJECTED` | `scope_rejected` | `SCOPE_REJECTED` | requests whose app or space the principal may not act in (`403` `scope-rejected`) |
| `BOUNDARY` | `boundary` | `BOUNDARY` | permits outside the tenant's platform boundary (`403` `forbidden`) |
| `INVALID_REQUEST` | `invalid_request` | `INVALID_REQUEST` | ambiguous or malformed requests refused before evaluation (`400`) |
| `INDETERMINATE`, `AUTHENTICATOR_UNAVAILABLE`, `DEADLINE_EXCEEDED` | `indeterminate` (`cause` distinguishes them) | `INDETERMINATE` | requests no decision could be made for (`503`) |
| `ERROR` | `error` | `ERROR` | unmodelled defects (`500`) |
| `CANCELLED` | `cancelled` | `INDETERMINATE` (`kind`: `CANCELLED`) | callers that disconnected before completion |

`subject.method` uses the same method names as `CoSec-Identity`: `jwt` for CoSec's own token, `api-key`, `service` for a
service calling the control plane as itself, or the name assigned to another verifier's tokens (`token` by default); an
unauthenticated principal is named by its authenticator.

Listeners registered by the starter:

| Listener (`name`) | Delivery | Active when |
|---|---|---|
| `LoggingAuditListener` (`logging-audit`) | `BEST_EFFORT` | `cosec.audit.enabled` (default `true`) |
| `KafkaAuditListener` (`kafka-audit`) | [`cosec.audit.kafka.delivery`](./configuration.md#audit) (default `BEST_EFFORT`) | `cosec-kafka`, a `KafkaOperations` bean, `cosec.audit.enabled` and `cosec.audit.kafka.enabled` (both default `true`) |
| `MetricsListener` (`metrics`) | `BEST_EFFORT` | `cosec-micrometer`, a `MeterRegistry` bean (including Spring Boot's auto-configured one) and `cosec.metrics.enabled` (default `true`) |
| `TracingListener` (`tracing`) | `BEST_EFFORT` | `cosec-opentelemetry` |
| `ShadowListener` (`shadow`) | `BEST_EFFORT` | `cosec-cocache` and `cosec.authorization.shadow.enabled` (default `true`) |

Custom `DecisionListener` beans join them; names must be unique or startup fails
([Extending](../architecture/extending.md)). An `AuditEventSink` bean is wrapped as a `BEST_EFFORT` listener named after
the bean (`AuditListener.of(sink, beanName)`) in its `@Order` position (always `BEST_EFFORT`, since `publish` cannot
acknowledge writes). A bean implementing both is registered once as a `DecisionListener`.

- **The shadow listener only receives sampled requests.** It samples only requests that read a document in the
  [staged list](./storage.md#redis-keys), at `cosec.authorization.shadow.sample-rate`. When it is the only `BEST_EFFORT`
  listener and no request is sampled, no decision event is constructed. `REQUIRED` and all other listeners receive every
  event.
- **Break-glass requires a `REQUIRED` listener.** A permit via a break-glass binding returns `503` unless at least one
  `REQUIRED` listener is registered and every `REQUIRED` listener records it. None is `REQUIRED` by default, so startup
  logs: `No REQUIRED decision listener is registered: break-glass bindings cannot permit (RFC 0006 §9.4.3).` Set
  `cosec.audit.kafka.delivery=required`, or register a custom `REQUIRED` listener, before using break-glass.
- **Shared event `id` and idempotency.** The `REQUIRED` and `BEST_EFFORT` events for one request carry the same `id`
  (the `BEST_EFFORT` event also includes any `REQUIRED` listener failures), allowing audit stores and metrics to join or
  deduplicate them. Make `REQUIRED` listeners idempotent on `id`: a timed-out write may still have succeeded.
- **`BEST_EFFORT` never fails a request.** The event is built after the outcome exists; if constructing it throws, it is
  counted in `cosec.listener.dropped` for every `BEST_EFFORT` listener and the response is unaffected.
- **Shutdown drain.** Listeners stop accepting new events and drain queued ones for up to one-sixth of
  `spring.lifecycle.timeout-per-shutdown-phase` (5 s at default). After that bound, no new listener calls start
  (in-flight calls are not interrupted), remaining events are dropped and counted in `cosec.listener.dropped`, and a
  `WARN` is logged: `Decision listeners did not deliver every queued event within <timeout>; <n> were dropped, and no listener call starts any more.`
  `KafkaAuditListener` then gets up to the same timeout to flush queued sends and await broker replies before closing
  the producer; at the bound, queued sends are dropped, in-flight sends are interrupted, and a `WARN` is logged:
  `The Kafka audit queue of [<topic>] did not drain within <timeout>: <n> queued records are dropped and <n> sends are unanswered.`
- **Evaluation trace.** `DecisionEvent.evaluationTrace` captures what the engine checked at the depth of
  [`cosec.pipeline.trace-level`](./configuration.md#pipeline): `off` (default, zero cost), `full` (every statement of
  every candidate and why it matched or did not, completing the deciding pass), or `exhaustive` (also evaluates the
  `ALLOW` pass when `DENY` decided). Null at `off` or when the engine was not reached; read only by custom listeners
  (never included in audit events, spans, or metrics).
- **Gateway-mode services** (`cosec.pipeline.mode=gateway`) make no decisions, register no listeners, and emit no
  decision events; the gateway in front records the decision
  ([Services behind the gateway](./deployment.md#services-behind-the-gateway)).

## Audit events

Audit listeners map each `DecisionEvent` to an `AuditEvent`, retaining details omitted from client responses: explicit
vs. implicit deny, credential rejection reason, and `503` cause. `kind`, `authorization.decision`,
`authorization.reasonCode`, and `authorization.source.via` may gain new values in minor releases; consumers should accept
unknown values ([Sets that grow](../architecture/extending.md#sets-that-grow)).

| Field | Contents |
|---|---|
| `eventId`, `timestamp`, `tenantId` | event identity, timestamp, and the principal's tenant |
| `kind` | `DECIDED`, `BAD_REQUEST` (`400`), `AUTHENTICATION_UNAVAILABLE`, `CANCELLED`, or `ERROR` (`500`) |
| `principal` | `id`, `authenticated`, `roles` (roles in the resolved scope) |
| `request` | `id` (`CoSec-Request-Id`), `appId`, `spaceId`, `remoteIp`, `method`, `path` (normalized), `routeId` (gateway route; null on other adapters), `device.id` |
| `authorization.decision`, `authorization.reasonCode` | see mapping table below |
| `authorization.reason` | outcome and, for `503`, a stable wire cause name such as `INDETERMINATE: SourceUnavailable` (shared with shadow samples and control-plane `cause`) |
| `authorization.elapsedNanos` | total pipeline duration from request start to outcome |
| `authorization.source` | what decided: `via`, `document`, `policy` (id), and `statement` (`index`, `name`); see second table below |
| `binding` | human-readable label (do not parse): binding id (derived role bindings: `role:<roleId>@<app>:<permission>`), `attached:<policyId>`, `builtin` (blacklist), or `boundary:<tenantId>` |
| `snapshotVersion` | revisions read: `platform`, plus `app` and `tenant` when read |
| `breakGlass` | whether a break-glass binding permitted the request |
| `trace` | `traceId` and `spanId` of the request span when tracing is active |

| Outcome | `decision` | `reasonCode` |
|---|---|---|
| permit | `PERMIT` | `PERMIT` |
| `429` | `TOO_MANY_REQUESTS` | `TOO_MANY_REQUESTS` |
| `DENY` matched | `EXPLICIT_DENY` | `EXPLICIT_DENY` |
| scope rejected | `SCOPE_REJECTED` | `SCOPE_REJECTED` |
| permit outside tenant boundary | `BOUNDARY` | `BOUNDARY` |
| nothing allowed | `IMPLICIT_DENY` | `IMPLICIT_DENY` |
| any deny with a rejected credential | as above | `TOKEN_EXPIRED`, `TOKEN_REVOKED`, `TOKEN_INVALID` (also for API keys), `DELEGATION_UNSUPPORTED` (token with `act` claim, response `token-invalid`), or `TOKEN_NOT_YET_VALID` (`iat`/`nbf` ahead of clock beyond skew, response `token-invalid`). Principal stays anonymous; `authorization.reason` names the refused credential when known (matching `subject.refused`) |
| `400` | `INVALID_REQUEST` | `INVALID_REQUEST` (`kind`: `BAD_REQUEST`) |
| `503`, strict rate-limit rule unable to count | `INDETERMINATE` | `RATE_LIMITER_UNAVAILABLE` |
| any other `503`, or cancelled request | `INDETERMINATE` | `INDETERMINATE` |
| `500` | `ERROR` | `ERROR` |

`authorization.source.via` and `document`:

| `via` | `document` | Meaning |
|---|---|---|
| `BINDING` | `PLATFORM`, `APP`, or `TENANT` | a binding in that document (including role-derived bindings); `binding` is its id. Break-glass permits come from `cosec:root` with `breakGlass: true` |
| `ATTACHMENT` | `null` | policy attached via the principal's memberships |
| `BUILTIN` | `null` | built-in blacklist |
| `BOUNDARY` | `PLATFORM` | tenant's platform boundary refused a permit; `policy` is the boundary and `statement` is `null` |
| `NONE` | `null` | no statement decided (implicit deny, scope rejected, or indeterminate); `policy` and `statement` are `null` |

### Audit log and Kafka

`LoggingAuditListener` writes one JSON line per event to logger `me.ahoo.cosec.audit`: `PERMIT` at `DEBUG`, denials
(including `INVALID_REQUEST`), `TOO_MANY_REQUESTS` and `INDETERMINATE` at `WARN`, and `ERROR` at `ERROR`. At default
`INFO` level, only denials, `429`s, `503`s and `500`s appear.

`KafkaAuditListener` writes the same JSON to [`cosec.audit.kafka.topic`](./configuration.md#audit) (`cosec-audit`),
keyed by `[tenantId, principalId]` as a JSON array. It runs alongside `LoggingAuditListener`; set
`cosec.audit.enabled=false` and register listeners explicitly if you want only Kafka. Sends run on a dedicated thread
with a send queue bounded to its share of the decision listeners' heap budget
([Computed, not configured](./configuration.md#computed-not-configured)); a full queue fails immediately.

- `best-effort`: failed sends log at most once every 10 s: `Failed to publish audit event to Kafka topic [<topic>]: <n> failed since the last report.` Records lost after queueing (broker refusal or timeout) increment `cosec.audit.kafka.failures`; pre-queue failures (full queue) increment `cosec.listener.failures`.
- `required`: the request awaits broker acknowledgement. A failed, timed-out, or full-queue send
  (`The Kafka audit queue of [<topic>] is full.`) turns a permit into `503`. Configure the producer with `acks=all`.

## Tracing

With `cosec-opentelemetry`, each decision event produces a span named `cosec.authorize` (instrumentation
`me.ahoo.cosec`, kind `INTERNAL`) using `GlobalOpenTelemetry`. The span is created after the decision from the request's
start time and pipeline duration, parented to the span active when the adapter received the request (or as a root span if
none), so tracing never delays or fails requests. Pipeline I/O calls (Redis, membership provider) appear as siblings
under the same parent.

The span inherits the parent's `tracestate` as an opaque W3C header string; CoSec writes it only onto the span's parent
context (never into audit records, Kafka, logs, or metric tags), and custom listeners must not log it. A `tracestate`
rejected by the SDK or exceeding 512 characters is omitted without dropping the span.

| Attribute | Value |
|---|---|
| `cosec.tenant_id`, `user.id`, `cosec.request_id` | principal tenant, principal id, and request id |
| `cosec.app_id`, `cosec.space_id`, `device.id` | resolved scope and device, when non-empty |
| `cosec.authorize.result` | `PERMIT`, `TOO_MANY_REQUESTS`, `EXPLICIT_DENY`, `IMPLICIT_DENY`, `SCOPE_REJECTED`, `BOUNDARY`, `INDETERMINATE`, `AUTHENTICATOR_UNAVAILABLE`, `DEADLINE_EXCEEDED`, `INVALID_REQUEST`, `CANCELLED`, or `ERROR` |
| `cosec.authorize.policy.id`, `cosec.authorize.statement.index`, `cosec.authorize.statement.name` | deciding statement |
| `cosec.binding.id` | binding id, when decided through a binding |
| `cosec.snapshot.version` | revisions read as `<platform>/<app>/<tenant>` (`-` for unread documents) |

A `500` sets the span status to `ERROR`. Audit events and problem bodies carry the request span's `traceId`.

## Startup summary

Once all beans exist, the starter logs one `INFO` summary of the active runtime configuration, for example:

```text
CoSec 8.1.2: mode=enforce, web=servlet-filter, jwt=on (JwtTokenVerifier), token-cache=on (max-bytes=134217728), revocation-reader=the CoCache token store's (CoCacheRevocationReader), login=on, api-keys=off, rate-limiter=ReactiveRedisRateLimiter, listeners=[tracing, logging-audit], route-map=12 routes, status=gateway-1 (release 8.1.2)
```

- `jwt`, `token-cache`, `revocation-reader`: resolved as the authenticator uses them. `revocation-reader` names the
  application bean, the CoCache token store's reader, or `RevocationReader.NONE` (spelled out because revoked tokens are
  accepted until expiry); omitted when `jwt=off`. `token-cache` is `off` when disabled or when a custom `TokenVerifier`
  bean is used ([Verified-token cache](../integration/authentication.md#the-verified-token-cache)).
- A custom `Authenticator` bean replaces the starter's ([Extending](../architecture/extending.md)): the line prints
  `authenticator=<class> (replaces CoSec's: tokens, revocation and API keys are its own)` instead of `jwt`,
  `revocation-reader`, and `api-keys`.
- `rate-limiter=LocalRateLimiter` counts per instance (effective limit scales by replica count).
- `status`: instance id and release reported to the shared store, or `none (no shared store: the control plane cannot see this instance)` without `cosec-cocache`.
- Any switch explicitly set to `false` is appended as `switched-off-by-configuration=[...]`.
- When `cosec.enabled=false`, startup logs one `WARN` instead:
  `CoSec is off: cosec.enabled=false. This application authorizes no request and nothing is protected by CoSec.`
  ([The log says CoSec is off](./troubleshooting.md#the-log-says-cosec-is-off)).

A host running the control plane logs an additional `INFO` line with its bound ports and caller source, e.g.
`Control plane: HTTP routes on /cosec/control (port 8080; service port 8082), caller from the forwarded identity (statement: only-trusted-callers-can-reach)`,
or `Control plane: no HTTP routes (cosec.control.http.enabled=false), caller from the credential`.

## Metrics

With `cosec-micrometer` and a `MeterRegistry` (for example via Spring Boot Actuator), every decision event is recorded
on the timer `cosec.authorization` over the full pipeline. Every tag has a small closed value set — no tenant,
principal, path, or token is ever a tag — so time-series cardinality is strictly bounded:

| Tag | Values |
|---|---|
| `result` | `permit`, `too_many_requests`, `explicit_deny`, `implicit_deny`, `scope_rejected`, `boundary`, `invalid_request`, `indeterminate`, `cancelled`, `error` ([vocabulary](#what-decided-in-every-output)) |
| `source` | `binding`, `attachment`, `builtin`, `boundary`, `scope`, `none` |
| `problem` | `unauthorized`, `token-invalid`, `token-expired`, `token-revoked`, `forbidden`, `scope-rejected`, `too-many-requests`, `invalid-request`, `unavailable`, `internal-error`, or `none` (permit or cancelled) |
| `cause` | `none`, or on `indeterminate`: `source_unavailable`, `document_invalid`, `missing_policies`, `membership`, `attribute`, `matcher`, `authenticator`, `required_listener`, `boundary`, `rate_limiter`, `deadline`, `unknown` |

On the `cosec-gateway-server` image, Prometheus metrics are exposed at `/actuator/prometheus` on management port `8081`,
never on the gateway port ([The image](./deployment.md#the-image)).

### Pipeline, cache, and runtime meters (`enforce` mode) {#pipeline-runtime-meters}

| Meter | Tags | Measures |
|---|---|---|
| `cosec.listener.dropped` | `listener` | events dropped by a full/closed queue or a timed-out shutdown drain |
| `cosec.listener.failures` | `listener` | listener calls that threw or (`REQUIRED`) timed out |
| `cosec.audit.required.failures` | none | `REQUIRED` failures on non-permit decisions (status unchanged) |
| `cosec.audit.kafka.failures` | `listener` | `best-effort` Kafka audit records lost after queueing (broker refusal/timeout). Alert on any: during a broker outage, losses appear here before the queue fills |
| `cosec.revocation.unchecked` | none | tokens accepted without a revocation check while the revocation store is unreadable ([documented exception](../guide/security-model.md#the-two-documented-exceptions)); also logs `Token revocations cannot be read: tokens are accepted without a revocation check (<n> so far).` at `WARN` at most every 10 s |
| `cosec.token.cache.hits`, `cosec.token.cache.misses`, `cosec.token.cache.evictions` | none | verified-token cache hits, misses, and heap-bound evictions; steady evictions mean the cache share is smaller than active tokens — increase heap ([Verified-token cache](../integration/authentication.md#the-verified-token-cache)) |
| `cosec.token.cache.size` | none | gauge: entries held in the verified-token cache |
| `cosec.shadow.staged.age` | none | gauge (seconds): age of the last staged-list read (`NaN` before first read). Tracks the report interval (~10 s) while healthy; rising means Redis reads fail (falls back to per-key candidate reads and logs `The staged list cannot be read since it was at <instant>` once) |
| `cosec.ratelimit.local.refused` | `document`: `platform`, `app`, `tenant`, `other` | new buckets refused by `LocalRateLimiter` when a rule, document, or global bound is full (each is a `503` for strict rules or skipped for lenient ones; logged at most every 10 s; [Rate limiting](../policies/rate-limiting.md#the-local-limiter-is-bounded)) |
| `cosec.stored.refused` | `record`: `session`, `change`, `staging_slot`, `revision_index`, `app_list`, `candidate`, `shadow_report`, `instance_status`, `resident_documents`, `instance_index`, `reporters`; `reason`: `later`, `malformed` | stored records refused by the reader's format/critical-member rules: `later` is expected only during a rolling upgrade from an older reader; `malformed` indicates corrupt or foreign data in Redis ([Storage](./storage.md#record-formats), [Troubleshooting](./troubleshooting.md#a-record-a-later-version-wrote)) |

CoCache registers its own cache meters in the same `MeterRegistry` ([CoCache documentation](https://cocache.ahoo.me)).

### Web and forwarded-identity meters {#web-and-identity-meters}

| Meter | Tags | Scope & meaning |
|---|---|---|
| `cosec.problem.render.failed` | none | Any web host (`enforce` or `gateway` mode): refusals answered with CoSec's default body because a custom `ProblemRenderer` threw or returned no bytes; status stays CoSec's. Alert on any non-zero rate ([Troubleshooting](./troubleshooting.md#a-refusal-is-answered-with-cosecs-body-though-a-renderer-is-declared)) |
| `cosec.identity.refused` | `problem`: `invalid-request`, `token-invalid`, `token-expired`, `unavailable` | Hosts reading `CoSec-Identity` (`cosec.pipeline.mode=gateway` or `cosec.pipeline.caller=forwarded-identity`): every refused `CoSec-Identity` header (reasons logged at `WARN` at most once per minute per problem, never in responses). `unavailable` means an unknown `crit` member from a newer writer. Any non-zero rate indicates a misconfigured hop or direct non-gateway traffic — alert on it ([Troubleshooting](./troubleshooting.md#a-service-behind-the-gateway-refuses-requests)) |

A service in `cosec.pipeline.mode=gateway` has no decision pipeline and therefore registers only `cosec.identity.refused`
and `cosec.problem.render.failed` (none of the pipeline timers or counters above).

**Recommended alerts:** rate of `cosec.authorization{result="indeterminate"}` grouped by `cause`
(`cause=source_unavailable` = store unreadable; `cause=document_invalid` = stored document fails to compile;
[Troubleshooting](./troubleshooting.md#unavailable)), spikes in `result="explicit_deny"`, any rise in
`cosec.listener.dropped`, `cosec.audit.kafka.failures`, `cosec.revocation.unchecked`, `cosec.problem.render.failed`, or
`cosec.identity.refused`, and `cosec.shadow.staged.age` exceeding three report intervals.

## Snapshot metrics

Under the same Micrometer conditions, the starter meters the data plane's `SnapshotSource`
([How instances read documents](./storage.md#how-instances-read-documents)). The control plane's own source and
manually constructed `Pipeline` instances are not metered. No tag carries an app or tenant id — cardinality is fixed at
**87 series** regardless of document count (`kind` is `platform`, `app`, or `tenant`):

| Meter | Type | Tags | What it measures |
|---|---|---|---|
| `cosec.snapshot.loads` | counter | `kind`, `result` | requests that triggered a load: `cold` (waited for load), `failed` (decided fail-closed), `timeout` (exceeded cold-load timeout). Installed hits are not counted |
| `cosec.snapshot.compile.duration` | timer | `kind`, `result` = `success`, `failure` | document compilation; `failure` covers uncompilable documents and compilations exceeding the load budget (recorded on timeout, on subsequent loads meeting the in-flight compile, and when it finishes) |
| `cosec.snapshot.installs` | counter | `kind` | installed documents (initial load or new revision) |
| `cosec.snapshot.installed` | gauge | `kind`, `state` | held entries by state: `present`, `invalid` (fails to compile here), `pending` (awaiting recompile after input change), `undecodable`, `absent`, `lost` (previously seen, now gone), `unreadable` |
| `cosec.snapshot.lag` | gauge (s) | `kind` | oldest store confirmation among held non-failed entries |
| `cosec.snapshot.lagging` | gauge | `kind`, `level` = `warn`, `escalate` | entries past 6 revalidation intervals (`warn`, including `escalate`) and past 30 (`escalate`) |
| `cosec.snapshot.summary.age` | gauge (s) | none | seconds since the lag pass that updated `installed`, `lag`, and `lagging` (`NaN` before the first pass) |
| `cosec.snapshot.lag.exceeded` | counter | `kind`, `level` | lag warnings/escalations logged |
| `cosec.snapshot.regressions` | counter | `kind` | store returned an older revision than installed |
| `cosec.snapshot.lost` | counter | `kind` | previously seen document became absent (fails closed) |
| `cosec.snapshot.evictions` | counter | `kind`, `state` = `document`, `absent` | app or tenant entries evicted at `cosec.snapshot.bound` |
| `cosec.snapshot.bound` | gauge | `kind`, `state` = `document`, `absent` | current per-family capacity bound derived from 1/4 of heap, recomputed on each revalidation pass and before eviction |
| `cosec.snapshot.handoffs.refused` | counter | `to` = `housekeeping`, `caller` | compile pool refusals (`caller` means a request thread ran the work) |
| `cosec.snapshot.housekeeping.refused` | counter | `task` = `load-log`, `compile-log`, `install-review`, `effect-log`, `crash-log`, `transition-log`, `prewarm-log`, `pass-log`, `reset-log`, `evict`, `drop`, `lag-report` | housekeeping tasks refused because its 4,096-item queue was full or stopped. All are dropped except `drop` (runs in place); `evict` and `install-review` retry on later reads |

`installed`, `lag`, and `lagging` read the cached summary from the last lag pass (every `revalidate-interval`), so
scraping is O(1). A `summary.age` far above `revalidate-interval` means lag passes have stalled. The cold-load ratio is
`cosec.snapshot.loads{result="cold"}` divided by `cosec.authorization` count.

| Alert on | Why |
|---|---|
| any rise in `lost` | a document vanished from Redis; its key fails closed |
| any rise in `regressions` | Redis lost an acknowledged write (check recent failover) |
| any rise in `lag.exceeded{level="escalate"}` | instance is deciding on documents unconfirmed for 30 revalidation intervals |
| `installed{state="invalid"} > 0` | a stored document does not compile on this instance (version skew?) |
| sustained `handoffs.refused{to="caller"}` | compile pool is saturated and request threads are compiling |
| any rise in `housekeeping.refused` | slow log appender is causing dropped snapshot logs ([Troubleshooting](./troubleshooting.md#snapshot-log-lines-are-missing)) |
| sustained `evictions` with rising `loads{result="cold"}` | `installed` is pinned at `bound`; increase heap ([Sizing a SaaS gateway](./deployment.md#sizing-a-saas-gateway)) |

## Snapshot health

- **`cosecSnapshot` (Actuator health indicator).** `UP` once the platform document and all prewarmed documents are
  installed, `DOWN` before, with details `platform` (`installed`, `invalid`, `failed`, `absent`, `loading`),
  `prewarmed`, and `missing`. When any document fails to compile, adds `invalid` (count) and `invalidFirst` (up to 10
  entries, platform first then sorted by key, e.g. `["tenant:acme@7"]`, never compiler messages). When a compilation
  exceeds its load budget and is still running, adds `compileTimedOut` and `compileTimedOutFirst` in the same format
  without changing health status ([A compilation does not end](./troubleshooting.md#a-compilation-does-not-end)).
  Readiness gates on the same condition ([Readiness](./deployment.md#readiness)).
- **`cosecSnapshotEviction`.** On Redis, `DOWN` with detail `eviction` whenever any node's `maxmemory-policy` is not
  `noeviction`. Polled every `revalidate-interval` on its own thread (never by probes). An unreadable policy is `DOWN`
  under `eviction-check=fail` and `UP` (`eviction: unknown`) under `warn`. Treat it as an alert, not a readiness check:
  keep it out of the readiness group and exclude it from health groups polled by load balancers
  (`management.endpoint.health.group.<group>.exclude=cosecSnapshotEviction`;
  [Redis requirements](./storage.md#redis-requirements)).
- **`cosecControlStoreFormat`.** Where the control plane runs on CoCache, `DOWN` if the control store still holds legacy
  single-value back-references or legacy lists (`format: written before 8.0.0-beta.5: run cosec-migrate repair-references`),
  and `UP` once repaired (`format: 8.0.0-beta.5`; `pending` before the first read; `unknown` if unreadable). Polled
  every minute on its own thread and logs one `ERROR` when legacy format is detected. Keep it out of data-plane
  readiness groups (the data plane still decides requests); the `cosec-control` image includes it in readiness so an
  unrepaired control store stays unready ([Control-plane store](./deployment.md#control-plane-store)).
- **`cosecLoginRoutes`.** Always `UP` when the starter serves refresh or logout routes. Reports each route's property as
  `not refused`, or `denied since <time>: <why>` once a document refuses an anonymous `POST` until a later request is
  permitted (also logs one `WARN` per route per minute;
  [What your application serves](../integration/clients.md#what-your-application-serves)).
- **Lag and loss logs.** Unconfirmed documents log `WARN` after 6 revalidation intervals and `ERROR` after 30. Also
  alert on: `Snapshot document [<doc>] disappeared from the store; failing closed.`,
  `Snapshot document [<doc>] regressed from revision <a> to <b>; ...`, and
  `Snapshot prewarm failed for [<docs>]; retrying in <backoff>.`
- **Housekeeping summary.** Snapshot logging and eviction passes run on one housekeeping thread so slow log appenders
  never block requests. At most every 10 s (and once on close), if any task was refused or any meter threw, it logs
  `WARN`:
  `Snapshot housekeeping since its last summary: refused <n> tasks, full or stopped (each dropped; drop runs in place): load-log 3 (last: "<text>"), …; meter failures <n> (last: "<text>").`
  Each `last` text is truncated to 256 characters (no stack trace). Throwing meters are reported only here.
- **Propagation.** `GET /documents/<doc>/revisions/<n>/propagation` reports how many instances active in the last minute
  have revision `<n>` or newer installed and evaluable (instances that failed to compile it are counted in the total but
  not as installed; requires shadow reporting enabled;
  [Revisions, history and rollback](./storage.md#revisions-history-and-rollback)).
- **Per decision.** `snapshotVersion` in audit events and `cosec.snapshot.version` on spans record the exact revisions
  read.

## Control-plane change log

Every state transition on a change emits a `ChangeEvent`: `PROPOSED`, `CHECKED`, `SHADOW_STARTED`, `SHADOWED`,
`APPROVED`, `REJECTED`, `PUBLISHING`, `PUBLISHED`, `FAILED`, `BREAK_GLASS_REQUESTED`, `BREAK_GLASS_APPROVED`, `REVOKED`,
`HEADS_MOVED`, `REVIEW_NEEDED`, `ABANDONED`, `SHADOW_SKIPPED`, `REBASED`, and `HEAD_LOST` (emitted on detection, not by
a step). Events carry change id, document, operator, base/candidate revisions, escalations, confirmations, shadow
summary, and note — never document content.

Events also carry operator `origin`: `asserted` (true when the host trusted a forwarded identity instead of verifying a
credential itself), `via` (`method`, `credential` id, `request` id — never credential secrets), and `peer` (TCP peer
address from the Reactor Netty channel beneath forwarded headers; omitted on Servlet/WebMvc hosts). In-process calls via
the facade record `via.method: in-process` with no `peer`; maintenance passes record no `origin`. When `asserted: true`,
treat `via.*` as caller-asserted metadata rather than host-verified proof.

- **Default logger (`me.ahoo.cosec.changelog`).** Logs each event at `INFO`:
  `Change <changeId> <kind> on <doc> by <principal>@<tenant>: base=..., candidate=..., escalations=<n>, confirmations=<n>`
  (ending with `origin=...` when present). All `ChangeListener` beans are additive; the default `LoggingChangeListener`
  is suppressed only if you declare your own `LoggingChangeListener` bean. If you raise `me.ahoo.cosec` above `INFO`,
  keep `me.ahoo.cosec.changelog` at `INFO`.
- **Gated events (`PUBLISHING`, `BREAK_GLASS_REQUESTED`, `BREAK_GLASS_APPROVED`, and abandoning a break-glass change).**
  Every `REQUIRED` change listener must record the event within `cosec.pipeline.timeout` (5 s total) before the step
  takes effect, or the control API returns `503`. All other events and `BEST_EFFORT` listeners run afterwards (failures
  log `Change listener [<name>] could not record <event>.`).
- **Over-reporting, never under-reporting.** A gated event may be recorded for a step that later fails (e.g., a second
  `REQUIRED` listener times out or a compare-and-set returns `409`). Consumers should reconcile against
  `GET /changes/{id}` and revision history before treating a step as final. Read who acted from `operator`, never from
  the free-text `note`.
- **Break-glass requires a `REQUIRED` change listener.** Creating, modifying, or abandoning a break-glass change without
  one returns `503` (`break-glass needs a REQUIRED change listener, and none is configured`).
- **Notable event kinds:**
  - `SHADOW_SKIPPED`: written on `:skip-shadow` (by a `cosec:skip-shadow` holder) or break-glass changes (`shadow window skipped: <reason>; <note>`).
  - `REBASED`: written when a change is rebased onto the current head and re-checked.
  - `HEAD_LOST`: written once per instance when reclamation or index rebuild discovers a published revision missing from
    its document's head chain (e.g. after a Redis failover). The change is not in effect — republish or roll back. Alert
    on `cosec.control.revisions.lost`.
  - `ABANDONED`: names who abandoned the change and its author in `note` (`author <tenant>/<principal>: <note>`).
  - `REVOKED` (retried stalled revoke): names the new revoker and appends their reason to both `REVOKED` and `PUBLISHING`.
  - `HEADS_MOVED` and `REVIEW_NEEDED`: follow `PUBLISHED` when another document checked against the change moved before
    the write landed ([What a publish compares](./storage.md#what-a-publish-compares)). `REVIEW_NEEDED` means new
    unapproved escalations were found, analysis failed, or comparison timed out (`DETECTION_TIMED_OUT`), also logging
    `Change <changeId> published on [<doc>]: <note>; moved [...].` at `WARN`.
  - `TENANT_BINDINGS` escalations summarize all tenants reached by a widened permission policy in one entry (count and
    first 20 tenant documents in `detail`; informational only).

With `cosec-kafka` and a `KafkaOperations` bean (unless `cosec.control.audit.kafka.enabled=false`), the starter registers
`KafkaChangeListener`, writing to `cosec.control.audit.kafka.topic` (`cosec-control-audit`) keyed by document key
(`platform`, `app:order`, `tenant:acme`). Set `cosec.control.audit.kafka.delivery=required` (with producer `acks=all`)
to gate publishing and break-glass on broker acknowledgement; if the listener cannot be created while `delivery=required`,
startup fails (`cosec.control.audit.kafka.delivery=required, but no Kafka change listener was created: ...`).

### Order and queues {#change-event-order}

Each change listener has one queue and one consumer, delivering one instance's events in write order (across multiple
control hosts, order by `time` and the change record; Kafka's per-document key preserves per-document partition order).

- **Gated steps** wait for every `REQUIRED` listener to drain prior items and record the event within
  `cosec.pipeline.timeout`, or fail `503`.
- **Non-gated steps on `REQUIRED` listeners:** if the queue is full, the event waits FIFO up to `cosec.pipeline.timeout`
  (never failing the already-stored step). If it still cannot be queued or the listener call throws/times out, the event
  is **lost** — incremented in `cosec.control.listener.lost` and logged at `ERROR`
  (`Change event <kind> of change <id> on <doc> was not handed to REQUIRED change listener [<name>]: ...` or
  `... was not recorded by REQUIRED change listener [<name>]: <failure>.`). **Alert on `cosec.control.listener.lost > 0`.**
- **`BEST_EFFORT` listeners** drop incoming events when full (preserving an ordered prefix), increment
  `cosec.control.listener.dropped`, and log `WARN` at most once per timeout.
- **Heap-derived queue budget.** All change-listener queues together hold at most 1/32 of heap, divided equally across
  listeners, logged once at startup (`Change listeners [...]: their queues hold at most 64.0 MB (the heap's 2048.0 MB / 32), 32.0 MB each`).
- **Stalled listeners** are reported (not cut off) at `WARN` with queue depth and oldest age at most once per timeout.
- **Shutdown drain** runs for up to one-sixth of `spring.lifecycle.timeout-per-shutdown-phase`. Undelivered events are
  counted and logged (`Change listener [<name>] never records <n> change events: they were still queued when the drain of <timeout> ended.`,
  `ERROR` for `REQUIRED`, `WARN` otherwise). Gated steps arriving during drain return `503`.

**Control-plane and instance-status meters:**

| Meter | Tags | Measures |
|---|---|---|
| `cosec.control.listener.queued`, `cosec.control.listener.queued.bytes` | `listener` | queued change events and their byte footprint within the listener's share |
| `cosec.control.listener.oldest.age` | `listener` | age (seconds) of the oldest queued event — first indicator of a stalled sink |
| `cosec.control.listener.dropped` | `listener` | `BEST_EFFORT` change events dropped by a full queue |
| `cosec.control.listener.lost` | `listener` | stored-step events missed by a `REQUIRED` listener (full queue or failed call) — alert on any |
| `cosec.control.shadow.status.unreadable` | none | unreadable instance statuses read by the control host; each holds shadow windows for 1 min after its last write ([Troubleshooting](./troubleshooting.md#shadow-window-waiting-for-an-acknowledgement)) — alert on any |
| `cosec.instance.status.failed` | none | (on every `cosec-cocache` process) failed instance-status writes, usually missing write ACL on `<s>:shadow:status:<instance>` ([Storage](./storage.md#who-may-write-which-keys)) — alert on any. Paired with the always-`UP` `cosecInstanceStatus` health indicator (`instance`, `release`, `lastWritten`, plus `failingSince` and `failedWrites` while failing; keep out of readiness) |
| `cosec.control.instances.releases` | none | gauge: distinct CoSec releases among instances active in the last hour (refreshed on every control host's shadow pass, every ≤ 1 min / ≥ 5 s, matching `GET /instances`; `0` before first pass; retains last value on read errors). Sustained value > 1 outside a rolling upgrade indicates stale instances ([Instances](../policies/testing.md#instances)) |
| `cosec.control.revisions.records`, `cosec.control.revisions.bytes`, `cosec.control.changes.open` | none | gauges updated hourly by the control host holding the reclamation lease (other hosts report `0`). **Aggregate with `max` across instances** (never `sum`, which can double-count after a lease handoff). Alert as `bytes` approaches Redis capacity |
| `cosec.control.revisions.reclaimed-young` | none | counter: revision records reclaimed younger than `min-age` due to per-document retention bounds — alert on any ([Troubleshooting](./troubleshooting.md#revisions-reclaimed-within-min-age)) |
| `cosec.control.revisions.lost` | none | counter: published revisions found missing from their document's head chain — alert on any |
| `cosec.control.work.held`, `cosec.control.work.refused` | none | per-host gauge (bytes) of active control-call work memory and counter of calls refused `503` with `Retry-After` ([Troubleshooting](./troubleshooting.md#a-control-call-is-503-with-retry-after)) |

## Logs

| Logger | What it logs |
|---|---|
| `me.ahoo.cosec.audit` | JSON audit log ([Audit log and Kafka](#audit-log-and-kafka)) |
| `me.ahoo.cosec.runtime` | `Request [<requestId>] failed with an unmodelled exception.` (`ERROR` + stack trace for every `500`); `REQUIRED` listener failures; dropped events; failing attribute providers (`<provider> failed to fetch [...]` at `WARN`, at most every 10 s per provider); failing rate limiters; `The staged list cannot be read since it was at <instant>: candidates are read by their keys until it can.` (`WARN`, once per outage; [Storage](./storage.md#redis-keys)) |
| `me.ahoo.cosec.runtime.snapshot` | document loading, lag, loss, and regressions ([Snapshot health](#snapshot-health)) |
| `me.ahoo.cosec.spring.boot` | startup checks (including `!!!` eviction warnings); `No BlacklistSource bean: requests are not checked against a blacklist (ext.blacklist.*).` (`INFO`; [Blacklist](../guide/security-model.md#blacklist)); `ip2region databases: [<versions>].` (`INFO`, noting missing IP versions); gateway-mode boundary confirmation (`INFO`; [Services behind the gateway](./deployment.md#services-behind-the-gateway)) |
| `me.ahoo.cosec.changelog` | one `INFO` line per control-plane change event ([Control-plane change log](#control-plane-change-log)); route like `me.ahoo.cosec.audit` |
| `me.ahoo.cosec.control` | `Control API <method> <path> failed (request <requestId>).` for control-plane `500`s; `Change listener [<name>] could not record <event>.` at `WARN` |

Correlate responses with logs, audit events, and spans using the `CoSec-Request-Id` response header (also `requestId` in
every problem body).

**Next:** go from a symptom to its cause, in [Troubleshooting](./troubleshooting.md).
