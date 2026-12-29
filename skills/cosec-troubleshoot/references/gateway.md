# On a gateway, and behind it

## A permitted request answers 500 from the gateway

The body is Spring Boot's default error object (`timestamp`, `path`, `status`, `error`, `requestId`), with no `type`, so it is
not a CoSec problem. The gateway log has `500 Server Error for HTTP GET "<path>"` at `ERROR` from
`AbstractErrorWebExceptionHandler`, followed by `java.net.UnknownHostException: Failed to resolve '<host>'`: the host of
the route's `uri` does not resolve (a Kubernetes Service missing from the gateway's namespace; the demo route
`cosec-auth` of `k8s/` points at one it does not create). CoSec permitted the request, so nothing in the documents caused
it: fix the route's `uri`, or create the Service or the DNS name. With `Not sent: since CoSec permitted this request` in
the log instead, a `Retry` repeated a request that a `forward:` had handed to another route: put the `Retry` on that route.
https://cosec.ahoo.me/operations/troubleshooting#a-permitted-request-answers-500-with-the-gateways-own-error-body

## Service behind a gateway (`cosec.pipeline.mode=gateway`)

The service reads the caller from `CoSec-Identity`, which only the CoSec gateway sets (it strips the client's own). No
header: anonymous. Otherwise never anonymous. A bare 400/401 says no more by design; the reason is the service's log
line `the forwarded identity is refused (<status> <problem>), <reason>` (logger `...identity.IdentityGate`, WARN at
most once a minute per problem type, DEBUG every time). Gateway mode records no decision events or audit; every refusal
is counted in `cosec.identity.refused{problem}` (with cosec-micrometer), where any non-zero rate is a misconfigured hop
or a request that bypassed the gateway:

- 400 `invalid-request`: not base64url JSON of format v1, a missing member or a malformed `crit`, an id with an unpaired
  surrogate (IDN-10), a blank `sub`, `tenant` or `rid` (IDN-38), over
  `cosec.pipeline.identity.max-size` (8KB), sent more than once, or a scope that does not resolve here.
- 431, or a 400 without CoSec's problem body: the web server refused the headers before CoSec read them
  (`server.max-http-request-header-size`; Reactor Netty and Jetty answer 431, Tomcat 400). On a host that reads the
  identity it is derived, 16 KB at the defaults, unless set, however the mode is set. The startup line names the limit
  in effect: `derived from`, the headers really are over it; `below ... as the operator set it`, raise it or unset it;
  `not derived`, something other than CoSec set or created `ServerProperties` first: set the property explicitly
  (IDN-43). In 8.0.0-beta.9 a host whose own environment post-processor set the mode late kept 8 KB while the line
  said `derived`. A check that reads `server.max-http-request-header-size` from the `Environment` finds null when the
  limit is derived, and one that falls back to Spring Boot's default reports 8192 while the server applies 16 KB: read
  the bound `ServerProperties.maxHttpRequestHeaderSize`, or the startup line.
- 503 `unavailable`: a member the header's `crit` names that the service does not know (IDN-41): a later CoSec
  version wrote it and this service is older; counted as `cosec.identity.refused{problem=unavailable}`, never a store
  outage. Upgrade the service.
- 401 `token-invalid`: unsupported version, no `auth.exp`, or issued in the future (beyond
  `cosec.authentication.revocation.skew`).
- 401 `token-expired`: the credential expired, or the identity is older than `cosec.pipeline.identity.max-age` (60s)
  plus the skew. Check clocks. In a test without a gateway: a header (`IdentityHeader`) made once and reused; make one
  per request.
- On the gateway, a 500 with `Request [<id>]: the identity cannot be forwarded.`: the credential never expires (an API
  key without `expires-at`), or the identity is too large or a `cosec.gateway.identity.claims` value is not a string
  (at most 1024 characters), number or boolean.
- Every request anonymous behind the gateway: the gateway forwards the identity only to a registered-service route
  (`lb://`, `lb:http://`, `lb:https://`, `lb:ws://`, `lb:wss://`) or one whose metadata says `cosec-identity: true`; an
  `http(s)://` route without it, or with `cosec-identity: false`, gets none. Mark the route `cosec-identity: true` if it
  leads to your own service.
- A backend that verifies tokens itself gets no credentials (`Authorization`, the API key header, the `authorization`
  query parameter, the `authorization` cookie) unless `cosec.gateway.identity.forward-authorization=true`, and then
  only on a route that would receive the identity. JWT is off by default on a gateway-mode service; one that issues
  tokens sets `cosec.jwt.enabled=true`.
- On the gateway, a 500 on every request of one route: its metadata `cosec-app-id` is not a valid app id, or not a
  string (a number, list or map: quote it, one app).
