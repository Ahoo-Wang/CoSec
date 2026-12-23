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

import me.ahoo.cosec.annotations.InternalCoSecApi
import org.springframework.cloud.gateway.filter.factory.cache.keygenerator.CacheKeyGenerator
import org.springframework.web.server.ServerWebExchange

/**
 * The keys of Spring Cloud Gateway's response cache (`LocalResponseCache`), told apart by caller. The cache does so by the
 * request's `Authorization` header and cookies, which CoSec's filter has removed by the time the cache reads them, so
 * without this a response made for one caller answers every other one (`IDN-8`). The key [delegate] makes is preceded by a
 * digest, of a fixed length, of the caller CoSec decided on: its tenant, id, credential, app, space and roles, on every
 * dispatch the request went through. Anonymous requests share; a principal without a credential shares with no one.
 *
 * The forms that take a request alone say nothing of a caller; the cache does not use them.
 */
@InternalCoSecApi
class CallerCacheKeyGenerator(private val delegate: CacheKeyGenerator) : CacheKeyGenerator() {
    override fun generateMetadataKey(exchange: ServerWebExchange, vararg varyHeaders: String): String =
        delegate.generateMetadataKey(exchange, *varyHeaders).of(exchange)

    override fun generateKey(exchange: ServerWebExchange, vararg varyHeaders: String): String =
        delegate.generateKey(exchange, *varyHeaders).of(exchange)

    override fun generateKey(exchange: ServerWebExchange, varyHeaders: List<String>): String =
        delegate.generateKey(exchange, varyHeaders).of(exchange)

    private fun String.of(exchange: ServerWebExchange): String =
        PermittedExchange.callersOf(exchange)?.let { "$it $this" } ?: this
}
