package com.kd5kma.blurayintegritychecker.verify

import com.kd5kma.blurayintegritychecker.ffmpeg.StreamHashRun
import com.kd5kma.blurayintegritychecker.streamhash.ExtradataDigest
import com.kd5kma.blurayintegritychecker.streamhash.ParseResult
import com.kd5kma.blurayintegritychecker.streamhash.StreamDigest
import com.kd5kma.blurayintegritychecker.streamhash.StreamHashComparison
import com.kd5kma.blurayintegritychecker.streamhash.StreamHashOutput
import com.kd5kma.blurayintegritychecker.streamhash.compare
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.withContext
import java.nio.file.Path

/** [status] stays null until every file is judged; [error] is a rip-level problem (manifest, inventory). */
data class AuditProgress(
    val ripRoot: Path,
    val total: Int = 0,
    val results: List<FileResult> = emptyList(),
    val status: DiscStatus? = null,
    val error: String? = null,
    val warnings: List<String> = emptyList(),
)

data class AuditState(val rips: List<AuditProgress> = emptyList(), val running: Boolean = false)

/**
 * HDD-only bit-rot audit: re-hashes each rip against its `verify_manifest.json` without the disc. Rips and files
 * are read strictly sequentially (one spinning drive, no optical producers). Read-only: has no manifest writer.
 * [streamHash] is normally `{ runStreamHash(ffmpeg, it, config.streamHashTimeout) }`.
 */
class BitRotAuditor(
    private val ffmpegVersion: String,
    private val config: ScanConfig = ScanConfig(),
    private val streamHash: suspend (Path) -> StreamHashRun,
) {
    private val _state = MutableStateFlow(AuditState())
    val state: StateFlow<AuditState> = _state.asStateFlow()

    private val scanMutex = kotlinx.coroutines.sync.Mutex()

    suspend fun run(ripRoots: List<Path>): List<AuditProgress> {
        check(scanMutex.tryLock()) { "An HDD audit is already running" }
        try {
            _state.value = AuditState(ripRoots.map { AuditProgress(it) }, running = true)
            ripRoots.indices.forEach { audit(it) }
            return _state.value.rips
        } finally {
            _state.update { it.copy(running = false) }
            scanMutex.unlock()
        }
    }

    private suspend fun audit(index: Int) {
        val root = _state.value.rips[index].ripRoot
        fun fail(error: String) = update(index) { it.copy(status = DiscStatus.FAILED, error = error) }

        val [manifest, warnings] = when (val m = withContext(Dispatchers.IO) { loadManifest(root, ffmpegVersion) }) {
            is ManifestLoad.Ok -> m.manifest to m.warnings
            is ManifestLoad.Missing -> return fail("manifest missing: ${m.path}")
            is ManifestLoad.Unreadable -> return fail("manifest unreadable: ${m.reason}")
            is ManifestLoad.Corrupt -> return fail("manifest corrupt: ${m.reason}")
            is ManifestLoad.UnsupportedSchema -> return fail("manifest schemaVersion ${m.version} unsupported")
            is ManifestLoad.Incompatible -> return fail("manifest incompatible: ${m.reason}")
        }
        val hdd = when (val i = withContext(Dispatchers.IO) { inventory(root) }) {
            is Inventory.Error -> return fail("hdd: ${i.reason}")
            is Inventory.Ok -> i.files
        }
        val metadata = manifest.metadataFiles.associateBy { it.relativePath.lowercase() }
        val streams = manifest.streams.associateBy { it.relativePath.lowercase() }
        val keys = (metadata.keys + streams.keys + hdd.keys).sorted()
        update(index) { it.copy(total = keys.size, warnings = warnings) }

        for (key in keys) {
            val result = judge(key, metadata[key], streams[key], hdd[key])
            update(index) { it.copy(results = it.results + result) }
        }
        update(index) { p ->
            val status = when {
                p.results.any { it.status in FAILING } -> DiscStatus.FAILED
                p.warnings.isNotEmpty() -> DiscStatus.PASSED_WITH_WARNINGS
                else -> DiscStatus.PASSED
            }
            p.copy(status = status)
        }
    }

    /** Tier 1 metadata / Tier 2 inventory+size / Tier 3 streamhash, against the manifest instead of the disc. */
    private suspend fun judge(key: String, meta: MetadataFileEntry?, stream: StreamEntry?, h: InventoryEntry?): FileResult {
        val kind = h?.kind ?: classify(key) ?: if (stream != null) FileKind.STREAM else FileKind.STRICT_METADATA
        val isStream = kind == FileKind.STREAM
        // Taken from the section matching the file's kind, so a misfiled manifest entry reads as missing/extra.
        val expectedSize = if (isStream) stream?.sizeBytes else meta?.sizeBytes
        val size = h?.size ?: meta?.sizeBytes ?: stream?.sizeBytes ?: 0
        val base = FileResult(key, kind, if (isStream) 2 else 1, FileStatus.MATCH, size, stream?.bucket)
        if (h == null) return base.copy(status = FileStatus.MISMATCH, detail = "missing on HDD")
        if (expectedSize == null) return base.copy(status = FileStatus.MISMATCH, detail = "extra on HDD (not in manifest)")
        if (h.size != expectedSize) return base.copy(status = FileStatus.MISMATCH, detail = "size manifest=$expectedSize hdd=${h.size}")
        // No reference digests were ever taken for skipped files; size is all there is to check.
        if (stream?.status == FileStatus.SKIP_SMALL) {
            if (stream.bucket != Bucket.SMALL || stream.digests.isNotEmpty() || stream.extradata.isNotEmpty()) {
                return base.copy(status = FileStatus.PARSE_ERR, detail = "inconsistent SKIP_SMALL manifest entry")
            }
            return base.copy(status = FileStatus.SKIP_SMALL)
        }

        val hashed = base.copy(tier = if (isStream) 3 else 1)
        return when (val side = hashSide(h, config, streamHash)) {
            is Side.Failed -> hashed.copy(status = side.status, detail = side.detail)
            // The manifest holds the HDD copy's own hash, so even a patchable file must match exactly.
            is Side.Sha -> if (side.sha == meta!!.sha256) hashed.copy(hddSha = side.sha) else hashed.copy(
                status = FileStatus.MISMATCH, hddSha = side.sha, detail = "sha256 manifest=${meta.sha256} hdd=${side.sha}",
            )
            is Side.Hash -> when (val c = compare(ParseResult.Ok(stream!!.toOutput()), ParseResult.Ok(side.output))) {
                StreamHashComparison.Match -> hashed.copy(streamHash = side.output)
                is StreamHashComparison.Mismatch -> hashed.copy(
                    status = FileStatus.MISMATCH,
                    detail = "differing streams ${c.streams.map { it.index }}, extradata ${c.extradata.map { it.index }}",
                )
                is StreamHashComparison.ParseErr -> hashed.copy(status = FileStatus.PARSE_ERR, detail = c.reason)
            }
        }
    }

    private fun StreamEntry.toOutput() = StreamHashOutput(
        header = emptyMap(),
        extradata = extradata.map { ExtradataDigest(it.streamIndex, it.sizeBytes, it.sha256) },
        streams = digests.map { StreamDigest(it.streamIndex, it.sizeBytes, it.sha256) },
    )

    private fun update(index: Int, change: (AuditProgress) -> AuditProgress) =
        _state.update { s -> s.copy(rips = s.rips.toMutableList().also { it[index] = change(it[index]) }) }
}
