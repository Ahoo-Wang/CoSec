# Spring Cloud Gateway and Services Behind It

Details: https://cosec.ahoo.me/integration/web#services-behind-the-gateway,
https://cosec.ahoo.me/operations/deployment#external-plugins, and
https://cosec.ahoo.me/guide/security-model#trust-boundaries.

## Gateway identity forwarding and routes

The gateway strips any client `CoSec-Identity` from every request before any other filter and again on the routed
request. On a permit for an authenticated principal, it forwards the identity it verified (tenant, principal, app,
space, the roles there, its roles in other spaces and its attached policy ids under `memberships` (`IDN-39`, always
written by the gateway, empty when nothing; a relay states it only when it was forwarded it, `IDN-42`), credential id
and expiry, and the claims named in `cosec.gateway.identity.claims`) to a route that receives it:

- a route to a registered service (`lb://`, `lb:http://`, `lb:https://`, `lb:ws://`, or `lb:wss://`), or
- a route whose metadata says `cosec-identity: true`.

Any other route, and one marked `cosec-identity: false`, gets none: mark your own `http(s)://` services `true`, never a
third party. It forwards no credentials (`Authorization`, the API key header, the `authorization` query parameter, the
`authorization` cookie) unless `cosec.gateway.identity.forward-authorization=true`, and then only to a route that would
receive the identity. A credential without expiry (an API key without `expires-at`) makes the gateway answer 500.

On a gateway that fronts several apps, give each route its app with the metadata `cosec-app-id` (it takes precedence
over `cosec.authorization.scope.app-id`), or the client chooses the app, and with it whose DENYs apply:

```yaml
spring:
  cloud:
    gateway:
      server:
        webflux:
          routes:
            - id: billing
              uri: lb://billing           # lb://: receives the identity
              predicates: [Path=/billing/**]
              metadata:
                cosec-app-id: billing     # the app of this route's requests
            - id: orders
              uri: https://orders.internal
              predicates: [Path=/orders/**]
              metadata:
                cosec-app-id: order
                cosec-identity: true      # an http(s) route receives the identity only when marked
management:
  server:
    port: 8081   # actuator off the application port: CoSec does not authorize it (STA-2)
```

A gateway host does not start while an actuator endpoint other than `health` is exposed on its application port: serve
actuator on `management.server.port`, expose only `health`, or list the protected ones in
`cosec.gateway.unprotected-endpoints` (never `gateway`).

## External plugins in `cosec-gateway-server` (8.1+)

To ship CoSec SPI beans (`AttributeProvider`, `DecisionListener`, etc.) or Spring Cloud Gateway extensions (a custom
`GatewayFilter`, `HttpHeadersFilter`, `LoadBalancerClientSpecification`, or `ReactorServiceInstanceLoadBalancer`) into
the ready-made `cosec-gateway` image without rebuilding it, mount the extension jars into
`/opt/cosec-gateway-server/plugins` (or a directory set via `COSEC_PLUGINS_DIR`, which the start script reads and
unsets before JVM launch so it never triggers `UnknownProperties`):

- In Kubernetes, copy jars from an `initContainer` into a read-only `emptyDir` mounted at
  `/opt/cosec-gateway-server/plugins` (compatible with a read-only root filesystem).
- An empty or absent `plugins/` directory leaves the classpath byte-for-byte unchanged so the JDK 25 AOT cache stays
  active; adding external jars changes the classpath and falls back cleanly under `-XX:AOTMode=auto`.
- **Least-privilege Kubernetes RBAC:** when mounting a Kubernetes discovery plugin (such as Spring Cloud Kubernetes
  Discovery) to resolve `lb://` routes, **never** grant `pods`, `secrets`, or `configmaps` (`get`, `list`, `watch`) to
  the gateway `ServiceAccount`. Restrict its read-only `Role`/`ClusterRole` strictly to
  `discovery.k8s.io/endpointslices` and `services` (`get`, `list`, `watch`).
- Gateway extensions run after `PipelineGatewayFilter` (https://cosec.ahoo.me/integration/web#filter-order) and read
  the verified `SecurityContext` in memory via `ServerWebExchanges.securityContextOrNull()` (in filters) or
  `ServerWebExchanges.securityContextOrNull(requestData.attributes)` (in a `ReactorServiceInstanceLoadBalancer`,
  enforcing `PIP-27` with zero header decoding; see [adapters-and-testing.md](adapters-and-testing.md)).

## Services behind a CoSec gateway

A service behind the gateway either keeps deciding itself (default `cosec.pipeline.mode=enforce`: same documents, keys
and Redis as the gateway, and `forward-authorization=true` so it gets the token), or trusts the gateway:

```yaml
cosec:
  pipeline:
    mode: gateway   # read the caller from CoSec-Identity; no snapshot, engine, route map, listeners or Redis
    identity:
      only-gateway-can-reach: true   # the operator's statement; startup fails without it (STA-7)
  jwt:
    enabled: false  # it verifies no tokens, so it needs no secret
```

- Add only the web module (`cosec-webflux` or `cosec-webmvc`); no `cosec-cocache`. No `AuthorizationChecker` is wired
  in this mode.
- **Only the gateway may reach it** (NetworkPolicy, private network or mTLS): it believes any `CoSec-Identity`, and does
  not start until `cosec.pipeline.identity.only-gateway-can-reach=true` states that it is so (`STA-7`; write it only
  when it is true). It also fails to start with a hidden-method filter (`spring.mvc.hiddenmethod.filter.enabled`,
  `spring.webflux.hiddenmethod.filter.enabled`, or a `HiddenHttpMethodFilter` bean, `STA-6`): the gateway removes the
  method-override headers and decided the request line's method. Never expose such a service directly.
- Answers: no header is anonymous; unreadable, repeated or oversize (`cosec.pipeline.identity.max-size`, 8KB) is 400;
  older than `cosec.pipeline.identity.max-age` (60s) plus `cosec.authentication.revocation.skew`, or past the
  credential's expiry, is 401 `token-expired`; unknown version, no expiry or an identity from the future is 401
  `token-invalid`; a scope that does not resolve here (for example a different `scope.app-id`) is 400; a member it does
  not know is ignored, unless the header's `crit` names it, which is 503 (`IDN-41`): upgrade the service.
- Startup fails for an unknown `cosec.pipeline.mode`, and for `mode=gateway` on a Spring Cloud Gateway host.

## Testing services behind a gateway

Without a gateway, `IdentityHeader` (`cosec-testkit`, stable: no opt-in) writes the header a gateway sends:

- `forSubject(subject, tenant, app, space, roles)` (a person's token),
- `forWorkload(...)` (a workload's: never approves, never the trust root, no break-glass),
- `of(identity)`, or `withToken(token, verifier, revocations)` for a real token's session.

A header is refused after 60s: make one per request. Never hand-write the JSON, and never use it in production. A Spring
Boot test that starts the service states the boundary too, or the context fails to start:
`@SpringBootTest(properties = [IdentityHeader.ONLY_GATEWAY_CAN_REACH])` (true in a test, which only its own client
reaches; never copied into a deployment). A launcher that takes a property map uses the key apart:
`mapOf(IdentityHeader.ONLY_GATEWAY_CAN_REACH_KEY to "true")`; a builder `.properties(...)` or a `--` argument takes the
assignment as it is.
