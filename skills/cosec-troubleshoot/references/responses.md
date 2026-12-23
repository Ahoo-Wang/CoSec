# Rate limits, and the body of a refusal

## Rate limiting

- Without a `ReactiveStringRedisTemplate`, the limiter is per JVM: N instances allow N times the limit.
- Denied requests never spend permits. A rule that never applies has a non-matching action (namespace), resource or
  condition. Rules count per document: an app's or tenant's rule has its own buckets.
- A limiter failure skips the rule unless `strictFailure: true` (then 503, not 429).
- The per-JVM `LocalRateLimiter` holds at most 100,000 buckets, 50,000 of one rule (OBL-6), and never evicts one to
  make room. When full, a new key cannot be counted: `The local rate limiter holds its maximum of buckets (rule [<id>]:
  ...)` in the stack trace of `Rate limiter unavailable`, and the rule's `strictFailure` decides (503 or skipped);
  existing buckets keep counting. Typically the rule's `key` reads something a client varies: key it on the principal
  or a trusted address. A bucket is removed only after an hour idle and two of its rule's windows (OBL-5).
- A `key` value with an unpaired UTF-16 surrogate counts in a bucket of its own, `e:` and the value escaped (`\uD800`,
  `\` doubled), never in the bucket of the value with `?` in its place (IDN-10). Other values count in `k:<value>`.
- On a Redis Cluster, `CROSSSLOT Keys in request don't hash to the same slot` in that log line means a version whose
  counters span two keys without a hash tag (8.0.0-alpha.2 or earlier): every rule is skipped, or with `strictFailure`
  every permit is 503. Upgrade; a bucket is one key, `<cosec.key-prefix>:rate-limiter:<rule>:<bucket>`. A `cosec.key-prefix` with
  its own hash tag (`{cosec}`) puts every counter on one slot.

## A refusal has CoSec's body though a `ProblemRenderer` is declared

`WARN` `Request [<id>]: the ProblemRenderer [<class>] failed with <exception>, so the <status> <slug> refusal is
answered with CoSec's own body (PIP-34)`, and `cosec.problem.render.failed` rising: the application's renderer threw or
returned no bytes, and CoSec answered with its own body. The request was refused anyway, with CoSec's status: nothing
was let through. Fix the renderer (a default branch for every `ProblemType`, a later one included). No such line and
never the renderer's body: it is not wired (not a bean, or not the only one).
https://cosec.ahoo.me/operations/troubleshooting#a-refusal-is-answered-with-cosecs-body-though-a-renderer-is-declared
