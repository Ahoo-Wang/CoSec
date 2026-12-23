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

package me.ahoo.cosec.spring.boot.pipeline

import me.ahoo.cosec.annotations.ExperimentalCoSecApi
import me.ahoo.cosec.annotations.InternalCoSecApi
import me.ahoo.cosec.document.identity.IdentityCodec
import me.ahoo.cosec.engine.CompiledDocument
import me.ahoo.cosec.engine.Engine
import me.ahoo.cosec.engine.EngineRequest
import me.ahoo.cosec.engine.Evaluation
import me.ahoo.cosec.engine.SnapshotView
import me.ahoo.cosec.engine.TraceLevel
import me.ahoo.cosec.gateway.PipelineGatewayFilter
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
import org.springframework.boot.autoconfigure.AutoConfigurations
import org.springframework.boot.autoconfigure.ssl.SslAutoConfiguration
import org.springframework.boot.test.context.runner.ReactiveWebApplicationContextRunner
import org.springframework.boot.webflux.autoconfigure.WebFluxAutoConfiguration
import org.springframework.cloud.gateway.config.GatewayAutoConfiguration
import org.springframework.cloud.gateway.config.LocalResponseCacheAutoConfiguration
import org.springframework.context.ApplicationContext
import org.springframework.http.server.reactive.ReactorHttpHandlerAdapter
import org.springframework.test.web.reactive.server.WebTestClient
import org.springframework.web.server.WebExceptionHandler
import org.springframework.web.server.adapter.WebHttpHandlerBuilder
import reactor.core.publisher.Mono
import reactor.netty.http.server.HttpServer
import java.time.Instant
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger

/**
 * Spring Cloud Gateway as its own auto-configuration makes it, with CoSec's filters, in front of a server that records
 * what reaches it. A token `<user>:<n>` is the nth credential of that user, of the tenant `acme` and a member of its space
 * `team-a`; one of `partner` names no credential; without one the caller is anonymous. Each request takes the next of [decisions]; past them it is permitted.
 */
internal class GatewayFixture(vararg decisions: Decision) {
    class Received(val method: String, val uri: String, val headers: Map<String, String>, val body: String) {
        /** The subject of the identity the gateway sent; null when it sent none. */
        val subject: String? get() = headers[IdentityCodec.HEADER.lowercase()]?.let { IdentityCodec.decode(it).subject }
    }

    val received = CopyOnWriteArrayList<Received>()
    val decided = AtomicInteger()

    /** What a request ended in, whether or not it was answered before. */
    val errors = CopyOnWriteArrayList<Throwable>()
    private val left = ConcurrentLinkedQueue(decisions.toList())

    private object Views : SnapshotViews {
        override fun peek(key: ViewKey): SnapshotView = SnapshotView(
            CompiledDocument.platform(emptyList(), emptyList()),
            null,
            key.tenant?.let { CompiledDocument.tenant(it, emptyList(), emptyList()) },
        )

        override fun load(key: ViewKey): CompletableFuture<SnapshotView> = CompletableFuture.completedFuture(peek(key))
    }

    private val authenticator = Authenticator { credentials ->
        val token = credentials.token
        if (token == null) {
            AuthnResult.Anonymous
        } else {
            AuthnResult.Authenticated(
                AuthenticatedPrincipal(
                    PrincipalId(token.substringBefore(':')),
                    TenantId("acme"),
                    MembershipSource.Claims(Memberships(Memberships.Source.CLAIMS, TEAM_A, emptyList())),
                    emptyMap(),
                    credential(token),
                    breakGlass = credential(token) != null,
                    issuedAt = null,
                    apiKeyCredential = false,
                    app = null,
                    session = null,
                ),
                Identity.Method("token"),
            )
        }
    }

    private fun credential(token: String): Identity.Credential? = if (token.startsWith("partner:")) {
        null
    } else {
        Identity.Credential(
            Identity.Method.JWT,
            Identity.Credential.Kind.PERSON,
            token,
            Instant.now().plusSeconds(3600)
        )
    }

    private val engine = object : Engine {
        override fun evaluate(request: EngineRequest, snapshot: SnapshotView, trace: TraceLevel): Evaluation {
            decided.incrementAndGet()
            return Evaluation(left.poll() ?: PERMIT, null)
        }
    }

    /**
     * Runs [requests] against a gateway with [properties], in which `BACKEND` is the address of the recording server, and
     * [configuration], which reads that address as `test.backend`. The gateway listens on Reactor Netty, where a body can be
     * read once. Without a [pipeline] CoSec only guards the identity, as with `cosec.enabled=false`.
     */
    fun run(
        vararg properties: String,
        configuration: Class<*>? = null,
        pipeline: Boolean = true,
        requests: (WebTestClient) -> Unit,
    ) {
        val decides = Pipeline.builder(authenticator, SuspendingSnapshotSource(Views))
            .engine(engine)
            .identity(IdentityIssuer())
            .build()
        val backend = HttpServer.create().host("127.0.0.1").port(0).handle { request, response ->
            request.receive().aggregate().asString().defaultIfEmpty("").flatMap { body ->
                val headers = request.requestHeaders().associate { it.key.lowercase() to it.value }
                val seen = Received(request.method().name(), request.uri(), headers, body)
                received += seen
                response.sendString(Mono.just("for ${seen.subject ?: headers["x-user"]}")).then()
            }
        }.bindNow()
        val address = "http://127.0.0.1:${backend.port()}"
        try {
            ReactiveWebApplicationContextRunner()
                .withConfiguration(
                    AutoConfigurations.of(
                        SslAutoConfiguration::class.java,
                        WebFluxAutoConfiguration::class.java,
                        GatewayAutoConfiguration::class.java,
                        LocalResponseCacheAutoConfiguration::class.java,
                        CoSecIdentityGuardAutoConfiguration::class.java,
                    )
                )
                .let { if (pipeline) deciding(it, decides) else it }
                .withPropertyValues("test.backend=$address")
                .withPropertyValues(*properties.map { it.replace("BACKEND", address) }.toTypedArray())
                .let { if (configuration == null) it else it.withUserConfiguration(configuration) }
                .run { context ->
                    context.startupFailure.assert().isNull()
                    serve(context, requests)
                }
        } finally {
            backend.disposeNow()
        }
    }

    private fun deciding(host: ReactiveWebApplicationContextRunner, pipeline: Pipeline) = host
        .withBean(Pipeline::class.java, { pipeline })
        .withBean(PipelineGatewayFilter::class.java, { PipelineGatewayFilter(pipeline) })

    private fun serve(context: ApplicationContext, requests: (WebTestClient) -> Unit) {
        val recording = WebExceptionHandler { _, error ->
            errors += error
            Mono.error(error)
        }
        val handler = WebHttpHandlerBuilder.applicationContext(
            context
        ).exceptionHandlers { it.add(0, recording) }.build()
        val server = HttpServer.create().host("127.0.0.1").port(0).handle(ReactorHttpHandlerAdapter(handler)).bindNow()
        try {
            requests(WebTestClient.bindToServer().baseUrl("http://127.0.0.1:${server.port()}").build())
        } finally {
            server.disposeNow()
        }
    }

    companion object {
        private val TEAM_A = mapOf(SpaceId("team-a") to setOf(RoleId("member")))
        const val ROUTES = "spring.cloud.gateway.server.webflux.routes"
        val PERMIT: Decision = Decision.Permit(
            StatementRef.Policy(PolicyId("p"), 0, "s", BindingRef.Bound(BindingId("g"), DocumentKind.PLATFORM))
        )
    }
}
