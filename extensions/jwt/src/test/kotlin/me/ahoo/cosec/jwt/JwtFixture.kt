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

import com.auth0.jwt.algorithms.Algorithm
import me.ahoo.cosec.spi.id.IdGenerator
import java.util.concurrent.atomic.AtomicLong

object JwtFixture {
    const val TEST_JWT_SECRET = "jwt-fixture-test-secret-01234567"
    var ALGORITHM = Algorithm.HMAC256(TEST_JWT_SECRET)
    val SIGNING = JwtSigning.hmac256(TEST_JWT_SECRET)

    private val nextTokenId = AtomicLong()

    /** Token ids in sequence, distinct across the whole test run: `token-1`, `token-2`, … */
    val IDS = IdGenerator { "token-${nextTokenId.incrementAndGet()}" }
}
