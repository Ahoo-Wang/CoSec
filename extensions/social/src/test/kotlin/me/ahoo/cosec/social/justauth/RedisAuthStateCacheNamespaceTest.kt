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

package me.ahoo.cosec.social.justauth

import io.mockk.every
import io.mockk.mockk
import me.ahoo.cosec.annotations.InternalCoSecApi
import me.ahoo.test.asserts.assert
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.springframework.data.redis.core.StringRedisTemplate
import org.springframework.data.redis.core.ValueOperations
import java.time.Duration

internal class RedisAuthStateCacheNamespaceTest {

    @Test
    fun `forProvider isolates Redis keys by provider registration name`() {
        val store = mutableMapOf<String, String>()
        val ops = mockk<ValueOperations<String, String>>()
        every { ops.set(any(), any(), any<Duration>()) } answers {
            store[firstArg()] = secondArg()
        }
        every { ops.get(any<Any>()) } answers { store[firstArg<String>()] }
        val template = mockk<StringRedisTemplate> {
            every { opsForValue() } returns ops
            every { hasKey(any()) } answers { firstArg<String>() in store }
        }

        val root = RedisAuthStateCache(template, "cosec:oauth:state:")
        val github = root.forProvider("github")
        val google = root.forProvider("google")

        github.cache("state-1", "v-github")
        github.containsKey("state-1").assert().isTrue()
        github.get("state-1").assert().isEqualTo("v-github")

        google.containsKey("state-1").assert().isFalse()
        google.get("state-1").assert().isEmpty()
        store.keys.assert().containsExactly("cosec:oauth:state:6:github:state-1")

        assertThrows<IllegalArgumentException> { root.forProvider("") }
        assertThrows<IllegalArgumentException> { root.forProvider("   ") }
    }
}
