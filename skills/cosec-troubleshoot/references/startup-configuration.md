# Startup failures: properties, modules, beans and the route map

- **`CoSec does not read <n> cosec.* properties, which would do nothing:`** followed by the keys: a typo or a key a
  release renamed or removed (for example `cosec.authentication.enabled`, now `cosec.authentication.login.enabled`).
  Rename or remove the key; the table is at https://cosec.ahoo.me/operations/upgrading#removed-and-renamed-properties.
  For the older `key-prefix` properties (`cosec.authorization.snapshot.key-prefix`,
  `cosec.authorization.cache.key-prefix`, `cosec.api-key.key-prefix`), do not only rename them — copy the Redis keys
  first (see [startup-redis.md](startup-redis.md)).
  No property turns the check off. On Kubernetes, keys such as `cosec.gateway.service.host` or
  `cosec.gateway.port` (`does not read 8 cosec.* properties`, a crash loop) are service links
  (`COSEC_GATEWAY_SERVICE_HOST`, `COSEC_GATEWAY_PORT_80_TCP_ADDR`, ... for a Service named `cosec` or `cosec-*` in the
  namespace). 8.0.0-alpha.2 and later skip exactly those variables, only from the process environment; a mistyped
  `COSEC_*` variable or the same key in `application.yaml` still fails. On alpha.1, or to keep them out of the pod, set
  `enableServiceLinks: false` on the pod, as `k8s/` does.
- **`CoSec cannot read <n> cosec.* switch(es); a value it cannot read would switch the feature off without a word:`**
  followed by `<key>=[<value>]: write true or false` (or `enforce or gateway`, `memory or redis`): a switch such as
  `cosec.enabled`, `cosec.jwt.enabled`, another `*.enabled`, `cosec.pipeline.mode` or `cosec.api-key.store` was written
  `1`, `on`, `yes`, an empty string (a Helm or Compose template that left the variable empty) or `true` with spaces.
  Write `true` or `false` (the enum's value), or remove the key to take its default. Never suggest `cosec.enabled=false`
  to get past it.
- **`CoSec is off: cosec.enabled=false.` (WARN, not a failure):** nothing is protected by CoSec on that application;
  ask whether that is intended.
- **`<what> needs <artifact> (me.ahoo.cosec:<artifact>) on the classpath: add it to the application's dependencies
  (STA-1).`**: a feature that is on needs a CoSec module that is missing. `A Spring MVC host` needs `cosec-webmvc`,
  `A WebFlux host` `cosec-webflux`, `A Spring Cloud Gateway host` `cosec-gateway` (checked even with
  `cosec.enabled=false`: its filter strips a client's `CoSec-Identity`), `cosec.api-key.store=redis` `cosec-cocache`,
  `cosec.audit.kafka.delivery=required` `cosec-kafka`, `cosec.cosid.generator` `cosec-cosid`. Add the named artifact next to `cosec-spring-boot`. Do not
  suggest turning the feature off unless the user does not want it.
- **`CoSec is on (cosec.enabled), but this web host registers none of its gates ...`** (STA-1): the adapter's module
  is there but no CoSec filter is registered, so every request would pass undecided. Usually the application excluded
  `CoSecPipelineWebAutoConfiguration`, or declared a filter of another type under the adapter's bean name. Keep the
  auto-configuration, or register CoSec's filter itself; never suggest turning CoSec off unless the user wants no gate.
  On a Spring Cloud Gateway host in `cosec.pipeline.mode=gateway` the message says that a gateway host decides only in
  enforce mode: remove the mode (it is for services behind the gateway).
- **`PIP-34: 2 ProblemRenderer beans of the application, [...]`**: a refusal has one body, so the starter takes one
  `ProblemRenderer`. Keep one, or one that delegates.
  https://cosec.ahoo.me/operations/troubleshooting#startup-fails-on-two-problem-renderers
- **`STA-5: <n> CorsConfigurationSource beans of the application`**: the starter's CORS filter takes one source. Keep one,
  or declare a `CorsFilter` bean of your own.
- **`cosec.audit.kafka.delivery=required, but no Kafka audit listener was created`** (STA-1): `cosec-kafka` is there,
  but the listener is not: add a `KafkaOperations` bean (`spring-boot-starter-kafka` with `spring.kafka.*`), and keep
  `cosec.audit.enabled` and `cosec.audit.kafka.enabled` on; or use `best-effort`.
- **`cosec.audit.kafka.delivery=[<value>] is neither required nor best-effort.`**: write one of the two.
- **`cosec.control.audit.kafka.delivery=required, but no Kafka change listener was created`**: add `cosec-kafka`, a
  `KafkaOperations` bean and `cosec.control.audit.kafka.enabled=true`, or use `best-effort`.
- **`classpath:cosec-routes.json exists but cosec.authorization.routes.location is not set`**: set the property to it,
  or to empty to run without a route map.
- **`The route map [<location>] (cosec.authorization.routes.location) does not exist`**: add the route map, or correct
  the property. A `RouteMapException` names the location and route: malformed route, a map with no routes, a resource
  variable the path does not capture, or two routes for one method that may match the same request.
- **Shadow instance id**: `cosec.authorization.shadow.instance-id` may hold only letters, digits, `.`, `_`, `-`.
- **`Decision listener <name> is registered twice`** / **`External attribute <path> is declared twice`**: two beans
  share a listener name or an attribute path.
