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

package me.ahoo.cosec.spring.boot.pipeline

import me.ahoo.cosec.annotations.InternalCoSecApi
import me.ahoo.cosec.document.identity.IdentityCodec
import me.ahoo.test.asserts.assert
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Value
import org.springframework.cloud.gateway.filter.GatewayFilter
import org.springframework.cloud.gateway.filter.GatewayFilterChain
import org.springframework.cloud.gateway.filter.GlobalFilter
import org.springframework.cloud.gateway.route.RouteLocator
import org.springframework.cloud.gateway.route.builder.RouteLocatorBuilder
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration
import org.springframework.core.Ordered
import org.springframework.http.HttpHeaders
import org.springframework.test.web.reactive.server.WebTestClient
import org.springframework.web.server.ServerWebExchange
import reactor.core.publisher.Mono

/**
 * `IDN-8`, `PIP-31` on a route whose predicate reads the body: Spring Cloud Gateway keeps the request as the client sent it
 * and puts it back after CoSec's filter (`AdaptCachedBodyGlobalFilter`). What reaches the backend is what CoSec handed on.
 */
class ReadBodyGatewayTest {
    /** `/orders` for a body with "hello" in it; any other body goes to the route after it, which reads none. */
    @Configuration(proxyBeanMethods = false)
    internal class Routes {
        @Bean
        fun orders(builder: RouteLocatorBuilder, @Value("\${test.backend}") backend: String): RouteLocator =
            builder.routes()
                .route("hello") { it.path("/orders").and().readBody(String::class.java) { "hello" in it }.uri(backend) }
                .route("any") { it.path("/orders").uri("$backend/any") }
                .build()

        /** After Spring Cloud Gateway has put a kept request back (`HIGHEST_PRECEDENCE + 1000`): what a filter reads. */
        @Bean
        fun reader(): GlobalFilter = OrderedGlobalFilter(
            { exchange, chain ->
                val read = exchange.request.headers.getFirst(IdentityCodec.HEADER) ?: "none"
                chain.filter(exchange.mutate().request { it.header("X-Read-Identity", read) }.build())
            },
            Ordered.HIGHEST_PRECEDENCE + 1001,
        )
    }

    private class OrderedGlobalFilter(private val filter: GatewayFilter, private val order: Int) : GlobalFilter, Ordered {
        override fun filter(exchange: ServerWebExchange, chain: GatewayFilterChain): Mono<Void> =
            filter.filter(exchange, chain)

        override fun getOrder(): Int = order
    }

    private fun WebTestClient.order(body: String) {
        post().uri("/orders?authorization=alice:1&x=1")
            .header(HttpHeaders.AUTHORIZATION, "alice:1")
            .header("X-API-Key", "k1")
            .header(HttpHeaders.COOKIE, "authorization=alice:1; theme=dark")
            .header("X-HTTP-Method-Override", "DELETE")
            .header("CoSec-Request-Id", "r-1")
            .header("CoSec-Identity", "forged")
            .header("X-Trace", "t1")
            .bodyValue(body)
            .exchange().expectStatus().isOk
    }

    @Test
    fun `a body predicate does not bring back what CoSec removed, whether it matched or not`() {
        for (body in listOf("hello", "bye")) {
            val gateway = GatewayFixture()
            gateway.run(configuration = Routes::class.java) { it.order(body) }
            val seen = gateway.received.single()
            seen.uri.assert().describedAs(body).isEqualTo("/orders?x=1")
            for (removed in listOf("authorization", "x-api-key", "x-http-method-override", "cosec-identity")) {
                seen.headers.keys.assert().describedAs(body).doesNotContain(removed)
            }
            seen.headers["cookie"].assert().describedAs(body).isEqualTo("theme=dark")
            // And nothing else is lost: the request's id, the client's own headers and the body the predicate read.
            seen.headers["cosec-request-id"].assert().describedAs(body).isEqualTo("r-1")
            seen.headers["x-trace"].assert().describedAs(body).isEqualTo("t1")
            seen.method.assert().describedAs(body).isEqualTo("POST")
            seen.body.assert().isEqualTo(body)
        }
    }

    /** `PIP-10`: the identity is stripped whatever the mode, so it does not come back where no pipeline decides either. */
    @Test
    fun `a body predicate does not bring back a client's identity where no pipeline decides`() {
        val gateway = GatewayFixture()
        gateway.run(configuration = Routes::class.java, pipeline = false) { it.order("hello") }
        val seen = gateway.received.single()
        seen.headers["x-read-identity"].assert().isEqualTo("none")
        seen.headers.keys.assert().doesNotContain("cosec-identity")
        seen.body.assert().isEqualTo("hello")
    }
}
