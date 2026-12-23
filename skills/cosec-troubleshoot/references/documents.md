# Documents that do not compile, change their meaning, or are not visible yet

## A document does not compile, or decides otherwise after an upgrade

- **A document or a route map does not compile on a reserved character** (`DOC-15`): `'<c>' is reserved for a future
  pattern syntax; write \<c> for the character`, at the position given. One of `[ ] ( ) | ! ^ $ \` is unescaped in a
  path, typed resource or action pattern; write it escaped (doubled backslash in JSON). Patterns that match no request
  path (a `\`, `;`, control character, dot segment, a segment over 256 characters) are refused the same way. After an
  upgrade from 8.0.0-beta.8 such a stored document is installed as failed (`503` for what reads it): before upgrading,
  `cosec-migrate check-patterns --to-redis <uri>` names each such pattern and how to write it.
- **A document does not compile on a path pattern** (`DOC-4`): over 2,048 characters, a glob segment of more than 16
  parts (consecutive `*` count once), or more than 2,048 glob units in one document (each glob segment's parts and the
  characters of its text, twice after a leading `**`). The control plane answers a
  `COMPILE` finding; on the data plane the stored document is installed as failed and its requests are 503.
- A condition or rate limit `key` on a credential header (`authorization`, `proxy-authorization`, `cookie`,
  `set-cookie`, `x-api-key`, `cosec-identity`) does not compile:
  `` `<path>` is a credential header, which no attribute reference may read ``. A header name that is not an ASCII
  token (RFC 9110) does not compile either: `` `<path>` is not a header name ``.
- **No error, but after the upgrade from 8.0.0-beta.8 a DENY stopped denying or an ALLOW started granting** (`DOC-15`):
  a stored pattern holds a backslash, which beta.8 read as a character and this version reads as an escape (`doc/a\(b`
  denied `a\(b`, now denies `a(b`). `check-patterns` names it and the form that keeps its meaning; publish that.

## Change not visible / snapshot lag

- Instances revalidate every `cosec.authorization.snapshot.revalidate-interval` (10s; it cannot be turned off, SNP-6)
  and serve local copies up to `local-max-age` (30s). Every instance and the control plane need the same Redis and
  `cosec.key-prefix`. Logs: `Snapshot document [<key>] revision <n> has not been confirmed for <lag>` (WARN, over
  6 revalidation intervals, 60s) and `... is stale` (ERROR, over 30, 5m). `Reloading snapshot document [<key>] failed;
  keeping revision <n>` means Redis could not be read: the installed revision stays until a read succeeds.
  `Snapshot document [<key>] regressed from revision <a> to <b>` means the store lost a write (for example a
  failover); `cosec-migrate verify-chain` names every document whose revision chain lost a record.
- The control plane's `GET /documents/{key}/revisions/{rev}/propagation` reports, of the recently reporting instances (every CoSec process with `cosec-cocache` reports, `SNP-25`; `recent`), how many hold the document (`holding`) and how many of those have installed it (`installed`), as read at `asOf` (at most 5 seconds ago). No instance is behind when `installed` equals `holding`; `holding: 0` means no instance holds the document, and the first request loads it at the published revision.

## Snapshot log lines missing / housekeeping summary

- `Snapshot housekeeping since its last summary: refused <n> tasks, full or stopped …` (WARN, at most every 10s) with
  `cosec.snapshot.housekeeping.refused{task}` rising: the source's one housekeeping thread (queue 4,096) is behind, so
  log lines (`*-log`), eviction passes under the cap (`evict`) and lag reports are dropped and counted instead of run
  on a request's thread (SNP-19); `drop` runs in place. Decisions are unaffected. Usual cause: a synchronous log
  appender that is slow; use an async appender. `meter failures` in the same line is a registry meter that threw.
