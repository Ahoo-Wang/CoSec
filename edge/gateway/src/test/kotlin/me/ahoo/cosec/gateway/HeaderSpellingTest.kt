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
@file:OptIn(InternalCoSecApi::class, ExperimentalCoSecApi::class)

package me.ahoo.cosec.gateway

import me.ahoo.cosec.annotations.ExperimentalCoSecApi
import me.ahoo.cosec.annotations.InternalCoSecApi
import me.ahoo.cosec.document.identity.IdentityCodec
import me.ahoo.cosec.engine.CompiledDocument
import me.ahoo.cosec.engine.Engine
import me.ahoo.cosec.engine.EngineRequest
import me.ahoo.cosec.engine.Evaluation
import me.ahoo.cosec.engine.SnapshotView
import me.ahoo.cosec.engine.TraceLevel
import me.ahoo.cosec.model.BindingId
import me.ahoo.cosec.model.PolicyId
import me.ahoo.cosec.model.decision.BindingRef
import me.ahoo.cosec.model.decision.Decision
import me.ahoo.cosec.model.decision.DocumentKind
import me.ahoo.cosec.model.decision.StatementRef
import me.ahoo.cosec.runtime.Pipeline
import me.ahoo.cosec.runtime.identity.IdentityIssuer
import me.ahoo.cosec.runtime.snapshot.SnapshotViews
import me.ahoo.cosec.runtime.snapshot.SuspendingSnapshotSource
import me.ahoo.cosec.runtime.snapshot.ViewKey
import me.ahoo.cosec.spi.authn.Authenticator
import me.ahoo.cosec.spi.authn.AuthnResult
import me.ahoo.test.asserts.assert
import org.junit.jupiter.api.Test
import org.springframework.cloud.gateway.filter.headers.HttpHeadersFilter
import org.springframework.cloud.gateway.route.Route
import org.springframework.cloud.gateway.support.ServerWebExchangeUtils.GATEWAY_ROUTE_ATTR
import org.springframework.http.HttpHeaders
import org.springframework.mock.http.server.reactive.MockServerHttpRequest
import org.springframework.mock.web.server.MockServerWebExchange
import org.springframework.web.server.ServerWebExchange
import reactor.core.publisher.Mono
import java.net.URI
import java.time.Duration
import java.util.Locale
import java.util.concurrent.CompletableFuture

/**
 * `PIP-31`, `PIP-10`, `IDN-8`: a backend that reads headers as CGI variables (Rack on Puma, uWSGI, some of PHP's and
 * Python's servers) reads `X_Foo` and `X-Foo` as one header, so no other spelling of a header the gateway answers for
 * goes out ([OwnedHeaders]).
 */
class HeaderSpellingTest {
    private object Views : SnapshotViews {
        override fun peek(key: ViewKey): SnapshotView = SnapshotView(
            CompiledDocument.platform(emptyList(), emptyList()),
            null,
            key.tenant?.let { CompiledDocument.tenant(it, emptyList(), emptyList()) },
        )

        override fun load(key: ViewKey): CompletableFuture<SnapshotView> = CompletableFuture.completedFuture(peek(key))
    }

    private val permit = object : Engine {
        override fun evaluate(request: EngineRequest, snapshot: SnapshotView, trace: TraceLevel): Evaluation =
            Evaluation(
                Decision.Permit(
                    StatementRef.Policy(PolicyId("p"), 0, "s", BindingRef.Bound(BindingId("g"), DocumentKind.PLATFORM))
                ),
                null,
            )
    }

    /** What the routing filter sends of an anonymous [request], permitted, on a route that receives the identity. */
    private fun lastHop(
        request: MockServerHttpRequest.BaseBuilder<*>,
        filter: IdentityHeadersFilter = IdentityHeadersFilter(),
    ): HttpHeaders {
        val pipeline = Pipeline.builder(Authenticator { AuthnResult.Anonymous }, SuspendingSnapshotSource(Views))
            .engine(permit)
            .identity(IdentityIssuer())
            .build()
        val exchange = MockServerWebExchange.from(request)
        exchange.attributes[GATEWAY_ROUTE_ATTR] =
            Route.async().id("orders").uri(URI.create("lb://orders")).predicate { true }.build()
        var routed: ServerWebExchange? = null
        IdentityStripFilter().filter(exchange) { stripped ->
            PipelineGatewayFilter(pipeline).filter(stripped) { next ->
                routed = next
                Mono.empty()
            }
        }.block(Duration.ofSeconds(5))
        return HttpHeadersFilter.filterRequest(listOf(filter), routed!!)
    }

    /** The names a CGI-style backend reads: upper case, every `-` an underscore. */
    private fun HttpHeaders.environment(): Set<String> =
        headerNames().mapTo(HashSet()) { "HTTP_" + it.uppercase(Locale.ROOT).replace('-', '_') }

    @Test
    fun `a method override written with underscores never reaches a backend`() {
        val sent = lastHop(MockServerHttpRequest.post("/orders/1").header("X_HTTP_Method_Override", "DELETE"))
        sent.environment().assert().doesNotContain("HTTP_X_HTTP_METHOD_OVERRIDE")
    }

    @Test
    fun `a client's identity written with underscores never reaches a backend`() {
        val sent = lastHop(MockServerHttpRequest.get("/orders/1").header("CoSec_Identity", "forged"))
        sent.containsHeader(IdentityCodec.HEADER).assert().isFalse()
        sent.environment().assert().doesNotContain("HTTP_COSEC_IDENTITY")
    }

    @Test
    fun `no separator or letter case makes another spelling of an owned header`() {
        val names = listOf(
            "cosec-identity",
            "cosec-request-id",
            "cosec-space-id",
            "cosec-device-id",
            "x-http-method-override",
            "x-http-method",
            "x-method-override",
            "x-api-key",
        )
        val filter = IdentityHeadersFilter(setOf("X-API-Key"))
        val exchange = MockServerWebExchange.from(MockServerHttpRequest.get("/orders"))
        for (name in names) {
            // Every character a header name may have that is no letter and no digit (RFC 9110 5.6.2).
            for (separator in "!#$%&'*+.^_`|~") {
                for (spelling in listOf(name, name.uppercase(Locale.ROOT)).map { it.replace('-', separator) }) {
                    val headers = HttpHeaders().apply {
                        set(spelling, "forged")
                        set("X-Trace", "t1")
                    }
                    filter.filter(headers, exchange).headerNames().toList()
                        .assert().describedAs(spelling).isEqualTo(listOf("X-Trace"))
                }
            }
            // One separator changed is another spelling as well.
            val mixed = HttpHeaders().apply { set(name.replaceFirst('-', '_'), "forged") }
            filter.filter(mixed, exchange).headerNames().assert().describedAs("$name, one separator").isEmpty()
        }
    }

    @Test
    fun `every other header is forwarded as sent, and copied only when something goes`() {
        val exchange = MockServerWebExchange.from(MockServerHttpRequest.get("/orders"))
        val headers = HttpHeaders().apply {
            // Spelled as owned: what the gateway wrote or let through.
            set("CoSec-Request-Id", "r-1")
            set("CoSec-Space-Id", "team-a")
            set("X-API-Key", "kept by forward-authorization")
            // Near an owned name, and not it.
            set("X_Trace", "t1")
            set("CoSec_Identity_Hint", "h")
            set("CoSecIdentity", "h")
            set("CoSec__Identity", "h")
            set("X_HTTP_Methods", "h")
            set("X-API-Keys", "h")
        }
        IdentityHeadersFilter(setOf("X-API-Key")).filter(headers, exchange).assert().isSameAs(headers)
    }

    @Test
    fun `an owned header configured with an underscore keeps its own spelling and no other`() {
        val exchange = MockServerWebExchange.from(MockServerHttpRequest.get("/orders"))
        val headers = HttpHeaders().apply {
            set("X_API_KEY", "judged")
            set("X-API-KEY", "never judged")
        }
        IdentityHeadersFilter(setOf("x_api_key")).filter(headers, exchange).headerNames().toList()
            .assert().isEqualTo(listOf("X_API_KEY"))
    }

    @Test
    fun `two owned headers that differ in a separator only both go on`() {
        val exchange = MockServerWebExchange.from(MockServerHttpRequest.get("/orders"))
        for (order in listOf(linkedSetOf("X_API_KEY", "X-API-KEY"), linkedSetOf("X-API-KEY", "X_API_KEY"))) {
            val headers = HttpHeaders().apply { order.forEach { set(it, "k") } }
            IdentityHeadersFilter(order).filter(headers, exchange).assert().isSameAs(headers)
        }
    }

    @Test
    fun `a spelling a route filter added goes too, and the verified identity stays`() {
        val exchange = MockServerWebExchange.from(MockServerHttpRequest.get("/orders"))
        exchange.attributes[IdentityHeadersFilter.FORWARDED_ATTRIBUTE] = "verified"
        val headers = HttpHeaders().apply {
            set(IdentityCodec.HEADER, "verified")
            set("CoSec_Identity", "forged")
        }
        val sent = IdentityHeadersFilter().filter(headers, exchange)
        sent.headerNames().toList().assert().isEqualTo(listOf(IdentityCodec.HEADER))
        sent[IdentityCodec.HEADER].assert().isEqualTo(listOf("verified"))
    }
}
