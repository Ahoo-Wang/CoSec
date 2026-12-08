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

package me.ahoo.cosec.jwt

import com.auth0.jwt.JWT
import me.ahoo.cosec.annotations.InternalCoSecApi
import me.ahoo.cosec.spi.token.TokenVerificationException
import me.ahoo.cosec.spi.token.VerifiedToken
import me.ahoo.test.asserts.assert
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.time.ZoneId
import java.time.ZoneOffset
import java.util.Random
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

/**
 * `IDN-32` (R2B-22): a cached verification is what verifying the token again would answer, at every instant. A cached
 * and an uncached verifier on one clock verify generated tokens at generated instants, in random order: the cache
 * answers at instants after, before and between the ones it cached at. They agree on the outcome (the token, or the
 * kind of refusal) every time.
 *
 * The tokens: `iat` and `nbf` each present or not, before or after the clock, within the skew or beyond it; `exp`
 * past, near or ahead; an app (`aud`) of one value, of two (invalid), or none; a refresh token presented as an access
 * token (`IDN-13`); a delegation token (`IDN-4`).
 */
class VerifiedTokenCachePropertyTest {
    private class MovingClock(var now: Instant) : Clock() {
        override fun getZone(): ZoneId = ZoneOffset.UTC

        override fun withZone(zone: ZoneId): Clock = this

        override fun instant(): Instant = now
    }

    private fun token(random: Random, id: Int): String {
        val builder = JWT.create().withJWTId("t$id").withSubject("alice").withClaim("tenant", "acme")
        if (random.nextBoolean()) builder.withIssuedAt(BASE.plusSeconds(random.nextLong(-SPAN, SPAN)))
        if (random.nextInt(3) == 0) builder.withNotBefore(BASE.plusSeconds(random.nextLong(-SPAN, SPAN)))
        builder.withExpiresAt(BASE.plusSeconds(random.nextLong(-SPAN / 2, SPAN * 2)))
        when (random.nextInt(8)) {
            0 -> builder.withAudience("order", "wms")
            1 -> builder.withClaim(Jwts.TOKEN_USE_CLAIM, Jwts.REFRESH_TOKEN)
            2 -> builder.withClaim(Jwts.ACTOR_CLAIM, mapOf("sub" to "bob"))
            3, 4 -> builder.withAudience("order")
            else -> Unit
        }
        if (random.nextBoolean()) builder.withArrayClaim("roles", arrayOf("reader", "picker@north"))
        return builder.sign(JwtFixture.ALGORITHM)
    }

    /** What a verification answered: the token's every field, or the refusal's kind. */
    private fun outcome(verify: () -> VerifiedToken): Any = try {
        val token = verify()
        listOf(
            token.id, token.principal, token.tenant, token.app, token.roles, token.policies, token.attributes,
            token.issuedAt, token.expiresAt, token.membershipMarker, token.session,
        )
    } catch (refused: TokenVerificationException) {
        refused.javaClass
    }

    @Test
    fun `a cached verification is what verifying again answers, at every instant`() {
        val random = Random(SEED)
        val clock = MovingClock(BASE)
        // propertyStress passes cosec.property.iterations: that many verifications, a token at each of [INSTANTS].
        repeat(maxOf(TOKENS, Integer.getInteger("cosec.property.iterations", 0) / INSTANTS)) { n ->
            val token = token(random, n)
            val uncached = JwtTokenVerifier(JwtFixture.ALGORITHM, SKEW, clock)
            val cached = uncached.cached(VerifiedTokenCache(UNBOUNDED))
            repeat(INSTANTS) {
                clock.now = BASE.plusMillis(random.nextLong(-SPAN * 1_500, SPAN * 2_500))
                val expected = outcome { uncached.verify(token) }
                outcome { cached.verify(token) }.assert().describedAs("token $n at ${clock.now}").isEqualTo(expected)
            }
        }
    }

    /** The key is the whole token: one whose signature differs is not the cached one, and is refused. */
    @Test
    fun `a token that differs from a cached one only in its signature is refused`() {
        val clock = MovingClock(BASE)
        val verifier = JwtTokenVerifier(JwtFixture.ALGORITHM, SKEW, clock).cached(VerifiedTokenCache(UNBOUNDED))
        val token = JWT.create().withJWTId("t1").withSubject("alice").withExpiresAt(BASE.plusSeconds(SPAN))
            .sign(JwtFixture.ALGORITHM)
        verifier.verify(token).principal.assert().isEqualTo("alice")
        val forged = token.substringBeforeLast('.') + "." + token.substringAfterLast('.').reversed()
        val refused = outcome { verifier.verify(forged) }
        refused.assert().isEqualTo(TokenVerificationException::class.java)
    }

    /**
     * Within its bound, and counted: a hit, a miss, an eviction. An entry weighs its token's length times the measured
     * factor, reckoned as it is put: a hit leaves what the cache holds as it was.
     */
    @Test
    fun `the cache keeps within its bound and counts what it does`() {
        val clock = MovingClock(BASE)
        val tokens = (1..3).map {
            JWT.create().withJWTId("t$it").withSubject("alice").withExpiresAt(BASE.plusSeconds(SPAN))
                .sign(JwtFixture.ALGORITHM)
        }
        val weight = VerifiedTokenCache.weigh(tokens[0])
        weight.assert().isEqualTo(tokens[0].length * VerifiedTokenCache.BYTES_PER_TOKEN_CHAR)
        val cache = VerifiedTokenCache(maxBytes = 2 * weight)
        val verifier = JwtTokenVerifier(JwtFixture.ALGORITHM, SKEW, clock).cached(cache)
        tokens.forEach { verifier.verify(it) }
        cache.held.assert().isEqualTo(2 * weight)
        repeat(3) { verifier.verify(tokens[2]) }
        cache.held.assert().describedAs("a hit weighs nothing again").isEqualTo(2 * weight)
        cache.size.assert().isEqualTo(2)
        cache.misses.assert().isEqualTo(3L)
        cache.hits.assert().isEqualTo(3L)
        cache.evictions.assert().isEqualTo(1L)
        assertThrows<IllegalArgumentException> { VerifiedTokenCache(0) }
    }

    @Test
    fun `the cache stays strictly within maxBytes under concurrent misses`() {
        val maxEntries = 32
        val threads = 8
        val perThread = 128
        val clock = MovingClock(BASE)
        val batches = (0 until threads).map { thread ->
            (0 until perThread).map { item ->
                JWT.create()
                    .withJWTId("c-$thread-${item.toString().padStart(3, '0')}")
                    .withSubject("alice")
                    .withExpiresAt(BASE.plusSeconds(SPAN))
                    .sign(JwtFixture.ALGORITHM)
            }
        }
        val weight = VerifiedTokenCache.weigh(batches[0][0])
        val maxBytes = maxEntries * weight
        val cache = VerifiedTokenCache(maxBytes = maxBytes)
        val verifier = JwtTokenVerifier(JwtFixture.ALGORITHM, SKEW, clock).cached(cache)
        val pool = Executors.newFixedThreadPool(threads)
        val ready = CountDownLatch(threads)
        val start = CountDownLatch(1)
        val maxObservedEntries = AtomicInteger(0)
        val maxObservedBytes = AtomicLong(0L)
        try {
            val futures = batches.map { tokens ->
                pool.submit {
                    ready.countDown()
                    start.await(10, TimeUnit.SECONDS)
                    for (token in tokens) {
                        verifier.verify(token)
                        maxObservedEntries.accumulateAndGet(cache.size, ::maxOf)
                        maxObservedBytes.accumulateAndGet(cache.held, ::maxOf)
                    }
                }
            }
            ready.await(10, TimeUnit.SECONDS).assert().isTrue()
            start.countDown()
            futures.forEach { it.get(30, TimeUnit.SECONDS) }
        } finally {
            pool.shutdownNow()
        }
        maxObservedEntries.get().assert().isLessThanOrEqualTo(maxEntries)
        maxObservedBytes.get().assert().isLessThanOrEqualTo(maxBytes)
        cache.size.assert().isLessThanOrEqualTo(maxEntries)
        cache.held.assert().isLessThanOrEqualTo(maxBytes)
        cache.evictions.assert().isEqualTo((threads * perThread - maxEntries).toLong())
    }

    @Test
    fun `expired head entries are dropped before evicting live entries`() {
        val clock = MovingClock(BASE)
        val shortLived = JWT.create().withJWTId("short").withSubject("alice").withExpiresAt(BASE.plusSeconds(5))
            .sign(JwtFixture.ALGORITHM)
        val longLived = JWT.create().withJWTId("long1").withSubject("alice").withExpiresAt(BASE.plusSeconds(SPAN))
            .sign(JwtFixture.ALGORITHM)
        val newer = JWT.create().withJWTId("newer").withSubject("alice").withExpiresAt(BASE.plusSeconds(SPAN))
            .sign(JwtFixture.ALGORITHM)
        val weight = maxOf(
            VerifiedTokenCache.weigh(shortLived),
            VerifiedTokenCache.weigh(longLived),
            VerifiedTokenCache.weigh(newer),
        )
        val cache = VerifiedTokenCache(maxBytes = 2 * weight)
        val verifier = JwtTokenVerifier(JwtFixture.ALGORITHM, SKEW, clock).cached(cache)

        verifier.verify(shortLived)
        verifier.verify(longLived)
        clock.now = BASE.plusSeconds(10)
        verifier.verify(newer)

        cache.size.assert().isEqualTo(2)
        cache.held.assert().isLessThanOrEqualTo(2 * weight)
        cache.evictions.assert().isEqualTo(0L)
        // Both live entries remain cached (hits instead of misses).
        val missesBefore = cache.misses
        verifier.verify(longLived)
        verifier.verify(newer)
        cache.misses.assert().isEqualTo(missesBefore)
    }

    private companion object {
        const val UNBOUNDED = Long.MAX_VALUE
        val BASE: Instant = Instant.parse("2026-11-20T00:00:00Z")
        val SKEW: Duration = Duration.ofSeconds(5)
        const val SPAN = 60L
        const val SEED = 32L
        const val TOKENS = 600
        const val INSTANTS = 12
    }
}
