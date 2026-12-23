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
import me.ahoo.cosec.runtime.http.CoSecParameters
import org.springframework.http.HttpHeaders

/**
 * The request headers a gateway answers for (`PIP-31`): the identity and the request's id, which it writes, the
 * parameters it decided on, the caller's credentials ([credentialHeaders]) and the method overrides, which it removes.
 *
 * A backend may read more than one name as each of them. Servers that hand headers on as CGI variables (Rack on Puma,
 * uWSGI, some of PHP's and Python's) turn every `-` into `_`, and some every other separator too, so `CoSec_Identity` is
 * `CoSec-Identity` to them, and to the gateway a header it has never looked at. So another spelling of an owned name,
 * with another character in the place of a separator, is never forwarded. One with more or fewer characters is another
 * variable to such a server too, and goes on.
 */
internal class OwnedHeaders(
    /** The headers the pipeline reads a credential from; null where none decides: then only the identity is owned. */
    credentialHeaders: Set<String>?,
) {
    private val names: Array<String> = if (credentialHeaders == null) {
        arrayOf(IdentityCodec.HEADER)
    } else {
        (PipelineGatewayFilter.METHOD_OVERRIDE_HEADERS.asList() + WRITTEN_OR_READ + credentialHeaders).toTypedArray()
    }

    /** The names in [headers] that are another spelling of an owned one; null without any. */
    fun otherSpellings(headers: HttpHeaders): List<String>? {
        var found: ArrayList<String>? = null
        // The keys as they are stored: headerNames() builds a map of the names on every call, 4 kB for a dozen headers,
        // and this runs on every request the gateway sends (EdgeRequestBenchmark.gatewayLastHop). Spring 7 marks the
        // method for removal: go back to headerNames() before the Spring version that removes it.
        @Suppress("DEPRECATION")
        for (name in headers.asMultiValueMap().keys) {
            if (isOtherSpelling(name)) {
                (found ?: ArrayList<String>(1).also { found = it }).add(name)
            }
        }
        return found
    }

    private fun isOtherSpelling(name: String): Boolean {
        var other = false
        for (owned in names) {
            if (name.equals(owned, ignoreCase = true)) return false
            other = other || spells(name, owned)
        }
        return other
    }

    private fun spells(name: String, owned: String): Boolean {
        if (name.length != owned.length) return false
        for (index in name.indices) {
            if (folded(name[index]) != folded(owned[index])) return false
        }
        return true
    }

    /** A letter in lower case, a digit as it is, and one character for everything between them. */
    private fun folded(char: Char): Char = when (char) {
        in 'a'..'z', in '0'..'9' -> char
        in 'A'..'Z' -> char + ('a' - 'A')
        else -> '-'
    }

    private companion object {
        val WRITTEN_OR_READ = listOf(
            IdentityCodec.HEADER,
            CoSecParameters.REQUEST_ID,
            CoSecParameters.SPACE_ID,
            CoSecParameters.DEVICE_ID,
        )
    }
}
