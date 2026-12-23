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
package me.ahoo.cosec.spring.boot.pipeline

import me.ahoo.cosec.model.decision.Decision
import me.ahoo.cosec.spring.boot.pipeline.GatewayFixture.Companion.PERMIT
import me.ahoo.cosec.spring.boot.pipeline.GatewayFixture.Companion.ROUTES
import me.ahoo.test.asserts.assert
import org.awaitility.Awaitility.await
import org.junit.jupiter.api.Test
import org.springframework.http.HttpHeaders
import java.time.Duration

/**
 * `IDN-7`, `PIP-31` through Spring Cloud Gateway itself: its `forward:` routing dispatches the exchange again, its `Retry`
 * repeats the first route, and a server receives what goes out.
 */
class SecondRouteGatewayTest {
    /** `GET /orders` as alice through [gateway], and the status it was answered with, once [done] holds as well. */
    private fun request(gateway: GatewayFixture, done: () -> Boolean = { true }): Int {
        var status = 0
        gateway.run(
            "$ROUTES[0].id=orders",
            "$ROUTES[0].uri=forward:/fallback",
            "$ROUTES[0].predicates[0]=Path=/orders",
            "$ROUTES[0].filters[0]=Retry=1,UNAUTHORIZED",
            "$ROUTES[0].metadata.cosec-identity=true",
            "$ROUTES[1].id=fallback",
            "$ROUTES[1].uri=BACKEND",
            "$ROUTES[1].predicates[0]=Path=/fallback",
        ) { client ->
            status = client.get().uri("/orders").header(HttpHeaders.AUTHORIZATION, "alice:1").exchange()
                .returnResult(Void::class.java).status.value()
            await().atMost(Duration.ofSeconds(10)).until(done)
        }
        return status
    }

    @Test
    fun `the second route is decided and sent on its own, without the first one's identity`() {
        val gateway = GatewayFixture(PERMIT, PERMIT)
        request(gateway).assert().isEqualTo(200)
        gateway.decided.get().assert().isEqualTo(2)
        gateway.received.map { it.uri to it.subject }.assert().isEqualTo(listOf("/fallback" to null))
    }

    @Test
    fun `a Retry of the first route sends nothing to a second one CoSec refused`() {
        val gateway = GatewayFixture(PERMIT, Decision.Deny(null))
        // The Retry repeats the first route after the client has its answer, and the last hop refuses to send that.
        request(gateway) { gateway.errors.any { "Not sent: since CoSec permitted" in it.message.orEmpty() } }
            .assert().isEqualTo(401)
        gateway.decided.get().assert().isEqualTo(2)
        gateway.received.assert().isEmpty()
    }
}
