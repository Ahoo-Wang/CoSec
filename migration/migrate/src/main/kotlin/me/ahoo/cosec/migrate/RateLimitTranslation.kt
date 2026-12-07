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

package me.ahoo.cosec.migrate

import me.ahoo.cosec.annotations.InternalCoSecApi
import me.ahoo.cosec.engine.RateLimitSource
import me.ahoo.cosec.migrate.v7.limiter.RateLimitRule
import me.ahoo.cosec.migrate.v7.serialization.V7JsonSerializer
import me.ahoo.cosec.spi.snapshot.SnapshotKey
import tools.jackson.databind.JsonNode

/** The rules of the document of [key]: the 7.x rules are global, so the platform's, in their 7.x buckets (§8.1). */
internal fun List<ConvertedRateLimit>.of(key: SnapshotKey): List<RateLimitSource> =
    if (key == SnapshotKey.Platform) map(ConvertedRateLimit::toSource) else emptyList()

/** Translates rate limit rules with the statement translation, reading their conditions in the DENY direction. */
internal class RateLimitTranslation(
    private val statements: StatementTranslator,
    private val reject: (RejectionKind, String, String) -> Unit,
    private val note: (SemanticChange) -> Unit,
) {
    fun translate(entry: Source7x.Entry, tree: JsonNode): ConvertedRateLimit? {
        val decoded = try {
            V7JsonSerializer.treeToValue(tree, RateLimitRule::class.java)
        } catch (@Suppress("TooGenericExceptionCaught") error: Exception) {
            reject(
                RejectionKind.UNDECODABLE,
                entry.location,
                "rate limit rule [${entry.id}] is not in the 7.x format: ${error.message}. $OLDER_VERSION"
            )
            null
        } catch (error: LinkageError) {
            reject(
                RejectionKind.UNDECODABLE,
                entry.location,
                "rate limit rule [${entry.id}] needs a class missing from the classpath (${error.message})"
            )
            null
        }
        // An unmatched or narrowed rule lets requests escape their limit: its condition limits, like a DENY.
        val statement = statements.statement(tree, entry.location, entry.id, direction = true)
        val keyPart = tree.get("key")?.takeIf { it.isString }?.asString()
        val key = if (keyPart == null) {
            null
        } else {
            translateKey(keyPart, "${entry.location}.key") ?: return null
        }
        if (decoded == null || statement == null) {
            return null
        }
        note(
            SemanticChange(
                "RATE-LIMIT",
                entry.location,
                "rate limit rule [${entry.id}] translated into the platform document's rateLimits; it is applied as an " +
                    "obligation of a Permit (RFC 0006 §8)",
            ),
        )
        return ConvertedRateLimit(
            entry.id,
            statement,
            key,
            decoded.rateLimit.permitsPerSecond,
            decoded.rateLimit.windowSeconds,
            decoded.strictFailure,
        )
    }

    private fun translateKey(part: String, location: String): String? {
        // A bucket per address: one address spelled two ways shares a bucket, which limits more, not less.
        if (part == Parts.REMOTE_IP) {
            return "environment.ip"
        }
        val mapped = Parts.of(part) ?: run {
            reject(RejectionKind.CONDITION_NOT_TRANSLATED, location, Parts.reason(part))
            return null
        }
        if (mapped.setBy7x != null) {
            val rewrite = if (mapped.part == Parts.IP_REGION) {
                "rewrite the key with one of ${Parts.IP2REGION_ATTRIBUTES.joinToString()}"
            } else {
                "rewrite the key with an ext.* attribute of an AttributeProvider"
            }
            reject(
                RejectionKind.CONDITION_NOT_TRANSLATED,
                location,
                "rate limit key [${mapped.part}] was set by ${mapped.setBy7x}, and 8.0 sets no such " +
                    "attribute (every request would share one bucket); $rewrite",
            )
            return null
        }
        return mapped.attribute
    }
}
