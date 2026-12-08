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

package me.ahoo.cosec.runtime.snapshot

import me.ahoo.cosec.annotations.InternalCoSecApi
import me.ahoo.cosec.document.PolicyDocument
import me.ahoo.cosec.document.PolicyDocumentCodec
import me.ahoo.cosec.document.PolicyDocumentCompiler
import me.ahoo.cosec.engine.CompiledDocument
import me.ahoo.cosec.model.condition.AttributeCatalog
import me.ahoo.cosec.model.condition.ConditionLimits
import me.ahoo.cosec.model.decision.DocumentKind
import me.ahoo.cosec.spi.snapshot.SnapshotCompiler
import me.ahoo.cosec.spi.snapshot.SnapshotDocument
import me.ahoo.cosec.spi.snapshot.SnapshotFormatException
import me.ahoo.cosec.spi.snapshot.SnapshotKey

/**
 * The data plane's compiler (RFC 0007 §3.1 N3): every document compiles against the condition limits and external
 * attributes of the platform document this instance last compiled, as the control plane checks candidates
 * (`PolicyDocumentCompiler.forPlatform`), plus the attributes the registered providers declare ([providers]). No
 * attribute reference may read [credentialHeaders], the headers this host reads credentials from besides the fixed ones
 * (`CND-5`): a renamed API key header (RC1-21).
 *
 * When a platform revision changes its limits or attributes, the app and tenant documents of the bound source, installed
 * or loading, may have compiled against the previous ones, so they are read and compiled again ([bind],
 * [SnapshotSource.recompile]); one that cannot be compiled again fails closed. Until the platform is
 * compiled the defaults apply; a host loads the platform first so that no instance document compiles against them.
 */
@InternalCoSecApi
class PlatformCompiler(
    private val providers: AttributeCatalog = AttributeCatalog.NONE,
    private val principalBindingLimit: Int = PolicyDocumentCompiler.DEFAULT_PRINCIPAL_BINDING_LIMIT,
    private val credentialHeaders: Set<String> = emptySet(),
) : SnapshotCompiler<CompiledDocument>, CompileInputs {
    internal class Inputs(val signature: List<Any>, val compiler: PolicyDocumentCompiler)

    internal class CompiledPlatform(val compiled: CompiledDocument, val revision: Long, val inputs: Inputs)

    /** Tests only: runs on the compile thread after a platform document compiles and before it is returned. */
    @Volatile
    internal var afterPlatformCompile: ((SnapshotDocument) -> Unit)? = null

    /** The revision of the platform document whose limits and attributes are the live inputs; null before one compiled. */
    @Volatile
    private var platformRevision: Long? = null

    @Volatile
    private var inputs: Inputs = inputsOf(null)

    @Volatile
    private var source: SnapshotSource<CompiledDocument, CompiledDocument>? = null

    /** Recompiles [source]'s app and tenant documents whenever the platform's limits or attributes change. */
    fun bind(source: SnapshotSource<CompiledDocument, CompiledDocument>) {
        this.source = source
    }

    /** The compiler documents compile with now: the last compiled platform's limits and attributes. */
    val current: PolicyDocumentCompiler get() = inputs.compiler

    /**
     * Compiles [document] for [key] without mutating live inputs or triggering recompilation (`SNP-2`). Live inputs
     * change only when [SnapshotKey.Platform] is actually installed on the Platform key's serialized drain ([install]).
     * A staged candidate goes through [compileCandidate].
     */
    override fun compile(key: SnapshotKey, document: SnapshotDocument): CompiledDocument {
        if (key != SnapshotKey.Platform) {
            return inputs.compiler.compile(key, document)
        }
        return compilePlatform(document).compiled
    }

    /**
     * Pure compilation of [SnapshotKey.Platform] for [KeyEffects]: returns the compiled document alongside the derived
     * [Inputs] so [install] can apply them strictly when the Platform key's serialized drain installs this revision.
     */
    internal fun compilePlatform(document: SnapshotDocument): CompiledPlatform {
        val platform = platformOf(document)
        val next = inputsOf(platform)
        // The platform itself compiles against its own limits and attributes: a platform that breaks them fails here.
        val compiled = next.compiler.compile(platform)
        afterPlatformCompile?.invoke(document)
        return CompiledPlatform(compiled, document.revision, next)
    }

    /**
     * Applies [compiled]'s limits and attributes as the live inputs of this instance and recompiles dependent app and
     * tenant documents if they changed. Called strictly on the Platform key's serialized drain when [compiled] installs.
     */
    internal fun install(compiled: CompiledPlatform) {
        val previous = inputs
        platformRevision = compiled.revision
        if (previous.signature != compiled.inputs.signature) {
            inputs = compiled.inputs
            recompileDependents()
        }
    }

    /** An app or tenant document compiles against the platform's limits and attributes; the platform against its own. */
    override fun against(key: SnapshotKey): String? = when {
        key == SnapshotKey.Platform -> null
        else -> platformRevision?.let { "the limits and attributes of platform revision $it" }
            ?: "the default limits, before a platform document compiled"
    }

    /**
     * [document], the candidate staged for [key], as it would compile once published (RFC 0007 §6.4): a platform
     * candidate against its own limits and attributes, any other against those of the platform this instance enforces.
     * Unlike [compile] it changes nothing, since a candidate is not published: whatever is staged, and however it ends,
     * what this instance enforces compiles with the platform document it installed (`SNP-10`).
     */
    fun compileCandidate(key: SnapshotKey, document: SnapshotDocument): CompiledDocument {
        if (key != SnapshotKey.Platform) {
            return inputs.compiler.compile(key, document)
        }
        val platform = platformOf(document)
        return inputsOf(platform).compiler.compile(platform)
    }

    private fun platformOf(document: SnapshotDocument): PolicyDocument {
        if (document.schema != PolicyDocumentCodec.SCHEMA) {
            throw SnapshotFormatException(
                "[${SnapshotKey.Platform}] has schema ${document.schema}, not this version's document format " +
                    "${PolicyDocumentCodec.SCHEMA}.",
            )
        }
        return PolicyDocumentCodec.decode(DocumentKind.PLATFORM, "", document.bodyBytes())
    }

    /**
     * After [inputs] changed: the documents installed and those whose load is in flight, which may have compiled with
     * the previous inputs and install after this call (review finding S4).
     */
    private fun recompileDependents() {
        source?.recompile()
    }

    private fun inputsOf(platform: PolicyDocument?): Inputs {
        val limits = platform?.limits ?: ConditionLimits.DEFAULT
        val declared = platform?.attributes.orEmpty().distinctBy { it.path }
        val signature = listOf(
            limits.maxNodes,
            limits.maxDepth,
            limits.maxInValues,
            limits.maxCidrBlocks,
            limits.maxLiteralBytes,
            limits.maxCost,
            declared.map { "${it.path}:${it.type}" }.sorted(),
        )
        return Inputs(
            signature,
            PolicyDocumentCompiler.forPlatform(platform, providers, principalBindingLimit, credentialHeaders),
        )
    }
}
