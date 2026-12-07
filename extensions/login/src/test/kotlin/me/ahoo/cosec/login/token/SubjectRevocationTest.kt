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

package me.ahoo.cosec.login.token

import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.runTest
import me.ahoo.cosec.annotations.InternalCoSecApi
import me.ahoo.cosec.api.token.CompositeToken
import me.ahoo.cosec.model.PrincipalId
import me.ahoo.cosec.model.TenantId
import me.ahoo.cosec.runtime.token.TokenRevocation
import me.ahoo.cosec.spi.token.InMemoryTokenFamilyStore
import me.ahoo.cosec.spi.token.TokenRevokedException
import me.ahoo.cosec.spi.token.TokenRevoker
import me.ahoo.cosec.spi.token.TokenStore
import me.ahoo.cosec.spi.token.TokenVerifier
import me.ahoo.cosec.spi.token.VerifiedToken
import me.ahoo.test.asserts.assert
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.time.ZoneOffset

/**
 * RFC 0004 §4.5.3: what the revoker records when it revokes every token of a principal, against a real store, and that
 * it judges with [TokenRevocation], which the pipeline, refresh and logout share. The judgement's own cases are
 * `cosec-runtime`'s `TokenRevocationTest`.
 */
class SubjectRevocationTest {
    private val now = Instant.parse("2026-10-26T12:00:00Z")
    private val tokenStore = InMemoryTokenStore()
    private val refreshValidity = Duration.ofDays(7)
    private val tenant = TenantId("tenant")
    private val alice = PrincipalId("alice")

    /** Answers with a fixed principal: the revoker only reads what the verifier verified. */
    private class FixedVerifier(var principal: VerifiedToken) : TokenVerifier {
        override fun verify(accessToken: String): VerifiedToken = principal

        override fun refresh(token: CompositeToken): VerifiedToken = principal
    }

    private fun token(issuedAt: Instant?, tenantId: String? = tenant.value, id: String = alice.value): VerifiedToken =
        VerifiedToken("jti-$issuedAt", id, tenantId, null, issuedAt = issuedAt)

    private val verifier = FixedVerifier(token(now))
    private val accessToken = "access"

    // No skew: these tests place tokens to the millisecond of the revocation; the skew has its own test.
    private val revocation = TokenRevocation(tokenStore, Duration.ZERO)
    private val families = TokenFamilies(InMemoryTokenFamilyStore())
    private val revoker =
        StoreTokenRevoker(
            verifier,
            tokenStore,
            revocation,
            families,
            refreshValidity,
            Clock.fixed(now, ZoneOffset.UTC)
        )

    private fun assertRevoked(principal: VerifiedToken, judgement: TokenRevocation = revocation) {
        assertThrows<TokenRevokedException> { runBlocking { judgement.check(principal) } }
    }

    private fun assertAccepted(principal: VerifiedToken, judgement: TokenRevocation = revocation) {
        runBlocking { judgement.check(principal) }
    }

    @Test
    fun aRevokerRefusesATokenItsPrincipalsRevocationCovers() = runTest {
        revoker.revokeSubject(tenant, alice, now)
        verifier.principal = token(now.minusSeconds(60))

        assertThrows<TokenRevokedException> { revoker.revoke(accessToken) }
    }

    @Test
    fun theEntryOutlivesTheRefreshTokensItRevokes() = runTest {
        revoker.revokeSubject(tenant, alice, now)
        tokenStore.revokedSubjects.getValue(tenant.value to alice.value).second.assert().isEqualTo(refreshValidity)

        // tokens issued until a future issuedBefore live a refresh lifetime past it
        revoker.revokeSubject(tenant, alice, now.plus(Duration.ofHours(1)))
        tokenStore.revokedSubjects.getValue(tenant.value to alice.value).second
            .assert().isEqualTo(refreshValidity.plusHours(1))
        assertRevoked(token(now.plusSeconds(60)))
    }

    @Test
    fun `the entry TTL includes the revocation issuer skew`() = runTest {
        val issuerSkew = Duration.ofMinutes(2)
        val skewedStore = InMemoryTokenStore()
        val skewedRevoker = StoreTokenRevoker(
            verifier,
            skewedStore,
            TokenRevocation(skewedStore, issuerSkew),
            families,
            refreshValidity,
            Clock.fixed(now, ZoneOffset.UTC),
        )

        skewedRevoker.revokeSubject(tenant, alice, now)
        skewedStore.revokedSubjects.getValue(tenant.value to alice.value).second
            .assert().isEqualTo(refreshValidity + issuerSkew)

        val ahead = Duration.ofMinutes(30)
        skewedRevoker.revokeSubject(tenant, alice, now.plus(ahead))
        skewedStore.revokedSubjects.getValue(tenant.value to alice.value).second
            .assert().isEqualTo(refreshValidity + ahead + issuerSkew)
    }

    @Test
    fun anEarlierRevocationDoesNotShortenALaterOne() = runTest {
        revoker.revokeSubject(tenant, alice, now)
        revoker.revokeSubject(tenant, alice, now.minusSeconds(3600))

        assertRevoked(token(now.minusSeconds(60)))
    }

    @Test
    fun issuedBeforeDefaultsToNow() = runTest {
        val before = Instant.now()
        StoreTokenRevoker(verifier, tokenStore, revocation, families, refreshValidity).revokeSubject(tenant, alice)

        tokenStore.subjectRevokedBefore(tenant, alice)!!.isBefore(before).assert().isFalse()
    }

    @Test
    fun aStoreThatCannotRecordItFails() = runTest {
        val writesTokensOnly = object : TokenStore {
            override suspend fun revoke(tokenId: String, ttl: Duration) = Unit
        }
        val revoker = StoreTokenRevoker(verifier, writesTokensOnly, revocation, families, refreshValidity)

        assertThrows<UnsupportedOperationException> { revoker.revokeSubject(tenant, alice, now) }
    }

    @Test
    fun aRevokerThatCannotRevokeSubjectsFails() = runTest {
        val revoker = object : TokenRevoker {
            override suspend fun revoke(accessToken: String): VerifiedToken = throw UnsupportedOperationException()

            override suspend fun revoke(token: CompositeToken): VerifiedToken = throw UnsupportedOperationException()
        }

        assertThrows<UnsupportedOperationException> { revoker.revokeSubject(tenant, alice, now) }
    }

    /** A store that cannot record the revocation is unavailable, as for one token; one that cannot do it at all says so. */
    @Test
    fun `a store that fails to revoke a subject is unavailable, one that cannot is unsupported`() {
        val failing = object : TokenStore by tokenStore {
            override suspend fun revokeSubject(
                tenant: TenantId,
                principal: PrincipalId,
                issuedBefore: Instant,
                ttl: Duration
            ) =
                throw IllegalStateException("redis is down")
        }
        val unsupporting = object : TokenStore {
            override suspend fun revoke(tokenId: String, ttl: Duration) = Unit
        }
        val unavailable = assertThrows<SessionStoreUnavailableException> {
            runBlocking {
                StoreTokenRevoker(
                    verifier,
                    failing,
                    revocation,
                    families,
                    refreshValidity
                ).revokeSubject(tenant, alice, now)
            }
        }
        unavailable.cause.assert().isInstanceOf(IllegalStateException::class.java)
        assertThrows<UnsupportedOperationException> {
            runBlocking {
                StoreTokenRevoker(verifier, unsupporting, revocation, families, refreshValidity)
                    .revokeSubject(tenant, alice, now)
            }
        }
    }
}
