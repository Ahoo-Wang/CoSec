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
import me.ahoo.cosec.model.Memberships
import me.ahoo.cosec.model.PolicyId
import me.ahoo.cosec.model.PrincipalId
import me.ahoo.cosec.model.TenantId
import me.ahoo.cosec.model.decision.BindingRef
import me.ahoo.cosec.model.decision.Decision
import me.ahoo.cosec.model.decision.DocumentKind
import me.ahoo.cosec.model.decision.StatementRef
import me.ahoo.cosec.runtime.Pipeline
import me.ahoo.cosec.runtime.identity.IdentityIssuer
import me.ahoo.cosec.runtime.snapshot.SnapshotViews
import me.ahoo.cosec.runtime.snapshot.SuspendingSnapshotSource
import me.ahoo.cosec.runtime.snapshot.ViewKey
import me.ahoo.cosec.spi.authn.AuthenticatedPrincipal
import me.ahoo.cosec.spi.authn.Authenticator
import me.ahoo.cosec.spi.authn.AuthnResult
import me.ahoo.cosec.spi.authn.MembershipSource
import me.ahoo.cosec.spi.identity.Identity
import me.ahoo.test.asserts.assert
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.springframework.cloud.gateway.filter.factory.RetryGatewayFilterFactory
import org.springframework.cloud.gateway.filter.headers.HttpHeadersFilter
import org.springframework.cloud.gateway.route.Route
import org.springframework.cloud.gateway.support.ServerWebExchangeUtils.GATEWAY_ROUTE_ATTR
import org.springframework.http.HttpHeaders
import org.springframework.http.HttpStatus
import org.springframework.mock.http.server.reactive.MockServerHttpRequest
import org.springframework.mock.web.server.MockServerWebExchange
import org.springframework.web.server.ServerWebExchange
import reactor.core.publisher.Mono
import java.net.URI
import java.security.Principal
import java.time.Duration
import java.util.concurrent.CompletableFuture

/**
 * `IDN-7`, `PIP-10`: Spring Cloud Gateway dispatches one exchange through a second route: the `CircuitBreaker`
 * filter's `fallbackUri: forward:/fallback` and a `forward:` route hand the same exchange, with the same attributes, to
 * the `DispatcherHandler`, whose route mapping puts the second route in `GATEWAY_ROUTE_ATTR` and runs every global filter
 * again. The second route does not receive the identity, so its backend must get none; and what a filter of the first
 * route repeats after that is no longer sent (`PIP-31`): it would go to the second route.
 */
class SecondRouteIdentityTest {
    private object Views : SnapshotViews {
        override fun peek(key: ViewKey): SnapshotView = SnapshotView(
            CompiledDocument.platform(emptyList(), emptyList()),
            null,
            key.tenant?.let { CompiledDocument.tenant(it, emptyList(), emptyList()) },
        )

        override fun load(key: ViewKey): CompletableFuture<SnapshotView> = CompletableFuture.completedFuture(peek(key))
    }

    private val permitted: Decision = Decision.Permit(
        StatementRef.Policy(PolicyId("p"), 0, "s", BindingRef.Bound(BindingId("g"), DocumentKind.PLATFORM))
    )

    /** What the engine decides, dispatch by dispatch; [permitted] from there on. */
    private val decisions = ArrayDeque<Decision>()

    private val engine = object : Engine {
        override fun evaluate(request: EngineRequest, snapshot: SnapshotView, trace: TraceLevel): Evaluation =
            Evaluation(decisions.removeFirstOrNull() ?: permitted, null)
    }

    /** alice with a token, anonymous without: the gateway strips the token on the first pass, so the second has none. */
    private val authenticator = Authenticator { credentials ->
        if (credentials.token == null) {
            AuthnResult.Anonymous
        } else {
            AuthnResult.Authenticated(
                AuthenticatedPrincipal(
                    PrincipalId("alice"),
                    TenantId("acme"),
                    MembershipSource.Claims(Memberships(Memberships.Source.CLAIMS, emptyMap(), emptyList())),
                    emptyMap(),
                    Identity.Credential(
                        Identity.Method.JWT,
                        Identity.Credential.Kind.PERSON,
                        "t1",
                        java.time.Instant.now().plusSeconds(3600)
                    ),
                    breakGlass = true,
                    issuedAt = null,
                    apiKeyCredential = false,
                    app = null,
                    session = null,
                ),
                Identity.Method("token"),
            )
        }
    }

    private val filter = PipelineGatewayFilter(
        Pipeline.builder(authenticator, SuspendingSnapshotSource(Views))
            .engine(engine)
            .identity(IdentityIssuer())
            .build()
    )

    private fun route(id: String, uri: String, identity: Any? = null): Route =
        Route.async().id(id).uri(URI.create(uri)).predicate { true }.apply {
            identity?.let { metadata(PipelineGatewayFilter.IDENTITY_METADATA, it) }
        }.build()

    /** What the routing filter sends of [exchange]: the last hop applies the headers filters. */
    private fun sent(exchange: ServerWebExchange): HttpHeaders =
        HttpHeadersFilter.filterRequest(listOf(IdentityHeadersFilter()), exchange)

    /** What the backend of [fallback] receives after the first route's backend failed. */
    private fun fallenBack(fallback: Route): HttpHeaders {
        val exchange = MockServerWebExchange.from(
            MockServerHttpRequest.get("/orders").header(HttpHeaders.AUTHORIZATION, "alice's token")
        )
        exchange.attributes[GATEWAY_ROUTE_ATTR] = route("orders", "lb://orders")
        var first: HttpHeaders? = null
        var second: HttpHeaders? = null
        filter.filter(exchange) { permitted ->
            first = sent(permitted)
            // SpringCloudCircuitBreakerFilterFactory on a failure, then RoutePredicateHandlerMapping: the same exchange,
            // its request's URI the fallback's, with the route it maps to.
            val forward = permitted.request.mutate().uri(URI.create("/fallback")).build()
            val again = permitted.mutate().request(forward).build()
            again.attributes[GATEWAY_ROUTE_ATTR] = fallback
            IdentityStripFilter().filter(again) { stripped ->
                filter.filter(stripped) { routed ->
                    second = sent(routed)
                    Mono.empty()
                }
            }
        }.block(Duration.ofSeconds(5))
        IdentityCodec.decode(first!!.getFirst(IdentityCodec.HEADER)!!).subject.assert().isEqualTo("alice")
        return second!!
    }

    @Test
    fun `a fallback route that does not receive the identity gets none`() {
        fallenBack(route("fallback", "https://partner.example")).containsHeader(IdentityCodec.HEADER)
            .assert().describedAs("a route to a host that is no registered service").isFalse()
        fallenBack(route("fallback", "lb://fallback", identity = false)).containsHeader(IdentityCodec.HEADER)
            .assert().describedAs("a route marked cosec-identity: false").isFalse()
    }

    @Test
    fun `a fallback route keeps no identity the exchange carries from the first one`() {
        // What a custom routing filter would read: the attribute itself is gone, not only the header.
        val exchange = MockServerWebExchange.from(MockServerHttpRequest.get("/fallback"))
        exchange.attributes[IdentityHeadersFilter.FORWARDED_ATTRIBUTE] = "of the first route"
        exchange.attributes[GATEWAY_ROUTE_ATTR] = route("fallback", "lb://fallback")
        filter.filter(exchange) { Mono.empty() }.block(Duration.ofSeconds(5))
        exchange.attributes.containsKey(IdentityHeadersFilter.FORWARDED_ATTRIBUTE).assert().isFalse()
    }

    @Test
    fun `a fallback route decided for an anonymous caller forwards no identity`() {
        // The second decision is for an anonymous caller (the token stayed at the gateway): no header is anonymous.
        fallenBack(route("fallback", "lb://fallback")).containsHeader(IdentityCodec.HEADER).assert().isFalse()
    }

    private fun orders(): MockServerWebExchange = MockServerWebExchange.from(
        MockServerHttpRequest.get("/orders").header(HttpHeaders.AUTHORIZATION, "alice's token")
    ).also { it.attributes[GATEWAY_ROUTE_ATTR] = route("orders", "lb://orders") }

    /** Dispatches [exchange] through a second route, as a circuit breaker's `fallbackUri: forward:/fallback` does. */
    private fun fallBack(exchange: ServerWebExchange, chain: (ServerWebExchange) -> Mono<Void>): Mono<Void> {
        val again = exchange.mutate().request(exchange.request.mutate().uri(URI.create("/fallback")).build()).build()
        again.attributes[GATEWAY_ROUTE_ATTR] = route("fallback", "https://partner.example")
        return IdentityStripFilter().filter(again) { stripped -> filter.filter(stripped, chain) }
    }

    private fun assertNotSent(exchange: ServerWebExchange, description: String) {
        assertThrows<IllegalStateException>(description) { sent(exchange) }
            .message!!.assert().describedAs(description).contains("dispatched through another route")
    }

    @Test
    fun `what the first route repeats after a fallback goes nowhere, whatever was decided for the second`() {
        for (second in listOf(permitted, Decision.Deny(null))) {
            decisions += listOf(permitted, second)
            var fallbacks = 0
            filter.filter(orders()) { first ->
                sent(first).containsHeader(IdentityCodec.HEADER).assert().isTrue()
                fallBack(first) { routed ->
                    fallbacks++
                    sent(routed).containsHeader(IdentityCodec.HEADER).assert().isFalse()
                    Mono.empty()
                }.doOnSuccess { assertNotSent(first, "repeated after $second") }
            }.block(Duration.ofSeconds(5))
            fallbacks.assert().describedAs("$second").isEqualTo(if (second == permitted) 1 else 0)
        }
    }

    /** `Retry` listed before `CircuitBreaker`: it repeats the chain of the first route when the fallback answers 503. */
    @Test
    fun `a Retry around the fallback sends nothing to a route CoSec refused`() {
        decisions += listOf(permitted, Decision.Deny(null))
        val retry = RetryGatewayFilterFactory().apply(
            RetryGatewayFilterFactory.RetryConfig().setRetries(1).setStatuses(HttpStatus.UNAUTHORIZED).setSeries()
        )
        val exchange = orders()
        var attempts = 0
        val reachedBackend = mutableListOf<HttpHeaders>()
        val answer = filter.filter(exchange) { first ->
            retry.filter(first) { attempt ->
                Mono.defer {
                    // The first route's backend cannot be reached; the second attempt would now go to the fallback's.
                    if (attempts++ == 0) {
                        fallBack(attempt) { error("CoSec refused the second route") }
                    } else {
                        reachedBackend += sent(attempt)
                        Mono.empty()
                    }
                }
            }
        }
        assertThrows<IllegalStateException> { answer.block(Duration.ofSeconds(5)) }
        attempts.assert().isEqualTo(2)
        reachedBackend.assert().isEmpty()
    }

    @Test
    fun `a filter that answers the second dispatch before CoSec decides leaves nothing to repeat`() {
        filter.filter(orders()) { first ->
            IdentityStripFilter().filter(first) { Mono.empty() }.doOnSuccess {
                assertNotSent(first, "the second dispatch was never decided")
                first.attributes.containsKey(IdentityHeadersFilter.FORWARDED_ATTRIBUTE).assert().isFalse()
            }
        }.block(Duration.ofSeconds(5))
    }

    /** A filter may hand on an exchange of its own kind, whose dispatch is not seen: it goes while the latest is permitted. */
    @Test
    fun `an exchange a filter wrapped is sent, and not after a refusal`() {
        class Opaque(val wrapped: ServerWebExchange) : ServerWebExchange by wrapped

        decisions += listOf(permitted, Decision.Deny(null))
        filter.filter(orders()) { first ->
            val opaque = Opaque(first.mutate().build())
            sent(opaque).containsHeader(IdentityCodec.HEADER).assert().isTrue()
            fallBack(first) { error("CoSec refused the second route") }
                .doOnSuccess { assertNotSent(opaque, "wrapped, after a refusal") }
        }.block(Duration.ofSeconds(5))
    }

    @Test
    fun `the same route may send its request again`() {
        filter.filter(orders()) { first ->
            repeat(2) { sent(first.mutate().build()).containsHeader(IdentityCodec.HEADER).assert().isTrue() }
            Mono.empty()
        }.block(Duration.ofSeconds(5))
    }

    private fun principalOf(exchange: ServerWebExchange): String? =
        exchange.getPrincipal<Principal>().map(Principal::getName).block()

    /** `PIP-28`: a request CoSec treats as anonymous carries none of CoSec's principals, on any dispatch. */
    @Test
    fun `the second route does not see the first one's caller as its principal`() {
        val seen = mutableListOf<String?>()
        filter.filter(orders()) { first ->
            principalOf(first).assert().isEqualTo("alice")
            val fallback = Mono.defer {
                fallBack(first) { routed ->
                    seen += principalOf(routed)
                    Mono.empty()
                }
            }
            // Twice: a Retry repeats the fallback from the exchange of the first route, which still has alice.
            fallback.then(fallback)
        }.block(Duration.ofSeconds(5))
        seen.assert().isEqualTo(listOf(null, null))
    }

    @Test
    fun `the second route sees another layer's principal, as it was`() {
        var seen: String? = null
        filter.filter(orders()) { first ->
            val ofAFilter = first.mutate().principal(Mono.just(Principal { "container-user" })).build()
            fallBack(ofAFilter) { routed ->
                seen = principalOf(routed)
                Mono.empty()
            }
        }.block(Duration.ofSeconds(5))
        seen.assert().isEqualTo("container-user")
    }
}
