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
import org.springframework.cloud.gateway.filter.GatewayFilterChain
import org.springframework.cloud.gateway.filter.GlobalFilter
import org.springframework.core.Ordered
import org.springframework.web.server.ServerWebExchange
import reactor.core.publisher.Mono

/**
 * Strips `CoSec-Identity` from every request a gateway route matched, first of all filters and whatever else is
 * configured: a reserved header a client sends is a forged identity. As a `GlobalFilter` it runs on gateway routes only:
 * a handler of the host's own (STA-13) sees the header as sent, and the control routes strip it through the pipeline's
 * permit (`Outcome.forward`). On whenever `cosec-gateway` is present, whatever the mode or
 * `cosec.enabled`: without the pipeline filter, a backend still never sees a client's identity.
 */
class IdentityStripFilter @InternalCoSecApi constructor() : GlobalFilter, Ordered {
    override fun filter(exchange: ServerWebExchange, chain: GatewayFilterChain): Mono<Void> {
        // Here as well as in the pipeline filter: a filter between the two may answer the request itself.
        PermittedExchange.revoke(exchange)
        val received = exchange.withTheBodyRead()
        if (!received.request.headers.containsHeader(IdentityCodec.HEADER)) {
            return chain.filter(received)
        }
        val stripped = received.mutate().request {
            it.headers { headers ->
                headers.remove(
                    IdentityCodec.HEADER
                )
            }
        }.build()
        return chain.filter(stripped)
    }

    override fun getOrder(): Int = ORDER

    @InternalCoSecApi
    companion object {
        /** Before the pipeline filter ([PipelineGatewayFilter.AUTHORIZATION_GATEWAY_FILTER_ORDER]) and anything else. */
        const val ORDER = Ordered.HIGHEST_PRECEDENCE
    }
}
