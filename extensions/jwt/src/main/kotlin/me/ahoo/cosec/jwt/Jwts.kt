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
package me.ahoo.cosec.jwt

import com.auth0.jwt.JWT
import com.auth0.jwt.RegisteredClaims
import com.auth0.jwt.algorithms.Algorithm
import com.auth0.jwt.interfaces.DecodedJWT
import me.ahoo.cosec.spi.identity.Identity
import me.ahoo.cosec.spi.membership.MembershipClaims
import me.ahoo.cosec.spi.token.DelegationUnsupportedException
import me.ahoo.cosec.spi.token.RefreshTokenMismatchException
import me.ahoo.cosec.spi.token.TokenSession
import me.ahoo.cosec.spi.token.TokenVerificationException
import me.ahoo.cosec.spi.token.VerifiedToken
import java.time.Instant
import java.util.Collections

/**
 * What [JwtTokenVerifier] needs to read a token: decoding, which reads a token without checking its signature, and
 * reading the claims of a token. Internal: only the verifier, after it verified the signature, may read what a token
 * says (`PIP-11`, `UnverifiedTokenTest`).
 */
internal object Jwts {
    /**
     * Refuses `Algorithm.none()` (UA-6): java-jwt's `none` verifies any token with an empty signature, so a verifier on
     * it accepts tokens anyone can write, and CoSec takes them for its own, break-glass included (RC1-26).
     */
    fun requireSigning(algorithm: Algorithm) {
        require(algorithm.name != Algorithm.none().name) {
            "CoSec tokens are signed: Algorithm.none() would issue or accept unsigned tokens that anyone can write. " +
                "Pass a signing algorithm, such as Algorithm.HMAC256(secret) or an RSA or EC key pair."
        }
    }

    const val TOKEN_PREFIX = "Bearer "

    /** The RFC 8693 actor claim. `may_act` only says who may act for the subject, and does not change it. */
    const val ACTOR_CLAIM = "act"

    /**
     * What a token is for, on a token that is not an access token: `refresh` on a refresh token. An access token has no
     * such claim, so that a token issued by another converter with this key still reads as one (`IDN-13`).
     */
    const val TOKEN_USE_CLAIM = "cosec.token"
    const val REFRESH_TOKEN = "refresh"

    /**
     * Whose the access token is (`IDN-45`): `person`, or `workload`, which every issuer of CoSec writes and a verifier
     * reads as a workload's when it says anything else or nothing. Not on a refresh token: a refresh keeps the kind of
     * the access token it is presented with.
     */
    const val KIND_CLAIM = "cosec.kind"
    const val PERSON = "person"
    const val WORKLOAD = "workload"

    /** [kind] as the [KIND_CLAIM] writes it. */
    fun kindValue(kind: Identity.Credential.Kind): String =
        if (kind == Identity.Credential.Kind.PERSON) PERSON else WORKLOAD

    /**
     * Whose [decoded] is, from its [KIND_CLAIM] (`IDN-46`): a person's only when the claim says exactly `person`. A token
     * without the claim (one an earlier 8.0 preview issued) or with any other value, a string or not, is a
     * workload's: the kind that can do less, and never a refusal.
     */
    fun kindOf(decoded: DecodedJWT): Identity.Credential.Kind {
        // asString() is null for a missing claim, a null and anything that is not a string
        return if (decoded.getClaim(KIND_CLAIM).asString() == PERSON) {
            Identity.Credential.Kind.PERSON
        } else {
            Identity.Credential.Kind.WORKLOAD
        }
    }

    /** The session a pair belongs to (RFC 0009): OpenID Connect's `sid` and `auth_time`, and CoSec's generation. */
    const val SESSION_CLAIM = "sid"
    const val AUTH_TIME_CLAIM = "auth_time"
    const val GENERATION_CLAIM = "cosec.generation"
    private val jwtParser = JWT()

    fun String.removeBearerPrefix(): String =
        if (this.startsWith(TOKEN_PREFIX)) {
            this.substring(TOKEN_PREFIX.length)
        } else {
            this
        }

    fun decode(token: String): DecodedJWT {
        val jwtToken = token.removeBearerPrefix()
        return jwtParser.decodeJwt(jwtToken)
    }

    /**
     * What [decodedAccessToken] says; the caller has verified its signature. A delegation token (an `act` claim) never
     * says anything: read as its `sub`, it would give the actor everything the subject may do (RFC 0009 §6, `IDN-4`).
     * Nor does a refresh token: its `sub` is the access token's id, and a principal of that name is nobody's (`IDN-13`).
     * A token with no `sub` or `jti` is invalid.
     */
    fun toVerifiedToken(decodedAccessToken: DecodedJWT): VerifiedToken {
        if (!decodedAccessToken.getClaim(TOKEN_USE_CLAIM).isMissing) {
            throw TokenVerificationException("The token is not an access token.")
        }
        if (!decodedAccessToken.getClaim(ACTOR_CLAIM).isMissing) {
            throw DelegationUnsupportedException(
                "The token delegates (it carries an `act` claim), which CoSec does not support."
            )
        }
        return VerifiedToken(
            id = required(decodedAccessToken.id, "id"),
            principal = required(decodedAccessToken.subject, "subject"),
            tenant = tenantOf(decodedAccessToken),
            app = appOf(decodedAccessToken),
            kind = kindOf(decodedAccessToken),
            roles = strings(decodedAccessToken, MembershipClaims.ROLES_KEY),
            policies = strings(decodedAccessToken, MembershipClaims.POLICIES_KEY),
            attributes = attributesOf(decodedAccessToken),
            issuedAt = decodedAccessToken.issuedAtAsInstant,
            expiresAt = decodedAccessToken.expiresAtAsInstant,
            membershipMarker = membershipMarkerOf(decodedAccessToken),
            session = sessionOf(decodedAccessToken),
        )
    }

    /**
     * The session of [decoded] (`sid`, `auth_time`, `cosec.generation`), null when it carries none of the three. Some but
     * not all, or one of the wrong type, is an invalid token: read as no session, it would only fail later.
     */
    fun sessionOf(decoded: DecodedJWT): TokenSession? {
        val id = decoded.getClaim(SESSION_CLAIM)
        val authTime = decoded.getClaim(AUTH_TIME_CLAIM)
        val generation = decoded.getClaim(GENERATION_CLAIM)
        if (id.isMissing && authTime.isMissing && generation.isMissing) {
            return null
        }
        val sessionId = id.asString()
        val loggedIn = authTime.asLong()
        val number = generation.asLong()
        if (sessionId == null || loggedIn == null || number == null) {
            throw TokenVerificationException("The token's session claims are incomplete or malformed.")
        }
        return TokenSession(sessionId, Instant.ofEpochSecond(loggedIn), number)
    }

    /**
     * A refresh presents a refresh token where one belongs (`IDN-13`, both ways): its [TOKEN_USE_CLAIM] is
     * [REFRESH_TOKEN] and it has an `iat`. An access token there would pass for one whose `sub`, a principal id, is the
     * id of the access token it is presented with: whoever could pick that principal id would refresh another
     * principal's token (round-2 review M1).
     */
    fun requireRefreshToken(decodedRefreshToken: DecodedJWT) {
        if (decodedRefreshToken.getClaim(TOKEN_USE_CLAIM).asString() != REFRESH_TOKEN) {
            throw TokenVerificationException("The refresh token is not a refresh token.")
        }
        if (decodedRefreshToken.issuedAtAsInstant == null) {
            throw TokenVerificationException("The refresh token has no iat.")
        }
    }

    /** Both tokens of a pair carry the same session (RFC 0009): a refresh token of another session is not this pair's. */
    fun requireSameSession(decodedRefreshToken: DecodedJWT, decodedAccessToken: DecodedJWT) {
        if (sessionOf(decodedRefreshToken) != sessionOf(decodedAccessToken)) {
            throw RefreshTokenMismatchException()
        }
    }

    private fun required(claim: String?, name: String): String =
        claim ?: throw TokenVerificationException("The token has no $name.")

    /**
     * The strings of the array claim [name], empty when the token has none. A claim that is there but is not an array of
     * strings (`null`, a string, an object, an array holding a number) makes the token invalid (401): read as empty, a
     * malformed `roles` claim would quietly drop the roles a DENY is bound to, and it used to fail as a 500.
     */
    private fun strings(decodedAccessToken: DecodedJWT, name: String): Set<String> {
        val claim = decodedAccessToken.getClaim(name)
        if (claim.isMissing) {
            return emptySet()
        }
        val values = claim.asList(Any::class.java)
            ?: throw TokenVerificationException("The token's [$name] claim is not an array.")
        return values.mapTo(LinkedHashSet()) {
            it as? String ?: throw TokenVerificationException("The token's [$name] claim holds a value that is not a string.")
        }
    }

    /** The token's `attributes` claim, empty when it has none; one that is not an object makes the token invalid (401). */
    private fun attributesOf(decodedAccessToken: DecodedJWT): Map<String, Any> {
        val name = MembershipClaims.ATTRIBUTES_KEY
        val claim = decodedAccessToken.getClaim(name)
        if (claim.isMissing) {
            return emptyMap()
        }
        val attributes = claim.asMap() ?: throw TokenVerificationException("The token's [$name] claim is not an object.")
        return readOnly(attributes)
    }

    /**
     * [map] with every nested object and array read-only too: the principal wraps only the outer map, and its attributes
     * are what every further check of the request decides on. A map whose values hold no object or array, the usual
     * claim, is wrapped without a copy. Any `null` value (top-level or nested) makes the token invalid (401) so Kotlin's
     * non-null `Map<String, Any>` contract never leaks a `null`.
     */
    private fun readOnly(map: Map<String, Any?>): Map<String, Any> {
        var hasNested = false
        for (value in map.values) {
            if (value == null) {
                throw TokenVerificationException(
                    "The token's [${MembershipClaims.ATTRIBUTES_KEY}] claim holds a null value."
                )
            }
            if (value is Map<*, *> || value is List<*>) {
                hasNested = true
            }
        }
        if (!hasNested) {
            @Suppress("UNCHECKED_CAST")
            return Collections.unmodifiableMap(map as Map<String, Any>)
        }
        return Collections.unmodifiableMap(map.mapValues { (_, value) -> readOnlyValue(value) })
    }

    private fun readOnlyValue(value: Any?): Any = when (value) {
        null -> throw TokenVerificationException(
            "The token's [${MembershipClaims.ATTRIBUTES_KEY}] claim holds a null value."
        )
        is Map<*, *> -> {
            @Suppress("UNCHECKED_CAST")
            readOnly(value as Map<String, Any?>)
        }
        is List<*> -> Collections.unmodifiableList(value.map(::readOnlyValue))
        else -> value
    }

    /**
     * The token's `tenantId` claim, null when it has none. A claim that is there but not a string (a number, `null`,
     * an object, RC1-22) or empty (`IDN-11`) is an invalid token: read as no tenant, it would put the principal in the
     * default tenant `(0)` with the token's roles, and out of reach of a revocation of its real tenant.
     */
    private fun tenantOf(decodedAccessToken: DecodedJWT): String? {
        val claim = decodedAccessToken.getClaim(MembershipClaims.TENANT_KEY)
        if (claim.isMissing) {
            return null
        }
        val tenantId = claim.asString() ?: throw TokenVerificationException("The token's [${MembershipClaims.TENANT_KEY}] claim is not a string.")
        if (tenantId.isEmpty()) {
            throw TokenVerificationException("The token's [${MembershipClaims.TENANT_KEY}] claim is empty.")
        }
        return tenantId
    }

    /**
     * The app the token declares (RFC 0012 §3.5), null when it has no `aud` claim. One value, as a string or as an array
     * of one string, the two forms RFC 7519 gives it. Anything else (several values, none, `null`, a value that is not a
     * string) makes the token invalid: read as no app, it would pass where an app is not required, and
     * [DecodedJWT.getAudience] does read a number as none.
     */
    private fun appOf(decodedAccessToken: DecodedJWT): String? {
        val claim = decodedAccessToken.getClaim(RegisteredClaims.AUDIENCE)
        if (claim.isMissing) {
            return null
        }
        claim.asString()?.let { return it }
        val values = claim.asList(Any::class.java)
            ?: throw TokenVerificationException("The token's [aud] claim is neither a string nor an array.")
        return values.singleOrNull() as? String
            ?: throw TokenVerificationException("The token's [aud] claim is not one string.")
    }

    /**
     * The value of [MembershipClaims.MARKER_KEY], null when the token has none. Any value is kept, including one that is
     * not a string, for the pipeline to refuse (`MembershipSource.Unusable` in `cosec-spi`).
     */
    private fun membershipMarkerOf(decodedAccessToken: DecodedJWT): String? {
        val claim = decodedAccessToken.getClaim(MembershipClaims.MARKER_KEY)
        return when {
            claim.isMissing -> null
            claim.isNull -> "null"
            else -> claim.asString() ?: claim.toString()
        }
    }
}
