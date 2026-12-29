---
title: "Deploying the Gateway Server"
description: "Run the cosec-gateway-server and cosec-control-server images, deploy on Kubernetes, size memory, and use the JDK 25 AOT cache."
---

# Deploying the Gateway Server

For operators running `cosec-gateway-server` (Spring Cloud Gateway with CoSec) or `cosec-control-server` from Docker
images or on Kubernetes, or building a derived image. This guide covers image contents, external plugins, identity
forwarding, readiness and shutdown, the standalone control-plane host, Kubernetes manifests, sizing, CI verification,
and the JDK 25 AOT cache. For every `cosec.*` property and default, see [Configuration](./configuration.md).

## The image

CI builds `cosec-gateway-server` from
[`platform/gateway-server/Dockerfile`](https://github.com/Ahoo-Wang/CoSec/blob/main/platform/gateway-server/Dockerfile)
for `linux/amd64` and `linux/arm64` and publishes it as `ahoowang/cosec-gateway`, `ghcr.io/ahoo-wang/cosec-gateway`,
and `registry.cn-shanghai.aliyuncs.com/ahoo/cosec-gateway`. It is an application published only as a container image,
never as a library.

**Tags.** Branch pushes (`main`, `7.x`), PR tags (`pr-<number>`), and nightlies move on every build — never run them
in production. Version tags (`v8.1.2`) publish an immutable tag (`8.1.2`); stable releases also advance
`<major>.<minor>` (`8.1`). CoSec 8 never publishes `latest` (which remains on 7.x so 7.x deployments pulling `latest`
are never broken by an incompatible store format). Pin an exact version tag or image digest
(`ahoowang/cosec-gateway@sha256:...`). The manifests in [`k8s/`](#kubernetes) pin the release tag in
`k8s/base/kustomization.yaml`.

- **JDK.** CoSec libraries target Java 21; the container image runs on JDK 25 (Alibaba Dragonwell 25,
  `dragonwell:25-ubuntu`) for its [AOT cache](#aot-cache).
- **Required settings.** `COSEC_JWT_SECRET` (no default; [Authentication](../integration/authentication.md)) and a Redis
  address (for example `SPRING_DATA_REDIS_URL`).
- **Layout.** Installed in `/opt/cosec-gateway-server` and runs as unprivileged `appuser` (uid `999`), which owns only
  `logs/` and `data/`; jars, the start script, `plugins/`, and the AOT cache are `root`-owned and read-only to it.
  Mount your `config/application.yaml` to override image defaults key by key (lists such as `routes` replace whole).
  Default JVM flags live in `bin/cosec-gateway-server` (ZGC, 2 GiB heap); `JAVA_OPTS` appends after them and overrides
  them ([Memory](#memory)). No JMX agent starts by default; if needed, bind it to loopback in `JAVA_OPTS`
  (`-Dcom.sun.management.jmxremote -Dcom.sun.management.jmxremote.port=5555 -Dcom.sun.management.jmxremote.host=127.0.0.1 -Djava.rmi.server.hostname=127.0.0.1 -Dcom.sun.management.jmxremote.authenticate=false -Dcom.sun.management.jmxremote.ssl=false`)
  and reach it via `kubectl port-forward` or `docker exec` (`jcmd` needs no JMX).
- **Bundled modules and defaults.** Includes the gateway filter, `cosec-cocache`, OpenTelemetry tracing, `cosec-kafka`,
  `cosec-ip2region`, `cosec-micrometer`, and Prometheus export on `/actuator/prometheus`. Image defaults
  ([`application.yaml`](https://github.com/Ahoo-Wang/CoSec/blob/main/platform/gateway-server/src/main/resources/application.yaml))
  disable Kafka audit (`cosec.audit.kafka.enabled: false`), login (`cosec.authentication.login.enabled: false`), and
  ip2region (`cosec.ip2region.enabled: false` — set `COSEC_IP2REGION_ENABLED=true` if documents read `ext.ip2region.*`).
  The gateway image contains no control plane (publish via `cosec-migrate` or [the control-plane host](#the-control-plane-host))
  and no `MembershipProvider` bean, so `cosec.api-key.enabled=true` requires a derived image or plugin supplying one.
- **Ports & metrics.** Port **8080** serves gateway routes plus `/livez` and `/readyz` (Spring Boot probe groups not
  intercepted by CoSec, proving the client-facing listener works even before documents are published: liveness `200`,
  readiness `503`). Port **8081** serves the actuator (`/actuator/health`, `/actuator/health/liveness`,
  `/actuator/health/readiness`, `/actuator/prometheus`). CoSec does not authorize 8081 — expose it only to monitoring
  (`-p 8080:8080` publishes the gateway alone). CoSec meters use bounded tags only (never tenant, principal, path, or
  token; [Observability](./observability.md#metrics)).
- **Docker `HEALTHCHECK`.** Probes `http://localhost:8080/livez` every 30 s (never `/actuator/health`, which stays
  `DOWN` until the platform document is installed; [Readiness](#readiness)).

```bash
docker run -d -p 8080:8080 \
  -e SPRING_DATA_REDIS_URL=redis://redis:6379 \
  -e COSEC_JWT_SECRET=... \
  ahoowang/cosec-gateway:<version>
```

### External plugins

`cosec-gateway-server` loads external extension jars from `/opt/cosec-gateway-server/plugins` (`$APP_HOME/plugins`) by
default, pre-created empty in the image, owned by `root` and read-only (`0755`) to `appuser`. Set `COSEC_PLUGINS_DIR`
to read from another directory.

- **Launcher-level variable, not a Spring property.** `COSEC_PLUGINS_DIR` is consumed and unset by
  `bin/cosec-gateway-server` before `exec`ing the JVM, so Spring Boot's
  [unknown-property check](./configuration.md#unknown-properties) never sees or rejects it.
- **AOT cache preservation.** When the plugins directory is missing or holds no `.jar` files, the start script leaves
  `CLASSPATH` byte-for-byte unchanged so the image's JDK 25 [AOT cache](#aot-cache) remains active. When `.jar` files
  are present, the script appends them to `CLASSPATH` in deterministic order; under the default `-XX:AOTMode=auto`, the
  JVM ignores the pre-trained cache and starts normally unless you [retrain the cache](#training-your-own-cache) in a
  derived image.
- **Auto-registration.** Any Spring Boot or Spring Cloud Gateway extension jar declaring auto-configuration in
  `META-INF/spring/org.springframework.boot.autoconfigure.AutoConfiguration.imports` is picked up automatically without
  forking or rebuilding the image — for example, a custom `ReactorServiceInstanceLoadBalancer`, a service discovery
  starter, a `MembershipProvider`, an `AttributeProvider`, or a `DecisionListener` audit plugin
  ([Extending CoSec](../architecture/extending.md)). Custom gateway filters and load balancers follow the gateway
  [filter order](../integration/web.md#filter-order) and read the verified context as described in
  [Accessing the security context](../integration/web.md#accessing-the-security-context).

On Kubernetes, populate `/opt/cosec-gateway-server/plugins` from an `initContainer` into an `emptyDir` volume (compatible
with a read-only root filesystem):

```yaml
initContainers:
  - name: install-plugins
    image: registry.example.com/platform/gateway-plugins:1.0.0
    command: ["sh", "-c", "cp /plugins/*.jar /target/"]
    volumeMounts:
      - name: plugins
        mountPath: /target
containers:
  - name: gateway
    image: ghcr.io/ahoo-wang/cosec-gateway:<version>
    volumeMounts:
      - name: plugins
        mountPath: /opt/cosec-gateway-server/plugins
        readOnly: true
volumes:
  - name: plugins
    emptyDir: {}
```

> [!CAUTION]
> **Least-privilege RBAC for Kubernetes discovery plugins.** When mounting a Kubernetes discovery plugin (such as Spring
> Cloud Kubernetes Discovery) to resolve `lb://` routes, **never grant** `pods`, `secrets`, or `configmaps` permissions
> (`get`, `list`, `watch`) to a public-facing gateway `ServiceAccount`: compromising the edge pod would expose cluster
> pod environment variables and full topology. Restrict its read-only `Role` / `ClusterRole` strictly to
> `discovery.k8s.io/endpointslices` and `services` (`get`, `list`, `watch`).

- **Production tuning.** The image runs on JDK 25 with generational ZGC (`-XX:+UseZGC`) and Netty's Linux transport
  (`netty-all`); size heap and direct memory together ([Memory](#memory)). When the gateway terminates TLS directly
  rather than behind an ingress controller, adding `netty-tcnative-boringssl-static` offloads TLS to native
  OpenSSL/BoringSSL. Keep custom `GatewayFilter`s, `ReactorServiceInstanceLoadBalancer`s, `AttributeProvider`s, and
  `REQUIRED` listeners non-blocking and local
  ([Rules every extension follows](../architecture/extending.md#rules-every-extension-follows)), and scope distributed
  Redis rate-limit rules to routes that need cross-instance counting so hot-path authorization stays in-memory on local
  snapshot copies.

## What the gateway authorizes

CoSec runs as a Spring Cloud Gateway global filter over routed requests in the `http` namespace (no route map is loaded;
routes live under `spring.cloud.gateway.server.webflux.routes`). Actuator endpoints are not routed or authorized by
CoSec, and startup refuses any actuator endpoint other than `health` on the application port
([Actuator on a gateway](../integration/web.md#actuator-on-a-gateway)).

On permitted routed requests, the gateway forwards:

- **`CoSec-Identity`** for authenticated principals on eligible routes (`lb://`, `lb:http://`, `lb:https://`,
  `lb:ws://`, `lb:wss://`, or route metadata `cosec-identity: true`), stripping any client-sent `CoSec-Identity` before all filters
  and again before forwarding ([Forwarding the identity](../integration/web.md#forwarding-the-identity)). Disable via
  `cosec.gateway.identity.enabled=false`.
- **No client credentials** (`Authorization` header, API key header, `authorization` query param/cookie) unless
  `cosec.gateway.identity.forward-authorization=true` on an identity-receiving route; other cookies pass through.
- **`CoSec-Request-Id`**, the gateway's request id.

Non-expiring credentials (an API key without `expires-at`) cannot be forwarded: on an identity-receiving route the
gateway answers `500` and logs `Request [<requestId>]: the identity cannot be forwarded.`

## Services behind the gateway

A downstream service either enforces policies itself (`cosec.pipeline.mode=enforce`, default) or trusts the gateway via
`cosec.pipeline.mode=gateway`, reading only `CoSec-Identity` with no keys, documents, Redis, route map, or decision
listeners ([Services behind the gateway](../integration/web.md#services-behind-the-gateway); see
[`k8s/examples/gateway-mode-service-networkpolicy.yaml`](https://github.com/Ahoo-Wang/CoSec/blob/main/k8s/examples/gateway-mode-service-networkpolicy.yaml)).

An `enforce` host that runs the control plane (standalone host or embedded in an IAM service) uses
[`cosec.pipeline.caller=forwarded-identity`](./configuration.md#pipeline): it wires snapshots and the control plane,
trusts `CoSec-Identity` without verifying credentials, skips web-adapter `http:` decisions, and relies on the gateway
for HTTP authorization and on control-plane policies for each control operation.

```mermaid
flowchart LR
    C([Client]) -->|token or API key| G[cosec-gateway-server<br>decides with the documents]
    G -->|CoSec-Identity| S1[Service<br>mode=gateway]
    G -->|CoSec-Identity| S2[Service<br>mode=gateway]
    G --- R[(Redis)]
```

**Network boundary requirement.** Because a service in `gateway` mode (or `caller=forwarded-identity`) trusts any
`CoSec-Identity` it receives, enforce in the network (`NetworkPolicy`, private network, or mTLS) that only the gateway
(or explicitly named trusted callers) can reach it, and declare the boundary explicitly — there is no default, and any
value other than `true` fails startup
([Troubleshooting](./troubleshooting.md#startup-fails-because-the-network-boundary-is-not-stated)):

```yaml
cosec:
  pipeline:
    mode: gateway
    identity:
      only-gateway-can-reach: true   # or COSEC_PIPELINE_IDENTITY_ONLYGATEWAYCANREACH=true
```

This property signs nothing; keeping the network boundary true is the operator's responsibility (signing the header is
planned for a later 8.x release; see [Trust boundaries](../guide/security-model.md#trust-boundaries)).

**No hidden-method filters behind a gateway.** The gateway strips `X-HTTP-Method-Override`, `X-HTTP-Method`, and
`X-Method-Override` (case- and separator-insensitive, e.g., `X_HTTP_Method_Override`) from every forwarded request, but
cannot inspect form bodies (`_method`). Services in `gateway` mode (or `caller=forwarded-identity`) fail startup if
`spring.mvc.hiddenmethod.filter.enabled`, `spring.webflux.hiddenmethod.filter.enabled`, or a `HiddenHttpMethodFilter`
bean / `FilterRegistrationBean` is present. For non-CoSec backends (such as Rails or Laravel), disable body/query
method override so `DENY` rules on `http:DELETE` cannot be bypassed.

Startup also fails if `cosec.pipeline.mode` is invalid or set to `gateway` on a Spring Cloud Gateway host.

## Before the first request

Before serving traffic in each environment, ensure:

1. **Redis meets durability and eviction requirements.** Configure `maxmemory-policy noeviction`, persistence, HA
   failover, and backups ([Redis requirements](./storage.md#redis-requirements)). On managed Redis that blocks `INFO`,
   set `COSEC_AUTHORIZATION_SNAPSHOT_EVICTIONCHECK=warn` alongside `cocache.redis.assume-maxmemory-policy=noeviction`.
2. **Initial documents and bootstrap admin.** Seed documents with `cosec-migrate publish` and bootstrap the first
   administrator with `cosec-migrate bootstrap` using the same Redis and `cosec.key-prefix`
   ([The first documents](./storage.md#the-first-documents)).
3. **Per-instance ids (if using per-pod Redis ACLs).** Set `COSEC_AUTHORIZATION_SHADOW_INSTANCEID` per pod
   ([Who may write which keys](./storage.md#who-may-write-which-keys)).
4. **Identical `AttributeProvider`s across every host.** Every gateway, data-plane service, and control-plane host must
   register the same `AttributeProvider`s and `ext.*` attribute types, or changes accepted by the control plane will
   fail to compile (`CANDIDATE_ERROR` in shadow windows, or `503` if published without shadowing).

## Readiness

An instance becomes ready (`ACCEPTING_TRAFFIC`) only after installing the platform document plus every document in
[`prewarm-apps` and `prewarm-tenants`](./configuration.md#snapshot) (host-declared apps also prewarm via
`prewarm-host-apps`). Prewarm apps and tenants whose first request cannot wait or whose document compilation exceeds the
[cold-load timeout](./configuration.md#computed-not-configured) (2 s, 40 % of the 5 s pipeline timeout); avoid listing
every tenant, since any failing prewarm document keeps the pod unready
([Troubleshooting](./troubleshooting.md#instance-is-not-ready)).

- **Probes by host type.** On `cosec-gateway-server`, probe `/livez` and `/readyz` on port 8080. On a WebMvc app, probe
  liveness on the management port; on a deciding WebFlux app, use a `tcpSocket` liveness probe on the application port
  (HTTP liveness returns `503` before the platform document exists); on a `gateway` / `forwarded-identity` WebFlux host,
  HTTP probes on the management port pass ([Actuator on an application](../integration/web.md#actuator-on-an-application)).
- **Health indicators.** `cosecSnapshot` reports `UP` once required documents are installed (`platform`, `prewarmed`,
  `missing`, plus `invalid`/`invalidFirst` on compilation errors). Include it in readiness if you want details on the
  readiness endpoint:

```yaml
management:
  endpoint:
    health:
      group:
        readiness:
          include: readinessState,cosecSnapshot
```

Keep `cosecSnapshotEviction` out of readiness probes (it is a monitoring alert; including it would pull all pods out of
rotation simultaneously on a Redis policy change). Never point a load balancer at aggregate `/actuator/health`, which
turns `DOWN` on both `cosecSnapshot` and `cosecSnapshotEviction`; poll the readiness group or exclude
`cosecSnapshotEviction` ([Observability](./observability.md)).

## Shutdown

During shutdown, decision listeners stop accepting events and drain queued `BEST_EFFORT` events (audit log, Kafka,
metrics) for up to 1/6 of `spring.lifecycle.timeout-per-shutdown-phase` (5 s at default), then drop the remainder; the
Kafka audit listener gets another equal interval to flush in-flight sends. Set `terminationGracePeriodSeconds` to cover
`preStop`, Spring's graceful shutdown, and twice that drain budget.

## The control-plane host {#the-control-plane-host}

Run the control plane as a dedicated container image (`ahoowang/cosec-control`, `ghcr.io/ahoo-wang/cosec-control`,
`registry.cn-shanghai.aliyuncs.com/ahoo/cosec-control`) built from
[`platform/control-server/Dockerfile`](https://github.com/Ahoo-Wang/CoSec/blob/main/platform/control-server/Dockerfile)
with the same tagging, multi-arch, JDK 25, and [AOT cache](#aot-cache) model as the gateway image (or embed the control
plane in an IAM service; see [Topologies](./topologies.md#the-control-plane)).

- **Bundled modules and defaults.** Starter + `cosec-control` + `cosec-cocache` + WebFlux, Kafka audit (off), ip2region
  (off — enable with `COSEC_IP2REGION_ENABLED=true` wherever gateways enable it), tracing, and Prometheus metrics on
  port 8081 ([`application.yaml`](https://github.com/Ahoo-Wang/CoSec/blob/main/platform/control-server/src/main/resources/application.yaml)).
  Runs in `cosec.pipeline.mode=enforce` with `cosec.pipeline.caller=forwarded-identity`: verifies and issues no tokens
  (no `COSEC_JWT_SECRET` needed). Mount overrides at `/opt/cosec-control-server/config/application.yaml`.
- **Refused configurations.** Startup fails if `cosec.enabled=false`, `cosec.control.enabled=false`,
  `cosec.control.http.enabled=false`, `cosec.pipeline.mode=gateway`, `cosec.pipeline.caller=credential`, or any of
  `cosec.jwt.enabled`, `cosec.api-key.enabled`, or `cosec.authentication.login.enabled` is `true` (use your own app to
  combine login/verification with the control plane).
- **Required boundary statement.** With the default service port (8082) enabled, set
  `COSEC_PIPELINE_IDENTITY_ONLYTRUSTEDCALLERSCANREACH=true` once network policies enforce it (`only-gateway-can-reach`
  is rejected while the service port is enabled; hidden-method filters are also refused).

Local loopback test (safe only because bound to `127.0.0.1`):

```bash
docker run -d -p 127.0.0.1:8080:8080 \
  -e SPRING_DATA_REDIS_URL=redis://redis:6379 \
  -e COSEC_PIPELINE_IDENTITY_ONLYTRUSTEDCALLERSCANREACH=true \
  ahoowang/cosec-control:<version>
```

### Ports, and who reaches each {#control-plane-ports}

| Port | Purpose | Allowed callers |
|---|---|---|
| **8080** | Operators' API (`/cosec/control/**`, `cosec.control.http.base-path`, full [control API](../policies/testing.md#the-control-plane)) | Gateway pods only |
| **8082** | Service API (`cosec.control.http.service-port`): narrow profile for services calling directly (`GET /documents?kind=` with `cosec:read` on `doc/tenant` or `doc/app`, tenant/app documents and their change flow; [Changing policies from your code](../integration/checks.md#changing-policies-from-your-code)); all other routes answer `404` | Explicitly named service pods only |
| **8081** | Management port (`/actuator/health/liveness`, `/readiness`, `/prometheus`); passes identity-less probes, rejects malformed `CoSec-Identity`, returns `404` for control routes | Monitoring only |

Port routing uses the actual TCP connection port (ignoring `X-Forwarded-Port`/`X-Forwarded-Host`), and port 8082 shares
the main server's TLS/mTLS configuration. Never expose 8081 externally.

- **No edge `http:` gate on the control host.** Requests on 8080 and 8082 do not run `http:` policy decisions or edge
  rate limits (operators' requests are authorized and rate-limited by the gateway; port 8082 relies on network admission
  and the calling service). Every control operation is still authorized by policy for the stated principal.
- **Service port trust limits.** Any pod admitted to 8082 can assert any principal and publish alone whatever that
  principal's stated roles hold (or project roles with `cosec:manage-roles`); anything beyond what grant analysis proves
  still waits for human approval on 8080 behind the gateway (and changes prepared on 8080 are re-analyzed if published
  on 8082). Admit only services trusted with the roles they may assert.
- **Gateway routing & service client.** Tag the gateway route to port 8080 with `cosec-app-id: cosec-control` so
  identities for other apps are refused:

```yaml
spring:
  cloud:
    gateway:
      server:
        webflux:
          routes:
            - id: control
              uri: lb://cosec-control
              predicates:
                - Path=/cosec/control/**
              metadata:
                cosec-app-id: cosec-control   # matches cosec.control.app-id
```

Services call port 8082 via `HttpControlService` (`cosec-control-http`, configured via `cosec.control.service-url`),
which writes `CoSec-Identity` (missing identity returns `401`; bearer tokens are ignored). When relaying a user
(`ControlCaller.of`), all token attributes, roles across all spaces, and attached policy ids are forwarded so `DENY`
rules evaluate identically to in-process calls — within a 6 KB header limit (1,024 chars per string); oversized payloads
fail before sending rather than silently dropping attributes or memberships. `ControlCaller.service` sends no
attributes.

Because a workload reaching the control host can assert any principal (including platform admin and self-approval), the
three per-port `NetworkPolicy` manifests in [`k8s/control/`](#kubernetes) are the primary security control
([What the control plane trusts](./topologies.md#what-the-control-plane-trusts)).

### The store, readiness and replicas {#control-plane-store}

- **Dedicated Redis account.** Give the control host its own read-write Redis user for `<s>:` (including its own
  `<s>:shadow:status:<instance>`, `<s>:shadow:resident:<instance>`, and `<s>:shadow:instances:*`), while gateways stay
  read-only on snapshots/candidates ([Who may write which keys](./storage.md#who-may-write-which-keys)).
- **No shadow-window participation.** `cosec.authorization.shadow.enabled` is `false` in the image: replicas publish
  status with `shadows: false` (still counted by `propagation`) and never hold shadow windows open.
- **Readiness.** Ready once the platform document is installed and `cosecControlStoreFormat` is `UP` (the image adds
  `cosecControlStoreFormat` to its readiness group; legacy unmigrated control lists keep the pod unready until
  `cosec-migrate repair-references` runs; [Snapshot health](./observability.md#snapshot-health)). Liveness and Docker
  `HEALTHCHECK` probe `/actuator/health/liveness` on port 8081.
- **Replicas and upgrades.** One replica suffices for typical operator traffic; two replicas are supported (maintenance
  passes coordinate via Redis leases and changes advance via CAS, exercised in [the system test](#the-system-test)) and
  recommended with a `PodDisruptionBudget` for zero-downtime node drains. The Kubernetes manifest uses `strategy: Recreate`
  to stop old replicas before starting new ones during store-format maintenance.
- **Memory.** The control host divides the documents' heap quarter into thirds across three holders: its pipeline
  snapshot source, the control plane's snapshot source, and the shared cache for `simulate`/`explain`/`analyze`/lock-out
  checks (~4,800 typical tenants per source on a 2 GiB heap). The image defaults to `-Xms512M -Xmx2048M` with the same
  ZGC and metaspace/direct-memory flags as the gateway; `k8s/control/` sizes dev at 768 MiB heap / `1536Mi` limit and
  production at 2 GiB heap / `3200Mi` limit ([Memory](#memory)).

## Kubernetes

[`k8s/`](https://github.com/Ahoo-Wang/CoSec/tree/main/k8s) provides [Kustomize](https://kustomize.io/) bases and
overlays. Always deploy an overlay, never a base directly.

| Directory | Role | Contents |
|---|---|---|
| `base/` | Gateway base | Deployment (768Mi, 256 MiB heap), Service (80 → 8080; 8081 unpublished), hashed ConfigMap for `application.yaml` (replace demo CORS/discovery/routes), pinned `ghcr.io/ahoo-wang/cosec-gateway` tag |
| `control/` | Control-host base | Deployment (`strategy: Recreate`, 1 replica, probes on 8081), Services `cosec-control` (80 → 8080) and `cosec-control-service` (80 → 8082), ConfigMap, **three per-port NetworkPolicies**, headless Service `cosec-control-pods`, and Job `cosec-control-boundary-check`. Deliberately omits `COSEC_PIPELINE_IDENTITY_ONLYTRUSTEDCALLERSCANREACH=true` so only the applied overlay asserts it alongside the check |
| `overlays/dev/` | Single-user trial (**unsafe on shared clusters**) | Namespace `cosec-dev`, gateway + control host (1536Mi, 768 MiB heap) + unauthenticated Redis 7.4 (`noeviction`, `emptyDir` — pod deletion wipes data). Asserts the control-host boundary, which is unsafe if the cluster CNI does not enforce `NetworkPolicy` (the boundary-check Job detects this) |
| `overlays/production/` | Production template | Namespace `cosec`, external Redis ConfigMaps (`cosec-gateway-redis`, `cosec-control-redis`) and Secrets (`cosec-redis-secret`, `cosec-control-redis-credentials`), gateway HPA (2–10 pods at 70 % of 1 CPU), gateway & control PDBs, gateway NetworkPolicy (8080 open, 8081 from `monitoring` only), 3200Mi / 2 GiB heap per pod, anti-affinity spread, and control-host boundary patch |

### Deploying

1. **Create namespace and secrets** (none are stored in the repo):

   ```bash
   kubectl create namespace cosec-dev
   kubectl -n cosec-dev create secret generic cosec-jwt-secret --from-literal=secret="$(openssl rand -base64 48)"
   ```

   For `production` (namespace `cosec`), also create `cosec-redis-secret` (`password`, optional `username`) and
   `cosec-control-redis-credentials` (`username`, `password`).
2. **Production: configure Redis and routes.** Set Redis addresses in `cosec-gateway-redis` and `cosec-control-redis`
   (or `SPRING_DATA_REDIS_CLUSTER_NODES` for Redis Cluster) and layer your own overlay replacing `cosec-gateway-config`
   (`behavior: replace`) and image tags.
3. **Apply the overlay**, deleting `cosec-control-boundary-check` first so the immutable Job template updates and
   re-runs fresh:

   ```bash
   kubectl -n cosec-dev delete job cosec-control-boundary-check --ignore-not-found
   kubectl apply -k k8s/overlays/dev
   ```

   A single initial gateway restart (`1`) is normal if the gateway starts before Redis accepts connections
   ([Troubleshooting](./troubleshooting.md#a-gateway-restarts-once-right-after-it-is-deployed)).
4. **Publish the platform document.** Gateways stay out of the Service (`kubectl rollout status` waits) until the
   platform document is published. In `dev`, port-forward `svc/redis 6379` and run
   `cosec-migrate publish --to-redis redis://localhost:6379 --in <dir>` ([The first documents](./storage.md#the-first-documents)).
5. **Verify traffic** via `kubectl -n cosec-dev port-forward svc/cosec-gateway 8080:80`.
6. **Production: verify the control-plane network boundary** after every apply:

   ```bash
   kubectl -n cosec delete job cosec-control-boundary-check --ignore-not-found
   kubectl apply -k k8s/overlays/production
   kubectl -n cosec wait --for=condition=complete job/cosec-control-boundary-check --timeout=900s
   ```

   If the Job fails, `kubectl logs job/cosec-control-boundary-check` reports which port was reachable — remove the
   boundary statement from your overlay (stopping the control host) until your CNI enforces `NetworkPolicy`. It also
   fails if the host never listened within 10 min or the CNI rejects instead of dropping (verify manually).

### What the manifests set

- **No service links** (`enableServiceLinks: false`), preventing Kubernetes from injecting `COSEC_GATEWAY_SERVICE_HOST`
  or `COSEC_GATEWAY_PORT_80_TCP_ADDR` (the [unknown-property check](./configuration.md#unknown-properties) skips them
  anyway; DNS is used instead).
- **`restricted` Pod Security Standard.** Runs as `appuser` (uid/gid `999`), read-only root filesystem,
  `allowPrivilegeEscalation: false`, all capabilities dropped, `RuntimeDefault` seccomp,
  `automountServiceAccountToken: false`. Writes only to `emptyDir` volumes at `logs/`, `data/`, and `/tmp` (AOT cache
  is read-only).
- **Probes & Actuator.** Gateway startup/liveness probes hit `/livez` and readiness hits `/readyz` on port 8080 (never
  `/actuator/health`). Port 8081 exposes only `health` and `prometheus` with `management.endpoint.gateway.access: none`
  and is restricted to the `monitoring` namespace in production.
- **Graceful shutdown.** `preStop` sleep 5 s + `terminationGracePeriodSeconds: 45` covering Spring's 30 s shutdown and
  listener drain ([Shutdown](#shutdown)).
- **Control-host network policies.** Three per-port policies (`cosec-control-operators`, `cosec-control-services`,
  `cosec-control-management`). **As shipped, `cosec-control-services` matches a nonexistent namespace/label and admits
  no one** — update it with one `from` entry per trusted calling service. No egress policies are set.
- **JVM flags** via `JAVA_OPTS`: `JVM_MEMORY_OPTS`, `-XX:+ExitOnOutOfMemoryError`, and
  `-Djava.net.preferIPv4Stack=true` ([netty#16082](https://github.com/netty/netty/issues/16082)).

### Memory

| Component | `dev` (base) | `production` |
|---|---|---|
| Memory request & limit | `768Mi` | `3200Mi` |
| Heap (`-Xms` = `-Xmx`) | `256 MiB` | `2 GiB` |
| Direct memory (`-XX:MaxDirectMemorySize`) | up to `64 MiB` | up to `256 MiB` |
| Native (AOT class data ~105 MiB, JIT, metaspace, GC, threads) | ~`220 MiB` | ~`250 MiB` |
| Headroom for page cache & peaks | ~`230 MiB` | ~`650 MiB` |
| CPU request / limit | `250m` / `1` | `1` / `2` |

- **ZGC commits the full heap up front** as shared memory; an undersized container limit OOM-kills within seconds.
- **Explicit `-Xmx` drives CoSec's derived budgets.** CoSec sizes caches and queues from `Runtime.maxMemory()` (logged
  at startup as `heap <n> MiB (Runtime.maxMemory())`). Always set explicit `-Xms`/`-Xmx` via `JVM_MEMORY_OPTS` (which
  overrides `-XX:MaxRAMPercentage` and the start script's `-Xms2048M -Xmx2048M -XX:MaxMetaspaceSize=256M
  -XX:MaxDirectMemorySize=512M` defaults; `JAVA_TOOL_OPTIONS` runs first and cannot override them). Size the container
  limit to `heap + direct memory + ~250 MiB + 25 % headroom` and change `JVM_MEMORY_OPTS` alongside the container limit.
- **Direct memory & CPU.** Direct memory is an upper bound consumed by Netty buffers as traffic grows; observe via
  `jvm_buffer_memory_used_bytes{id="direct"}` or `jcmd <pid> VM.native_memory`. The JVM sizes GC, JIT, and Netty pools
  from the CPU limit; HPA scales on CPU request.
- **Document capacity.** Compiled documents share one quarter of the heap (1/16 of that quarter holds absent-id entries
  at 512 B each: 65,280 tenant ids and 256 app ids at 2 GiB). Resident documents are weighed dynamically every
  revalidation pass and before eviction (`cosec.snapshot.bound` tracks the live bound next to
  `cosec.snapshot.installed`). **A 2 GiB heap holds ~14,500 typical tenant documents** (34.6 KB estimated, 29.5 KB
  retained); use a 2.5 GiB heap (`-Xmx2560m`) for ~18,200. Measure your own documents via
  `jvm_memory_used_bytes{area="heap"}` or `jcmd <pid> GC.heap_info` after a full GC
  ([A pod runs out of memory](./troubleshooting.md#a-pod-runs-out-of-memory)).

Measured on the container image (`linux/arm64`, read-only rootfs, ~45,000 requests): containers settled at 471 MiB
(`dev`) and 1,277 MiB (`production`) with no OOM kills.

## Sizing a SaaS gateway {#sizing-a-saas-gateway}

When the gateway enforces policies for a multi-tenant platform with downstream services in `gateway` mode, only gateway
replicas hold documents and revalidate them against Redis. Benchmarks below use 10,000 and 50,000 tenants, 12 apps
(12 system roles each over a 100-permission catalog), and tenant documents with 5 custom roles (20 permissions each) and
20 role bindings.

### What a replica holds {#what-a-replica-holds}

| Entry | Retained heap |
|---|---|
| Tenant document (3.5 KB JSON) | ~30 KB |
| Tenant without a tenant document | ~470 B |
| App document (14 KB JSON) | ~235 KB (~2.8 MB for 12 apps) |
| Evicted document tombstone (last revision for regression detection) | ~130 B |
| Token "not revoked" cache entry (30 s TTL) | ~290 B |
| Principal "not revoked" cache entry (30 s TTL) | ~230 B |

At 2 GiB heap, the documents' quarter (512 MiB) holds ~14,500 typical tenant documents + 65,280 absent-tenant entries
(~510 MB full), and the two revocation tables share 1/8 of the heap (516,222 entries each, ~260 MB full) — ~780 MB live
total. Size heap at `2 × live data + 256 MiB` for ZGC headroom, then apply the container limit rule in [Memory](#memory).
Requests for evicted tenants re-read Redis (plus ~55 µs compile CPU for tenant documents): with uniform traffic over
50,000 tenants with documents, a 16,384 bound reads Redis on ~670 of every 1,000 requests.

### How long a revalidation pass takes {#how-long-a-revalidation-pass-takes}

Revalidation confirms 16 entries concurrently (~`entries × conditional-read ÷ 16`: 1.5 s at 0.3 ms/read or 5.1 s at
1 ms/read for 81,920 entries). At 7–13 µs of Redis CPU per read ([What revalidation costs Redis](./storage.md#what-revalidation-costs-redis)):

| Entries per replica | `revalidate-interval` | 5 replicas | 10 replicas | 20 replicas | 50 replicas |
|---|---|---|---|---|---|
| 10,000 | 10 s | 5,000 reads/s (4–7 % Redis) | 10,000/s (7–13 %) | 20,000/s (14–26 %) | 50,000/s (35–65 %) |
| 50,000 | 10 s | 25,000/s (18–33 %) | 50,000/s (35–65 %) | 100,000/s (70–130 %) | 250,000/s (175–325 %) |
| 50,000 | 30 s | 8,300/s (6–11 %) | 16,700/s (12–22 %) | 33,000/s (23–43 %) | 83,000/s (58–108 %) |

Raise `revalidate-interval` when `replicas × entries ÷ interval × 10 µs` approaches 50 % of one Redis primary (Redis
Cluster divides load by primary count).

### Settings to copy {#settings-to-copy}

| Tenants | With tenant doc | Active tokens (30 s) | Derived capacity (docs + absent) | `revalidate-interval` | Live entries + revocations | `-Xms` = `-Xmx` | Memory limit |
|---|---|---|---|---|---|---|---|
| 10,000 | 10 % | ≤ 150,000 | 10,924 + 48,960 | `10s` | 34 + 80 MB | `1536m` | `2560Mi` |
| 10,000 | 100 % | ≤ 150,000 | 10,924 + 48,960 | `10s` | 300 + 80 MB | `1536m` | `2560Mi` |
| 50,000 | 10 % | ≤ 500,000 | 10,924 + 48,960 | `10s` | 170 + 200 MB (387,166 revocations/table) | `1536m` | `2560Mi` |
| 50,000 | 100 % | ≤ 500,000 | 58,264 + 261,120 | `30s` | 1.49 GB + 260 MB | `8g` | `11Gi` |

Example for the 50,000-tenant (100 % with tenant documents) profile:

```yaml
cosec:
  authorization:
    snapshot:
      revalidate-interval: 30s
```

Set `JVM_MEMORY_OPTS` to `-Xms8g -Xmx8g -XX:MaxDirectMemorySize=256m -XX:MaxMetaspaceSize=256m` and memory request/limit
to `11Gi` (a 4 GiB heap holds ~29,100 of these documents and re-reads Redis on ~417/1,000 requests).

### What a new replica costs {#what-a-new-replica-costs}

A freshly started replica is warm for the platform document, route-named apps (`prewarm-host-apps`), and
`prewarm-apps`/`prewarm-tenants`, and cold for all other tenants. Each cold tenant's first request incurs one Redis read
plus compilation (~0.6 ms total with 0.3 ms Redis RTT, bounded by the 2 s cold-load timeout). List your busiest tenants
in `prewarm-tenants`.

During a cold burst, documents rejected by a full compile queue (default 64) retry every few milliseconds until the 2 s
cold-load timeout before answering `503`. Measured on 4 shared vCPUs (`ColdBurstBenchmark`, tenant documents with 30
policies and 60 bindings):

| Simultaneous cold tenants | Time to serve all (zero refusals) |
|---|---|
| 100 | 13 ms |
| 500 | 67 ms |
| 2,000 | 620 ms |

Throughput is bounded by the compile thread pool (1 thread per 2 cores, max 4; ~3,000–3,500 cold documents/s on 4 vCPUs)
rather than queue depth:

| Compile queue capacity | Full-queue memory | Burst of 2,000 | Burst of 10,000 (served / refused at deadline) |
|---|---|---|---|
| 64 (default) | ~0.9 MB | 571 ms (all served) | 5,517 / 4,483 |
| 1,024 | ~15 MB | 525 ms (all served) | 5,499 / 4,501 |
| 16,384 | ~240 MB | 487 ms (all served) | 8,361 / 1,639 |

### Memberships at the gateway {#memberships-at-the-gateway}

Because the default image carries no `MembershipProvider`, roles come from the access token's `roles` claim (`roleId`
for default space, `roleId@space` otherwise; [Roles and spaces](../integration/authentication.md#roles-and-spaces)).
Namespace role ids by app (`wms.clerk`) because token roles are not app-qualified.

| Roles held | Role id format | `roles` claim | Full access token (HS256) |
|---|---|---|---|
| 1 in each of 12 apps (default space) | short (`app07.role03`) | 181 B | 572 B |
| 1 in each of 12 apps × 5 spaces (60) | short (`app07.role03@space-0001`) | 1.6 KB | 2.4 KB |
| 1 in each of 12 apps × 5 spaces (60) | ~25 chars per side | 3.3 KB | 4.7 KB |

Keep header budgets in mind: Reactor Netty caps total request headers at `server.max-http-request-header-size` (8 KB
default; ~100 long `role@space` entries), `CoSec-Identity` caps forwarded roles and attached policy ids at
`cosec.gateway.identity.max-size` (6 KB — oversized principals fail with `500` rather than truncating), and downstream
services accept up to 8 KB (`cosec.pipeline.identity.max-size`, deriving a 16 KB server header limit unless explicitly
set).

Per-request cost does not scale with tenant membership count. If distinct active tokens within 30 s exceed the
revocation cache share (516,222 entries/table at 2 GiB), `cocache.misses` (`cocache_misses_total`) for
`RevokedTokenCache` / `RevokedSubjectCache` rises — add heap. For how quickly removed roles take effect (via
`MembershipRefresh`, `from-token`, or immediate `TokenRevoker.revokeSubject`), see
[How long a removed role lives](../integration/authentication.md#how-long-a-removed-role-lives) and
[Revoking every token of a principal](../integration/authentication.md#revoking-every-token-of-a-principal).

## How CI checks the image

After image push, the `aot-smoke` job in
[`docker-deploy.yml`](https://github.com/Ahoo-Wang/CoSec/blob/main/.github/workflows/docker-deploy.yml) runs
[`aot-smoke.sh`](https://github.com/Ahoo-Wang/CoSec/blob/main/platform/gateway-server/aot-smoke.sh) against Redis 7:
publishes a platform document via `cosec-migrate publish`, boots with `-XX:AOTMode=on`, adds a `/smoke/**` route,
verifies `/livez` (`200`), anonymous (`401` `problem+json`), valid HS256 token (`200`), and `DENY` (`403`
`problem+json`), and confirms the Docker `HEALTHCHECK` passes.

## The system test {#the-system-test}

[`system-test.yml`](https://github.com/Ahoo-Wang/CoSec/blob/main/.github/workflows/system-test.yml) exercises a full
multi-process deployment over Docker Compose on nightly `main` builds, relevant PRs, and manual runs (~5 min):

```bash
gh workflow run system-test.yml --ref main -f ref=<commit>
```

Pass `-f image=ghcr.io/ahoo-wang/cosec-gateway:<tag>` to test a published gateway image (the control-plane host image
is always built from `ref`). Artifacts (`system-test-<leg>-<run id>-<attempt>`, plus `system-test-kind-<run id>-<attempt>`) upload container logs, JUnit results, and
request/response transcripts.

The suite runs two full stacks — two `cosec-control-server` replicas behind two gateways + a third fail-closed
revocation gateway + gateway-mode backend + IAM + enforcing Spring MVC service, and a second stack with the control
plane embedded in IAM — against `noeviction` Redis, verifying over the network:

- Cold start (`503`/unready before publish, ready after `publish` + `bootstrap`), identity forwarding/stripping,
  [`contract/`](https://github.com/Ahoo-Wang/CoSec/tree/main/contract) problem types, and path edge cases.
- Multi-app gateway routing, tenant isolation, deny-first, app/tenant updates without restarts, and host-app prewarming.
- Full control-plane lifecycle (rejections, live shadow windows across two control-host replicas including replica
  stoppage, approvals, publish, rollback, self-service tenant onboarding, service-port isolation and Kafka audit, and
  embedded SDK operation).
- Token/subject revocation, refresh rotation/reuse, clock skew, cross-gateway Redis rate limits, API keys, Redis
  outage/recovery, replica restarts under traffic, `@ahoo-wang/cosec-fetcher`, and decision metrics.
- A second [kind](https://kind.sigs.k8s.io/) job validating the [`k8s/`](https://github.com/Ahoo-Wang/CoSec/tree/main/k8s)
  dev overlay, probes, management-port Prometheus scraping, example `NetworkPolicy`, and both passing and failing
  directions of `cosec-control-boundary-check`.

The suite does not cover performance ([JMH](../architecture/overview.md#measuring)), cross-version skew, Redis Cluster,
TLS, or per-instance ACLs. Its shortened test bounds in
[`profile/shortened-bounds.yaml`](https://github.com/Ahoo-Wang/CoSec/blob/main/test/system-test/profile/shortened-bounds.yaml)
are strictly for CI — never copy them into production.

## AOT cache

Both application images ship a JDK 25 AOT cache ([JEP 483](https://openjdk.org/jeps/483),
[JEP 514](https://openjdk.org/jeps/514), [JEP 515](https://openjdk.org/jeps/515)): pre-linked startup classes plus
training method profiles mapped directly by the JVM at startup, with no code changes or Spring AOT required.

**Spring AOT and GraalVM native images are not currently supported.** CoSec's build does not run `processAot` or test
native images; support is planned for a later 8.x release. Use the JDK AOT cache here to accelerate startup. Attempting
a native build without complete configuration-metadata resources will fail closed on the
[unknown-property check](./configuration.md#unknown-properties).

### What it changes

- **Faster startup & warm-up.** Time to `Started GatewayServerKt` drops by ~25 % ([Measured startup](#measured-startup)),
  and stored method profiles shorten JIT warm-up.
- **Unchanged peak throughput.** Once JIT compiles hot paths, steady-state throughput matches a non-cached JVM
  ([Performance](../architecture/overview.md#performance)).
- **Memory & image size.** Adds ~104 MiB to the image and increases post-startup RSS by the mapped file-backed pages
  (~26 MiB in container, ~66 MiB native; not heap).

### How the image uses it

Each `Dockerfile` trains the cache in its final stage with
[`platform/aot-train.sh`](https://github.com/Ahoo-Wang/CoSec/blob/main/platform/aot-train.sh) against the final jars and
paths (writing `/opt/cosec-gateway-server/aot/cosec-gateway-server.aot` for the gateway):

1. **Record (`-XX:AOTMode=record`).** Boots with production JVM flags, ephemeral HTTP/management ports (safe for
   parallel multi-arch builds), and `cocache.backend=memory` (no Redis required), waits for `/actuator/health/liveness`,
   sends local HTTP and actuator requests to warm Netty/WebFlux/actuator classes, and stops cleanly with `SIGTERM`.
2. **Create (`-XX:AOTMode=create`).** Builds the `.aot` archive from the recorded configuration.
3. **Verify (`-XX:AOTMode=on -Dspring.context.exit=onRefresh`).** Fails the build if runtime flags cannot map the cache.

Classes loaded only when Redis responds (Lettuce connection paths) or on real policy decisions load normally on first
use. The image sets `-XX:AOTCache=…` via `JDK_JAVA_OPTIONS` (not `JAVA_OPTS`) so custom `JAVA_OPTS` keep the cache
active; harmless `[aot]` warnings from utility commands like `java -version` can be ignored.

### When the cache is not used

Under default `-XX:AOTMode=auto`, a mismatched cache (missing/truncated file, modified jar path/size/mtime, different
JDK build, or different GC such as `-XX:+UseG1GC`) is ignored and the JVM starts normally with:

```text
[error][aot] An error has occurred while processing the AOT cache. Run with -Xlog:aot for details.
[error][aot] Unable to map shared spaces
```

**Never set `-XX:AOTMode=on` in production** (it aborts startup on mismatch). Pass `-Xlog:aot` in `JAVA_OPTS` to
verify cache usage, or `-e JDK_JAVA_OPTIONS=` to disable it.

Editing `config/application.yaml` or environment variables keeps the cache valid. An empty or absent `plugins/`
directory keeps `CLASSPATH` unchanged; mounting external plugin jars changes `CLASSPATH` and falls back cleanly under
`-XX:AOTMode=auto` ([External plugins](#external-plugins)).

### Training your own cache

Retrain whenever jars, plugins, JDK, or GC change. In a derived image, run `aot-train.sh` as `root` in the final stage
after placing jars/config, then switch back to `appuser`:

```dockerfile
FROM ahoowang/cosec-gateway
USER root
COPY application.yaml config/application.yaml
RUN aot-train.sh /opt/cosec-gateway-server /opt/cosec-gateway-server/aot/cosec-gateway-server.aot
USER appuser
```

For your own JDK 25 Spring Boot service, run both steps with production classpath, working directory, and JVM flags:

```bash
# 1. Record: run a representative workload, then stop the JVM normally (SIGTERM is fine).
java -XX:AOTMode=record -XX:AOTConfiguration=app.aotconf -cp "$CLASSPATH" com.example.App
# 2. Create: needs no workload and exits by itself.
java -XX:AOTMode=create -XX:AOTConfiguration=app.aotconf -XX:AOTCache=app.aot -cp "$CLASSPATH" com.example.App
# Production
java -XX:AOTCache=app.aot -cp "$CLASSPATH" com.example.App
```

- **Train in place** in the final image stage (jar paths and mtimes are embedded in the cache).
- **Two-step over one-step.** `-XX:AOTMode=record` + `create` gives clean exit codes when training ends via `SIGTERM`
  (avoiding exit code `143` masking cache-creation failures).
- **Use throwaway credentials** during training — never bake production secrets into build layers or logs.
- **Multi-platform builds** train per architecture; increase `AOT_TRAIN_TIMEOUT` (default `300` s) if QEMU emulation is
  slow.

### Measured startup

Time to `Started GatewayServerKt` and JVM RSS 1 s after startup on Apple M4 (10 cores), alternating fresh JVMs (raw
data in [`docs/perf/gateway-aot-cache`](https://github.com/Ahoo-Wang/CoSec/tree/main/docs/perf/gateway-aot-cache)):

**Container** (Dragonwell 25.0.4, `linux/arm64`, Redis 7 container, 15 runs each, busy host load 4.4–6.7):

| | Median | Fastest | Interquartile range | RSS (median) |
|---|---|---|---|---|
| Without cache | 3.45 s | 2.46 s | 2.60 – 3.70 s | 524 MiB |
| With cache | 2.53 s | 1.83 s | 2.37 – 2.77 s | 550 MiB |

**Native macOS** (OpenJDK 25.0.5, `cocache.backend=memory`, 7 runs each, load 3.2–3.8):

| | Median | Range | RSS (median) |
|---|---|---|---|
| Without cache | 2.41 s | 2.40 – 2.45 s | 453 MiB |
| With cache | 1.84 s | 1.80 – 1.88 s | 519 MiB |

Startup is ~25 % faster across both environments (27 % container median, 26 % fastest, 24 % native), with 83 % of
loaded classes served from the cache (13,127 of 15,884).

**Next:** every setting and its default, in [Configuration](./configuration.md).
