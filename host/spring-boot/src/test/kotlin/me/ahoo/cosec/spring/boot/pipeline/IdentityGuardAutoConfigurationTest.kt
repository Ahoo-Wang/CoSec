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
import me.ahoo.cosec.engine.SnapshotView
import me.ahoo.cosec.gateway.IdentityHeadersFilter
import me.ahoo.cosec.gateway.IdentityStripFilter
import me.ahoo.cosec.runtime.Pipeline
import me.ahoo.cosec.runtime.snapshot.SnapshotViews
import me.ahoo.cosec.runtime.snapshot.SuspendingSnapshotSource
import me.ahoo.cosec.runtime.snapshot.ViewKey
import me.ahoo.cosec.spi.authn.Authenticator
import me.ahoo.cosec.spi.authn.AuthnResult
import me.ahoo.cosec.spring.boot.lazily
import me.ahoo.test.asserts.assert
import org.junit.jupiter.api.Test
import org.springframework.boot.autoconfigure.AutoConfigurations
import org.springframework.boot.test.context.FilteredClassLoader
import org.springframework.boot.test.context.runner.ApplicationContextRunner
import org.springframework.http.HttpHeaders
import org.springframework.mock.http.server.reactive.MockServerHttpRequest
import org.springframework.mock.web.server.MockServerWebExchange
import java.util.concurrent.CompletableFuture

/** Review of #1124: the mode is checked on every host, and a gateway strips identities whatever else is configured. */
class IdentityGuardAutoConfigurationTest {
    private val runner = ApplicationContextRunner()
        .withConfiguration(AutoConfigurations.of(CoSecIdentityGuardAutoConfiguration::class.java))

    private object NoViews : SnapshotViews {
        override fun peek(key: ViewKey): SnapshotView? = null

        override fun load(key: ViewKey): CompletableFuture<SnapshotView> = CompletableFuture()
    }

    private fun Throwable.messages() = generateSequence(this) { it.cause }.joinToString(" | ") { it.message.orEmpty() }

    @Test
    fun `an unknown mode fails startup instead of wiring nothing`() {
        runner.withPropertyValues("cosec.pipeline.mode=gatway").run { context ->
            context.startupFailure.assert().isNotNull()
            context.startupFailure!!.messages().assert().contains("gatway")
        }
    }

    @Test
    fun `gateway mode on a gateway host fails startup`() {
        runner.withPropertyValues(
            "cosec.pipeline.mode=gateway",
            "cosec.pipeline.identity.only-gateway-can-reach=true"
        ).run { context ->
            context.startupFailure!!.messages().assert().contains("Spring Cloud Gateway host")
        }
        // Behind a gateway, the same mode is what it is for.
        runner.withClassLoader(FilteredClassLoader(GATEWAY_GLOBAL_FILTER))
            .withPropertyValues("cosec.pipeline.mode=gateway", "cosec.pipeline.identity.only-gateway-can-reach=true")
            .run { context -> context.startupFailure.assert().isNull() }
    }

    /** `STA-9`: a gateway decides on the credentials it verifies, so it never takes its caller from an identity either. */
    @Test
    fun `the forwarded-identity caller on a gateway host fails startup`() {
        runner.withPropertyValues(
            "cosec.pipeline.caller=forwarded-identity",
            "cosec.pipeline.identity.only-trusted-callers-can-reach=true"
        ).run { context ->
            context.startupFailure!!.messages().assert().contains("Spring Cloud Gateway host")
        }
        runner.withClassLoader(FilteredClassLoader(GATEWAY_GLOBAL_FILTER))
            .withPropertyValues("cosec.pipeline.caller=forwarded-identity")
            .run { context -> context.startupFailure.assert().isNull() }
    }

    @Test
    fun `a gateway strips identities even with CoSec turned off`() {
        runner.withPropertyValues("cosec.enabled=false").run { context ->
            context.startupFailure.assert().isNull()
            context.getBean(IdentityStripFilter::class.java).assert().isNotNull()
            context.getBean(IdentityHeadersFilter::class.java).assert().isNotNull()
        }
        runner.withClassLoader(FilteredClassLoader(GATEWAY_GLOBAL_FILTER)).run { context ->
            context.getBeansOfType(IdentityStripFilter::class.java).assert().isEmpty()
        }
    }

    /** `IDN-8`, `PIP-31`: the last hop knows the API key header by the name the pipeline reads it from. */
    @Test
    fun `another spelling of the configured API key header does not leave the gateway`() {
        fun sent(host: ApplicationContextRunner): List<String> {
            var names = emptyList<String>()
            host.run { context ->
                val headers = HttpHeaders().apply {
                    listOf("CoSec_Identity", "X_API_Key", "X_HTTP_Method", "X_Partner_Key").forEach { set(it, "v") }
                }
                val exchange = MockServerWebExchange.from(MockServerHttpRequest.get("/"))
                names = context.getBean(IdentityHeadersFilter::class.java).filter(headers, exchange).headerNames().toList()
            }
            return names
        }

        fun host(apiKeyHeader: String): ApplicationContextRunner = runner.withBean(
            Pipeline::class.java,
            {
                Pipeline.builder(Authenticator { AuthnResult.Anonymous }, SuspendingSnapshotSource(NoViews))
                    .options { this.apiKeyHeader = apiKeyHeader }
                    .build()
            }
        )
        sent(host("X-API-Key")).assert().isEqualTo(listOf("X_Partner_Key"))
        sent(host("X-Partner-Key")).assert().isEqualTo(listOf("X_API_Key"))
        // No pipeline decides: the gateway answers for the identity alone, and an operator's own header goes on.
        sent(runner).assert().isEqualTo(listOf("X_API_Key", "X_HTTP_Method", "X_Partner_Key"))
    }

    /** `STA-3`: under lazy initialization the mode is checked all the same; the gateway would otherwise check nothing. */
    @Test
    fun `gateway mode on a gateway host, or an unknown mode, fails startup lazily too`() {
        runner.withPropertyValues(
            "cosec.pipeline.mode=gateway",
            "cosec.pipeline.identity.only-gateway-can-reach=true"
        ).lazily().run { context ->
            context.startupFailure!!.messages().assert().contains("Spring Cloud Gateway host")
        }
        runner.withPropertyValues("cosec.pipeline.mode=gatway").lazily().run { context ->
            context.startupFailure!!.messages().assert().contains("gatway")
        }
    }
}
