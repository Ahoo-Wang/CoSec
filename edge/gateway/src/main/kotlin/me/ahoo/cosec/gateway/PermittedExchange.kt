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

package me.ahoo.cosec.gateway

import me.ahoo.cosec.annotations.InternalCoSecApi
import me.ahoo.cosec.document.identity.IdentityCodec
import me.ahoo.cosec.runtime.http.Outcome
import me.ahoo.cosec.runtime.http.RequestSecurity
import org.springframework.http.server.reactive.ServerHttpRequest
import org.springframework.web.server.ServerWebExchange
import org.springframework.web.server.ServerWebExchangeDecorator
import java.security.MessageDigest
import java.util.HexFormat
import java.util.concurrent.atomic.AtomicLong

/**
 * What [PipelineGatewayFilter] hands on: [request], permitted for the route the exchange was dispatched through.
 *
 * Spring Cloud Gateway may dispatch an exchange through a second route while the filters of the first still hold it: a
 * circuit breaker's `fallbackUri: forward:/fallback`, a `forward:` route. Both share one map of attributes, and from
 * then on it holds the second route, its URL and what CoSec forwards to it. A filter that repeats the first chain (a
 * `Retry` around the `CircuitBreaker`) then sends the first request to the second route, for which nobody decided it,
 * and does so even when CoSec refused the second route. So the last hop sends an exchange only while its own dispatch is
 * the latest one ([maySend], `PIP-31`).
 *
 * `fn:` and `stream:` routes call a function in this process or send a message, without the last hop.
 */
internal class PermittedExchange private constructor(
    delegate: ServerWebExchange,
    private val request: ServerHttpRequest,
    private val security: RequestSecurity?,
    /** The permit of the dispatch before this one, when a filter of the first route dispatched the exchange again. */
    private val earlier: PermittedExchange?,
) : ServerWebExchangeDecorator(delegate) {
    @Volatile
    private var callers: String? = null

    override fun getRequest(): ServerHttpRequest = request

    /**
     * A digest of who this request was permitted as, and in what scope, on this dispatch and on every one before it: a
     * second route is decided as anonymous, and its backend may still be told of the first one's caller, by a header a
     * filter of the first route set. Equal for two requests only when all of that is. Read by a cache only, so made when
     * first asked for.
     */
    private fun callers(): String = callers ?: generateSequence(this) { it.earlier }.joinToString("") { it.caller() }
        .let { HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(it.toByteArray())) }
        .also { callers = it }

    /** Each value is preceded by its length, and their number by itself, so no two lists of values read alike. */
    private fun caller(): String {
        val authenticated = security?.principal ?: return "0;"
        val context = security.securityContext
        // Without a credential nothing says whether two requests of one principal are alike: such a request is like none.
        val credential = authenticated.credential?.let { "c${it.id}" } ?: "n${UNIQUE.incrementAndGet()}"
        val values = listOf(
            context.tenantId,
            context.principal.id,
            credential,
            context.scope.appId,
            context.scope.spaceId,
        ) + context.scope.roles.sorted()
        return values.joinToString("", prefix = "${values.size};") { "${it.length}:$it" }
    }

    companion object {
        /** The [PermittedExchange] of the latest dispatch, or a [Revoked] from the start of a dispatch to its permit. */
        private const val LATEST_ATTRIBUTE = "cosec.gateway.permitted"
        private val UNIQUE = AtomicLong()

        /** A dispatch of [exchange] begins: what an earlier one was permitted, and the identity it was given, end here. */
        fun revoke(exchange: ServerWebExchange) {
            val latest = exchange.attributes[LATEST_ATTRIBUTE]
            if (latest is PermittedExchange) exchange.attributes[LATEST_ATTRIBUTE] = Revoked(latest)
            exchange.attributes.remove(IdentityHeadersFilter.FORWARDED_ATTRIBUTE)
        }

        /** [request] is permitted for the route of [exchange], as [outcome] says. */
        fun permit(exchange: ServerWebExchange, request: ServerHttpRequest, outcome: Outcome): ServerWebExchange {
            val earlier = (exchange.attributes[LATEST_ATTRIBUTE] as? Revoked)?.earlier
            val permitted = PermittedExchange(exchange, request, outcome.security, earlier)
            exchange.attributes[LATEST_ATTRIBUTE] = permitted
            outcome.forward[IdentityCodec.HEADER]?.let {
                exchange.attributes[IdentityHeadersFilter.FORWARDED_ATTRIBUTE] = it
            }
            return permitted
        }

        /**
         * The [callers] of the dispatch [exchange] comes from, or of the latest one when that is not seen. Null where no
         * pipeline decided.
         */
        fun callersOf(exchange: ServerWebExchange): String? {
            val permitted = dispatchOf(exchange) ?: exchange.attributes[LATEST_ATTRIBUTE] as? PermittedExchange
            return permitted?.callers()
        }

        /**
         * Whether [exchange] may be sent: it comes from the latest dispatch, and that one was permitted. True where no
         * pipeline decides, and for an exchange some filter wrapped so that its dispatch is not seen, while the latest
         * is permitted.
         */
        fun maySend(exchange: ServerWebExchange): Boolean {
            val latest = exchange.attributes[LATEST_ATTRIBUTE] ?: return true
            if (latest is Revoked) return false
            val own = dispatchOf(exchange) ?: return true
            return own === latest
        }

        /** The dispatch that handed [exchange] on, the nearest one; null when a filter wrapped it in a type of its own. */
        private fun dispatchOf(exchange: ServerWebExchange): PermittedExchange? {
            var at: ServerWebExchange = exchange
            while (at is ServerWebExchangeDecorator) {
                if (at is PermittedExchange) return at
                at = at.delegate
            }
            return null
        }
    }

    /** A dispatch has begun and is not permitted yet, after [earlier] was. */
    private class Revoked(val earlier: PermittedExchange)
}
