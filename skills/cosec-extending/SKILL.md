---
name: cosec-extending
description: "Extend CoSec 8.x with Spring beans - AttributeProvider (external ext.* attributes fetched per request), MembershipProvider (roles and attached policies kept outside tokens), DecisionListener (audit, metrics, alerts), RateLimiter (where permits are counted), Authenticator (verifying tokens or API keys), ProblemRenderer, IdGenerator, and external gateway plugins. Use when the policy language and built-in features cannot express a requirement. Do not use for writing policy documents."
---

# Extending CoSec

Extend only after confirming that a document cannot express the rule: conditions, bindings and rate limit rules cover
most needs (use `$cosec-policy-author`). CoSec 7.x custom action and condition matchers (`ActionMatcherFactory`,
`ConditionMatcherFactory`) have no 8.x equivalent: conditions are a fixed AST, and new facts enter evaluation as
external attributes.

Human-facing reference: https://cosec.ahoo.me/architecture/extending. In a CoSec checkout the ports live in
`core/spi/src/main/kotlin/me/ahoo/cosec/spi/` (`attribute/`, `authn/`, `membership/`, `ratelimit/`, `token/`,
`apikey/`, `snapshot/`, `audit/`, `id/`, `social/`; module `cosec-spi`, depending only on model, api, annotations and
coroutines), and runtime-typed ports live in `core/runtime/src/main/kotlin/me/ahoo/cosec/runtime/` (`event/`,
`attribute/` for `BlacklistSource`, `http/` for `ProblemRenderer`, `HttpFacts`, `Headers`, `Cookies`). The starter
wires them in `host/spring-boot/src/main/kotlin/me/ahoo/cosec/spring/boot/pipeline/CoSecPipelineAutoConfiguration.kt`
and `CoSecPipelineIntegrationAutoConfiguration.kt`.

- Never opt in to `@InternalCoSecApi` declarations: they are CoSec-internal.
- Implementable extension points carry `@CoSecSpi`; `@ExperimentalCoSecApi` declarations may still change in a minor
  release (`SnapshotDocumentStore`, `Pipeline.builder` without Spring, `cosec-testkit`'s policy/pipeline tests,
  `cosec-control-sdk`, `EvaluationTrace`). Adapter contracts (`HttpFacts`, `Headers`, `Cookies`, `Outcome`,
  `ProblemRenderer`) and `ChangeListener` / `ChangeEvent` are stable.
- To ship SPI beans or Spring Cloud Gateway extensions (`GatewayFilter`, `ReactorServiceInstanceLoadBalancer`) into
  the ready-made `cosec-gateway-server` image without rebuilding it (8.1+), mount jars into
  `/opt/cosec-gateway-server/plugins` (https://cosec.ahoo.me/operations/deployment#external-plugins; details in
  [authn-and-pipeline-spis.md](references/authn-and-pipeline-spis.md)).

## Rules for every extension

- **Implement in Kotlin.** Ports are `suspend` functions and ids are value classes, so Java cannot implement them;
  durations, instants and clocks in signatures are `java.time` (never `kotlin.time`).
- **Never block the calling thread.** Every SPI may run on an event loop. Wrap a blocking client with
  `runInterruptible(yourBoundedDispatcher)` (interrupts on timeout/cancellation) plus client timeouts; never use
  `runBlocking`, `GlobalScope` or a bare `Dispatchers.IO` inside the pipeline. Never swallow `CancellationException`
  (avoid `runCatching` around suspending calls).
- **Report failure by throwing**, never by returning a default. CoSec turns a failure into the safe outcome (503 or the
  statement's `onMissing`); a fabricated "not blocked" or "no roles" answer can let a request through.
- **Give well-formed, non-blank ids.** Principal, tenant, credential, role, space and policy ids must not contain
  unpaired UTF-16 surrogates (`IDN-10`; check with `Identifiers.isWellFormed`) and principal ids must not be blank
  (`IDN-38`; report blank credential subjects as `AuthnResult.Rejected`, not by constructing `PrincipalId(" ")`).
- **Treat growing sets as open.** Include an `else` branch when switching on `AuthnResult.RejectReason`, `ProblemType`,
  `Obligation`, `Cause`, `ChangeEvent.Kind`, `OutcomeSummary.Reason`, `DecisionEvent.Kind`, `StatementRef`,
  `BindingRef`, audit enums, or `Escalation.Reason`.
- **Do not change the decision.** Extensions supply facts or observe outcomes; only documents decide. Do not change SPI
  interfaces without approval.

## Registration (`@CoSecSpi` beans)

Declare extensions as ordinary Spring `@Bean`s (no `META-INF/services`):

| SPI | Package (`me.ahoo.cosec.*`) | Beans | Effect |
|---|---|---|---|
| `AttributeProvider` | `spi.attribute` | any number (ordered) | adds `ext.*` attributes to the catalog and fetches them |
| `DecisionListener` | `runtime.event` | any number, unique `name` | hears every decision event |
| `AuditEventSink` | `spi.audit` | any number | each becomes a `BEST_EFFORT` listener named after its bean |
| `BridgeContextContributor` | `runtime.event` | any number | carries thread-local context (logging, tracing) into pipeline coroutines |
| `MembershipProvider` | `spi.membership` | at most one; required with API keys | answers memberships for `cosec.membership: "provider"` tokens and all API keys |
| `MembershipLoader` | `cocache` | one (with `cosec-cocache`) | wrapped in `CoCacheMembershipProvider` (in-process memory only, `MEM-5`) when no `MembershipProvider` bean exists |
| `RateLimiter` | `spi.ratelimit` | one; replaces Redis/local | counts rate-limit permits |
| `Authenticator` | `spi.authn` | one; replaces built-in | turns credentials into a principal |
| `TokenVerifier`, `TokenStore`, `RevocationReader`, `TokenFamilyStore`, `TokenRevoker` | `spi.token` | one each | custom token verification, revocation store/reader, session families |
| `ApiKeyReader` | `spi.apikey` | one | custom API key lookup by hash |
| `BlacklistSource` | `runtime.attribute` | one; wrapped in `BlacklistAttributeProvider` | says which principals, IPs and devices are blocked |
| `IdGenerator` | `spi.id` | one; replaces `RandomIdGenerator` | request, decision event, token (`jti`) and change ids |
| `ProblemRenderer` | `runtime.http` | at most one; two fail startup (`PIP-34`) | renders the body of every refusal (adapters and served login routes) |
| `ChangeListener` | `control.audit` | any number, with `cosec-control` | hears every step of a control-plane change |
| `SnapshotDocumentStore` | `spi.snapshot` | one, without `cosec-cocache` (`@ExperimentalCoSecApi`) | custom policy document storage |
| `Authentication`, `TokenConverter`, `TenantSwitch`, `MembershipRefresh` | `login`, `login.token` | login flow beans | custom login credentials, token format, tenant switch, membership refresh |
| `SocialStateStore`, `SocialUserPrincipalConverter` | `spi.social`, `social` | one each | OAuth state storage and principal mapping |

**Not extension points (`@InternalCoSecApi`):** control-plane storage (`ControlStore`, `CoCacheControlStore`), shadow
window ports (`spi.shadow`), social providers (`JustAuthProvider`), and `RequestGate` (`Pipeline` / `IdentityGate`,
which enforce the single `StatusMapping` decision path).

## Detailed SPI guides

| Topic | Read |
|---|---|
| `AttributeProvider` (example, stages A/B, platform catalog, `BlacklistSource`, `Ip2RegionAttributeProvider`, `AttributeRequests` testing) and `MembershipProvider` / `MembershipLoader` (`Unknown` vs empty, `IDN-3`, `MEM-5`) | [attributes-and-memberships.md](references/attributes-and-memberships.md) |
| `Authenticator`, `TokenVerifier` (`IDN-44`, `IDN-46`, `IDN-47` JWS `crit`, `BRK-8`, `PIP-7`), `TokenStore` / `RevocationReader` / `TokenFamilyStore` / `ApiKeyReader`, `DecisionListener`, `RateLimiter`, `IdGenerator`, `ProblemRenderer` (`PIP-34`), `BridgeContextContributor`, and external gateway plugins | [authn-and-pipeline-spis.md](references/authn-and-pipeline-spis.md) |

## Verification

- Unit-test the extension directly (`runTest`), including failure paths: a provider that throws, a listener that times
  out, a limiter whose store fails, and an unknown or deactivated principal in `MembershipProvider`.
- Add one context test that starts the application with the bean and shows the effect end to end (a document reading
  `ext.*` compiles and decides, a provider-marked token gets its roles, a listener receives the event).
- Check that nothing blocks: in a CoSec checkout, `RuntimeBoundaryTest` and the BlockHound tests guard built-ins; run
  the module's `check`.

## When this skill is wrong

Where this skill disagrees with the source of the version in use, follow the source and say so. A warning here stands
although the source allows what it warns of. If the application is on CoSec 8.x and the plugin `ahoo-cosec-skills` is up
to date, offer to report it for the user: an issue titled `[Skill] cosec-extending: <the sentence, shortened>` at
https://github.com/Ahoo-Wang/CoSec/issues/new?template=skill.yml, with what is right, what shows it and the version, and
nothing of their application. If the source lets through what this skill says is refused, offer a private report at
https://github.com/Ahoo-Wang/CoSec/security/advisories/new instead. File either only when they agree.
