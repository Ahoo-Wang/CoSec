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

package me.ahoo.cosec.cocache.limiter

import io.lettuce.core.cluster.SlotHash
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.runBlocking
import me.ahoo.cosec.annotations.InternalCoSecApi
import me.ahoo.cosec.model.decision.RateLimitSpec
import me.ahoo.test.asserts.assert
import org.junit.jupiter.api.Test
import org.springframework.data.redis.core.ReactiveStringRedisTemplate
import org.springframework.data.redis.core.script.RedisScript
import reactor.core.publisher.Flux

/**
 * Unit tests (no Redis required) for [ReactiveRedisRateLimiter]'s window-scoped bucket keys: changing `windowMillis`
 * addresses a fresh Redis key so `redis-rate-limiter.lua`'s clock-skew guard can never latch a smaller window's larger
 * window index when `windowMillis` is increased.
 */
class ReactiveRedisRateLimiterKeyTest {
    @Test
    fun `increasing windowMillis targets a distinct Redis bucket key`() = runBlocking<Unit> {
        val capturedKeys = ArrayList<List<String>>()
        val capturedArgs = ArrayList<List<String>>()
        val template = mockk<ReactiveStringRedisTemplate>()
        every {
            template.execute<List<Long>>(any<RedisScript<List<Long>>>(), any<List<String>>(), any<List<String>>())
        } answers {
            @Suppress("UNCHECKED_CAST")
            val keys = secondArg<List<String>>()

            @Suppress("UNCHECKED_CAST")
            val args = thirdArg<List<String>>()
            capturedKeys += keys
            capturedArgs += args
            val windowMs = args[1].toLong()
            Flux.just(listOf(1L, 0L, windowMs))
        }
        val limiter = ReactiveRedisRateLimiter(template, "cosec:rate-limiter:")
        val shortWindow = RateLimitSpec(1.0, 1L)
        val longWindow = RateLimitSpec(1.0, 60L)

        limiter.tryAcquire("platform/login", "k:10.0.0.1", shortWindow).allowed.assert().isTrue()
        limiter.tryAcquire("platform/login", "k:10.0.0.1", longWindow).allowed.assert().isTrue()

        capturedKeys.assert().containsExactly(
            listOf("cosec:rate-limiter:platform/login:1000:k:10.0.0.1"),
            listOf("cosec:rate-limiter:platform/login:60000:k:10.0.0.1"),
        )
        capturedArgs.assert().containsExactly(
            listOf("1.0", "1000"),
            listOf("60.0", "60000"),
        )
    }

    @Test
    fun `window-scoped keys stay collision-free and spread across cluster slots`() {
        val limiter = ReactiveRedisRateLimiter(mockk<ReactiveStringRedisTemplate>(), "cosec:rate-limiter")
        val k1 = limiter.keyOf("app:shop/quota", "k:user:1", 1_000L)
        val k2 = limiter.keyOf("app:shop/quota", "k:user:1", 60_000L)
        val k3 = limiter.keyOf("app:shop/quota", "60000:k:user:1", 1_000L)
        setOf(k1, k2, k3).assert().hasSize(3)

        val slots = (0 until 64).map { SlotHash.getSlot(limiter.keyOf("platform/rule", "user-$it", 60_000L)) }.toSet()
        slots.size.assert().isGreaterThan(32)
    }
}
