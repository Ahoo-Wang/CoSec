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
package me.ahoo.cosec.gateway

import org.springframework.cloud.gateway.support.ServerWebExchangeUtils.CACHED_SERVER_HTTP_REQUEST_DECORATOR_ATTR
import org.springframework.core.io.buffer.DataBuffer
import org.springframework.http.server.reactive.ServerHttpRequest
import org.springframework.http.server.reactive.ServerHttpRequestDecorator
import org.springframework.web.server.ServerWebExchange
import reactor.core.publisher.Flux

/**
 * This exchange, reading its body from the request a `ReadBody` route predicate kept, if one ran, matched or not. Spring
 * Cloud Gateway would put that request, the client's as it came, back in place of the one CoSec's filters hand on
 * (`AdaptCachedBodyGlobalFilter`), with the identity, the credentials and the method overrides they removed. Only its body
 * is needed, since the server's has been read: so the body is taken here, and nothing is left to put back.
 */
internal fun ServerWebExchange.withTheBodyRead(): ServerWebExchange {
    val kept = attributes.remove(CACHED_SERVER_HTTP_REQUEST_DECORATOR_ATTR) as? ServerHttpRequest ?: return this
    val received = object : ServerHttpRequestDecorator(request) {
        override fun getBody(): Flux<DataBuffer> = kept.body
    }
    return mutate().request(received).build()
}
