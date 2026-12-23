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

import io.mockk.every
import io.mockk.mockk
import io.netty.channel.Channel
import me.ahoo.cosec.annotations.InternalCoSecApi
import me.ahoo.cosec.spring.boot.control.ControlServiceListener
import me.ahoo.cosec.spring.boot.control.ServicePortFilter
import me.ahoo.cosec.spring.boot.control.ServicePortRoutes
import me.ahoo.test.asserts.assert
import org.junit.jupiter.api.Test
import org.springframework.boot.web.server.context.WebServerApplicationContext
import org.springframework.boot.web.server.context.WebServerInitializedEvent
import org.springframework.http.HttpStatus
import org.springframework.http.server.reactive.AbstractServerHttpRequest
import org.springframework.http.server.reactive.ServerHttpRequest
import org.springframework.mock.http.server.reactive.MockServerHttpRequest
import org.springframework.mock.web.server.MockServerWebExchange
import org.springframework.web.reactive.function.server.RouterFunctions
import org.springframework.web.reactive.function.server.ServerResponse
import org.springframework.web.server.ServerWebExchange
import org.springframework.web.server.WebFilter
import reactor.core.publisher.Mono
import reactor.netty.Connection
import reactor.netty.http.server.HttpServerRequest
import java.net.InetSocketAddress
import java.net.SocketAddress
import java.util.function.Consumer

/**
 * `CTL-58`, `CTL-69`: what [ConnectionPort] answers where a real server cannot be asked for it. The ports of real
 * connections are `ApplicationPortTest`'s and `ForwardedPortTest`'s.
 */
class ConnectionPortTest {
    private object Pathname : SocketAddress() {
        private fun readResolve(): Any = Pathname
    }

    /** A channel at [address], accepted by or a stream of [parent]. */
    private fun channel(address: SocketAddress?, parent: Channel? = null): Channel = mockk {
        every { localAddress() } returns address
        every { parent() } returns parent
    }

    /** A Reactor Netty request on [channel] whose own address, as a header rewrote it, is the port [CLAIMED]. */
    private fun portOn(channel: Channel): Int? {
        val connection = mockk<Connection> { every { channel() } returns channel }
        val native = mockk<HttpServerRequest>()
        every { native.withConnection(any()) } answers {
            firstArg<Consumer<Connection>>().accept(connection)
            native
        }
        val request = mockk<AbstractServerHttpRequest> {
            every { getNativeRequest<Any>() } returns native
            every { localAddress } returns InetSocketAddress(CLAIMED)
        }
        return ConnectionPort.of(exchange(request))
    }

    private fun exchange(request: ServerHttpRequest): ServerWebExchange {
        val attributes = HashMap<String, Any>()
        return mockk {
            every { getRequest() } returns request
            every { getAttributes() } returns attributes
        }
    }

    /** A request type of the application's own, which does not say what it wraps. */
    private class Opaque(wrapped: ServerHttpRequest) : ServerHttpRequest by wrapped

    @Test
    fun `the port is the channel's, not the one the request answers`() {
        portOn(channel(InetSocketAddress(BOUND))).assert().isEqualTo(BOUND)
    }

    @Test
    fun `a stream or a closed connection has the port of the channel it came from`() {
        val listener = channel(InetSocketAddress(BOUND))
        portOn(channel(Pathname, channel(Pathname, listener))).assert().isEqualTo(BOUND)
        portOn(channel(null, listener)).assert().isEqualTo(BOUND)
    }

    @Test
    fun `a Unix domain socket has no port, and a connection that says nothing an unknown one`() {
        portOn(channel(Pathname)).assert().isEqualTo(ConnectionPort.NONE)
        portOn(channel(null)).assert().isEqualTo(ConnectionPort.UNKNOWN)
    }

    @Test
    fun `a mock has the port it was made with, and a request that hides its server an unknown one`() {
        fun mock(request: MockServerHttpRequest) = ConnectionPort.of(MockServerWebExchange.from(request))
        mock(MockServerHttpRequest.get("/").build()).assert().isNull()
        mock(MockServerHttpRequest.get("/").localAddress(InetSocketAddress(BOUND)).build()).assert().isEqualTo(BOUND)
        ConnectionPort.of(exchange(opaque())).assert().isEqualTo(ConnectionPort.UNKNOWN)
    }

    @Test
    fun `the port of a server CoSec cannot read it from is an unknown one`() {
        val request = mockk<AbstractServerHttpRequest> {
            every { getNativeRequest<Any>() } returns Any()
            every { localAddress } returns InetSocketAddress(CLAIMED)
        }
        ConnectionPort.of(exchange(request)).assert().isEqualTo(ConnectionPort.UNKNOWN)
    }

    @Test
    fun `a filter that replaces the request does not change where it arrived`() {
        val request = MockServerHttpRequest.get("/").localAddress(InetSocketAddress(BOUND)).build()
        val exchange = MockServerWebExchange.from(request)
        ConnectionPort.of(exchange).assert().isEqualTo(BOUND)
        ConnectionPort.of(exchange.mutate().request(Opaque(request)).build()).assert().isEqualTo(BOUND)
    }

    @Test
    fun `an unknown port is not the application's, before its server has announced one or after`() {
        val port = ApplicationPort()
        port.serves(exchange(opaque())).assert().describedAs("before the server announced its port").isFalse()
        // Its port, and what a server on a Unix domain socket announces.
        for (bound in listOf(BOUND, ConnectionPort.NONE)) {
            val context = mockk<WebServerApplicationContext> { every { serverNamespace } returns null }
            val event = mockk<WebServerInitializedEvent> {
                every { applicationContext } returns context
                every { webServer } returns mockk { every { getPort() } returns bound }
            }
            port.onApplicationEvent(event)
            port.serves(exchange(opaque())).assert().describedAs("after it announced $bound").isFalse()
        }
    }

    @Test
    fun `a request on an unknown port is served nothing of the application where there is a service port`() {
        val request = MockServerHttpRequest.get("/orders").localAddress(InetSocketAddress(CLAIMED)).build()
        val listener = mockk<ControlServiceListener> { every { boundPort } returns BOUND }
        val filters: Map<String, WebFilter> = mapOf(
            "ServicePortFilter" to ServicePortFilter(listener, "/cosec/control"),
            "ServicePortRoutes" to ServicePortRoutes({
                BOUND
            }, RouterFunctions.route().GET("/control") { ServerResponse.ok().build() }.build()),
        )
        for ((name, filter) in filters) {
            for ((sent, passes) in listOf(request to true, Opaque(request) to false)) {
                val exchange = MockServerWebExchange.from(request).mutate().request(sent).build()
                var passed = false
                filter.filter(exchange) {
                    passed = true
                    Mono.empty()
                }.block()
                passed.assert().describedAs("$name, a ${sent.javaClass.simpleName}").isEqualTo(passes)
                exchange.response.statusCode.assert().isEqualTo(if (passes) null else HttpStatus.NOT_FOUND)
            }
        }
    }

    private fun opaque(): ServerHttpRequest =
        Opaque(MockServerHttpRequest.get("/").localAddress(InetSocketAddress(CLAIMED)).build())

    private companion object {
        const val BOUND = 8082
        const val CLAIMED = 8080
    }
}
