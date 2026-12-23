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
import org.springframework.cloud.gateway.filter.headers.HttpHeadersFilter
import org.springframework.http.HttpHeaders
import org.springframework.web.server.ServerWebExchange

/**
 * The last hop: the routing filters (Netty and WebSocket) apply it to the request they send, after every route and
 * global filter, so a filter that added or copied `CoSec-Identity` (`AddRequestHeader`, `SetRequestHeader`,
 * `MapRequestHeader`, a custom one) cannot forward an identity: the backend receives exactly what the pipeline
 * forwarded ([FORWARDED_ATTRIBUTE]), or none. Nor does another spelling of a header the gateway answers for go out
 * (`CoSec_Identity`, `X_HTTP_Method_Override`), which a backend may read as that header ([OwnedHeaders], `PIP-31`).
 * And it sends nothing for an exchange that another route has since taken over ([PermittedExchange]).
 */
class IdentityHeadersFilter @InternalCoSecApi constructor(
    /** The headers the pipeline reads a credential from ([OwnedHeaders]); null where no pipeline decides. */
    credentialHeaders: Set<String>? = emptySet(),
) : HttpHeadersFilter {
    private val owned = OwnedHeaders(credentialHeaders)

    override fun filter(input: HttpHeaders, exchange: ServerWebExchange): HttpHeaders {
        check(PermittedExchange.maySend(exchange)) {
            "Not sent: since CoSec permitted this request, its exchange was dispatched through another route, and this " +
                "would go there. Put a Retry on the route that is forwarded to, not on one whose uri is forward:, and list " +
                "a CircuitBreaker with a forward: fallback before Retry."
        }
        val forwarded = exchange.getAttribute<String>(FORWARDED_ATTRIBUTE)
        val present = input[IDENTITY_HEADER]
        // Already exactly what goes (the pipeline filter set it, and nothing after it changed it): no copy (R2B-9).
        val exact = if (forwarded == null) present == null else present?.size == 1 && present[0] == forwarded
        val others = owned.otherSpellings(input)
        if (exact && others == null) {
            return input
        }
        val headers = HttpHeaders()
        headers.putAll(input)
        headers.remove(IdentityCodec.HEADER)
        others?.forEach(headers::remove)
        forwarded?.let { headers.set(IdentityCodec.HEADER, it) }
        return headers
    }

    override fun supports(type: HttpHeadersFilter.Type): Boolean = type == HttpHeadersFilter.Type.REQUEST

    @InternalCoSecApi
    companion object {
        /**
         * The exchange attribute [PipelineGatewayFilter] sets to the identity it forwards to the route of the latest
         * dispatch; absent when it forwards none.
         */
        const val FORWARDED_ATTRIBUTE = "cosec.identity.forwarded"

        /** `CoSec-Identity` in lower case, the form the headers map looks names up by: no copy of it per request. */
        private val IDENTITY_HEADER = IdentityCodec.HEADER.lowercase(java.util.Locale.ROOT)
    }
}
