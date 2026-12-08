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

package me.ahoo.cosec.document.shadow

import me.ahoo.cosec.annotations.ExperimentalCoSecApi
import me.ahoo.cosec.annotations.InternalCoSecApi
import me.ahoo.cosec.document.SnapshotDocuments
import me.ahoo.cosec.document.json.CoSecJson
import me.ahoo.cosec.document.json.StoredFormat
import me.ahoo.cosec.spi.shadow.InstanceStatus
import me.ahoo.cosec.spi.shadow.ResidentDocuments
import me.ahoo.cosec.spi.shadow.ShadowOutcome
import me.ahoo.cosec.spi.shadow.ShadowReport
import me.ahoo.cosec.spi.shadow.ShadowSample
import me.ahoo.cosec.spi.shadow.StoredCandidate
import me.ahoo.cosec.spi.snapshot.SnapshotFormatException
import me.ahoo.cosec.spi.snapshot.SnapshotKey
import me.ahoo.cosec.spi.snapshot.SnapshotKeyText
import tools.jackson.core.JacksonException
import tools.jackson.core.StreamReadFeature
import tools.jackson.databind.JsonNode
import tools.jackson.databind.node.JsonNodeFactory
import tools.jackson.databind.node.ObjectNode
import java.time.Instant

/**
 * Candidates, shadow reports and instance statuses as JSON (RFC 0007 §6.4, §6.5), for every store of them. Each carries
 * its format and is read by the reader's rule ([StoredFormat], `CTL-53`): members of a known format this version does
 * not know are ignored, a later format is refused. Anything malformed is a [SnapshotFormatException], never a value
 * read as absent.
 *
 * It lives in `cosec-document`, the formats CoSec stores and exchanges, because both of its writers, `cosec-cocache`'s
 * store and the control plane's in-memory one, must agree on the bytes.
 */
@InternalCoSecApi
object ShadowCodec {
    private val factory = JsonNodeFactory.instance
    private val reader = CoSecJson.mapper.reader().with(StreamReadFeature.STRICT_DUPLICATE_DETECTION)

    /** What a candidate's document states and the candidate must not (SNP-12). */
    private val HEADER = listOf("schema", "revision", "publishedAt")

    /**
     * A candidate as its window, its base and its document, whose header is its own (SNP-12): a record that also states
     * `schema`, `revision` or `publishedAt` beside the document is refused, though other members a later format adds are
     * ignored, and its window is not compared, as for any unreadable candidate.
     */
    fun encode(candidate: StoredCandidate): ByteArray {
        val node = StoredFormat.write(factory.objectNode())
        node.put("window", candidate.window).put("baseRevision", candidate.baseRevision)
        node.set("document", read(candidate.document.bodyBytes()))
        return CoSecJson.mapper.writeValueAsBytes(node)
    }

    fun decodeCandidate(bytes: ByteArray): StoredCandidate = guarded {
        val node = read(bytes)
        StoredFormat.read(node, ShadowMembers.CANDIDATE, "staged candidate")
        val header = HEADER.firstOrNull(node::has)
        if (header != null) throw malformed("a candidate's header is its document's: [$header] beside it")
        StoredCandidate(
            node.need("window").text(),
            node.need("baseRevision").long(),
            SnapshotDocuments.read(CoSecJson.mapper.writeValueAsBytes(node.need("document"))),
        )
    }

    /** One instance's report of one window: each is kept apart, so that no instance writes another's (review R1). */
    fun encodeReport(report: ShadowReport): ByteArray = CoSecJson.mapper.writeValueAsBytes(report(report))

    fun decodeReport(bytes: ByteArray): ShadowReport = guarded { report(read(bytes)) }

    /** Every instance's last status, by instance. */
    fun encodeStatuses(statuses: Map<String, InstanceStatus>): ByteArray = CoSecJson.mapper.writeValueAsBytes(
        factory.objectNode().apply {
            statuses.toSortedMap().forEach { (instance, status) ->
                val node = StoredFormat.write(putObject(instance)).put("at", status.at.toString())
                    .put("formatLevel", status.formatLevel)
                // Optional (CTL-53): absent is an instance that acknowledges no window, as an older one does.
                status.windows?.let { windows -> node.putArray("windows").apply { windows.sorted().forEach(::add) } }
                // Only when false (CTL-10): absent is an instance that shadows, as an older one does.
                if (!status.shadows) node.put("shadows", false)
                // RFC 0014 R5 (SNP-25): absent is an unknown release, which nothing in 8.0 counts or waits on.
                status.release?.let { node.put("release", it) }
            }
        },
    )

    fun decodeStatuses(bytes: ByteArray): Map<String, InstanceStatus> = guarded {
        val root = read(bytes)
        if (!root.isObject) throw SnapshotFormatException("The instance statuses record is not an object.")
        root.properties().associate { (instance, node) ->
            StoredFormat.read(node, ShadowMembers.INSTANCE_STATUS, "instance status")
            instance to InstanceStatus(
                instance,
                // A status of 8.0.0-beta.5 also carries its documents: a member this version does not read (CTL-53).
                Instant.parse(node.need("at").text()),
                // Required (RFC 0010 C5): a status that does not say which format its instance reads is refused, so a
                // later version can gate a publish on it; a later member added to a status is ignored (CTL-53).
                node.need("formatLevel").long().takeIf {
                    it in 1..Int.MAX_VALUE
                }?.toInt() ?: throw malformed("formatLevel is not a positive integer"),
                node.get("windows")?.let(::windows),
                node.get("shadows")?.let { if (it.isBoolean) it.asBoolean() else throw malformed("shadows is not a boolean") }
                    ?: true,
                // Optional (SNP-25): a status of a release before it does not say; it reads as an unknown release.
                node.get("release")?.let { if (it.isString) it.asString() else throw malformed("release is not a string") },
            )
        }
    }

    /**
     * One instance's resident documents (`CTL-75`): `{"format": 1, "instance": ..., "at": ..., "documents": {"<key>":
     * <revision>}}`, the revision of each document it holds and nothing else, so that the record changes only when what
     * the instance holds does.
     */
    fun encodeResident(resident: ResidentDocuments): ByteArray = CoSecJson.mapper.writeValueAsBytes(
        StoredFormat.write(factory.objectNode()).apply {
            put("instance", resident.instance)
            put("at", resident.at.toString())
            val documents = putObject("documents")
            resident.documents.toSortedMap(compareBy { it.toString() }).forEach { (key, revision) ->
                documents.put(key.toString(), revision)
            }
        },
    )

    fun decodeResident(bytes: ByteArray): ResidentDocuments = guarded {
        val node = read(bytes)
        StoredFormat.read(node, ShadowMembers.RESIDENT_DOCUMENTS, "resident documents")
        ResidentDocuments(
            node.need("instance").text(),
            Instant.parse(node.need("at").text()),
            node.need("documents").obj("documents").properties().associate { (key, revision) ->
                documentKey(key) to (revision.long().takeIf { it > 0 } ?: throw malformed("a revision is not positive"))
            },
        )
    }

    /** A status's acknowledged windows: an array of window ids, each a string. */
    private fun windows(node: JsonNode): Set<String> =
        node.arr("windows").values().mapTo(LinkedHashSet()) { it.text() }

    private fun report(report: ShadowReport): ObjectNode = StoredFormat.write(factory.objectNode()).apply {
        put("window", report.window)
        put("instance", report.instance)
        putObject(
            "counts"
        ).apply { report.counts.toSortedMap().forEach { (outcome, count) -> put(outcome.name, count) } }
        putObject("samples").apply { putSamples(report.samples) }
        putArray("baseRevisions").apply { report.baseRevisions.sorted().forEach { add(it) } }
        report.first?.let { put("first", it.toString()) }
        report.last?.let { put("last", it.toString()) }
    }

    private fun report(node: JsonNode): ShadowReport {
        StoredFormat.read(node, ShadowMembers.SHADOW_REPORT, "shadow report")
        val instance = node.need("instance").text()
        if (!ShadowReport.isInstanceId(instance)) {
            throw malformed("[${SnapshotKeyText.quoted(instance)}] is not an instance id")
        }
        return ShadowReport(
            window = node.need("window").text(),
            instance = instance,
            counts = node.need(
                "counts"
            ).obj(
                "counts"
            ).properties().associate { (outcome, count) -> ShadowOutcome.valueOf(outcome) to count.count() },
            samples = node.need("samples").obj("samples").properties().associate { (outcome, samples) ->
                val key = ShadowOutcome.valueOf(outcome)
                key to samples.arr("samples.${key.name}").values().map { sample ->
                    if (!sample.isObject) throw malformed("a sample is not an object")
                    ShadowSample(
                        sample.need("tenant").text(),
                        sample.need("principal").text(),
                        sample.need("app").text(),
                        sample.need("space").text(),
                        sample.need("action").text(),
                        sample.need("resource").text(),
                        sample.get("enforcedBy")?.takeUnless { it.isNull }?.text(),
                        sample.get("candidateBy")?.takeUnless { it.isNull }?.text(),
                    )
                }
            },
            baseRevisions = node.need("baseRevisions").arr("baseRevisions").values().map { it.long() }.toSet(),
            first = node.get("first")?.let { Instant.parse(it.text()) },
            last = node.get("last")?.let { Instant.parse(it.text()) },
        )
    }

    private fun documentKey(text: String): SnapshotKey = when {
        text == "platform" -> SnapshotKey.Platform
        text.startsWith("app:") -> SnapshotKey.App(text.removePrefix("app:"))
        text.startsWith("tenant:") -> SnapshotKey.Tenant(text.removePrefix("tenant:"))
        else -> throw malformed("[${SnapshotKeyText.quoted(text)}] is not a document key")
    }

    // stays: Jackson's exception quotes the stored bytes; only where it failed is kept.
    @Suppress("SwallowedException")
    private fun read(bytes: ByteArray): JsonNode = try {
        reader.readTree(bytes) ?: throw malformed("empty")
    } catch (error: JacksonException) {
        // Where, never what: Jackson's message and the exception quote the stored bytes, which a log line would carry.
        throw SnapshotFormatException("A shadow value is not JSON${error.at}.")
    }

    // stays: a cause's message quotes the stored bytes, and whoever reads the value logs the exception with its causes.
    @Suppress("SwallowedException")
    private inline fun <T> guarded(block: () -> T): T = try {
        block()
    } catch (error: SnapshotFormatException) {
        // The document format's codecs, which read a candidate's document, quote what they read as they found it. A
        // record a later version wrote keeps its marker, which quotes nothing (SNP-27).
        throw SnapshotFormatException(SnapshotKeyText.message(error.message.orEmpty()), StoredFormat.later(error))
    } catch (error: JacksonException) {
        throw SnapshotFormatException("A shadow value is malformed${error.at}.")
    } catch (error: IllegalArgumentException) {
        throw SnapshotFormatException(
            "A shadow value is malformed: ${SnapshotKeyText.quoted(error.message.orEmpty())}."
        )
    } catch (error: java.time.format.DateTimeParseException) {
        throw SnapshotFormatException(
            "A shadow value is malformed: ${SnapshotKeyText.quoted(error.message.orEmpty())}."
        )
    }

    /** Where Jackson failed, never what it read. */
    private val JacksonException.at: String
        get() = location?.let { " at line ${it.lineNr}, column ${it.columnNr}" }.orEmpty()

    /** This node as a message quotes it, escaped and bounded. */
    private val JsonNode.shown: String get() = SnapshotKeyText.quoted(toString())

    private fun JsonNode.need(name: String): JsonNode = get(name) ?: throw malformed("[$name] is missing")

    private fun JsonNode.text(): String = if (isString) asString() else throw malformed("$shown is not a string")

    private fun JsonNode.long(): Long =
        if (isIntegralNumber && canConvertToLong()) asLong() else throw malformed("$shown is not an integer")

    /** A count is never negative: summed over instances, a negative one would cancel another instance's (review). */
    private fun JsonNode.count(): Long = long().takeIf { it >= 0 } ?: throw malformed("$shown is not a count")

    /** The error of [reason], thrown where it is found (`throw malformed(…)`), so coverage sees the refusal run. */
    internal fun malformed(reason: String): SnapshotFormatException = SnapshotFormatException(
        // The reason quotes stored content: its control characters are escaped (RC1-15).
        "A shadow value is malformed: ${SnapshotKeyText.printable(reason)}."
    )
}

private fun JsonNode.obj(what: String): JsonNode =
    if (isObject) this else throw ShadowCodec.malformed("$what is not an object")

private fun JsonNode.arr(what: String): JsonNode =
    if (isArray) this else throw ShadowCodec.malformed("$what is not an array")

/** The samples of a report, by outcome, in the outcomes' order. */
private fun ObjectNode.putSamples(byOutcome: Map<ShadowOutcome, List<ShadowSample>>) {
    byOutcome.toSortedMap().forEach { (outcome, samples) ->
        putArray(outcome.name).apply {
            samples.forEach { sample ->
                addObject().put(
                    "tenant",
                    sample.tenant
                ).put("principal", sample.principal).put("app", sample.app)
                    .put("space", sample.space).put("action", sample.action).put("resource", sample.resource)
                    .put("enforcedBy", sample.enforcedBy).put("candidateBy", sample.candidateBy)
            }
        }
    }
}
