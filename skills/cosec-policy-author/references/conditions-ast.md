# Actions, Resources, Conditions (AST), Limits and External Attributes

## Actions and resources

- **Action:** `service:verb`, `service:*` or `*`; compared exactly, case included. HTTP actions are `http:GET`,
  `http:POST`, ..., and `http:*`. Never `http:HEAD` or a lower-case `http` verb (`http:get`): a HEAD request is decided
  as GET and a lower-case method is refused, so such a statement matches nothing and does not compile (`DOC-8`).
- **Resource:** a typed pattern `type/segment/...` where a segment is a literal, `*` (one non-empty segment), `{name}`
  (one segment, captured) or a final `**`; or `http:path:<pattern>` (Spring-like: literals, `?`, `*`, `{name}`, `**`
  and `{*name}` at the start or end; no `{name:regex}`, and no half of a surrogate pair without the other: write an
  emoji whole). An object form adds `caseSensitive` and `decodeAndParseSegments` (both default `true`) to an
  `http:path:` pattern.
- **Reserved characters (`DOC-15`):** `[ ] ( ) | ! ^ $ \` unescaped do not compile in any pattern (path, typed resource,
  action, route map). Escape as text with a backslash, as `*`, `?`, `{` and `}` too: `http:path:/odata/\$metadata`,
  `http:path:/files/a\(1\).txt`, `http:path:/Products\({id}\)` (in JSON the backslash is doubled:
  `"http:path:/odata/\\$metadata"`). A backslash before anything else does not compile. A path pattern that matches no
  request path does not compile either: a `\`, a `;`, a control character, a `.` or `..` segment, or a segment longer
  than 256 characters.
- **Pattern bounds (`DOC-4`):** an `http:path:` pattern is at most 2,048 characters; a segment that mixes `*`, `?` or
  `{name}` with text (`report-*.pdf`) has at most 16 parts (consecutive `*` counting once); one document's such segments
  hold at most 2,048 glob units in all, a unit per part and per character of their text (`report-*.pdf` is 14), twice
  after a leading `**`. Prefer whole-segment `*`, `{name}` and `**`, which cost nothing, and keep glob text short.
- **DENY and rate-limit safety:**
  - A DENY on a bare type (`order`) does not compile: it would only cover the empty id. Write `order/**`.
  - A DENY (or a rate limit rule) with `"decodeAndParseSegments": false` does not compile (`DOC-14`): it matches the
    path still percent-encoded, so `/%61dmin/users` escapes a DENY on `/admin/**`. Only an ALLOW may turn decoding off.
    `caseSensitive` defaults to `true` on a DENY too: write `false` when a backend routes paths ignoring case.
- **Identifiers (`DOC-13`):** no id holds a control character or an unpaired surrogate (policy ids, statement names,
  binding ids and subjects, roles, catalog permission ids, declared attributes, attribute paths and path variable
  names). A role's or catalog entry's `name` and `description` are display text and may hold anything.
- **Route map namespaces:** on WebFlux and WebMvc hosts a route map (`cosec-routes.json`) maps method and path to
  `service:verb` on a typed resource (`order/{orderId}`); unmapped requests keep `http:<METHOD>` on `http:path:<path>`.
  A Spring Cloud Gateway host loads no route map: every request is in `http`. A statement on `http:*` never applies to
  a route-mapped request, and `service:verb` never applies to an unmapped one.
- **Captured variables:** `{orderId}` in a resource (or route map path) is read as `resource.var.orderId`, only by the
  statement whose own patterns capture it, and only if **every** resource pattern of that statement captures it. Values
  are compared with `eq`; they never become part of a pattern. With several resource patterns, the condition is tested
  under each matching pattern's captures and matches if any holds, so pattern order never changes the decision.

## Condition AST operators

One object with exactly one operator. Literals keep their JSON type: `"true"` is not `true`.

| Operator | Form | Notes |
|---|---|---|
| `eq` | `{"eq": [attr, value]}`, optional sibling `"ignoreCase": true` | value is a string, a boolean, or `{"attr": path}` of the same type; string, bool and IP attributes. `ignoreCase` folds ASCII only: with a letter beyond ASCII (`Ärzte`) it does not compile in a DENY, a rate limit rule or an ALLOW under `not` (`DOC-9`); list spellings with `in` |
| `in` | `{"in": [attr, [values]]}` or `{"in": ["literal", setAttr]}` | value is one of them; or the set contains the literal |
| `prefix` | `{"prefix": [attr, "text"]}`, optional `ignoreCase` (ASCII only, as for `eq`) | strings; on `*.host.labels` a prefix of whole labels (`com.example`) |
| `cidr` | `{"cidr": [ipAttr, ["10.0.0.0/8", ...]]}` | IPv4 and IPv6 blocks |
| `time` | `{"time": {...}}` | at least one of `notBefore` (inclusive), `notAfter` (exclusive), `daysOfWeek` (exactly `MON`..`SUN`), `from`/`to` (`HH:mm`, may cross midnight); `zone` default `UTC` |
| `exists` | `{"exists": attr}` | the attribute has a value (the empty string counts) |
| `and`, `or` | `{"and": [c, ...]}` | at least one; left to right, short-circuit |
| `not` | `{"not": c}` | logical negation |

## Attributes

- `subject.id` (absent for an anonymous caller: never compare it with `(0)`, which does not compile (`DOC-11`); test
  `subject.authenticated` instead), `subject.tenant`, `subject.authenticated` (bool), `subject.roles` (bare role ids in
  any space), `subject.scopedRoles` (`role` / `role@space` as claimed), `subject.attributes.<name>` (token or API key
  attributes);
- `scope.tenant`, `scope.app`, `scope.space`, `scope.roles` (roles in effect in the request's space);
- `action.service`, `action.verb`, `resource.type`, `resource.id`, `resource.var.<name>` (a fact about a resource goes
  in its id and is read as a pattern variable, https://cosec.ahoo.me/integration/checks#object-level-rules;
  `resource.attributes.<name>` is set by nothing and does not compile, `DOC-10`);
- `environment.ip` (IP), `environment.time`, `environment.device`, `environment.blocked` (bool);
- `http.header.<name>` (case-insensitive), `http.origin`, `http.referer`, `http.origin.host`, `http.referer.host`
  (lower case), `*.host.labels`, `request.attributes.<name>` (the gateway sets `request.attributes.cosec.audit.routeId`
  and `cosec.identity.forward`: `true` on routes that receive forwarded identity, `false` on others; WebFlux and WebMvc
  set none).
  - A header sent more than once with different values has no value: when any document of the request's view reads it,
    whatever the effect, the request answers 400 `invalid-request` before evaluation (`PIP-12`); identical copies read
    as one.
  - **No attribute reference may read a credential header**, neither a condition nor a rate limit `key`:
    `http.header.authorization`, `proxy-authorization`, `cookie`, `set-cookie`, `x-api-key`, `cosec-identity` (any case)
    do not compile. Headers are client input: never treat one as identity.
- `ext.<provider>.<name>`: external attributes (below).

An unknown path, a type mismatch, or an invalid IP/CIDR literal does not compile. An **absent** attribute makes `eq`,
`in`, `prefix`, `cidr` and `exists` false; `not` makes that true, so an ALLOW written as `not ...` also allows requests
without the attribute. Prefer an ALLOW on the positive fact, and put negations in DENYs.

## Condition and document limits

Platform `limits` defaults (every document compiles against the platform's limits):

- **Per statement condition:** `maxNodes` 64, `maxDepth` 8, `maxInValues` 1024, `maxCidrBlocks` 256, `maxLiteralBytes`
  1024, `maxCost` 256.
- **Control-plane entry budgets (`CTL-40`, `CTL-41`):** per document `maxPolicies` 10,000, `maxStatements` 20,000,
  `maxRoleBindings` 20,000, `maxAnyoneBindings` 1,000, and `maxChangeOperations` 20,000 per change. A change may not
  raise a count over its budget; a document already over one is served, may change and may shrink. Hosts never enforce
  them. Split a large document by app or tenant before raising them.

## External attributes

`ext.<provider>.<name>` is fetched per request by an `AttributeProvider` registered in the service (for example
`ext.ip2region.country` or `ext.blacklist.*`). A path compiles only if a registered provider declares it or the platform
document declares it in `attributes`:

```json
"attributes": [ { "path": "ext.risk.score", "type": "string" } ]
```

Types are `string`, `bool`, `stringSet`, `ip`. Instances and the control plane compile against their own providers plus
the platform's declarations; the data plane still needs the provider to fetch it, or the attribute is unavailable.
Providers (and their types) must be identical on every instance and on the control host: a candidate an instance cannot
compile reports `CANDIDATE_ERROR`, blocks its shadow window and is never published.

When a statement's external attribute cannot be fetched (provider failed, timed out, not registered), `onMissing`
decides: `indeterminate` (default) answers 503 unless a DENY matches; `nomatch` treats the statement as not matching.
`onMissing` is allowed only on a statement whose condition reads an `ext.` attribute. A DENY with `nomatch` silently
stops denying during an outage, so it needs a confirmation recorded by the control plane (`onMissingConfirmed`); never
write that field by hand.
