---
name: cosec-policy-author
description: "Write, review, validate, or explain CoSec 8.x policy documents (platform, app and tenant documents) - policies and statements, actions and resources, condition ASTs, bindings, permission catalogs, rate limit rules, condition limits and external attributes - and check them with the JSON Schemas, cosec-testkit scenarios, and the control plane's simulate and explain. Do not use for Spring Boot setup."
---

# CoSec Policy Authoring

Produce the smallest change to the right document that expresses the requested access rule. Before writing JSON,
establish: the actions (route-map `service:verb`, or `http:<METHOD>` for unmapped requests) and resources, who the rule
is for (anyone, a principal, a role), in which tenant, app and space, and the explicit deny cases.

The human-facing reference is https://cosec.ahoo.me/policies/language. In a CoSec checkout the format is defined in
`core/document/src/main/kotlin/me/ahoo/cosec/document/format/PolicyDocumentFormats.kt` (generated into
`schema/8.1/cosec-snapshot-document.schema.json`, `cosec-binding.schema.json`, `cosec-catalog.schema.json`) and read by
`PolicyDocumentCodec`; conditions are checked by `model/.../condition/ConditionChecker.kt`. Treat those as the truth.

## Documents

Policies live in three kinds of document, each one JSON object stored as one Redis key (the snapshot):

| Document | Key | Holds |
|---|---|---|
| Platform | `platform` | Global policies and bindings, `boundaries`, condition `limits`, and external `attributes` every document compiles against. Exactly one; without it every request fails closed (503). |
| App | `app:<appId>` | The app's permission `catalog`, its permission policies `perm:<appId>/<permission>`, and role bindings. |
| Tenant | `tenant:<tenantId>` | The tenant's own policies and bindings, and optionally which platform `boundary` holds it. |

A tenant or app id is one path segment: no `/`, `:`, `*` alone, control character or unpaired surrogate, at most 128
characters.

Every document starts with the same header:

```json
{ "schema": 2, "revision": 1, "publishedAt": "2026-10-28T00:00:00Z", "policies": [], "bindings": [], "rateLimits": [] }
```

`schema` is always `2`; `revision` is positive and grows by one per publish; `provenance` is written by the control
plane. Reading is strict: an unknown field, a repeated key, a wrong JSON type or another schema is an error naming the
JSON path. A document compiles whole or not at all; one that does not compile is never installed, and every request
that needs it fails closed.

## Minimal platform document

A first platform document safe to start from. Everything not named is denied (default deny), so each grant below is the
whole of what it opens:

<!-- sample: wiki/examples/first-document/documents/platform.json -->
```json
{
  "schema": 2, "revision": 1, "publishedAt": "2026-11-01T08:00:00Z",
  "policies": [
    { "id": "public", "statements": [
      { "name": "login", "effect": "allow", "action": "http:POST", "resource": "http:path:/auth/login" },
      { "name": "health", "effect": "allow", "action": "http:GET", "resource": "http:path:/actuator/health" } ] },
    { "id": "members", "statements": [
      { "name": "read-the-api", "effect": "allow", "action": "http:GET", "resource": "http:path:/api/**",
        "condition": { "eq": ["subject.authenticated", true] } } ] },
    { "id": "admins-only", "statements": [
      { "name": "admin-api-needs-the-admin-role", "effect": "deny", "action": "http:*", "resource": "http:path:/api/admin/**",
        "condition": { "not": { "in": ["admin", "scope.roles"] } } } ] },
    { "id": "control-api", "statements": [
      { "name": "reach-the-control-api", "effect": "allow", "action": ["http:GET", "http:POST", "http:DELETE"],
        "resource": "http:path:/cosec/control/v1/**", "condition": { "eq": ["subject.authenticated", true] } } ] }
  ],
  "bindings": [
    { "id": "public", "subject": "*", "app": "*", "space": "*", "policy": "public" },
    { "id": "members", "subject": "*", "app": "*", "space": "*", "policy": "members" },
    { "id": "admins-only", "subject": "*", "app": "*", "space": "*", "policy": "admins-only" },
    { "id": "control-api", "subject": "*", "app": "*", "space": "*", "policy": "control-api" }
  ]
}
```

What it permits: anyone may `POST /auth/login` and `GET /actuator/health`; a signed-in caller of **any tenant** may
`GET` under `/api/`, except under `/api/admin/`, which also needs the role `admin` (a DENY that lifts only for that
role); a signed-in caller may reach the control API's paths (the control plane authorizes each step again; without this
statement the document can never be changed later because `cosec-migrate publish` never overwrites). Everything else—all
writes and other anonymous requests—is denied. Narrow `/api/**` to your routes before real use. This copy matches
`wiki/examples/first-document/documents/platform.json` (checked by `DocumentationExamplesTest` and `check:docs`).

A policy does nothing until a binding (or a token's `policies` claim, for an `attachable` policy) names it.

## Core rules: policies, statements, and evaluation

- **Policy fields:** `id` (required, unique), `statements` (required), optional `condition` (checked once before
  statements; cannot read `resource.var.*`; a false policy condition skips the policy, never denies), `attachable`
  (default `false`), `boundary` (platform only).
- **Statement fields:** `effect` (`allow` or `deny`), `action` (string or non-empty array), `resource` (string or
  array; **absent means every resource of every service** — write `resource` on every ALLOW unless "every resource" is
  meant), `condition`, `name`, `onMissing` (external attributes only).
- **Reserved ids:** `cosec:` ids are built in (`cosec:blacklist`, `cosec:root` break-glass only, `cosec:platform-admin`
  bound only in platform or `(platform)` tenant, `cosec:tenant-admin`, `cosec:tenant-viewer`). Control-plane changes
  reject adding policy/binding ids starting with `cosec:`, `g:`, or `r:` (422).
- **Actions & namespaces:** `service:verb`, `service:*`, or `*` (case-sensitive). HTTP actions are `http:GET`,
  `http:POST`, ..., `http:*` — never `http:HEAD` or lowercase (`DOC-8`). **A statement on `http:*` never applies to a
  route-mapped request, and a `service:verb` statement never applies to an unmapped one.** Write DENYs on mapped actions
  (or `*`) when a route map is active.
- **Resources & compile guards:** typed (`type/segment/...`, never a bare type on a DENY — write `order/**`) or
  `http:path:<pattern>`. Unescaped `[ ] ( ) | ! ^ $ \` do not compile (`DOC-15`); no `"decodeAndParseSegments": false`
  on DENYs or rate limits (`DOC-14`); no control chars or unpaired surrogates in ids (`DOC-13`).
- **Conditions:** fixed typed AST (`eq`, `in`, `prefix`, `cidr`, `time`, `exists`, `and`, `or`, `not`). There is no
  `true`/`false` condition, **no expression language (no SpEL, no OGNL, no regex)**, and no `negate` flag (use `not`).
  Credential headers (`authorization`, `cookie`, `x-api-key`, `cosec-identity`, etc.) never compile.

### Evaluation semantics

1. Built-in blacklist DENY, then DENY statements of every candidate: platform `*` bindings, tenant `*` bindings,
   principal attachments and principal bindings, role bindings of the app document then tenant document (only roles in
   the request's space matching app and space), break-glass bindings. **Any matching DENY wins over every ALLOW**,
   whatever the document or order.
2. No DENY matched, but a DENY errored, a needed document failed/is absent, or a needed policy is missing/ambiguous:
   Indeterminate (503).
3. First matching ALLOW permits; an erroring ALLOW counts as no match. Nothing matched: implicit deny (401 anonymous,
   403 authenticated).
4. A permit is held to the tenant's boundary, if any; then permitted requests spend rate-limit permits (429 if exhausted).

Full model: https://cosec.ahoo.me/guide/security-model.

## Detailed references

Read the focused reference file for the section you are authoring or reviewing:

| Topic | Read |
|---|---|
| Full pattern syntax & bounds (`DOC-4`, `DOC-8`, `DOC-13`, `DOC-14`, `DOC-15`), condition AST operators (`eq`, `in`, `prefix`, `cidr`, `time`, `exists`, `and`, `or`, `not`), every attribute path (`subject.*`, `scope.*`, `resource.var.*`, `http.*`, `request.attributes.*`, `ext.*`), `PIP-12`, condition/document `limits` (`CTL-40`, `CTL-41`), external attributes & `onMissing` | [conditions-ast.md](references/conditions-ast.md) |
| Bindings (`subject`, `app`, `space`, placement table, 1,000-principal cap), App documents & permission catalogs (`catalog`, `roles`, `spaced`, system vs custom roles, `ROL-12`, OpenAPI generator), Boundaries & break-glass | [catalogs-roles-spaces.md](references/catalogs-roles-spaces.md) |
| Rate limit rules (`rateLimits`, buckets, `key`, `strictFailure`, `onMissing`, control-plane operations), full validation & rollout workflow (`schema/8.1`, `PolicyDocumentCompiler`, `PolicyTestKit`, `simulate`/`explain`, `:apply`/`changes`/shadow/`cosec-migrate publish`) | [rate-limits-and-rollout.md](references/rate-limits-and-rollout.md) |

## Security review

Check the final document for:

- broad `subject: "*"` ALLOWs (`*` includes anonymous callers);
- an ALLOW with `action: "*"` or without `resource` (matches every resource of every service);
- `http:*` DENYs and `http:` rate limit rules on a path a route map also maps (never apply to mapped requests): cover
  the mapped action too (https://cosec.ahoo.me/scenarios/route-maps);
- ALLOWs built on `not`, or on attributes that can be absent (headers, `request.attributes.*`);
- missing method constraints (`http:*` where only `http:GET` was meant) on state-changing endpoints;
- `space: "*"` where one space was meant (`""` is the default space only);
- client-supplied headers trusted as identity (`CoSec-Space-Id` is client input; a space needs a role there, and
  `cosec.authorization.scope.app-id` rejects another app);
- `environment.ip` behind proxies (depends on `cosec.authorization.remote-ip.max-trusted-index`);
- a DENY with `onMissing: nomatch` (lapses during a provider outage);
- rate limit rules without `strictFailure` where an outage must not lift the quota.

## Validation quick check

1. **Schema:** validate against `schema/8.1/cosec-snapshot-document.schema.json`.
2. **Compile:** `PolicyDocumentCompiler.forPlatform(platform).validate(PolicyDocumentCodec.decode(kind, owner, bytes))`
   plus `checkReferences(document, platform)`.
3. **Test decisions:** `cosec-testkit` `PolicyTestKit.load(documentsDir).tests(scenariosDir)` (one scenario per
   allow/deny boundary and explicit DENY with `by`).
4. **Simulate & explain:** `POST /cosec/control/v1/simulate` and `/explain`.
5. **Publish:** `POST /documents/{key}:apply` or `POST /changes` (with optional shadow window); first documents via
   `cosec-migrate publish`.

Exact payloads and testkit details: [rate-limits-and-rollout.md](references/rate-limits-and-rollout.md).

## When this skill is wrong

Where this skill disagrees with the source of the version in use, follow the source and say so. A warning here stands
although the source allows what it warns of. If the application is on CoSec 8.x and the plugin `ahoo-cosec-skills` is up
to date, offer to report it for the user: an issue titled `[Skill] cosec-policy-author: <the sentence, shortened>` at
https://github.com/Ahoo-Wang/CoSec/issues/new?template=skill.yml, with what is right, what shows it and the version, and
nothing of their application. If the source lets through what this skill says is refused, offer a private report at
https://github.com/Ahoo-Wang/CoSec/security/advisories/new instead. File either only when they agree.
