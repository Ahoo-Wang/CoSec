---
title: "Configuration"
description: "Every cosec.* property, its type, its default and what it changes."
---

# Configuration

Reference for every `cosec.*` property the starter binds, every derived runtime limit, and the `cocache.*` properties
that affect CoSec. Other pages name properties and link here for types and defaults.

All properties are optional unless marked **required**. Each property takes effect only when its module is on the
classpath ([Modules](../guide/introduction.md#modules)). Durations use Spring's format (`500ms`, `10s`, `7d`), data
sizes use `16MB`, sets/lists accept comma-separated values or YAML lists, and enum values are case-insensitive. For
7.x properties removed or renamed in 8.x, see [Upgrading](./upgrading.md#removed-and-renamed-properties).

## Unknown properties

Startup fails on any `cosec.*` key CoSec does not read—even when `cosec.enabled=false`—so misspelled, renamed or
removed keys never silently do nothing. No property disables this check. A key is known when declared in
`META-INF/spring-configuration-metadata.json` on the classpath or nested under a map- or list-valued property. The
failure lists every unknown key, links [removed and renamed keys](./upgrading.md#removed-and-renamed-properties), and
marks keys retired in favor of [computed values](#computed-not-configured) as `no longer a property` with their
replacement.

The check runs before any bean is created (including with `spring.main.lazy-initialization=true`), alongside every other
starter startup check (missing modules, exposed gateway actuator endpoints, Redis eviction policy, replica reads, API
keys without a `MembershipProvider`).

Keys are normalized as Spring's binder normalizes them: `revalidate-interval`, `revalidateInterval`,
`revalidate_interval`, and env var `COSEC_AUTHORIZATION_SNAPSHOT_REVALIDATEINTERVAL` (uppercase, dots as underscores,
dashes dropped) are all recognized. Any other spelling fails—both typos (`COSEC_PIPELINE_TIMEUOT`) and extra
underscores (`COSEC_AUTHORIZATION_SNAPSHOT_REVALIDATE_INTERVAL`, read as
`cosec.authorization.snapshot.revalidate.interval`). When one known key is close, the error suggests the right key and
variable (`COSEC_AUTHORIZATION_SNAPSHOT_REVALIDATEINTERVAL` for `..._REVALIDATE_INTERVAL`; `COSEC_PIPELINE_TIMEOUT` for
`COSEC_PIPELINE_TIMEUOT`). Hyphenated words join without underscores: `eviction-check` →
`COSEC_AUTHORIZATION_SNAPSHOT_EVICTIONCHECK`, `memberships-on-refresh` → `COSEC_JWT_SESSION_MEMBERSHIPSONREFRESH`.

**Kubernetes service-link exemption.** Process environment variables injected by Kubernetes for a Service named `cosec`
or `cosec-*` (e.g., `COSEC_GATEWAY_SERVICE_HOST` → `cosec.gateway.service.host`) are skipped **only** in the process
environment and **only** for these exact shapes, where `<SVC>` is `COSEC` or `COSEC_<NAME>`:

- `<SVC>_SERVICE_HOST`, `<SVC>_SERVICE_PORT`, `<SVC>_SERVICE_PORT_<PORT NAME>`
- `<SVC>_PORT` when its value starts with `tcp://`, `udp://` or `sctp://`
- `<SVC>_PORT_<port>_<TCP|UDP|SCTP>` and its `_PROTO`, `_PORT` or `_ADDR` suffixes

All other `COSEC_*` variables (such as `COSEC_JWT_SECRT`) and the same keys in `application.yaml` or system properties
still fail startup. Setting `enableServiceLinks: false` on the pod omits service-link variables entirely
([Troubleshooting](./troubleshooting.md#startup-fails-on-an-unknown-property)).

## Computed, not configured {#computed-not-configured}

Values derivable from configured deadlines, machine resources or internal caps have no property keys. Each is logged
once at startup on a line beginning `CoSec derived, not configured:` (one line for the data plane, one for the control
plane) stating its value and source.

| Value | Formula / constant | Derived from |
|---|---|---|
| Snapshot unconfirmed lag `WARN` | 6 passes (`60s` at default) | [`cosec.authorization.snapshot.revalidate-interval`](#snapshot) |
| Snapshot unconfirmed lag `ERROR` (stale) | 30 passes (`5m` at default) | same |
| Cold document load wait | 40 % of pipeline timeout, min `1ms` (`2s` at default) | [`cosec.pipeline.timeout`](#pipeline) |
| Document compile threads | 1 per 2 cores, clamped to `[1, 4]` | `Runtime.availableProcessors()` |
| Concurrent revalidation reads per pass | `16` (constant; slower passes run back-to-back) | — |
| Revocation local caches (`RevokedTokenCache`, `RevokedSubjectCache`) | 1/8 of heap at `290 + 230` B per pair (516,222 entries each at 2 GiB). Pressure shows as `cocache.misses` (`cocache_misses_total`) rising while `cocache.local.size` stays at cap | heap (`Runtime.maxMemory()`) |
| Verified-token cache | 1/16 of heap, weighed at `token.length × 5` B (128 MiB at 2 GiB). Pressure shows as `cosec.token.cache.evictions` | same |
| Social sign-ins in progress in Redis | 1/64 of Redis memory (`maxmemory`, else `total_system_memory`, read once at startup) at 512 B each; fallback `100,000` with `WARN` if unreadable | Redis `INFO memory` |
| Cached memberships per instance | 1/64 of heap at 3,072 B per principal (~10,900 at 2 GiB); evicted principals reload on demand | heap (`Runtime.maxMemory()`) |
| Server request-header limit (`server.max-http-request-header-size`) on hosts reading `CoSec-Identity` | `cosec.pipeline.identity.max-size` + 8 KB (`16KB` at default) when unset; applied to bound `ServerProperties` for Netty, Tomcat, Jetty and the control service port. Operator value is kept (logged at `WARN` if smaller) | [`cosec.pipeline.identity.max-size`](#pipeline) |
| `BEST_EFFORT` decision-listener queue capacity | 1/64 of heap divided equally across `BEST_EFFORT` listeners at 1 KB/event (`off`) or 8 KB/event (`full`/`exhaustive`): at 2 GiB with 4 listeners, 8,192 untraced or 1,024 traced each. Pressure shows as `cosec.listener.dropped` | heap, listener count, `trace-level` |
| Resident tenant and app document bounds | Held count + remaining room of 1/4 heap (minus absent share) divided by typical resident `DocumentWeight` (~34.6 KB/tenant → ~14,500 tenants at 2 GiB); recomputed per revalidation pass and before eviction, min 64. Shared 1/3 each when the control plane shares the process (data-plane source, control-plane source, control document cache). Burst slack up to `min(2 × bound, bound + 4096)`. Pressure shows as `cosec.snapshot.evictions` rising with `cosec.snapshot.installed` at `cosec.snapshot.bound` | heap (`Runtime.maxMemory()`) |
| Absent tenant and app id bounds | Fixed 1/16 of the documents' quarter at 512 B each (65,280 tenant ids, 256 app ids at 2 GiB; app floor 64), isolated from resident document room | same |
| Change-listener queue capacity | 1/32 of heap (64 MiB at 2 GiB). Pressure shows as `cosec.control.listener.lost` | same |
| CoCache local copy max age for cold snapshot loads | 3 × revalidate interval (`30s` at default); overrides cache customizers and `cocache.*` | [`cosec.authorization.snapshot.revalidate-interval`](#snapshot) |
| `Authenticator` stage timeout | 20 % of pipeline timeout (`1s` at default); past it → `503` | [`cosec.pipeline.timeout`](#pipeline) |
| `MembershipProvider` & cache fill timeout | 10 % (`500ms`); timeout or error → `503` | same |
| Default `AttributeProvider` timeout | 6 % (`300ms`) when provider declares none; past it, attributes are unavailable (Indeterminate if needed) | same |
| `RateLimiter` timeout | 10 % (`500ms`); past it, rule's `strictFailure` decides (`503` vs skip) | same |
| Each CoSec revocation read (token, then subject) | 30 % of authentication timeout (`300ms`); both reads finish inside authentication budget. Past it, Redis counts as unreadable (accepts unless `fail-closed`; refresh fails). Custom `RevocationReader` bounds itself ([Extending](../architecture/extending.md)) | same |
| One `REQUIRED` decision listener timeout | 20 % (`1s`); timeout or error turns Permit into `503` | same |
| All `REQUIRED` change listeners combined (publish, break-glass) | 100 % of pipeline timeout (`5s`); past it → `503` | same |
| Control API request deadline | Caller-driven via cancellation; inner waits bounded by stage budgets and CoCache command timeout ([Changing policies from your code](../integration/checks.md#changing-policies-from-your-code)) | caller |
| Shutdown drain per listener group (decision, change, Kafka audit, Kafka change) | 1/6 of shutdown phase (`5s` at Spring's default `30s`); six sequential drains fit in one phase | `spring.lifecycle.timeout-per-shutdown-phase` |
| Unknown-principal negative cache (`MembershipLoader`) | `5s` (constant); cleared immediately on `invalidate`; failed loads are never cached ([Memberships](../integration/authentication.md#memberships)) | — |
| Shadow report & instance status cadence | `min(status TTL / 6 = 10s, min-duration / 5)`, min `1s` | [`cosec.control.shadow.min-duration`](#control-plane) |
| Control-plane revision reclaim cadence | `1h` (constant); retention governed by `min-age` and `max-count` | — |
| Total revision record bytes per document | `max-count × 8 MB` (`400 MB` at default); oldest beyond `max-count` are evicted regardless of `min-age` | `max-count` |
| Revision index entries beyond `max-count` | `8 MB / 320 B` = `26,214` | document cap (`8 MB`) |
| Max single change record size | Max request body (`10 MB`) + document cap (`8 MB`) = `18 MB`; oversized proposal/step → `422` | document cap |
| Total open change record bytes per document | `max-count × 8 MB` (`400 MB` at default); new change past cap → `409` `OPEN_LIMIT` | `max-count` |
| Max ended change record bytes per document | Bounded by count (`max-count × 18 MB` = `900 MB` at default); combined with revisions, open changes and index, ~1.7 GB max per document ([Storage](./storage.md#how-much-one-document-stores)) | `max-count` |
| Orphan record / unwritten change removal age | 1 reclaim pass (`1h`) | reclaim interval |
| Shadow-window check cadence (control plane) | `min-duration / 15`, clamped to `[250ms, 1m]` (`1m` at default) | [`cosec.control.shadow.min-duration`](#control-plane) |
| Max control API request body | `10 MB` (`8 MB` document cap + `2 MB` envelope) for proposals, `:apply` and checks; `64 KB` (8 × default 8 KB headers) for all other routes | document cap; header size |
| Control-plane in-flight work budget | 1/8 of heap (256 MiB at 2 GiB): document bodies weigh `bytes × (64 + 8)`, uncached documents weigh `(stored + 160 × derived grants) × 12`; startup logs worst-case body weight and max concurrency | heap (`Runtime.maxMemory()`) |
| Control work-budget wait timeout | 50 % of pipeline timeout (`2.5s` at default); past it → `503` | [`cosec.pipeline.timeout`](#pipeline) |
| Revocation local cache initial capacity & idle expiry | None (auto-sized; `local-max-age` bounds entry age) | — |

**Stage budget floor and revocation fail-open.** Every pipeline timeout share has a `1ms` floor; below
`cosec.pipeline.timeout=20ms`, two revocation reads may exceed the authentication share. Lowering
`cosec.pipeline.timeout` shrinks the revocation read budget (e.g., `60ms` at `1s`), which fails open during token
verification unless `cosec.authentication.revocation.fail-closed=true`
([The two documented exceptions](../guide/security-model.md#the-two-documented-exceptions)).

**Unified heap budget (`HeapBudget`).** The six heap shares (revocation tables 1/8, token cache 1/16, decision
listeners 1/64, change listeners 1/32, snapshot documents 1/4, memberships 1/64) total exactly 32/64 (half of heap),
leaving the other half for the host and GC headroom. Startup logs `heap <n> MiB (Runtime.maxMemory())` and each derived
bound. In containers without `-Xmx`, the JVM defaults to 1/4 of container memory—always set `-Xmx` explicitly
([Memory](./deployment.md#memory)).

**Server request-header limit storage.** On hosts reading `CoSec-Identity`, the derived limit is applied directly to
the bound `ServerProperties` (`maxHttpRequestHeaderSize`) after the environment is finalized, not inserted into a
property source. `environment.getProperty("server.max-http-request-header-size")` remains `null`; inspect
`ServerProperties` to read the active limit.

Retired keys that were replaced by computed values fail startup as [unknown properties](#unknown-properties) with
`no longer a property` and their replacement.

## Feature switches

Boolean switches accept only `true` or `false` (case-insensitive, no surrounding whitespace). Enum switches
(`cosec.pipeline.mode`, `cosec.pipeline.caller`, `cosec.api-key.store`) accept only their listed values. Omit a key to
use its default. Any other value (`1`, `on`, empty string) fails startup
([Startup fails on an unreadable switch](./troubleshooting.md#startup-fails-on-an-unreadable-switch)). Switches set to
`false` appear in the [startup summary](./observability.md#startup-summary).

| Property | Type | Default | Enables |
|---|---|---|---|
| `cosec.enabled` | boolean | `true` | All CoSec auto-configurations (identity stripping on gateways and unknown-key checks still run when `false`). |
| `cosec.authentication.login.enabled` | boolean | `true` | Login beans (`CompositeAuthentication`, `TokenCompositeAuthentication`, social login). Request authentication in the pipeline does not depend on it. |
| `cosec.authentication.login.social.enabled` | boolean | `true` | Social login (`cosec-social`; requires `cosec.authentication.login.enabled`). |
| `cosec.jwt.enabled` | boolean | `true` (`false` in `gateway` mode) | Issuing, verifying and revoking JWTs. When `false`, every token is rejected (`token-invalid`) and tokenless requests are anonymous. |
| `cosec.api-key.enabled` | boolean | `false` | [API keys](../integration/authentication.md#api-keys). Strict `true`/`false`. Requires a `MembershipProvider` bean (not present in the stock `cosec-gateway-server` image; see [Deployment](./deployment.md#the-image)). |
| `cosec.audit.enabled` | boolean | `true` | Audit log listener, and Kafka audit listener together with `cosec.audit.kafka.enabled`. |
| `cosec.audit.kafka.enabled` | boolean | `true` | Kafka audit listener (`cosec-kafka` + `KafkaOperations` bean). |
| `cosec.metrics.enabled` | boolean | `true` | Metrics listener and [snapshot meters](./observability.md#snapshot-metrics) (`cosec-micrometer` + `MeterRegistry` bean). Explicit `true` without `cosec-micrometer` fails startup; unset stays optional. |
| `cosec.ip2region.enabled` | boolean | `true` | `ext.ip2region.*` attribute provider (`cosec-ip2region`). |
| `cosec.ip2region.ipv6-location` | string | none | Spring resource location (`file:`, `classpath:`) of the IPv6 `.xdb` database, loaded beside the bundled IPv4 database. Unset leaves IPv6 regions unavailable; missing resource fails startup. |
| `cosec.openapi.enabled` | boolean | `true` | OpenAPI bearer-auth customizer (`cosec-openapi`). |
| `cosec.control.enabled` | boolean | `true` | Control plane when `cosec-control` and `cosec-cocache` are on the classpath (routes need WebFlux or WebMvc). When `false`, reads policy documents and candidates read-only ([Control plane](#control-plane)). |
| `cosec.authorization.shadow.enabled` | boolean | `true` | Shadow-window evaluation and reporting (`cosec-cocache`; see [Shadow windows](#shadow-windows)). |
| `cosec.authorization.snapshot.prewarm-host-apps` | boolean | `true` | Prewarming and pinning apps named by this host at startup ([Snapshot](#snapshot)). |
| `cosec.gateway.identity.enabled` | boolean | `true` | Forwarding `CoSec-Identity` on a Spring Cloud Gateway host ([Gateway identity](#gateway-identity)). |

Always-on features (no switch):

- **Tracing**: active whenever `cosec-opentelemetry` is on the classpath ([Tracing](./observability.md#tracing)).
- **Rate limiter**: `ReactiveRedisRateLimiter` when a `ReactiveStringRedisTemplate` bean exists (`cosec-cocache`), else
  per-instance `LocalRateLimiter` ([Rate limiting](#rate-limiting)).
- **Token revocation**: always active with JWT ([Startup](./troubleshooting.md#startup-fails-without-a-token-store)).
- **`cosecServiceGenerator` actuator endpoint**: present whenever `cosec-openapi`, springdoc and Actuator are on the
  classpath; control access via `management.endpoint.cosec-service-generator.access` (Spring Boot default:
  `unrestricted`).

## Key prefix

All Redis keys written by one deployment—snapshots, control-plane records, shadow reports, revocations, memberships,
API keys, rate-limit counters and OAuth states—share one prefix ([Redis keys](./storage.md#redis-keys)). Deployments
with different prefixes share nothing. CoCache rejects overlapping cache key spaces within one application
([Troubleshooting](./troubleshooting.md#startup-fails-on-overlapping-cache-keys)). Legacy per-feature prefixes
(`cosec.authorization.snapshot.key-prefix`, `cosec.authorization.cache.key-prefix`, `cosec.api-key.key-prefix`) fail
startup ([Troubleshooting](./troubleshooting.md#startup-fails-on-a-removed-key-prefix)).

| Property | Type | Default | Effect |
|---|---|---|---|
| `cosec.key-prefix` | string | `cosec` | Prefix for every Redis key: ASCII letters, digits, `_`, `.`, `-` (`cosec`), or that whole string wrapped in braces as a Redis Cluster hash tag (`{cosec}`). Any other character (including `:`) fails startup so prefixes never nest ([Troubleshooting](./troubleshooting.md#startup-fails-on-the-key-prefix)). Must match across all services, the control plane and `cosec-migrate --key-prefix`. A hash-tagged prefix (`{cosec}`) places all Redis rate-limit counters on one Cluster slot ([Rate limiting](../policies/rate-limiting.md)). |

## Pipeline

`cosec.pipeline.*`: request reading, execution mode and deadlines.

| Property | Type | Default | Effect |
|---|---|---|---|
| `cosec.pipeline.timeout` | duration | `5s` | Overall request evaluation deadline; exceeded → `503` `unavailable`. Stage budgets are shares of this value ([Computed, not configured](#computed-not-configured)). |
| `cosec.pipeline.allow-query-token` | boolean | `false` | Also read access token from the `authorization` query parameter. Off by default because URLs leak into logs, history and `Referer`. |
| `cosec.pipeline.allow-cookie-token` | boolean | `false` | Also read access token from the `authorization` cookie. Off by default; enable only with CSRF protection ([Authentication](../integration/authentication.md)). |
| `cosec.pipeline.api-key-header` | string | `X-API-Key` | Request header carrying API keys. Policy compilers refuse references to it, as with all credential headers ([Headers](../policies/language.md#headers)). |
| `cosec.pipeline.trace-level` | `off`, `full`, `exhaustive` | `off` | Engine evaluation trace detail attached as `evaluationTrace` on decision events (`null` when `off` or engine not reached). Higher levels add per-request overhead. |
| `cosec.pipeline.mode` | `enforce`, `gateway` | `enforce` | `enforce`: host decides with policies. `gateway`: service behind a CoSec gateway reads `CoSec-Identity` and wires no authenticator, API keys, snapshot, policies, control plane or Redis ([Services behind the gateway](../integration/web.md#services-behind-the-gateway)); `cosec.jwt.enabled` defaults to `false` (set `true` if the service also issues tokens). Fails startup on invalid values, on a Spring Cloud Gateway host, or without `only-gateway-can-reach=true` / `only-trusted-callers-can-reach=true`. |
| `cosec.pipeline.caller` | `credential`, `forwarded-identity` | `credential` | Caller source in `enforce` mode. `credential`: verifies request token or API key. `forwarded-identity`: trusts `CoSec-Identity` while keeping `enforce` wiring (snapshots, control plane)—used by control-plane hosts and IAM services embedding the control plane. Set `cosec.jwt.enabled=false` to hold no signing secret (token tables are still read for approver revocations). Fails startup on a Spring Cloud Gateway host, with a hidden-method filter, or without a reachability statement. The web adapter does not authorize requests: application routes on such a host must be authorized at the gateway; control operations are authorized by the control plane for the claimed principal. |
| `cosec.pipeline.identity.only-gateway-can-reach` | boolean | `false` (required unless `only-trusted-callers-can-reach=true`) | In `gateway` mode or `caller=forwarded-identity`, operator statement that only the gateway can reach this host (NetworkPolicy, mTLS, private network). Must be exact `true`; logs one `INFO` line. Hosts with an identity gate also refuse hidden-method filters (`spring.mvc.hiddenmethod.filter.enabled`, `spring.webflux.hiddenmethod.filter.enabled`, or `HiddenHttpMethodFilter` bean) ([Services behind the gateway](./deployment.md#services-behind-the-gateway)). |
| `cosec.pipeline.identity.only-trusted-callers-can-reach` | boolean | `false` | Operator statement for hosts called directly by services (e.g., control-plane host with a service port): only the gateway and named services can reach it. Satisfies the same startup check as `only-gateway-can-reach`. Not a runtime defense: any reachable workload can claim any principal. |
| `cosec.pipeline.identity.max-age` | duration | `60s` | In `gateway` mode or `caller=forwarded-identity`, rejects `CoSec-Identity` issued older than `max-age + cosec.authentication.revocation.skew` with `401` `token-expired`. |
| `cosec.pipeline.identity.max-size` | data size | `8KB` | In `gateway` mode or `caller=forwarded-identity`, rejects larger `CoSec-Identity` headers with `400` `invalid-request`. Never lowered within 8.x; every 8.x writer stays within it. Derives `server.max-http-request-header-size` when unset ([Computed, not configured](#computed-not-configured)). Hosts also relaying callers via `HttpControlService` fail startup if set below `6KB`. |

## Authorization

`cosec.authorization.*`: host scope, client IP, route maps and local membership cache.

| Property | Type | Default | Effect |
|---|---|---|---|
| `cosec.authorization.scope.app-id` | string | none | App served by this host. Credentials declaring another app or none are rejected (`403` `scope-rejected`). Unset uses the credential's app ([Apps](../integration/authentication.md#apps)). On gateways, route metadata `cosec-app-id` overrides this per route ([Gateway](../integration/web.md#gateway)). |
| `cosec.authorization.remote-ip.max-trusted-index` | int | `1` | Number of trusted proxy hops in `X-Forwarded-For` (`0` ignores the header; `N` selects the entry appended by the N-th closest proxy). Fails startup under `framework` forward-headers strategy, under `web-server` (formerly `native`) when explicitly set on Tomcat or `0` on Netty/Jetty, or on unknown/external containers ([Client IP behind proxies](../integration/web.md#client-ip-behind-proxies)). |
| `cosec.authorization.routes.location` | comma-separated resource locations | unset | Route maps loaded by WebFlux/WebMvc hosts at startup (logged with service and route count). Missing location, unparseable file or empty map fails startup. Unset authorizes in `http` namespace, except if `classpath:cosec-routes.json` exists (fails startup until named or explicitly set empty). Empty intentionally disables route maps. Ignored on Spring Cloud Gateway hosts. |
| `cosec.authorization.membership.ttl` | duration | `1m` | Local per-instance TTL for `MembershipLoader` answers (never stored in Redis). `CoCacheMembershipProvider.invalidate` drops entries cluster-wide immediately; this bounds staleness if an invalidation is lost. Setting `cocache.caches.MembershipCache.*` fails startup ([Memberships](../integration/authentication.md#memberships)). |

## Gateway

`cosec.gateway.*`, for Spring Cloud Gateway hosts (`cosec-gateway`) in `enforce` mode.

| Property | Type | Default | Effect |
|---|---|---|---|
| `cosec.gateway.unprotected-handlers` | set of bean names | empty | Application controllers, functional routes and handler mappings explicitly permitted on a gateway host outside gateway routes because another layer protects them. Any unlisted handler fails startup in `enforce` mode; wildcards (`*`) are refused; unmatched names are ignored ([The gateway's own handlers](../integration/web.md#the-gateways-own-handlers)). |
| `cosec.gateway.unprotected-endpoints` | set of endpoint ids | empty | Actuator endpoints permitted over HTTP on the gateway's application port without CoSec authorization. Any endpoint besides `health` fails startup unless listed; `gateway` is never accepted. A separate `management.server.port` allows any endpoint ([Actuator on a gateway](../integration/web.md#actuator-on-a-gateway)). |

## Gateway identity

`cosec.gateway.identity.*`, on Spring Cloud Gateway hosts (`cosec-gateway`). On a Permit with a principal, sets
`CoSec-Identity` (format: [`schema/8.1/cosec-identity.schema.json`](https://cosec.ahoo.me/schema/8.1/cosec-identity.schema.json))
on routes targeting a registered service (`lb://`) or carrying metadata `cosec-identity: true`; routes with
`cosec-identity: false` or other URIs without that metadata receive none
([Forwarding the identity](../integration/web.md#forwarding-the-identity)). Client-supplied `CoSec-Identity` headers
are always stripped regardless of these settings, mode or `cosec.enabled`.

| Property | Type | Default | Effect |
|---|---|---|---|
| `cosec.gateway.identity.enabled` | boolean | `true` | Forward verified `CoSec-Identity` to eligible routes. When `false`, client headers are still stripped. |
| `cosec.gateway.identity.claims` | set of attribute names | empty | Principal attributes forwarded as `claims` (for JWTs, keys of the `attributes` claim, not top-level claims): strings ≤ 1024 chars, numbers or booleans; other values fail closed (`500`). |
| `cosec.gateway.identity.max-size` | data size | `6KB` | Larger encoded identities fail closed (`500`) instead of truncating. Kept below the `8KB` reader default for forward-compatible additions (`HttpControlService` uses the same `6KB` bound). Setting above `8KB` logs a startup `WARN`: every downstream service must raise `cosec.pipeline.identity.max-size` to match. |
| `cosec.gateway.identity.forward-authorization` | boolean | `false` | Forward accepted client credentials (`Authorization` header, `cosec.pipeline.api-key-header`, `authorization` query param and `authorization` cookie) downstream. When `false`, all are stripped (other cookies kept). When `true`, forwarded only to identity-eligible routes (`lb://` or `cosec-identity: true`) regardless of `cosec.gateway.identity.enabled`, and only when accepted by the pipeline (rejected tokens are stripped even on public anonymous routes). |

Credentials with no expiry (API keys without `expires-at`) cannot be forwarded; their Permits return `500`.

## Rate limiting

Each limiter call gets 10 % of `cosec.pipeline.timeout`; past it, the rule's `strictFailure` decides
([Computed, not configured](#computed-not-configured)).

Rate-limit rules live in policy documents ([Rate limiting](../policies/rate-limiting.md)). CoSec wires
`ReactiveRedisRateLimiter` when a `ReactiveStringRedisTemplate` bean exists (`cosec-cocache`), otherwise per-instance
`LocalRateLimiter`. Redis counters live under `<cosec.key-prefix>:rate-limiter` ([Redis keys](./storage.md#redis-keys)).
A custom `RateLimiter` bean replaces both.

## Snapshot

`cosec.authorization.snapshot.*`: reading and retaining platform, app and tenant documents
([How instances read documents](./storage.md#how-instances-read-documents)).

| Property | Type | Default | Effect |
|---|---|---|---|
| `cosec.authorization.snapshot.revalidate-interval` | duration | `10s` | Interval between conditional-read revalidation passes over installed documents (never overlapping; a slow pass restarts immediately upon completion). Recovers lost invalidations on the next pass. Must be in `[1s, 5m]` and strictly less than `fail-closed.max-lag` when `fail-closed.tenants` is non-empty, or startup fails. Triggers lag `WARN` at 6× and `ERROR` at 30× ([Computed, not configured](#computed-not-configured); [Storage](./storage.md#what-revalidation-costs-redis)). |
| `cosec.authorization.snapshot.fail-closed.tenants` | set of tenant ids | empty | Tenants refused (`503` `SourceUnavailable`) when the oldest document read for a request exceeds `max-lag` without confirmation, unless a `DENY` matches. `*` applies to all tenants. Other tenants keep deciding on installed documents. |
| `cosec.authorization.snapshot.fail-closed.max-lag` | duration | `30m` | Maximum unconfirmed lag before tenants in `fail-closed.tenants` fail closed. Non-negative. |
| `cosec.authorization.snapshot.prewarm-apps` | list of app ids | empty | App documents loaded at startup after the platform document. Readiness stays down until the platform document and all listed documents are installed; liveness is unaffected. |
| `cosec.authorization.snapshot.prewarm-tenants` | list of tenant ids | empty | Tenant documents loaded at startup, with the same readiness gating. |
| `cosec.authorization.snapshot.prewarm-host-apps` | boolean | `true` | Prewarm and pin apps named by this host (`cosec.authorization.scope.app-id`, plus every gateway route's `cosec-app-id`). Readiness waits until Redis answers present or absent for each. Newly added route apps load off the request path on route refresh. When `false`, these apps load on first request (`prewarm-apps` still applies). |
| `cosec.authorization.snapshot.eviction-check` | `fail`, `warn` | `fail` | Startup action when any Redis node's `maxmemory-policy` is not `noeviction` or `INFO memory` cannot be read. `fail` stops startup; `warn` starts with a `WARN` prefixed `!!!` ([Redis requirements](./storage.md#redis-requirements)). In-memory CoCache always passes. Re-checked every `revalidate-interval`: `cosecSnapshotEviction` health is `DOWN` if Redis may evict, and on unreadable policy is `DOWN` under `fail` or `UP` (`eviction: unknown`) under `warn` ([Troubleshooting](./troubleshooting.md#cosecsnapshoteviction-is-down)). |

## Shadow windows

`cosec.authorization.shadow.*`: data-plane participation in control-plane shadow windows (`cosec-cocache`). See
[Testing changes](../policies/testing.md).

| Property | Type | Default | Effect |
|---|---|---|---|
| `cosec.authorization.shadow.enabled` | boolean | `true` | Re-evaluate sampled requests on staged candidates and report results to Redis. When `false`, traffic is excluded from windows and compile errors do not block windows; instance status is still reported (`shadows: false`) so the store records every reader. |
| `cosec.authorization.shadow.sample-rate` | double (`0`..`1`) | `0.1` | Fraction of requests evaluated against staged candidates off the request path. |
| `cosec.authorization.shadow.instance-id` | string | random UUID | Prefix of this instance's report/status id (`<instance-id>.<suffix>`, with a fresh suffix per process start so restarts never overwrite prior `CANDIDATE_ERROR` reports). Confine via Redis ACL `<instance-id>.*` ([Storage](./storage.md#who-may-write-which-keys)). Allowed chars: letters, digits, `.`, `_`, `-`; others fail startup. |

## Authentication

| Property | Type | Default | Effect |
|---|---|---|---|
| `cosec.authentication.revocation.skew` | duration | `5s` | Allowed issuer clock lead over this instance. Extends subject-revocation cutoffs and tolerates `iat`/`nbf` ahead by this amount; `exp` receives no skew. |
| `cosec.authentication.revocation.fail-closed` | boolean | `false` | Refuse request tokens (`503`) when revocations cannot be read instead of accepting them ([The two documented exceptions](../guide/security-model.md#the-two-documented-exceptions)). Refresh always fails closed. |
| `cosec.authentication.token-cache.enabled` | boolean | `true` | Cache verified tokens from CoSec's own `JwtTokenVerifier` in memory until expiry ([Verified-token cache](../integration/authentication.md#the-verified-token-cache)). Revocation and reserved-attribute checks still run per request. Never applies to custom `TokenVerifier` beans. |
| `cosec.authentication.login.refresh.path` | string | unset | Path where the starter serves `POST` token refresh ([Building a client](../integration/clients.md#what-your-application-serves)). Unset serves none. Policy documents must allow anonymous `POST`. Fails startup on gateways, non-HTTP hosts, with login or JWT off, or with non-plain/non-absolute paths. |
| `cosec.authentication.login.logout.path` | string | unset | Path where the starter serves `POST` logout (`204`). Same constraints as `refresh.path`, and must differ from it. |

## JWT

| Property | Type | Default | Effect |
|---|---|---|---|
| `cosec.jwt.secret` | string | none | **Required** when JWT is enabled. Fails startup if blank or shorter than required UTF-8 bytes: `32` (`hmac256`), `48` (`hmac384`), `64` (`hmac512`) (RFC 7518 §3.2). Store in a secret store. Symmetric HMAC means any holder can sign tokens for any tenant, principal and role; rotation invalidates all old tokens and logs sessions out ([Choosing a deployment](./topologies.md#what-every-topology-shares)). |
| `cosec.jwt.algorithm` | `hmac256`, `hmac384`, `hmac512` | `hmac256` | Signing algorithm; issuers and verifiers must match. |
| `cosec.jwt.token-validity.access` | duration | `10m` | Access token lifetime. |
| `cosec.jwt.token-validity.refresh` | duration | `7d` | Refresh token lifetime (capped by session lifetime). Revocation retention is computed and logged at startup as `max(access, refresh) + cosec.authentication.revocation.skew`, and stored in Redis with an extra `1s` margin. |
| `cosec.jwt.session.lifetime` | duration | `30d` | Absolute session lifetime from login regardless of refreshes ([Sessions](../integration/authentication.md#sessions)); upper bound on how long token-carried role changes wait to apply. |
| `cosec.jwt.session.rotation-leeway` | duration | `30s` | Window after a refresh in which the just-replaced pair receives a current-generation pair instead of revoking the session (covers lost responses and concurrent tabs). Size for client timeout + one retry; reuse is caught on the next refresh after the window. |
| `cosec.jwt.session.memberships-on-refresh` | string | unset | Required when `cosec.authentication.login.refresh.path` is set and no `MembershipRefresh<RefreshTokenCredentials>` bean exists. Must be `from-token` (case-insensitive; any other value fails startup), acknowledging that refreshed tokens carry forward prior memberships until next login (`cosec.jwt.session.lifetime` max). Ignored when a `MembershipRefresh` bean reloads memberships on refresh ([How long a removed role lives](../integration/authentication.md#how-long-a-removed-role-lives)). |

With JWT enabled, startup fails without revocation and session stores (`cosec-cocache`, or custom `TokenStore`,
`RevocationReader` and `TokenFamilyStore` beans). Resource servers verifying another issuer's tokens read the issuer's
revocations ([A service that verifies tokens another service issues](../scenarios/resource-server.md)).

## API keys

| Property | Type | Default | Effect |
|---|---|---|---|
| `cosec.api-key.store` | `memory`, `redis` | `memory` | `memory`: static keys below. `redis`: shared across instances under `<cosec.key-prefix>:api-key` (requires `cosec-cocache`, `StringRedisTemplate`, `ReactiveStringRedisTemplate`). |
| `cosec.api-key.keys[n].*` | list | empty | Keys for `memory` store; ignored when `store=redis`. |

Header: [`cosec.pipeline.api-key-header`](#pipeline). Requires a `MembershipProvider` bean or startup fails
([API keys](../integration/authentication.md#api-keys)). Unknown fields in `cosec.api-key.keys` fail startup.

| Field | Type | Default | Meaning |
|---|---|---|---|
| `id` | string | none | **Required.** Unique key identifier. |
| `hash` | string | none | **Required.** Lowercase 64-hex SHA-256 of the raw key (never store raw keys). Duplicate hashes fail startup. |
| `principal-id` | string | none | **Required.** Principal authenticated by this key. |
| `tenant-id` | string | none | **Required.** Principal's tenant. |
| `app` | string | none | App scope ([Apps](../integration/authentication.md#apps)). Unset declares no app and is rejected by hosts with an `app-id`. |
| `roles` | set | none | Role cap (`role`, `role@space`): limits key to these roles of its principal, with no attached policies or principal bindings (`[]` grants only `Anyone` bindings). Specify either `roles` or `uncapped: true`. |
| `uncapped` | boolean | `false` | `true` grants all memberships of the principal. Exactly one of `roles` or `uncapped: true` is required. |
| `expires-at` | instant | none | Rejects the key after this instant. |
| `enabled` | boolean | `true` | `false` rejects the key. |

## Cache

`cosec.authentication.revocation.cache.*`: local copy settings for `RevokedTokenCache` and `RevokedSubjectCache` (with
JWT + `cosec-cocache`). Snapshot documents are configured under [Snapshot](#snapshot).

| Property | Type | Default | Effect |
|---|---|---|---|
| `cosec.authentication.revocation.cache.*` | [local cache settings](#local-cache-settings) | `local-max-age: 30s` | Local copy of revocation lookups (`RevokedTokenCache`, `RevokedSubjectCache`). `local-max-age` max is `30s` (higher fails startup). Entries exist only for recently seen tokens/principals; misses read Redis on the request path. Entry count is computed as 1/8 of heap ([Computed, not configured](#computed-not-configured), [Sizing a SaaS gateway](./deployment.md#what-a-replica-holds)). |

### Local cache settings

| Property | Type | Default | Effect |
|---|---|---|---|
| `local-max-age` | duration (bare number = seconds) | `30s` | Max local-copy lifetime; bounds staleness if an invalidation message is lost. |

Applies to the local copy only; Redis TTL is set when the revocation is written.

## Audit

| Property | Type | Default | Effect |
|---|---|---|---|
| `cosec.audit.kafka.topic` | string | `cosec-audit` | Kafka topic for decision audit events. |
| `cosec.audit.kafka.delivery` | `best-effort`, `required` | `best-effort` | `required` waits for broker acknowledgement (un-audited Permits return `503`; configure producer `acks=all`). Fails startup if `required` without `cosec-kafka` ([missing module](./troubleshooting.md#startup-fails-on-a-missing-module)). |

## Decision listeners

Decision listeners have no `cosec.observability.listener.*` properties; queue capacity (1/64 of heap across
`BEST_EFFORT` listeners), `REQUIRED` timeout (20 % of `cosec.pipeline.timeout`) and shutdown drain (1/6 of shutdown
phase) are all [computed](#computed-not-configured) ([Decision listeners](./observability.md#decision-listeners)).

## Control plane

`cosec.control.*`, with `cosec-control` and `cosec-cocache` ([Publishing documents](./storage.md#publishing-documents)).

Approvers are checked for revocation at publish: startup fails without a `RevocationReader` bean or CoSec JWT +
`cosec-cocache` (declare `RevocationReader.NONE` only if approver credentials are never revoked).

| Property | Type | Default | Effect |
|---|---|---|---|
| `cosec.control.enabled` | boolean | `true` | Run the control plane when `cosec-control` and `cosec-cocache` are on the classpath. `false` omits control store, snapshot source, change listeners, maintenance and routes, reads documents/candidates read-only ([Who may write which keys](./storage.md#who-may-write-which-keys)), and logs `Control plane off on this instance` (typical data-plane setting in a shared image: `COSEC_CONTROL_ENABLED=false`). Control routes are then decided like any unserved path (`401`/`403`, or `404` if permitted). Other `cosec.control.*` keys remain accepted while off. Strict `true`/`false`; explicit `true` without `cosec-control`, `cosec-cocache`, or in `gateway` mode fails startup. |
| `cosec.control.analysis.route-maps` | string | unset | Comma-separated route map locations (validated like `cosec.authorization.routes.location`). Adds `ROUTES` warnings on changes listing `http:` `DENY` statements and rate-limit rules escaped by mapped routes ([Route maps](../scenarios/route-maps.md)). Unset skips comparison and notes it on affected changes. |
| `cosec.control.app-id` | string | `cosec-control` | App in which control-plane actions are authorized. |
| `cosec.control.service-url` | URI | unset | Control API base URL on a control-plane host's service port (e.g., `http://control:8082/cosec/control/v1`). Wires `HttpControlService` (`cosec-control-http`; missing artifact fails startup) sending `CoSec-Identity` per call ([Changing policies from your code](../integration/checks.md#changing-policies-from-your-code)). Uses default JDK `HttpClient` without client certs; declare a custom `ControlService` bean for mTLS. Fails startup on an instance running the control plane. |
| `cosec.control.http.base-path` | string | `/cosec/control` | Base path for control API routes (served under `{base-path}/v1`). |
| `cosec.control.http.enabled` | boolean | `true` | Serve control API HTTP routes. Set `false` for in-process-only embedded control planes. Strict `true`/`false`. |
| `cosec.control.http.service-port` | int | unset | Dedicated port for direct service callers serving the **service profile**: tenant and app documents (listing, reads, plus `:apply` and `:check` on tenant documents) and non-human change flows for tenant and app documents (check, propose, read, list by document or state, rebase, abandon, shadow, skip-shadow, publish). Platform document, approvals/rejections, rollback, break-glass, queries (`simulate`, `explain`, `analyze`, propagation) and paths outside the control API return `404`. Never widens authorization: every call is decided for the stated principal. WebFlux only; must differ from application and management ports (`0` binds ephemeral port `local.control.service.port`). Requires `only-trusted-callers-can-reach=true` (`only-gateway-can-reach` alone fails startup). Inherits application server settings (`server.ssl.*`, `server.address`, HTTP/2, header/body limits, timeouts, forwarded headers) and drains in-flight requests up to `spring.lifecycle.timeout-per-shutdown-phase` on shutdown. |
| `cosec.control.revisions.max-count` | int | `50` | Recent revisions always retained per document (revisions referenced by open changes are also retained). Also caps open changes per document (checked pre-write) and drives revision/open-change byte budgets. |
| `cosec.control.revisions.min-age` | duration | `7d` | Minimum age before revisions beyond `max-count` are reclaimed, subject to per-document byte (`max-count × 8 MB`) and index (`26,214` beyond `max-count`) caps. |
| `cosec.control.changes.expire-after` | duration | `7d` | Open change expiry after proposal; must be positive (`0` fails startup). |
| `cosec.control.approval.expire-after` | duration | `72h` | Approval validity; must be positive and ≤ token revocation retention (`max(access, refresh) + skew`), or startup fails. |
| `cosec.control.approval.four-eyes` | boolean | `false` | Analyze changes proposed by a platform principal holding `cosec:approve` (trust root) as well; unprovably contained changes then require a second platform approver. Escalating changes always require one. |
| `cosec.control.break-glass.max-duration` | duration | `4h` | Max break-glass binding duration; must be in `(0, 24h]` or startup fails. |
| `cosec.control.shadow.min-duration` | duration | `15m` | Earliest a shadow window closes once `min-samples` is met. Also drives control-plane check cadence (`min-duration / 15`) and data-plane report cadence (`min(10s, min-duration / 5)`, min `1s`, when configured on data-plane instances; [Computed, not configured](#computed-not-configured)). |
| `cosec.control.shadow.min-samples` | long | `1000` | Compared samples needed to close before `max-duration`. `0` allows time-only closure with zero samples and logs a startup `WARN`. |
| `cosec.control.shadow.max-duration` | duration | `24h` | Maximum window age before closing with insufficient samples (requires publisher acknowledgement). Must be ≥ `min-duration`. |
| `cosec.control.audit.kafka.enabled` | boolean | `true` | Kafka change listener (`cosec-kafka` + `KafkaOperations` bean). |
| `cosec.control.audit.kafka.topic` | string | `cosec-control-audit` | Kafka topic for control-plane change events. |
| `cosec.control.audit.kafka.delivery` | `best-effort`, `required` | `best-effort` | `required` waits for broker acknowledgement on publish and break-glass; fails startup if `required` and no Kafka change listener can be created. |

## Ids

`cosec.cosid.*`, with `cosec-cosid` and CosId 5 ([Ids](../architecture/extending.md#ids)).

| Property | Type | Default | Effect |
|---|---|---|---|
| `cosec.cosid.generator` | string | `default` | CosId generator used for request, decision event, token and change ids. Generated ids must be 1–64 chars of `A-Z a-z 0-9 . _ -`. Fails startup if set without `cosec-cosid`, without a `CosIdRuntime` bean, or alongside a custom `IdGenerator` bean ([Troubleshooting](./troubleshooting.md#startup-fails-on-a-missing-module)). |

## Social login

`cosec.authentication.login.social.registration.<name>.*` configures one OAuth provider per `<name>`:

```yaml
cosec:
  authentication:
    login:
      social:
        registration:
          github:
            type: github           # a JustAuth AuthDefaultSource
            client-id: ${GITHUB_CLIENT_ID}
            client-secret: ${GITHUB_CLIENT_SECRET}
            redirect-uri: https://app.example.com/oauth/github/callback
```

Required fields: `type` (JustAuth `AuthDefaultSource`) and `client-id`. Optional fields map 1:1 to JustAuth
`AuthConfig`: `client-secret`, `redirect-uri`, `alipay-public-key`, `union-id`, `stack-overflow-key`, `agent-id`,
`usertype`, `domain-prefix`, `http-config`, `ignore-check-state`, `scopes`, `device-id`, `client-os-type`, `pack-id`,
`pkce`, `auth-server-id`, `ignore-check-redirect-uri`, `tenant-id`, `kid`, `team-id`, `login-type` (default
`CorpApp`), `lang` (default `zh`), `ding-talk-org-type`, `ding-talk-corp-id`, `ding-talk-exclusive-login`,
`ding-talk-exclusive-corp-id`. Booleans default to `false`, others to none.

- `ignore-check-state: true` fails startup (state guards against forged callbacks).
- `ignore-check-redirect-uri: true` starts with a `WARN` naming the registration (disables JustAuth's http/https check
  on the configured `redirect-uri`, needed for custom schemes).
- Any unknown field (e.g., `pcke`) fails startup.
- OAuth states are stored in Redis via `StringRedisTemplate` and `cosec-cocache` (`SocialStateStore`).

## CoCache properties that affect CoSec

With `cosec-cocache`, CoSec builds its caches through CoCache 8's `CoCacheFactory`; see
[CoCache configuration](https://cocache.ahoo.me/guide/configuration) for the full list. Every CoCache duration requires
a unit (`2s`, `10m`); bare numbers fail startup.

| Property | Effect on CoSec |
|---|---|
| `cocache.backend` | `redis` (default) or `memory`. `memory` shares nothing across instances, skips Redis eviction failures and starts empty: local dev and tests only. |
| `cocache.defaults.cache.*`, `cocache.defaults.store.*` | Fill only fields left undeclared by a cache spec. All CoSec caches are `store`s and declare their required fields ([Precedence](#precedence)). |
| `cocache.overrides.cache.*`, `cocache.overrides.store.*` | Tighten staleness (`local-max-age`, `absent-ttl`) and `read-failure` across caches, except locked fields. |
| `cocache.caches.[<CacheName>].*` | Per-cache policy. Setting a CoSec-locked field fails startup ([Precedence](#precedence)); unknown or inapplicable keys fail unless `cocache.caches-validation: warn` ([Troubleshooting](./troubleshooting.md#startup-fails-on-a-locked-cache-setting)). Unused CoSec cache names (e.g., control caches on a data-plane host) are accepted. Any `cocache.caches.MembershipCache.*` fails startup and points to `cosec.authorization.membership.ttl`. |
| `cocache.key-prefix` | Ignored; CoSec locks [`cosec.key-prefix`](#key-prefix). |
| `cocache.redis.command-timeout` | Per-command Redis timeout (`2s` default). Timed-out snapshot reads count as failed reads ([When Redis is unavailable](./storage.md#when-redis-is-unavailable)). |
| `cocache.redis.channel-mode` | `pubsub` or `sharded` invalidation; must match across all instances and the control plane. |
| `cocache.redis.assume-maxmemory-policy` | Policy assumed by CoCache's eviction check when `INFO memory` is unreadable. CoCache refuses `allkeys-*` and unreadable policies without this set; `cosec.authorization.snapshot.eviction-check=warn` does not override CoCache ([Redis requirements](./storage.md#redis-requirements)). |
| `cocache.redis.store-eviction-check` | CoCache's action for `volatile-*` with finite-TTL stores (shadow caches, plus revocation tables once touched): `warn` (default), `fail` or `off`. CoSec's own startup check requires `noeviction` regardless ([Redis requirements](./storage.md#redis-requirements)). |
| `cocache.redis.store-eviction-check-interval` | CoCache's re-check cadence for logs and `storeEviction` health. CoSec re-checks independently every `revalidate-interval` for `cosecSnapshotEviction`. |
| `spring.data.redis.*` | Redis connection used by CoCache, the Redis rate limiter and the Redis API key store. |

## Precedence

Each CoSec cache is assembled field by field by CoCache's layers (later wins):

1. CoCache type default (`store`: no `ttl`, `local-max-age` `30s`; `cache`: `ttl` `1h`)
2. `cocache.defaults.cache.*` or `cocache.defaults.store.*` (only undeclared fields)
3. CoSec's declaration (`PolicySnapshotCache` `local-max-age` = `3 × revalidate-interval`; revocation tables from `cosec.authentication.revocation.cache.*`)
4. Application `CacheSpecCustomizer` beans
5. `cocache.overrides.*` (tightening only)
6. `cocache.caches.[<CacheName>].*`
7. CoSec's constraints (applied last, even after `unlock`)

Declared CoSec values always beat `cocache.defaults.*`, even when equal to CoCache's default (`30s`).
`cocache.caches.[<CacheName>].*` beats `cosec.authentication.revocation.cache.*`. Locked fields fail startup if set in
`cocache.caches` (unless listed in `unlock`) or modified by a customizer; constrained fields cannot be altered even
with `unlock`:

| Cache | Locked | Constrained | Why |
|---|---|---|---|
| `PolicySnapshotCache`, `RevisionRecordCache`, `RevisionIndexCache`, `ControlLeaseCache`, `ControlListCache`, `ControlAppListCache`, `ChangeRequestCache`, `StageCache`, `CandidateCache` | `ttl`, `unknown-read` (plus `local-max-age` on `PolicySnapshotCache`) | `ttl`: forever; `unknown-read: throw` | Redis is the store of record ([Storage](./storage.md#redis-is-the-store-of-record)): expiry or treating failed reads as absent would silently drop policies and `DENY` statements. As `Store`s, unreadable entries are never reclaimed and failed deletes throw immediately. |
| `ReferenceIndexCache`, `ControlDocumentSetCache`, `ControlChangeSetCache`, `CandidateStagedCache` (control-plane sets of record) | `ttl`, `local-max-age`, `degraded-local-max-age` | `ttl`: forever; both local max ages `1ns` | Store-of-record sets must never answer from a stale local copy (a stale back-reference read could allow an unsafe delete). `1ns` ensures CoCache's millisecond expiry never serves a cached copy; failed `SetStore` reads always throw. |
| `ShadowReportCache`, `ShadowReporterCache`, `InstanceStatusCache`, `InstanceResidentCache`, `InstanceIndexCache` | `unknown-read`, `ttl` (plus `ttl-jitter` on `InstanceStatusCache` and `InstanceResidentCache`) | `unknown-read: throw`; `ttl`: `8d` (reports, reporters, instance index) or `1h` with `ttl-jitter: 0` (statuses, resident records) | Outages must not read as "no samples" or "no instances". Reports outlive windows; status keys live `1h` (live window `1m`) and resident records live `1h` with exact, unjittered TTLs. |
| `TokenFamilyCache` | `unknown-read` | `unknown-read: throw` | Unreadable sessions fail refresh closed (`503`), never as absent; each entry carries its session's remaining TTL. |
| `RevokedTokenCache`, `RevokedSubjectCache` | `read-timeout`, `unknown-read`, `absent-ttl`, `local-maximum-size` (plus verified `local-max-age ≤ 30s`) | `read-timeout`: command timeout; `unknown-read: throw`; `absent-ttl: 30s` | Caps stale "not revoked" and local revocation answers at `30s` after a lost invalidation; never reclaims unreadable revocations; failed reads stay unknown so refresh never issues on errors; prevents layers from shortening read timeout and widening fail-open verification (`cosec.authentication.revocation.fail-closed`). |
| Every CoSec cache | key prefix, namespace, key encoder, codec, key filter, `ttl` function, data source, `read-only` | — | Preserves shared Redis key layout and data-plane read-only vs control-plane read-write enforcement. |

**Next:** where the documents live and how instances read them, in [Storage and caching](./storage.md).
