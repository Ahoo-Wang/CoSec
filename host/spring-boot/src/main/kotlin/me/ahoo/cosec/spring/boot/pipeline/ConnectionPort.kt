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

import io.github.oshai.kotlinlogging.KotlinLogging
import me.ahoo.cosec.annotations.InternalCoSecApi
import org.springframework.http.server.reactive.ServerHttpRequest
import org.springframework.http.server.reactive.ServerHttpRequestDecorator
import org.springframework.util.ClassUtils
import org.springframework.web.server.ServerWebExchange
import java.net.InetSocketAddress
import java.net.SocketAddress
import java.util.concurrent.atomic.AtomicBoolean

private val log = KotlinLogging.logger {}

/**
 * The port of this host a request's connection arrived on, which decides what is served to it (`CTL-58`, `CTL-69`): a
 * fact of the socket, never of the request. `ServerHttpRequest.localAddress` is not that fact. On Reactor Netty the web
 * server's forwarded-header handling, which Spring Boot turns on by itself on Kubernetes, rewrites it from the
 * `X-Forwarded-Port`, `X-Forwarded-Host` or `Forwarded` header of whoever connects, and on every server Spring's
 * `ForwardedHeaderTransformer` rewrites it from `Forwarded: by=`, neither asking who that is. So the port is read from
 * the server's own request, beneath both, and a server CoSec cannot read it from has an [UNKNOWN] one.
 */
internal object ConnectionPort {
    /** The connection has no TCP port: a Unix domain socket. */
    const val NONE = -1

    /** There is a connection, and it does not say where it arrived: it is on no port, and never on the application's. */
    const val UNKNOWN = -2

    /** The port as first read: a filter that replaces the request later does not change where it arrived. */
    private const val ATTRIBUTE = "me.ahoo.cosec.connectionPort"

    private val hidden = AtomicBoolean()

    /** The port [exchange]'s connection arrived on, [NONE] or [UNKNOWN]; null for a request on no connection, a mock. */
    fun of(exchange: ServerWebExchange): Int? = exchange.attributes[ATTRIBUTE] as? Int
        ?: read(exchange.request)?.also { exchange.attributes[ATTRIBUTE] = it }

    private fun read(request: ServerHttpRequest): Int? {
        val native = try {
            ServerHttpRequestDecorator.getNativeRequest<Any>(request)
        } catch (_: IllegalStateException) {
            // A mock: no server is behind it, and no client wrote its address.
            return request.localAddress?.port
        } catch (_: IllegalArgumentException) {
            // What it answers may be what a header said.
            warnHidden(request)
            return UNKNOWN
        }
        return when {
            NETTY && NettyRequests.owns(native) -> portOf(NettyRequests.localAddress(native))
            SERVLET && ServletRequests.owns(native) -> ServletRequests.port(native)
            JETTY && JettyRequests.owns(native) -> portOf(JettyRequests.localAddress(native))
            else -> UNKNOWN
        }
    }

    private fun portOf(address: SocketAddress?): Int = when (address) {
        null -> UNKNOWN
        is InetSocketAddress -> address.port
        else -> NONE
    }

    /** Once: the cause is the application's code, the same for every request. */
    private fun warnHidden(request: ServerHttpRequest) {
        if (hidden.compareAndSet(false, true)) {
            log.warn {
                "A WebFilter of the application replaced the request with a [${request.javaClass.name}], which does not " +
                    "say what it wraps, so CoSec cannot tell which port the request arrived on and answers its own " +
                    "routes (the control API, the login routes) with 404 (CTL-69). Extend ServerHttpRequestDecorator, " +
                    "or change the request with request.mutate()."
            }
        }
    }

    private fun present(name: String): Boolean = ClassUtils.isPresent(name, ConnectionPort::class.java.classLoader)

    private val NETTY = present("reactor.netty.http.server.HttpServerRequest")
    private val SERVLET = present("jakarta.servlet.http.HttpServletRequest")
    private val JETTY = present("org.eclipse.jetty.server.Request")

    // Each server's side apart, so that a host without it never loads its classes.

    private object NettyRequests {
        fun owns(native: Any): Boolean = native is reactor.netty.http.server.HttpServerRequest

        /**
         * The channel's own address, never `hostAddress()`, which the forwarded headers rewrite. A stream of a connection
         * (HTTP/3) and a connection that is already closed may have none of a port themselves: the channel they came
         * from, up to the listener's, then says it.
         */
        fun localAddress(native: Any): SocketAddress? {
            var channel: io.netty.channel.Channel? = null
            (native as reactor.netty.http.server.HttpServerRequest).withConnection { channel = it.channel() }
            var portless: SocketAddress? = null
            var at = channel
            while (at != null) {
                val address = at.localAddress()
                if (address is InetSocketAddress) return address
                portless = portless ?: address
                at = at.parent()
            }
            return portless
        }
    }

    /** Reactive Tomcat. */
    private object ServletRequests {
        fun owns(native: Any): Boolean = native is jakarta.servlet.ServletRequest

        /** The container's own request's, beneath whatever a servlet filter wrapped it in. */
        fun port(native: Any): Int {
            var request = native as jakarta.servlet.ServletRequest
            while (request is jakarta.servlet.ServletRequestWrapper) request = request.request
            return request.localPort.takeIf { it > 0 } ?: NONE
        }
    }

    /** Reactive Jetty. */
    private object JettyRequests {
        fun owns(native: Any): Boolean = native is org.eclipse.jetty.server.Request

        fun localAddress(native: Any): SocketAddress? =
            (native as org.eclipse.jetty.server.Request).connectionMetaData.localSocketAddress
    }
}
