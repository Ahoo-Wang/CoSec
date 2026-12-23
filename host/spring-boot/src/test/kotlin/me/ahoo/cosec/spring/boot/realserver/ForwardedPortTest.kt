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

package me.ahoo.cosec.spring.boot.realserver

import kotlinx.coroutines.runBlocking
import me.ahoo.cosec.annotations.InternalCoSecApi
import me.ahoo.cosec.control.store.Publication
import me.ahoo.cosec.control.store.Revisions
import me.ahoo.cosec.document.Actor
import me.ahoo.cosec.document.PolicyDocumentCodec
import me.ahoo.cosec.document.ProvenanceKind
import me.ahoo.cosec.document.json.CoSecJson
import me.ahoo.cosec.model.PrincipalId
import me.ahoo.cosec.model.TenantId
import me.ahoo.cosec.model.decision.DocumentKind
import me.ahoo.cosec.spi.snapshot.SnapshotKey
import me.ahoo.cosec.spring.boot.pipeline.GATEWAY_GLOBAL_FILTER
import me.ahoo.cosec.testkit.IdentityHeader
import me.ahoo.test.asserts.assert
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import org.springframework.boot.WebApplicationType
import org.springframework.boot.autoconfigure.AutoConfiguration
import org.springframework.boot.autoconfigure.EnableAutoConfiguration
import org.springframework.boot.builder.SpringApplicationBuilder
import org.springframework.boot.context.annotation.ImportCandidates
import org.springframework.boot.test.context.FilteredClassLoader
import org.springframework.context.ConfigurableApplicationContext
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration
import org.springframework.core.io.DefaultResourceLoader
import org.springframework.web.reactive.function.server.RouterFunction
import org.springframework.web.reactive.function.server.RouterFunctions
import org.springframework.web.reactive.function.server.ServerResponse
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.time.Duration

/**
 * Which port a request arrived on (`CTL-58`, `CTL-69`, `CTL-81`) is the socket's, never what the request's own
 * `X-Forwarded-Port` or `X-Forwarded-Host` says. The host here is a control-plane host as the image configures it
 * (forwarded identity, a service port, a management port), on the platform Spring Boot detects in every pod
 * (`KUBERNETES`), whose inferred forwarded-header strategy is the server's own; no strategy is configured.
 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class ForwardedPortTest {
    @Configuration(proxyBeanMethods = false)
    @EnableAutoConfiguration
    class Application {
        @Bean
        fun applicationRoute(): RouterFunction<ServerResponse> = RouterFunctions.route()
            .GET(APPLICATION_ROUTE) { ServerResponse.ok().bodyValue("application") }.build()
    }

    private lateinit var context: ConfigurableApplicationContext
    private val application by lazy { port("local.server.port") }
    private val service by lazy { port("local.control.service.port") }
    private val management by lazy { port("local.management.port") }

    @BeforeAll
    fun start() {
        context = run()
        publish(context)
        // The stated administrator reads the platform document on the operators' port, once it is installed.
        val deadline = System.nanoTime() + Duration.ofSeconds(DOCUMENT_SECONDS).toNanos()
        while (send(application, "GET", PLATFORM_DOCUMENT).statusCode() != OK) {
            check(System.nanoTime() < deadline) { "The platform document was not installed." }
            Thread.sleep(POLL_MILLIS)
        }
    }

    @AfterAll
    fun stop() {
        context.close()
    }

    @Test
    fun `the platform document is a 404 on the service port, whatever port the request claims - CTL-58`() {
        send(service, "GET", PLATFORM_DOCUMENT).statusCode().assert().isEqualTo(NOT_FOUND)
        val forged = send(service, "GET", PLATFORM_DOCUMENT, FORWARDED_PORT to "$application")
        forged.statusCode().assert()
            .describedAs(
                "service port, X-Forwarded-Port: $application answered ${forged.statusCode()} ${forged.body()}"
            )
            .isEqualTo(NOT_FOUND)
    }

    @Test
    fun `no one is the trust root through the service port, whatever port the request claims - CTL-81`() {
        // A platform administrator granted to a principal of the caller's choosing, proposed, staged and published alone.
        val steps = mutableListOf<String>()
        fun step(name: String, path: String, body: String): String? {
            val answer = send(service, "POST", path, FORWARDED_PORT to "$application", body = body)
            val json = if (answer.statusCode() in SUCCESS) CoSecJson.mapper.readTree(answer.body()) else null
            steps += listOfNotNull(name, "${answer.statusCode()}", json?.get("state")?.asString()).joinToString(" ")
            return json?.get("id")?.asString()
        }
        step("propose", "$BASE/changes", GRANT)?.let { id ->
            step("skip-shadow", "$BASE/changes/$id:skip-shadow", """{"reason":"forged port"}""")
            step("publish", "$BASE/changes/$id:publish", "{}")
        }
        steps.assert().describedAs("a platform change through the service port with X-Forwarded-Port: $application")
            .containsExactly("propose $NOT_FOUND")
    }

    @Test
    fun `no route of the application answers on the service port, whatever the request claims - CTL-58`() {
        send(service, "GET", APPLICATION_ROUTE).statusCode().assert().isEqualTo(NOT_FOUND)
        val answers = listOf(FORWARDED_PORT to "$application", "X-Forwarded-Host" to "service.internal").associate {
            val answer = send(service, "GET", APPLICATION_ROUTE, it)
            "${it.first}: ${it.second}" to "${answer.statusCode()} ${answer.body()}".trim()
        }
        answers.values.toSet().assert().describedAs("the application's route on the service port: $answers")
            .containsExactly("$NOT_FOUND")
    }

    @Test
    fun `the control API is a 404 on the management port, whatever port the request claims - CTL-69`() {
        send(management, "GET", PLATFORM_DOCUMENT).statusCode().assert().isEqualTo(NOT_FOUND)
        val forged = send(management, "GET", PLATFORM_DOCUMENT, FORWARDED_PORT to "$application")
        forged.statusCode().assert()
            .describedAs(
                "management port, X-Forwarded-Port: $application answered ${forged.statusCode()} ${forged.body()}"
            )
            .isEqualTo(NOT_FOUND)
    }

    /** A request as whoever can connect sends it: the identity it states, and the headers it chooses. */
    private fun send(
        port: Int,
        method: String,
        path: String,
        vararg headers: Pair<String, String>,
        body: String? = null,
    ): HttpResponse<String> {
        val publisher = body?.let(HttpRequest.BodyPublishers::ofString) ?: HttpRequest.BodyPublishers.noBody()
        val request = HttpRequest.newBuilder(URI.create("http://$LOOPBACK:$port$path"))
            .timeout(Duration.ofSeconds(TIMEOUT_SECONDS))
            .header(
                IdentityHeader.NAME,
                IdentityHeader.forSubject("plato", tenant = "(platform)", app = "cosec-control")
            )
            .header("Content-Type", "application/json")
            .apply { headers.forEach { (name, value) -> header(name, value) } }
            .method(method, publisher)
            .build()
        return CLIENT.send(request, HttpResponse.BodyHandlers.ofString())
    }

    private fun port(key: String): Int = context.environment.getRequiredProperty(key).toInt()

    private fun publish(context: ConfigurableApplicationContext) {
        val revisions = context.getBean(Revisions::class.java)
        runBlocking {
            revisions.publish(
                SnapshotKey.Platform,
                revisions.head(SnapshotKey.Platform),
                PolicyDocumentCodec.decode(DocumentKind.PLATFORM, "", PLATFORM.encodeToByteArray()),
                Publication("bootstrap", ProvenanceKind.BOOTSTRAP, Actor(TenantId.PLATFORM, PrincipalId("plato"))),
            )
        }
    }

    private fun run(): ConfigurableApplicationContext {
        val hidden = listOf(
            GATEWAY_GLOBAL_FILTER,
            "org.eclipse.jetty",
            "io.undertow",
            "org.apache.catalina",
            "org.apache.tomcat",
            "org.apache.coyote",
            "me.ahoo.cosec.kafka",
            "me.ahoo.cosec.social",
            "me.ahoo.cosec.openapi",
            "me.ahoo.cosec.cosid",
            "me.ahoo.cosec.opentelemetry",
            "me.ahoo.cosec.micrometer",
            "me.ahoo.cosec.ip2region",
        )
        val gateway = ImportCandidates.load(AutoConfiguration::class.java, javaClass.classLoader)
            .filter { it.startsWith("org.springframework.cloud.gateway.") }
        // The guard that refuses a host believing the identity on a gateway looks the gateway up on the thread's class
        // loader too.
        val thread = Thread.currentThread()
        val previous = thread.contextClassLoader
        thread.contextClassLoader = FilteredClassLoader(GATEWAY_GLOBAL_FILTER)
        return try {
            SpringApplicationBuilder(Application::class.java)
                .web(WebApplicationType.REACTIVE)
                .resourceLoader(DefaultResourceLoader(FilteredClassLoader(*hidden.toTypedArray())))
                .properties(
                    // What Spring Boot detects in a pod from KUBERNETES_SERVICE_HOST and KUBERNETES_SERVICE_PORT.
                    "spring.main.cloud-platform=kubernetes",
                    "server.address=$LOOPBACK",
                    "server.port=0",
                    "management.server.address=$LOOPBACK",
                    "management.server.port=0",
                    "cosec.control.http.service-port=0",
                    "cosec.pipeline.caller=forwarded-identity",
                    "cosec.pipeline.identity.only-trusted-callers-can-reach=true",
                    "cosec.jwt.enabled=false",
                    "cosec.authorization.snapshot.eviction-check=warn",
                    "cosec.authorization.routes.location=",
                    "cocache.backend=memory",
                    "spring.main.banner-mode=off",
                    "spring.autoconfigure.exclude=" + gateway.joinToString(","),
                )
                .run()
        } finally {
            thread.contextClassLoader = previous
        }
    }

    private companion object {
        const val LOOPBACK = "127.0.0.1"
        const val BASE = "/cosec/control/v1"
        const val PLATFORM_DOCUMENT = "$BASE/documents/platform"
        const val APPLICATION_ROUTE = "/orders"
        const val FORWARDED_PORT = "X-Forwarded-Port"
        const val OK = 200
        const val NOT_FOUND = 404
        const val TIMEOUT_SECONDS = 10L
        const val DOCUMENT_SECONDS = 20L
        const val POLL_MILLIS = 50L
        val SUCCESS = 200..299
        val CLIENT: HttpClient = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(TIMEOUT_SECONDS)).build()

        /** `plato` of the platform tenant is the platform administrator. */
        const val PLATFORM = """{"schema":2,"revision":1,"publishedAt":"2026-11-01T00:00:00Z",""" +
            """"policies":[{"id":"members","statements":[{"effect":"allow","action":"http:*","resource":"http:path:/cosec/control/**",""" +
            """"condition":{"eq":["subject.authenticated",true]}}]}],""" +
            """"bindings":[{"id":"members","subject":"*","app":"*","space":"*","policy":"members"},""" +
            """{"id":"plato","subject":{"principal":"plato","tenant":"(platform)"},"app":"cosec-control","space":"",""" +
            """"policy":"cosec:platform-admin"}]}"""

        /** Another platform administrator. */
        const val GRANT = """{"document":"platform","base":1,"note":"through the service port","operations":[""" +
            """{"op":"putBinding","binding":{"id":"mallory","subject":{"principal":"mallory","tenant":"(platform)"},""" +
            """"app":"cosec-control","space":"","policy":"cosec:platform-admin"}}]}"""
    }
}
