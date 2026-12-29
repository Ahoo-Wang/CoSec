---
title: "Storage and Caching"
description: "Where the platform, app and tenant documents live, how instances read them, what happens when Redis fails, and how to publish and roll back."
---

# Storage and Caching

For operators running CoSec in production. This guide explains where authorization documents live, every Redis key
CoSec uses, how instances read and cache documents, how CoSec behaves when Redis is unavailable, and how to publish,
version, roll back, and recover documents. For every `cosec.*` property and default, see
[Configuration](./configuration.md#snapshot); for document syntax, see [Policy language](../policies/language.md).

## Choosing a store

Every decision reads three kinds of documents: the platform document (required by every request), plus the app and
tenant documents of the request's scope. The pipeline reads them through `SnapshotDocumentStore`.

| Store | Module | Use it when |
|---|---|---|
| Redis, through [CoCache](https://cocache.ahoo.me) | `cosec-cocache` | Production. Multiple instances share documents and the control plane publishes changes at runtime. The rest of this guide covers this store. |
| `InMemorySnapshotDocumentStore` | `cosec-spi` | Tests and local development. Created empty by the starter when `cosec-cocache` is absent; populate via `put`. |
| Custom `SnapshotDocumentStore` bean (without `cosec-cocache`) | your code | Documents live in another backing store. Every method must be non-blocking ([Extending](../architecture/extending.md)). |

Until a platform document is stored, every request answers `503` `unavailable` and instances report not ready
([The first documents](#the-first-documents)).

## Redis

With `cosec-cocache`, Redis holds policy documents, control-plane state, revoked tokens, refresh-token families,
API keys (when `cosec.api-key.store=redis`), shadow-window reports, rate-limit counters, and social sign-in states.
Each instance keeps an in-process local copy through CoCache.

### Redis is the store of record

Documents and control-plane records have no backing database or loader behind Redis. Because Redis holds the only
copy, they are CoCache `Store`s with three invariants that CoSec locks and constrains over any CoCache customizer or
`cocache.*` property ([Precedence](./configuration.md#precedence)):

- **Nothing expires.** Documents and control-plane records have no TTL; expiry would silently drop a document and its
  `DENY` statements.
- **A failed read is a failure.** A Redis error never degrades to "no document"
  ([When Redis is unavailable](#when-redis-is-unavailable)).
- **Unreadable values stay in Redis.** A value CoSec cannot decode fails the read and is never reclaimed (deleted),
  because deleting it would destroy the only copy. Write documents only through the control plane or `cosec-migrate`
  ([Publishing documents](#publishing-documents)).

**What a CoCache customizer can still adjust.** CoSec locks every setting that determines cache contents: key prefix,
namespace, key encoding, codec, data source, key filter, per-entry lifetime, and read-only mode
([Precedence](./configuration.md#precedence)). Specifically:

- **Revocation tables** lock `unknown-read: throw`, `absent-ttl` (30 s), and `read-timeout` to the store's full
  `cocache.redis.command-timeout` (2 s). `local-max-age` is capped at 30 s — raising it above 30 s via
  `cosec.authentication.revocation.cache.local-max-age`, `cocache.*`, or a customizer fails startup; tightening it is
  allowed. CoSec's revocation reader enforces a shorter per-read budget (30 % of the authentication timeout, 300 ms at
  default) within the authentication timeout (20 % of `cosec.pipeline.timeout`, 1 s at default), so a hanging Redis
  treats token verification as unreadable rather than failing every authenticated request with `503`.
- **Timed-out revocation reads** stay pending on CoCache's Lettuce client until `cocache.redis.command-timeout` (2 s).
  When Redis is disconnected, the client rejects commands immediately; while connected to a hanging Redis, pending
  commands are unbounded by count (up to cache-miss rate × command timeout). Local "not revoked" entries last up to
  30 s, avoiding repeated commands for recently checked tokens.
- **Shadow caches** keep their declared lifetimes and throw on failed reads.
- **Application-tunable policy** remains available through customizers and `cocache.*`: local cache size and
  `expireAfterAccess` on every cache, `local-max-age` on caches other than the snapshot store and revocation tables,
  and `read-timeout` on caches other than the revocation tables (after which a store-of-record read fails closed).
- **Memberships** are not stored in CoCache: each instance caches its `MembershipLoader` results in local memory for
  [`cosec.authorization.membership.ttl`](./configuration.md#authorization). A longer TTL keeps a removed role active
  longer if an invalidation message is missed.

### Redis keys

`<s>` is [`cosec.key-prefix`](./configuration.md#key-prefix) (`cosec` by default, never containing `:`), so no
deployment's keyspace nests inside another's. `<doc>` is `platform`, `app:<appId>`, or `tenant:<tenantId>` (app and
tenant ids never contain `:` or `/`).

| Key | Written by | Contents |
|---|---|---|
| `<s>:snapshot:<doc>` | control plane, `cosec-migrate` | Document head enforced by every instance: full JSON document including `schema`, `revision`, and `publishedAt` |
| `<s>:control:revision:<doc>:<digest>` | control plane, `cosec-migrate` | Full revision record addressed by content digest (`SHA-256:<64 hex>`) |
| `<s>:control:revisions:<doc>` | control plane, `cosec-migrate` | Revision index, pending deletions removed from the index, and forward reference records awaiting settlement |
| `<s>:control:refs:<doc>:<policyId>` | control plane, `cosec-migrate` | Back-reference `SetStore` with members `<referrer>@<revision>` (suffixed `#own` when a tenant defines the same policy id). A publish adds new references and settlement removes only its forward record, so tenant publish writes do not scale with referrer count and late removals never drop newer revisions. Legacy non-set values fail closed until [`cosec-migrate repair-references`](./upgrading.md#repair-the-back-reference-index) converts and reconciles them |
| `<s>:control:lease:<name>` | control plane, `cosec-migrate` | Maintenance lease (`reclaim:<doc>`, `reclaim-pass`, `shadow-windows`, `repair-references`); expires per write, deleted conditionally while still held; re-acquiring extends for a full duration |
| `<s>:control:documents:all` | control plane, `cosec-migrate` | Set of all documents with revisions, scanned by maintenance passes and `repair-references` |
| `<s>:control:changes:doc:<doc>`, `<s>:control:changes:state:<STATE>`, `<s>:control:changes:kept` | control plane, `cosec-migrate` | Open-change sets: open change ids per document, `<doc>#<changeId>@<digest>` per non-final state, and the `kept` marker. Writes add the new digest member before writing the record and remove the replaced member afterwards (plus the doc id once final), so late removals never erase a change that re-entered a state. Stale members from crashes or lost CAS writes are ignored on listing and pruned immediately once final, or after one reclaim pass (1 h) otherwise. Trusted only when `kept` exists and `<s>:control:list:open-changes` is absent; otherwise reclamation pauses and `GET /changes` answers `503` |
| `<s>:control:list:open-changes`, `<s>:control:list:documents` | legacy control store | Legacy single-value document and open-change lists. While `list:documents` exists, startup logs an `ERROR` and `cosecControlStoreFormat` reports `DOWN`; while `list:open-changes` exists, open-change sets are untrusted. Run `cosec-migrate repair-references` after stopping any legacy control-plane instance to convert and remove them |
| `<s>:control:apps:all` | control plane, `cosec-migrate` | Known app documents and a `complete` flag read by tenant grant analysis ([Publishing through the control plane](#publishing-through-the-control-plane)) |
| `<s>:control:changes:ended:<doc>` | control plane | Set of ended changes (`<endEpochMillis>#<changeId>`), added before writing the record so reads take the latest timestamp. Bounded to `cosec.control.revisions.max-count`: ending a change evicts the oldest beyond that cap (record and members) regardless of age; reclamation removes entries older than `min-age` whose published revision is no longer retained |
| `<s>:control:change:<changeId>` | control plane | Change request record; retained after ending only while listed in `<s>:control:changes:ended:<doc>` |
| `<s>:control:stage:<doc>` | control plane | Document staging slot naming the change currently shadowing it |
| `<s>:candidate:<doc>` | control plane | Staged candidate during a shadow window (window id, base revision, candidate document); conditionally removed by its owning change |
| `<s>:candidate-staged:all` | control plane | Staged candidate set: `<doc>/<window>` members (added before candidate write, removed after withdrawal) plus `.kept` marker, no TTL. The shadow pass withdraws orphaned candidates and drops missing members after two consecutive passes. Data-plane instances read it from Redis every report interval ([10 s](./configuration.md#computed-not-configured)) and cache it in memory: when `.kept` is present, requests only sample listed documents (zero shadow overhead with no open windows); when absent or unreadable, instances fall back to per-key candidate reads and never treat an unreadable list as empty. A one-interval lag costs samples at most, never cross-window contamination |
| `<s>:shadow:report:<window>:<instance>` | data-plane `<instance>` only | Cumulative shadow report for one window; replaced on each write, stops after candidate withdrawal; 8-day TTL |
| `<s>:shadow:reporters:<window>` | every data-plane instance | Instance ids that reported on `<window>`; 8-day TTL |
| `<s>:shadow:status:<instance>` | every CoSec process with `cosec-cocache` | Compact liveness and version record (`release`, optional compiled shadow `windows`, and `shadows: false` when not shadowing); ~20 B per listed window. Expires exactly 1 h after last write (no jitter): readers of the store (`GET /instances`) have a status within 1 h, while shadow windows and `propagation` treat an instance as live within 1 min. An undecodable status does not fail reads: it counts as live (acknowledging no windows) for 1 min based on remaining TTL and as a reader until expiry |
| `<s>:shadow:resident:<instance>` | data-plane `<instance>` only | Resident documents and their revisions read by `propagation` (~0.4–0.9 MB for 16,384 tenants). Written before status on resident changes and at least every 30 min; expires exactly 1 h after last write (no jitter); failed writes retry every report interval |
| `<s>:shadow:instances:all` | every data-plane instance | Active instance index with registration timestamps; refreshed on startup and hourly, dropping entries older than 3 h; 8-day TTL |
| `<s>:token:revoked:<tokenId>` | `TokenRevoker` (logout) via `TokenStore.revoke` | `true` for a revoked `jti`; expires after `max(access, refresh) + cosec.authentication.revocation.skew + 1s`. Always revoke through `TokenRevoker`, not directly via the store |
| `<s>:token:family:<sid>` | login, refresh, logout | Session token family (principal, login/end times, generation, revoked flag), a few hundred bytes per live session. TTL is the shorter of remaining `cosec.jwt.session.lifetime` and `cosec.jwt.token-validity.refresh` (7 d); revoked families stay marked for the same duration. At most 64 sessions per principal per tenant (the 65th deletes the earliest). Never read on normal API requests |
| `<s>:token:sessions:<n>:<tenant>:<principal>` | login, tenant switch | Sorted set of session ids by start time (`<n>` = tenant id length) enforcing the 64-session cap (~30 B/member); written before the family key and expires with the longest counted session |
| `<s>:token:subject:revoked:<n>:<tenantId>:<principalId>` | `TokenStore.revokeSubject` | `issuedBefore` epoch milliseconds (`<n>` = tenant id length); expires `max(access, refresh) + cosec.authentication.revocation.skew + 1s` past `issuedBefore` |
| `<s>:inv:membership` (channel only) | `CoCacheMembershipProvider.invalidate` | Pub/sub frames naming principals whose in-process memberships changed; no membership records are stored in Redis |
| `<s>:api-key:<sha256>` | `RedisApiKeyStore` | API key JSON (`"format": 3`) keyed by SHA-256 of the key; 7.x keys are refused until `cosec-migrate api-keys` converts them |
| `<s>:rate-limiter:<ruleId>:<bucket>` | Redis rate limiter | Hash of current/previous window counts; expires after 2 windows. Rules keyed on client-chosen inputs with long windows let clients allocate memory ([Rate limiting](../policies/rate-limiting.md#counting-and-backends)) |
| `<s>:oauth:state:<state>` | social login | In-progress OAuth `state` managed by JustAuth via `StringRedisTemplate` (blocking); 3-min TTL |
| `<s>:oauth:binding:<state>` | social login | SHA-256 of the browser binding, written and atomically consumed (`GETDEL`) by `cosec-cocache`'s non-blocking client; 3-min TTL |
| `<s>:oauth:binding:!count` | social login | Hash counting sign-ins started in the last two 3-min windows using Redis `TIME`; expires after 2 windows |

**Bounding anonymous social sign-in memory.** Anyone can initiate a social sign-in, writing two `oauth` keys for 3 min
into a `noeviction` Redis. CoSec caps concurrent sign-ins at 1/64 of Redis's reported memory (`maxmemory`, falling back
to `total_system_memory`, read once at startup via `INFO memory`) at 512 B per sign-in (32,768 concurrent starts on a
1 GiB Redis). Past the bound, new starts are refused without writing. If Redis reports neither metric, the cap defaults
to 100,000 (~50 MB) with a `WARN`. Rate-limit the social sign-in start route at the edge as well.

- **Frozen 8.x key layout.** Key derivations, Lua script fields/windowing (rate limits, session index, social counts),
  legacy bare list shapes (`<s>:control:list:*`), and invalidation channels are frozen across 8.x so mixed adjacent
  minor versions share one Redis safely during rolling upgrades. Any future layout change moves to a new key space.
- **Prefix isolation.** Sharing one Redis across deployments requires distinct `cosec.key-prefix` values so API keys,
  revocations, documents, and rate limits never collide.
- **CoCache channels.** Every key except rate-limit counters, API keys, and OAuth states is a CoCache 8 entry split at
  the last `:` before the entry id (`{keyPrefix}inv:{namespace}`): `<s>:inv:snapshot`, `<s>:inv:candidate`,
  `<s>:control:inv:revision`, `<s>:control:inv:refs`, `<s>:control:inv:documents`, `<s>:shadow:inv:report`,
  `<s>:token:inv:revoked`, `<s>:token:subject:inv:revoked`, and `<s>:inv:membership`. Channels share the key prefix, so
  `<s>:control:*` covers both control keys and channels.
- **SetStore invalidations.** Back-references and document/change sets keep no local copy — reads always query Redis,
  and each member add/remove emits one command and one invalidation frame on `<s>:control:inv:refs` or
  `<s>:control:inv:documents` (subscribed only by control-plane processes).

### When a reader does not know a record's format {#record-formats}

Most stored records carry `"format": <n>` (absent implies format 1) so mixed-version readers handle newer or older
records predictably:

- Within a known format, readers ignore unknown members unless listed in `crit` (a list of must-understand member paths
  from the root, e.g., `root`, `approval.covers`).
- An unknown `crit` member or a higher format number refuses that record without reading or rewriting it; other records
  continue unaffected.
- Optional members added in a minor release may be dropped when an older instance rewrites the record; any member whose
  omission would widen access is added to `crit` so older instances refuse the record instead.
- Format numbers only increment on major versions (within 8.x, sessions use at most format 2 and all other records
  format 1; current 8.x writers emit no `crit`).
- Refusals increment `cosec.stored.refused` (`later` vs `malformed`). A newer-format control or shadow record returns
  `503` without detail (never `500`) and logs the reason
  ([Troubleshooting](./troubleshooting.md#a-record-a-later-version-wrote)). Decision inputs remain strictly validated.

| Record | Format | Unknown member | Unreadable value |
|---|---|---|---|
| Policy document (head & revision) | `schema: 2` | refused | fails closed (`503` for requests needing it) |
| Change request (`control:change:<id>`) | `format: 1` | ignored unless in `crit` | `GET /changes/{id}` answers `503`; pauses revision reclamation while open |
| Staging slot (`control:stage:<doc>`) | `format: 1` | ignored unless in `crit` | staging fails (`500`) until readable |
| Revision index (`control:revisions:<doc>`) | `format: 1` | ignored unless in `crit` | publishes and history fail (`500`) |
| App list (`control:apps:all`) | `format: 1` | ignored unless in `crit` | untrusted; grants over unknown apps require approval |
| Back-reference member (`control:refs:*`) | member grammar | refused | set unreadable; dependent check fails closed |
| Staged-list member (`candidate-staged:all`) | member grammar | skipped | skipped |
| Staged candidate (`candidate:<doc>`) | `format: 1` | ignored unless in `crit` | instance skips it and reports nothing; window cannot pass |
| Shadow report (`shadow:report:<window>:<instance>`) | `format: 1` | ignored unless in `crit` | window inspection answers `503` until readable or rewritten |
| Window reporters (`shadow:reporters:<window>`) | `format: 1` | ignored unless in `crit` | window cannot be evaluated until rewritten |
| Instance status & index (`shadow:status:*`) | `format: 1` with `formatLevel` and optional `release` | ignored unless in `crit` | `propagation` unreadable; publishing does not wait; no shadow window passes until readable |
| Session (`token:family:<id>`) | `format: 1` (`format: 2` for tenant-switch sessions with `root`) | ignored unless in `crit` (then refused) | refresh, logout, or switch answers `503` and keeps the session |
| API key (`api-key:*`) | `format: 3` | refused | key refused |
| Revocations, leases, rate-limit counters | scalar | not applicable | per key table above |

### Redis requirements

- **Persistence and backups.** Enable AOF with at least `appendfsync everysec` (or managed equivalent) on persistent
  storage — CoSec does not inspect `INFO persistence`. Restarting an unpersisted Redis wipes all documents (`503` until
  republished), sessions, and revocations (revoked tokens become accepted again until access-token expiry). Back up
  `<s>:*` regularly, export document heads via `GET /documents/<doc>` ([Testing policies](../policies/testing.md#the-control-plane)),
  and test restores by starting an instance against the restored Redis and running
  [`cosec-migrate verify-chain`](./upgrading.md#verify-the-revision-chains). After any restore, republish subsequent
  changes and re-revoke tokens revoked after the backup.
- **Replication, failover, and `min-replicas-to-write`.** Run a replica with automatic failover (Sentinel, managed HA,
  or Redis Cluster). Because replication is asynchronous and the control plane does not wait for replicas, failover can
  drop recently acknowledged head writes or revocations. Set `min-replicas-to-write 1` (and `min-replicas-max-lag`) so
  an isolated primary refuses writes. On a single primary, losing both head and index leaves only data-plane
  `cosec.snapshot.regressions` (`ERROR` log `regressed from revision <a> to <b>`) as evidence; in Redis Cluster, where
  head and index sit in different slots, losing the head leaves the index ahead — reclamation or history repair detects
  this, logs `ERROR`, increments `cosec.control.revisions.lost`, and emits `HEAD_LOST` to change listeners
  ([Troubleshooting](./troubleshooting.md#a-published-revision-is-no-longer-the-head)). After failover, verify changed
  heads, run `verify-chain`, and re-revoke affected tokens.
- **One prefix per environment.** [`cosec.key-prefix`](./configuration.md#key-prefix) is the only isolation between
  deployments sharing a Redis; reusing a prefix silently shares documents, revocations, and control state.
- **`maxmemory-policy noeviction` on every node.** Dedicated Redis is recommended; if shared, every user shares
  `noeviction` and sizing. Under `allkeys-*`, Redis can evict an app or tenant document; new loaders read it as absent
  and silently drop its `DENY` statements. Under `volatile-*`, Redis can evict revocations before expiry, re-accepting
  revoked tokens.
- **Startup and runtime eviction checks.** At startup, both CoSec and CoCache read `maxmemory-policy` from `INFO memory`
  on every node (retrying transient timeouts/disconnects up to 5 times, never retrying denied `INFO`):
  - CoSec fails startup if any node is not `noeviction`, `INFO` fails/is denied, or the backend is opaque. Where
    managed Redis denies `INFO` after you configure `noeviction`, set both
    [`cosec.authorization.snapshot.eviction-check=warn`](./configuration.md#snapshot) (logs a `WARN` starting with `!!!`)
    and [`cocache.redis.assume-maxmemory-policy=noeviction`](./configuration.md#cocache-properties-that-affect-cosec)
    (CoCache rejects `allkeys-*` and unreadable `INFO` regardless of `eviction-check`; CoSec's check is what rejects
    `volatile-*` before revocation entries exist).
  - At runtime, CoSec re-checks every `revalidate-interval` on a dedicated thread so `CONFIG SET` changes or misconfigured
    failover nodes are caught. Any evicting node marks `cosecSnapshotEviction` `DOWN` (with an `eviction` detail) and
    logs `ERROR` under both `fail` and `warn` ([Troubleshooting](./troubleshooting.md#cosecsnapshoteviction-is-down)).
    Unreadable policies report `DOWN` under `fail` and `UP` (`eviction: unknown`) under `warn`. Requests continue on
    installed documents; keep `cosecSnapshotEviction` out of readiness probes (alert on it instead).
- **Primary reads only.** CoCache connects directly to primaries from `spring.data.redis.*` without `ReadFrom`. The
  Lettuce client behind `@Primary` `StringRedisTemplate` / `ReactiveStringRedisTemplate` (API keys, rate limiter, OAuth
  states) must also read from primaries: any non-upstream `ReadFrom` fails startup
  ([Troubleshooting](./troubleshooting.md#startup-fails-because-redis-is-read-from-replicas)). Configure non-Lettuce
  factories (such as Jedis) to read from primaries manually.
- **Redis client and ACL commands.** CoCache builds its own Lettuce client from `spring.data.redis.*`; see
  [CoCache's ACL documentation](https://cocache.ahoo.me/operations/#acl) for supported versions, topologies, and
  required commands (including `+info`). Allow channels `&<s>:*` (or each `&{keyPrefix}inv:*`). With
  `cocache.redis.channel-mode: pubsub`, also allow CoCache's probe `~cocache:!probe:*` and `&cocache:!probe:*`;
  missing channel permissions fail startup immediately with the required pattern.

### How much one document stores {#how-much-one-document-stores}

The control plane derives per-document Redis upper bounds solely from `cosec.control.revisions.max-count` (default 50)
and the fixed 8 MiB document cap:

| Records | Worst-case bound (defaults) | Derivation |
|---|---|---|
| Revisions | 400 MB | `max-count` × 8 MiB (oldest evicted past cap; [Revisions, history and rollback](#revisions-history-and-rollback)) |
| Open changes | 400 MB | `max-count` × 8 MiB; further proposals return `409` `OPEN_LIMIT` |
| Ended changes | 900 MB | `max-count` × up to 18 MB (10 MB max request body + one document's worth of findings/escalations) |
| Revision index | 8 MB | 1 × document cap |

That worst-case ceiling is ~1.7 GB per document (multiplied by tenant count, plus platform and apps) — the upper bound
an adversarial tenant admin could reach by repeatedly proposing and publishing max-size changes, not typical usage.
Lowering `max-count` scales all three bounded categories proportionally. Monitor `used_memory`: under `noeviction`, a
full Redis rejects all writes, including data-plane writes. The startup log line `CoSec derived, not configured` prints
these bounds for your host's settings.

### Who may write which keys

Only the control plane (and `cosec-migrate`) writes documents and control records. Key families that affect
authorization decisions must be restricted via Redis ACLs to the processes that own them:

| Keys | Data-plane instance needs | Writer | Write impact |
|---|---|---|---|
| `<s>:snapshot:*`, `<s>:candidate:*`, `<s>:candidate-staged:*` | read (`%R~`) | control plane | alters every decision; never grant to data-plane credentials |
| `<s>:control:*` | none | control plane | alters documents and history; never grant to data-plane credentials |
| `<s>:shadow:*` | own report, status, resident keys + shared lists | each instance | misreports a window (can hold it open, never pass it) |
| `<s>:api-key:*` | read (`%R~`) unless issuing keys | API key issuer (`RedisApiKeyStore`) | **grants**: records hold principal, tenant, app, and roles |
| `<s>:token:*` | read/write where JWT is on | login, refresh, logout, `TokenRevoker` | **grants**: deleting revocations or altering families extends revoked tokens/sessions |
| `<s>:rate-limiter:*` | read/write with Redis rate limiter | each instance (Lua) | resets/exhausts buckets (`429` or lifted limits; never grants access) |
| `<s>:oauth:state:*`, `<s>:oauth:binding:*` | read/write only on social-login hosts | social login | forges/drops in-progress sign-ins (browser binding still verified) |
| `&<s>:*` (channels) | publish & subscribe | every instance | triggers re-reads from Redis (frames carry keys only, never values) |

Enforcing this split with Redis ACLs:

- **Instance status writes.** Every process with `cosec-cocache` (including gateways without shadowing, the
  control-plane host, and gateway-mode IAM services with JWT) writes its own `<s>:shadow:status:<instance>`,
  `<s>:shadow:resident:<instance>`, and `<s>:shadow:instances:*`. Missing permissions do not stop traffic: the process
  logs one `ERROR`, increments `cosec.instance.status.failed`, and reports `failingSince` on `cosecInstanceStatus`, but
  becomes invisible to `GET /instances` and `propagation`.
- **Read-only data-plane credentials.** Instances without the control plane (no `cosec-control` on the classpath, or
  `COSEC_CONTROL_ENABLED=false` on a shared image) open snapshot and candidate stores read-only via `EVALSHA_RO`
  (Redis 7.0+). Attempting to override `cocache.caches.PolicySnapshotCache.read-only` or
  `cocache.caches.CandidateCache.read-only` fails startup. Starting a control-plane process with a read-only user fails
  at startup (`Redis denied publishing to the invalidation channel[<s>:inv:snapshot]`).
- **Channel publishing safety.** Data-plane users publish on `&<s>:*` for shadow invalidations (Redis ACLs cannot grant
  subscribe without publish on a pattern). A leaked data-plane credential can publish invalidation frames on snapshot
  channels, which only triggers coalesced re-reads (at most one in flight and one queued per document) against the
  read-only store of record — never a forged decision.
- **Control-plane credentials.** Grant access to all keys under `<s>:` plus the set-script commands listed in
  [CoCache's ACL docs](https://cocache.ahoo.me/operations/#acl).
- **Per-instance isolation.** To confine each pod to its own shadow keys, give each instance a dedicated Redis user
  scoped to `<s>:shadow:report:*:<instance>`, `<s>:shadow:status:<instance>`, and `<s>:shadow:resident:<instance>`, and
  set [`cosec.authorization.shadow.instance-id`](./configuration.md#shadow-windows). Shared sets
  (`<s>:shadow:reporters:*`, `<s>:shadow:instances:*`) are written via Lua scripts and cannot be made add-only by ACL.
  The control plane keeps a window open (`503`) on any suspicious report (mismatched instance/window, negative count,
  missing report for a seen reporter, or any `CANDIDATE_ERROR`).

Example Redis 7 ACL for an instance with `cosec.authorization.shadow.instance-id=pod-a` (keys end in `pod-a.<suffix>`,
regenerated per start), default prefix, and `channel-mode: pubsub` (add `+spublish +ssubscribe +sunsubscribe` for
`sharded` mode):

```text
ACL SETUSER cosec-pod-a on >change-me resetkeys resetchannels -@all %R~cosec:snapshot:* %R~cosec:candidate:* %R~cosec:candidate-staged:* ~cosec:shadow:report: ~cosec:shadow:report:*:pod-a.* ~cosec:shadow:reporters:* ~cosec:shadow:status: ~cosec:shadow:status:pod-a.* ~cosec:shadow:resident: ~cosec:shadow:resident:pod-a.* ~cosec:shadow:instances:* ~cocache:!probe:*
ACL SETUSER cosec-pod-a +@connection +evalsha +eval +evalsha_ro +eval_ro +publish +subscribe +unsubscribe +info +get +getrange +strlen +set +del +pttl +type +hgetall +hkeys +hmget +hset +hdel +hlen +pexpire +persist +setrange +time &cosec:* &cocache:!probe:*
```

This ACL blocks all access to `<s>:control:*`, restricts writes to the pod's own shadow keys, and is verified verbatim
against real Redis in CI (`DataPlaneAclTest`): the bare prefixes `~cosec:shadow:report:`, `~cosec:shadow:status:`, and
`~cosec:shadow:resident:` (without `*`) are required by CoCache cache initialization or startup fails with `NOPERM`.
Add feature keys from the table above only where enabled (`%R~<s>:api-key:*`, `~<s>:token:*`, `~<s>:rate-limiter:*`,
`~<s>:oauth:*`; memberships need no keys) and validate with `ACL DRYRUN` before rollout.

## How instances read documents

Each instance holds compiled documents in memory and decides without touching Redis. The platform document loads at
startup and is never evicted; prewarmed apps and tenants load before readiness; remaining app and tenant documents load
on demand and evict LRU entries beyond their heap-derived bounds
([Computed, not configured](./configuration.md#computed-not-configured)).

```mermaid
sequenceDiagram
    autonumber
    participant CP as Control plane
    participant R as Redis
    participant I as Instance
    CP->>R: write the revision record, then replace the head
    R-->>I: invalidation message
    I->>R: conditional read of the head
    R-->>I: the new revision
    I->>I: compile and install it
    loop every revalidate-interval
        I->>R: conditional read of each installed document
        R-->>I: unchanged, or the new revision
    end
```

- **Immediate propagation** (steps 2–5): CoCache invalidation triggers a direct Redis read (bypassing the local copy),
  compilation, and atomic installation. In-flight requests finish on the revision they started with.
- **Revalidation safety net** (steps 6–7): Every [`revalidate-interval`](./configuration.md#snapshot) (default 10 s,
  max 5 min, cannot be disabled), a pass confirms every installed document and absent entry via conditional Redis reads
  (16 concurrent reads at a time; one pass at a time — if a pass overruns the interval, the next starts immediately).
  A pass only joins an in-flight load that began after the pass started; otherwise it triggers a fresh load once the
  in-flight load completes. If a pass confirms no document for 30 s with no read in flight (blocked purely by slow
  compilations), the next tick abandons it and starts a fresh pass; any single compilation exceeding 30 s is skipped
  for the rest of the pass and followed up immediately once it finishes if its read predated the pass.
- **Absent-id tracking.** Ids without documents are tracked separately from compiled documents (up to 256 app ids and
  65,280 tenant ids on a 2 GiB heap — 1/16 of the documents' heap quarter) and revalidated on every pass, so flood
  credentials for nonexistent app ids cannot evict installed documents.
- **Lag alerts.** Lag is time since Redis last confirmed a document (normally below `revalidate-interval` + one pass,
  or two passes when saturated). Past 6 intervals (60 s default) CoSec logs
  `Snapshot document [<doc>] revision <n> has not been confirmed for <lag>.` at `WARN`; past 30 intervals (5 min)
  `... is stale: not confirmed for <lag>.` at `ERROR` (at most once per minute per document).
- **Fail-closed tenants on lag.** For tenants in [`fail-closed.tenants`](./configuration.md#snapshot) (`*` = all),
  requests answer `503` (unless a `DENY` matches) once the oldest document they read lags past `fail-closed.max-lag`
  (default 30 min). Unlisted tenants (default: none) continue deciding on installed revisions indefinitely while Redis
  is unreachable.
- **Local copies** serve cold loads only (at most [`local-max-age`](./configuration.md#snapshot), default 30 s, aged
  immediately and confirmed against Redis). A local "absent" entry is never trusted for cold loads.
- **Host app prewarming.** `cosec.authorization.scope.app-id` and every gateway route's `cosec-app-id` prewarm alongside
  `prewarm-apps` before readiness ([`prewarm-host-apps`](./configuration.md#snapshot)).
- **Cold-load and compilation deadlines.** Cold loads wait at most the
  [cold-load timeout](./configuration.md#computed-not-configured) (2 s, 40 % of pipeline timeout). Compilations inherit
  their load deadline (2 s for cold loads, 30 s store read timeout for reloads): overdue queued compilations are
  dropped; overdue running compilations cannot be interrupted, finish on at most one compile thread per revision, and
  log `Compiling snapshot document [<doc>] revision <n> did not end within <budget>` at `ERROR`
  ([Troubleshooting](./troubleshooting.md#a-compilation-does-not-end)).
- **Platform-triggered recompilation.** When platform limits or declared attributes change, all held app and tenant
  documents recompile. A recompile meeting a full compile queue retries until the cold-load timeout while continuing to
  serve the previous compilation, failing closed only after the deadline.
- **Bounded memory and burst eviction.** A housekeeping thread evicts LRU entries past each family's heap-derived bound.
  During cold-load bursts, a family may temporarily hold up to 2× its bound (capped at +4,096 above the bound, plus
  in-flight loads); beyond that, the loading thread evicts up to 64 entries of that kind (~2–3.6 ms scan at default
  bounds; ~1 ms per 50,000 entries) before returning, leaving the rest to housekeeping.
- **Regression on Redis failover.** If Redis returns an older revision after async failover, the instance installs what
  Redis holds to stay consistent with peers and logs `Snapshot document [<doc>] regressed from revision <a> to <b>; ...`
  at `ERROR`. Republish the lost change.

### What revalidation costs Redis

Conditional reads check CoCache 8's stored digest header and transfer nothing on unchanged documents, costing ~7–13 µs
of Redis CPU per document regardless of size from 1 KiB to 4 MiB
([measurement](https://github.com/Ahoo-Wang/CoSec/blob/main/docs/perf/conditional-read/README.md)). Node load is roughly
`instances × held documents × 10 µs ÷ revalidate-interval` (100 instances × 10 docs / 10 s ≈ 0.1 % of one node).

- Raise [`revalidate-interval`](./configuration.md#snapshot) (max 5 min; lag thresholds of 6× and 30× scale with it)
  only when document × replica volume makes revalidation load material
  ([Sizing a SaaS gateway](./deployment.md#sizing-a-saas-gateway)).
- Keep the platform document small: every instance holds it and reads it whole on change; move tenant-specific policies
  to tenant documents.

## When Redis is unavailable

| Component | Behavior during Redis outage |
|---|---|
| Installed document | Kept. Decisions continue on the installed revision while lag grows and logs. |
| Uninstalled document | Cold load fails/times out → **`503`** unless a `DENY` matches first; retried on next request. Readiness-required documents (platform, prewarmed) retry independently every 1–30 s so instances started during an outage become ready once Redis recovers. |
| Undecodable / uncompilable document | Installed as failed → **`503`** (unless a `DENY` matches) until a valid revision is published. |
| Document vanished from Redis after install | Fails closed (`Snapshot document [<doc>] disappeared from the store; failing closed.` at `ERROR`) → **`503`** (unless a `DENY` matches) until restored. |
| Tenant in `fail-closed.tenants` past `fail-closed.max-lag` | **`503`** unless a `DENY` matches first. |
| No platform document published | Every request answers **`503`** ([The first documents](#the-first-documents)). |
| Token & subject revocations | Request verification **accepts** valid unexpired tokens by default (set `cosec.authentication.revocation.fail-closed=true` for **`503`**). Failed reads are never cached, and hanging reads time out at 30 % of authentication timeout (300 ms default). **Token refresh always fails closed** so revoked sessions cannot mint new tokens. |
| `MembershipLoader` memberships | Unaffected; local cache continues serving and calling the loader. Missed invalidations clear within `cosec.authorization.membership.ttl`. |
| Redis API keys (`cosec.api-key.store=redis`) | **`503`**. |
| Rate-limit counters | Rules with `strictFailure: true` answer **`503`**; all other rules are skipped ([Rate limiting](../policies/rate-limiting.md)). |
| Control plane | Failed reads never degrade to absent; nothing publishes. Any call blocked by store failure returns **`503`** without detail (logged at `WARN` with request id); undecodable stored values return **`500`** (logged at `ERROR` with key). Maintenance passes log and skip the cycle. |
| Shadow reports | Failed writes log and retry on the next report interval; windows stay open. |
| Staged candidate list | Falls back to per-key candidate reads and logs `The staged list cannot be read since it was at <instant>: ...` once at `WARN` per outage. |

**Bounding Lettuce reconnect queues.** While disconnected, Lettuce buffers commands in an unbounded queue by default
and flushes them under a lock on reconnect, stalling event-loop writes. Configure `requestQueueSize` and
`REJECT_COMMANDS` via a `LettuceClientConfigurationBuilderCustomizer` on the application's shared Lettuce client
(used by API keys, rate limiter, and OAuth states; CoCache manages its own client separately, bounded by
`cocache.redis.command-timeout`):

```kotlin
@Bean
fun boundedLettuce(): LettuceClientConfigurationBuilderCustomizer = LettuceClientConfigurationBuilderCustomizer {
    it.clientOptions(
        ClientOptions.builder()
            // Command rate on this client × command timeout (e.g. 1,000 cmd/s × 2 s = 2,000).
            .requestQueueSize(2_000)
            .disconnectedBehavior(ClientOptions.DisconnectedBehavior.REJECT_COMMANDS)
            .build()
    )
}
```

Past `requestQueueSize` or while disconnected, commands fail immediately and follow the outage table above.

**In-flight loads and absent-app capacity.** In-flight cold loads are time-bounded (30 s store read timeout; requests
time out earlier at the 2 s cold-load timeout) rather than count-bounded, so high-rate requests for new app ids can
hold `rate × 30 s` pending loads during a hang (`cosec.snapshot.loads` with `result=timeout` rises; installed documents
are never evicted). Because the 256 absent-app slots (at 2 GiB) are shared across tenants, churning nonexistent app ids
can force repeated Redis reads for real apps without app documents; for `fail-closed.tenants` with `max-lag` shorter
than `local-max-age`, a local-copy absent hit returns `503` until confirmed. Tenant ids come from verified credentials
and cannot be flooded this way.

Revocation checks during request verification and non-strict rate limits are the documented fail-closed exceptions
([Security model](../guide/security-model.md)); see [Troubleshooting](./troubleshooting.md#unavailable) for `503`
diagnostics.

## Publishing documents

Data-plane instances never write documents. Only two writers exist, both going through the control store so every
document has an unbroken revision chain:

- **Control plane** (`cosec-control` + `cosec-cocache`) at runtime via change requests;
- **`cosec-migrate`** for initial seeding, lock-out recovery, and 7.x migration.

Each publish writes the revision record first, then compare-and-sets the head on the base revision's digest so readers
never see partial state and concurrent publishers never overwrite each other. Stored documents are full JSON bodies
including their header; instances read the revision directly from the compiled body (`SnapshotDocuments.read`).

### The first documents

On an empty Redis, every request — including control-plane requests — answers `503` and instances stay unready
([Readiness](./deployment.md#readiness)). An absent platform document is never treated as empty. Seed the initial
store with `cosec-migrate`:

1. **Publish initial documents.**
   `cosec-migrate publish --to-redis redis://host:6379 [--cluster] [--key-prefix cosec] --in <dir>` publishes a directory
   containing `platform.json` (required), `apps/<appId>.json`, `tenants/<tenantId>.json`, and `report.json` (SHA-256
   checksums). It compiles every document, validates references against the platform document, refuses break-glass
   bindings, publishes the platform document first, and never overwrites existing documents (`--resume` skips identical
   already-published documents).
2. **Bootstrap the first platform administrator.**
   `cosec-migrate bootstrap --to-redis redis://host:6379 [--cluster] [--key-prefix cosec] --platform-admin <principalId>`
   binds that `(platform)` principal to `cosec:platform-admin` in `tenant:(platform)` as a `BOOTSTRAP` revision. It
   refuses if an administrator is already bound unless `--force` is passed for admin-loss recovery. The platform document
   must still permit the HTTP route to the control API ([Testing policies](../policies/testing.md)).

Exit codes: `0` success, `1` rejected data or publish failure, `2` usage error. Use `--cluster` with comma-separated
seed nodes for Redis Cluster. See [Upgrading](./upgrading.md) for converting 7.x data.

#### Seeding documents you wrote by hand {#seeding-documents-you-wrote-by-hand}

Use `cosec-migrate publish --file <document.json> --document <platform|app:<id>|tenant:<id>>` for the platform document
(the only document the control plane cannot create), then publish app and tenant documents through the control plane:

1. **Publish the platform document** with `publish --file … --document platform`
   ([Quick start](../guide/quick-start.md#publish-the-platform-document)), permitting administrator access to the
   control API paths plus platform-wide policies.
2. **Bootstrap the first administrator** with `cosec-migrate bootstrap` and issue a token for tenant `(platform)` and
   app `cosec-control` ([Change a document later](../guide/quick-start.md#change-a-document-later)).
3. **Apply each app and tenant document** via `:apply` (`MERGE` adds/updates and warns about omitted existing items;
   `REPLACE` removes omitted items against the exact base revision; [Changes](../policies/testing.md#changes)):

   ```bash
   CONTROL=https://gateway.example.com/cosec/control/v1
   AUTH="Authorization: Bearer $PLATFORM_TOKEN"
   ID=$(jq -n --slurpfile document documents/apps/wms.json '{document: $document[0], mode: "MERGE", note: "seed wms"}' \
     | curl -s -X POST "$CONTROL/documents/app:wms:apply" -H "$AUTH" -H 'Content-Type: application/json' -d @- | jq -r .id)
   curl -s -X POST "$CONTROL/changes/$ID:skip-shadow" -H "$AUTH" -H 'Content-Type: application/json' -d '{"reason":"seeding"}'
   curl -s -X POST "$CONTROL/changes/$ID:publish" -H "$AUTH"
   ```

   Skip the shadow window only before live traffic hits the document; if `state` is `AWAITING_APPROVAL`, a second
   administrator approves it ([Approval](../policies/testing.md#approval)).

### Publishing through the control plane

At runtime, every change flows through [`cosec.control.http.base-path`](./configuration.md#control-plane): propose
against a base revision, check, optionally shadow and approve, then publish (moved bases return `CONFLICTED` for
rebase; [Testing policies](../policies/testing.md)). Published revisions notify co-located instances immediately and
other instances via CoCache invalidation.

**App list completeness for grant analysis.** Tenant grant analysis reads `<s>:control:apps:all` and every listed app
head, trusting the list only when its `complete` flag is true:

- Every app publish registers itself in `<s>:control:apps:all` before writing its head (starting the list incomplete if
  missing).
- Publishing the platform document's first revision marks the list complete only if it already contains every app in
  `<s>:control:documents:all`.
- [`cosec-migrate repair-references`](./upgrading.md#repair-the-back-reference-index) rebuilds `<s>:control:apps:all`
  from `<s>:control:documents:all` and marks it complete.
- Every control-plane instance reconciles `apps:all` against `documents:all` at startup (and before its first analysis)
  and at the start of every reclamation pass: if any listed app with a head (or unreadable head) is missing, it marks
  `apps:all` incomplete and logs a `WARN`.

When `apps:all` is missing, incomplete, unreadable, malformed, or misses an app named by a change, grantor rights are
treated as unknown: cross-app grants (`app: "*"`, attachments) and grants in unreadable apps require approval
(`UNREADABLE`), logging a rate-limited `WARN` (once/min) pointing to `repair-references`. Because reconciliation relies
on Redis keeping acknowledged writes to `apps:all` and `documents:all`, never write documents outside the control plane
or `cosec-migrate`, and enforce Redis durability ([Redis requirements](#redis-requirements)).

**Index footprint.** `<s>:control:documents:all` stores ~14 B/doc (~1.4 MB for 100,000 tenants before Redis hash
overhead). Back-reference sets store ~15 B per referrer revision (~150 KB at 10,000 tenants or ~750 KB at 50,000
tenants for a universally referenced policy; ~3 MB for 10,000 tenants referencing 21 policies each).

### What a publish compares

A publish compare-and-sets only the target document's head; other heads read during checks (platform, apps, tenants)
live in separate keys and Redis Cluster slots and may advance in the brief window before the write. Restricting a
grantor never revokes an earlier grant, so most concurrent writes serialize safely; only two changes that each remove a
right the other's grant depends on cannot serialize.

Immediately after writing, the control plane compares recorded head and app-list digests (without decoding documents),
completing within a bounded time even if the client disconnects:

- If a head or the app list moved (or cannot be read), grant analysis re-runs on the current heads and records
  `HEADS_MOVED` (no new escalations) or `REVIEW_NEEDED` (new escalations or analysis failure, naming moved heads and
  findings; [Control-plane change log](./observability.md#control-plane-change-log)).
- If digest verification times out, it records `REVIEW_NEEDED` with escalation `DETECTION_TIMED_OUT`.
- Nothing is automatically rolled back; review `REVIEW_NEEDED` escalations and propose a corrective change or rollback
  if needed.

### Revisions, history and rollback

Each publish creates revision `base + 1` with publisher, approver, shadow window, and change metadata. Control API
endpoints (`<doc>` = `platform`, `app:<appId>`, or `tenant:<tenantId>`):

| Request | Response |
|---|---|
| `GET /documents/<doc>` | Current head |
| `GET /documents/<doc>/revisions?before=&limit=` | History, newest first (default 20, max 200) |
| `GET /documents/<doc>/revisions/<n>` | Revision `<n>` (`410` if reclaimed) |
| `GET /documents/<doc>/diff?from=&to=` | Diff between two revisions |
| `GET /documents/<doc>/revisions/<n>/propagation` | Instances reporting status in the last minute (`recent`), how many hold `<doc>` (`holding`), how many installed `>= <n>` (`installed`), and unreadable resident records (`unknown`), cached up to 5 s (`asOf`). Caught up when `installed == holding` and `unknown == 0`; `holding: 0` means next request loads the published revision ([Propagation](../policies/testing.md#propagation)) |
| `POST /documents/<doc>:rollback` (`{"revision": <n>, "note": "..."}`, plus `confirmations` for `nomatch` DENYs) | Change (`201`) restoring revision `<n>`'s content |

Rollbacks go through normal checks, shadow windows, and approval, creating a new revision so history only grows. A
rollback that would reintroduce a break-glass binding is always refused.

**Chain integrity and head authority.** Each revision references its parent number and digest; run
[`cosec-migrate verify-chain`](./upgrading.md#verify-the-revision-chains) (read-only) to detect broken chains after
failover. The head is authoritative: if the revision index lags behind the head or diverges after a partial restore,
history reads walk down from the head, repair the index, leave replaced entries for reclamation, and log a `WARN`
naming dropped and kept digests. If an intermediate revision record is missing, revisions below it answer `410` and log
a warning without deleting index entries — restoring the missing record from backup restores the history.

**Maintenance passes.** Every control-plane instance runs two background passes (starting after one interval):

- **Revision reclamation** (every 1 h, [computed](./configuration.md#computed-not-configured)). Removes revision records
  beyond the `max-count` (50) most recent that are also older than `min-age` (7 d), plus orphaned publish records older
  than 1 h. Never removes the head, revisions pinned by open changes, or anything while an open change is unreadable.
  Hard caps also apply regardless of `min-age` (except head and open-change bases): total stored records per document
  cannot exceed `max-count × 8 MiB` (400 MB default), and index entries beyond `max-count` cannot exceed 26,214
  (8 MiB ÷ 320 B). Early evictions within `min-age` increment `cosec.control.revisions.reclaimed-young` and log a
  `WARN` (at most once/pass). Documents with nothing to reclaim are skipped after reading index + head; others run
  under a per-document lease (`reclaim:<doc>`). Records are unlisted from the index before deletion and retried on
  subsequent passes if deletion fails.
- **Shadow window closure** (every 1/15 of `cosec.control.shadow.min-duration`, 1 min at default) under lease
  `shadow-windows`.

Both passes also expire stalled open changes past [`cosec.control.changes.expire-after`](./configuration.md#control-plane)
(default 7 d). Failed passes log and retry next interval; reclaimed revisions answer `410`.

### Recovering from a lock-out

Because control-plane requests are authorized by the documents themselves, a misconfigured change to `platform`,
`tenant:(platform)`, or the control app can lock out every administrator. The control plane requires explicit
acknowledgement before publishing such changes ([Publishing and rolling back](../policies/testing.md#publishing-and-rolling-back));
if a lock-out occurs anyway, recover directly with Redis store credentials using `cosec-migrate restore` (use this only
for lock-out recovery, never routine publishing):

```bash
cosec-migrate restore --to-redis redis://host:6379 [--cluster] [--key-prefix cosec] --document platform --revision 11
```

Without `--confirm`, `restore` prints a dry-run plan (current head revision, source, next revision) and writes nothing.
Re-run with `--confirm <head-revision>` (or `--file <document.json>` instead of `--revision`) to compile the target
document, write a new revision record, and compare-and-set the head — refusing if the head moved or the source holds a
break-glass binding. Nothing is deleted; the locked-out revision stays in history.

The restored revision records provenance actor `cosec-migrate`, kind `ROLLBACK` (from revision) or `MIGRATE` (from
file), and change note `restored from revision <n> by cosec-migrate restore` (or `restored from a file by cosec-migrate restore`).
Because `cosec-migrate` runs outside the control-plane host, control-plane change listeners (including Kafka change
audit) do not emit an event; the revision record is the audit trail. Instances install the restored head normally.

**Next:** see what CoSec decided, in [Observability](./observability.md).
