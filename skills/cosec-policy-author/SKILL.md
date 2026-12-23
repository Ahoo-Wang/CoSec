---
name: cosec-policy-author
description: Write, review, validate, or explain CoSec 8.0 policy documents (platform, app and tenant documents) - policies and statements, actions and resources, condition ASTs, bindings, permission catalogs, rate limit rules, condition limits and external attributes - and check them with the JSON Schemas, cosec-testkit scenarios, and the control plane's simulate and explain. Do not use for Spring Boot setup.
---

# CoSec Policy Authoring

Produce the smallest change to the right document that expresses the requested access rule. Before writing JSON,
establish: the actions (route-map `service:verb`, or `http:<METHOD>` for unmapped requests) and resources, who the rule
is for (anyone, a principal, a role), in which tenant, app and space, and the explicit deny cases.

The human-facing reference is https://cosec.ahoo.me/policies/language. In a CoSec checkout the format is defined in
`core/document/src/main/kotlin/me/ahoo/cosec/document/format/PolicyDocumentFormats.kt` (generated into
`schema/8.0/cosec-snapshot-document.schema.json`, `cosec-binding.schema.json`, `cosec-catalog.schema.json`) and read by
`PolicyDocumentCodec`; conditions are checked by `model/.../condition/ConditionChecker.kt`. Treat those as the truth.

## Documents

Policies live in three kinds of document, each one JSON object stored as one Redis key (the snapshot):

| Document | Key | Holds |
|---|---|---|
| Platform | `platform` | Global policies and bindings, `boundaries`, the condition `limits` and the external `attributes` every document compiles against. Exactly one; without it every request fails closed (503). |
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

A first platform document that is safe to start from. Everything not named is denied (default deny), so each grant
below is the whole of what it opens:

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
role); a signed-in caller may reach the control API's paths. What it does not permit: any other method or path, so
every write, and every anonymous request except the first two. Reaching the control API's paths is a path, not a
permission: the control plane authorizes each step again, and without that statement a document can never be changed
later, because `cosec-migrate publish` never overwrites. It is written for requests without a route map (`http:<METHOD>`);
with a route map, write the mapped actions (see "Actions and resources"). Narrow `/api/**` to the routes of your
service before real use. This document is a file under `wiki/examples/first-document/`, and its scenarios run on every
build (`DocumentationExamplesTest`); `check:docs` fails when this copy and the file differ.

A policy does nothing until a binding (or a token's `policies` claim, for an `attachable` policy) names it.

## Policies and statements

- Policy: `id` (required, unique in the document), `statements` (required), optional `condition` (checked once,
  before its statements; it cannot read `resource.var.*`), `attachable` (default `false`: a principal may list it in
  its token's `policies` claim), `boundary` (platform only, see below).
- Statement: `effect` (`allow` or `deny`, required), `action` (one pattern or a non-empty array, required),
  `resource` (one or an array; **absent means every resource of every service**), `condition`, `name`, and `onMissing` for external
  attributes.
- A statement without `resource` matches every resource. `{"effect": "allow", "action": "http:GET"}`, bound to `"*"` in
  the platform document, permits every `GET` of every service in every tenant, anonymous callers included
  (`wiki/examples/no-resource/`, with its scenarios). There is no explicit spelling for "any resource": write the
  resource of every ALLOW, and leave it out only when "every resource" is meant.
- Ids starting with `cosec:` are built in: `cosec:blacklist`, `cosec:root` (break-glass only),
  `cosec:platform-admin`, `cosec:tenant-admin`, `cosec:tenant-viewer`. No document defines them, and
  `cosec:platform-admin` is bound only in the platform document and the `(platform)` tenant's own (elsewhere the
  document does not compile). Policy and binding
  ids starting with `cosec:`, `g:` or `r:` are reserved (`cosec-migrate` writes `g:` and `r:`): the control plane
  rejects a change that adds one (422).

### Actions and resources

- Action: `service:verb`, `service:*` or `*`; compared exactly, case included. HTTP actions are `http:GET`,
  `http:POST`, ..., and `http:*`. Never `http:HEAD` or a lower-case `http` verb (`http:get`): a HEAD request is decided
  as GET and a lower-case method is refused, so such a statement matches nothing and does not compile (`DOC-8`).
- Resource: a typed pattern `type/segment/...` where a segment is a literal, `*` (one non-empty segment), `{name}`
  (one segment, captured) or a final `**`; or `http:path:<pattern>` (Spring-like: literals, `?`, `*`, `{name}`,
  `**` and `{*name}` at the start or end; no `{name:regex}`, and no half of a surrogate pair without the other: write
  an emoji whole). An object form adds `caseSensitive` and
  `decodeAndParseSegments` (both default `true`) to an `http:path:` pattern.
- Reserved characters (DOC-15): `[ ] ( ) | ! ^ $ \` unescaped do not compile in any pattern (path, typed resource,
  action, route map). Write one as text with a backslash, as `*`, `?`, `{` and `}` too: `http:path:/odata/\$metadata`,
  `http:path:/files/a\(1\).txt`, `http:path:/Products\({id}\)` (in JSON the backslash is doubled:
  `"http:path:/odata/\\$metadata"`). A backslash before anything else does not compile. A path pattern that matches no
  request path does not compile either: a `\`, a `;`, a control character, a `.` or `..` segment, or a segment longer
  than 256 characters.
- Pattern bounds (DOC-4; over one, the document does not compile): an `http:path:` pattern is at most 2,048
  characters; a segment that mixes `*`, `?` or `{name}` with text (`report-*.pdf`) has at most 16 parts, consecutive
  `*` counting once; one document's such segments hold at most 2,048 glob units in all, a unit per part and per
  character of their text (`report-*.pdf` is 14), twice after a leading `**`. Prefer whole-segment `*`, `{name}` and
  `**`, which cost nothing, and keep the text in glob segments short.
- A DENY on a bare type (`order`) does not compile: it would only cover the empty id. Write `order/**`.
- A DENY (or a rate limit rule) with `"decodeAndParseSegments": false` does not compile (DOC-14): it matches the path
  still percent-encoded, so `/%61dmin/users` escapes a DENY on `/admin/**`. Only an ALLOW may turn decoding off.
  `caseSensitive` defaults to `true` on a DENY too: write `false` when a backend routes paths ignoring case.
- No id holds a control character or an unpaired surrogate (DOC-13): policy ids, statement names, binding ids and
  subjects, roles, catalog permission ids, declared attributes, attribute paths and path variable names. The document
  does not compile. A role's or catalog entry's `name` and `description` are display text and may hold anything.
- How a request gets its action: on WebFlux and WebMvc hosts a route map (`cosec-routes.json`) maps method and path to
  `service:verb` on a typed resource (`order/{orderId}`); any request no route matches keeps `http:<METHOD>` on
  `http:path:<path>`. A Spring Cloud Gateway host loads no route map: every request is in the `http` namespace.
  **A statement on `http:*` never applies to a route-mapped request, and a `service:verb` statement never applies to an
  unmapped one.** When a route map is in use, write DENYs on the mapped actions, or on `*`.
- Captured variables (`{orderId}` in a resource, or in the route map's path) are read as `resource.var.orderId`, only
  by the statement whose own patterns capture them, and only if every resource pattern of that statement captures it;
  otherwise the statement does not compile. Values are compared with `eq`; they never become part of a pattern. With
  several resource patterns the statement means one statement per pattern: the condition is tested under each
  matching pattern's captures and matches if any holds, so pattern order never changes the decision.

## Conditions (AST)

One object with exactly one operator. Literals keep their JSON type: `"true"` is not `true`.

| Operator | Form | Notes |
|---|---|---|
| `eq` | `{"eq": [attr, value]}`, optional sibling `"ignoreCase": true` | value is a string, a boolean, or `{"attr": path}` of the same type; string, bool and IP attributes. `ignoreCase` folds ASCII only: with a letter beyond ASCII (`Ärzte`) it does not compile in a DENY, a rate limit rule or an ALLOW under `not` (`DOC-9`); list the spellings with `in` |
| `in` | `{"in": [attr, [values]]}` or `{"in": ["literal", setAttr]}` | value is one of them; or the set contains the literal |
| `prefix` | `{"prefix": [attr, "text"]}`, optional `ignoreCase` (ASCII only, as for `eq`) | strings; on `*.host.labels` a prefix of whole labels (`com.example`) |
| `cidr` | `{"cidr": [ipAttr, ["10.0.0.0/8", ...]]}` | IPv4 and IPv6 blocks |
| `time` | `{"time": {...}}` | at least one of `notBefore` (inclusive), `notAfter` (exclusive), `daysOfWeek` (exactly `MON`..`SUN`), `from`/`to` (`HH:mm`, may cross midnight); `zone` default `UTC` |
| `exists` | `{"exists": attr}` | the attribute has a value (the empty string counts) |
| `and`, `or` | `{"and": [c, ...]}` | at least one; left to right, short-circuit |
| `not` | `{"not": c}` | |

There is no `true`/`false` condition, no expression language (no SpEL, no OGNL, no regex), and no `negate` flag:
use `not`. Attributes:

- `subject.id` (absent for an anonymous caller: never compare it with `(0)`, which does not compile (`DOC-11`); test
  `subject.authenticated` instead), `subject.tenant`, `subject.authenticated` (bool), `subject.roles` (bare role ids in any space),
  `subject.scopedRoles` (`role` / `role@space` as claimed), `subject.attributes.<name>` (token or API key attributes);
- `scope.tenant`, `scope.app`, `scope.space`, `scope.roles` (the roles in effect in the request's space);
- `action.service`, `action.verb`, `resource.type`, `resource.id`, `resource.var.<name>` (a fact about a resource goes in
  its id and is read as a pattern variable, see https://cosec.ahoo.me/integration/checks#object-level-rules;
  `resource.attributes.<name>` is set by nothing, not the request pipeline nor `AuthorizationChecker`, and does not
  compile, `DOC-10`);
- `environment.ip` (IP), `environment.time`, `environment.device`, `environment.blocked` (bool);
- `http.header.<name>` (name case-insensitive), `http.origin`, `http.referer`, `http.origin.host`,
  `http.referer.host` (lower case), `*.host.labels`, `request.attributes.<name>` (the gateway sets
  `request.attributes.cosec.audit.routeId`, its route id, and `cosec.identity.forward`: `true` on routes that receive
  the forwarded identity, `false` on the others; WebFlux and WebMvc set none). A header sent more than once
  with different values has no value: when any document of the request's view reads it, whatever the effect, the
  request is answered 400 `invalid-request` before evaluation (PIP-12); identical copies read as one. **No attribute reference may read a credential header**, neither a condition nor a rate limit `key`:
  `http.header.authorization`, `proxy-authorization`, `cookie`, `set-cookie`, `x-api-key`, `cosec-identity` (any case)
  do not compile. Headers are client input:
  never treat one as identity;
- `ext.<provider>.<name>`: external attributes (below).

An unknown path, a type mismatch, or a literal that is not an IP or CIDR does not compile. An **absent** attribute makes
`eq`, `in`, `prefix`, `cidr` and `exists` false; `not` makes that true, so an ALLOW written as `not ...` also allows
requests without the attribute. Prefer an ALLOW on the positive fact, and put negations in DENYs.

Limits (platform `limits`, defaults): `maxNodes` 64, `maxDepth` 8, `maxInValues` 1024, `maxCidrBlocks` 256,
`maxLiteralBytes` 1024, `maxCost` 256 per statement condition. Every document compiles against the platform's limits.
The same `limits` hold the entry budgets the control plane checks every change against (CTL-40, CTL-41): per document
`maxPolicies` 10,000, `maxStatements` 20,000, `maxRoleBindings` 10,000, `maxAnyoneBindings` 1,000, and
`maxChangeOperations` 20,000 per change. A change may not raise a count over its budget; a document already over one
is served, may change and may shrink. Hosts never enforce them. Split a large document by app or tenant before raising
them.

### External attributes

`ext.<provider>.<name>` is fetched per request by an `AttributeProvider` registered in the service (for example
`ext.ip2region.country` with the ip2region feature, or `ext.blacklist.*`). A path compiles only if a registered
provider declares it or the platform document declares it in `attributes`:

```json
"attributes": [ { "path": "ext.risk.score", "type": "string" } ]
```

Types are `string`, `bool`, `stringSet`, `ip`. Instances and the control plane compile against their own providers
plus the platform's declarations; the data plane still needs the provider to fetch it, or the attribute is
unavailable. Providers (and their types) must be the same on every instance and on the control host: a candidate an
instance cannot compile reports `CANDIDATE_ERROR`, blocks its shadow window and is never published. When a statement's
external attribute cannot be fetched (provider failed, timed out, not registered), `onMissing` decides:
`indeterminate` (default) makes the request 503 unless a DENY matches; `nomatch` treats the statement as not matching.
`onMissing` is allowed only on a statement whose condition reads an `ext.` attribute. A DENY with `nomatch` silently
stops denying during an outage, so it needs a confirmation the control plane records (`onMissingConfirmed`); never
write that field by hand.

## Bindings

`"[subject] is subject to [policy] in [app] and [space]"`:

```json
{ "id": "editor-read", "subject": { "role": "editor" }, "app": "order-service", "space": "*", "policy": "perm:order-service/read" }
```

- `subject`: `"*"` (anyone, anonymous included), `{"principal": "...", "tenant": "..."}` or `{"role": "...", "tenant": "..."}`.
  A principal id beginning with `(` does not compile (`DOC-11`): the anonymous principal matches no principal binding.
- `app`: an app id or `"*"` (never empty). `space`: a space id, `""` for the default space only, or `"*"` for any space.
  `"*"` means any and only that. A space id beginning with `(` is CoSec's: a binding in one does not compile.
- `expiresAt` (ISO instant): the binding stops applying then. `breakGlass`: see below.

Where each binding may live:

| Document | Subjects | Policies it may bind |
|---|---|---|
| Platform | `*`, principals (tenant required); no roles | its own policies, built-ins |
| App | roles only (tenant absent = any tenant); app must be this app or `*` | its own `perm:<app>/...` policies |
| Tenant | `*`, principals and roles of this tenant (tenant may be omitted) | its own, the platform's, and `perm:<app>/...` scoped to exactly that app |

A request reads an app's document when the principal has a role in the request's space, or when its tenant's document
binds one of that app's `perm:` policies to `*` or to a principal: such a binding resolves for a principal without
roles too, and the app document's rate limit rules then apply to the request.

A document binds at most 1,000 principals: grant users through roles in tokens or a membership provider, not
principal bindings. Binding ids are unique per document. A tenant may not define a policy id the platform also defines:
such an id is ambiguous and requests that need it fail closed.

## App documents and catalogs

Write a permission as a catalog entry with `action` (and optional `resource`), and grant it through `roles`: no policy and
no binding per permission.

```json
{
  "schema": 2, "revision": 1, "publishedAt": "2026-10-28T00:00:00Z",
  "catalog": { "groups": [
    { "name": "Orders", "permissions": [
      { "id": "order.read", "name": "Read orders", "action": "order:read" } ] },
    { "name": "Shipping", "spaced": true, "permissions": [
      { "id": "order.ship", "name": "Ship orders", "action": "order:ship", "resource": "order/{orderId}" } ] } ] },
  "roles": [
    { "id": "viewer", "name": "Viewer", "permissions": ["order.read"] },
    { "id": "clerk", "name": "Clerk", "permissions": ["order.read", "order.ship"] },
    { "id": "admin", "name": "Administrator", "permissions": "*" } ]
}
```

An entry with `action` is the policy `perm:<appId>/<id>` (one ALLOW statement, never attachable); in a group that is not
`spaced` it applies only in the default space, in a `spaced` one in any space a role holding it applies in. An entry
with `action` may not coexist with a hand-written policy of its id: write a policy (`perm:<appId>/<id>`, no `catalog`
action) only for a condition, a DENY or several statements. An entry with neither is for UIs only and no role can list
it. A system role (app document) names no `app` or `space`, applies to every tenant, and may list `"*"`; a custom role
(tenant document) names its `app` (required), optionally one `space`, lists permissions only, and applies to that
tenant. A role id is not qualified by its app in a membership (`role@space`): a member whose roles come from a provider
or a token bound to no app holds a role in every app that defines its id, and an app change that defines a system role
another app defines is warned (`ROL-12`); prefix role ids with the app (`wms.clerk`) when that is not meant. Roles are
expanded into bindings (`role:<roleId>@<app>:<permission>`) before anything reads them; hand-written
`bindings` still work, with `{"role": …}` subjects, and the two may both grant a role. Without spaces write nothing about
them: no `spaced`, no `space`, no `@` in the token's roles, no `CoSec-Space-Id`.

The OpenAPI feature generates a route map and an app document of short-form permissions
(`GET /actuator/cosecServiceGenerator/routes` and `/app`); its groups are not `spaced`, so set `"spaced": true` on the
groups of an app that uses spaces. Reference: https://cosec.ahoo.me/policies/role-permissions. Worked examples with
documents that run (an app with and without spaces, system and custom roles, a service account in one space, a tenant
owner by attachment, an external source of truth, route maps, a gateway):
https://cosec.ahoo.me/scenarios/simple-mode and the pages that follow it; the model and what each document may hold:
https://cosec.ahoo.me/guide/model.

## Rate limit rules

`rateLimits` in any document. A permitted request spends one permit of every rule it matches (document order: platform,
app, tenant; then rule order); denied requests spend nothing; the first exhausted rule answers 429 with `RateLimit-*`
and `Retry-After`.

```json
{ "id": "login-per-ip", "action": "http:POST", "resource": "http:path:/auth/login",
  "condition": { "eq": ["subject.authenticated", false] },
  "key": "environment.ip", "permitsPerSecond": 0.1, "windowSeconds": 60, "strictFailure": true }
```

`id` is `[A-Za-z0-9_.-]+`, unique per document. Each document counts in its own buckets (`platform/<id>`,
`app:<app>/<id>` and `tenant:<tenant>/<id>`), and rules add up: a tenant rule never replaces or
relaxes a platform or app rule, even with the same id. `action` is
required; `resource`, `condition` as in a statement, matched as a DENY is (so a bare resource type does not compile).
`key` names a string or IP attribute (one bucket per value; absent key = one shared bucket; absent value = the empty
bucket); a `resource.var.*` key must be captured by every resource pattern, and takes its value from the first
pattern under whose captures the rule's condition holds. A window allows
`permitsPerSecond x windowSeconds` (default 1) requests. When the limiter cannot count, `strictFailure: false` (default)
skips the rule and `true` answers 503. `onMissing: nomatch` on a rule compiles in the platform document only (rules
have no confirmation flow).

Change rules through the control plane: `putRateLimit` / `removeRateLimit` operations, or `:apply` (rule order is
content). Each needs `cosec:write` on `doc/<document>/rateLimit/<id>`. A tenant's own rule changes need no approval; a
shadow window compares decisions, so it shows nothing for a change that only touches rate limits.

## Boundaries and break-glass

- Boundary: a platform policy with `"boundary": true`, ALLOW statements only (at most 64), never bound or attached.
  `boundaries.default` in the platform names the one that holds every tenant; a tenant document's `boundary`
  (written only by platform administrators) names another (the platform tenant has none). A permit stays a permit only if a boundary statement matches.
- Break-glass: a platform binding with `"breakGlass": true` and `expiresAt`, binding a principal of the `(platform)`
  tenant; the only way to bind `cosec:root`. Request it through the control plane (`POST /break-glass`), never by
  editing a document.

## Evaluation semantics

1. The built-in blacklist DENY, then the DENY statements of every candidate: platform `*` bindings, tenant `*`
   bindings, the principal's attachments and principal bindings, role bindings of the app document then the tenant
   document (only roles in the request's space, only bindings whose app and space match), break-glass bindings.
   The first matching DENY decides: **any matching DENY wins over every ALLOW**, whatever the document or order.
2. If no DENY matched but a DENY errored, a needed document failed or is absent, or a needed policy is missing or
   ambiguous: Indeterminate (503).
3. Otherwise the first matching ALLOW permits; an erroring ALLOW counts as no match. Nothing matched: implicit deny.
4. A permit is then held to the tenant's boundary, if any.

Responses: deny is 401 for an anonymous caller and 403 for an authenticated one; Indeterminate is 503; an exhausted
rate limit is 429. A policy-level `condition` that is false skips the policy; it never denies. Full model:
https://cosec.ahoo.me/guide/security-model.

## Security review

Check the final document for:

- broad `subject: "*"` ALLOWs that grant more than intended (`*` includes anonymous callers);
- an ALLOW with `action: "*"`, or without `resource` (it matches every resource of every service);
- `http:*` DENYs and `http:` rate limit rules on a path that a route map also maps (they never apply to mapped requests):
  write the statement for the mapped action too (https://cosec.ahoo.me/scenarios/route-maps);
- ALLOWs built on `not`, or on attributes that can be absent (headers, `request.attributes.*`);
- missing method constraints (`http:*` where only `http:GET` was meant) on state-changing endpoints;
- `space: "*"` where one space was meant (`""` is the default space only);
- tenant-supplied facts trusted as identity: `CoSec-Space-Id` is client input (a space needs a role
  there, and a host with `cosec.authorization.scope.app-id` rejects another app);
- `environment.ip` behind proxies (it depends on `cosec.authorization.remote-ip.max-trusted-index`);
- a DENY with `onMissing: nomatch` (it lapses during a provider outage);
- rate limit rules without `strictFailure` where an outage must not lift the quota.

## Validation and rollout

1. **Schema:** validate the document against `schema/8.0/cosec-snapshot-document.schema.json` (its `platformDocument`,
   `appDocument` and `tenantDocument` definitions). The schema cannot check unique ids, binding placement, attribute
   types or limits; compiling does.
2. **Compile:** in Kotlin, `PolicyDocumentCompiler.forPlatform(platform).validate(PolicyDocumentCodec.decode(kind,
   owner, bytes))` throws `DocumentCompileException` listing every error with its JSON path;
   `checkReferences(document, platform)` checks that bound policies exist.
3. **Test decisions** in the service's own test suite with `cosec-testkit`
   (`testImplementation("me.ahoo.cosec:cosec-testkit")`): keep the documents as `cosec-migrate convert` writes them
   (`platform.json`, `apps/<app>.json`, `tenants/<tenant>.json`, ids URL-encoded) and one scenario per JSON file, then
   `PolicyTestKit.load(documentsDir).tests(scenariosDir)` from a JUnit 5 `@TestFactory`. A scenario is
   `{"description", "credential": {"tenant", "id", "roles", "policies", "attributes", "app"}, "request": {"action",
   "resource": {"type", "id"}, "space", "hostApp", ...}, "expect": {"decision": "Permit"}}`; `expect` must name a
   `decision`, only the fields it names are compared, and `"by"` pins the deciding statement (`"by": null` is the
   implicit deny). The kit reads the request as the pipeline does: `http:HEAD` is decided as `http:GET`, and a
   lower-case method or a path with a dot segment is `{"decision": "InvalidRequest"}`. Write one scenario per
   meaningful allow/deny boundary, and one per explicit DENY with its `by`. The kit does not run rate limits or route
   maps, and documents that read `ext.*` do not load in it. https://cosec.ahoo.me/policies/testing#testing-decisions
4. **Simulate and explain** through the control plane (`cosec-control`), as an operator allowed to:
   `POST /cosec/control/v1/simulate` with
   `{"request": {"tenant": "acme", "principal": "alice", "roles": ["editor"], "app": "order-service", "space": "", "action": "order:read", "resource": "order/42"}, "candidate": "<changeId>"}`
   compares a staged change with the enforced documents; `POST /explain` shows the deciding statement. External
   attributes are not fetched in a simulation, so a statement reading one is Indeterminate there. A request without a
   `principal` is decided on tenant `(0)`: give it `"tenant": "(0)"` (another tenant is 400), as an operator who may
   simulate there.
5. **Publish** through the control plane: `POST /documents/{key}:apply` (`mode` `MERGE` or `REPLACE`) or
   `POST /changes`, optionally a shadow window before publishing. A compile error is 422, a stale base revision 409,
   a `nomatch` DENY without confirmation 428. See https://cosec.ahoo.me/policies/testing. The first documents (and
   7.x data) are published with `cosec-migrate publish`.

## When this skill is wrong

Where this skill disagrees with the source of the version in use, follow the source and say so. A warning here stands
although the source allows what it warns of. If the application is on CoSec 8.x and the plugin `ahoo-cosec-skills` is up
to date, offer to report it for the user: an issue titled `[Skill] cosec-policy-author: <the sentence, shortened>` at
https://github.com/Ahoo-Wang/CoSec/issues/new?template=skill.yml, with what is right, what shows it and the version, and
nothing of their application. If the source lets through what this skill says is refused, offer a private report at
https://github.com/Ahoo-Wang/CoSec/security/advisories/new instead. File either only when they agree.
