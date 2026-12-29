---
name: cosec-integration
description: "Integrate CoSec 8.x into a Spring Boot service - choose CoSec modules next to the starter (WebFlux, WebMVC, Gateway, Redis cache, control plane, ...), configure JWT and revocation, Redis with noeviction, route maps, the first platform document, external gateway plugins, checks in code with AuthorizationChecker, and hosting the control plane. Do not use for policy-only authoring or diagnosis."
---

# CoSec Spring Boot Integration

Make the smallest integration that fits the target application. Preserve its build tool, dependency-management style,
HTTP stack, configuration format, and existing security boundaries. Guide: https://cosec.ahoo.me/guide/quick-start.

## Inspect first

Determine:

- Spring WebFlux, Spring MVC, or Spring Cloud Gateway; add exactly the matching transport.
- For a service behind a CoSec gateway: whether it decides for itself (`enforce`, default) or trusts the gateway's
  decision (`mode=gateway`), and whether only the gateway can reach it.
- The CoSec version already managed by a BOM, version catalog, parent, or lockfile. Never copy a version from this skill.
- Whether the service has Redis (needed for shared policy storage, token revocation, cluster-wide rate limits and the
  control plane), and whether it hosts the control plane or uses the `cosec-control` image.
- Whether OAuth login, IP regions, tracing, metrics, OpenAPI or Kafka audit are actually required.

The starter, `me.ahoo.cosec:cosec-spring-boot`, brings `cosec-runtime`, `cosec-login` and `cosec-jwt`, and wires every
other CoSec module it finds on the classpath. Add each integration as a dependency of its own, with what it needs:

| Need | Module | Also add |
|---|---|---|
| Spring MVC | `cosec-webmvc` | |
| Spring WebFlux | `cosec-webflux` | |
| Spring Cloud Gateway | `cosec-gateway` | |
| Redis: policy snapshot, revocation, API keys, cluster-wide rate limits, shadow | `cosec-cocache` | `org.springframework.boot:spring-boot-data-redis`, `me.ahoo.cocache:cocache-spring-boot-starter` |
| Control plane (change, simulate, explain, publish) | `cosec-control` | `cosec-cocache` |
| Code calling the control plane (`ControlService`, `ControlCaller`, typed `ControlClient`) | `cosec-control-sdk` (in-process, brought by `cosec-control`) or `cosec-control-http` (`cosec.control.service-url`; brings `cosec-runtime`) | |
| Social OAuth login | `cosec-social` | |
| IP region attributes (`ext.ip2region.*`) | `cosec-ip2region` | |
| Ids from CosId 5 | `cosec-cosid` | `me.ahoo.cosid:cosid-spring-boot-starter` 5.x |
| OpenTelemetry spans | `cosec-opentelemetry` | |
| Micrometer metrics | `cosec-micrometer` | |
| OpenAPI route map and app document generation | `cosec-openapi` | `org.springframework.boot:spring-boot-starter-actuator`, `org.springdoc:springdoc-openapi-starter-webflux-api` or `-webmvc-api` |
| Kafka audit | `cosec-kafka` | `org.springframework.boot:spring-boot-starter-kafka` |

```kotlin
implementation(platform(libs.cosec.bom))
implementation("me.ahoo.cosec:cosec-spring-boot")
implementation("me.ahoo.cosec:cosec-webflux")
implementation("me.ahoo.cosec:cosec-cocache")
implementation("org.springframework.boot:spring-boot-data-redis")
implementation("me.ahoo.cocache:cocache-spring-boot-starter")
```

Maven takes the same artifacts. Give each "Also add" dependency its version yourself: no CoSec module imports a platform
([what CoSec needs from your build](https://cosec.ahoo.me/guide/introduction#what-cosec-needs-from-your-build): Spring
Boot 4.2, CoCache 8 for `cosec-cocache`, JDK 21). There are no starter capabilities (`requireCapability(...-support)`)
in 8.x: replace each with its module. Startup fails with
`... needs <artifact> (me.ahoo.cosec:<artifact>) on the classpath ... (STA-1)` when the web stack's adapter is missing
(MVC, WebFlux, or Gateway even with `cosec.enabled=false`), when `cosec.api-key.store=redis` lacks `cosec-cocache`, or
when `cosec.audit.kafka.delivery=required` lacks `cosec-kafka`.

## Minimal configuration

```yaml
cosec:
  jwt:
    secret: ${COSEC_JWT_SECRET} # HMAC key; blank fails startup while JWT is enabled
```

Everything else has a default. Add a setting only for the need it serves:

| Add | When | Consequence |
|---|---|---|
| `cosec.authorization.scope.app-id: order-service` | host serves one app | Only credentials declaring that app are served; a token with `TokenSubject(app = null)` answers `403` `scope-rejected` on every request |
| `cosec.authorization.routes.location: classpath:cosec-routes.json` | actions come from a route map | File must exist and hold routes or startup fails; unset, requests are `http:<METHOD>` |
| `cosec.authorization.remote-ip.max-trusted-index: 0` | clients reach the host directly | Default `1` trusts one `X-Forwarded-For` hop (forgeable if directly exposed); `0` ignores it |
| `cosec.authentication.revocation.fail-closed: true` | Redis outage must not accept unchecked tokens | Every authenticated request answers `503` while revocations cannot be read |

Startup fails, on purpose, when:

- **JWT is on without revocation storage.** With `cosec-cocache` the Redis token store supplies it; without it, register
  all three beans (`TokenStore`, `RevocationReader`, `TokenFamilyStore`), or set `cosec.jwt.enabled=false` on a service
  that neither issues nor reads tokens. A resource server verifying another service's tokens must read the issuer's
  revocations (`cosec-cocache` on the issuer's Redis, same `cosec.key-prefix`;
  https://cosec.ahoo.me/scenarios/resource-server). `RevocationReader.NONE` accepts revoked tokens until expiry.
- **A route map is left out or empty.** `classpath:cosec-routes.json` exists while `cosec.authorization.routes.location`
  is unset (name it or set it empty), the location does not exist, or the map has no routes. Gateways load no route map.
- **Redis may evict the snapshot.** With `cosec-cocache`, every Redis node must run `maxmemory-policy noeviction`. If an
  operator has set `noeviction` but `INFO` is denied, set `cosec.authorization.snapshot.eviction-check=warn` and
  `cocache.redis.assume-maxmemory-policy=noeviction`. Keep the `cosecSnapshotEviction` health indicator out of readiness
  (it is an alert).
- **A `cocache.caches.[<CoSec cache>].*` entry or `CacheSpecCustomizer` sets a CoSec-locked field** (`ttl`,
  `unknown-read`, `local-max-age`, `key-prefix`, etc.). Remove it or exclude CoSec caches.
- **Redis reads from replicas.** The primary `StringRedisTemplate` / `ReactiveStringRedisTemplate` factory must use
  `ReadFrom.UPSTREAM` (the default).
- **API keys with `store=redis` and no `ReactiveStringRedisTemplate`.**

Every `cosec.*` property: https://cosec.ahoo.me/operations/configuration. Source of truth in a checkout:
`host/spring-boot/src/main/kotlin/.../pipeline/PipelineProperties.kt`, `control/ControlProperties.kt`, and
`META-INF/spring/org.springframework.boot.autoconfigure.AutoConfiguration.imports`.

## Publishing the first documents

The service decides on a snapshot of documents (platform, app, tenant), read from Redis with `cosec-cocache` or from an
in-memory store without it. **Until a platform document exists, every request is 503** and Spring readiness is
`REFUSING_TRAFFIC` (liveness unaffected).

- **With Redis:** publish first revisions with
  `cosec-migrate publish --to-redis redis://... [--key-prefix cosec] --file platform.json --document platform`
  (`--document app:<id>` or `tenant:<id>` after the platform's; `--in <dir>` for `cosec-migrate convert` output).
  `publish` never overwrites; later changes go through the control plane. `cosec-migrate bootstrap` writes only the
  `(platform)` tenant document, not the platform document.
- **Open the control API path in the first platform document:** permit authenticated callers on `http:GET`, `http:POST`,
  `http:DELETE` for `http:path:/cosec/control/v1/**` (`subject.authenticated == true`), or the document can never be
  changed later (the control plane authorizes again per step). Seed hand-written app/tenant documents via
  `POST .../documents/app:<id>:apply` (https://cosec.ahoo.me/operations/storage#seeding-documents-you-wrote-by-hand).
- **Readiness with actuator:** add `cosecSnapshot` to `management.endpoint.health.group.readiness.include=readinessState,cosecSnapshot`.
- **Without Redis:** put documents into the `InMemorySnapshotDocumentStore` bean via
  `put(SnapshotKey.Platform, SnapshotDocuments.read(bytes))` at startup (per-instance copy).

Use `$cosec-policy-author` to write documents. Storage details: https://cosec.ahoo.me/operations/storage.

## Topology and feature routing

Read the focused reference file for the task at hand:

| Topic | Read |
|---|---|
| Spring Cloud Gateway routes (`lb://`, `cosec-app-id`, `cosec-identity`), actuator isolation (`STA-2`), external gateway plugins (`/opt/cosec-gateway-server/plugins`, K8s EndpointSlice RBAC), services behind a gateway (`mode=gateway`, `STA-6`, `STA-7`, `IdentityHeader` tests) | [gateway-and-behind.md](references/gateway-and-behind.md) |
| Token extraction, `TokenConverter` / `TokenCompositeAuthentication`, `MembershipProvider` claims vs provider, sessions & `RefreshTokenAuthentication`, `SwitchTenantAuthentication`, served refresh/logout routes (`STA-8`), logout/revocation, API keys (`IDN-6`), app/space scoping | [authentication-and-sessions.md](references/authentication-and-sessions.md) |
| Hosting the control plane (`cosec-control` image vs embedded in IAM), `caller=forwarded-identity`, `ControlService` / `ControlClient` / `cosec-control-http` (`STA-11`), trust root vs role class (`cosec:manage-roles`, `CTL-81`), bootstrapping the first admin | [control-plane-host.md](references/control-plane-host.md) |
| Route maps (`cosec-routes.json`, `cosec-openapi`), web adapters & `SecurityContext` readers (including `ServerWebExchanges.securityContextOrNull(Map<String, *>)` for LoadBalancer `RequestData.attributes`), `AuthorizationChecker` (`PIP-26`), `cosec-testkit` (`PIP-29`), optional features & worked scenarios | [adapters-and-testing.md](references/adapters-and-testing.md) |

## Verification

Start the application or run its context test, then verify:

- startup succeeds (no eviction-check, route map, module check `STA-1`, or revocation failure);
- before the platform document is published, requests answer 503 and readiness is `REFUSING_TRAFFIC`; after, readiness
  turns `ACCEPTING_TRAFFIC` and an allowed anonymous request succeeds;
- in `gateway` mode: a request without `CoSec-Identity` is anonymous, and the service is unreachable except from the
  gateway;
- an unmatched anonymous request returns 401 `application/problem+json`, an authenticated denied one 403;
- a request over a rate limit rule returns 429 with `Retry-After` and `RateLimit-*` headers;
- a revoked token returns 401 `token-revoked` on a route needing authentication while revocations can be read (while
  Redis is down, accepted until expiry unless `cosec.authentication.revocation.fail-closed: true`, which returns 503);
- with Redis, a published change reaches other instances within `cosec.authorization.snapshot.revalidate-interval`
  (default 10s).

## When this skill is wrong

Where this skill disagrees with the source of the version in use, follow the source and say so. A warning here stands
although the source allows what it warns of. If the application is on CoSec 8.x and the plugin `ahoo-cosec-skills` is up
to date, offer to report it for the user: an issue titled `[Skill] cosec-integration: <the sentence, shortened>` at
https://github.com/Ahoo-Wang/CoSec/issues/new?template=skill.yml, with what is right, what shows it and the version, and
nothing of their application. If the source lets through what this skill says is refused, offer a private report at
https://github.com/Ahoo-Wang/CoSec/security/advisories/new instead. File either only when they agree.
