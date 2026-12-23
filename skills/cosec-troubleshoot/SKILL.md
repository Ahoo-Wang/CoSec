---
name: cosec-troubleshoot
description: "Diagnose CoSec 8.0 failures - startup failures (unknown cosec.* keys, pipeline mode, Redis eviction check, missing TokenStore or revocation reader, route maps, actuator endpoints on a gateway), instances that stay not ready, services behind a gateway that refuse the forwarded identity, unexpected 400/401/403/429/503 problem responses, Indeterminate decisions, documents that do not compile or lag, rate limits, control-plane errors, and what a browser client sees (@ahoo-wang/cosec-fetcher, @ahoo-wang/cosec-react: the npm placeholder, refreshes that end the session, refused tenant switches, CORS) - and explain which statement decided. Do not change behavior unless the user asks for a fix."
---

# CoSec Troubleshooting

The human-facing guide is https://cosec.ahoo.me/operations/troubleshooting; this skill adds the agent workflow.

Find the first incorrect step: startup, authentication, scope, snapshot (documents), evaluation, rate limiting, response.
Gather evidence before proposing a document or code change.

## Start with observable facts

Capture: method and path, status, the problem+json body (`type`, `title`, `status`, `requestId`, optional `traceId`)
and the `CoSec-Request-Id` header; the principal's tenant, id, roles and attached policies (token claims, never the
token itself); the token's `aud` or the API key's `app`, `CoSec-Space-Id` and the host's `cosec.authorization.scope.app-id`; the route map entry
(which action and resource the request gets); the revisions of the platform, app and tenant documents; startup and
request logs. Redact tokens, API keys and secrets.

Bodies never say which policy decided (so a caller cannot probe for DENYs). The audit log does:

```yaml
logging:
  level:
    me.ahoo.cosec.audit: DEBUG   # denies, 429 and 503 at WARN, errors at ERROR, allows at DEBUG
```

Each audit event names the deciding policy and statement, the binding it applied through, and the snapshot revisions.
To see why without reproducing traffic, use the control plane (needs `cosec-control` and an operator allowed to):
`POST /cosec/control/v1/explain` with
`{"request": {"tenant": "acme", "principal": "alice", "roles": ["editor"], "policies": [], "app": "order-service", "space": "", "action": "order:read", "resource": "order/42", "remoteIp": "10.0.0.1"}}`
returns the decision and its trace; `POST /analyze` with a `query` (`tenant`, `app`, `space`, `action`, `resource`)
lists the bindings that could permit or deny in that tenant (another tenant's principals and roles are left out). External attributes are not fetched there, so a statement reading one is
Indeterminate in an explanation.

## Interpret the status

| Status | Problem `type` slug | Meaning |
|---|---|---|
| 400 | `invalid-request` | The request is ambiguous: a path that does not normalize (a dot segment, a malformed escape, an empty segment before its end such as `//`, an encoded `/`, a `\` or `%5C`, an encoded `;` or a control character, encoded such as `%3B`, `%00` or `%0A` or raw, refused from 8.0.0-beta.5 where clients sent them before: find the path in the audit record's `request.path` or the access log, then send the value in the query, or encode its `%` again), two different values of one `CoSec-*` header (`CoSec-Space-Id` or `CoSec-Device-Id`, read from headers only, never from the query string; a blank value beside a non-blank one counts, and only ASCII whitespace is blank), a route-map capture that cannot be a resource id segment, or a header sent with different values that a document of the request's view reads (any statement, policy condition, boundary or rate limit rule, whatever its effect; PIP-12): typically `X-Forwarded-For` from two proxies that each append a line; have them send one line, or read `environment.ip`. The engine never saw it. |
| 401 | `unauthorized` | Denied, and the caller is anonymous (no credentials, or an anonymous caller asking for a space). |
| 401 | `token-invalid`, `token-expired`, `token-revoked` | The credentials were rejected (an invalid API key is `token-invalid`); the request was evaluated as anonymous and denied. |
| 403 | `forbidden` | Denied for an authenticated principal: a DENY matched, or nothing allowed (both look the same on purpose). |
| 403 | `scope-rejected` | The credential declares an app other than the host's, or none (on a gateway the route's metadata `cosec-app-id`, else `cosec.authorization.scope.app-id`): issue the token for this app. Or the credential's app is not a valid app id (blank, `*`, `:` or a control character, over 128 characters), or `CoSec-Space-Id` names a space where the principal has no role. |
| 429 | `too-many-requests` | Permitted, but a rate limit rule's bucket is exhausted; `Retry-After` and `RateLimit-*` headers. |
| 503 | `unavailable` | No decision could be made (Indeterminate), the authenticator's dependency failed, or `cosec.pipeline.timeout` passed. Never retried by a `Retry-After`. |
| 500 | `internal-error` | An exception nothing modelled: a CoSec defect. Read the server log. |
| 5xx without a `type` | none | Not CoSec's: its refusals are always `application/problem+json` with a `type` under `cosec.ahoo.me/problems/`. See "A permitted request answers 500 from the gateway" in [gateway.md](references/gateway.md). |

A 401 always means "authenticate (again)"; a 403 means the identity is known and denied.

## Decision order

1. Built-in blacklist DENY (`cosec:blacklist`), then every DENY of every candidate: platform `*` bindings, tenant `*`
   bindings, the principal's attachments (`policies` claim) and principal bindings, role bindings of the app document
   then the tenant document (only roles held in the request's space), break-glass bindings. Any match denies.
2. No DENY matched, but a DENY errored, a needed document failed or is missing, a needed policy is missing or
   ambiguous, external attributes or memberships were unavailable: Indeterminate (503).
3. First matching ALLOW permits; an erroring ALLOW is no match. Nothing matched: implicit deny (401/403).
4. A permit is held to the tenant's platform boundary; then rate limits spend permits.

Full model: https://cosec.ahoo.me/guide/security-model.

## Startup failures

Each case is in one file of `references/`: find what the user sees in this table or in the next, and read that file.
The files quote CoSec's messages (`...`, `<x>` and `[x]` stand for what varies), so when no row fits, search
`references/` for two or three words of the message.

| The application does not start, or warns when it does | Read |
|---|---|
| `CoSec does not read <n> cosec.* properties`, `CoSec cannot read <n> cosec.* switch(es)`, `CoSec is off` | [startup-configuration.md](references/startup-configuration.md) |
| `<what> needs <artifact> ... on the classpath`; `this web host registers none of its gates`; no Kafka audit or change listener (`kafka.delivery`) | [startup-configuration.md](references/startup-configuration.md) |
| Two `ProblemRenderer` or `CorsConfigurationSource` beans; a decision listener or an external attribute twice; a shadow instance id | [startup-configuration.md](references/startup-configuration.md) |
| The route map is not set, does not exist or is malformed (`cosec-routes.json`, `RouteMapException`) | [startup-configuration.md](references/startup-configuration.md) |
| A document or a route map does not compile on a reserved character, a path pattern or a credential header | [documents.md](references/documents.md) |
| `cosec-cocache needs a ReactiveStringRedisTemplate bean` or `a CacheRuntime bean`; `No platform document under [...]`; a gateway restarts once after `kubectl apply` | [startup-redis.md](references/startup-redis.md) |
| `cosec.key-prefix [<p>] holds ...`, an older `key-prefix` property, `snapshot.revalidate-interval` | [startup-redis.md](references/startup-redis.md) |
| `maxmemory-policy`: Redis may evict, or CoSec or CoCache cannot tell; `cocache.caches` (`locked by cosec`, unknown keys, overlapping keys) | [startup-redis.md](references/startup-redis.md) |
| Redis denies a command, a key pattern or a channel; `cosec.control.enabled` needs an artifact or is not `true` or `false`; Redis is read from replicas; TCP keepalive options on macOS | [startup-redis.md](references/startup-redis.md) |
| `CoSec's tokens are on, but <stores> are missing`, no or a `NONE` `RevocationReader`, `cosec.jwt.secret` | [startup-credentials.md](references/startup-credentials.md) |
| `cosec.authentication.login.refresh.path`; social sign-in needs `cosec-cocache`; `too many sign-ins in progress` | [startup-credentials.md](references/startup-credentials.md) |
| API keys: no `ApiKeyReader` or `MembershipProvider`, a key's cap or tenant, `API key format [<n>] is not 3.`, `cosec-migrate api-keys` refuses a key | [startup-credentials.md](references/startup-credentials.md) |
| On a gateway: handlers with no CoSec decision, exposed actuator endpoints, `cosec.pipeline.mode=gateway` | [startup-gateway-and-control.md](references/startup-gateway-and-control.md) |
| The client address: `forwarded.strategy`, `RemoteIpValve`, `max-trusted-index` | [startup-gateway-and-control.md](references/startup-gateway-and-control.md) |
| A host that believes `CoSec-Identity`: `only-gateway-can-reach`, `caller=forwarded-identity`, `identity.max-size`, `hiddenmethod` | [startup-gateway-and-control.md](references/startup-gateway-and-control.md) |
| A control-plane host: what `cosec-control-server` refuses, `cosec-control-boundary-check` fails, approvers' revocations, two control services (`cosec.control.service-url`) | [startup-gateway-and-control.md](references/startup-gateway-and-control.md) |

## Symptoms

| What shows | Read |
|---|---|
| Every request is 503, or the instance is not ready; `Snapshot document [<doc>] revision <n> does not compile`, or its compilation does not end; `cosecSnapshotEviction` is `DOWN` | [unavailable.md](references/unavailable.md) |
| One principal, tenant, route, issuer or API key gets 503; every request does after an upgrade from 8.0.0-alpha | [unavailable.md](references/unavailable.md) |
| A refresh, logout or switch is 503 during a rolling upgrade; `cosec-migrate publish` refuses | [unavailable.md](references/unavailable.md) |
| Probes answer 401 or 503, or pods restart before the first publish | [unavailable.md](references/unavailable.md) |
| Unexpected 401, or a refresh that always answers one | [unauthorized.md](references/unauthorized.md) |
| Unexpected 403 or missing allow; a role, an API key or break-glass grants less than expected | [permissions.md](references/permissions.md) |
| A request is allowed unexpectedly; a check in code is false though the documents permit it | [permissions.md](references/permissions.md) |
| After an upgrade from 8.0.0-beta.8 a DENY stopped denying or an ALLOW started granting | [documents.md](references/documents.md) |
| A change is not visible, the snapshot lags or regressed; snapshot log lines are missing (housekeeping) | [documents.md](references/documents.md) |
| 429; a rate limit counts per instance, never applies or is skipped; `CROSSSLOT`; the local limiter is full | [responses.md](references/responses.md) |
| A refusal has CoSec's body though a `ProblemRenderer` is declared | [responses.md](references/responses.md) |
| 500 from a gateway, for a permitted request or because the identity cannot be forwarded | [gateway.md](references/gateway.md) |
| A service behind a gateway answers 400, 401, 431 or 503, or sees every caller as anonymous or without a token | [gateway.md](references/gateway.md) |
| A browser: npm placeholder, sessions that end, `RefreshTokenError`, `RefreshUnavailableError`, no token or a CORS error on another origin, a space, tenant switch or logout that fails, `RouteGuard` | [browser.md](references/browser.md) |
| The control API answers 4xx or 5xx, or a lock-out of it; `:apply`; the typed `ControlClient` does not read a document | [control-plane.md](references/control-plane.md) |
| A change is refused (`REFERENCES`, `V2`), waits for approval, is `CONFLICTED` or `FAILED`, lost its approval, or was lost (`HEAD_LOST`); break-glass cannot be revoked | [control-plane.md](references/control-plane.md) |
| The control store: a format before 8.0.0-beta.5, an incomplete app list, revisions reclaimed or not | [control-plane.md](references/control-plane.md) |
| A shadow window does not close or is blocked; `propagation` answers `unknown`; an instance the control plane cannot see | [shadow-and-instances.md](references/shadow-and-instances.md) |

## Reproduce narrowly

- Document problems: decode and compile the exact document
  (`PolicyDocumentCompiler.forPlatform(platform).validate(PolicyDocumentCodec.decode(kind, owner, bytes))`); the
  exception lists every error with its JSON path.
- Decisions: `simulate` / `explain` on the control plane, or an engine-level conformance scenario
  (`test/conformance/src/test/resources/scenarios/`) in a CoSec checkout.
- Transport mapping: `WebAdapterParityTest`, `PipelineTest` (`runtime`).

In this repository, run a focused class first, for example:

```bash
./gradlew :runtime:test --tests "me.ahoo.cosec.runtime.PipelineTest"
```

Use `$cosec-policy-author` to rewrite a confirmed-bad document, `$cosec-integration` to change confirmed-bad Spring
configuration, and `$cosec-client` to change confirmed-bad client wiring. For diagnosis-only requests, report the root cause and evidence without modifying files.

## When this skill is wrong

Where this skill disagrees with the source of the version in use, follow the source and say so. A warning here stands
although the source allows what it warns of. If the application is on CoSec 8.x and the plugin `ahoo-cosec-skills` is up
to date, offer to report it for the user: an issue titled `[Skill] cosec-troubleshoot: <the sentence, shortened>` at
https://github.com/Ahoo-Wang/CoSec/issues/new?template=skill.yml, with what is right, what shows it and the version, and
nothing of their application. If the source lets through what this skill says is refused, offer a private report at
https://github.com/Ahoo-Wang/CoSec/security/advisories/new instead. File either only when they agree.
