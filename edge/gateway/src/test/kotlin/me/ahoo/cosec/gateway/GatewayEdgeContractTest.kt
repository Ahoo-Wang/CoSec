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
import me.ahoo.cosec.api.context.ForwardedIdentity
import me.ahoo.cosec.api.context.SecurityContext
import me.ahoo.cosec.api.context.SecurityScope
import me.ahoo.cosec.api.principal.CoSecPrincipal
import me.ahoo.cosec.document.identity.IdentityCodec
import me.ahoo.cosec.engine.CompiledDocument
import me.ahoo.cosec.engine.Engine
import me.ahoo.cosec.engine.EngineRequest
import me.ahoo.cosec.engine.Evaluation
import me.ahoo.cosec.engine.SnapshotView
import me.ahoo.cosec.engine.TraceLevel
import me.ahoo.cosec.model.AppId
import me.ahoo.cosec.model.BindingId
import me.ahoo.cosec.model.Memberships
import me.ahoo.cosec.model.PolicyId
import me.ahoo.cosec.model.PrincipalId
import me.ahoo.cosec.model.RoleId
import me.ahoo.cosec.model.SpaceId
import me.ahoo.cosec.model.TenantId
import me.ahoo.cosec.model.decision.BindingRef
import me.ahoo.cosec.model.decision.Decision
import me.ahoo.cosec.model.decision.DocumentKind
import me.ahoo.cosec.model.decision.Obligation
import me.ahoo.cosec.model.decision.RateLimitSpec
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
import me.ahoo.cosec.spi.ratelimit.RateLimitResult
import me.ahoo.cosec.spi.ratelimit.RateLimiter
import me.ahoo.cosec.webflux.ReactiveSecurityContexts.securityContextOrNull
import me.ahoo.cosec.webflux.ServerWebExchanges.requireSecurityContext
import me.ahoo.cosec.webflux.ServerWebExchanges.securityContextOrNull
import me.ahoo.test.asserts.assert
import org.junit.jupiter.api.Test
import org.springframework.cloud.client.DefaultServiceInstance
import org.springframework.cloud.client.ServiceInstance
import org.springframework.cloud.client.loadbalancer.DefaultResponse
import org.springframework.cloud.client.loadbalancer.LoadBalancerClientsProperties
import org.springframework.cloud.client.loadbalancer.Request
import org.springframework.cloud.client.loadbalancer.RequestData
import org.springframework.cloud.client.loadbalancer.RequestDataContext
import org.springframework.cloud.client.loadbalancer.Response
import org.springframework.cloud.gateway.config.GatewayLoadBalancerProperties
import org.springframework.cloud.gateway.filter.GatewayFilterChain
import org.springframework.cloud.gateway.filter.GlobalFilter
import org.springframework.cloud.gateway.filter.ReactiveLoadBalancerClientFilter
import org.springframework.cloud.gateway.filter.RouteToRequestUrlFilter
import org.springframework.cloud.gateway.filter.factory.AbstractGatewayFilterFactory.NameConfig
import org.springframework.cloud.gateway.filter.factory.AbstractNameValueGatewayFilterFactory.NameValueConfig
import org.springframework.cloud.gateway.filter.factory.AddRequestHeaderGatewayFilterFactory
import org.springframework.cloud.gateway.filter.factory.RemoveRequestHeaderGatewayFilterFactory
import org.springframework.cloud.gateway.filter.factory.SetRequestHeaderGatewayFilterFactory
import org.springframework.cloud.gateway.filter.headers.HttpHeadersFilter
import org.springframework.cloud.gateway.route.Route
import org.springframework.cloud.gateway.support.ServerWebExchangeUtils.GATEWAY_REQUEST_URL_ATTR
import org.springframework.cloud.gateway.support.ServerWebExchangeUtils.GATEWAY_ROUTE_ATTR
import org.springframework.cloud.loadbalancer.core.ReactorServiceInstanceLoadBalancer
import org.springframework.cloud.loadbalancer.support.LoadBalancerClientFactory
import org.springframework.core.Ordered
import org.springframework.core.annotation.AnnotationAwareOrderComparator
import org.springframework.http.HttpCookie
import org.springframework.http.HttpHeaders
import org.springframework.http.HttpMethod
import org.springframework.mock.http.server.reactive.MockServerHttpRequest
import org.springframework.mock.web.server.MockServerWebExchange
import org.springframework.web.server.ServerWebExchange
import reactor.core.publisher.Mono
import java.net.URI
import java.security.Principal
import java.time.Duration
import java.time.Instant
import java.util.concurrent.CompletableFuture
import java.util.concurrent.atomic.AtomicInteger

/**
 * Edge contracts of `cosec-gateway`:
 * 1. Identity stripping and authorization run strictly before Spring Cloud Gateway routing and load balancing,
 *    short-circuiting 401, 403 and 429 responses before any downstream filter or load balancer executes.
 * 2. Permitted requests bind the verified [SecurityContext] in memory on [ServerWebExchange.getAttributes], surviving
 *    `exchange.mutate()...build()` and reaching Spring Cloud's [RequestData] inside [ReactiveLoadBalancerClientFilter].
 * 3. Client-supplied `CoSec-Identity` and credentials are stripped; verified `CoSec-Identity` forwarding covers
 *    `lb://`, `lb:http://`, `lb:https://`, `lb:ws://`, `lb:wss://` and explicit `cosec-identity: true` routes,
 *    survives load-balancer URI rewrites, and defeats downstream header spoofing at [IdentityHeadersFilter].
 */
class GatewayEdgeContractTest {
    private object Views : SnapshotViews {
        override fun peek(key: ViewKey): SnapshotView = SnapshotView(
            CompiledDocument.platform(emptyList(), emptyList()),
            null,
            key.tenant?.let { CompiledDocument.tenant(it, emptyList(), emptyList()) },
        )

        override fun load(key: ViewKey): CompletableFuture<SnapshotView> = CompletableFuture.completedFuture(peek(key))
    }

    private val permitRef = StatementRef.Policy(
        PolicyId("p-allow"),
        0,
        "allow",
        BindingRef.Bound(BindingId("b-allow"), DocumentKind.PLATFORM),
    )

    private val denyRef = StatementRef.Policy(
        PolicyId("p-deny"),
        0,
        "deny",
        BindingRef.Bound(BindingId("b-deny"), DocumentKind.PLATFORM),
    )

    private fun engineOf(decision: Decision): Engine = object : Engine {
        override fun evaluate(request: EngineRequest, snapshot: SnapshotView, trace: TraceLevel): Evaluation =
            Evaluation(decision, null)
    }

    private val permitEngine = engineOf(Decision.Permit(permitRef))
    private val implicitDenyEngine = engineOf(Decision.Deny(null))
    private val explicitDenyEngine = engineOf(Decision.Deny(denyRef))
    private val rateLimitedEngine = engineOf(
        Decision.Permit(
            permitRef,
            listOf(Obligation.RateLimit("rl-1", "k:alice", RateLimitSpec(1.0), false)),
        ),
    )

    private val alice = Authenticator {
        AuthnResult.Authenticated(
            AuthenticatedPrincipal(
                PrincipalId("alice"),
                TenantId("acme"),
                MembershipSource.Claims(
                    Memberships(
                        Memberships.Source.CLAIMS,
                        mapOf(SpaceId.DEFAULT to setOf(RoleId("admin"))),
                        emptyList(),
                    ),
                ),
                mapOf("tier" to "gold"),
                Identity.Credential(
                    Identity.Method.JWT,
                    Identity.Credential.Kind.PERSON,
                    "t-1",
                    Instant.now().plusSeconds(3600),
                ),
                breakGlass = true,
                issuedAt = null,
                apiKeyCredential = false,
                app = AppId("shop"),
                session = null,
            ),
            Identity.Method("token"),
        )
    }

    private val anonymous = Authenticator { AuthnResult.Anonymous }

    private fun pipeline(
        authenticator: Authenticator = alice,
        engine: Engine = permitEngine,
        issuer: IdentityIssuer? = IdentityIssuer(),
        rateLimiter: RateLimiter? = null,
    ): Pipeline = Pipeline.builder(authenticator, SuspendingSnapshotSource(Views))
        .engine(engine)
        .apply {
            issuer?.let(::identity)
            rateLimiter?.let(::rateLimiter)
        }
        .build()

    private fun route(uri: String, identity: Any? = null): Route =
        Route.async().id("orders").uri(URI.create(uri)).predicate { true }.apply {
            identity?.let { metadata(PipelineGatewayFilter.IDENTITY_METADATA, it) }
        }.build()

    private fun loadBalancerFilter(
        loadBalancer: ReactorServiceInstanceLoadBalancer,
    ): ReactiveLoadBalancerClientFilter {
        val factory = object : LoadBalancerClientFactory(LoadBalancerClientsProperties()) {
            override fun <T : Any> getInstance(name: String, type: Class<T>): T? =
                if (type.isInstance(loadBalancer)) type.cast(loadBalancer) else null

            override fun <T : Any> getInstances(name: String, type: Class<T>): Map<String, T> = emptyMap()
        }
        return ReactiveLoadBalancerClientFilter(factory, GatewayLoadBalancerProperties())
    }

    private fun executeChain(
        filters: List<GlobalFilter>,
        exchange: ServerWebExchange,
        terminal: (ServerWebExchange) -> Mono<Void> = { Mono.empty() },
    ) {
        val ordered = filters.toMutableList()
        AnnotationAwareOrderComparator.sort(ordered)
        fun chainAt(index: Int): GatewayFilterChain = GatewayFilterChain { current ->
            if (index >= ordered.size) terminal(current) else ordered[index].filter(current, chainAt(index + 1))
        }
        chainAt(0).filter(exchange).block(Duration.ofSeconds(5))
    }

    private fun orderedFilter(
        order: Int,
        action: (ServerWebExchange, GatewayFilterChain) -> Mono<Void>,
    ): GlobalFilter = object : GlobalFilter, Ordered {
        override fun filter(exchange: ServerWebExchange, chain: GatewayFilterChain): Mono<Void> =
            action(exchange, chain)

        override fun getOrder(): Int = order
    }

    private fun spoofingFilters(): List<Pair<String, GlobalFilter>> {
        val afterLb = ReactiveLoadBalancerClientFilter.LOAD_BALANCER_CLIENT_FILTER_ORDER + 10
        val setFilter = SetRequestHeaderGatewayFilterFactory()
            .apply(NameValueConfig().setName(IdentityCodec.HEADER).setValue("spoofed-set"))
        val addFilter = AddRequestHeaderGatewayFilterFactory()
            .apply(NameValueConfig().setName("cosec-identity").setValue("spoofed-add"))
        val removeFilter = RemoveRequestHeaderGatewayFilterFactory()
            .apply(NameConfig().apply { setName(IdentityCodec.HEADER) })
        return listOf(
            "SetRequestHeader overwrite" to orderedFilter(afterLb, setFilter::filter),
            "AddRequestHeader append mixed-case" to orderedFilter(afterLb, addFilter::filter),
            "RemoveRequestHeader strip" to orderedFilter(afterLb, removeFilter::filter),
        )
    }

    private class CapturingLoadBalancer(
        private val instance: ServiceInstance = DefaultServiceInstance(
            "orders-1",
            "orders",
            "10.0.1.42",
            8080,
            false,
        ),
    ) : ReactorServiceInstanceLoadBalancer {
        val invocations = AtomicInteger(0)
        var capturedRequest: Request<*>? = null

        override fun choose(request: Request<*>): Mono<Response<ServiceInstance>> {
            invocations.incrementAndGet()
            capturedRequest = request
            return Mono.just(DefaultResponse(instance))
        }
    }

    @Test
    fun `filter orders place identity strip and authorization strictly before routing and load balancing`() {
        val strip = IdentityStripFilter()
        val auth = PipelineGatewayFilter(pipeline())
        val routeToUrl = RouteToRequestUrlFilter()
        val loadBalancer = loadBalancerFilter(CapturingLoadBalancer())
        val customDownstream = orderedFilter(
            ReactiveLoadBalancerClientFilter.LOAD_BALANCER_CLIENT_FILTER_ORDER + 50,
        ) { exchange, chain -> chain.filter(exchange) }

        IdentityStripFilter.ORDER.assert().isEqualTo(Ordered.HIGHEST_PRECEDENCE)
        strip.order.assert().isEqualTo(IdentityStripFilter.ORDER)
        PipelineGatewayFilter.AUTHORIZATION_GATEWAY_FILTER_ORDER.assert().isEqualTo(Ordered.HIGHEST_PRECEDENCE + 10)
        auth.order.assert().isEqualTo(PipelineGatewayFilter.AUTHORIZATION_GATEWAY_FILTER_ORDER)
        RouteToRequestUrlFilter.ROUTE_TO_URL_FILTER_ORDER.assert().isEqualTo(10000)
        ReactiveLoadBalancerClientFilter.LOAD_BALANCER_CLIENT_FILTER_ORDER.assert().isEqualTo(10150)

        strip.order.assert().isLessThan(auth.order)
        auth.order.assert().isLessThan(routeToUrl.order)
        auth.order.assert().isLessThan(loadBalancer.order)
        routeToUrl.order.assert().isLessThan(loadBalancer.order)

        val unsorted = mutableListOf<GlobalFilter>(customDownstream, loadBalancer, routeToUrl, auth, strip)
        AnnotationAwareOrderComparator.sort(unsorted)
        unsorted.assert().containsExactly(strip, auth, routeToUrl, loadBalancer, customDownstream)
    }

    @Test
    fun `401, 403 and 429 outcomes short-circuit before routing, load balancer or custom filters`() {
        data class Case(
            val label: String,
            val expectedStatus: Int,
            val pipeline: Pipeline,
            val expectRetryAfter: Boolean = false,
        )

        val rejectingLimiter = RateLimiter { _, _, _ -> RateLimitResult(false, 1, 0, Duration.ofSeconds(30)) }
        val expiredToken = Authenticator { AuthnResult.Rejected(AuthnResult.RejectReason.TOKEN_EXPIRED) }

        val cases = listOf(
            Case("401 anonymous", 401, pipeline(anonymous, implicitDenyEngine)),
            Case("401 expired token", 401, pipeline(expiredToken, implicitDenyEngine)),
            Case("403 forbidden", 403, pipeline(alice, explicitDenyEngine)),
            Case("429 rate-limited", 429, pipeline(alice, rateLimitedEngine, rateLimiter = rejectingLimiter), true),
        )

        for (case in cases) {
            val lb = CapturingLoadBalancer()
            val downstreamCalls = AtomicInteger(0)
            val customFilter = orderedFilter(PipelineGatewayFilter.AUTHORIZATION_GATEWAY_FILTER_ORDER + 1) { ex, ch ->
                downstreamCalls.incrementAndGet()
                ch.filter(ex)
            }

            val exchange = MockServerWebExchange.from(
                MockServerHttpRequest.get("/orders")
                    .header(IdentityCodec.HEADER, "forged-client-identity")
                    .header(HttpHeaders.AUTHORIZATION, "Bearer secret"),
            )
            exchange.attributes[GATEWAY_ROUTE_ATTR] = route("lb://orders")

            executeChain(
                listOf(
                    IdentityStripFilter(),
                    PipelineGatewayFilter(case.pipeline),
                    customFilter,
                    RouteToRequestUrlFilter(),
                    loadBalancerFilter(lb),
                ),
                exchange,
            ) {
                downstreamCalls.incrementAndGet()
                Mono.empty()
            }

            exchange.response.statusCode?.value().assert().describedAs(case.label).isEqualTo(case.expectedStatus)
            if (case.expectRetryAfter) {
                exchange.response.headers.getFirst(HttpHeaders.RETRY_AFTER).assert()
                    .describedAs(case.label).isEqualTo("30")
            }
            lb.invocations.get().assert().describedAs("${case.label} loadBalancer invocations").isEqualTo(0)
            downstreamCalls.get().assert().describedAs("${case.label} downstream calls").isEqualTo(0)
            exchange.getAttribute<URI>(GATEWAY_REQUEST_URL_ATTR).assert()
                .describedAs("${case.label} routed URI").isNull()
            exchange.securityContextOrNull().assert().describedAs("${case.label} SecurityContext").isNull()
            exchange.attributes[SecurityContext.KEY].assert()
                .describedAs("${case.label} SecurityContext attribute").isNull()
            exchange.attributes[IdentityHeadersFilter.FORWARDED_ATTRIBUTE].assert()
                .describedAs("${case.label} forwarded identity attribute").isNull()
        }
    }

    @Test
    fun `permitted request propagates verified SecurityContext in memory across exchange mutations and RequestData`() {
        val lb = CapturingLoadBalancer()
        var filterCtx: SecurityContext? = null
        var mutatedCtx: SecurityContext? = null
        var reactorCtx: SecurityContext? = null
        var exchangePrincipal: Principal? = null
        var directRequestDataCtx: SecurityContext? = null

        val downstreamObserver = orderedFilter(
            PipelineGatewayFilter.AUTHORIZATION_GATEWAY_FILTER_ORDER + 100,
        ) { exchange, chain ->
            filterCtx = exchange.securityContextOrNull()
            exchange.requireSecurityContext().assert().isSameAs(filterCtx)
            val mutated = exchange.mutate().request { it.header("X-Downstream", "1") }.build()
            mutatedCtx = mutated.securityContextOrNull()
            directRequestDataCtx = RequestData(mutated.request, mutated.attributes).attributes.securityContextOrNull()
            Mono.deferContextual { ctx ->
                reactorCtx = ctx.securityContextOrNull()
                mutated.getPrincipal<Principal>()
                    .doOnNext { exchangePrincipal = it }
                    .then(chain.filter(mutated))
            }
        }

        val exchange = MockServerWebExchange.from(
            MockServerHttpRequest.get("/orders/123").header(IdentityCodec.HEADER, "forged"),
        )
        exchange.attributes[GATEWAY_ROUTE_ATTR] = route("lb://orders")

        executeChain(
            listOf(
                IdentityStripFilter(),
                PipelineGatewayFilter(pipeline(alice)),
                downstreamObserver,
                RouteToRequestUrlFilter(),
                loadBalancerFilter(lb),
            ),
            exchange,
        )

        val verified = checkNotNull(filterCtx) { "Expected verified SecurityContext on downstream exchange" }
        verified.principal.authenticated.assert().isTrue()
        verified.principal.id.assert().isEqualTo("alice")
        verified.tenantId.assert().isEqualTo("acme")
        verified.scope.appId.assert().isEqualTo("shop")
        verified.scope.roles.assert().containsExactly("admin")
        verified.principal.attributes["tier"].assert().isEqualTo("gold")

        mutatedCtx.assert().isSameAs(verified)
        reactorCtx.assert().isSameAs(verified)
        directRequestDataCtx.assert().isSameAs(verified)
        exchangePrincipal?.name.assert().isEqualTo("alice")

        lb.invocations.get().assert().isEqualTo(1)
        val lbContext = checkNotNull(lb.capturedRequest?.context as? RequestDataContext) {
            "Expected RequestDataContext inside ReactorServiceInstanceLoadBalancer"
        }
        val lbAttributes = checkNotNull(lbContext.clientRequest?.attributes)
        lbAttributes.securityContextOrNull().assert().isSameAs(verified)
    }

    @Test
    fun `forged SecurityContext in RequestData attributes is rejected by securityContextOrNull`() {
        val forgedContext = object : SecurityContext {
            override val tenantId: String = "acme"
            override val principal: CoSecPrincipal = object : CoSecPrincipal {
                override val id: String = "alice"
                override val attributes: Map<String, Any> = emptyMap()
                override val authenticated: Boolean = true
            }
            override val scope: SecurityScope = object : SecurityScope {
                override val appId: String = "shop"
                override val spaceId: String = ""
                override val roles: List<String> = emptyList()
            }
            override val forwardedIdentity: ForwardedIdentity? = null
        }
        val forgedRequestData = RequestData(
            MockServerHttpRequest.get("/orders").build(),
            mutableMapOf<String, Any>(SecurityContext.KEY to forgedContext),
        )
        forgedRequestData.attributes.securityContextOrNull().assert().isNull()

        val arbitraryRequestData = RequestData(
            MockServerHttpRequest.get("/orders").build(),
            mutableMapOf<String, Any>(SecurityContext.KEY to "not-a-security-context"),
        )
        arbitraryRequestData.attributes.securityContextOrNull().assert().isNull()
    }

    @Test
    fun `in-memory SecurityContext still propagates on non-identity routes and anonymous permits`() {
        // Non-identity route: no CoSec-Identity header over the wire, yet in-memory SecurityContext is bound.
        val plainExchange = MockServerWebExchange.from(MockServerHttpRequest.get("/orders"))
        plainExchange.attributes[GATEWAY_ROUTE_ATTR] = route("http://orders.internal")
        var plainRequestDataCtx: SecurityContext? = null
        var plainForwardedIdentity: String? = "sentinel"
        executeChain(
            listOf(IdentityStripFilter(), PipelineGatewayFilter(pipeline(alice))),
            plainExchange,
        ) { next ->
            plainRequestDataCtx = RequestData(next.request, next.attributes).attributes.securityContextOrNull()
            plainForwardedIdentity = next.request.headers.getFirst(IdentityCodec.HEADER)
            Mono.empty()
        }
        plainRequestDataCtx!!.principal.id.assert().isEqualTo("alice")
        plainRequestDataCtx!!.tenantId.assert().isEqualTo("acme")
        plainForwardedIdentity.assert().isNull()

        // Anonymous permit: SecurityContext is bound with authenticated=false, while Spring Principal stays absent.
        val anonExchange = MockServerWebExchange.from(MockServerHttpRequest.get("/public"))
        anonExchange.attributes[GATEWAY_ROUTE_ATTR] = route("lb://orders")
        var anonCtx: SecurityContext? = null
        var anonRequestDataCtx: SecurityContext? = null
        var anonPrincipalPresent = false
        executeChain(
            listOf(IdentityStripFilter(), PipelineGatewayFilter(pipeline(anonymous))),
            anonExchange,
        ) { next ->
            anonCtx = next.securityContextOrNull()
            anonRequestDataCtx = RequestData(next.request, next.attributes).attributes.securityContextOrNull()
            next.getPrincipal<Principal>()
                .doOnNext { anonPrincipalPresent = true }
                .then()
        }
        anonCtx!!.principal.authenticated.assert().isFalse()
        anonRequestDataCtx.assert().isSameAs(anonCtx)
        anonPrincipalPresent.assert().isFalse()
    }

    @Test
    fun `CoSec-Identity forwarding covers lb schemes and explicit metadata while stripping credentials and rejecting non-lb routes`() {
        val filter = PipelineGatewayFilter(pipeline(alice))
        val strip = IdentityStripFilter()

        fun sendThrough(route: Route): ServerWebExchange {
            val exchange = MockServerWebExchange.from(
                MockServerHttpRequest.method(HttpMethod.GET, URI.create("/orders?page=2&authorization=secret-q"))
                    .header("cosec-identity", "forged-lower")
                    .header(IdentityCodec.HEADER, "forged-canonical")
                    .header(HttpHeaders.AUTHORIZATION, "Bearer secret-jwt")
                    .header("X-API-Key", "secret-api-key")
                    .cookie(HttpCookie("authorization", "secret-cookie"), HttpCookie("theme", "dark")),
            )
            exchange.attributes[GATEWAY_ROUTE_ATTR] = route
            var forwarded: ServerWebExchange? = null
            executeChain(listOf(strip, filter), exchange) { next ->
                forwarded = next
                Mono.empty()
            }
            return checkNotNull(forwarded)
        }

        val forwardingRoutes = listOf(
            route("lb://orders"),
            route("lb:http://orders"),
            route("lb:https://orders"),
            route("lb:ws://orders"),
            route("lb:wss://orders"),
            route("http://orders.internal", identity = true),
            route("https://partner.example", identity = "true"),
        )

        for (target in forwardingRoutes) {
            val forwarded = sendThrough(target)
            val headers = forwarded.request.headers
            val rawIdentity = headers.getFirst(IdentityCodec.HEADER)
            val decoded = IdentityCodec.decode(checkNotNull(rawIdentity) { "Expected identity on ${target.uri}" })
            decoded.subject.assert().describedAs("${target.uri}").isEqualTo("alice")
            decoded.tenant.assert().describedAs("${target.uri}").isEqualTo("acme")
            headers[IdentityCodec.HEADER].assert().describedAs("${target.uri}").hasSize(1)
            headers[HttpHeaders.AUTHORIZATION].assert().describedAs("${target.uri}").isNull()
            headers["X-API-Key"].assert().describedAs("${target.uri}").isNull()
            forwarded.request.uri.rawQuery.assert().describedAs("${target.uri}").isEqualTo("page=2")
            forwarded.request.cookies["authorization"].assert().describedAs("${target.uri}").isNull()
            forwarded.request.cookies.getFirst("theme")?.value.assert().describedAs("${target.uri}").isEqualTo("dark")
        }

        // Plain HTTP/HTTPS without opt-in, explicit opt-out, and uppercase LB schemes (not load-balanced by SCG's
        // case-sensitive `"lb".equals(...)` check) must never receive CoSec-Identity or client credentials.
        val nonForwardingRoutes = listOf(
            route("http://orders.internal"),
            route("https://partner.example"),
            route("lb://orders", identity = false),
            route("lb:http://orders", identity = false),
            route("lb:https://orders", identity = "false"),
            route("lb://orders", identity = "TRUE"),
            route("LB://orders"),
            route("LB:http://orders"),
            route("Lb:https://orders"),
        )

        for (target in nonForwardingRoutes) {
            val forwarded = sendThrough(target)
            val headers = forwarded.request.headers
            headers.containsHeader(IdentityCodec.HEADER).assert().describedAs("${target.uri}").isFalse()
            headers[HttpHeaders.AUTHORIZATION].assert().describedAs("${target.uri}").isNull()
            headers["X-API-Key"].assert().describedAs("${target.uri}").isNull()
            forwarded.request.uri.rawQuery.assert().describedAs("${target.uri}").isEqualTo("page=2")
            forwarded.request.cookies["authorization"].assert().describedAs("${target.uri}").isNull()
            forwarded.attributes[IdentityHeadersFilter.FORWARDED_ATTRIBUTE].assert()
                .describedAs("${target.uri}").isNull()
        }
    }

    @Test
    fun `verified CoSec-Identity survives downstream URI rewrite and defeats spoofing on load-balanced routes`() {
        val lastHop = IdentityHeadersFilter()
        val loadBalancedTargets = listOf(
            "lb://orders" to DefaultServiceInstance("orders-1", "orders", "10.0.1.42", 8080, false),
            "lb:http://orders" to DefaultServiceInstance("orders-1", "orders", "10.0.1.42", 8080, false),
            "lb:https://orders" to DefaultServiceInstance("orders-2", "orders", "10.0.1.43", 8443, true),
        )

        for ((routeUri, instance) in loadBalancedTargets) {
            for ((tamperName, tamperFilter) in spoofingFilters()) {
                val lb = CapturingLoadBalancer(instance)
                val exchange = MockServerWebExchange.from(
                    MockServerHttpRequest.method(HttpMethod.GET, URI.create("/orders/42?authorization=q&keep=1"))
                        .header(IdentityCodec.HEADER, "forged-by-client")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer secret")
                        .header("X-API-Key", "secret-key")
                        .cookie(HttpCookie("authorization", "c"), HttpCookie("sid", "42")),
                )
                exchange.attributes[GATEWAY_ROUTE_ATTR] = route(routeUri)

                var routedExchange: ServerWebExchange? = null
                executeChain(
                    listOf(
                        IdentityStripFilter(),
                        PipelineGatewayFilter(pipeline(alice)),
                        RouteToRequestUrlFilter(),
                        loadBalancerFilter(lb),
                        tamperFilter,
                    ),
                    exchange,
                ) { next ->
                    routedExchange = next
                    Mono.empty()
                }

                val routed = checkNotNull(routedExchange)
                val rewrittenUri = checkNotNull(routed.getAttribute<URI>(GATEWAY_REQUEST_URL_ATTR))
                val label = "$routeUri [$tamperName]"
                rewrittenUri.host.assert().describedAs(label).isEqualTo(instance.host)
                rewrittenUri.port.assert().describedAs(label).isEqualTo(instance.port)
                rewrittenUri.rawQuery.assert().describedAs(label).isEqualTo("keep=1")

                val outbound = HttpHeadersFilter.filterRequest(listOf(lastHop), routed)
                outbound[IdentityCodec.HEADER].assert().describedAs(label).hasSize(1)
                val decoded = IdentityCodec.decode(outbound.getFirst(IdentityCodec.HEADER)!!)
                decoded.subject.assert().describedAs(label).isEqualTo("alice")
                decoded.tenant.assert().describedAs(label).isEqualTo("acme")
                outbound[HttpHeaders.AUTHORIZATION].assert().describedAs(label).isNull()
                outbound["X-API-Key"].assert().describedAs(label).isNull()
            }
        }
    }

    @Test
    fun `downstream spoofing on non-identity routes is stripped at IdentityHeadersFilter`() {
        val lastHop = IdentityHeadersFilter()
        val injector = spoofingFilters().first().second
        val blockedRoutes = listOf(
            route("http://orders.internal"),
            route("lb:http://orders", identity = false),
        )
        for (blocked in blockedRoutes) {
            val exchange = MockServerWebExchange.from(
                MockServerHttpRequest.get("/orders").header(IdentityCodec.HEADER, "forged-by-client"),
            )
            exchange.attributes[GATEWAY_ROUTE_ATTR] = blocked
            var routedExchange: ServerWebExchange? = null
            executeChain(
                listOf(
                    IdentityStripFilter(),
                    PipelineGatewayFilter(pipeline(alice)),
                    RouteToRequestUrlFilter(),
                    loadBalancerFilter(CapturingLoadBalancer()),
                    injector,
                ),
                exchange,
            ) { next ->
                routedExchange = next
                Mono.empty()
            }
            val outbound = HttpHeadersFilter.filterRequest(listOf(lastHop), routedExchange!!)
            outbound.containsHeader(IdentityCodec.HEADER).assert().describedAs("${blocked.uri}").isFalse()
        }
    }
}
