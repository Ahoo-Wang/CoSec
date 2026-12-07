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

@file:OptIn(ExperimentalCoSecApi::class, InternalCoSecApi::class)

package me.ahoo.cosec.control.api

import me.ahoo.cosec.annotations.ExperimentalCoSecApi
import me.ahoo.cosec.annotations.InternalCoSecApi
import me.ahoo.cosec.control.change.ChangeRejectedException
import me.ahoo.cosec.control.change.ControlStatus.GONE
import me.ahoo.cosec.control.lifecycle.WorkBudget
import me.ahoo.cosec.control.store.Revisions
import me.ahoo.cosec.document.PolicyDocument
import me.ahoo.cosec.model.TenantId
import me.ahoo.cosec.spi.snapshot.SnapshotDigest
import me.ahoo.cosec.spi.snapshot.SnapshotDocument
import me.ahoo.cosec.spi.snapshot.SnapshotKey

/**
 * The documents a request of the control API reads, from the cache or the revisions: the head of a key, and a retained
 * revision of it.
 *
 * It reads whatever is stored and takes no operator: **each caller holds the authority for the key it asks for** before
 * it asks (`ChangeAuthority.require`/`holds`), as the control plane's reads, simulations and analyses do. Each names
 * the tenant of whoever asks ([caller][held]), which what a read costs is charged to (`CTL-85`, DR2-F-2).
 */
internal class RetainedDocuments(
    private val revisions: Revisions,
    private val cache: DocumentCache,
    /** What a document the cache will not keep costs this call, held before it is decoded (`CTL-85`). */
    private val work: WorkBudget,
) {
    /**
     * The head of [key] from the cache, decoded and compiled once for its content (RC1-41); null when it has none. What it
     * costs, when the cache will not keep it, is [caller]'s: the tenant of whoever asks.
     */
    suspend fun held(key: SnapshotKey, caller: TenantId): Held? = entry(key, caller)?.let { Held(it.document, it) }

    suspend fun entry(key: SnapshotKey, caller: TenantId): DocumentCache.Entry? {
        val stored = revisions.stored(key) ?: return null
        cache.get(key, stored.digest)?.let { return it }
        return load(key, stored.digest, stored.document, caller)
    }

    /**
     * [key] at [revision], as [retained] reads it: 410 when it is no longer kept. Cached by its digest like a head
     * (DR1-F-4): a retained revision's content never changes, the cache is bounded by the heap it holds, so repeating an
     * explanation at one revision compiles it once instead of on every call.
     */
    suspend fun retainedHeld(key: SnapshotKey, revision: Long, caller: TenantId): Held {
        val digest = revisions.retainedDigest(key, revision) ?: throw gone(key, revision)
        cache.get(key, digest)?.let { return Held(it.document, it) }
        val record = revisions.record(key, digest) ?: throw gone(key, revision)
        val entry = load(key, digest, record, caller)
        return Held(entry.document, entry)
    }

    /**
     * Decodes [record] and puts it in [cache], holding its weight in [work] whenever the cache will not keep it: by
     * stored size before decoding, and by its derived weight ([DocumentCache.weighedBytes]) after decoding so a small
     * document with large role expansions is charged by the same admission rule the cache uses (`CTL-85`).
     */
    private suspend fun load(
        key: SnapshotKey,
        digest: SnapshotDigest,
        record: SnapshotDocument,
        caller: TenantId,
    ): DocumentCache.Entry {
        val size = record.bodySize
        val preCharged = charge(caller, size.toLong())
        val document = revisions.decode(key, record)
        val weighed = cache.weighedBytes(size, document)
        charge(caller, weighed, preCharged)
        return cache.put(key, digest, size, document, weighed)
    }

    /**
     * A document of [weighed] bytes the cache will not keep is decoded and compiled for this call alone: its weight is
     * held until the call ends, charged to [caller], the tenant of whoever asks, whichever document it is (`CTL-85`,
     * DR2-F-2): a tenant's `explain` of the platform's or an app's revisions waits in its own turn, never in the
     * platform's operators'. One the cache keeps costs nothing here: the cache's own bound holds it.
     */
    private suspend fun charge(caller: TenantId, weighed: Long, alreadyHeld: Long = 0L): Long {
        if (cache.admits(weighed)) return alreadyHeld
        val total = weighed * (DocumentCache.DECODED_FACTOR + DocumentCache.COMPILED_FACTOR)
        if (total > alreadyHeld) {
            work.hold(caller.value, total - alreadyHeld)
        }
        return total
    }

    suspend fun retained(key: SnapshotKey, revision: Long): PolicyDocument =
        revisions.revision(key, revision) ?: throw gone(key, revision)

    /**
     * Names neither the document nor the revision: `explain` with `at` reads the platform's and an app's documents too,
     * which the caller may not read, and a detail naming them would tell which of their revisions are retained (DR1-F-13).
     */
    @Suppress("UnusedParameter")
    private fun gone(key: SnapshotKey, revision: Long) = ChangeRejectedException(
        GONE,
        "a revision this call reads is no longer retained"
    )
}
