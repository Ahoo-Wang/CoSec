---
title: "Policy Language"
description: "Every field of a CoSec document: platform, app and tenant documents, policies, statements, actions, resources, conditions, bindings, catalogs and rate limit rules."
---

# Policy Language

Reference for the CoSec document format (`schema: 2`). For decision semantics and guarantees, see the
[security model](../guide/security-model.md); for proposing and publishing changes safely, see
[Testing policies](./testing.md).

Documents are decoded strictly and compiled whole: unknown fields, duplicate keys, wrong JSON types, invalid patterns
or conditions, or dangling local references fail the entire document. A failed document is never installed, and every
request depending on it fails closed (`503` unless a DENY matches; [Fail closed](../guide/security-model.md#fail-closed)).

## Documents

| Document | Key | Scope | Contents |
|---|---|---|---|
| Platform | `platform` | Deployment | Shared policies, `Anyone` (`*`) and principal bindings, break-glass bindings, rate limit rules, `limits`, `attributes`, `boundaries`. |
| App | `app:<appId>` | App | [Catalog](#catalogs), permission policies `perm:<appId>/<permission>`, system [roles](#roles), role bindings, rate limit rules. |
| Tenant | `tenant:<tenantId>` | Tenant | Tenant policies, bindings (`Anyone`, principals, roles), custom [roles](#roles), `boundary`, rate limit rules. |

Every request reads `platform` and its tenant document (anonymous requests use tenant `(0)`). It reads `app:<appId>`
only when the principal holds at least one role in the request's space, or when the tenant document binds one of the
app's permission policies to `Anyone` or a principal; blacklisted requests read only `platform`. Unpublished app or
tenant documents read as empty; a missing `platform` document fails every request with `503`.

Tenant and app ids are single path segments: non-blank, not `*`, at most 128 characters, and containing no `:`, `/`,
control character, or unpaired UTF-16 surrogate (control-plane resources have the form `doc/tenant/<tenantId>/…` and
`scope/<tenantId>/<appId>/<space>`). Other characters are ordinary (`acme.west`, `acme-west`, `acme west`). Tokens
whose tenant or app violates this rule fail with `token-invalid`
([Upgrading](../operations/upgrading.md#tenant-and-app-ids-hold-no-slash)).

Example tenant document:

```json
{
  "schema": 2,
  "revision": 3,
  "publishedAt": "2026-11-01T08:00:00Z",
  "policies": [
    {
      "id": "order-reader",
      "statements": [
        {
          "name": "read-orders",
          "effect": "allow",
          "action": "order:read",
          "resource": "order/**"
        }
      ]
    }
  ],
  "bindings": [
    {
      "id": "support-reads-orders",
      "subject": { "role": "support" },
      "app": "order",
      "space": "",
      "policy": "order-reader"
    }
  ]
}
```

### Header

| Field | Type | Required | Meaning |
|---|---|---|---|
| `schema` | integer | yes | Format version: must be `2`. |
| `revision` | integer | yes | Positive integer incremented on each publish. |
| `publishedAt` | string | yes | ISO-8601 instant with `Z` or offset (e.g. `2026-11-01T08:00:00Z`). |
| `provenance` | object | no | Publication metadata ([Provenance](#provenance)); written by the control plane and `cosec-migrate`. |

Whole-document submissions (`:apply`) require a valid header; the control plane overwrites `revision`, `publishedAt`,
and `provenance` on publish.

### Sections by document

| Field | Platform | App | Tenant |
|---|---|---|---|
| `policies`, `bindings`, `rateLimits` | yes | yes | yes |
| `catalog` | | yes | |
| `roles` | | yes | yes |
| `limits`, `attributes` | yes | | |
| `boundaries` | yes | | |
| `boundary` | | | yes |

Any section not allowed for a document's kind fails decoding.

## Policies

A policy is a named list of statements; it takes effect only when referenced by a [binding](#bindings) or
[attachment](#attachments).

| Field | Type | Default | Meaning |
|---|---|---|---|
| `id` | string | required | Unique within its document. |
| `attachable` | boolean | `false` | Whether a principal may [attach](#attachments) it. |
| `boundary` | boolean | `false` | Marks a platform [boundary](#boundaries) policy. |
| `condition` | condition | none | Guards all statements in the policy. Cannot read [path variables](#path-variables). Evaluated at most once per request, only after a statement matches action and resource. |
| `statements` | array | required | [Statements](#statements). |

Policy id rules:

- `perm:<appId>/<permission>` — app permission policy; defined only in `app:<appId>` and never attachable
  ([Role permissions](./role-permissions.md)).
- `cosec:blacklist`, `cosec:root`, `cosec:platform-admin`, `cosec:tenant-admin`, `cosec:tenant-viewer` — built-in
  policies; no document may define them. The control plane also refuses new ids starting with `cosec:`, `g:`, `r:`, or `role:`.
- Tenant policies must not reuse a platform policy id (refused by the control plane). On the data plane, a binding or
  attachment referencing a colliding id yields Indeterminate (`503`) unless a DENY matches or both policies have
  identical content (in which case the platform policy runs).

## Statements

A statement matches when one action pattern matches, one resource pattern matches, its `condition` holds, and its
policy's `condition` holds.

| Field | Type | Default | Meaning |
|---|---|---|---|
| `name` | string | `""` | Reported in decisions, traces, and `explain`. |
| `effect` | `"allow"` or `"deny"` | required | Statement effect. |
| `action` | [action pattern](#actions) or non-empty array | required | `"*"` matches every action. |
| `resource` | [resource pattern](#resources), pattern object, or non-empty array | **every resource of every service** | Omitting `resource` matches all resources — e.g. an ALLOW `{"action": "http:GET"}` bound to `"*"` in `platform` permits every `GET` of every service across every tenant, including anonymous callers ([scenario](https://github.com/Ahoo-Wang/CoSec/tree/main/wiki/examples/no-resource)). Always specify `resource` on ALLOW statements. |
| `condition` | [condition](#conditions) | always true | Guard condition. |
| `onMissing` | `"indeterminate"` or `"nomatch"` | `"indeterminate"` | Behavior when an external attribute is unavailable ([External attributes](#external-attributes-and-onmissing)). Valid only when the condition reads an external attribute. |
| `onMissingConfirmed` | object | none | Confirmation record for a DENY with `onMissing: "nomatch"`: `{"by": {"tenant", "principal"}, "change"}`. Written only by the control plane. |

A DENY cannot target a bare resource type such as `order` (it would match only the empty id); write `order/**`. Bare
resource types on DENY fail compilation.

## Actions

| Pattern | Matches |
|---|---|
| `service:verb` | Exact action. |
| `service:*` | Every verb of `service`. |
| `*` | Every action. |

No other wildcards exist. Matching is case-sensitive (`http:get` ≠ `http:GET`). Neither part may be empty or contain
`:`, whitespace, or control characters; escape [reserved characters](#reserved-characters) and `*`, `?`, `{`, `}` inside
a name (`http:M\!` for method `M!`).

Action sources:

- **Mapped HTTP request** ([route map](#route-maps)): uses the route's `service:verb` action and typed resource (`HEAD`
  uses a `HEAD` route, else the matching `GET` route). Statements on `http:*` never match mapped requests.
- **Unmapped HTTP request**: action `http:<METHOD>`, resource type `http` with id equal to the normalized path. `HEAD`
  is evaluated as `http:GET`, and methods with lowercase letters are rejected with `400` before evaluation; therefore
  `http:HEAD` and lowercase `http` verbs (such as `http:get`) fail compilation. Statements on `service:verb` never match
  unmapped requests.
- **Programmatic check**: caller specifies action and resource directly ([Checks in code](../integration/checks.md)).

**Typo caveat**: compilation validates action and resource syntax, not that any route map produces them (only
`http:HEAD` and lowercase `http` verbs are rejected). Verify DENY rules with
[scenarios](./testing.md#prove-it-with-a-test) or [simulate](./testing.md#simulating-a-request).

### Route maps

Loaded from `cosec.authorization.routes.location` (`cosec-routes.json`;
[Configuration](../operations/configuration.md)), mapping HTTP routes to business actions and typed resources:

```json
{
  "service": "order",
  "routes": [
    { "method": "GET", "path": "/orders/{orderId}", "action": "order:read", "resource": "order/{orderId}" },
    { "method": "POST", "path": "/orders/{orderId}/cancel", "action": "order:cancel", "resource": "order/{orderId}" }
  ]
}
```

- `path` is an [HTTP path pattern](#http-paths); `resource` is a typed resource of literals and `path` variables.
- Route maps load atomically: empty maps, malformed routes, or two routes of the same method that can match the same
  request fail startup.
- Captured values containing `/` (decoded `%2F`) are rejected with `400`.
- Gateways load no route map (requests remain in `http`).
- Generate from OpenAPI via `cosecServiceGenerator/routes`
  ([Role permissions](./role-permissions.md#generating-a-catalog-from-openapi)).

## Resources

A resource has a type and an id: `(order, 42)` for `order/42`; `(http, /orders/42)` for an HTTP path.

### Typed resources

Syntax: `type` or `type/segment/...`.

| Segment | Matches |
|---|---|
| literal | Exact text, case-sensitive |
| `*` | One non-empty segment |
| `{name}` | One non-empty segment, captured as a [path variable](#path-variables) |
| `**` (last segment only) | Zero or more trailing segments |

| Pattern | `order` (empty id) | `order/42` | `order/42/items` |
|---|---|---|---|
| `order` | yes | | |
| `order/*` | | yes | |
| `order/{orderId}` | | yes | |
| `order/**` | yes | yes | yes |
| `order/*/items` | | | yes |

Ids split on `/` and compare literally (no decoding, no trimming). `type` cannot be `http` or contain `:`. Literals
cannot contain whitespace or control characters; escape `*`, `?`, `{`, `}`, and
[reserved characters](#reserved-characters) (`file/a\(1\).txt`).

### HTTP paths

`http:path:<pattern>` matches `http` resources after pipeline path normalization
([Web integration](../integration/web.md)). Empty non-trailing segments, encoded `/`, and `\` are rejected with `400`
before matching.

Trailing `/` behavior:
- **ALLOW and boundaries**: trailing `/` is significant (`/admin` does not match `/admin/`; `/admin/**` matches both).
- **DENY and rate limit rules**: trailing `/` is ignored on both path and pattern (`/orders/{id}` matches
  `/orders/123/` capturing `123`; `/orders/` matches `/orders`; root `/` keeps its `/`).

Supported Spring `PathPattern` subset:

| Element | Matches |
|---|---|
| literal segment | Exact segment |
| `?` | One character |
| `*` inside a segment | Zero or more characters (e.g. `/files/*.pdf`) |
| `*` as a whole segment | One segment |
| `{name}` | One segment, captured |
| `**` or `{*name}` | Zero or more segments (`{*name}` captures the rest); first or last only, at most one per pattern (`/admin/**` also matches `/admin`). |

Rejected at compile time: `{name:regex}`, empty patterns, segments matching empty strings other than bare `*` (e.g.
`{a}{b}`, `*{a}`), `{}` or `{*}`, unpaired UTF-16 surrogates, unescaped [reserved characters](#reserved-characters),
and patterns that can match no normalized path (containing `\`, `;`, control characters, `.` or `..` segments, or
segments exceeding 256 characters).

Pattern objects (valid for `http:path:` only):

```json
{ "pattern": "http:path:/Reports/{id}", "caseSensitive": false, "decodeAndParseSegments": true }
```

| Option | Default | Meaning |
|---|---|---|
| `caseSensitive` | `true` | `false` folds ASCII case on literals. Valid on DENY too (use `false` if backends route case-insensitively). |
| `decodeAndParseSegments` | `true` | `true` matches percent-decoded segments without `;` path parameters; `false` matches raw segments (except `%2F` reads as `/` and raw segments > 256 characters never match). **Allowed on ALLOW only**: fails compilation on DENY and rate limit rules so percent-encoded spellings (e.g. `/%61dmin/users`) cannot bypass them. |

### Path pattern bounds

Fixed compile-time limits bounding per-request matching cost:

| Bound | Limit |
|---|---|
| `http:path:` pattern length | ≤ 2,048 characters after `http:path:` (escapes count as 1 character) |
| Typed resource pattern length | ≤ 2,058 characters (escapes count as 1 character) |
| Mixed glob segment (`*`, `?`, or `{name}` mixed with text, e.g. `report-*.pdf`) | ≤ 16 parts (each wildcard/capture and literal run; consecutive `*` collapse: `a**b` → `a*b`) |
| Total glob units per document (policies, boundaries, rate limits) | ≤ 2,048 units (per mixed segment: `parts + literalChars`, e.g. `report-*.pdf` = 3 + 11 = 14). Segments after a leading `**`/`{*name}` and rate limit rules keyed on a captured variable count twice. |

Pure literal segments, whole-segment `*`/`{name}`, `**`, and `{*name}` cost 0 units. Stored documents exceeding these
bounds fail installation and fail closed. Each policy evaluates at most once per pass per binding document (plus once
for attachments), keeping worst-case matching bounded (~0.5 ms per request at max budget on 256-char segments).

### Reserved characters {#reserved-characters}

`[ ] ( ) | ! ^ $ \` are reserved in all patterns (HTTP paths, typed resources, actions, route paths, and route resource
literals). Any unescaped occurrence fails compilation with the character and position.

Escape with `\` before any of `[ ] ( ) | ! ^ $ \ * ? { }`; any other escape fails compilation. Escaped `*`, `?`, `{`,
`}` match literally (required inside action service/verb names).

| Intended match | Pattern | JSON string |
|---|---|---|
| `/odata/$metadata` | `http:path:/odata/\$metadata` | `"http:path:/odata/\\$metadata"` |
| `/files/a(1).txt` | `http:path:/files/a\(1\).txt` | `"http:path:/files/a\\(1\\).txt"` |
| `/Products(42)`, capturing `42` | `http:path:/Products\({id}\)` | `"http:path:/Products\\({id}\\)"` |
| literal `*` segment | `http:path:/files/\*` | `"http:path:/files/\\*"` |
| HTTP method `M!` | `http:M\!` | `"http:M\\!"` |

Escaped characters match their decoded equivalents (`\(` matches `(` and `%28`). HTTP path patterns cannot escape `\`
(no request path contains `\`); typed resources and actions can. `cosec-migrate` escapes reserved characters from 7.x
patterns, and `cosec-openapi` escapes literals outside OpenAPI templates.

## Path variables

`{name}` (typed or HTTP) and `{*name}` (HTTP) capture a variable readable only by that statement's `condition` or rate
limit rule's `key` as `resource.var.<name>`:

```json
{
  "name": "own-profile",
  "effect": "allow",
  "action": "http:*",
  "resource": "http:path:/users/{userId}/**",
  "condition": { "eq": ["resource.var.userId", { "attr": "subject.id" }] }
}
```

- **Universal capture**: every resource pattern on the statement must capture every `resource.var.<name>` it reads, or
  compilation fails. Policy-level conditions cannot read path variables.
- **Multiple resource patterns**: equivalent to one statement per pattern. The condition runs against each matching
  pattern's captures in written order and matches if any holds; if none holds and any evaluation errored, the statement
  errors (DENY → Indeterminate, ALLOW → no match), so pattern order never changes the decision.
- **Rate limit `key`**: uses the first pattern (in written order) whose captures satisfy the rule's condition.
- **Naming & values**: Java identifier plus `-`, captured at most once per pattern. Captured values are decoded segment
  values (`{*name}`: rest of path) and are only compared, never interpreted as patterns.

## Conditions

A JSON object with exactly one operator (`ignoreCase` may accompany `eq` or `prefix`). All paths and operand types are
checked at compile time.

```json
{ "and": [
  { "eq": ["subject.authenticated", true] },
  { "in": ["scope.space", ["team-a", "team-b"]] },
  { "not": { "cidr": ["environment.ip", ["10.0.0.0/8"]] } },
  { "eq": ["resource.var.ownerId", { "attr": "subject.id" }] }
] }
```

### Operators

| Operator | Form | True when | Attribute types |
|---|---|---|---|
| `eq` | `[attribute, literal]` | Value equals literal. `"ignoreCase": true` (String only) folds ASCII case ([Case folding](#case-folding)). | String, Bool, Ip |
| `eq` | `[attribute, {"attr": attribute}]` | Both values present and equal (same type). | String, Bool, Ip |
| `in` | `[attribute, [literals]]` | Value is in list (1..`maxInValues`). | String, Bool, Ip |
| `in` | `[literal, attribute]` | Set contains string literal. | Set |
| `prefix` | `[attribute, "text"]` | Value starts with text (`ignoreCase` allowed on String). On `Labels`, matches whole labels (`com.example` matches `example.com` and `api.example.com`, not `badexample.com`). | String, Labels |
| `cidr` | `[attribute, ["block", ...]]` | IP is in one of the IPv4/IPv6 CIDR blocks (1..`maxCidrBlocks`). | Ip |
| `time` | `{...}` | Request time falls in window ([Time conditions](#time-conditions)). | |
| `exists` | `"attribute"` | Attribute is present (for `Labels`, its host is present). | any |
| `and` | `[conditions]` | All true (≥ 1, short-circuits left to right on first false). | |
| `or` | `[conditions]` | Any true (≥ 1, short-circuits left to right on first true). | |
| `not` | `condition` | Operand is false. | |

Literals are JSON strings or booleans only (never numbers; strings are never coerced to booleans). There is no `true`
or `false` condition; omit `condition` instead.

### Case folding

`ignoreCase` folds only ASCII `A`–`Z` (`Ärzte` does not match `ärzte`, and U+212A `K` / U+017F `ſ` do not match ASCII
`k`/`s`). A non-ASCII letter with `ignoreCase` fails compilation wherever missing a spelling could widen access:

- a DENY condition at even `not` depth (0, 2, …);
- an ALLOW condition at odd `not` depth;
- a rate limit rule condition (same polarity as DENY);
- a policy condition in the polarity of each statement it guards.

List all spellings explicitly with `in` (or `or` of `prefix`) without `ignoreCase`. In the narrowing direction (e.g.
positive ALLOW), it compiles and control-plane validation emits a warning. Pure-ASCII literals with `ignoreCase`
compile anywhere.

### Attributes

| Attribute | Type | Value |
|---|---|---|
| `subject.id` | String | Principal id; absent for anonymous principals. Literals compared to it must not start with `(` (use `subject.authenticated` instead). |
| `subject.tenant` | String | Request tenant (`(0)` when anonymous). |
| `subject.authenticated` | Bool | Whether a credential was accepted. |
| `subject.roles` | Set | Principal's bare role ids across all spaces. |
| `subject.scopedRoles` | Set | Roles as claimed: `role` (default space) or `role@space`. |
| `subject.attributes.<name>` | String | Token `attributes` entry as text ([Authentication](../integration/authentication.md)). |
| `scope.tenant` | String | Same as `subject.tenant`. |
| `scope.app` | String | Request app; absent if none. |
| `scope.space` | String | Request space (`""` for default space). |
| `scope.roles` | Set | Principal's roles in the request's space. |
| `action.service`, `action.verb` | String | Service and verb parts of the action. |
| `resource.type`, `resource.id` | String | Type and id parts of the resource. |
| `resource.attributes.<name>` | String | **Compile error**: nothing populates resource attributes; encode facts in the resource id and read `resource.var.<name>` ([Object-level rules](../integration/checks.md#object-level-rules)). |
| `resource.var.<name>` | String | Captured [path variable](#path-variables). |
| `environment.ip` | Ip | Client IP ([Client IP behind proxies](../integration/web.md#client-ip-behind-proxies)). Absent if unreported; if host reports a non-IP string (e.g. `unknown`), treated as unavailable under `onMissing: indeterminate` (DENY → `503`). |
| `environment.time` | Instant | Request timestamp; readable only by `time`. |
| `environment.device` | String | `CoSec-Device-Id` parameter; absent when empty. |
| `environment.blocked` | Bool | Whether the blacklist blocks the request. |
| `http.header.<name>` | String | Request header `<name>`; absent if not sent ([Headers](#headers)). |
| `http.origin`, `http.referer` | String | `Origin` and `Referer` headers. |
| `http.origin.host`, `http.referer.host` | String | Lowercase host of `Origin`/`Referer` URL without trailing dot (`evil.com.` → `evil.com`); absent if not a URL with a host. |
| `http.origin.host.labels`, `http.referer.host.labels` | Labels | Reversed lowercase host labels (`api.example.com` → `com.example.api`); for `prefix`. |
| `request.attributes.<name>` | String | Host-supplied non-HTTP request attributes. Gateway sets `request.attributes.cosec.audit.routeId` (route id) and `request.attributes.cosec.identity.forward` (`true` on forwarded-identity routes: `lb://` or metadata `cosec-identity: true`; `false` otherwise). WebFlux and WebMvc set none. |
| `ext.<provider>.<name>` | declared | [External attribute](#external-attributes-and-onmissing). |

Any attribute path outside this table fails compilation.

### Headers

Header names must be ASCII tokens (RFC 9110: letters, digits, ``!#$%&'*+-.^_`|~``) and fold ASCII case only
(`http.header.X-Team` = `http.header.x-team`).

**Blocked credential headers**: conditions and rate limit `key`s cannot read `authorization`, `proxy-authorization`,
`cookie`, `set-cookie`, `x-api-key`, `cosec-identity`
([`ConditionChecker.CREDENTIAL_HEADERS`](https://github.com/Ahoo-Wang/CoSec/blob/main/core/model/src/main/kotlin/me/ahoo/cosec/model/condition/ConditionChecker.kt)),
or the custom header set by `cosec.pipeline.api-key-header` (in any case). Any document referencing them fails
compilation.

**Duplicate headers**: identical copies yield that value. Conflicting copies cause `400` (`invalid-request`) before
evaluation whenever any statement, policy condition, boundary, or rate limit `key` in the request's documents reads
that header (regardless of effect or match, preventing oracle leaks).

### Matching roles

Prefer [role bindings](./role-permissions.md) over conditions for role grants. When a condition must inspect roles:

```json
{ "in": ["auditor", "scope.roles"] }
```

Use `scope.roles` for the request's space, `subject.roles` across all spaces, or `subject.scopedRoles` for `role@space`
entries. Anonymous principals have empty role sets.

### Absent values

An attribute is absent when the request has no value (e.g. `subject.id` for anonymous callers, `scope.app` without an
app). Anonymous principal id `(0)` is never visible to documents: comparing `subject.id` against any literal starting
with `(` fails compilation; use `{"eq": ["subject.authenticated", false]}`.

- `eq`, `in`, `prefix`, `cidr`, `time`, and `exists` evaluate to `false` on absent values.
- Absent equals nothing (neither `""` nor another absent value).
- `not` negates normally, so `{"not": {"eq": [...]}}` evaluates to `true` when the attribute is absent.

### Time conditions

`time` evaluates `environment.time`. At least one of `notBefore`, `notAfter`, `daysOfWeek`, or `from`/`to` is required.

| Field | Meaning |
|---|---|
| `notBefore` | ISO date-time; false before it (interpreted in `zone` if offset omitted). |
| `notAfter` | ISO date-time; false at or after it. Must be after `notBefore`. |
| `zone` | Time zone id: `UTC` (default), offset (`+08:00`, `UTC+8`), or region (`Asia/Shanghai`). |
| `daysOfWeek` | Non-empty array of uppercase `MON` … `SUN`. |
| `from`, `to` | Time of day (`HH:mm`, `HH:mm:ss`, or `HH:mm:ss.fff`); both or neither, must not be equal. Window is `[from, to)`. When `from > to`, crosses midnight and the post-midnight span belongs to the start day. |

```json
{ "time": { "zone": "Asia/Shanghai", "daysOfWeek": ["MON", "TUE", "WED", "THU", "FRI"], "from": "09:00", "to": "18:00" } }
```

### External attributes and onMissing

`ext.<provider>.<name>` attributes are supplied by an `AttributeProvider` ([Extending](../architecture/extending.md)),
fetched only when candidate statements reference them. Declared types: `string`, `bool`, `stringSet`, `ip`. Unregistered
paths (neither a provider nor platform [`attributes`](#limits-and-attributes)) fail compilation. Keep provider sets
identical across all hosts and the control plane ([Shadow mode](./testing.md#trying-changes-in-shadow-mode)).

When a provider returns no value, the attribute is *absent*. When a provider fails, times out, or is not invoked, the
attribute is *missing* and `onMissing` applies:

| `onMissing` | DENY | ALLOW |
|---|---|---|
| `indeterminate` (default) | Decision becomes Indeterminate (`503`) unless another DENY matches. | Skipped; if nothing else permits, decision is Indeterminate (`503`). |
| `nomatch` | DENY does not match while missing. Requires `onMissingConfirmed` (written by the control plane after author confirmation; [Changes](./testing.md#changes)). | Skipped; request decided without it. |

A missing attribute never turns Deny or Indeterminate into Permit, except via a confirmed `nomatch` DENY.

### Limits

Compile-time bounds on every condition, configurable in the platform document's [`limits`](#limits-and-attributes):

| Limit | Default | Bounds |
|---|---|---|
| `maxNodes` | 64 | Nodes in one condition. |
| `maxDepth` | 8 | Nesting depth of one condition. |
| `maxInValues` | 1024 | Literals in one `in`, or entries in `time.daysOfWeek`. |
| `maxCidrBlocks` | 256 | Blocks in one `cidr`. |
| `maxLiteralBytes` | 1024 | UTF-8 bytes of one literal or attribute path. |
| `maxCost` | 256 | Sum of node weights: `and`/`or`/`not`/`exists` = 1; `eq`/`prefix` = 2; `in`/`cidr` = 4; `time` = 8. |

## Ids and special values {#ids-and-special-values}

Every id in a document must exclude control characters (`U+0000`–`U+001F`, `U+007F`–`U+009F`) and unpaired UTF-16
surrogates (covering policy ids, statement names, binding ids/subjects/app/space/policy, boundaries, role
ids/app/space/permissions, catalog permission ids, external attribute paths, condition/rate-limit attribute paths, and
path variable names). Violations fail compilation with escaped output (e.g. `\u000A`). Display fields (`name`,
`description`) allow arbitrary well-formed text, including emoji surrogate pairs.

| Kind | Allowed | Rejected |
|---|---|---|
| Tenant, app | ≤ 128 chars, single path segment | Blank, `*`, `:`, `/`, control chars, unpaired surrogates |
| Principal | Non-empty string, unique per tenant | Starting with `(` in tokens or bindings |
| Space | Any string (`""` = default space) | `*`, starting with `(` |
| Role | Non-empty string | `*`, `@` |

| Reserved value | Where | Meaning |
|---|---|---|
| `*` | Binding `subject`, `app`, `space`; patterns | Wildcard ("any"); never a literal id |
| `(0)` (tenant) | Tenant documents, security context | Default tenant (anonymous callers and tenantless credentials) |
| `(0)` (principal) | Security context, decision events | Anonymous principal (not visible to documents; see [Absent values](#absent-values)) |
| `(platform)` | Tenant id | Platform tenant (system operators) |
| `""` | `scope.space`, binding `space`, role claims without `@` | Default space |
| `(default)` | Control-plane resource names (`scope/<tenant>/<app>/(default)`) | Resource-name spelling of default space; never a request space |
| `cosec:…` | Policy ids | [Built-in policies](../guide/security-model.md#built-in-policies) |

All ids starting with `(` are reserved for CoSec ([Concepts](../guide/concepts.md#tenant)).

## Bindings

A binding attaches a `policy` to a `subject` within an `app` and `space`.

| Field | Type | Default | Meaning |
|---|---|---|---|
| `id` | string | required | Unique in its document. Control plane refuses new ids starting with `cosec:`, `g:`, `r:`, or `role:`. |
| `subject` | `"*"` or object | required | Grant target (table below). |
| `app` | string | required | App id or `*` (never empty). |
| `space` | string | required | Space id, `""` (default space), or `*` (any space). Cannot start with `(`. |
| `policy` | string | required | Policy id. |
| `expiresAt` | string | none | ISO-8601 instant after which the binding stops applying. |
| `breakGlass` | boolean | `false` | Break-glass binding ([Security model](../guide/security-model.md)). |

`app` and `space` compare case-sensitively.

| `subject` | Platform | App | Tenant |
|---|---|---|---|
| `"*"` (`Anyone`, including anonymous) | yes | | yes |
| `{"principal": "<id>", "tenant": "<tenant>"}` | yes (`tenant` required) | | yes (`tenant` optional; defaults to this tenant) |
| `{"role": "<id>"}` (optional `"tenant"`) | | yes (no `tenant` = any tenant) | yes (no `tenant` = this tenant) |

Compile-time rejections: tenant bindings naming another tenant, app bindings naming another app, role bindings in
`platform`, and principal bindings whose id starts with `(` (use `"*"` + `subject.authenticated` for anonymous
requests).

Allowed `policy` targets:
- a policy in the same document;
- in app or tenant documents, a platform policy (resolved per request; if missing at runtime, Indeterminate `503`
  unless a DENY matches; control plane blocks broken refs and deleting referenced platform policies);
- an app permission policy (`perm:<appId>/<permission>`), only in `app:<appId>` or in a tenant document with `app` set
  to `<appId>` ([Tenant role bindings](./role-permissions.md#tenant-role-bindings));
- `cosec:root` (break-glass bindings only); `cosec:platform-admin` (only in `platform` or `tenant:(platform)`);
  `cosec:tenant-admin` and `cosec:tenant-viewer`.

Boundary policies and `cosec:blacklist` can never be bound. Break-glass bindings are allowed only in `platform`, must
target a `(platform)` principal, and require `expiresAt`. A document holds at most **1,000** principal bindings.

## Attachments

Principals may carry direct policy attachments via token `policies` claims or `MembershipProvider`
([Authentication](../integration/authentication.md)). Attachments apply across every app and space. The named policy
must have `attachable: true` and exist in the principal's tenant document or `platform`; otherwise evaluation yields
Indeterminate (`503`) unless a DENY matches. Anonymous principals have no attachments.

## Catalogs

An app document's `catalog` lists permissions for consoles and generators; entries with `action` also define
`perm:<appId>/<id>` as one non-attachable ALLOW statement ([Short-form permissions](./role-permissions.md#short-form-permissions)).

| Field | Type | Meaning |
|---|---|---|
| `groups` | array, required | Permission groups. |
| `groups[].name` | string, required | Group name. |
| `groups[].description` | string | Display description. |
| `groups[].spaced` | boolean, default `false` | If `true`, short-form permissions apply in any space of a holding role; if `false`, adds `{ "eq": ["scope.space", ""] }` (default space only). |
| `groups[].permissions` | array, required | Permission entries. |
| `groups[].permissions[].id` | string, required | Permission id (policy `perm:<appId>/<id>`). |
| `groups[].permissions[].name`, `.description` | string | Display metadata. |
| `groups[].permissions[].action` | action pattern or non-empty array | Defines the permission inline. Cannot duplicate `id` or coexist with a hand-written policy of the same id. |
| `groups[].permissions[].resource` | statement `resource`; requires `action` | Absent: any resource. |

Entries without `action` are display-only unless backed by a hand-written policy; roles cannot reference undefined
entries.

## Roles

Compact role definitions in app documents (system roles) and tenant documents (custom roles); see
[Roles](./role-permissions.md#roles).

| Field | Documents | Type | Meaning |
|---|---|---|---|
| `id` | both | string, required | Unique in document; not `*`, no `@`. |
| `app` | tenant | string, required | Valid app id. |
| `space` | tenant | string | Absent: any space; otherwise exact space (`""` = default space); not reserved. |
| `name`, `description` | both | string | Display metadata. |
| `permissions` | both | array of ids, or `"*"` (app only) | Catalog permission ids (may be empty). |

Expansion derives one binding per permission (`role:<roleId>@<app>:<permission>`) after hand-written bindings, pointing
to `perm:<app>/<permission>` for that role (`app` = role's app, `space` = role's `space` or `*`). Collisions with
hand-written binding ids fail compilation; `role:` is reserved. Roles may derive at most **50,000** bindings per
document.

## Rate limit rules

Ordered array `rateLimits` of at most **64** rules per document ([Rate limiting](./rate-limiting.md)). Every matching
rule spends one permit on a permitted request.

| Field | Type | Default | Meaning |
|---|---|---|---|
| `id` | string | required | `[A-Za-z0-9_.-]+`, unique in document. |
| `action` | action pattern or non-empty array | required | Matching actions. |
| `resource` | resource pattern or non-empty array | any resource | Matching resources (bare resource type fails compilation). |
| `condition` | condition | always true | Matched with DENY polarity. |
| `onMissing` | `"indeterminate"` or `"nomatch"` | `"indeterminate"` | Missing external attribute: `indeterminate` defers to `strictFailure`; `nomatch` skips the rule (platform document only). |
| `key` | attribute path | one shared bucket | `String` or `Ip` attribute selecting the bucket. `resource.var.<name>` must be captured by every resource pattern; uses the first matching pattern whose captures satisfy `condition`. |
| `permitsPerSecond` | number | required | `> 0`; `permitsPerSecond × windowSeconds <= 2⁶³`. |
| `windowSeconds` | integer | `1` | `1`..`86400` (one day). |
| `strictFailure` | boolean | `false` | `true` returns `503` when limiter cannot count; `false` skips rule. |

## Platform sections

### Limits and attributes

`limits` configures [condition limits](#limits) (enforced at compile time) and [entry budgets](#entry-budgets)
(enforced by the control plane). `attributes` declares external attributes documents may read:

```json
{ "path": "ext.geo.country", "type": "string" }
```

`path` is `ext.<provider>.<name>` (unique); `type` is `string`, `bool`, `stringSet`, or `ip`. Changing `limits` or
`attributes` triggers recompilation of all app and tenant documents on every host; any document that no longer compiles
fails closed (the control plane warns when checking such a change).

### Entry budgets {#entry-budgets}

Control-plane limits in `limits`, enforced on proposals, `:apply`, `:rollback`, `:rebase`, and `:publish` (compilers
and hosts do not enforce them, so existing stored documents over a lowered budget continue serving):

| Budget | Default | Bounds |
|---|---|---|
| `maxPolicies` | 10,000 | Hand-written policies + short-form catalog permissions (`action`). |
| `maxStatements` | 20,000 | Total statements across those policies (each short-form permission = 1). |
| `maxRoleBindings` | 20,000 | Hand-written role bindings + bindings derived from `roles` (`"*"` counts every defined catalog permission). |
| `maxAnyoneBindings` | 1,000 | Bindings with `subject: "*"`. |
| `maxChangeOperations` | 20,000 | Operations in a client-proposed change (`:apply` and `:rollback` are bounded by the document budgets instead). |

Counts are evaluated after role and short-form expansion (principal bindings have a separate hard limit of 1,000; see
[Performance](../architecture/overview.md#what-checking-a-change-costs)). Enforcement rules:

- **Ceiling**: a candidate's count must not exceed `max(budget, headCount)`.
- **Over budget**: raising a count above its budget returns `422` (`V2` finding at `$.policies` or `$.bindings`) and
  keeps the change in draft.
- **Grandfathered documents**: a document already over budget may still be edited or shrunk; changes that do not
  increase any over-budget count pass with a `V2` warning. `:rollback` obeys the same ceiling against current head.
- **`maxChangeOperations`**: proposals exceeding it fail immediately with `400` before authorization or execution.

### Boundaries

A boundary caps what a tenant may be permitted. Defined only in `platform` with `"boundary": true`, ALLOW statements
only (≤ 64), never attachable, never bound. `boundaries.default` sets the default boundary for all tenants; a tenant
document's `boundary` string overrides it for that tenant. `(platform)` has no boundary. A Permit holds only if a
statement in the tenant's boundary also matches; otherwise it becomes Deny (or Indeterminate if a boundary statement
fails or the named boundary is missing).

Note: `boundary` is a boolean on a policy object and a string (platform boundary id) at the top level of a tenant
document.

Example platform document:

```json
{
  "schema": 2,
  "revision": 12,
  "publishedAt": "2026-11-01T08:00:00Z",
  "limits": { "maxCost": 128 },
  "attributes": [{ "path": "ext.geo.country", "type": "string" }],
  "boundaries": { "default": "boundary-standard" },
  "policies": [
    {
      "id": "deny-admin-outside-office",
      "statements": [
        {
          "effect": "deny",
          "action": "*",
          "resource": "http:path:/admin/**",
          "condition": { "not": { "cidr": ["environment.ip", ["10.0.0.0/8"]] } }
        }
      ]
    },
    {
      "id": "public-health",
      "statements": [{ "effect": "allow", "action": "http:GET", "resource": "http:path:/actuator/health" }]
    },
    {
      "id": "boundary-standard",
      "boundary": true,
      "statements": [{ "effect": "allow", "action": ["http:*", "order:*"] }]
    }
  ],
  "bindings": [
    { "id": "deny-admin", "subject": "*", "app": "*", "space": "*", "policy": "deny-admin-outside-office" },
    { "id": "health", "subject": "*", "app": "*", "space": "*", "policy": "public-health" },
    {
      "id": "ops-platform-admin",
      "subject": { "principal": "ops-1", "tenant": "(platform)" },
      "app": "*",
      "space": "*",
      "policy": "cosec:platform-admin"
    }
  ]
}
```

## Provenance

Audit metadata written by the control plane and `cosec-migrate`; has no effect on evaluation.

| Field | Meaning |
|---|---|
| `parent` | `{"revision", "digest"}` of the replaced head (`digest`: `SHA-256:` + 64 lowercase hex digits); absent on revision 1. |
| `change` | Change id that produced this revision. |
| `kind` | `PUBLISH`, `ROLLBACK`, `BREAK_GLASS`, `EXPIRE`, `MIGRATE`, or `BOOTSTRAP`. |
| `publishedBy` | `{"tenant", "principal"}`. |
| `approvedBy` | Array of approver `{"tenant", "principal"}` actors, when approval applied. |
| `shadow` | `{"window", "skipped"}`: shadow window id or skipped flag. |

## Publishing documents

Documents live in Redis and are written only through the control plane (`cosec-control`) or `cosec-migrate publish` /
`bootstrap` ([Storage](../operations/storage.md)). The control plane validates, compiles, and optionally shadows every
change before publish ([Testing policies](./testing.md)).

## JSON Schema

[`schema/8.1/`](https://github.com/Ahoo-Wang/CoSec/tree/main/schema/8.1) holds the JSON Schemas for the 8.1 release
line (served at `https://cosec.ahoo.me/schema/8.1/<file>`, which is also each file's `$id`; earlier lines such as
`schema/8.0/` remain immutable at their own path). `8.1` names the CoSec release line, not the document's `schema: 2`.

| File | Validates |
|---|---|
| `cosec-snapshot-document.schema.json` | Platform, app, or tenant document |
| `cosec-binding.schema.json` | Single binding |
| `cosec-catalog.schema.json` | App catalog |
| `cosec-identity.schema.json` | Forwarded `CoSec-Identity` JSON payload |
| `definitions.schema.json` | Shared definitions |
| `problem.schema.json` | Error response body ([Web integration](../integration/web.md)) |

Because documents reject unknown fields, do not add `$schema` inside a document. Map the schema in your editor instead
(e.g. VS Code `settings.json`):

```json
{
  "json.schemas": [
    {
      "fileMatch": ["policies/*.json"],
      "url": "https://cosec.ahoo.me/schema/8.1/cosec-snapshot-document.schema.json"
    }
  ]
}
```

Schemas are generated from
[`DocumentFormats`](https://github.com/Ahoo-Wang/CoSec/blob/main/core/document/src/main/kotlin/me/ahoo/cosec/document/format/DocumentFormats.kt)
and verified against the codecs by conformance tests. Passing JSON Schema is necessary but not sufficient — schema
validation cannot check document-kind consistency, unique ids, cross-document references, valid time zones or calendar
dates, `from != to` / `notBefore < notAfter`, path-variable scope, or condition operand types. Compile the document to
verify those ([Validating policies](./testing.md#validating-policies)).

**Next:** grant permissions by role instead of per principal, in [Role permissions](./role-permissions.md).
