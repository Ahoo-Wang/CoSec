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

import me.ahoo.cosec.spring.boot.pipeline.GatewayFixture.Companion.ROUTES
import me.ahoo.test.asserts.assert
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Value
import org.springframework.beans.factory.config.BeanPostProcessor
import org.springframework.cloud.gateway.filter.GatewayFilterChain
import org.springframework.cloud.gateway.filter.factory.cache.ResponseCacheManagerFactory
import org.springframework.cloud.gateway.route.RouteLocator
import org.springframework.cloud.gateway.route.builder.RouteLocatorBuilder
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration
import org.springframework.core.Ordered
import org.springframework.http.HttpHeaders
import org.springframework.test.web.reactive.server.WebTestClient
import org.springframework.util.unit.DataSize
import org.springframework.web.server.ServerWebExchange
import reactor.core.publisher.Mono
import java.security.Principal
import java.time.Duration

/**
 * `IDN-8` with Spring Cloud Gateway's `LocalResponseCache`, which tells callers apart by the `Authorization` header CoSec
 * has removed by then: a response cached for one caller is never the answer to another.
 */
class ResponseCacheGatewayTest {
    private val route = arrayOf(
        "$ROUTES[0].id=me",
        "$ROUTES[0].uri=BACKEND",
        "$ROUTES[0].predicates[0]=Path=/me",
        "$ROUTES[0].metadata.cosec-identity=true",
    )
    private val perRoute = arrayOf(
        "spring.cloud.gateway.server.webflux.filter.local-response-cache.enabled=true",
        "$ROUTES[0].filters[0]=LocalResponseCache=5m,1MB",
    )
    private val global = arrayOf(
        "spring.cloud.gateway.server.webflux.filter.local-response-cache.enabled=true",
        "spring.cloud.gateway.server.webflux.global-filter.local-response-cache.enabled=true",
    )

    private fun WebTestClient.me(token: String?, space: String? = null): String? = get().uri("/me")
        .headers { headers ->
            token?.let { headers.set(HttpHeaders.AUTHORIZATION, it) }
            space?.let { headers.set("CoSec-Space-Id", it) }
        }
        .exchange().expectStatus().isOk.expectBody(String::class.java).returnResult().responseBody

    @Test
    fun `a response cached for one caller never answers another`() {
        for (cache in listOf(perRoute, global)) {
            val gateway = GatewayFixture()
            gateway.run(*route, *cache) { client ->
                client.me("alice:1").assert().isEqualTo("for alice")
                client.me("bob:1").assert().isEqualTo("for bob")
                client.me(null).assert().isEqualTo("for null")
                client.me("alice:1").assert().isEqualTo("for alice")
            }
            // The cache still works: the second request of alice is answered from it, after CoSec decided it.
            gateway.received.map { it.subject }.assert().isEqualTo(listOf("alice", "bob", null))
            gateway.decided.get().assert().isEqualTo(4)
        }
    }

    @Test
    fun `another credential or another space of the same caller has a response of its own`() {
        val gateway = GatewayFixture()
        gateway.run(*route, *perRoute) { client ->
            client.me("alice:1")
            client.me("alice:2")
            client.me("alice:1", space = "team-a")
            client.me("alice:1")
        }
        gateway.received.size.assert().isEqualTo(3)
    }

    /** The backend may still tell callers apart, by a header a route filter took from the security context, for example. */
    @Test
    fun `a route that receives no identity caches per caller too`() {
        val gateway = GatewayFixture()
        gateway.run(*route, *perRoute, "$ROUTES[0].metadata.cosec-identity=false") { client ->
            listOf("alice:1", "bob:1", "alice:1").forEach { client.me(it) }
        }
        gateway.received.map { it.subject }.assert().isEqualTo(listOf(null, null))
    }

    @Test
    fun `anonymous callers share a response`() {
        val gateway = GatewayFixture()
        gateway.run(*route, *perRoute) { client -> repeat(3) { client.me(null).assert().isEqualTo("for null") } }
        gateway.received.size.assert().isEqualTo(1)
    }

    /**
     * The first route names its caller in a header, as a filter may from the security context, and hands the request on to
     * a second one, which is decided as anonymous and caches.
     */
    @Configuration(proxyBeanMethods = false)
    internal class ForwardedRoutes {
        @Bean
        fun routes(
            builder: RouteLocatorBuilder,
            @Value(
                "\${test.backend}"
            ) backend: String
        ): RouteLocator = builder.routes()
            .route("me") { route ->
                route.path("/me").filters { it.filter(::nameTheCaller) }.uri("forward:/internal")
            }
            .route("internal") { route ->
                route.path("/internal")
                    .filters { it.localResponseCache(Duration.ofMinutes(5), DataSize.ofMegabytes(1)) }.uri(backend)
            }
            .build()

        private fun nameTheCaller(exchange: ServerWebExchange, chain: GatewayFilterChain): Mono<Void> =
            exchange.getPrincipal<Principal>().map(Principal::getName).defaultIfEmpty("nobody").flatMap { name ->
                chain.filter(exchange.mutate().request { it.header("X-User", name) }.build())
            }
    }

    @Test
    fun `a second route caches for the caller of the first one`() {
        val gateway = GatewayFixture()
        gateway.run(perRoute[0], configuration = ForwardedRoutes::class.java) { client ->
            client.me("alice:1").assert().isEqualTo("for alice")
            client.me("bob:1").assert().isEqualTo("for bob")
            client.me(null).assert().isEqualTo("for nobody")
            client.me("alice:1").assert().isEqualTo("for alice")
        }
        gateway.received.size.assert().isEqualTo(3)
    }

    /** Nothing says whether two such requests are alike: the principal's attributes may differ. */
    @Test
    fun `a principal without a credential shares no response`() {
        val gateway = GatewayFixture()
        gateway.run(*route, *perRoute) { client -> repeat(2) { client.me("partner:42") } }
        gateway.received.size.assert().isEqualTo(2)
    }

    /** A post-processor of the application's that has the cache's beans made before most others are there. */
    internal class Early(@Suppress("unused") val factory: ResponseCacheManagerFactory) : BeanPostProcessor, Ordered {
        override fun getOrder(): Int = Ordered.HIGHEST_PRECEDENCE
    }

    @Configuration(proxyBeanMethods = false)
    internal class EarlyCache {
        @Bean
        fun early(factory: ResponseCacheManagerFactory): Early = Early(factory)
    }

    @Test
    fun `a cache made early is told apart by caller too`() {
        val gateway = GatewayFixture()
        gateway.run(*route, *perRoute, configuration = EarlyCache::class.java) { client ->
            client.me("alice:1").assert().isEqualTo("for alice")
            client.me("bob:1").assert().isEqualTo("for bob")
        }
    }
}
