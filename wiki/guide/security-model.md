---
title: "Security Model"
description: "Exactly when CoSec permits a request, when it denies one, and when it refuses to decide."
---

# Security Model

For security reviewers, architects and policy authors who need to know exactly when a request is allowed. This page is
the single home of CoSec's decision rules: evaluation order, deny-first, default deny, Indeterminate, platform
boundaries, built-in policies, break-glass, fail closed and its exceptions, and trust boundaries.

## Evaluation order

Every request goes through one pipeline regardless of adapter. Before the engine decides, the pipeline:

1. rejects an ambiguous path or `CoSec-*` parameter with `400`
   ([Web integration](../integration/web.md#the-request-path));
2. authenticates the credential. An invalid, expired or revoked credential does not stop the request: it proceeds as
   the anonymous principal ([Authentication](../integration/authentication.md));
3. resolves memberships and fetches stage-A attributes (such as the blacklist);
4. resolves the scope (tenant, app, space and roles in that space) via `ScopeResolver`. A rejected scope is a Deny
   ([Trust boundaries](#trust-boundaries));
5. reads the snapshot view: the platform document, the scope's tenant document, and the scope's app document when the
   scope has an app and either the principal holds any role in the scope's space or the tenant document binds one of
   that app's permission policies to `Anyone` or a principal. A blocked request reads the platform document only;
6. fetches the external attributes the candidate statements need.

The engine (`Evaluator`) then decides in two passes over the **candidates** (applicable policies):

1. **DENY pass.** Visits every candidate's DENY statements. The first match decides **Deny**.
2. If no DENY matched, any failed DENY (statement or guarding policy condition threw) or unresolved input
   ([Indeterminate](#indeterminate)) decides **Indeterminate**.
3. **ALLOW pass.** The first matching ALLOW statement decides **Permit**. A failed ALLOW counts as no match.
4. If no ALLOW matched, the decision is the **implicit deny** (Deny with no statement).
5. A Permit is checked against the tenant's [platform boundary](#platform-boundary), which can only turn it into Deny
   or Indeterminate.
6. A Permit carries matching rate-limit rules as post-Permit obligations
   ([Rate limiting](../policies/rate-limiting.md)). Deny and Indeterminate spend no permits.

```mermaid
flowchart TD
    REQ([Request with its scope<br>and snapshot view]) --> DP{A candidate DENY<br>matches?}
    DP -->|yes| DENY([Deny])
    DP -->|no| ERR{A DENY failed, or<br>an input is unresolved?}
    ERR -->|yes| IND([Indeterminate])
    ERR -->|no| AP{A candidate ALLOW<br>matches?}
    AP -->|no, one skipped for a<br>missing external attribute| IND
    AP -->|no| IMP([Deny: implicit])
    AP -->|yes| BD{Within the tenant's<br>boundary?}
    BD -->|yes| PERMIT([Permit, with its obligations])
    BD -->|no| DENY
    BD -->|boundary failed| IND
```

The pipeline turns the decision into a response: Permit proceeds, Deny answers `401` or `403`, and Indeterminate always
answers `503` ([Responses and status codes](../integration/web.md#responses-and-status-codes)).

### Candidates

Applicable policies are visited in a fixed order (`CandidateOrder`):

1. built-in blacklist policy `cosec:blacklist` ([Built-in policies](#built-in-policies));
2. `Anyone` bindings (`"subject": "*"`) in the platform document, then the tenant document;
3. the principal's attachments (`policies` membership claim) in claim order, then principal bindings in the platform
   and tenant documents;
4. role bindings in the app document, then the tenant document, for each role held in the request's space, in claim
   order;
5. the principal's [break-glass](#break-glass) bindings, last.

A binding applies only when its app and space match the scope (`*` matches any), any tenant restriction on a role
binding matches the principal's tenant, and it has not expired. Anonymous principals match only `Anyone` bindings.

For a credential with a role cap (an API key with `roles`), attachments and principal bindings participate in the DENY
pass only: a cap narrows grants and never lifts restrictions ([API keys](../integration/authentication.md#api-keys)).
`roles: []` leaves only `Anyone` grants minus any DENYs on the principal. Break-glass applies only to CoSec's own JWTs.

Candidate order never changes the decision kind, only which statement is reported when several match. Within one
document, a policy reached by multiple bindings is evaluated once per pass through the first binding in order, and a
duplicate attachment is evaluated once.

### Policy conditions

A policy's own `condition` runs at most once per request, and only after one of its statements matches on action and
resource. If it does not hold, none of the policy's statements match (DENYs included). If it throws, a DENY reached
through it counts as a failed DENY (`Indeterminate`), and an ALLOW as no match. Put DENYs that must always apply in a
policy without a condition.

### Statements with several resource patterns

A statement with multiple resource patterns behaves identically to one statement per pattern. When its condition reads
a [path variable](../policies/language.md#path-variables) and several patterns match, the condition is tested with each
matching pattern's captures in written order: any match succeeds; if none matches and any evaluation failed, the
statement fails (DENY → `Indeterminate`, ALLOW → no match). Pattern order never changes the decision.

## Deny first

An ALLOW never beats a matching DENY. Every candidate's DENY statements run before any ALLOW statement, regardless of
document, binding or attachment. Platform ALLOWs cannot override tenant DENYs, tenant ALLOWs cannot override platform
DENYs, and break-glass cannot override any DENY.

A matching DENY also beats everything that would otherwise produce `Indeterminate`: failed statements, missing
policies, unreadable documents, or unavailable external attributes.

**Why.** Adding a DENY can only narrow access, and adding an ALLOW can never undo an existing DENY. Reviewers never
have to reason about candidate order.

## Default deny

When no statement matches, the decision is an implicit deny. Access exists only where an ALLOW grants it: new
endpoints stay closed until opened, and pattern typos fail closed. Omitting `resource` is not a typo — an ALLOW without
`resource` grants its actions on every resource of every service ([Statements](../policies/language.md#statements)).

Implicit and explicit denies return the exact same HTTP response so callers never learn whether a DENY exists; they
differ only in audit and [explain](../integration/checks.md#explaining-a-decision).

## Indeterminate

`Indeterminate` means CoSec could not decide because an unchecked DENY might exist. It never permits and always answers
`503`. Without a matching DENY, the decision is `Indeterminate` when:

- a DENY statement or its policy condition fails;
- an attached or bound policy does not exist, or an attachment names a non-`attachable` policy;
- a policy id exists in both the tenant and platform documents with different content (neither silently wins);
- a required document could not be read, failed to compile, or was not loaded (an absent platform document counts as
  unreadable, never empty);
- the blacklist could not be read ([Blacklist](#blacklist));
- an ALLOW was skipped because a required external attribute was unavailable and no other ALLOW matched
  ([Missing external attributes](#missing-external-attributes));
- a boundary statement failed, or the tenant's boundary policy does not exist ([Platform boundary](#platform-boundary)).

The pipeline also produces `503` for unavailable pipeline stages listed in [Fail closed](#fail-closed).

## Fail closed

When CoSec cannot decide, it never permits. Every failure maps to an HTTP response in one place (`StatusMapping`), so
WebFlux, WebMvc and Gateway answer identically.

| What went wrong | Outcome |
|---|---|
| Ambiguous path or `CoSec-*` parameter | `400`, before authentication |
| Invalid, expired or revoked credential | Evaluated as anonymous: Permit proceeds; Deny answers `401` with the reason |
| Authenticator fails or exceeds authentication timeout (20 % of `cosec.pipeline.timeout`); API key store unreadable | `503` |
| Revocation store reports an error | `503` (see [documented exceptions](#the-two-documented-exceptions)) |
| Memberships cannot be resolved (no provider, failure/timeout, or token with both provider marker and claimed roles) | `503`, never "no roles" |
| Snapshot source fails | `503` |
| Installed document exceeds `cosec.authorization.snapshot.fail-closed.max-lag` without Redis confirmation | `503` for tenants in `cosec.authorization.snapshot.fail-closed.tenants` only; other tenants keep deciding on installed documents ([Storage](../operations/storage.md#how-instances-read-documents)) |
| Document, policy, statement, blacklist or boundary unreadable or failed | `Indeterminate` (`503`) unless a DENY matches |
| Attribute provider fails or times out | Only its own attributes become unavailable ([Missing external attributes](#missing-external-attributes)) |
| REQUIRED decision listener fails or times out on a Permit | `503` |
| Whole evaluation exceeds `cosec.pipeline.timeout` | `503` |
| Unmodelled exception (defect) | `500` |
| Client disconnects | Nothing written; handler not called |

Timeouts and defaults are in [Configuration](../operations/configuration.md). Redis outage behavior is in
[When Redis is unavailable](../operations/storage.md#when-redis-is-unavailable).

**Why.** Dependency outages must not open access. A `503` is visible and fixed; an unintended Permit goes unnoticed.

### The two documented exceptions

Two checks fail open by default so a brief Redis outage does not become a full outage for minimal security gain:

- **Token revocation during request verification.** When the revocation store is unreadable, the reader throws
  `RevocationUnavailableException` and request verification accepts the token. Signature and expiry are still verified,
  bounding exposure to the access-token lifetime. This applies to request verification only: token refresh fails when
  revocations are unreadable (a newly issued token would outlive the outage), and the control plane refuses to publish
  (`503`, [Testing policies](../policies/testing.md#approval)). Any other revocation error or undecodable record fails
  the request with `503` ([Logout and revocation](../integration/authentication.md#logout-and-revocation)). Set
  `cosec.authentication.revocation.fail-closed: true` to answer `503` instead. CoSec's reader budgets 30 % of the
  authentication timeout per read (300 ms at the default `5s` pipeline timeout, 60 ms at `1s`): lower deadlines hit
  this exception sooner.
- **Rate-limit rules without `strictFailure`.** When a rule cannot be counted (limiter fails, times out or is missing),
  it is skipped; `"strictFailure": true` answers `503` instead. Rate limits run only after a Permit, so skipping one
  never grants unauthorized access ([Rate limiting](../policies/rate-limiting.md)).

One operational continuity behavior sits alongside these: while Redis reload fails, instances keep deciding on already
installed documents; only tenants in `cosec.authorization.snapshot.fail-closed.tenants` (`*` for all) answer `503` past
`fail-closed.max-lag` (default 30 minutes). One opt-in lapse also exists: a DENY explicitly configured with
`onMissing: nomatch`, below. Nothing else fails open.

### Missing external attributes

When an external attribute (`ext.<provider>.<name>`) cannot be fetched, the statement's `onMissing` controls behavior:

- **`indeterminate`** (default): a DENY reading it counts as failed (`Indeterminate` unless another DENY matches). An
  ALLOW reading it is skipped; if no other ALLOW matches, the decision is `Indeterminate` (`503`, retryable) rather
  than implicit deny.
- **`nomatch`**: the statement does not match. Harmless on an ALLOW; on a DENY it lapses during provider outages, so a
  DENY with `onMissing: nomatch` compiles only with control-plane confirmation (`onMissingConfirmed`). Rate-limit rules
  may use `nomatch` only in the platform document.

A failing provider affects only its own attributes; other providers' attributes and DENYs still apply. Referencing an
undeclared `ext.` attribute fails compilation ([Policy language](../policies/language.md)).

## Built-in policies

Every platform document includes these built-in policies; no document may redefine them:

| Policy | Purpose |
|---|---|
| `cosec:blacklist` | DENY on all actions and resources when `environment.blocked` is true. Always candidate #0; cannot be bound. |
| `cosec:root` | ALLOW on all actions and resources. Bindable only via [break-glass](#break-glass); cannot be attached. |
| `cosec:platform-admin`, `cosec:tenant-admin`, `cosec:tenant-viewer` | Control-plane permissions: `cosec:*` actions on `doc/...` and `scope/...` resources ([Checks in code](../integration/checks.md#explaining-a-decision)). |

There is no root principal: no principal id, tenant or property bypasses policies. Emergency root access is a
time-bounded, audited break-glass binding to `cosec:root`.

### Blacklist

No blacklist provider is registered by default. Register a `BlacklistSource` bean (wrapped by the starter in
`BlacklistAttributeProvider`) to block principals (`<tenant>:<id>`), client IPs or devices (`CoSec-Device-Id`). Blocked
requests read only the platform document and hit `cosec:blacklist` — nothing, including break-glass, can permit them.

An unreadable blacklist never means "not blocked": the decision is `Indeterminate` (`503`) unless a DENY matches.

**Why first.** Blacklisting shuts out an actor or IP immediately during an incident; because deny wins, no policy can
override it.

## Break-glass

Break-glass grants a named principal a platform policy for a bounded emergency window:

- **Platform-only and expiring.** Exists only in the platform document, binds a principal, and requires `expiresAt`.
  Each instance checks expiry against its own clock (a lagging clock keeps applying it), and the binding remains in the
  document until revoked.
- **Root restricted to platform operators.** Binding `cosec:root` applies only to principals in `(platform)`.
- **Two-person creation.** Created only through the control plane: one person proposes, a second approves, lifetime
  capped by `cosec.control.break-glass.max-duration`, and both steps require a `REQUIRED` change listener. Revisions
  record `provenance.publishedBy` and `approvedBy`; the data plane does not verify provenance names because anyone with
  store write access could forge them. `cosec-migrate` never creates break-glass bindings (its writes record
  `cosec-migrate` as provenance actor outside the change log).
- **Last candidate, CoSec JWT only.** Evaluated last, so it permits only what nothing else permits, and every DENY
  still applies. Applies only to a person's token verified by CoSec's `JwtTokenVerifier` — never API keys, custom
  `TokenVerifier` tokens, or custom authenticators (credential method `jwt` is reserved for CoSec's verifier, and
  gateways forward `jwt` only for it).
- **Mandatory audit.** Every request permitted by break-glass must be recorded by at least one `REQUIRED`
  `DecisionListener` before proceeding (missing or failing → `503`). `AuthorizationChecker` returns `false` when only
  break-glass permits, because programmatic checks emit no audit event ([Checks in code](../integration/checks.md)).

**Trust-root boundaries.** A platform administrator holding `cosec:approve` (and `cosec:skip-shadow`) is the control
plane's trust root and can publish changes without grant analysis or a second approver — including a non-expiring
wildcard ALLOW without break-glass's time bound or REQUIRED audit. Enable `cosec.control.approval.four-eyes` where
second-person review is mandatory ([Testing policies](../policies/testing.md#approval)) and monitor the change log for
broad ALLOWs.

**Persons vs. workloads.** Only a person's credential can be the trust root or approve changes. Every credential
declares `PERSON` or `WORKLOAD` (`Identity.Credential.Kind`); its method name is only an audit label. API keys,
`service` identities, principals without credentials, tokens without `cosec.kind` (or with a non-`person` value), and
forwarded identities without `auth.kind` are all workloads. Custom authenticators must mark machine clients as
`WORKLOAD` ([Authenticators](../architecture/extending.md#authenticators)) and never grant them `cosec:approve` or
`cosec:platform-admin`.

**No trust root on service profiles.** Calls arriving on the control-plane service port or through in-process
`ControlService` carry stated (not gateway-authenticated) identities, so no caller is treated as trust root there:
every change undergoes grant analysis, and escalations require a person's approval on the operator routes behind the
gateway.

## Platform boundary

A boundary sets the maximum a tenant can be permitted, regardless of its own document. The platform document defines
boundary policies (`"boundary": true`, ALLOW statements only) and a default (`boundaries.default`); the control plane
may assign another in a tenant document (`boundary`). `(platform)` has no boundary.

When a tenant has a boundary, a Permit survives only if a boundary statement also matches; otherwise it becomes Deny
(or `Indeterminate` if a boundary statement fails or the named boundary is missing). Boundaries never permit requests,
and boundary denials spend no rate limits.

Only platform principals can change a tenant's boundary, making it the restriction a tenant cannot lift. A DENY written
into a tenant document is advisory because tenant administrators can edit or remove entries in their own document;
enforce tenant-wide restrictions via boundaries or the platform document.

## Trust boundaries

Every decision input originates from the verified credential, your configuration, or the client.

| Input | Source | Controlled by |
|---|---|---|
| Principal id, attributes, roles, attachments | Verified token claims or `MembershipProvider`. API keys provide principal, tenant and `apiKeyId`; roles always come from the provider, narrowed by the key's cap | Credential issuer and membership source |
| Tenant | Credential (`tenantId` claim or API key tenant); `(0)` when absent or anonymous | Credential issuer |
| App | Credential (`aud` or API key `app`), required to match host app when configured (gateway route metadata `cosec-app-id`, else `cosec.authorization.scope.app-id`); anonymous uses host app | Credential issuer and your configuration |
| Space | `CoSec-Space-Id`, accepted only when the principal holds a role in that space | Client, within credential's spaces |
| Device | `CoSec-Device-Id` | Client |
| Method, path, query | HTTP request; route map translates method and path to action and resource | Client, within your route map |
| Client IP | Connection peer, `X-Forwarded-For` up to `cosec.authorization.remote-ip.max-trusted-index` hops, or Tomcat `RemoteIpValve`; read once | Client, beyond trusted proxies |
| Headers, `Origin`, `Referer` (`http.*`) | HTTP request | Client |
| Request attributes (`request.attributes.*`) | Adapter (for example, gateway route id) | You |
| External attributes (`ext.*`) | `AttributeProvider` beans | You |
| Gateway-mode caller (principal, tenant, app, space, roles, claims) | `CoSec-Identity` header | Gateway, and anyone else who can reach the service |

How `ScopeResolver` checks scope (exact match — no trimming, no case folding):

- **Tenant.** Always the credential's; clients cannot switch tenants without a new credential.
- **App.** Checked before space. A host with an app serves only credentials declaring that exact app (`APP_MISMATCH`
  otherwise). Without a host app, the credential's app applies, and a credential with none reads no app document.
  Clients never declare an app. Invalid app ids (blank, `*`, containing `:`, `/` or control characters, or > 128 chars)
  are always rejected.
- **Space.** Non-default spaces require the principal to hold at least one role there (`SPACE_NOT_MEMBER` otherwise,
  never falling back to default). `*` is never a space. Anonymous principals have no roles and stay in the default
  space.

A rejected scope is Deny: `401` for anonymous callers, `403` (`scope-rejected`) for authenticated ones.

**The app is the weak spot.** Roles belong to spaces, not apps. On an unbound host (no `cosec.authorization.scope.app-id`
or route `cosec-app-id`), the credential's app chooses the app document — so a token for app A hitting a service for
app B is evaluated in app A, and a token with no `aud` skips all app-document role DENYs while keeping unscoped
platform/tenant ALLOWs. Furthermore, `MembershipProvider` (and therefore every API key) returns roles per `(tenant,
principal)` rather than per app ([Apps](../integration/authentication.md#apps)). Mitigations:

- set `cosec.authorization.scope.app-id` on every single-app service;
- set route metadata `cosec-app-id` on multi-app gateways ([Gateway](../integration/web.md#gateway)), or keep route
  maps/resources disjoint and add platform DENYs per path prefix (for example, DENY `http:*` on `http:path:/orders/**`
  when `{"not": {"eq": ["scope.app", "order"]}}`).

**Route maps decide which statements apply.** Each request has one action: either a mapped route's `service:verb` on a
typed resource, or `http:<METHOD>` on `http:path:<path>`. `http:` statements and rate-limit rules never match mapped
requests, and `service:verb` rules never match unmapped ones. Adding a route moves its traffic out of the `http`
namespace; write path restrictions twice (for both `http:` and the mapped action) when they must hold regardless of
mapping ([Authorizing business actions](../scenarios/route-maps.md)).

**Client IP.** CoSec reads the client address once from one trusted source. Without a forward-headers strategy,
`max-trusted-index` (default `1`) counts trusted proxies from the right of `X-Forwarded-For`; set it to `0` on directly
exposed hosts so clients cannot spoof it. Under `web-server` (formerly `native`, auto-enabled by Spring Boot on detected cloud platforms),
Tomcat's `RemoteIpValve` resolves the address while Reactor Netty and Jetty still read `X-Forwarded-For`. Under
`framework`, startup fails because Spring's filter trusts the client's entry
([Client IP behind proxies](../integration/web.md#client-ip-behind-proxies)).

**Headers are client input.** `http.header.<name>`, `http.origin` and `http.referer` are client-controlled: never grant
solely on a header or treat a header DENY as unbypassable. If a header read by a deciding document arrives multiple
times with conflicting values, the request answers `400` before evaluation regardless of effect so neither DENYs nor
inspected header names are leaked ([Headers](../policies/language.md#headers)). Request attributes
(`request.attributes.*`) are host-set.

**Credential headers are unreadable.** No condition or rate-limit `key` may read `authorization`,
`proxy-authorization`, `cookie`, `set-cookie`, `x-api-key`, `cosec-identity`, or a custom `cosec.pipeline.api-key-header`.
Documents referencing them fail compilation, and the pipeline refuses to read them even for externally compiled
documents.

**Services behind a gateway.** A service in `cosec.pipeline.mode=gateway` holds no keys or documents and trusts
`CoSec-Identity` completely. Security then relies on network isolation:

- The gateway strips client-supplied `CoSec-Identity` on every request regardless of configuration and injects it only
  on Permits for authenticated principals, forwarding only to `lb://` routes or routes with `cosec-identity: true`
  ([Forwarding the identity](../integration/web.md#forwarding-the-identity)). Enforce-mode services also strip
  client-supplied `CoSec-Identity` before handlers run.
- Gateway-mode services refuse to start until `cosec.pipeline.identity.only-gateway-can-reach=true` is explicitly set.
  The gateway strips method-override headers and CoSec refuses to start alongside hidden-method filters; non-CoSec
  backends must also disable query/form `_method` overrides.
- `CoSec-Identity` is unsigned and carries no audience: **the network between gateway and services is the trust
  boundary**. Enforce it with `NetworkPolicy`, a private network, or mTLS
  ([Services behind the gateway](../operations/deployment.md#services-behind-the-gateway)).
- Replay inside the network is bounded by `cosec.pipeline.identity.max-age` (default `60s`) plus
  `cosec.authentication.revocation.skew` and the credential's expiry (`401` `token-expired`). Malformed or duplicate
  headers answer `400` (never anonymous); an absent header is anonymous.
- The backend sees only what the gateway forwarded: roles for that scope, no policies, and claims named in
  `cosec.gateway.identity.claims`.

## What anonymous callers can do

Requests without a credential, or with a rejected credential, run as anonymous principal `(0)` in default tenant `(0)`.
An anonymous caller:

- matches only `Anyone` bindings in the platform document and tenant `(0)`'s document;
- has no roles or attachments and never matches principal, role or break-glass bindings (bindings with ids starting
  with `(` and conditions comparing `subject.id` to `(0)` do not compile; test `subject.authenticated` instead);
- can only use the default space (declaring `CoSec-Space-Id` answers `401`);
- is denied with `401` (never `403`), naming `token-invalid`, `token-expired` or `token-revoked` when a credential was
  rejected.

Because `Anyone` bindings in tenant `(0)`'s document reach unauthenticated callers, grant analysis escalates every such
grant (`ANONYMOUS`) to approval for anyone other than the trust root.

## Tenant isolation

Each tenant has its own document. A request reads only the platform document and its principal's tenant document —
never another tenant's. Tenant documents may reference only their own policies and platform policies, and tenant
administrators can edit only their own tenant document.

Shared elements that require care:

- **Platform document:** its `Anyone` bindings apply to every principal in every tenant, including anonymous callers.
- **App documents:** role bindings without a `tenant` filter apply across all tenants holding that role; specify
  `tenant` to restrict a binding to one tenant.
- **Platform tenant `(platform)`:** only its principals may bind `cosec:root` via break-glass or manage platform and
  app documents. Issue `(platform)` tokens only from sources users cannot influence.

## Roles in conditions

Role bindings strictly check the request's space. Conditions can inspect roles three ways, only one of which is scoped:

| Attribute | Holds |
|---|---|
| `scope.roles` | Roles held in the request's space. |
| `subject.roles` | Bare role ids held in **any** space. |
| `subject.scopedRoles` | Raw claimed roles (`role`, `role@space`). |

Use `subject.roles` in DENYs (for example, `{"in": ["suspended", "subject.roles"]}`) so a suspended principal cannot
escape by selecting another space. Never use it in ALLOWs — grant per space with role bindings or `scope.roles`.

## Path variable scope

Variables captured by a resource pattern (`order/{orderId}`, `http:path:/orders/{id}`) are read as `resource.var.<name>`
only inside the capturing statement's condition, never in other statements or policy conditions. Captured values never
alter patterns, and a captured value containing `/` (a decoded `%2F`) is rejected with `400`.

**Why.** Statement-local scoping keeps every statement independent of evaluation order.

## What CoSec does not protect against

CoSec controls whether a request reaches a handler. It does not:

- verify the credential's app matches the path when no host app is configured ([Trust boundaries](#trust-boundaries));
- isolate gateway-mode services on the network ([Trust boundaries](#trust-boundaries));
- authorize unmatched gateway paths such as actuator endpoints (a gateway refuses to start if any actuator endpoint
  other than `health` is exposed on its application port, [Actuator on a gateway](../integration/web.md#actuator-on-a-gateway));
- filter rows or fields returned by handlers (use domain queries and [checks in code](../integration/checks.md));
- protect credentials it did not issue (stolen tokens stay valid until expiry or revocation);
- block requests allowed by a mistaken policy (test and shadow changes first, [Testing policies](../policies/testing.md));
- replace transport security (run behind TLS and protect `cosec.jwt.secret`).

## Names in output {#names-in-output}

Each output (code checks, control plane, audit events, spans, metrics) spells the same decision concepts for its
audience:

| Concept | Where and how it is spelled |
|---|---|
| Statement effect | `allow` or `deny` in documents; prose says ALLOW and DENY. |
| Decision outcome | `Permit`, `Deny`, `Indeterminate`, `Rejected`, `InvalidRequest` in code and scenario `expect`; `PERMIT`, `EXPLICIT_DENY`, `IMPLICIT_DENY`, etc. in audit `decision` and span `cosec.authorize.result`; lowercase in metric `result` ([Observability](../operations/observability.md#what-decided-in-every-output)). |
| Deciding statement | `by` (`policy`, zero-based `statement`, `name`) in code, scenarios, `simulate` and `explain`; `authorization.source.policy` / `.statement` (`index`, `name`) in audit; `cosec.authorize.policy.id` / `.statement.index` / `.statement.name` in spans. **Pin `name` in scenarios** because indices shift when statements change. |
| How it applied | `via` in `by`: `{"binding": id, "document": …}`, `{"attached": policyId}`, `"builtin"`, or `{"boundaryOf": tenant}` in code/scenarios; binding id + `document` or `attached:<policyId>` in control-plane answers; `binding` and `authorization.source.via` in audit; `cosec.binding.id` in spans. A failing policy condition is `guard` in `MatcherFailed`. |
| Derived names | Short-form permission → `perm:<appId>/<id>`; role entry → `role:<roleId>@<app>:<permission>` ([Roles](../policies/role-permissions.md#roles)); blacklist → `builtin`. |
| Document revision | `revision` in documents; `version` (`platform`, `app`, `tenant`) in `explain` responses (`at` in requests); `snapshotVersion` in audit; `<platform>/<app>/<tenant>` in span `cosec.snapshot.version` ([Explaining a decision](../integration/checks.md)). |
| Action namespace | `service` in `service:verb`; `http` for unmapped routes (`http:<METHOD>`, [Route maps](../policies/language.md#route-maps)). |

## Hardening checklist

Before production:

- **Secrets & tokens:** load `cosec.jwt.secret` from a secret store, keep access tokens short-lived, share the secret
  only with processes trusted to issue tokens ([What every topology shares](../operations/topologies.md#what-every-topology-shares)),
  and issue `(platform)` tokens only from user-inaccessible sources.
- **Revocation:** never leave `RevocationReader.NONE` in production; resource servers verifying another service's
  tokens must read the issuer's Redis under its `cosec.key-prefix`
  ([Resource server](../scenarios/resource-server.md)). Choose `cosec.authentication.revocation.fail-closed`
  explicitly (`false` bounds outage exposure to access-token TTL; `true` answers `503` during Redis outages,
  [documented exceptions](#the-two-documented-exceptions)).
- **Redis security & durability:** connect over TLS (`rediss://` / `spring.data.redis.ssl.enabled`), run
  `maxmemory-policy noeviction`, read from primary, enable persistence with failover replicas and tested backups, and
  separate control-plane and data-plane Redis ACL users so data-plane instances have read-only access to documents and
  candidates (data-plane credentials still write shadow reports/statuses, revocations and refresh families, and publish
  invalidations which trigger reloads without altering decisions;
  [Storage](../operations/storage.md#who-may-write-which-keys)).
- **Snapshot staleness:** configure `cosec.authorization.snapshot.fail-closed.tenants` and `fail-closed.max-lag`
  (default 30 minutes) for tenants that must not decide on stale snapshots
  ([Storage](../operations/storage.md#how-instances-read-documents)).
- **App & IP trust boundaries:** set `cosec.authorization.scope.app-id` on single-app services, `cosec-app-id` on
  multi-app gateway routes, and `cosec.authorization.remote-ip.max-trusted-index` to your proxy chain (`0` when exposed
  directly, or configure the server under `web-server` (formerly `native`); [Client IP behind proxies](../integration/web.md#client-ip-behind-proxies)).
- **Gateway isolation:** mark `cosec-identity: true` only on non-`lb://` routes to your own services, move gateway
  actuator endpoints to a management port, and isolate gateway-mode services with `NetworkPolicy`, private networking
  or mTLS ([Choosing a deployment](../operations/topologies.md#a-gateway-with-services-behind-it)).
- **Policies & rate limits:** put always-on DENYs in unconditioned policies, never grant on client headers, write
  path-level platform DENYs and limits for both `http:` and mapped actions ([Trust boundaries](#trust-boundaries)), set
  `"strictFailure": true` on abuse-critical rate limits, and rate-limit the control API per tenant
  ([Rate limiting](../policies/rate-limiting.md#the-control-api)).
- **Break-glass & demo cleanup:** register a `REQUIRED` `DecisionListener` before break-glass is ever needed, and
  remove Quick Start demo artifacts (`/token`, its `public` statement, and `platformToken`;
  [Before you deploy](./quick-start.md#before-you-deploy)).

**Next:** how the code keeps these guarantees, in [Architecture overview](../architecture/overview.md); or, to start using CoSec, [Quick start](./quick-start.md).
