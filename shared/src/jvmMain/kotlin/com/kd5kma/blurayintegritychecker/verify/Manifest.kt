package com.kd5kma.blurayintegritychecker.verify

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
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
