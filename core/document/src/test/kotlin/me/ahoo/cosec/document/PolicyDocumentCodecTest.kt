/*
 * Copyright [2021-present] [ahoo wang <ahoowang@qq.com> (https://github.com/Ahoo-Wang)].
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *      http://www.apache.org/licenses/LICENSE-2.0
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

@file:OptIn(InternalCoSecApi::class, ExperimentalCoSecApi::class)

package me.ahoo.cosec.document

import me.ahoo.cosec.annotations.ExperimentalCoSecApi
import me.ahoo.cosec.annotations.InternalCoSecApi
import me.ahoo.cosec.document.json.CoSecJson
import me.ahoo.cosec.model.AppId
import me.ahoo.cosec.model.Match
import me.ahoo.cosec.model.SpaceId
import me.ahoo.cosec.model.SubjectRef
import me.ahoo.cosec.model.TenantId
import me.ahoo.cosec.model.decision.DocumentKind
import me.ahoo.cosec.model.scope.Scope
import me.ahoo.cosec.spi.snapshot.SnapshotFormatException
import me.ahoo.test.asserts.assert
import me.ahoo.test.asserts.assertThrownBy
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.CsvSource

/** Documents are written inline, one JSON line each. */
@Suppress("MaxLineLength")
class PolicyDocumentCodecTest {
    private val header = """"schema":2,"revision":3,"publishedAt":"2026-10-26T00:00:00Z""""

    private fun decode(body: String, kind: DocumentKind = DocumentKind.PLATFORM, owner: String = "") =
        PolicyDocumentCodec.decode(kind, owner, "{$header$body}".encodeToByteArray())

    private fun error(body: String, kind: DocumentKind = DocumentKind.PLATFORM, owner: String = ""): String =
        try {
            decode(body, kind, owner)
            throw AssertionError("decoded {$header$body}")
        } catch (error: SnapshotFormatException) {
            error.message!!
        }

    private val full = """
        {"schema":2,"revision":3,"publishedAt":"2026-10-26T00:00:00Z",
         "catalog":{"groups":[{"name":"order","description":"Orders","spaced":true,
                               "permissions":[{"id":"read","name":"Read","description":"Read orders"},{"id":"ship"}]}]},
         "policies":[{"id":"perm:order/read","condition":{"eq":["subject.authenticated",true]},
                      "statements":[{"name":"read","effect":"allow","action":["order:read","http:GET"],
                                     "resource":["order/{id}",{"pattern":"http:path:/Orders/{id}","caseSensitive":false,"decodeAndParseSegments":true}],
                                     "condition":{"and":[{"eq":["resource.var.id",{"attr":"subject.id"}]},
                                                         {"eq":["scope.space","Team"],"ignoreCase":true},
                                                         {"in":["scope.app",["order","billing"]]},
                                                         {"in":["admin","scope.roles"]},
                                                         {"prefix":["http.origin.host.labels","com.example"]},
                                                         {"not":{"cidr":["environment.ip",["10.0.0.0/8"]]}},
                                                         {"or":[{"exists":"http.header.x-trace"},
                                                                {"time":{"notBefore":"2026-01-01T00:00:00Z","notAfter":"2027-01-01T00:00:00Z","zone":"Asia/Shanghai","daysOfWeek":["MON"],"from":"09:00","to":"18:00"}}]}]}},
                                    {"effect":"deny","action":"*"}]}],
         "bindings":[{"id":"r","subject":{"role":"editor"},"app":"order","space":"*","policy":"perm:order/read"},
                     {"id":"t","subject":{"role":"viewer","tenant":"acme"},"app":"*","space":"team","policy":"shared","expiresAt":"2026-12-31T00:00:00Z"}]}
    """.trimIndent()

    @Test
    fun `a document reads and writes back the same`() {
        val document = PolicyDocumentCodec.decode(DocumentKind.APP, "order", full.encodeToByteArray())
        document.revision.assert().isEqualTo(3)
        document.catalog!!.groups.single().permissions.map { it.id }.assert().containsExactly("read", "ship")
        val statements = document.policies.single().statements
        statements.map { it.name }.assert().containsExactly("read", "")
        statements[1].actions.assert().containsExactly("*")
        statements[0].resources[1].caseSensitive.assert().isFalse()
        document.bindings[0].scope.space.assert().isEqualTo(Match.Any)
        document.bindings[0].subject.assert().isEqualTo(SubjectRef.Role(null, me.ahoo.cosec.model.RoleId("editor")))
        document.bindings[1].expiresAt.assert().isEqualTo(1_798_675_200_000L)
        val written = PolicyDocumentCodec.encode(document)
        val again = PolicyDocumentCodec.decode(DocumentKind.APP, "order", written)
        PolicyDocumentCodec.encode(again).assert().isEqualTo(written)
        CoSecJson.mapper.readTree(written).get("bindings").get(0).get("space").asString().assert().isEqualTo("*")
        // The written document compiles as the read one does.
        PolicyDocumentCompiler().compile(again).owner.assert().isEqualTo("order")
    }

    /** RFC 0007 §7.6: the platform's default boundary, a tenant's own, and the boundary flag of a policy. */
    @Test
    fun `boundaries read and write back the same`() {
        val platform =
            decode(""","boundaries":{"default":"b"},"policies":[{"id":"b","boundary":true,"statements":[]}]""")
        platform.boundary!!.value.assert().isEqualTo("b")
        platform.policies.single().boundary.assert().isTrue()
        val written = PolicyDocumentCodec.encode(platform)
        PolicyDocumentCodec.encode(
            PolicyDocumentCodec.decode(DocumentKind.PLATFORM, "", written)
        ).assert().isEqualTo(written)
        decode(""","boundaries":{}""").boundary.assert().isNull()
        val tenant = decode(""","boundary":"b"""", DocumentKind.TENANT, "acme")
        tenant.boundary!!.value.assert().isEqualTo("b")
        CoSecJson.mapper.readTree(
            PolicyDocumentCodec.encode(tenant)
        ).get("boundary").asString().assert().isEqualTo("b")
        error(""","boundary":"b"""").assert().contains("unknown field boundary")
        error(""","boundaries":{"default":""}""").assert().contains("$.boundaries.default: must not be empty")
        error(""","boundaries":{"default":"b","other":1}""").assert().contains("$.boundaries: unknown field other")
        error(""","boundary":"b"""", DocumentKind.APP, "order").assert().contains("unknown field boundary")
        error(
            ""","boundaries":{"default":"b"}""",
            DocumentKind.TENANT,
            "acme"
        ).assert().contains("unknown field boundaries")
        error(
            ""","policies":[{"id":"p","boundary":"yes","statements":[]}]"""
        ).assert().contains("$.policies[0].boundary: expected a boolean")
    }

    /** RFC 0007 §5.3: the control plane's provenance reads and writes back the same, and decides nothing. */
    @Test
    fun `a provenance reads and writes back the same`() {
        val digest = "SHA-256:9f2c0b1e6a6d1f2c3b4a5d6e7f8091a2b3c4d5e6f708192a3b4c5d6e7f809102"
        val document = decode(
            ""","provenance":{"parent":{"revision":2,"digest":"$digest"},"change":"0QH8K3","kind":"ROLLBACK",""" +
                """"publishedBy":{"tenant":"acme","principal":"alice"},"approvedBy":[{"tenant":"(platform)","principal":"ops-1"}],""" +
                """"shadow":{"window":"0QH8M1","skipped":false}}"""
        )
        document.provenance.assert().isEqualTo(
            Provenance(
                parent = ParentRevision(2, digest),
                change = "0QH8K3",
                kind = ProvenanceKind.ROLLBACK,
                publishedBy = Actor(TenantId("acme"), me.ahoo.cosec.model.PrincipalId("alice")),
                approvedBy = listOf(Actor(TenantId("(platform)"), me.ahoo.cosec.model.PrincipalId("ops-1"))),
                shadow = ShadowWindow("0QH8M1", skipped = false),
            )
        )
        val written = PolicyDocumentCodec.encode(document)
        PolicyDocumentCodec.encode(
            PolicyDocumentCodec.decode(DocumentKind.PLATFORM, "", written)
        ).assert().isEqualTo(written)
        val first =
            decode(
                ""","provenance":{"change":"c","kind":"BOOTSTRAP","publishedBy":{"tenant":"(platform)","principal":"p"}}"""
            )
        first.provenance!!.parent.assert().isNull()
        first.provenance.approvedBy.assert().isEmpty()
        CoSecJson.mapper.readTree(
            PolicyDocumentCodec.encode(first)
        ).get("provenance").has("approvedBy").assert().isFalse()
        // The compiled snapshot does not depend on it.
        PolicyDocumentCompiler().compile(document).owner.assert().isEqualTo("")
    }

    @ParameterizedTest
    @CsvSource(
        delimiter = '|',
        value = [
            """{"kind":"PUBLISH","publishedBy":{"tenant":"t","principal":"p"}}|$.provenance: [change] is required""",
            """{"change":"","kind":"PUBLISH","publishedBy":{"tenant":"t","principal":"p"}}|$.provenance.change: must not be empty""",
            """{"change":"c","kind":"publish","publishedBy":{"tenant":"t","principal":"p"}}|$.provenance.kind: a kind is one of""",
            """{"change":"c","kind":"PUBLISH"}|$.provenance: [publishedBy] is required""",
            """{"change":"c","kind":"PUBLISH","publishedBy":{"tenant":"t"}}|$.provenance.publishedBy: [principal] is required""",
            """{"change":"c","kind":"PUBLISH","publishedBy":{"tenant":"t","principal":""}}|$.provenance.publishedBy.principal: must not be empty""",
            """{"change":"c","kind":"PUBLISH","publishedBy":{"tenant":"t","principal":" "}}|$.provenance.publishedBy.principal: must not be blank (IDN-38)""",
            """{"change":"c","kind":"PUBLISH","publishedBy":{"tenant":"t","principal":"p"},"by":1}|$.provenance: unknown field by""",
            """{"parent":{"revision":0,"digest":"SHA-256:9f2c0b1e6a6d1f2c3b4a5d6e7f8091a2b3c4d5e6f708192a3b4c5d6e7f809102"},"change":"c","kind":"PUBLISH","publishedBy":{"tenant":"t","principal":"p"}}|$.provenance.parent.revision: must be positive""",
            """{"parent":{"revision":1,"digest":"9F2C"},"change":"c","kind":"PUBLISH","publishedBy":{"tenant":"t","principal":"p"}}|$.provenance.parent.digest: is `SHA-256:` and 64 lowercase hex digits""",
            """{"parent":{"revision":1,"digest":"9f2c0b1e6a6d1f2c3b4a5d6e7f8091a2b3c4d5e6"},"change":"c","kind":"PUBLISH","publishedBy":{"tenant":"t","principal":"p"}}|$.provenance.parent.digest: is `SHA-256:` and 64 lowercase hex digits""",
            """{"change":"c","kind":"PUBLISH","publishedBy":{"tenant":"t","principal":"p"},"shadow":{"window":"w"}}|$.provenance.shadow: [skipped] is required""",
        ],
    )
    fun `a provenance that is not exactly the format is an error at its path`(provenance: String, message: String) {
        error(""","provenance":$provenance""").assert().contains(message)
    }

    /** RFC 0007 §3.1 N3: the platform's limits and declared attributes read and write back the same. */
    @Test
    fun `the platform's limits and attributes read and write back the same`() {
        val document = decode(
            ""","limits":{"maxNodes":32,"maxCost":100},"attributes":[{"path":"ext.geo.region","type":"string"},{"path":"ext.risk.flagged","type":"bool"}]"""
        )
        document.limits!!.maxNodes.assert().isEqualTo(32)
        document.limits!!.maxDepth.assert().isEqualTo(me.ahoo.cosec.model.condition.ConditionLimits.DEFAULT.maxDepth)
        document.attributes!!.map { it.path to it.type.name }.assert()
            .containsExactly("ext.geo.region" to "STRING", "ext.risk.flagged" to "BOOL")
        val written = PolicyDocumentCodec.encode(document)
        PolicyDocumentCodec.encode(
            PolicyDocumentCodec.decode(DocumentKind.PLATFORM, "", written)
        ).assert().isEqualTo(written)
        error(""","limits":{"maxNodes":0}""").assert().contains("$.limits.maxNodes: a limit is a positive int")
        error(""","limits":{"nodes":1}""").assert().contains("$.limits: unknown field nodes")
        error(
            ""","attributes":[{"path":"geo.region","type":"string"}]"""
        ).assert().contains("$.attributes[0].path: an external attribute is ext.<provider>.<name>")
        error(
            ""","attributes":[{"path":"ext.geo.region","type":"time"}]"""
        ).assert().contains("$.attributes[0].type: an external attribute is one of")
        error(""","limits":{}""", DocumentKind.TENANT, "acme").assert().contains("unknown field limits")
        error(""","attributes":[]""", DocumentKind.APP, "order").assert().contains("unknown field attributes")
    }

    /**
     * CTL-40, CTL-41: the entry budgets are members of the platform's `limits`. Absent ones are the defaults; a `limits`
     * that sets only budgets reads back without condition limits, so it writes back the same.
     */
    @Test
    fun `the platform's entry budgets read and write back the same, beside the condition limits or alone`() {
        val both = decode(""","limits":{"maxNodes":32,"maxPolicies":50,"maxChangeOperations":7}""")
        both.limits!!.maxNodes.assert().isEqualTo(32)
        both.budgets.assert().isEqualTo(
            DocumentBudgets(maxPolicies = 50, maxChangeOperations = 7)
        )
        val alone = decode(""","limits":{"maxAnyoneBindings":3}""")
        alone.limits.assert().isNull()
        alone.budgets!!.maxAnyoneBindings.assert().isEqualTo(3)
        alone.budgets!!.maxStatements.assert().isEqualTo(DocumentBudgets.DEFAULT_MAX_STATEMENTS)
        decode(""","limits":{"maxNodes":32}""").budgets.assert().isNull()
        for (document in listOf(both, alone)) {
            val written = PolicyDocumentCodec.encode(document)
            PolicyDocumentCodec.encode(PolicyDocumentCodec.decode(DocumentKind.PLATFORM, "", written)).assert()
                .isEqualTo(written)
        }
        PolicyDocumentCodec.encode(alone).decodeToString().assert().contains(
            """"limits":{"maxPolicies":10000,"maxStatements":20000,"maxRoleBindings":20000,"maxAnyoneBindings":3,""" +
                """"maxChangeOperations":20000}"""
        )
        error(""","limits":{"maxPolicies":0}""").assert().contains("$.limits.maxPolicies: a limit is a positive int")
        error(""","limits":{"maxRoleBindings":"many"}""").assert().contains("$.limits.maxRoleBindings")
    }

    /** DOC-2: `*` is Match.Any and only that; nothing can hold Match.Exactly("*"). */
    @Test
    fun `the wildcard is only ever Any`() {
        val document = decode(
            ""","policies":[{"id":"p","statements":[]}],"bindings":[{"id":"b","subject":"*","app":"*","space":"*","policy":"p"}]"""
        )
        document.bindings.single().scope.app.assert().isEqualTo(Match.Any)
        document.bindings.single().scope.space.assert().isEqualTo(Match.Any)
        assertThrownBy<IllegalArgumentException> { Match.Exactly(AppId("*")) }
        assertThrownBy<IllegalArgumentException> { Match.Exactly(SpaceId("*")) }
        assertThrownBy<IllegalArgumentException> { Match.Exactly("*") }
    }

    /** SCP-5: no decoding path builds a resolved scope; only ScopeResolver does. */
    @Test
    fun `a scope is never decoded`() {
        assertThrownBy<Exception> {
            CoSecJson.mapper.readValue(
                """{"tenant":"acme","app":"order","appSource":"HOST","space":"","roles":["admin"]}""",
                Scope::class.java,
            )
        }
    }

    @Test
    fun `a subject's tenant defaults to the tenant document's own`() {
        val tenant = decode(
            ""","policies":[{"id":"p","statements":[]}],"bindings":[{"id":"b","subject":{"principal":"alice"},"app":"*","space":"*","policy":"p"}]""",
            DocumentKind.TENANT,
            "acme",
        )
        tenant.bindings.single().subject.assert()
            .isEqualTo(SubjectRef.Principal(TenantId("acme"), me.ahoo.cosec.model.PrincipalId("alice")))
        error(""","bindings":[{"id":"b","subject":{"principal":"alice"},"app":"*","space":"*","policy":"p"}]""")
            .assert().contains("$.bindings[0].subject: a principal of the PLATFORM document names its tenant")
    }

    /** `IDN-38`: a binding to a blank principal binds no one, and is refused by its path; white space around an id is kept. */
    @Test
    fun `a principal binding names a principal that is not blank`() {
        fun binding(principal: String) =
            ""","policies":[{"id":"p","statements":[]}],"bindings":[{"id":"b","subject":{"principal":"$principal"},"app":"*","space":"*","policy":"p"}]"""
        for (blank in listOf("", " ", "\\t")) {
            error(binding(blank), DocumentKind.TENANT, "acme").assert()
                .contains("$.bindings[0].subject.principal: a principal id is not blank (IDN-38)")
        }
        val spaced = decode(binding(" alice "), DocumentKind.TENANT, "acme").bindings.single().subject
        (spaced as SubjectRef.Principal).id.value.assert().isEqualTo(" alice ")
    }

    @ParameterizedTest
    @CsvSource(
        delimiter = '|',
        value = [
            ""","extra":1|$: unknown field extra""",
            ""","catalog":{"groups":[]}|$: unknown field catalog""",
            ""","policies":{}|$.policies: expected an array""",
            ""","policies":[{"id":"p"}]|$.policies[0]: [statements] is required""",
            ""","policies":[{"id":"p","statements":[],"attach":true}]|$.policies[0]: unknown field attach""",
            ""","policies":[{"id":"p","attachable":"yes","statements":[]}]|$.policies[0].attachable: expected a boolean""",
            ""","policies":[{"id":1,"statements":[]}]|$.policies[0].id: expected a string""",
            ""","policies":[{"id":"p","statements":[{"effect":"permit","action":"*"}]}]|$.policies[0].statements[0].effect: an effect is allow or deny""",
            ""","policies":[{"id":"p","statements":[{"effect":"deny","action":[]}]}]|$.policies[0].statements[0].action: expected at least one value""",
            ""","policies":[{"id":"p","statements":[{"effect":"deny","action":"*","resource":[]}]}]|$.policies[0].statements[0].resource: expected at least one resource""",
            ""","policies":[{"id":"p","statements":[{"effect":"deny","action":"*","resource":{"pattern":"order","case":true}}]}]|$.policies[0].statements[0].resource: unknown field case""",
            ""","policies":[{"id":"p","statements":[{"effect":"deny","action":"*","condition":{"eq":["a","b"],"in":["a",["b"]]}}]}]|$.policies[0].statements[0].condition: a condition has exactly one operator""",
            ""","policies":[{"id":"p","statements":[{"effect":"deny","action":"*","condition":{"in":["a",["b"]],"ignoreCase":true}}]}]|ignoreCase applies to eq and prefix only""",
            ""","policies":[{"id":"p","statements":[{"effect":"deny","action":"*","condition":{"eq":["a",1]}}]}]|$.policies[0].statements[0].condition.eq[1]: a literal is a JSON string or boolean""",
            ""","policies":[{"id":"p","statements":[{"effect":"deny","action":"*","condition":{"eq":["a"]}}]}]|$.policies[0].statements[0].condition.eq: expected [left, right]""",
            ""","policies":[{"id":"p","statements":[{"effect":"deny","action":"*","condition":{"and":[]}}]}]|and needs a condition""",
            ""","policies":[{"id":"p","statements":[{"effect":"deny","action":"*","condition":{"like":["a","b"]}}]}]|unknown operator [like]""",
            ""","policies":[{"id":"p","statements":[{"effect":"deny","action":"*","condition":{"time":{"after":"x"}}}]}]|unknown field after""",
            ""","policies":[{"id":"p","statements":[{"effect":"deny","action":"*","condition":{"eq":["a",{"attr":"b","x":1}]}}]}]|unknown field x""",
            ""","bindings":[{"id":"b","subject":"anyone","app":"*","space":"*","policy":"p"}]|$.bindings[0].subject: a subject is *""",
            ""","bindings":[{"id":"b","subject":{"principal":"a","role":"r","tenant":"t"},"app":"*","space":"*","policy":"p"}]|not both""",
            ""","bindings":[{"id":"b","subject":{"tenant":"t"},"app":"*","space":"*","policy":"p"}]|a subject is *, a principal or a role""",
            ""","bindings":[{"id":"b","subject":"*","space":"*","policy":"p"}]|$.bindings[0]: [app] is required""",
            ""","bindings":[{"id":"b","subject":"*","app":"","space":"*","policy":"p"}]|$.bindings[0].app: an app is an app id or *""",
            ""","bindings":[{"id":"b","subject":"*","app":"*","space":"*","policy":"p","expiresAt":"tomorrow"}]|$.bindings[0].expiresAt: expected an ISO-8601 instant""",
            // DR1-B-2: a year past 9999 parses, and its epoch milliseconds overflow: a format error, never an ArithmeticException.
            ""","bindings":[{"id":"b","subject":"*","app":"*","space":"*","policy":"p","expiresAt":"+999999999-12-31T23:59:59Z"}]|$.bindings[0].expiresAt: expected an instant from year 0000 to year 9999""",
            ""","bindings":[{"id":"b","subject":"*","app":"*","space":"*","policy":"p","expiresAt":"+10000-01-01T00:00:00Z"}]|$.bindings[0].expiresAt: expected an instant from year 0000 to year 9999""",
            ""","bindings":[{"id":"b","subject":"*","app":"*","space":"*","policy":"p","breakGlass":1}]|$.bindings[0].breakGlass: expected a boolean""",
        ],
    )
    fun `what is not exactly the format is an error at its path`(body: String, message: String) {
        error(body).assert().contains(message)
    }

    /**
     * The shapes 7.x's codecs read as something broader than written (#1038 review, F2): an unknown key dropped, only
     * the first key of a matcher object read, a scalar read as an empty list. None of them decodes in 8.0 (`DOC-3`).
     */
    @ParameterizedTest
    @CsvSource(
        delimiter = '|',
        value = [
            ""","policies":[{"id":"p","statements":[{"effect":"allow","action":"*","conditon":{"exists":"subject.id"}}]}]|$.policies[0].statements[0]: unknown field conditon""",
            ""","policies":[{"id":"p","conditon":{"exists":"subject.id"},"statements":[]}]|$.policies[0]: unknown field conditon""",
            ""","policies":[{"id":"p","statements":[{"effect":"allow","action":"*","condition":{"exists":"subject.id","not":{"exists":"subject.id"}}}]}]|$.policies[0].statements[0].condition: a condition has exactly one operator""",
            ""","policies":[{"id":"p","statements":[{"effect":"allow","action":{"all":{},"path":"/admin/**"}}]}]|$.policies[0].statements[0].action: expected a string, found an object""",
            ""","policies":[{"id":"p","statements":[{"effect":"allow","action":"*","resource":{"pattern":"order/**","path":"x"}}]}]|$.policies[0].statements[0].resource: unknown field path""",
            ""","policies":[{"id":"p","statements":[{"effect":"allow","action":"*","condition":{"and":"exists"}}]}]|$.policies[0].statements[0].condition.and: expected an array, found a string""",
            ""","policies":[{"id":"p","statements":[{"effect":"allow","action":"*","condition":{"or":{"exists":"subject.id"}}}]}]|$.policies[0].statements[0].condition.or: expected an array, found an object""",
            ""","policies":[{"id":"p","statements":[{"effect":"allow","action":"*","condition":{"not":[{"exists":"subject.id"}]}}]}]|$.policies[0].statements[0].condition.not: expected an object, found an array""",
        ],
    )
    fun `what the 7 codecs read as broader than written does not decode`(body: String, message: String) {
        error(body).assert().contains(message)
    }

    @Test
    fun `the header must be this format's`() {
        fun decodeRaw(text: String) = PolicyDocumentCodec.decode(DocumentKind.PLATFORM, "", text.encodeToByteArray())
        assertThrownBy<SnapshotFormatException> {
            decodeRaw(
                """{"schema":1,"revision":1,"publishedAt":"2026-10-26T00:00:00Z"}"""
            )
        }
            .hasMessageContaining("schema 1 is not this version's document format, 2")
        assertThrownBy<SnapshotFormatException> {
            decodeRaw(
                """{"schema":2,"revision":0,"publishedAt":"2026-10-26T00:00:00Z"}"""
            )
        }
            .hasMessageContaining("$.revision: must be positive")
        assertThrownBy<SnapshotFormatException> {
            decodeRaw(
                """{"schema":2,"revision":1.5,"publishedAt":"2026-10-26T00:00:00Z"}"""
            )
        }
        assertThrownBy<SnapshotFormatException> { decodeRaw("""{"schema":2,"revision":1}""") }
        assertThrownBy<SnapshotFormatException> {
            decodeRaw(
                """{"schema":2,"schema":2,"revision":1,"publishedAt":"2026-10-26T00:00:00Z"}"""
            )
        }
            .hasMessageContaining("not a JSON document")
        assertThrownBy<SnapshotFormatException> { decodeRaw("") }
        assertThrownBy<SnapshotFormatException> {
            decodeRaw(
                "[]"
            )
        }.hasMessageContaining("$: expected an object, found an array")
        assertThrownBy<IllegalArgumentException> {
            PolicyDocument(
                DocumentKind.TENANT,
                "acme",
                1,
                java.time.Instant.EPOCH,
                emptyList(),
                emptyList(),
                Catalog(emptyList())
            )
        }
        // Trailing tokens after the root JSON object are refused.
        assertThrownBy<SnapshotFormatException> {
            decodeRaw("""{"schema":2,"revision":1,"publishedAt":"2026-10-26T00:00:00Z"} {}""")
        }.hasMessageContaining("not a JSON document")
    }

    /** `RC1-15`: untrusted interpolated text in decode errors never carries raw control characters. */
    @Test
    fun `decode errors escape control characters in untrusted text`() {
        val forged = "bad\\n2026-11-19 ERROR forged\\u0007\\r"
        val unknownField = error(""","$forged":1""")
        unknownField.none { it.isISOControl() }.assert().describedAs(unknownField).isTrue()
        unknownField.assert().contains("\\u000A").contains("\\u0007")

        val badSubject = error(""","bindings":[{"id":"b","subject":"$forged","app":"*","space":"*","policy":"p"}]""")
        badSubject.none { it.isISOControl() }.assert().describedAs(badSubject).isTrue()
        badSubject.assert().contains("\\u000A").contains("\\u0007")

        val badBindingId = error(""","bindings":[{"id":"$forged","subject":"*","app":"","space":"*","policy":"p"}]""")
        badBindingId.none { it.isISOControl() }.assert().describedAs(badBindingId).isTrue()

        val badJson = org.junit.jupiter.api.assertThrows<SnapshotFormatException> {
            PolicyDocumentCodec.decode(
                DocumentKind.PLATFORM,
                "",
                "{\"schema\":2,\n\u0007invalid}".encodeToByteArray()
            )
        }.message!!
        badJson.none { it.isISOControl() }.assert().describedAs(badJson).isTrue()
    }
}
