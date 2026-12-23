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

import kotlinx.coroutines.runBlocking
import me.ahoo.cosec.annotations.ExperimentalCoSecApi
import me.ahoo.cosec.annotations.InternalCoSecApi
import me.ahoo.cosec.api.audit.AuditRequest
import me.ahoo.cosec.api.context.SecurityContext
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
import me.ahoo.cosec.model.TenantId
import me.ahoo.cosec.model.decision.BindingRef
import me.ahoo.cosec.model.decision.Decision
import me.ahoo.cosec.model.decision.DocumentKind
import me.ahoo.cosec.model.decision.StatementRef
import me.ahoo.cosec.model.scope.HostScope
import me.ahoo.cosec.runtime.AuthorizationChecker
import me.ahoo.cosec.runtime.Pipeline
import me.ahoo.cosec.runtime.PipelineOptions
import me.ahoo.cosec.runtime.identity.IdentityIssuer
import me.ahoo.cosec.runtime.snapshot.SnapshotViews
import me.ahoo.cosec.runtime.snapshot.SuspendingSnapshotSource
import me.ahoo.cosec.runtime.snapshot.ViewKey
import me.ahoo.cosec.spi.authn.AuthenticatedPrincipal
import me.ahoo.cosec.spi.authn.Authenticator
import me.ahoo.cosec.spi.authn.AuthnResult
import me.ahoo.cosec.spi.authn.MembershipSource
import me.ahoo.cosec.spi.identity.Identity
import me.ahoo.cosec.webflux.ServerWebExchanges.securityContextOrNull
import me.ahoo.cosec.webflux.checkMono
import me.ahoo.test.asserts.assert
import org.junit.jupiter.api.Test
import org.springframework.cloud.gateway.route.Route
import org.springframework.cloud.gateway.support.ServerWebExchangeUtils.GATEWAY_ROUTE_ATTR
import org.springframework.http.HttpCookie
import org.springframework.http.HttpHeaders
import org.springframework.http.HttpMethod
import org.springframework.http.server.reactive.ServerHttpRequest
import org.springframework.mock.http.server.reactive.MockServerHttpRequest
import org.springframework.mock.web.server.MockServerWebExchange
import reactor.core.publisher.Mono
import java.net.URI
import java.time.Duration
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CopyOnWriteArrayList

/** The gateway bridge: the route id reaches the pipeline, and a permitted request goes downstream with its id. */
class PipelineGatewayFilterTest {
    private object Views : SnapshotViews {
        override fun peek(key: ViewKey): SnapshotView = SnapshotView(
            CompiledDocument.platform(emptyList(), emptyList()),
            null,
            key.tenant?.let { CompiledDocument.tenant(it, emptyList(), emptyList()) },
        )

        override fun load(key: ViewKey): CompletableFuture<SnapshotView> = CompletableFuture.completedFuture(peek(key))
    }

    @Test
    fun aPermitGoesDownstreamWithItsRequestIdAndTheRouteReachesThePipeline() {
        val engine = object : Engine {
            override fun evaluate(request: EngineRequest, snapshot: SnapshotView, trace: TraceLevel): Evaluation {
                return Evaluation(
                    Decision.Permit(
                        StatementRef.Policy(
                            PolicyId("p"),
                            0,
                            "s",
                            BindingRef.Bound(BindingId("g"), DocumentKind.PLATFORM)
                        )
                    ),
                    null,
                )
            }
        }
        val authenticator = Authenticator { AuthnResult.Anonymous }
        val pipeline = Pipeline.builder(authenticator, SuspendingSnapshotSource(Views))
            .engine(engine)
            .build()
        val exchange = MockServerWebExchange.from(
            MockServerHttpRequest.get("/orders").header("CoSec-Request-Id", "r-1")
        )
        val route = Route.async().id("orders").uri(URI.create("http://orders")).predicate { true }.build()
        exchange.attributes[GATEWAY_ROUTE_ATTR] = route
        var downstream: List<String>? = null
        PipelineGatewayFilter(pipeline).filter(exchange) { next ->
            downstream = next.request.headers["CoSec-Request-Id"]
            Mono.empty()
        }.block(Duration.ofSeconds(5))
        downstream.assert().isEqualTo(listOf("r-1"))
        // An id the pipeline does not accept is replaced, and the backend sees only the replacement.
        val forged = MockServerWebExchange.from(MockServerHttpRequest.get("/orders").header("CoSec-Request-Id", "a b"))
        PipelineGatewayFilter(pipeline).filter(forged) { next ->
            downstream = next.request.headers["CoSec-Request-Id"]
            Mono.empty()
        }.block(Duration.ofSeconds(5))
        downstream!!.single().assert().isNotEqualTo("a b")
        PipelineGatewayFilterProbe.read(PipelineGatewayFilter(pipeline), exchange).assert().isEqualTo("orders")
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

    /** What alice's token declares: the app of the request, in the tests about apps. */
    private var credentialApp: String? = null

    private val alice = Authenticator {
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
                app = credentialApp?.let(::AppId),
                session = null,
            ),
            Identity.Method("token"),
        )
    }

    private fun pipeline(
        authenticator: Authenticator,
        issuer: IdentityIssuer?,
        options: PipelineOptions = PipelineOptions(),
        engine: Engine = permit,
    ) = Pipeline.builder(authenticator, SuspendingSnapshotSource(Views))
        .engine(engine)
        .apply { issuer?.let(::identity) }
        .options(options)
        .build()

    private fun route(uri: String, identity: Any? = null, app: Any? = null): Route =
        Route.async().id("r").uri(URI.create(uri)).predicate { true }.apply {
            identity?.let { metadata(PipelineGatewayFilter.IDENTITY_METADATA, it) }
            app?.let { metadata(PipelineGatewayFilter.APP_METADATA, it) }
        }.build()

    private val lb = route("lb://orders")

    /** A GET of [uri] as written: `MockServerHttpRequest.get` would encode its escapes again. */
    private fun get(uri: String) = MockServerHttpRequest.method(HttpMethod.GET, URI.create(uri))

    /** What the backend receives of [request] through [filter], on [route]. */
    private fun sent(
        filter: PipelineGatewayFilter,
        request: MockServerHttpRequest.BaseBuilder<*>,
        route: Route? = lb,
    ): ServerHttpRequest {
        val exchange = MockServerWebExchange.from(request)
        route?.let { exchange.attributes[GATEWAY_ROUTE_ATTR] = it }
        var sent: ServerHttpRequest? = null
        filter.filter(exchange) { next ->
            sent = next.request
            Mono.empty()
        }.block(Duration.ofSeconds(5))
        return sent!!
    }

    private fun forwarded(
        filter: PipelineGatewayFilter,
        request: MockServerHttpRequest.BaseBuilder<*>,
        route: Route? = lb,
    ): HttpHeaders = sent(filter, request, route).headers

    /**
     * R2B-9: what a route decides is computed once per route instance; a refreshed route, a new instance under the same
     * id, is read again: a route that stops receiving the identity stops at once.
     */
    @Test
    fun `a refreshed route under the same id is read again`() {
        val filter = PipelineGatewayFilter(pipeline(alice, IdentityIssuer()))
        val receiving = route("http://orders", identity = true)
        forwarded(filter, MockServerHttpRequest.get("/orders"), receiving).containsHeader(IdentityCodec.HEADER)
            .assert().isTrue()
        forwarded(filter, MockServerHttpRequest.get("/orders"), receiving).containsHeader(IdentityCodec.HEADER)
            .assert().isTrue()
        val refreshed = route("http://orders", identity = false)
        forwarded(filter, MockServerHttpRequest.get("/orders"), refreshed).containsHeader(IdentityCodec.HEADER)
            .assert().isFalse()
    }

    @Test
    fun `a client's identity never reaches a backend, whatever the pipeline forwards`() {
        val forged = { MockServerHttpRequest.get("/orders").header(IdentityCodec.HEADER, "forged") }
        // Even a pipeline that forwards nothing: the filter strips the header before anything reads it.
        forwarded(PipelineGatewayFilter(pipeline(alice, null)), forged())[IdentityCodec.HEADER].assert().isNull()
        forwarded(
            PipelineGatewayFilter(pipeline(Authenticator { AuthnResult.Anonymous }, IdentityIssuer())),
            forged()
        )[IdentityCodec.HEADER].assert().isNull()
        val verified = forwarded(PipelineGatewayFilter(pipeline(alice, IdentityIssuer())), forged())
        IdentityCodec.decode(verified.getFirst(IdentityCodec.HEADER)!!).subject.assert().isEqualTo("alice")
        // Without a route (a global filter always has one), nothing marks the request as receiving it.
        forwarded(PipelineGatewayFilter(pipeline(alice, IdentityIssuer())), forged(), null)[IdentityCodec.HEADER]
            .assert().isNull()
    }

    /** `PIP-31`: the method decided is the one the backend runs, so no override header goes on, on any route. */
    @Test
    fun `a method override header never reaches a backend, in any letter case, on any route`() {
        val filter = PipelineGatewayFilter(pipeline(alice, IdentityIssuer()))
        val overriding = {
            MockServerHttpRequest.post("/orders")
                .header("X-HTTP-Method-Override", "DELETE")
                .header("x-http-method", "DELETE")
                .header("X-METHOD-OVERRIDE", "DELETE")
                .header("X-Other", "kept")
        }
        for (route in listOf(
            route("lb://orders"),
            route("https://partner.example"),
            route("lb://orders", identity = false)
        )) {
            val headers = forwarded(filter, overriding(), route)
            headers["X-HTTP-Method-Override"].assert().isNull()
            headers["X-HTTP-Method"].assert().isNull()
            headers["X-Method-Override"].assert().isNull()
            headers.getFirst("X-Other").assert().isEqualTo("kept")
        }
        // A request that carries none is forwarded as it is, the method of its request line included.
        sent(
            filter,
            MockServerHttpRequest.post("/orders").header("X-Other", "kept")
        ).method.assert().isEqualTo(HttpMethod.POST)
    }

    /** IDN-7, RC1-49: opt-in by scheme; metadata `true` opts any route in, `false` (or anything else) opts out. */
    @Test
    fun `only a load-balanced route, or one marked true, receives the identity`() {
        val filter = PipelineGatewayFilter(pipeline(alice, IdentityIssuer()))
        val request = { MockServerHttpRequest.get("/orders").header(IdentityCodec.HEADER, "forged") }
        fun identityOn(route: Route) = forwarded(filter, request(), route).getFirst(IdentityCodec.HEADER)
            ?.let { IdentityCodec.decode(it).subject }
        identityOn(route("lb://orders")).assert().isEqualTo("alice")
        identityOn(route("lb:ws://orders")).assert().isEqualTo("alice")
        identityOn(route("https://partner.example")).assert().isNull()
        identityOn(route("http://orders.internal")).assert().isNull()
        identityOn(route("https://orders.internal", identity = true)).assert().isEqualTo("alice")
        identityOn(route("https://orders.internal", identity = "true")).assert().isEqualTo("alice")
        identityOn(route("lb://orders", identity = false)).assert().isNull()
        identityOn(route("lb://orders", identity = "false")).assert().isNull()
        identityOn(route("lb://orders", identity = "TRUE")).assert().isNull()
        identityOn(route("lb://orders", identity = "yes")).assert().isNull()
        identityOn(route("LB://orders")).assert().isNull()
    }

    /** IDN-8, RC1-5: no credential goes downstream by default, the API key header under its configured name included. */
    /** R1A-7 (`IDN-8`): a credential the pipeline rejected stays here, though the route permits the anonymous request. */
    @Test
    fun `a rejected credential is not forwarded, even when asked for`() {
        val expired = Authenticator { AuthnResult.Rejected(AuthnResult.RejectReason.TOKEN_EXPIRED) }
        val rejecting = PipelineGatewayFilter(pipeline(expired, IdentityIssuer()), forwardAuthorization = true)
        val refused = sent(
            rejecting,
            get("/orders?page=2&authorization=t")
                .header(HttpHeaders.AUTHORIZATION, "token")
                .header("X-API-Key", "key")
                .header(HttpHeaders.COOKIE, "theme=dark; authorization=c"),
        )
        refused.headers[HttpHeaders.AUTHORIZATION].assert().isNull()
        refused.headers["X-API-Key"].assert().isNull()
        refused.headers[HttpHeaders.COOKIE].assert().isEqualTo(listOf("theme=dark"))
        refused.uri.rawQuery.assert().isEqualTo("page=2")
    }

    @Test
    fun `the caller's credentials stay at the gateway unless asked for, and then go only where the identity goes`() {
        val renamed = PipelineOptions(apiKeyHeader = "X-Service-Key")
        val request = {
            get("/orders?page=2&authorization=t&%61uthorization=u")
                .header(HttpHeaders.AUTHORIZATION, "token")
                .header("X-Service-Key", "key")
                .header("X-API-Key", "other")
                .header(HttpHeaders.COOKIE, "theme=dark; authorization=c", "Authorization=d")
        }
        val stripping = PipelineGatewayFilter(pipeline(alice, IdentityIssuer(), renamed))
        val stripped = sent(stripping, request())
        stripped.headers[HttpHeaders.AUTHORIZATION].assert().isNull()
        stripped.headers["X-Service-Key"].assert().isNull()
        // R1-4: the cookie the pipeline reads a token from goes; a header left with no cookie goes too.
        stripped.headers[HttpHeaders.COOKIE].assert().isEqualTo(listOf("theme=dark"))
        // Not a credential header of this pipeline: it reads keys from the renamed one only.
        stripped.headers["X-API-Key"].assert().isEqualTo(listOf("other"))
        stripped.uri.rawQuery.assert().isEqualTo("page=2")
        stripped.uri.path.assert().isEqualTo("/orders")

        val keeping = PipelineGatewayFilter(pipeline(alice, IdentityIssuer(), renamed), forwardAuthorization = true)
        val kept = sent(keeping, request())
        kept.headers[HttpHeaders.AUTHORIZATION].assert().isEqualTo(listOf("token"))
        kept.headers["X-Service-Key"].assert().isEqualTo(listOf("key"))
        kept.headers[HttpHeaders.COOKIE].assert().isEqualTo(listOf("theme=dark; authorization=c", "Authorization=d"))
        kept.uri.rawQuery.assert().isEqualTo("page=2&authorization=t&%61uthorization=u")
        // A route that does not receive the identity gets none of them either, asked for or not.
        for (route in listOf(route("https://partner.example"), route("lb://orders", identity = false))) {
            val partner = sent(keeping, request(), route)
            partner.headers[HttpHeaders.AUTHORIZATION].assert().isNull()
            partner.headers["X-Service-Key"].assert().isNull()
            partner.headers[HttpHeaders.COOKIE].assert().isEqualTo(listOf("theme=dark"))
            partner.uri.rawQuery.assert().isEqualTo("page=2")
        }
        sent(keeping, request(), route("https://partner.example", identity = true))
            .headers[HttpHeaders.AUTHORIZATION].assert().isEqualTo(listOf("token"))
        // A query without the token is left as it came.
        sent(stripping, get("/orders?q=a%20b")).uri.rawQuery.assert().isEqualTo("q=a%20b")
        sent(stripping, get("/orders?authorization=t")).uri.rawQuery.assert().isNull()
        // Cookies without the token are left as they came; a request with only the token's cookie sends no Cookie.
        sent(stripping, get("/orders").header(HttpHeaders.COOKIE, "a=1;b=2")).headers[HttpHeaders.COOKIE]
            .assert().isEqualTo(listOf("a=1;b=2"))
        sent(stripping, get("/orders").header(HttpHeaders.COOKIE, "authorization=t")).headers
            .containsHeader(HttpHeaders.COOKIE).assert().isFalse()
        // The rest of the URI stays as it came: escapes, a fragment, and characters no builder would accept unencoded.
        val raw = sent(stripping, get("/a%20b%3Ac?x=%E4%B8%AD&authorization=t&y=中#frag")).uri
        raw.rawPath.assert().isEqualTo("/a%20b%3Ac")
        raw.rawQuery.assert().isEqualTo("x=%E4%B8%AD&y=中")
        raw.rawFragment.assert().isEqualTo("frag")
        // An encoded separator (PIP-14), `;` or control character (PIP-30) is not an escape a backend may read either
        // way: 400, and nothing is forwarded. In a path parameter as well, which is forwarded and not decided.
        for (path in listOf("/a%2Fb", "/a%3Bb", "/a%00b", "/a;x%2F..%2Fb/c", "/a;x%5Cb/c", "/a;x=%3B/c")) {
            val refused = MockServerWebExchange.from(get("$path?authorization=t"))
            refused.attributes[GATEWAY_ROUTE_ATTR] = lb
            var forwarded = false
            stripping.filter(refused) {
                forwarded = true
                Mono.empty()
            }.block(Duration.ofSeconds(5))
            forwarded.assert().describedAs(path).isFalse()
            refused.response.statusCode?.value().assert().describedAs(path).isEqualTo(400)
        }
    }

    /**
     * R2-3 of #1194's review: what a later filter, or a `forward:` route's local handler, reads as the request's cookies
     * agrees with the `Cookie` headers handed on: Spring keeps the cookies the server parsed, so without the decorator
     * they would still hold the token. Under each switch value, and on a route that does not receive the identity.
     */
    @Test
    fun `the cookies a later filter reads agree with the headers handed on`() {
        val request = {
            get("/orders").cookie(HttpCookie("authorization", "c"), HttpCookie("theme", "dark"))
        }
        fun cookies(sent: org.springframework.http.server.reactive.ServerHttpRequest) =
            sent.cookies.mapValues { (_, values) -> values.map { it.value } }
        val stripping = PipelineGatewayFilter(pipeline(alice, IdentityIssuer()))
        val stripped = sent(stripping, request())
        cookies(stripped).assert().isEqualTo(mapOf("theme" to listOf("dark")))
        stripped.headers[HttpHeaders.COOKIE].assert().isEqualTo(listOf("theme=dark"))
        val keeping = PipelineGatewayFilter(pipeline(alice, IdentityIssuer()), forwardAuthorization = true)
        cookies(
            sent(keeping, request())
        ).assert().isEqualTo(mapOf("authorization" to listOf("c"), "theme" to listOf("dark")))
        cookies(
            sent(keeping, request(), route("https://partner.example"))
        ).assert().isEqualTo(mapOf("theme" to listOf("dark")))
        // A pair the header rewrite drops whole goes from the cookies too, whatever the server parsed it as.
        val hidden = sent(stripping, get("/orders").cookie(HttpCookie("a", "1, authorization=x"), HttpCookie("b", "2")))
        cookies(hidden).assert().isEqualTo(mapOf("b" to listOf("2")))
        // R3-5: a `$Version` header that hid the token behind a `,` goes whole, and so does every cookie read from it.
        val versioned = sent(
            stripping,
            get("/orders").header(HttpHeaders.COOKIE, "\$Version=1, authorization=t;a=b").cookie(HttpCookie("a", "b")),
        )
        versioned.headers.containsHeader(HttpHeaders.COOKIE).assert().isFalse()
        cookies(versioned).assert().isEmpty()
        // Nothing to rewrite: the request is handed on as it was, its cookies untouched.
        cookies(sent(stripping, get("/orders").cookie(HttpCookie("theme", "dark")))).assert()
            .isEqualTo(mapOf("theme" to listOf("dark")))
    }

    /** SCP-2, RC1-6: each route's app is its requests' host app, ahead of the gateway's; the client's only without. */
    @Test
    fun `two routes of different apps are each their own app`() {
        val scopes = CopyOnWriteArrayList<String>()
        val recording = object : Engine {
            override fun evaluate(request: EngineRequest, snapshot: SnapshotView, trace: TraceLevel): Evaluation {
                scopes += request.scope.app.value
                return permit.evaluate(request, snapshot, trace)
            }
        }
        val shop = HostScope(AppId("shop"))
        val filter = PipelineGatewayFilter(pipeline(alice, IdentityIssuer(), engine = recording), host = shop)
        val orders = route("lb://orders", app = "order")
        val billing = route("lb://billing", app = "billing")
        val plain = route("lb://plain")
        fun status(route: Route, credential: String?): Int? {
            credentialApp = credential
            val exchange = MockServerWebExchange.from(MockServerHttpRequest.get("/x"))
            exchange.attributes[GATEWAY_ROUTE_ATTR] = route
            filter.filter(exchange) { Mono.empty() }.block(Duration.ofSeconds(5))
            return exchange.response.statusCode?.value()
        }
        status(orders, "order").assert().isNull()
        status(billing, "billing").assert().isNull()
        status(plain, "shop").assert().isNull()
        scopes.assert().containsExactly("order", "billing", "shop")
        // The route's app is the host's: a credential of another app, or of none, is rejected, as against a configured one.
        status(orders, "billing").assert().isEqualTo(403)
        status(orders, null).assert().isEqualTo(403)
        status(billing, "billing").assert().isNull()
        status(plain, "order").assert().isEqualTo(403)
        // Without a route app or a host app, the credential's app applies.
        val open = PipelineGatewayFilter(pipeline(alice, IdentityIssuer(), engine = recording))
        scopes.clear()
        credentialApp = "order"
        val exchange = MockServerWebExchange.from(MockServerHttpRequest.get("/x"))
        exchange.attributes[GATEWAY_ROUTE_ATTR] = plain
        open.filter(exchange) { Mono.empty() }.block(Duration.ofSeconds(5))
        scopes.assert().containsExactly("order")
    }

    /** RC1-6, RC1-15: the gateway passes the route's app as written; the pipeline refuses one that is not an app id. */
    @Test
    fun `a route app that cannot be an app id fails the route's requests`() {
        val filter = PipelineGatewayFilter(pipeline(alice, IdentityIssuer()))
        // R1-7: only a string is an app id; a number, a list or a map is not read as its text.
        val values = listOf<Any>("", "a:b", "a\nb", 123, true, listOf("billing"), mapOf("id" to "billing"))
        for (app in values) {
            val exchange = MockServerWebExchange.from(MockServerHttpRequest.get("/x"))
            exchange.attributes[GATEWAY_ROUTE_ATTR] = route("lb://orders", app = app)
            var called = false
            filter.filter(exchange) {
                called = true
                Mono.empty()
            }.block(Duration.ofSeconds(5))
            called.assert().describedAs("$app").isFalse()
            exchange.response.statusCode?.value().assert().describedAs("$app").isEqualTo(500)
            exchange.response.bodyAsString.block(Duration.ofSeconds(5)).assert()
                .contains("\"type\":\"https://cosec.ahoo.me/problems/internal-error\"")
        }
    }

    /**
     * `PIP-26`: the gateway shares the WebFlux bridge. A check while the route's response is still on its way is
     * answered; once the chain completed, a check of the same context is denied, also one made as the completion
     * reaches the filter's subscriber, on the thread that completed it: the bridge ends the request before it passes
     * the completion on.
     */
    @Test
    fun aCheckAfterTheRoutedRequestCompletedIsDenied() {
        val engine = object : Engine {
            override fun evaluate(request: EngineRequest, snapshot: SnapshotView, trace: TraceLevel) = Evaluation(
                Decision.Permit(
                    StatementRef.Policy(PolicyId("p"), 0, "s", BindingRef.Bound(BindingId("g"), DocumentKind.PLATFORM))
                ),
                null,
            )
        }
        val pipeline = Pipeline.builder(Authenticator { AuthnResult.Anonymous }, SuspendingSnapshotSource(Views))
            .engine(engine)
            .build()
        val checker = AuthorizationChecker(pipeline)
        val exchange = MockServerWebExchange.from(MockServerHttpRequest.get("/orders"))
        exchange.attributes[GATEWAY_ROUTE_ATTR] =
            Route.async().id("orders").uri(URI.create("http://orders")).predicate { true }.build()
        var kept: SecurityContext? = null
        var during: Boolean? = null
        var onCompletion: Boolean? = null
        PipelineGatewayFilter(pipeline).filter(exchange) { next ->
            kept = next.securityContextOrNull()
            // The backend answers later; the request is still in progress meanwhile.
            Mono.delay(Duration.ofMillis(50))
                .then(checker.checkMono(kept!!, "order:read", "order/1"))
                .doOnNext { during = it }
                .then()
        }.doOnSuccess { onCompletion = runBlocking { checker.check(kept!!, "order:read", "order/1") } }
            .block(Duration.ofSeconds(5))
        during.assert().isEqualTo(true)
        onCompletion.assert().isEqualTo(false)
        checker.checkMono(kept!!, "order:read", "order/1").block(Duration.ofSeconds(5)).assert().isEqualTo(false)
    }
}

/** Reads the facts the gateway filter hands to the pipeline. */
private object PipelineGatewayFilterProbe {
    fun read(filter: PipelineGatewayFilter, exchange: MockServerWebExchange): String? {
        val method = PipelineGatewayFilter::class.java.getDeclaredMethod(
            "read",
            org.springframework.web.server.ServerWebExchange::class.java
        )
        method.isAccessible = true
        val facts = method.invoke(filter, exchange) as me.ahoo.cosec.runtime.http.HttpFacts
        return facts.requestAttributes[AuditRequest.ROUTE_ID_ATTRIBUTE_KEY]
    }
}
