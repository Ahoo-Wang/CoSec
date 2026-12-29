# Rate Limit Rules, Validation and Rollout

## Rate limit rules

`rateLimits` in any document. A permitted request spends one permit of every rule it matches (document order: platform,
app, tenant; then rule order); denied requests spend nothing; the first exhausted rule answers 429 with `RateLimit-*`
and `Retry-After`.

```json
{ "id": "login-per-ip", "action": "http:POST", "resource": "http:path:/auth/login",
  "condition": { "eq": ["subject.authenticated", false] },
  "key": "environment.ip", "permitsPerSecond": 0.1, "windowSeconds": 60, "strictFailure": true }
```

- `id` is `[A-Za-z0-9_.-]+`, unique per document. Each document counts in its own buckets (`platform/<id>`,
  `app:<app>/<id>` and `tenant:<tenant>/<id>`), and rules add up: a tenant rule never replaces or relaxes a platform or
  app rule, even with the same id.
- `action` is required; `resource` and `condition` behave as in a statement, matched as a DENY is (so a bare resource
  type does not compile, nor does `"decodeAndParseSegments": false`).
- `key` names a string or IP attribute (one bucket per value; absent key = one shared bucket; absent value = the empty
  bucket). A `resource.var.*` key must be captured by every resource pattern, taking its value from the first pattern
  under whose captures the rule's condition holds.
- A window allows `permitsPerSecond x windowSeconds` (default 1) requests. When the limiter cannot count,
  `strictFailure: false` (default) skips the rule and `true` answers 503. `onMissing: nomatch` on a rule compiles in the
  platform document only (rules have no confirmation flow).
- Change rules through the control plane: `putRateLimit` / `removeRateLimit` operations, or `:apply` (rule order is
  content). Each needs `cosec:write` on `doc/<document>/rateLimit/<id>`. A tenant's own rule changes need no approval; a
  shadow window compares decisions, so it shows nothing for a change that only touches rate limits.

## Validation and rollout

1. **Schema:** validate the document against `schema/8.1/cosec-snapshot-document.schema.json` (its `platformDocument`,
   `appDocument` and `tenantDocument` definitions). The schema cannot check unique ids, binding placement, attribute
   types or limits; compiling does.
2. **Compile:** in Kotlin,
   `PolicyDocumentCompiler.forPlatform(platform).validate(PolicyDocumentCodec.decode(kind, owner, bytes))` throws
   `DocumentCompileException` listing every error with its JSON path; `checkReferences(document, platform)` checks that
   bound policies exist.
3. **Test decisions (`cosec-testkit`):** add `testImplementation("me.ahoo.cosec:cosec-testkit")`. Keep documents as
   `cosec-migrate convert` writes them (`platform.json`, `apps/<app>.json`, `tenants/<tenant>.json`, ids URL-encoded)
   and one scenario per JSON file, then call `PolicyTestKit.load(documentsDir).tests(scenariosDir)` from a JUnit 5
   `@TestFactory`:
   - Scenario shape:
     `{"description", "credential": {"tenant", "id", "roles", "policies", "attributes", "app"}, "request": {"action", "resource": {"type", "id"}, "space", "hostApp", ...}, "expect": {"decision": "Permit"}}`.
   - `expect` must name `decision`; only fields it names are compared; `"by"` pins the deciding statement (`"by": null`
     is implicit deny).
   - The kit reads the request as the pipeline does: `http:HEAD` is decided as `http:GET`, and a lower-case method or a
     path with a dot segment is `{"decision": "InvalidRequest"}`.
   - Write one scenario per meaningful allow/deny boundary, and one per explicit DENY with its `by`. The kit does not
     run rate limits or route maps, and documents reading `ext.*` do not load in it.
   - Guide: https://cosec.ahoo.me/policies/testing#testing-decisions.
4. **Simulate and explain (`cosec-control`):** as an operator allowed to:
   - `POST /cosec/control/v1/simulate` with
     `{"request": {"tenant": "acme", "principal": "alice", "roles": ["editor"], "app": "order-service", "space": "", "action": "order:read", "resource": "order/42"}, "candidate": "<changeId>"}`
     compares a staged change with the enforced documents.
   - `POST /cosec/control/v1/explain` shows the deciding statement.
   - External attributes are not fetched in a simulation, so a statement reading one is Indeterminate there. A request
     without a `principal` is decided on tenant `(0)`: give it `"tenant": "(0)"` (another tenant is 400), as an operator
     who may simulate there.
5. **Publish:** through the control plane via `POST /documents/{key}:apply` (`mode` `MERGE` or `REPLACE`) or
   `POST /changes`, optionally with a shadow window before publishing. A compile error is 422, a stale base revision
   409, a `nomatch` DENY without confirmation 428. See https://cosec.ahoo.me/policies/testing. The first documents (and
   7.x data) are published with `cosec-migrate publish`.
