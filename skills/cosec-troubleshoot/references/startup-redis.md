# Startup failures: Redis, key prefixes and caches

- **`cosec-cocache needs a ReactiveStringRedisTemplate bean`** (STA-1): add `spring-boot-data-redis` and configure
  Redis; without it no snapshot is read and rate limits would count per instance.
- **`cosec-cocache needs a CacheRuntime bean`**: add `me.ahoo.cocache:cocache-spring-boot-starter`.
- **A gateway restarts once right after `kubectl apply`**, and `kubectl logs --previous` ends with
  `RedisConnectionException: Unable to connect to redis/...`: it started before Redis was reachable (the overlay is
  applied whole). Startup fails closed without the store of record, and the kubelet restarts it until Redis answers: no
  fix. A count that keeps growing is Redis unreachable (address, credentials, network policy). To avoid the one restart,
  start it after Redis is ready (https://cocache.ahoo.me/operations/).
  https://cosec.ahoo.me/operations/troubleshooting#a-gateway-restarts-once-right-after-it-is-deployed
- **`No platform document under [<prefix>:snapshot:platform] in Redis <host:port/db>: this instance is not ready ...`
  (WARN, repeated every 6 revalidation intervals):** the instance waits for its platform document. Check, in this order, that
  something was published (`cosec-migrate publish --key-prefix <prefix>`), that `cosec.key-prefix` is the publisher's, and
  that the Redis database and host are the publisher's.
- **`cosec.key-prefix [<p>] holds ...: a key prefix is letters, digits, '_', '.' and '-' (cosec), or ... ({cosec})`**
  (SNP-9): a prefix that could nest inside another deployment's. A trailing `:` names the same keys: remove it. A `:`
  inside it: move the keys to an allowed prefix (stop the writers, copy with their TTL, switch). Braces are a hash tag
  only around the whole prefix.
- **`CoSec does not read ... cosec.authorization.snapshot.key-prefix`** (or `cosec.authorization.cache.key-prefix`,
  `cosec.api-key.key-prefix`): one `cosec.key-prefix` replaced them (SNP-9), and they fail startup as unknown keys. Which
  families move, from where to where, is at https://github.com/Ahoo-Wang/CoSec/blob/v8.0.0-rc.2/wiki/operations/upgrading-previews.md (section "From 8.0.0-alpha.2"). Have the token
  revocations and API keys copied to the new keys first (`COPY`, or `RENAME`, which keeps the expiry): a revocation
  left under the old prefix is no longer read, so the token it revoked would be accepted again. Then set
  `cosec.key-prefix` to the snapshot documents' prefix and remove the old properties; never suggest only renaming them.
- **`cosec.authorization.snapshot.revalidate-interval (<value>) must be ...`**: the periodic revalidation is the only
  bound on a lost invalidation (SNP-6), so the interval must be at least 1 second, at most 5 minutes, and,
  with `fail-closed.tenants`, less than `fail-closed.max-lag`. Use a value within the bounds; never
  suggest turning revalidation off.
- **`Redis may evict CoSec's policy snapshot: maxmemory-policy is {...}, not noeviction`**: set
  `maxmemory-policy noeviction` on every node. **`Cannot tell whether Redis may evict CoSec's policy snapshot (Redis
  refused INFO ...)`** or `(the CoCache backend ... is not one this check can read)`: a Redis user without `+info`, a
  Redis that denies `INFO`, or a wrapped CoCache backend. `(Redis did not answer INFO memory in 5 attempts ...)` is not
  a permission: each read timed out or lost its connection though the check retried as CoCache's does; Redis is
  unreachable, or the process was starved of CPU while it started. If the operator has set `noeviction`, set
  `cosec.authorization.snapshot.eviction-check=warn`; the instance then logs `!!! ... Starting anyway
  (eviction-check=warn)` at every start. Never suggest `warn` to silence a Redis that really evicts: an evicted app or
  tenant document reads as absent, and its DENYs silently stop applying.
- **`Cannot read maxmemory-policy (INFO memory) to check that the authoritative caches [...]`** or **`Authoritative
  caches [...] keep their only copy in Redis, but maxmemory-policy {...} can evict them`**: CoCache 8's own check of
  its `Store`s, which `eviction-check=warn` does not reach. Since CoCache 8.2.0 the message says why: `Redis refused
  INFO`: allow `INFO`, or, once `noeviction` is set, set `cocache.redis.assume-maxmemory-policy=noeviction`; `Redis did
  not answer in 5 attempts`: a timeout or a connection failure after retries, not a permission: Redis unreachable, or
  the process starved of CPU while it starts. `allkeys-*` is never accepted.
- **`Cache[<CoSec cache>] - ... locked by cosec`**: a `cocache.caches.[name].*` entry or a `CacheSpecCustomizer` sets a
  field CoSec locks on its caches (a store of record's `ttl` or `unknown-read`, the snapshot store's `local-max-age`,
  any `key-prefix`). Remove the setting or exclude CoSec's caches; never suggest `unlock` for these, whose constrained
  fields keep their values anyway. **`cocache.caches sets unknown keys [...]`**:
  CoCache's own check of a misspelled or inapplicable per-cache key; fix the key (`cocache.caches-validation: warn`
  only logs it). **`cocache.caches configures undeclared caches [...]`**: the name matches no cache, usually a typo;
  CoSec publishes every name it may create, so an entry for a CoSec cache this instance does not create starts. **`Cache[<name>] - its
  storage keys (...) overlap those of Cache[<other>]`**: an application cache and a CoSec cache would share Redis
  keys; give the application's cache another prefix or namespace (`cosec.key-prefix` moves every instance's data).
- **`Read-only store of Keyspace(...): Redis denied the command [evalsha_ro]`**, **`allow the key pattern [%R~...]`** or
  **`allow the channel pattern [&...]`**: an instance without the control plane (no `cosec-control`, or `cosec.control.enabled=false`) reads the
  documents and the candidates read-only (SNP-18), and its Redis user lacks `+evalsha_ro +eval_ro`, read permission on `<s>:snapshot:*` or
  `<s>:candidate:*`, or the channels `&<s>:*`; add what the message names (8.0.0-beta.1's example user lacks the two
  commands). **`Redis denied publishing to the invalidation channel[<s>:inv:snapshot]`**: a process with `cosec-control`
  writes the documents but was given a read-only data-plane user; give it a user that writes `<s>:*`, or, on a
  data-plane instance whose image carries the control plane, set `cosec.control.enabled=false`.
  **`cosec.control.enabled must be true or false, not [...]`**: the key is read strictly; write `true` or `false`.
  **`cosec.control.enabled=true needs cosec-control`** (or `cosec-cocache`): add the artifact, or remove the key. **`CoSec reads
  <cache> read-only in this process ... (SNP-18)`**: a `cocache.caches.*.read-only` entry or a customizer tries to change
  what the classpath decides; remove it.
  **An `IllegalStateException` naming a channel pattern** such as
  `[&cosec:control:inv:*]`: the Redis ACL denies the cache's invalidation channel; allow `&<prefix>:*`.
- **`CoSec's Redis template [<bean>] reads from replicas (ReadFrom...)`**: the Lettuce client behind the template CoSec
  injects (the only `StringRedisTemplate` / `ReactiveStringRedisTemplate`, or the `@Primary` one), named in the message,
  reads from replicas (`spring.data.redis.lettuce.read-from`, or a `LettuceClientConfigurationBuilderCustomizer` that
  sets `ReadFrom`). Remove it or set `upstream` on that factory. Other data may read from replicas through a template
  and connection factory of its own that is not the one CoSec injects (not `@Primary`). Never suggest replica reads
  for CoSec: Redis is its store of record, and a lagging replica can hand back a revoked API key.
  https://cosec.ahoo.me/operations/troubleshooting#startup-fails-because-redis-is-read-from-replicas
- **`Extended TCP keepalive options could not be applied. Native transports (io_uring or epoll) ...`** (macOS only):
  Lettuce chose its kqueue transport, which cannot apply the keepalive options it is asked for. Run with
  `-Dio.lettuce.core.kqueue=false` (NIO); Linux and the gateway image are unaffected. Never suggest dropping the
  keepalive options. https://cosec.ahoo.me/operations/troubleshooting#startup-fails-on-macos-with-extended-tcp-keepalive-options
