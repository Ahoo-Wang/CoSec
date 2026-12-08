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

@file:OptIn(InternalCoSecApi::class)

package me.ahoo.cosec.document.identity

import me.ahoo.cosec.annotations.InternalCoSecApi
import me.ahoo.cosec.spi.identity.Identity
import me.ahoo.cosec.spi.identity.IdentityFormatException
import me.ahoo.cosec.spi.identity.IdentityOverflowException
import me.ahoo.cosec.spi.token.TokenSession
import me.ahoo.test.asserts.assert
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import java.math.BigDecimal
import java.math.BigInteger
import java.time.Instant
import java.util.Base64
import java.util.concurrent.atomic.AtomicInteger

/** The `CoSec-Identity` header, format v1: what a gateway writes is what a service reads, and nothing else is read. */
class IdentityCodecTest {
    private val identity = Identity(
        tenant = "acme",
        subject = "alice",
        app = "order",
        space = "team-a",
        roles = setOf("clerk", "admin"),
        credential = Identity.Credential(
            Identity.Method.JWT,
            Identity.Credential.Kind.PERSON,
            "t1",
            Instant.parse("2026-11-01T01:00:00Z")
        ),
        issuedAt = Instant.parse("2026-11-01T00:00:00Z"),
        requestId = "r1",
        claims = mapOf("name" to "Alice", "level" to 3L, "staff" to true),
    )

    private fun header(json: String) = Base64.getUrlEncoder().withoutPadding().encodeToString(json.encodeToByteArray())

    private fun reason(header: String, maxBytes: Int = IdentityCodec.READ_MAX_BYTES) =
        assertThrows<IdentityFormatException> { IdentityCodec.decode(header, maxBytes) }.reason

    @Test
    fun `what is encoded is decoded`() {
        IdentityCodec.decode(IdentityCodec.encode(identity)).assert().isEqualTo(identity)
        val apiKey = identity.copy(
            credential = Identity.Credential(
                Identity.Method.API_KEY,
                Identity.Credential.Kind.WORKLOAD,
                "k1",
                Instant.parse("2027-01-01T00:00:00Z")
            ),
            claims = emptyMap()
        )
        IdentityCodec.decode(IdentityCodec.encode(apiKey)).assert().isEqualTo(apiKey)
    }

    /** RFC 0009 §4.2: `auth.capped` travels only for a capped credential, so other identities keep their bytes. */
    @Test
    fun `a capped credential says so, and only it`() {
        val capped = identity.copy(
            credential = identity.credential.copy(
                method = Identity.Method.API_KEY,
                kind = Identity.Credential.Kind.WORKLOAD,
                capped = true,
            )
        )
        IdentityCodec.decode(IdentityCodec.encode(capped)).credential.capped.assert().isTrue()
        String(
            java.util.Base64.getUrlDecoder().decode(IdentityCodec.encode(capped))
        ).assert().contains("\"capped\":true")
        String(
            java.util.Base64.getUrlDecoder().decode(IdentityCodec.encode(identity))
        ).assert().doesNotContain("capped")
        val valid = """"tenant":"acme","sub":"alice","scope":{"app":"","space":""},"roles":[],"""
        listOf("false", "1", "\"true\"").forEach { value ->
            assertThrows<IdentityFormatException> {
                IdentityCodec.decode(
                    header(
                        "{\"v\":1,$valid\"auth\":{\"method\":\"api-key\",\"jti\":\"k\",\"exp\":2,\"capped\":$value},\"iat\":1,\"rid\":\"r\"}"
                    )
                )
            }
        }
    }

    @Test
    fun `the encoding is compact JSON in base64url without padding`() {
        val encoded = IdentityCodec.encode(identity)
        encoded.assert().doesNotContain("=").doesNotContain("+").doesNotContain("/")
        String(Base64.getUrlDecoder().decode(encoded)).assert().startsWith("""{"v":1,"tenant":"acme","sub":"alice",""")
    }

    @Test
    fun `anything else is refused, never read as anonymous`() {
        val valid = """"tenant":"acme","sub":"alice","scope":{"app":"","space":""},"roles":[],""" +
            """"auth":{"method":"jwt","jti":"t1","exp":2},"iat":1,"rid":"r1""""
        IdentityCodec.decode(header("""{"v":1,$valid}""")).subject.assert().isEqualTo("alice")
        reason(header("""{"v":2,$valid}""")).assert().isEqualTo(IdentityFormatException.Reason.UNSUPPORTED_VERSION)
        // A member this version does not know is ignored (IDN-41): it grants nothing it would not grant without it.
        IdentityCodec.decode(header("""{"v":1,$valid,"admin":true}""")).assert()
            .isEqualTo(IdentityCodec.decode(header("""{"v":1,$valid}""")))
        reason(header("""{"v":1,$valid,"sub":"bob"}""")).assert().isEqualTo(IdentityFormatException.Reason.MALFORMED)
        reason(header("""{"v":1,${valid.replace("\"alice\"", "\"\"")}}""")).assert()
            .isEqualTo(IdentityFormatException.Reason.MALFORMED)
        reason(header("""{"v":1,${valid.replace("\"jwt\"", "\"\"")}}""")).assert()
            .isEqualTo(IdentityFormatException.Reason.MALFORMED)
        reason(header("""{"v":1,${valid.replace("[]", "[\"a\",\"a\"]")}}""")).assert()
            .isEqualTo(IdentityFormatException.Reason.MALFORMED)
        reason(header("""{"v":1,$valid,"claims":{"groups":["a"]}}""")).assert()
            .isEqualTo(IdentityFormatException.Reason.MALFORMED)
        reason("not base64!").assert().isEqualTo(IdentityFormatException.Reason.MALFORMED)
        reason(header("""{"v":1,$valid}""") + "==").assert().isEqualTo(IdentityFormatException.Reason.MALFORMED)
        reason(header("[]")).assert().isEqualTo(IdentityFormatException.Reason.MALFORMED)
        reason(
            IdentityCodec.encode(identity),
            maxBytes = 16
        ).assert().isEqualTo(IdentityFormatException.Reason.OVERSIZE)
        // Review: times beyond year 9999 are refused as malformed, never a DateTimeException.
        reason(header("""{"v":1,${valid.replace("\"iat\":1", "\"iat\":${Long.MAX_VALUE}")}}""")).assert()
            .isEqualTo(IdentityFormatException.Reason.MALFORMED)
        reason(header("""{"v":1,${valid.replace("\"exp\":2", "\"exp\":253402300800")}}""")).assert()
            .isEqualTo(IdentityFormatException.Reason.MALFORMED)
    }

    /**
     * RC1-52, `IDN-10`: a JSON escape can write an unpaired surrogate (`"\uD800"`), which a Redis key would write as `?`.
     * An identity naming one in any of its ids is malformed, never the principal or tenant with `?` in its place.
     */
    @Test
    fun `an id with an unpaired surrogate is refused as malformed`() {
        val valid = """"tenant":"acme","sub":"alice","scope":{"app":"shop","space":"team"},"roles":["clerk"],""" +
            """"auth":{"method":"jwt","jti":"t1","exp":2},"iat":1,"rid":"r1""""
        for (id in listOf("acme", "alice", "shop", "team", "clerk", "jwt", "t1", "r1")) {
            for (escape in listOf("\\uD800", "\\uDC00")) {
                reason(header("""{"v":1,${valid.replace("\"$id\"", "\"$id$escape\"")}}""")).assert().describedAs(id)
                    .isEqualTo(IdentityFormatException.Reason.MALFORMED)
            }
        }
        // A surrogate pair, escaped, is one character like any other.
        IdentityCodec.decode(header("""{"v":1,${valid.replace("\"alice\"", "\"alice\\uD83D\\uDE00\"")}}"""))
            .subject.assert().isEqualTo("alice\uD83D\uDE00")
    }

    /**
     * `IDN-38`: a blank subject is no one, so a service would take a nobody for an authenticated principal. The tenant
     * and the request id are no more blank: each is malformed on read and not written, by its path. White space around
     * an id is part of it, never trimmed.
     */
    @Test
    fun `a blank tenant, subject or request id is refused as malformed, and not written`() {
        val valid = """"tenant":"acme","sub":"alice","scope":{"app":"","space":""},"roles":[],""" +
            """"auth":{"method":"jwt","jti":"t1","exp":2},"iat":1,"rid":"r1""""
        for ((id, path) in listOf("acme" to "$.tenant", "alice" to "$.sub", "r1" to "$.rid")) {
            for (blank in listOf(" ", "   ", "\\t", "\\u00A0")) {
                val error = assertThrows<IdentityFormatException> {
                    IdentityCodec.decode(header("""{"v":1,${valid.replace("\"$id\"", "\"$blank\"")}}"""))
                }
                error.reason.assert().describedAs(path).isEqualTo(IdentityFormatException.Reason.MALFORMED)
                error.message.assert().isEqualTo("The identity header is malformed: $path is blank.")
            }
        }
        listOf(
            identity.copy(tenant = " "),
            identity.copy(subject = "\t"),
            identity.copy(requestId = "  "),
        ).forEach { blank ->
            val error = assertThrows<IdentityFormatException> { IdentityCodec.encode(blank) }
            error.message.assert().endsWith(" is blank.")
        }
        val spaced = identity.copy(subject = " alice ")
        IdentityCodec.decode(IdentityCodec.encode(spaced)).subject.assert().isEqualTo(" alice ")
    }

    /** RFC 0010 C3: a method this release does not know is read as it is, so a newer gateway's authenticator works. */
    @Test
    fun `any named method is read as it is`() {
        val valid = """"tenant":"acme","sub":"alice","scope":{"app":"","space":""},"roles":[],""" +
            """"auth":{"method":"oidc","jti":"t1","exp":2},"iat":1,"rid":"r1""""
        val decoded = IdentityCodec.decode(header("""{"v":1,$valid}"""))
        decoded.credential.method.assert().isEqualTo(Identity.Method("oidc"))
        IdentityCodec.decode(IdentityCodec.encode(decoded)).credential.method.value.assert().isEqualTo("oidc")
        Identity.Method.API_KEY.toString().assert().isEqualTo("api-key")
        assertThrows<IllegalArgumentException> { Identity.Method("") }
    }

    @Test
    fun `a credential that never expires is not forwarded, and its absence is refused`() {
        val never = identity.copy(credential = identity.credential.copy(expiresAt = null))
        assertThrows<IdentityOverflowException> { IdentityCodec.encode(never) }
        val unbounded = """"tenant":"acme","sub":"alice","scope":{"app":"","space":""},"roles":[],""" +
            """"auth":{"method":"jwt","jti":"t1"},"iat":1,"rid":"r1""""
        reason(header("""{"v":1,$unbounded}""")).assert().isEqualTo(IdentityFormatException.Reason.UNBOUNDED)
    }

    @Test
    fun `an identity too large to forward is refused at the gateway, never cut`() {
        assertThrows<IdentityOverflowException> { IdentityCodec.encode(identity, maxBytes = 64) }
        val longClaim = identity.copy(claims = mapOf("name" to "x".repeat(IdentityCodec.MAX_CLAIM_LENGTH + 1)))
        assertThrows<IdentityOverflowException> { IdentityCodec.encode(longClaim) }
        assertThrows<IdentityOverflowException> {
            IdentityCodec.encode(
                identity.copy(claims = mapOf("groups" to listOf("a")))
            )
        }
    }

    private val session = TokenSession("s1", Instant.parse("2026-10-31T00:00:00Z"), 3)

    /** The identity of CoSec's own token with its session: what a gateway forwards for a switch behind it (IDN-22). */
    private val withSession = identity.copy(
        credential = identity.credential.copy(issuedAt = Instant.parse("2026-11-01T00:50:00Z"), session = session),
    )

    @Test
    fun `the credential's issue time and its session travel, and read back`() {
        val decoded = IdentityCodec.decode(IdentityCodec.encode(withSession))
        decoded.assert().isEqualTo(withSession)
        decoded.credential.session.assert().isEqualTo(session)
        decoded.credential.issuedAt.assert().isEqualTo(Instant.parse("2026-11-01T00:50:00Z"))
        String(Base64.getUrlDecoder().decode(IdentityCodec.encode(withSession))).assert().contains(
            """"auth":{"method":"jwt","kind":"person","jti":"t1","exp":1793494800,"iat":1793494200,""" +
                """"session":{"sid":"s1","auth_time":1793404800,"generation":3}}"""
        )
        // Without them the bytes are what they were.
        String(Base64.getUrlDecoder().decode(IdentityCodec.encode(identity))).assert()
            .doesNotContain(
                "session"
            ).contains(""""auth":{"method":"jwt","kind":"person","jti":"t1","exp":1793494800}""")
    }

    /** A session that is wrong is refused, never read as no session; nor is an issue time after the expiry. */
    @Test
    fun `a session or an issue time that does not hold is refused`() {
        fun with(auth: String) = header(
            """{"v":1,"tenant":"acme","sub":"alice","scope":{"app":"","space":""},"roles":[],""" +
                """"auth":$auth,"iat":5,"rid":"r1"}"""
        )
        val good = """{"sid":"s1","auth_time":1,"generation":1}"""
        IdentityCodec.decode(with("""{"method":"jwt","jti":"t1","exp":9,"iat":2,"session":$good}"""))
            .credential.session!!.generation.assert().isEqualTo(1L)
        // A login a second after the token's issue: two clocks wrote them (the family's, the issuer's), and it is read.
        IdentityCodec.decode(
            with("""{"method":"jwt","jti":"t1","exp":9,"iat":2,"session":{"sid":"s1","auth_time":3,"generation":1}}"""),
        ).credential.session!!.authTime.epochSecond.assert().isEqualTo(3L)
        val refused = listOf(
            // No auth_time, no sid, no generation.
            """{"method":"jwt","jti":"t1","exp":9,"iat":2,"session":{"sid":"s1","generation":1}}""",
            """{"method":"jwt","jti":"t1","exp":9,"iat":2,"session":{"auth_time":1,"generation":1}}""",
            """{"method":"jwt","jti":"t1","exp":9,"iat":2,"session":{"sid":"s1","auth_time":1}}""",
            // A generation that is not positive, or not an integer.
            """{"method":"jwt","jti":"t1","exp":9,"iat":2,"session":{"sid":"s1","auth_time":1,"generation":-1}}""",
            """{"method":"jwt","jti":"t1","exp":9,"iat":2,"session":{"sid":"s1","auth_time":1,"generation":0}}""",
            """{"method":"jwt","jti":"t1","exp":9,"iat":2,"session":{"sid":"s1","auth_time":1,"generation":1.5}}""",
            // An empty session id.
            """{"method":"jwt","jti":"t1","exp":9,"iat":2,"session":{"sid":"","auth_time":1,"generation":1}}""",
            // A session without the token's issue time, or of another credential than CoSec's token.
            """{"method":"jwt","jti":"t1","exp":9,"session":$good}""",
            """{"method":"api-key","jti":"k1","exp":9,"iat":2,"session":$good}""",
            // An issue time after the expiry.
            """{"method":"jwt","jti":"t1","exp":9,"iat":10}""",
            """{"method":"jwt","jti":"t1","exp":9,"iat":"2"}""",
        )
        refused.forEach { auth ->
            reason(
                with(auth)
            ).assert().describedAs(auth).isEqualTo(IdentityFormatException.Reason.MALFORMED)
        }
        assertThrows<IllegalArgumentException> {
            Identity.Credential(
                Identity.Method.API_KEY,
                Identity.Credential.Kind.WORKLOAD,
                "k1",
                Instant.parse("2027-01-01T00:00:00Z"),
                session = session
            )
        }
        assertThrows<IllegalArgumentException> {
            Identity.Credential(
                Identity.Method.JWT,
                Identity.Credential.Kind.PERSON,
                "t1",
                Instant.EPOCH,
                issuedAt = Instant.EPOCH.plusSeconds(1)
            )
        }
    }

    /**
     * The session and the issue time cost at most 256 bytes of the header (211 here), with a session id of 64 characters and the
     * largest generation, so an identity that fit the limit before them with that much room fits with them. A large
     * realistic one, session included, fits the default limit: 48 roles of 32 characters, 8 claims of 256, ids of 64.
     */
    @Test
    fun `the session costs little, and a large realistic identity fits the default limit`() {
        val id = "x".repeat(64)
        val large = identity.copy(
            tenant = id,
            subject = id,
            app = id,
            space = id,
            roles = (1..48).mapTo(LinkedHashSet()) { "role-$it-".padEnd(32, 'r') },
            credential = identity.credential.copy(id = id),
            requestId = id,
            claims = (1..8).associate { "claim-$it" to "v".repeat(256) },
        )
        val withItsSession = large.copy(
            credential = large.credential.copy(
                issuedAt = withSession.credential.issuedAt,
                session = TokenSession(id, session.authTime, Long.MAX_VALUE),
            ),
        )
        val encoded = IdentityCodec.encode(withItsSession)
        (encoded.length - IdentityCodec.encode(large).length).assert().isLessThanOrEqualTo(256)
        encoded.length.assert().isLessThan(IdentityCodec.WRITE_MAX_BYTES)
        IdentityCodec.decode(encoded).assert().isEqualTo(withItsSession)
    }

    /** #1228: a standard number type travels as the number it holds, when the header's numbers hold it exactly. */
    @Test
    fun `standard numbers are forwarded when the header holds them exactly`() {
        val integers = mapOf(
            "byte" to 7.toByte(),
            "short" to (-7).toShort(),
            "int" to 7,
            "long" to Long.MIN_VALUE,
            "big" to BigInteger.valueOf(Long.MAX_VALUE),
        )
        IdentityCodec.decode(IdentityCodec.encode(identity.copy(claims = integers))).claims.assert().isEqualTo(
            mapOf("byte" to 7L, "short" to -7L, "int" to 7L, "long" to Long.MIN_VALUE, "big" to Long.MAX_VALUE)
        )
        val decimals = mapOf(
            // A float widens to a double exactly: what travels is the float's own value.
            "float" to 0.1f,
            "double" to 1.25,
            "decimal" to BigDecimal("19.990"),
            "whole" to BigDecimal("7"),
        )
        IdentityCodec.decode(IdentityCodec.encode(identity.copy(claims = decimals))).claims.assert().isEqualTo(
            mapOf("float" to 0.1f.toDouble(), "double" to 1.25, "decimal" to 19.99, "whole" to 7.0)
        )
    }

    /** #1228: a number the header cannot hold exactly is refused at the gateway, never rounded or sent as text. */
    @Test
    fun `a number the header cannot hold exactly is not forwarded`() {
        listOf(
            BigInteger.valueOf(Long.MAX_VALUE).add(BigInteger.ONE),
            BigInteger.valueOf(Long.MIN_VALUE).subtract(BigInteger.ONE),
            Double.NaN,
            Double.POSITIVE_INFINITY,
            Float.NEGATIVE_INFINITY,
            Float.NaN,
            BigDecimal("0.12345678901234567890"),
            BigDecimal("1E400"),
            AtomicInteger(7),
        ).forEach { value ->
            assertThrows<IdentityOverflowException> {
                IdentityCodec.encode(
                    identity.copy(claims = mapOf("n" to value))
                )
            }
        }
    }

    @Test
    fun `reserved subjects, invalid tenants or apps, invalid spaces, out-of-range numeric claims, and trailing tokens are refused`() {
        val valid = """"tenant":"acme","sub":"alice","scope":{"app":"order","space":"team-a"},"roles":[],""" +
            """"auth":{"method":"jwt","jti":"t1","exp":2},"iat":1,"rid":"r1""""
        // CoSec's reserved tenant ids remain valid document owners, and empty app/space are valid.
        IdentityCodec.decode(header("""{"v":1,${valid.replace("\"acme\"", "\"(platform)\"")}}"""))
            .tenant.assert().isEqualTo("(platform)")
        IdentityCodec.decode(header("""{"v":1,${valid.replace("\"acme\"", "\"(0)\"")}}"""))
            .tenant.assert().isEqualTo("(0)")

        val malformedJson = listOf(
            """{"v":1,${valid.replace("\"alice\"", "\"(0)\"")}}""",
            """{"v":1,${valid.replace("\"alice\"", "\"(platform)\"")}}""",
            """{"v":1,${valid.replace("\"acme\"", "\"acme/west\"")}}""",
            """{"v":1,${valid.replace("\"acme\"", "\"acme:west\"")}}""",
            """{"v":1,${valid.replace("\"acme\"", "\"*\"")}}""",
            """{"v":1,${valid.replace("\"acme\"", "\" \"")}}""",
            """{"v":1,${valid.replace("\"order\"", "\"*\"")}}""",
            """{"v":1,${valid.replace("\"order\"", "\"order/v1\"")}}""",
            """{"v":1,${valid.replace("\"order\"", "\"order:v1\"")}}""",
            """{"v":1,${valid.replace("\"team-a\"", "\"*\"")}}""",
            """{"v":1,${valid.replace("\"team-a\"", "\"(default)\"")}}""",
            """{"v":1,${valid.replace("\"team-a\"", "\"(custom)\"")}}""",
            """{"v":1,$valid,"claims":{"big":99999999999999999999}}""",
            """{"v":1,$valid,"claims":{"neg":-99999999999999999999}}""",
            """{"v":1,$valid,"claims":{"inf":1e400}}""",
            """{"v":1,$valid,"claims":{"ninf":-1e400}}""",
            """{"v":1,$valid} {}""",
            """{"v":1,$valid} trailing""",
        )
        malformedJson.forEach { json ->
            reason(header(json)).assert().describedAs(json).isEqualTo(IdentityFormatException.Reason.MALFORMED)
        }
    }
}
