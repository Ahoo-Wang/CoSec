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

package me.ahoo.cosec.migrate

import io.lettuce.core.RedisURI
import kotlinx.coroutines.runBlocking
import me.ahoo.cocache.core.CacheRuntime
import me.ahoo.cocache.core.CoCacheFactory
import me.ahoo.cocache.redis.RedisBackend
import me.ahoo.cosec.annotations.ExperimentalCoSecApi
import me.ahoo.cosec.annotations.InternalCoSecApi
import me.ahoo.cosec.cocache.CoSecCacheSpecs
import me.ahoo.cosec.cocache.control.CoCacheControlStore
import me.ahoo.cosec.cocache.snapshot.createPolicySnapshotCache
import me.ahoo.cosec.control.change.ownerOf
import me.ahoo.cosec.control.store.AppList
import me.ahoo.cosec.control.store.HeadWrite
import me.ahoo.cosec.control.store.Publication
import me.ahoo.cosec.control.store.ReferrerEntry
import me.ahoo.cosec.control.store.RevisionIndex
import me.ahoo.cosec.control.store.Revisions
import me.ahoo.cosec.document.Actor
import me.ahoo.cosec.document.PolicyDefinition
import me.ahoo.cosec.document.PolicyDocument
import me.ahoo.cosec.document.PolicyDocumentCodec
import me.ahoo.cosec.document.ProvenanceKind
import me.ahoo.cosec.document.SnapshotDocuments
import me.ahoo.cosec.engine.StatementSource
import me.ahoo.cosec.migrate.Fixtures7x.policy
import me.ahoo.cosec.model.Binding
import me.ahoo.cosec.model.BindingId
import me.ahoo.cosec.model.BindingScope
import me.ahoo.cosec.model.Effect
import me.ahoo.cosec.model.Match
import me.ahoo.cosec.model.PolicyId
import me.ahoo.cosec.model.PrincipalId
import me.ahoo.cosec.model.RoleId
import me.ahoo.cosec.model.SubjectRef
import me.ahoo.cosec.model.TenantId
import me.ahoo.cosec.spi.snapshot.SnapshotKey
import me.ahoo.test.asserts.assert
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import java.io.ByteArrayOutputStream
import java.io.PrintStream
import java.nio.file.Files
import java.nio.file.Path
import java.time.Instant
import java.util.UUID

class MigrateMainTest {
    @TempDir
    lateinit var temp: Path

    private fun run(args: String): Pair<Int, String> {
        val out = ByteArrayOutputStream()
        val code = PrintStream(
            out,
            true,
            Charsets.UTF_8
        ).use { MigrateMain.run(args.split(' ').filter { it.isNotEmpty() }, it) }
        return code to out.toString(Charsets.UTF_8)
    }

    private fun export(policies: String = "[]"): Path {
        val directory = Files.createDirectories(temp.resolve("export"))
        Files.writeString(directory.resolve(ExportDirectory.POLICIES_FILE), policies)
        Files.writeString(directory.resolve(ExportDirectory.GLOBAL_POLICIES_FILE), "[]")
        Files.writeString(directory.resolve(ExportDirectory.APP_ROLE_PERMISSIONS_FILE), "[]")
        return directory
    }

    @ParameterizedTest
    @ValueSource(
        strings = [
            "",
            "verify --in x",
            "convert --out x",
            "convert --from-files a --from-redis b --out x",
            "convert --from-files a",
            "convert --from-files a --out x --partition tenant",
            "convert --from-files a --out x --root-expires-at tomorrow",
            "convert --from-files a --out x --unknown y",
            "convert --from-files a --out x --root-enabled --root-enabled",
            "convert --from-files a --out x --out y",
            "convert --from-files",
            "convert from-files",
            "publish --in x",
            "bootstrap --to-redis redis://localhost:6379",
            "repair-references",
            "repair-references --key-prefix cosec",
            "repair-references --cluster",
            "verify-chain",
            "verify-chain --document platform",
            "verify-chain --to-redis redis://localhost:6379 --document nope",
            "verify-chain --to-redis redis://localhost:6379 --document app:",
            "check-patterns",
            "check-patterns --to-redis redis://localhost:6379 --document nope",
            "check-patterns --to-redis redis://localhost:6379 --limit 1",
            "convert --from-files a --out x --cluster",
            "api-keys --redis redis://localhost:6379 --out x --cluster",
            "partition plan --out x",
            "api-keys --out x",
            // A value left out is not the next option (#1399).
            "convert --from-files --out x",
            "convert --from-files a --out",
            "api-keys --redis redis://localhost:6379 --out x --role-prefix --dry-run",
            "convert --from-files a --out x --partition --partition",
            // A flag takes no value.
            "api-keys --redis redis://localhost:6379 --out x --dry-run=false",
        ],
    )
    fun `usage errors exit with 2`(args: String) {
        val (code, output) = run(args)
        code.assert().describedAs(output).isEqualTo(MigrateMain.USAGE)
        output.assert().contains("Usage:")
    }

    /** `IDN-38`: the first administrator is someone; a blank id is a usage error before Redis is reached. */
    @Test
    fun `a blank platform administrator is a usage error`() {
        val (code, output) = run("bootstrap --to-redis $REDIS --key-prefix blank --platform-admin=\t")
        code.assert().describedAs(output).isEqualTo(MigrateMain.USAGE)
        output.assert().contains("--platform-admin is blank")
    }

    @Test
    fun `a blank key prefix is a usage error before Redis is reached`() {
        for (
        args in listOf(
            listOf("api-keys", "--redis", REDIS, "--key-prefix=", "--out", "x", "--dry-run"),
            listOf("api-keys", "--redis", REDIS, "--key-prefix", "   ", "--out", "x", "--dry-run"),
            listOf("api-keys", "--redis", REDIS, "--key-prefix=:", "--out", "x", "--dry-run"),
            listOf("convert", "--from-redis", REDIS, "--key-prefix=", "--out", "x"),
            listOf("publish", "--to-redis", REDIS, "--key-prefix=", "--in", "x"),
            listOf("bootstrap", "--to-redis", REDIS, "--key-prefix=", "--platform-admin", "alice"),
            listOf("repair-references", "--to-redis", REDIS, "--key-prefix="),
        )
        ) {
            val out = ByteArrayOutputStream()
            val code = PrintStream(out, true, Charsets.UTF_8).use { MigrateMain.run(args, it) }
            val printed = out.toString(Charsets.UTF_8)
            code.assert().describedAs(printed).isEqualTo(MigrateMain.USAGE)
            printed.assert().contains("--key-prefix is blank")
        }
    }

    @Test
    fun `a missing value says which option lacks it and how to give a value that starts with two dashes`() {
        val (code, output) = run("convert --from-files a --out --partition platform")

        code.assert().isEqualTo(MigrateMain.USAGE)
        output.assert().contains("--out needs a value").contains("--out=value")
    }

    /** `--name=value` takes whatever follows the `=`, so a value may start with `--`; the command then judges it. */
    @Test
    fun `an attached value is a value, even one that starts with two dashes`() {
        val (code, output) = run("convert --from-files a --out x --partition=--platform")

        code.assert().isEqualTo(MigrateMain.USAGE)
        output.assert().contains("--partition is platform or by-owner, not [--platform]")
        run("convert --from-files=a --out x --partition=by-owner").second.assert().doesNotContain("needs a value")
        run("convert --from-files a --out x --out=y").second.assert().contains("--out is given twice")
    }

    /** A flag is on or off: given twice and given a value are two different mistakes, and each is said as such. */
    @Test
    fun `a flag given twice and a flag given a value are told apart`() {
        val twice = run("publish --to-redis redis://localhost:6379 --in x --resume --resume")
        twice.first.assert().isEqualTo(MigrateMain.USAGE)
        twice.second.assert().contains("--resume is given twice.").doesNotContain("takes no value")
        val valued = run("publish --to-redis redis://localhost:6379 --in x --resume=yes")
        valued.first.assert().isEqualTo(MigrateMain.USAGE)
        valued.second.assert().contains("--resume takes no value.").doesNotContain("given twice")
        // Both mistakes at once: the value is the first to say.
        run("publish --to-redis redis://localhost:6379 --in x --resume --resume=yes").second.assert()
            .contains("--resume takes no value.")
        run("publish --to-redis redis://localhost:6379 --in x --resume=yes --resume").second.assert()
            .contains("--resume takes no value.")
        // A flag given once, without a value, is no usage error.
        run("publish --to-redis redis://localhost:6379 --in x --resume").second.assert().doesNotContain("--resume ")
    }

    @Test
    fun `convert from files writes the documents`() {
        val out = temp.resolve("out")
        val (code, output) = run("convert --from-files ${export("[${policy("c")}]")} --out $out")
        code.assert().describedAs(output).isEqualTo(MigrateMain.OK)
        output.assert().contains("attachablePolicies: 1")
        Files.isRegularFile(out.resolve(ConvertedDirectory.PLATFORM_FILE)).assert().isTrue()
    }

    /** RC1-27: the options that wrote break-glass are gone, and say what to do instead. */
    @Test
    fun `the root and break-glass options are gone, and say what to do instead`() {
        for (args in listOf(
            "convert --from-files ${export()} --out ${temp.resolve("out")} --root-enabled",
            "convert --from-files ${export()} --out ${temp.resolve("out")} --root-expires-at 2026-12-31T00:00:00Z",
            "publish --to-redis $REDIS --in ${temp.resolve("out")} --break-glass-max-duration PT4H",
        )) {
            val (code, output) = run(args)
            code.assert().describedAs(output).isEqualTo(MigrateMain.USAGE)
            output.assert().contains("writes no break-glass binding").contains("by two people")
        }
    }

    /** RC1-27: publish refuses converted documents that hold a break-glass binding, and writes nothing. */
    @Test
    fun `publish refuses a break-glass binding and writes nothing`() {
        val converted = Converter().convert(Fixtures7x.source(listOf("p" to Fixtures7x.policy("p"))), ConvertOptions())
        val platform = converted.documents.getValue(SnapshotKey.Platform)
        val glass = Binding(
            BindingId("root"),
            SubjectRef.Principal(TenantId.PLATFORM, PrincipalId("cosec")),
            BindingScope(Match.Any, Match.Any),
            me.ahoo.cosec.engine.BuiltinPolicies.ROOT,
            expiresAt = Instant.now().plusSeconds(3600).toEpochMilli(),
            breakGlass = true,
        )
        val withGlass = PolicyDocument(
            platform.kind,
            platform.owner,
            platform.revision,
            platform.publishedAt,
            platform.policies,
            platform.bindings + glass,
        )
        val input = temp.resolve("converted")
        ConvertedDirectory.write(
            Conversion(mapOf(SnapshotKey.Platform to withGlass), converted.provenance, converted.report),
            input
        )
        val keyPrefix = "migrate-test:${UUID.randomUUID()}"
        val (code, output) = run("publish --to-redis $REDIS --key-prefix $keyPrefix --in $input")
        code.assert().describedAs(output).isEqualTo(MigrateMain.FAILED)
        output.assert().contains("writes no break-glass binding").contains("Nothing was written")
        controlStore(keyPrefix) { store -> store.documents().assert().isEmpty() }
    }

    @Test
    fun `a by-owner partition converts`() {
        val out = temp.resolve("out")
        val (code, output) = run(
            "convert --from-files ${export("[${policy("c", tenantId = "acme")}]")} --out $out --partition by-owner",
        )
        code.assert().describedAs(output).isEqualTo(MigrateMain.OK)
        output.assert().contains("semantic change C5")
        Files.isRegularFile(out.resolve("tenants/acme.json")).assert().isTrue()
    }

    @Test
    fun `a failure that is not the data's exits with 1`() {
        val (code, output) = run("convert --from-files ${temp.resolve("absent")} --out ${temp.resolve("out")}")
        code.assert().isEqualTo(MigrateMain.FAILED)
        output.assert().contains("Failed:")
        run(
            "publish --to-redis redis://localhost:6379 --in ${temp.resolve("absent")}"
        ).first.assert().isEqualTo(MigrateMain.FAILED)
    }

    /** The control plane's store on the local Redis under [keyPrefix], as the commands build it. */
    private fun <T> controlStore(keyPrefix: String, block: suspend (CoCacheControlStore) -> T): T =
        RedisBackend.standalone(RedisURI.create(REDIS)).use { backend ->
            CacheRuntime.builder().backend(backend).build().use { runtime ->
                val factory = CoCacheFactory(runtime)
                val heads = factory.createPolicySnapshotCache(CoSecCacheSpecs.policySnapshot(keyPrefix))
                runBlocking { block(CoCacheControlStore.create(factory, heads, keyPrefix)) }
            }
        }

    private fun document(key: SnapshotKey, policies: List<String>, bindings: List<String> = emptyList()): PolicyDocument {
        val (kind, owner) = ownerOf(key)
        return PolicyDocument(
            kind,
            owner,
            1,
            Instant.now(),
            policies.map {
                PolicyDefinition(
                    PolicyId(it),
                    false,
                    null,
                    listOf(StatementSource("", Effect.ALLOW, listOf("*")))
                )
            },
            bindings.map {
                Binding(
                    BindingId(it),
                    SubjectRef.Role(null, RoleId("staff")),
                    BindingScope(Match.Any, Match.Any),
                    PolicyId(it)
                )
            },
        )
    }

    /** RC1-9: after the upgrade, the tenants' own policy ids enter the back-reference index. */
    @Test
    fun `repair-references adds what the heads refer to, adds nothing again, and fails on a head it cannot read`() {
        val keyPrefix = "migrate-test:${UUID.randomUUID()}"
        val acme = SnapshotKey.Tenant("acme")
        val own = PolicyId("own")
        controlStore(keyPrefix) { store ->
            val revisions = Revisions(store)
            val publication = Publication("c", ProvenanceKind.MIGRATE, Actor(TenantId.PLATFORM, PrincipalId("op")))
            revisions.publish(SnapshotKey.Platform, null, document(SnapshotKey.Platform, listOf("shared")), publication)
            revisions.publish(acme, null, document(acme, listOf("own"), listOf("shared", "own")), publication)
            // As published before the upgrade: acme's own id is not in the index.
            store.removeReferrers(SnapshotKey.Platform, own, store.referrers(SnapshotKey.Platform, own))
            // ... and its forward record does not hold it either: the repair reads the record, never the set (R2C-8).
            val index = store.index(acme)!!
            store.putIndex(
                acme,
                index.digest,
                index.value.copy(indexed = index.value.indexed.filterNot { it.policy == own })
            )
                .assert().isTrue()
        }
        val args = "repair-references --to-redis $REDIS --key-prefix $keyPrefix"
        val (code, output) = run(args)
        code.assert().describedAs(output).isEqualTo(MigrateMain.OK)
        output.assert().contains("Visited 2 document(s); added 1 reference(s).")
        controlStore(keyPrefix) { store ->
            store.referrers(SnapshotKey.Platform, own).assert().containsExactly(ReferrerEntry(acme, 1, true))
            store.referrers(SnapshotKey.Platform, PolicyId("shared")).assert().containsExactly(ReferrerEntry(acme, 1))
        }
        run(args).let { (again, out) ->
            again.assert().describedAs(out).isEqualTo(MigrateMain.OK)
            out.assert().contains("Visited 2 document(s); added 0 reference(s).")
        }
        // A listed document whose head does not decode (the strict codec refuses an unknown member) is named, and the
        // run fails; the others are still visited.
        val broken = SnapshotKey.Tenant("broken")
        controlStore(keyPrefix) { store ->
            store.putIndex(broken, null, RevisionIndex()).assert().isTrue()
            val body = """{"schema":${PolicyDocumentCodec.SCHEMA},"revision":1,"publishedAt":"2026-11-01T00:00:00Z","unknown":1}"""
            val garbage = SnapshotDocuments.read(body.encodeToByteArray())
            store.putHead(broken, null, garbage).assert().isInstanceOf(HeadWrite.Written::class.java)
        }
        val (failed, out) = run(args)
        failed.assert().describedAs(out).isEqualTo(MigrateMain.FAILED)
        out.assert().contains("FAILED tenant:broken").contains("Visited 3 document(s); added 0 reference(s).")
    }

    /** DOC-15: before an upgrade, the stored patterns the next version refuses, read from Redis; nothing is written. */
    @Test
    fun `check-patterns names a stored pattern the next version refuses, and exits with 1`() {
        val keyPrefix = "migrate-test:${UUID.randomUUID()}"
        val acme = SnapshotKey.Tenant("acme")
        controlStore(keyPrefix) { store ->
            store.putIndex(acme, null, RevisionIndex()).assert().isTrue()
            val body = """{"schema":${PolicyDocumentCodec.SCHEMA},"revision":1,"publishedAt":"2026-11-01T00:00:00Z",""" +
                """"policies":[{"id":"p","statements":[{"effect":"deny","action":"*","resource":"http:path:/a(1)"}]}]}"""
            store.putHead(acme, null, SnapshotDocuments.read(body.encodeToByteArray()))
                .assert().isInstanceOf(HeadWrite.Written::class.java)
        }
        val args = "check-patterns --to-redis $REDIS --key-prefix $keyPrefix"
        run(args).let { (code, output) ->
            code.assert().describedAs(output).isEqualTo(MigrateMain.FAILED)
            output.assert().contains("PATTERN tenant:acme $.policies[0].statements[0].resource: ")
                .contains("write http:path:/a\\(1\\)")
                .contains(
                    "Checked 1 document(s) and 0 open change(s): 1 pattern(s) to rewrite in 1 of them, 0 could not be read."
                )
        }
        run("$args --document app:order").let { (code, output) ->
            code.assert().describedAs(output).isEqualTo(MigrateMain.OK)
            output.assert().contains("ok app:order")
        }
        run("$args --prefix app:").let { (code, output) ->
            code.assert().describedAs(output).isEqualTo(MigrateMain.OK)
            output.assert().contains("Checked 0 document(s)")
        }
    }

    /** RFC 0007 §5.4: a revision record a failover lost is reported, and the run fails; nothing is written. */
    @Test
    fun `verify-chain names a document whose chain lost a record, and exits with 1`() {
        val keyPrefix = "migrate-test:${UUID.randomUUID()}"
        val acme = SnapshotKey.Tenant("acme")
        val publication = Publication("c", ProvenanceKind.MIGRATE, Actor(TenantId.PLATFORM, PrincipalId("op")))
        controlStore(keyPrefix) { store ->
            val revisions = Revisions(store)
            revisions.publish(SnapshotKey.Platform, null, document(SnapshotKey.Platform, listOf("shared")), publication)
            repeat(2) { revisions.publish(acme, revisions.head(acme), document(acme, emptyList()), publication) }
        }
        val args = "verify-chain --to-redis $REDIS --key-prefix $keyPrefix"
        run(args).let { (code, output) ->
            code.assert().describedAs(output).isEqualTo(MigrateMain.OK)
            output.assert().contains("ok tenant:acme: intact down to revision 1")
                .contains("Verified 2 document(s): 0 broken, 0 could not be read.")
        }
        val lost = controlStore(keyPrefix) { store ->
            val revisions = Revisions(store)
            revisions.history(acme).first { it.revision == 1L }.digest.also { store.removeRecord(acme, it) }
        }
        run(args).let { (code, output) ->
            code.assert().describedAs(output).isEqualTo(MigrateMain.FAILED)
            output.assert().contains("BROKEN tenant:acme: no record holds revision 1 ($lost)")
                .contains("ok platform: intact down to revision 1")
        }
        run("$args --document platform").let { (code, output) ->
            code.assert().describedAs(output).isEqualTo(MigrateMain.OK)
            output.assert().contains("Verified 1 document(s): 0 broken, 0 could not be read.")
        }
        // R2C-20's scope, from the command line: the parser knows --prefix and --limit.
        run("$args --prefix platform --limit 1").let { (code, output) ->
            code.assert().describedAs(output).isEqualTo(MigrateMain.OK)
            output.assert().contains("Verified 1 document(s): 0 broken, 0 could not be read.")
        }
    }

    /** RFC 0007 §5.8: a reference a lost publish indexed, which no head has, no longer blocks a removal once repaired. */
    @Test
    fun `repair-references removes what no head refers to`() {
        val keyPrefix = "migrate-test:${UUID.randomUUID()}"
        val acme = SnapshotKey.Tenant("acme")
        val shared = PolicyId("shared")
        val publication = Publication("c", ProvenanceKind.MIGRATE, Actor(TenantId.PLATFORM, PrincipalId("op")))
        controlStore(keyPrefix) { store ->
            val revisions = Revisions(store)
            revisions.publish(SnapshotKey.Platform, null, document(SnapshotKey.Platform, listOf("shared")), publication)
            revisions.publish(acme, null, document(acme, emptyList()), publication)
            // A publish of revision 2 indexed the reference and lost its race; another revision 2 has no such binding.
            store.addReferrer(SnapshotKey.Platform, shared, ReferrerEntry(acme, 2))
            revisions.publish(acme, revisions.head(acme), document(acme, emptyList()), publication)
        }
        val (code, output) = run("repair-references --to-redis $REDIS --key-prefix $keyPrefix")
        code.assert().describedAs(output).isEqualTo(MigrateMain.OK)
        output.assert().contains("Removed 1 reference(s) no head refers to.")
        controlStore(keyPrefix) { store ->
            store.referrers(SnapshotKey.Platform, shared).assert().isEmpty()
        }
    }

    /**
     * `MIG-4`: a store written before 8.0.0-beta.5 is converted: a back-reference value a head touches becomes a set, the
     * entries the heads define themselves are added and the converted ones a head no longer has are pruned, and the old
     * document list goes last. A second run converts nothing and changes nothing.
     */
    @Test
    fun `repair-references converts a store written before beta 5 and removes the old document list last`() {
        val keyPrefix = "migrate-test:${UUID.randomUUID()}"
        val acme = SnapshotKey.Tenant("acme")
        val shared = PolicyId("shared")
        val publication = Publication("c", ProvenanceKind.MIGRATE, Actor(TenantId.PLATFORM, PrincipalId("op")))
        controlStore(keyPrefix) { store ->
            val revisions = Revisions(store)
            revisions.publish(SnapshotKey.Platform, null, document(SnapshotKey.Platform, listOf("shared")), publication)
            revisions.publish(acme, null, document(acme, listOf("own"), listOf("shared")), publication)
        }
        // As 8.0.0-beta.4 left it: one value per policy, and the document list under the lists.
        LegacyStore.redis(REDIS, keyPrefix).use { legacy ->
            legacy.references(SnapshotKey.Platform, shared, mapOf(acme to 1L))
            legacy.references(SnapshotKey.Platform, PolicyId("own"), mapOf(acme to 1L))
            legacy.documents("platform", "tenant:acme")
        }
        val args = "repair-references --to-redis $REDIS --key-prefix $keyPrefix"
        run(args).let { (code, output) ->
            code.assert().describedAs(output).isEqualTo(MigrateMain.OK)
            output.assert().contains("Converted 2 back-reference set(s) from the format before 8.0.0-beta.5.")
                .contains("The store is in the format of 8.0.0-beta.5.")
        }
        controlStore(keyPrefix) { store ->
            store.referrers(SnapshotKey.Platform, shared).assert().containsExactly(ReferrerEntry(acme, 1))
            // acme defines own itself: the converted entry that says it refers is pruned, the one that defines added.
            store.referrers(
                SnapshotKey.Platform,
                PolicyId("own")
            ).assert().containsExactly(ReferrerEntry(acme, 1, true))
            store.legacyDocuments().assert().isNull()
            store.documents().assert().containsExactlyInAnyOrder(SnapshotKey.Platform, acme)
        }
        run(args).let { (code, output) ->
            code.assert().describedAs(output).isEqualTo(MigrateMain.OK)
            output.assert().doesNotContain("Converted").contains("added 0 reference(s)")
                .contains("Removed 0 reference(s)")
        }
    }

    /** R2C-21, R2C-8: bootstrap again for its principal answers bound; a repair that finds the lease held names it. */
    @Test
    fun `bootstrap again answers bound, and a repair that finds its lease held says who holds it`() {
        val keyPrefix = "migrate-test:${UUID.randomUUID()}"
        controlStore(keyPrefix) { store ->
            Revisions(store).publish(
                SnapshotKey.Platform,
                null,
                document(SnapshotKey.Platform, emptyList()),
                Publication(
                    "c",
                    ProvenanceKind.MIGRATE,
                    Actor(TenantId.PLATFORM, PrincipalId("op")),
                )
            )
        }
        val bootstrap = "bootstrap --to-redis $REDIS --key-prefix $keyPrefix --platform-admin alice"
        run(bootstrap).let { (code, output) ->
            code.assert().describedAs(output).isEqualTo(MigrateMain.OK)
            output.assert().contains("Bound alice")
        }
        run(bootstrap).let { (code, output) ->
            code.assert().describedAs(output).isEqualTo(MigrateMain.OK)
            output.assert().contains("alice of the platform tenant is already bound").contains("Nothing was written")
        }
        controlStore(keyPrefix) { store ->
            store.acquireLease(ReferenceRepair.LEASE, "another run", java.time.Duration.ofMinutes(1)).assert().isTrue()
        }
        run("repair-references --to-redis $REDIS --key-prefix $keyPrefix").let { (code, output) ->
            code.assert().describedAs(output).isEqualTo(MigrateMain.FAILED)
            output.assert().contains("holds the lease [repair-references]: another run")
        }
    }

    /** RC1-4: the app list stays incomplete until `repair-references` lists every app document the store lists. */
    @Test
    fun `repair-references completes the app list from the documents the store lists`() {
        val keyPrefix = "migrate-test:${UUID.randomUUID()}"
        val order = SnapshotKey.App("order")
        val billing = SnapshotKey.App("billing")
        controlStore(keyPrefix) { store ->
            val revisions = Revisions(store)
            val publication = Publication("c", ProvenanceKind.MIGRATE, Actor(TenantId.PLATFORM, PrincipalId("op")))
            revisions.publish(order, null, document(order, listOf("orders")), publication)
            revisions.publish(billing, null, document(billing, listOf("invoices")), publication)
            // As after the upgrade: the list started with what was published since, and is not complete.
            val list = store.apps()!!
            list.value.complete.assert().isFalse()
            store.putApps(list.digest, AppList(setOf("order"), complete = false)).assert().isTrue()
        }
        val (code, output) = run("repair-references --to-redis $REDIS --key-prefix $keyPrefix")
        code.assert().describedAs(output).isEqualTo(MigrateMain.OK)
        output.assert().contains("The app list is complete: 2 app(s).")
        controlStore(keyPrefix) { store ->
            store.apps()!!.value.assert().isEqualTo(AppList(setOf("billing", "order"), complete = true))
        }
    }

    @Test
    fun `--cluster names seed nodes of a cluster, so a Redis that is not one fails`() {
        val keyPrefix = "migrate-test:${UUID.randomUUID()}"
        val (code, output) = run("repair-references --to-redis $REDIS --cluster --key-prefix $keyPrefix")
        code.assert().describedAs(output).isEqualTo(MigrateMain.FAILED)
        output.assert().contains("Failed:")
    }

    private companion object {
        const val REDIS = "redis://localhost:6379"

        /** How far a command's usage lines are indented under it. */
        const val CONTINUATION = 10
    }

    /**
     * Round 2 M3: each command takes what its usage lists, no more and no less. `api-keys` listed `--app`, its code
     * read it, and its table refused it. What the code reads is held to the table when the command runs.
     */
    @Test
    fun `every command takes the options its usage lists`() {
        // A command's usage goes on in lines indented under it; a parenthesis starts a note.
        val usage = MigrateMain.USAGE_TEXT.lines()
        for ((command, allowed) in MigrateMain.OPTIONS) {
            val start = usage.indexOfFirst { it.trimStart().startsWith("$command ") }
            start.assert().describedAs("usage of $command").isNotNegative()
            val block = listOf(usage[start]) + usage.drop(start + 1).takeWhile { line ->
                line.startsWith(" ".repeat(CONTINUATION)) && !line.trimStart().startsWith("(")
            }
            val listed = Regex("--([a-z-]+)").findAll(block.joinToString(" ")).map { it.groupValues[1] }.toSet()
            listed.assert().describedAs(command).isEqualTo(allowed)
        }
    }
}
