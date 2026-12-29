---
title: "Choosing a Deployment"
description: "The ways to run CoSec: one service that enforces, a gateway with services behind it, a service that verifies another's tokens, a login service, and the control plane in its two deployments (its own host, or embedded in the IAM service). For each, what runs, what it needs, what it must reach and what holds it safe."
---

# Choosing a Deployment

For an operator or an architect deciding which processes run CoSec and what each one needs. Every topology below is a
set of Spring Boot applications on one Redis; they differ in who decides, who verifies tokens and who holds which
secret. Read the [hardening checklist](../guide/security-model.md#hardening-checklist) alongside it: this page says what
each topology rests on, and the checklist says what to verify before carrying traffic. Settings live in
[Configuration](./configuration.md), and container manifests in [Deployment](./deployment.md).

| Topology | Processes | Who decides | Who verifies tokens | Rests on |
|---|---|---|---|---|
| [One service that enforces](#one-service-that-enforces) | one application | the service | the service | the signing secret, and Redis |
| [A gateway, services in `gateway` mode](#a-gateway-with-services-behind-it) | a gateway and its services | the gateway | the gateway | the network between the gateway and the services |
| [A gateway and services that decide again](#a-gateway-and-services-that-decide-again) | a gateway and its services | both | both | the signing secret in every process, and Redis |
| [A service that verifies tokens another service issues](#a-service-that-verifies-tokens-another-service-issues) | one application beside an issuer | the service's own code | the service | the issuer's secret, and the issuer's Redis |
| [A login service](#a-login-service) | one application | | it issues | the signing secret |
| [Gateway, control-plane host and IAM](#control-plane-host) | a gateway, the `cosec-control` image and an IAM service | the gateway, for operators; the control plane, for each change | nobody on the host: it believes the identity it is sent | the network that admits its callers, and write access to Redis |
| [Gateway and an IAM that embeds the control plane](#control-plane-embedded) | a gateway and one IAM application | the gateway, for operators; the control plane, for each change | the IAM service issues; the gateway verifies | the gateway as the only way in, the IAM's own code, and write access to Redis |

## What every topology shares

- **Redis is the store of record** for documents, revocations and sessions, running `maxmemory-policy noeviction` with
  persistence, a replica and backups ([Redis requirements](./storage.md#redis-requirements)). Every process in one
  environment shares one `cosec.key-prefix`.
- **`cosec.jwt.secret` both signs and verifies.** HMAC is symmetric: **every process holding the secret can issue a
  token for any tenant, principal and role**, including the `(platform)` control-plane administrator. Treat a verifier
  as an issuer, store the secret in a secret store, and treat any leak as a compromise of every account. Because there
  is one secret per deployment and no key id, rotating it produces `401` `token-invalid` across mixed instances during a
  rolling restart and logs every session out; plan rotations in a quiet window.
- **Startup checks guard wiring.** The starter verifies required modules ([Modules](../guide/introduction.md#modules)),
  rejects unknown `cosec.*` keys and unreadable feature switches ([Feature switches](./configuration.md#feature-switches)),
  and logs one `INFO` startup summary—or one `WARN` when `cosec.enabled=false`
  ([Startup summary](./observability.md#startup-summary)).

## One service that enforces

What the Quick Start builds: one Spring Boot application with the default `cosec.pipeline.mode=enforce`.

| | |
|---|---|
| Runs | the application with `cosec-spring-boot`, a web adapter (`cosec-webflux` or `cosec-webmvc`), `cosec-cocache` (plus Spring's Redis and CoCache's starters); optionally `cosec-control`, `cosec-kafka`, `cosec-micrometer` |
| Sets | `cosec.jwt.secret`, `spring.data.redis.*`, and as needed `cosec.authorization.scope.app-id` and `cosec.authorization.remote-ip.max-trusted-index` |
| Reaches | Redis (primary), and Kafka when audit goes there |
| Rests on | the signing secret; the client address derived from proxies in front of it |
| CoSec checks | required modules; the three token stores; Redis `noeviction`; client-address settings; readiness on the platform document |
| CoSec does not check | Redis persistence or replication; distinct key prefixes across environments; secret parity across processes |

See [Quick start](../guide/quick-start.md), [Web integration](../integration/web.md) and [Storage](./storage.md).

## A gateway with services behind it

Spring Cloud Gateway decides with policies; each downstream service sets `cosec.pipeline.mode=gateway` and reads the
caller from the `CoSec-Identity` header the gateway forwards.

| | |
|---|---|
| Runs | the gateway (the [image](./deployment.md), or `cosec-gateway` with `cosec-cocache`), and each service with `cosec-webflux` or `cosec-webmvc` |
| Sets | gateway: `cosec.jwt.secret`, Redis, routes; service: `cosec.pipeline.mode=gateway` and `cosec.pipeline.identity.only-gateway-can-reach=true` (no Redis, no secret) |
| Reaches | gateway: Redis and the services; service: nothing of CoSec's |
| Rests on | **the network, alone** |
| CoSec checks | refuses startup without the reachability statement, with a hidden-method filter, or with `gateway` mode on a Spring Cloud Gateway host; logs one `INFO` line confirming the boundary statement; per request, rejects unreadable, unknown-version, expired or oversize headers |
| CoSec does not check | who can actually reach the service |

`CoSec-Identity` is unsigned base64url JSON. **A service in `gateway` mode trusts any `CoSec-Identity` it receives**:
anyone who can reach it can impersonate any principal, including the platform administrator. Enforce network isolation
before exposing the service—a Kubernetes `NetworkPolicy` admitting only the gateway's pods, a private network, or mutual
TLS. A default Kubernetes namespace has no policy and allows any pod in the cluster to send the header. Copy
[`k8s/examples/gateway-mode-service-networkpolicy.yaml`](https://github.com/Ahoo-Wang/CoSec/blob/main/k8s/examples/gateway-mode-service-networkpolicy.yaml)
to admit only pods labeled `app.kubernetes.io/name: cosec-gateway` in the gateway's namespace, and verify your CNI
plugin enforces it by testing from an unlabeled pod. `cosec.pipeline.identity.max-age` only limits replay of a captured
header; a forger sets `iat` to now. See [Services behind the gateway](./deployment.md#services-behind-the-gateway) and
[Trust boundaries](../guide/security-model.md#trust-boundaries).

## A gateway and services that decide again

The gateway authenticates and decides, forwards the credential (`cosec.gateway.identity.forward-authorization: true`,
only to `lb://` routes and routes marked `cosec-identity: true`), and each downstream service runs the full pipeline.

| | |
|---|---|
| Runs | the gateway as above, and services in `enforce` mode |
| Sets | on each service: the gateway's `cosec.jwt.secret`, Redis, the same `cosec.key-prefix`, and its own `cosec.authorization.scope.app-id` |
| Reaches | gateway and services: Redis |
| Rests on | the shared signing secret (see above), and matching key prefixes |
| CoSec checks | nothing across processes |
| CoSec does not check | whether the gateway and services share the same secret or key prefix |

A mismatched secret returns `401` `token-invalid` at the service; a mismatched prefix returns `503` because no platform
document is found. Documents, action names and double-enforcement flow are worked through in
[Gateway topologies](../scenarios/gateway.md).

## A service that verifies tokens another service issues

A resource server beside an issuer: it verifies the issuer's tokens and decides in its own code.

| | |
|---|---|
| Runs | one application in `enforce` mode, with `cosec-cocache`, and no login |
| Sets | the issuer's `cosec.jwt.secret` and `cosec.jwt.algorithm`; **the issuer's Redis** (`spring.data.redis.*`) and `cosec.key-prefix`; its own in-memory platform document |
| Reaches | the issuer's Redis |
| Rests on | the issuer's secret, and reading the issuer's revocations |
| CoSec checks | the three token stores at startup; logs a `WARN` when using `RevocationReader.NONE` |
| CoSec does not check | that the prefix matches the issuer's: a different prefix reads an empty revocation table and accepts revoked tokens silently |

See [A service that verifies tokens another service issues](../scenarios/resource-server.md) for the document and sample.

## A login service

The application that issues tokens (`cosec-login` and `cosec-jwt` come with the starter).

| | |
|---|---|
| Runs | one application with `cosec.authentication.login.*`, optionally serving refresh and logout routes |
| Sets | `cosec.jwt.*` and `cosec-cocache` for token stores; behind a gateway, `cosec.jwt.enabled=true` |
| Reaches | Redis (writes revocations and sessions) |
| Rests on | **the signing secret, the root of trust of every account** |
| CoSec checks | secret presence and length, token stores, and refresh/logout route configuration at startup |
| CoSec does not check | whether the gateway and verifiers hold the same secret |

See [Authentication](../integration/authentication.md) and
[What your application serves](../integration/clients.md#what-your-application-serves).

## The control plane {#the-control-plane}

The sole writer of policy documents: changes are validated, shadowed and approved before publishing. It runs in exactly
two deployments using the same code, differing in where it lives and who calls it.

### Gateway, control-plane host and IAM {#control-plane-host}

The control plane runs as its own process—the `cosec-control` image—behind the gateway. The IAM service calls its
service port like any other admitted service.

| | |
|---|---|
| Runs | the gateway as above; the [`cosec-control` image](./deployment.md#the-control-plane-host); and your IAM service, which issues tokens and calls the host's service port for programmatic changes |
| Sets | host: `cosec.pipeline.identity.only-trusted-callers-can-reach=true` (required to start), a Redis account with write access, and a per-port network policy admitting only its callers; gateway: route `/cosec/control/**` to the host with `cosec-app-id: cosec-control`; first administrator via `cosec-migrate bootstrap` |
| Reaches | Redis (writes), Kafka when audit goes there; IAM reaches the host's service port |
| Rests on | **the network admitting the gateway and named services**, and write access to Redis. The host holds no signing secret and verifies no tokens |
| CoSec checks | reachability statement is set and matches the ports (`only-gateway-can-reach` alone fails with a service port); credential verification, login and API keys stay off on the image; each control action is authorized by policies for the stated principal |
| CoSec does not check | whether the network statement holds, or whether an admitted service claims only the principal it acts for |

Install the first platform document with `cosec-migrate publish`; until then the host is not ready. Operator calls arrive
through the gateway, which verifies their token and forwards `CoSec-Identity`. Services call the service port through
`HttpControlService` (`cosec-control-http`, `cosec.control.service-url`), which writes `CoSec-Identity` per call
([Changing policies from your code](../integration/checks.md#changing-policies-from-your-code)).

### Gateway and an IAM that embeds the control plane {#control-plane-embedded}

The control plane runs as a library inside your IAM application behind the gateway, with no separate control-plane host.

| | |
|---|---|
| Runs | the gateway as above; one IAM application with `cosec-control` and `cosec-cocache` in `enforce` mode with `cosec.pipeline.caller=forwarded-identity`, calling [`ControlService`](../integration/checks.md#changing-policies-from-your-code) in process |
| Sets | `cosec.pipeline.identity.only-gateway-can-reach=true`; a Redis account with write access; for operators, gateway route `/cosec/control/**` to the IAM service with `cosec-app-id: cosec-control`; set `cosec.control.http.enabled=false` when accessed in process only |
| Reaches | Redis (writes), and Kafka when audit goes there |
| Rests on | **the gateway as the sole entry point**, the IAM service's own code, and write access to Redis: in-process code holds the write account and its asserted acting principal is believed |
| CoSec checks | reachability statement and absence of a hidden-method filter; each control action is authorized for the stated principal and recorded with `via.method: in-process` for code calls |
| CoSec does not check | whether the network statement holds; the IAM service's own routes (with `forwarded-identity`, the web adapter does not authorize requests, so those routes must be authorized at the gateway) |

Changes requiring a second approval stop at `AWAITING_APPROVAL` regardless of proposer and are approved by a person on
the operators' routes through the gateway. Every IAM instance runs control-plane maintenance passes (revision
reclamation, shadow-window closing, app and staged list reconciliation), coordinated by leases so multiple replicas are
safe and only one runs each pass at a time.

### What the control plane trusts, and what it does not {#what-the-control-plane-trusts}

Both deployments trust the unsigned `CoSec-Identity` header they receive. Anyone who can reach the host or the IAM
service can claim any principal—platform administrator included—and publish any policy for any tenant. The control plane
still authorizes every call against the policies for the claimed principal and records the asserted identity, credential
method and id, request id and peer connection address
([Control-plane change log](./observability.md#control-plane-change-log)). That does not stop a compromised workload
with network access from also approving its own changes. **The network is the boundary:** the host refuses to start
without an explicit reachability statement, and compromising the gateway or any service admitted to the service port
compromises the control plane.

In both deployments, a change to the platform document, the `(platform)` tenant document or the control app document
that would lock its publisher out of the control plane fails with `422` unless published with `"lockout": true`. An
acknowledged lock-out, or one the check cannot detect, is reversed with `cosec-migrate restore` by someone holding the
store's credentials ([Recovering from a lock-out](./storage.md#recovering-from-a-lock-out)).

See [The control plane](../policies/testing.md#the-control-plane), [Storage](./storage.md#publishing-documents) and
[Change a document later](../guide/quick-start.md#change-a-document-later).

**Next:** run the gateway image and its manifests, in [Deployment](./deployment.md).
