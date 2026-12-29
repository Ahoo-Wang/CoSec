# Hosting and Calling the Control Plane

Two deployments, and these two only (https://cosec.ahoo.me/operations/topologies#the-control-plane):

1. The `cosec-control` image beside the gateway
   (https://cosec.ahoo.me/operations/deployment#the-control-plane-host), with `k8s/control/` for Kubernetes; or
2. `cosec-control` embedded in the IAM service.

## Caller trust and network boundary

Both take their caller from the `CoSec-Identity` header (`cosec.pipeline.mode=enforce`,
`cosec.pipeline.caller=forwarded-identity`; the image sets both), which carries no signature: the host does not start
until `cosec.pipeline.identity.only-gateway-can-reach=true` (only the gateway reaches it) or
`only-trusted-callers-can-reach=true` (services call it directly, as the image's service port 8082 allows) states that
the network makes it so. The network is the boundary: a workload that reaches the host is whoever it claims, a platform
administrator included. A service that was in `gateway` mode and now needs the control plane moves to `enforce` with
`caller=forwarded-identity`.

## Calling the control plane from code

- **In-process:** inject `ControlService` with `ControlCaller.of(securityContext)` or `ControlCaller.service(...)`, or
  wrap it in the typed `ControlClient(service)`:
  - `proposeAndPublishWithoutShadow` for a service writing what it already decided (needs `cosec:skip-shadow`);
  - `check` to validate a change before storing something of its own (returns the proposal's answer, stores nothing,
    `CTL-78`).
  - Set `cosec.control.http.enabled=false` to serve no routes. Every instance with the control plane runs its maintenance
    passes under their leases; no property turns them off.
- **Over HTTP (`cosec-control-http`):** set `cosec.control.service-url=http://<host>:8082/cosec/control/v1` and the
  starter wires `HttpControlService` as `ControlService`, writing `CoSec-Identity` for each call. A client of your own
  for it follows no redirect (`followRedirects(HttpClient.Redirect.NEVER)`, the JDK's default), or construction fails;
  an answer over 20 MB fails the call.
- **One `ControlService` per application:** naming a `service-url` on an instance that runs the control plane fails
  startup (`STA-11`).
- **No trust root over `ControlService` (`CTL-81`):** in process or over the service port, no one is the trust root,
  whoever the caller states, a platform administrator included. Every change is analyzed, and what analysis cannot prove
  waits for a person to approve on the operators' routes. It reaches tenant and app documents and their change flow,
  never the platform document.
- **Role class (`cosec:manage-roles`):** a service projecting roles into tenants holds `cosec:manage-roles` with
  `cosec:write`, `cosec:skip-shadow` and `cosec:publish` on `doc/tenant/**`, and `cosec:grant` on `scope/**`; its
  `putRole`/`removeRole` of a business app's roles publish with no person (a `ROLE_CLASS` record), a role of the control
  plane's own app or with no app waits, and a catalog (`putCatalog`) always waits
  (https://cosec.ahoo.me/policies/testing#the-role-class).

## Operators' HTTP API and bootstrapping

With `cosec-control` (and `cosec-cocache`), the host serves the control API under `{cosec.control.http.base-path}/v1`
(default `/cosec/control/v1`): documents, changes, shadow windows, approval, break-glass, `simulate`, `explain`,
`analyze`. Each call first passes the host pipeline (so the host's documents must permit the authenticated caller on
that path), then is authorized again in app `cosec.control.app-id` (`cosec-control`) against the built-in
`cosec:platform-admin`, `cosec:tenant-admin` and `cosec:tenant-viewer` policies.

- Bind the first administrator with `cosec-migrate bootstrap --to-redis ... --platform-admin <principal>` (a
  `(platform)`-tenant principal), or with a principal binding of the platform document to `cosec:platform-admin` in app
  `cosec-control`.
- On WebFlux, raise `spring.codec.max-in-memory-size` for large documents; on WebMvc the limit is 10MB (the document
  cap plus 2MB). Workflow: https://cosec.ahoo.me/policies/testing.
- Issue the control plane's token for tenant `(platform)` (administrator) or the tenant's own, and for app
  `cosec.control.app-id`:
  `TokenSubject(id = "alice", kind = Kind.PERSON, app = "cosec-control", tenant = "(platform)")`.
- A change is `POST /changes` (document, base revision, operations), then `:skip-shadow` with a `reason` (the trust
  root, and a tenant's administrator on its own document) or `:shadow`, then `:publish`. A console that edits roles
  sends one `putRole` per save. A service that mirrors an identity system's roles calls
  `ControlClient.proposeAndPublishWithoutShadow` per event as `ControlCaller.service("<its principal>")`, holding the
  role class: `putRole` and `removeRole` publish alone, `putCatalog` answers `AWAITING_APPROVAL` for a person; it never
  writes Redis (https://cosec.ahoo.me/scenarios/roles, https://cosec.ahoo.me/scenarios/external-source).
