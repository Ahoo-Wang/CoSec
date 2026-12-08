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

@file:OptIn(InternalCoSecApi::class, ExperimentalCoSecApi::class)

package me.ahoo.cosec.runtime.snapshot

import me.ahoo.cosec.annotations.ExperimentalCoSecApi
import me.ahoo.cosec.annotations.InternalCoSecApi
import me.ahoo.cosec.document.SnapshotDocuments
import me.ahoo.cosec.model.Memberships
import me.ahoo.cosec.model.TenantId
import me.ahoo.cosec.model.scope.HostScope
import me.ahoo.cosec.model.scope.Scope
import me.ahoo.cosec.model.scope.ScopeResolution
import me.ahoo.cosec.model.scope.ScopeResolver
import me.ahoo.cosec.model.scope.ScopeSubject
import me.ahoo.cosec.spi.snapshot.InMemorySnapshotDocumentStore
import me.ahoo.cosec.spi.snapshot.SnapshotDocument
import me.ahoo.cosec.spi.snapshot.SnapshotKey
import me.ahoo.test.asserts.assert
import org.junit.jupiter.api.Test
import java.time.Duration
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * `SNP-2`: [PlatformCompiler.compile] is pure; live `platformRevision`/`inputs` and `recompile()` are applied strictly
 * when [SnapshotKey.Platform] actually installs on the Platform key's serialized drain, so timed-out/abandoned/stale
 * Platform compilations can never clobber active limits or declared attributes.
 */
class PlatformCompilerInstallTest {
    private val store = InMemorySnapshotDocumentStore()
    private val acme = SnapshotKey.Tenant("acme")

    private fun document(revision: Long, body: String): SnapshotDocument {
        val text = """{"schema":2,"revision":$revision,"publishedAt":"2026-10-27T00:00:00Z"$body}"""
        return SnapshotDocuments.read(text.encodeToByteArray())
    }

    private fun scope(tenant: String): Scope {
        val memberships = Memberships(Memberships.Source.CLAIMS, emptyMap(), emptyList())
        val subject = ScopeSubject(TenantId(tenant), true, memberships)
        return (ScopeResolver.resolve(subject, "", HostScope(null)) as ScopeResolution.Resolved).scope
    }

    @Test
    fun `compile is pure and never mutates live inputs or platform revision on its own`() {
        val compiler = PlatformCompiler()
        val initial = compiler.current
        compiler.compile(SnapshotKey.Platform, document(1, DECLARES_A))
        compiler.current.assert().isSameAs(initial)
        compiler.against(acme).assert().contains("default limits")
    }

    @Test
    fun `an abandoned platform compilation never clobbers the installed platform inputs`() {
        store.put(SnapshotKey.Platform, document(1, DECLARES_A))
        store.put(acme, document(1, READS_A))
        val compiler = PlatformCompiler()
        val rev2Compiling = CountDownLatch(1)
        val releaseRev2 = CountDownLatch(1)
        val rev2Returned = CountDownLatch(1)
        compiler.afterPlatformCompile = { doc ->
            if (doc.revision == 2L) {
                rev2Compiling.countDown()
                releaseRev2.await(10, TimeUnit.SECONDS)
                rev2Returned.countDown()
            }
        }
        val elapsed = ManualNanoTime()
        val options = SnapshotOptions(revalidateInterval = QUIET_PASS, compileThreads = 2)
        DocumentSnapshots.source(store, compiler, options).use { source ->
            source.nanoTime = elapsed
            compiler.bind(source)
            val views = DocumentSnapshotViews(source, platformRequired = true)
            source.load().join()
            val key = ViewKey.of(scope("acme"), blocked = false)
            views.load(key).join().unresolved.assert().isEmpty()
            val liveAfterRev1 = compiler.current

            // Publish rev 2 (drops attribute A), start reload, and hold its compilation past its compile deadline.
            store.put(SnapshotKey.Platform, document(2, ""))
            val timedOutReload = source.reload(SnapshotKey.Platform)
            rev2Compiling.await(10, TimeUnit.SECONDS).assert().isTrue()
            elapsed.advance(options.storeReadTimeout.plusSeconds(1))
            source.tick()
            val kept = timedOutReload.get(10, TimeUnit.SECONDS)
            // Timed-out reload keeps rev 1 installed.
            kept.revision.assert().isEqualTo(1L)

            // Publish rev 3 (declares A and B) while rev 2 is still abandoned on thread T1; rev 3 installs cleanly.
            store.put(SnapshotKey.Platform, document(3, DECLARES_A_AND_B))
            val installedRev3 = source.reload(SnapshotKey.Platform).get(10, TimeUnit.SECONDS)
            installedRev3.revision.assert().isEqualTo(3L)
            val liveAfterRev3 = compiler.current
            liveAfterRev3.assert().isNotSameAs(liveAfterRev1)
            compiler.against(acme).assert().contains("platform revision 3")

            // Now let abandoned rev 2 finish and offer its stale KeyEvent.Compiled; it must be dropped without side effects.
            releaseRev2.countDown()
            rev2Returned.await(10, TimeUnit.SECONDS).assert().isTrue()
            // Force a drain on the Platform key to ensure the stale Compiled event has been processed and dropped.
            source.reload(SnapshotKey.Platform).get(10, TimeUnit.SECONDS).revision.assert().isEqualTo(3L)

            compiler.current.assert().isSameAs(liveAfterRev3)
            compiler.against(acme).assert().contains("platform revision 3")
            source.reload(acme).get(10, TimeUnit.SECONDS)
            views.load(key).join().let {
                it.tenant.assert().isNotNull()
                it.unresolved.assert().isEmpty()
            }
        }
    }

    @Test
    fun `an abandoned platform compilation with no successor never clobbers rev 1`() {
        store.put(SnapshotKey.Platform, document(1, DECLARES_A))
        store.put(acme, document(1, READS_A))
        val compiler = PlatformCompiler()
        val rev2Compiling = CountDownLatch(1)
        val releaseRev2 = CountDownLatch(1)
        val rev2Returned = CountDownLatch(1)
        compiler.afterPlatformCompile = { doc ->
            if (doc.revision == 2L) {
                rev2Compiling.countDown()
                releaseRev2.await(10, TimeUnit.SECONDS)
                rev2Returned.countDown()
            }
        }
        val elapsed = ManualNanoTime()
        val options = SnapshotOptions(revalidateInterval = QUIET_PASS, compileThreads = 2)
        DocumentSnapshots.source(store, compiler, options).use { source ->
            source.nanoTime = elapsed
            compiler.bind(source)
            val views = DocumentSnapshotViews(source, platformRequired = true)
            source.load().join()
            val key = ViewKey.of(scope("acme"), blocked = false)
            views.load(key).join().unresolved.assert().isEmpty()
            val liveAfterRev1 = compiler.current

            // Publish rev 2 (drops A) and hold its compile past storeReadTimeout so the load is abandoned.
            store.put(SnapshotKey.Platform, document(2, ""))
            val timedOutReload = source.reload(SnapshotKey.Platform)
            rev2Compiling.await(10, TimeUnit.SECONDS).assert().isTrue()
            elapsed.advance(options.storeReadTimeout.plusSeconds(1))
            source.tick()
            timedOutReload.get(10, TimeUnit.SECONDS).revision.assert().isEqualTo(1L)

            // Restore rev 1 in store before releasing T1 so a subsequent reload confirms rev 1.
            store.put(SnapshotKey.Platform, document(1, DECLARES_A))
            releaseRev2.countDown()
            rev2Returned.await(10, TimeUnit.SECONDS).assert().isTrue()
            // Sync Platform drain.
            source.reload(SnapshotKey.Platform).get(10, TimeUnit.SECONDS).revision.assert().isEqualTo(1L)

            compiler.current.assert().isSameAs(liveAfterRev1)
            compiler.against(acme).assert().contains("platform revision 1")
            source.reload(acme).get(10, TimeUnit.SECONDS)
            views.load(key).join().let {
                it.tenant.assert().isNotNull()
                it.unresolved.assert().isEmpty()
            }
        }
    }

    private companion object {
        val QUIET_PASS: Duration = Duration.ofSeconds(50)
        const val DECLARES_A = ""","attributes":[{"path":"ext.geo.inFence","type":"bool"}]"""
        const val DECLARES_A_AND_B =
            ""","attributes":[{"path":"ext.geo.inFence","type":"bool"},{"path":"ext.geo.tier","type":"string"}]"""
        const val READS_A =
            ""","policies":[{"id":"fence","statements":[{"effect":"deny","action":"order:read",""" +
                """"condition":{"eq":["ext.geo.inFence",true]}}]}]"""
    }
}
