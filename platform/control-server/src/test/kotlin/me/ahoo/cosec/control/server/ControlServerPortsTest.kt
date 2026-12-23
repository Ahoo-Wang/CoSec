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
package me.ahoo.cosec.control.server

import me.ahoo.cocache.api.spi.CoherenceBackend
import me.ahoo.cocache.core.memory.InMemoryBackend
import me.ahoo.cosec.testkit.IdentityHeader
import me.ahoo.test.asserts.assert
import org.junit.jupiter.api.Test
import org.springframework.boot.WebApplicationType
import org.springframework.boot.builder.SpringApplicationBuilder
import org.springframework.context.ApplicationContextInitializer
import org.springframework.context.ConfigurableApplicationContext
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.time.Duration

/**
 * The image as it ships (its own `application.yaml`), on the platform Spring Boot detects in every pod: a request
 * on the service port or the management port that claims the operators' port in `X-Forwarded-Port` is still a request of
 * the port it arrived on, where the platform document is a `404` (`CTL-58`, `CTL-69`). Any other status says the
 * operators' profile answered: no platform document is published here, so it is a refusal of the control plane's own.
 */
class ControlServerPortsTest {
    private val http = HttpClient.newHttpClient()

    @Test
    fun `the shipped control host tells its ports by the socket, never by X-Forwarded-Port`() {
        start().use { context ->
            val operators = context.environment.getRequiredProperty("local.server.port")
            for (key in listOf("local.control.service.port", "local.management.port")) {
                val port = context.environment.getRequiredProperty(key)
                status(port).assert().describedAs("$key as the caller sends it").isEqualTo(NOT_FOUND)
                status(port, "X-Forwarded-Port" to operators).assert()
                    .describedAs("$key with X-Forwarded-Port: $operators, the operators' port")
                    .isEqualTo(NOT_FOUND)
            }
        }
    }

    private fun status(port: String, vararg headers: Pair<String, String>): Int {
        val request = HttpRequest.newBuilder(URI("http://127.0.0.1:$port/cosec/control/v1/documents/platform"))
            .timeout(Duration.ofSeconds(TIMEOUT_SECONDS))
            .header(
                IdentityHeader.NAME,
                IdentityHeader.forSubject("plato", tenant = "(platform)", app = "cosec-control")
            )
            .apply { headers.forEach { (name, value) -> header(name, value) } }
            .build()
        return http.send(request, HttpResponse.BodyHandlers.ofString()).statusCode()
    }

    private fun start(): ConfigurableApplicationContext =
        SpringApplicationBuilder(ControlServer::class.java)
            .web(WebApplicationType.REACTIVE)
            .bannerMode(org.springframework.boot.Banner.Mode.OFF)
            .initializers(
                ApplicationContextInitializer<ConfigurableApplicationContext> { context ->
                    context.beanFactory.registerSingleton(
                        "inMemoryCoherenceBackend",
                        InMemoryBackend() as CoherenceBackend
                    )
                }
            )
            .run(
                // What Spring Boot detects in a pod from KUBERNETES_SERVICE_HOST and KUBERNETES_SERVICE_PORT.
                "--spring.main.cloud-platform=kubernetes",
                "--cosec.pipeline.identity.only-trusted-callers-can-reach=true",
                "--server.address=127.0.0.1",
                "--server.port=0",
                "--cosec.control.http.service-port=0",
                "--management.server.address=127.0.0.1",
                "--management.server.port=0",
                "--cocache.backend=memory",
                "--cosec.authorization.snapshot.eviction-check=warn",
                "--cosec.authorization.routes.location=",
            )

    private companion object {
        const val NOT_FOUND = 404
        const val TIMEOUT_SECONDS = 10L
    }
}
