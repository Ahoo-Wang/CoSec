# Startup failures: a gateway, a service behind it, and a control-plane host

- **`cosec.pipeline.mode=gateway on a Spring Cloud Gateway host`**: a gateway always runs `enforce`; set `gateway` on
  the services behind it. A binding failure on `cosec.pipeline.mode` means a value other than `enforce` or `gateway`.
- **`This is a Spring Cloud Gateway host: CoSec decides the requests of gateway routes only. ... would be answered with
  no CoSec decision: <beans> ... (STA-13)` (startup fails):** the application's own controllers, functional routes or
  handler mappings (a WebSocket endpoint's) are outside CoSec; move them behind the gateway, or list the ones something else protects, by bean name, in
  `cosec.gateway.unprotected-handlers` (never a pattern). Never list a handler just to start.
- **`Actuator endpoints [<ids>] are exposed over HTTP on the gateway's application port, where CoSec does not
  authorize them`** (STA-2): a gateway host serves actuator on its application port (`management.server.port` unset or
  equal to `server.port`) with an endpoint other than `health` exposed. Serve actuator on its own port behind a network
  policy (`management.server.port`), expose only `health`, or list the endpoints something else protects in
  `cosec.gateway.unprotected-endpoints`. **`cosec.gateway.unprotected-endpoints lists [gateway], which it never
  accepts`**: the `gateway` endpoint changes routes; serve it on a management port, or not at all.
  https://cosec.ahoo.me/operations/troubleshooting#startup-fails-on-an-exposed-actuator-endpoint
- **A message that names `server.request.header.forwarded.strategy` (or the deprecated `server.forward-headers-strategy`), `RemoteIpValve` or `max-trusted-index`**: the host cannot say
  which party writes the client address. `framework`, or a `ForwardedHeaderFilter` bean that rewrites the request: use
  `web-server` and configure the proxies on the server, or `none` and set `cosec.authorization.remote-ip.max-trusted-index`;
  Tomcat with `web-server`: remove `max-trusted-index`; Reactor Netty or Jetty with `web-server` and index `0`: set the number of
  proxies, or `none`.
  https://cosec.ahoo.me/operations/troubleshooting#startup-fails-on-the-client-address
- **`cosec.pipeline.mode=gateway: this service believes any CoSec-Identity header it receives ... State it once it is
  true: cosec.pipeline.identity.only-gateway-can-reach=true`** (`STA-7`): a service in gateway mode starts only when the
  operator states that nothing but the gateway can reach it. `It is [<value>]` names a value that is not `true`. Make the
  network true (NetworkPolicy, mTLS, private network) and write the line; never suggest writing it just to start.
- **The same message beginning `cosec.pipeline.caller=forwarded-identity:` (or `the web gate of this host is an
  IdentityGate bean of the application`)** (`STA-9`): a host that decides with policies and takes its caller from the
  identity, the `cosec-control` image or an IAM service that embeds the control plane, believes the header the same way.
  The key to write depends on who reaches it: `only-gateway-can-reach=true` when only the gateway does,
  `only-trusted-callers-can-reach=true` when services call it directly (the image has a service port by default, so the
  second; the gateway's key is refused beside a service port). The network first (a NetworkPolicy per port, as in
  `k8s/control/`), then the line. On Kubernetes the overlay writes the line, never `k8s/control/` itself.
- **`cosec.pipeline.identity.max-size is <n> bytes, below the 6144 bytes HttpControlService relays this host's callers
  within`** (IDN-43): a host that reads the identity and calls a control-plane host would relay headers its own gate
  refuses. Raise `cosec.pipeline.identity.max-size` to at least 6 KB, or unset it (8 KB by default).
  https://cosec.ahoo.me/operations/troubleshooting#startup-fails-on-the-identity-header-limit
- **`cosec.pipeline.mode=gateway: spring.mvc.hiddenmethod.filter.enabled=true` (or the WebFlux property, or `a
  HiddenHttpMethodFilter bean, [name]`)** (`STA-6`): the gateway decided the request line's method and the service
  would run the one `_method` names. Remove the property or the bean.
- **`cosec.control.enabled=true, but cosec.pipeline.mode=gateway`** (STA-1): a service behind a gateway wires no
  control plane. Run the control plane on an `enforce` host, or remove the key.
- **`cosec-control-server runs the control plane; cosec.control.enabled=false ...`, or `cosec-control-server verifies no
  credential and issues no token ... cosec.jwt.enabled=true`** (also `cosec.api-key.enabled`,
  `cosec.authentication.login.enabled`; `STA-10`): the `cosec-control` image refuses them. Remove the key; a control plane
  that verifies tokens or signs people in is an application of your own.
- **The Job `cosec-control-boundary-check` fails** (`k8s/control/boundary-check.yaml`): `FAIL reached the control host at
  <address>:<port>` means a pod no policy admits reached it, so the network plugin does not enforce the policies and the
  overlay's boundary statement is false; anyone in the cluster can state any principal. Take the statement out of the
  overlay (the host stops) until the policies are enforced; never delete the Job to make it pass. `FAIL could not tell`
  means the host never listened within ten minutes, or the plugin refuses instead of dropping: check by hand. Delete the
  Job before every apply (its pod template cannot change, and a finished one does not run again), or the verdict is the
  last apply's.
- **`The control plane checks its approvers' revocations, but no revocation reader is available`**: enable CoSec's
  tokens with `cosec-cocache`, or declare a `RevocationReader` bean (`RevocationReader.NONE` only when no approver's
  credential is ever revoked). **`A token revocation is kept for ...: the longer of cosec.jwt.token-validity.access
  (...) and cosec.jwt.token-validity.refresh (...), plus cosec.authentication.revocation.skew (...), shorter than
  cosec.control.approval.expire-after`**: raise a token validity or lower the approvals' expiry.

## Startup fails on two control services

- `This instance runs the control plane, and cosec.control.service-url names a control-plane host as well` (`STA-11`):
  one `ControlService` per application. Remove `cosec.control.service-url` to embed, or set `cosec.control.enabled=false`
  to call the host. `cosec.control.service-url needs cosec-control-http`: add `me.ahoo.cosec:cosec-control-http`.
- `The control API's client follows redirects` (`CTL-77`): `HttpControlService` was given an `HttpClient` that follows
  redirects, which would resend `CoSec-Identity` where one points; build it with `followRedirects(NEVER)`. `The control
  plane's answer is over 20971520 bytes`: something other than a control-plane host answered at the service URL.
  https://cosec.ahoo.me/operations/troubleshooting#startup-fails-on-two-control-services
