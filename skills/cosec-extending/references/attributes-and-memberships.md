# AttributeProvider, BlacklistSource and MembershipProvider

## AttributeProvider: external attributes

A provider declares `ext.<provider>.<name>` paths with a type (`STRING`, `BOOL`, `STRING_SET`, `IP`) and fetches their
values when a request's statements need them:

```kotlin
class RiskAttributeProvider(private val risk: RiskClient) : AttributeProvider {
    override val attributes = listOf(AttributeDeclaration("ext.risk.level", AttributeType.STRING))
    override val timeout: Duration? = Duration.ofMillis(200) // java.time; null uses attribute timeout (6% of cosec.pipeline.timeout)

    override suspend fun fetch(request: AttributeRequest, names: Set<String>): Map<String, Any> {
        val level = risk.level(request.subject.id, request.remoteIp) ?: return emptyMap() // absent, not failed
        return mapOf("ext.risk.level" to level)
    }
}

@Bean
fun riskAttributeProvider(risk: RiskClient): AttributeProvider = RiskAttributeProvider(risk)
```

```json
{ "effect": "deny", "action": "order:ship", "condition": { "eq": ["ext.risk.level", "high"] } }
```

- **Absent vs unavailable:** a value left out is **absent** (comparisons with it are false). A thrown exception, a
  timeout, or a value of the wrong type makes every attribute asked for **unavailable**: each statement reading one
  follows its `onMissing` (`indeterminate` default -> 503 unless a DENY matches; `nomatch` -> statement does not match).
- **`AttributeRequest`:** carries only settled facts (tenant, subject, resolved scope — null in stage A — action,
  resource, remote IP, request id, device id). Never carries another attribute's value.
- **Stages:** `AttributeDeclaration(..., stage = Stage.A)` fetches on every request before scope resolution; reserve it
  for what decides what to load (e.g., the blacklist). Default `Stage.B` fetches only what the request's statements
  read. An `AuthorizationChecker` check asks again in both stages for its own action/resource (stage A still without
  scope); never assume one call per request.
- **Catalog parity:** documents compile only against paths declared by a registered provider or in the platform
  document's `attributes`. Duplicate paths across providers fail startup. **Register the same providers, with the same
  types, on every data-plane instance and on the control-plane host**: an instance missing a provider cannot compile
  the candidate, reports `CANDIDATE_ERROR`, blocks shadow windows, and answers 503 if published without one.
- **Testing:** use `AttributeRequests.of(...)` (stage B) or `AttributeRequests.beforeScope(...)` (stage A) from
  `cosec-testkit` (`@ExperimentalCoSecApi`).
- **Built-in providers:** `Ip2RegionAttributeProvider` (`ext.ip2region.country`, `.province`, `.city`, `.isp`, with
  `cosec-ip2region`) and `BlacklistAttributeProvider(source)` (`ext.blacklist.principal`, `.ip`, `.device`; starter
  registers it when you declare a `BlacklistSource` bean such as `InMemoryBlacklistSource`, and logs an INFO line
  without one). Principals are `<tenant>:<principal id>` and IPs are canonical (`2001:db8::1`, `192.0.2.1` for IPv4-mapped
  IPv6). A failing `BlacklistSource` answers 503, never "not blocked".

## MembershipProvider and MembershipLoader

For principals whose roles change often, must be revoked immediately, or exceed token claim size, and for all API key
principals (which carry no memberships of their own):

```kotlin
@Bean
fun membershipProvider(directory: Directory): MembershipProvider = MembershipProvider { tenant, principal ->
    val grants = directory.grants(tenant.value, principal.value) // suspend, non-blocking
        ?: return@MembershipProvider MembershipAnswer.Unknown // not in directory: credentials refused
    MembershipAnswer.Known(
        Memberships(
            Memberships.Source.PROVIDER,
            roles = grants.rolesBySpace.mapKeys { SpaceId(it.key) }.mapValues { (_, r) -> r.map(::RoleId).toSet() },
            attachments = grants.policies.map(::PolicyId),
            active = !grants.disabled,
        )
    )
}
```

- Answer `MembershipAnswer.Unknown` for an unknown principal and `active = false` for a deactivated one: API keys and
  provider-marked tokens are refused as `token-invalid` (`IDN-3`). Never answer empty memberships for an unknown
  principal: that is a known principal with no roles whose keys keep working.
- Answer the principal's full memberships, never a key's: the pipeline applies the API key's `roles` cap itself.
- With `cosec-cocache`, declare a `MembershipLoader` bean following the same contract and the starter wires
  `CoCacheMembershipProvider` (cached in each instance's memory, never in Redis, `MEM-5`; `Unknown` is cached locally
  for 5s and cleared by `invalidate`; failed or timed-out loads are never cached; call `invalidate` when roles change).
- A thrown exception, timeout (10% of `cosec.pipeline.timeout`, 500ms default), or source other than `PROVIDER` answers
  503 (never "no memberships"). The default space key is `SpaceId.DEFAULT` (`""`). Use `InMemoryMembershipProvider` in
  tests.
