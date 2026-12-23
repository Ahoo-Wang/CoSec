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
import me.ahoo.cosec.model.PrincipalId
import me.ahoo.cosec.model.TenantId
import me.ahoo.cosec.model.decision.DocumentKind
import me.ahoo.cosec.spi.snapshot.SnapshotKey
import me.ahoo.cosec.spring.boot.pipeline.GATEWAY_GLOBAL_FILTER
import me.ahoo.test.asserts.assert
import org.junit.jupiter.api.Test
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
 * A WebFlux application on Reactor Netty in a pod, behind an ingress that says how the client reached it
 * (`X-Forwarded-Host`, `X-Forwarded-Port`), still answers CoSec's own routes on its own port (`CTL-69`): the login routes
 * and the control API. No forwarded-header strategy is configured: Spring Boot infers the server's own on Kubernetes.
 */
class IngressPortTest {
    @Configuration(proxyBeanMethods = false)
    @EnableAutoConfiguration
    class Application {
        @Bean
        fun ready(): RouterFunction<ServerResponse> =
            RouterFunctions.route().GET(READY) { ServerResponse.ok().bodyValue("ready") }.build()
    }

    @Test
    fun `CoSec's own routes answer on the application's port behind an ingress that forwards host and port`() {
        start().use { context ->
            val port = context.environment.getRequiredProperty("local.server.port").toInt()
            publish(context)
            val deadline = System.nanoTime() + Duration.ofSeconds(DOCUMENT_SECONDS).toNanos()
            while (status(port, "GET", READY) != OK) {
                check(System.nanoTime() < deadline) { "The platform document was not installed." }
                Thread.sleep(POLL_MILLIS)
            }
            // Served without the headers: the logout route's own answer to no token, the control API's to no principal.
            val direct = answers(port)
            direct.values.assert().describedAs("called directly: $direct").doesNotContain(NOT_FOUND)
            for (headers in INGRESS) {
                val forwarded = answers(port, *headers.toTypedArray())
                forwarded.assert().describedAs("behind an ingress that sends $headers").isEqualTo(direct)
            }
        }
    }

    private fun answers(port: Int, vararg headers: Pair<String, String>): Map<String, Int> = mapOf(
        "logout" to status(port, "POST", LOGOUT, *headers),
        "control API" to status(port, "GET", CONTROL, *headers),
    )

    private fun status(port: Int, method: String, path: String, vararg headers: Pair<String, String>): Int {
        val request = HttpRequest.newBuilder(URI.create("http://$LOOPBACK:$port$path"))
            .timeout(Duration.ofSeconds(TIMEOUT_SECONDS))
            .header("Content-Type", "application/json")
            .apply { headers.forEach { (name, value) -> header(name, value) } }
            .method(method, HttpRequest.BodyPublishers.noBody())
            .build()
        return CLIENT.send(request, HttpResponse.BodyHandlers.discarding()).statusCode()
    }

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

    private fun start(): ConfigurableApplicationContext {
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
        return SpringApplicationBuilder(Application::class.java)
            .web(WebApplicationType.REACTIVE)
            .resourceLoader(DefaultResourceLoader(FilteredClassLoader(*hidden.toTypedArray())))
            .properties(
                // What Spring Boot detects in a pod from KUBERNETES_SERVICE_HOST and KUBERNETES_SERVICE_PORT.
                "spring.main.cloud-platform=kubernetes",
                "server.address=$LOOPBACK",
                "server.port=0",
                "cocache.backend=memory",
                "cosec.jwt.secret=FyN0Igd80Gas8stTavArGKOYnS9uLwGA_",
                "cosec.authentication.login.logout.path=$LOGOUT",
                "cosec.authorization.routes.location=",
                "spring.main.banner-mode=off",
                "spring.autoconfigure.exclude=" + gateway.joinToString(","),
            )
            .run()
    }

    private companion object {
        const val LOOPBACK = "127.0.0.1"
        const val READY = "/ready"
        const val LOGOUT = "/auth/logout"
        const val CONTROL = "/cosec/control/v1/documents/platform"
        const val OK = 200
        const val NOT_FOUND = 404
        const val TIMEOUT_SECONDS = 10L
        const val DOCUMENT_SECONDS = 20L
        const val POLL_MILLIS = 50L
        val CLIENT: HttpClient = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(TIMEOUT_SECONDS)).build()

        /** What an ingress terminating TLS adds, together and one by one. */
        val INGRESS: List<List<Pair<String, String>>> = listOf(
            listOf(
                "X-Forwarded-Proto" to "https",
                "X-Forwarded-Host" to "app.example.com",
                "X-Forwarded-Port" to "443",
            ),
            listOf("X-Forwarded-Port" to "443"),
            listOf("X-Forwarded-Host" to "app.example.com"),
        )

        /** Anyone may ask for the three paths: what answers them is the route itself. */
        const val PLATFORM = """{"schema":2,"revision":1,"publishedAt":"2026-11-01T00:00:00Z",""" +
            """"policies":[{"id":"public","statements":[{"effect":"allow","action":["http:GET","http:POST"],""" +
            """"resource":["http:path:/ready","http:path:/auth/logout","http:path:/cosec/control/**"]}]}],""" +
            """"bindings":[{"id":"public","subject":"*","app":"*","space":"*","policy":"public"}]}"""
    }
}
