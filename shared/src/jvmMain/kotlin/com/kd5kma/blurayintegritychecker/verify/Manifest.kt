package com.kd5kma.blurayintegritychecker.verify

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.decodeFromJsonElement
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonPrimitive
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.nio.file.StandardCopyOption.REPLACE_EXISTING
import java.nio.file.StandardOpenOption.WRITE
import java.time.Clock

const val MANIFEST_FILE_NAME = "verify_manifest.json"
const val MANIFEST_SCHEMA_VERSION = 1

@Serializable
data class VerifyManifest(
    val schemaVersion: Int,
    val verifiedAtUtc: String,
    val volumeLabel: String,
    val discIdentity: DiscIdentity,
    val tool: ToolInfo,
    val summary: ManifestSummary,
    val metadataFiles: List<MetadataFileEntry>,
    val streams: List<StreamEntry>,
)

/** Disc-side hashes: they identify the retail disc even when the rip's MovieObject.bdmv is patched. */
@Serializable
data class DiscIdentity(
    val indexBdmvSha256: String?,
    val movieObjectSha256: String?,
    val movieObjectSizeBytes: Long?,
)

@Serializable
data class ToolInfo(
    val ffmpegVersion: String,
    val streamhashVersion: Int,
    val hashAlgorithm: String,
    val smallFileThresholdBytes: Long,
    val deepScanSmallFiles: Boolean,
)

@Serializable
data class ManifestSummary(
    val status: DiscStatus,
    val tier1StrictMismatches: Int,
    val tier1PatchedWarnings: Int,
    val tier2SizeMismatches: Int,
    val tier3StreamMismatches: Int,
    val tier3Errors: Int,
)

/** [sha256] is the HDD copy's hash: what a later bit-rot audit re-hashes. */
@Serializable
data class MetadataFileEntry(val relativePath: String, val sizeBytes: Long, val sha256: String, val status: FileStatus)

/** SKIP_SMALL streams carry empty [extradata] and [digests]. */
@Serializable
data class StreamEntry(
    val relativePath: String,
    val sizeBytes: Long,
    val bucket: Bucket,
    val status: FileStatus,
    val extradata: List<DigestEntry>,
    val digests: List<DigestEntry>,
)

@Serializable
data class DigestEntry(val streamIndex: Int, val sizeBytes: Long, val sha256: String)

val ManifestJson = Json { prettyPrint = true }

fun buildManifest(report: DiscReport, ffmpegVersion: String, config: ScanConfig, clock: Clock): VerifyManifest {
    val results = report.results.sortedBy { it.key }
    val byKey = results.associateBy { it.key }
    val index = byKey["bdmv/index.bdmv"]
    val movieObject = byKey["bdmv/movieobject.bdmv"]
    fun count(tier: Int, vararg statuses: FileStatus) = results.count { it.tier == tier && it.status in statuses }
    return VerifyManifest(
        schemaVersion = MANIFEST_SCHEMA_VERSION,
        verifiedAtUtc = clock.instant().toString(),
        volumeLabel = report.pair.volumeLabel,
        discIdentity = DiscIdentity(index?.discSha, movieObject?.discSha, movieObject?.sizeBytes),
        tool = ToolInfo(ffmpegVersion, 2, "SHA256", config.smallFileThreshold, config.deepScanSmallFiles),
        summary = ManifestSummary(
            status = report.status ?: DiscStatus.FAILED,
            tier1StrictMismatches = count(1, FileStatus.MISMATCH),
            tier1PatchedWarnings = count(1, FileStatus.PATCHED_METADATA),
            tier2SizeMismatches = count(2, FileStatus.MISMATCH),
            tier3StreamMismatches = count(3, FileStatus.MISMATCH),
            tier3Errors = count(3, FileStatus.PARSE_ERR, FileStatus.IO_ERR),
        ),
        metadataFiles = results.filter { it.kind != FileKind.STREAM && it.hddSha != null }
            .map { MetadataFileEntry(it.key, it.sizeBytes, it.hddSha!!, it.status) },
        streams = results.filter { it.kind == FileKind.STREAM }.map { r ->
            StreamEntry(
                r.key, r.sizeBytes, r.bucket ?: bucketOf(r.sizeBytes, config.smallFileThreshold), r.status,
                r.streamHash?.extradata.orEmpty().map { DigestEntry(it.index, it.size, it.hash) },
                r.streamHash?.streams.orEmpty().map { DigestEntry(it.index, it.size, it.hash) },
            )
        },
    )
}

sealed interface ManifestLoad {
    /** [warnings] are non-fatal, e.g. the manifest was written by a different ffmpeg build. */
    data class Ok(val manifest: VerifyManifest, val warnings: List<String>) : ManifestLoad
    data class Missing(val path: Path) : ManifestLoad
    data class Unreadable(val reason: String) : ManifestLoad
    data class Corrupt(val reason: String) : ManifestLoad
    data class UnsupportedSchema(val version: Int?) : ManifestLoad
    /** Digests were produced with a hash algorithm or streamhash format this build cannot compare against. */
    data class Incompatible(val reason: String) : ManifestLoad
}

/** Read-only load of `<ripRoot>/verify_manifest.json`; [ffmpegVersion] is the build that will re-hash the rip. */
fun loadManifest(ripRoot: Path, ffmpegVersion: String): ManifestLoad {
    val path = ripRoot.resolve(MANIFEST_FILE_NAME)
    if (!Files.exists(path)) return ManifestLoad.Missing(path)
    val text = try {
        Files.readString(path)
    } catch (e: IOException) {
        return ManifestLoad.Unreadable("cannot read $path: ${e.message}")
    }
    val manifest = try {
        // Version first, so a future schema's different shape is not misreported as corruption.
        val json = ManifestJson.parseToJsonElement(text)
        val version = (json as? JsonObject)?.get("schemaVersion")?.jsonPrimitive?.intOrNull
        if (version != MANIFEST_SCHEMA_VERSION) return ManifestLoad.UnsupportedSchema(version)
        ManifestJson.decodeFromJsonElement<VerifyManifest>(json)
    } catch (e: IllegalArgumentException) { // includes SerializationException
        return ManifestLoad.Corrupt(e.message ?: e.toString())
    }
    val tool = manifest.tool
    if (!tool.hashAlgorithm.equals("SHA256", ignoreCase = true)) {
        return ManifestLoad.Incompatible("hash algorithm ${tool.hashAlgorithm}, expected SHA256")
    }
    if (tool.streamhashVersion != 2) return ManifestLoad.Incompatible("streamhash v${tool.streamhashVersion}, expected v2")
    val paths = (manifest.metadataFiles.map { it.relativePath } + manifest.streams.map { it.relativePath }).map { it.lowercase() }
    paths.groupBy { it }.entries.firstOrNull { it.value.size > 1 }?.let { return ManifestLoad.Corrupt("duplicate entry ${it.key}") }
    for (stream in manifest.streams) {
        if (stream.digests.map { it.streamIndex }.toSet().size != stream.digests.size) {
            return ManifestLoad.Corrupt("duplicate stream digest index in ${stream.relativePath}")
        }
        if (stream.extradata.map { it.streamIndex }.toSet().size != stream.extradata.size) {
            return ManifestLoad.Corrupt("duplicate extradata index in ${stream.relativePath}")
        }
    }
    val warnings = if (tool.ffmpegVersion == ffmpegVersion) emptyList()
    else listOf("manifest written by ffmpeg ${tool.ffmpegVersion}, auditing with $ffmpegVersion")
    return ManifestLoad.Ok(manifest, warnings)
}

/** Persists a manifest for a passing disc; implementations throw [java.io.IOException] on failure. */
fun interface ManifestWriter {
    fun write(ripRoot: Path, manifest: VerifyManifest)
}

/** Writes `<ripRoot>/verify_manifest.json` via a synced temp file + atomic rename, so readers never see a torn file. */
class AtomicManifestWriter : ManifestWriter {
    override fun write(ripRoot: Path, manifest: VerifyManifest) {
        val bytes = ManifestJson.encodeToString(manifest).encodeToByteArray()
        val tmp = Files.createTempFile(ripRoot, "verify_manifest", ".tmp")
        try {
            FileChannel.open(tmp, WRITE).use { ch ->
                val buf = ByteBuffer.wrap(bytes)
                while (buf.hasRemaining()) ch.write(buf)
                ch.force(true)
            }
            Files.move(tmp, ripRoot.resolve(MANIFEST_FILE_NAME), ATOMIC_MOVE, REPLACE_EXISTING)
        } finally {
            Files.deleteIfExists(tmp)
        }
    }
}
