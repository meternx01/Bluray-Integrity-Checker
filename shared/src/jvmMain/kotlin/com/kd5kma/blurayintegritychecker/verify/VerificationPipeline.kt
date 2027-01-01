package com.kd5kma.blurayintegritychecker.verify

import com.kd5kma.blurayintegritychecker.ffmpeg.StreamHashRun
import com.kd5kma.blurayintegritychecker.streamhash.ParseResult
import com.kd5kma.blurayintegritychecker.streamhash.StreamHashComparison
import com.kd5kma.blurayintegritychecker.streamhash.StreamHashOutput
import com.kd5kma.blurayintegritychecker.streamhash.compare
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.IOException
import java.nio.file.Path
import java.time.Clock
import kotlin.time.Duration
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.seconds

/** One optical drive's disc (root of the volume) and the HDD rip folder it is verified against. */
data class DiscPair(val discRoot: Path, val hddRoot: Path, val volumeLabel: String)

data class ScanConfig(
    val smallFileThreshold: Long = SMALL_FILE_THRESHOLD,
    val deepScanSmallFiles: Boolean = false,
    /** Extra attempts after a transient read failure; fixed [retryDelay], no backoff (local drives). */
    val retries: Int = 2,
    val retryDelay: Duration = 1.seconds,
    val streamHashTimeout: Duration = 2.hours,
)

/** [tier] is the guideline tier that produced [status]: 1 metadata, 2 inventory/size/bucket, 3 streamhash. */
data class FileResult(
    val key: String,
    val kind: FileKind,
    val tier: Int,
    val status: FileStatus,
    val sizeBytes: Long,
    val bucket: Bucket? = null,
    val detail: String? = null,
    val discSha: String? = null,
    val hddSha: String? = null,
    /** Disc-side streamhash, set on a Tier 3 [FileStatus.MATCH]. */
    val streamHash: StreamHashOutput? = null,
)

enum class DiscStatus { PASSED, PASSED_WITH_WARNINGS, FAILED }

/** [status] stays null until every file is judged; [error] is a disc-level problem (inventory, manifest write). */
data class DiscProgress(
    val pair: DiscPair,
    val total: Int = 0,
    val results: List<FileResult> = emptyList(),
    val status: DiscStatus? = null,
    val error: String? = null,
)

typealias DiscReport = DiscProgress

data class ScanState(val discs: List<DiscProgress> = emptyList(), val running: Boolean = false)

/**
 * Disc-vs-HDD verification: one producer per [DiscPair] reads the optical side, a single consumer reads the HDD
 * side so spinning storage never sees concurrent reads. [streamHash] is normally
 * `{ runStreamHash(ffmpeg, it, config.streamHashTimeout) }`, which kills ffmpeg's process tree on cancellation.
 */
class VerificationPipeline(
    private val ffmpegVersion: String,
    private val config: ScanConfig = ScanConfig(),
    private val manifestWriter: ManifestWriter = AtomicManifestWriter(),
    private val clock: Clock = Clock.systemUTC(),
    private val streamHash: suspend (Path) -> StreamHashRun,
) {
    private val _state = MutableStateFlow(ScanState())
    val state: StateFlow<ScanState> = _state.asStateFlow()

    private val scanMutex = kotlinx.coroutines.sync.Mutex()

    suspend fun run(pairs: List<DiscPair>): List<DiscReport> {
        check(scanMutex.tryLock()) { "A verification scan is already running" }
        try {
            return runExclusive(pairs)
        } finally {
            scanMutex.unlock()
        }
    }

    private suspend fun runExclusive(pairs: List<DiscPair>): List<DiscReport> = coroutineScope {
        try {
            val work = withContext(Dispatchers.IO) { pairs.map(::prepare) }
            _state.value = ScanState(work.map { it.progress }, running = true)
            work.indices.filter { work[it].toHash.isEmpty() }.forEach { finish(it) }

            val channel = Channel<DiscItem>(Channel.UNLIMITED)
            val consumer = launch {
                val remaining = IntArray(work.size) { work[it].toHash.size }
                for (item in channel) {
                    val result = judge(item)
                    _state.update { s -> s.withDisc(item.disc) { it.copy(results = it.results + result) } }
                    if (--remaining[item.disc] == 0) finish(item.disc)
                }
            }
            val producers = work.mapIndexed { i, w ->
                launch { for (p in w.toHash) channel.send(DiscItem(i, p, hashSide(p.disc!!))) }
            }
            producers.joinAll()
            channel.close()
            consumer.join()
            _state.value.discs
        } finally {
            _state.update { it.copy(running = false) }
        }
    }

    private class Prepared(val progress: DiscProgress, val toHash: List<Paired>)

    /** Tier 2 inventory: missing/extra/size/SMALL are decided here without reading file contents. */
    private fun prepare(pair: DiscPair): Prepared {
        fun failed(error: String) = Prepared(DiscProgress(pair, status = DiscStatus.FAILED, error = error), emptyList())
        val disc = when (val i = inventory(pair.discRoot)) {
            is Inventory.Error -> return failed("disc: ${i.reason}")
            is Inventory.Ok -> i.files
        }
        val hdd = when (val i = inventory(pair.hddRoot)) {
            is Inventory.Error -> return failed("hdd: ${i.reason}")
            is Inventory.Ok -> i.files
        }
        if (disc.values.none { it.kind == FileKind.STREAM }) return failed("disc: no .m2ts files under BDMV/STREAM")

        val results = mutableListOf<FileResult>()
        val toHash = mutableListOf<Paired>()
        for (p in pairByKey(disc, hdd)) {
            val any = p.disc ?: p.hdd!!
            val isStream = any.kind == FileKind.STREAM
            val bucket = if (isStream) bucketOf(any.size, config.smallFileThreshold) else null
            fun result(status: FileStatus, detail: String? = null) =
                FileResult(p.key, any.kind, if (isStream) 2 else 1, status, any.size, bucket, detail)
            val d = p.disc
            val h = p.hdd
            when {
                d == null -> results += result(FileStatus.MISMATCH, "extra on HDD")
                h == null -> results += result(FileStatus.MISMATCH, "missing on HDD")
                isStream && d.size != h.size -> results += result(FileStatus.MISMATCH, "size disc=${d.size} hdd=${h.size}")
                bucket == Bucket.SMALL && !config.deepScanSmallFiles -> results += result(FileStatus.SKIP_SMALL)
                else -> toHash += p
            }
        }
        return Prepared(DiscProgress(pair, results.size + toHash.size, results), toHash)
    }

    private class DiscItem(val disc: Int, val paired: Paired, val discSide: Side)

    private suspend fun hashSide(entry: InventoryEntry) = hashSide(entry, config, streamHash)

    /** Consumer side: reads the HDD copy (only when the disc side succeeded) and compares. */
    private suspend fun judge(item: DiscItem): FileResult {
        val d = item.paired.disc!!
        val h = item.paired.hdd!!
        val isStream = d.kind == FileKind.STREAM
        val base = FileResult(
            item.paired.key, d.kind, if (isStream) 3 else 1, FileStatus.MATCH, d.size,
            if (isStream) bucketOf(d.size, config.smallFileThreshold) else null,
        )
        val ds = item.discSide
        if (ds is Side.Failed) return base.copy(status = ds.status, detail = "disc: ${ds.detail}")
        return when (val hs = hashSide(h)) {
            is Side.Failed -> base.copy(status = hs.status, detail = "hdd: ${hs.detail}")
            is Side.Sha -> {
                val discSha = (ds as Side.Sha).sha
                base.copy(
                    status = classifyMetadata(d.kind, d.size, h.size, discSha, hs.sha),
                    discSha = discSha,
                    hddSha = hs.sha,
                )
            }
            is Side.Hash -> {
                val disc = (ds as Side.Hash).output
                when (val c = compare(ParseResult.Ok(disc), ParseResult.Ok(hs.output))) {
                    StreamHashComparison.Match -> base.copy(streamHash = disc)
                    is StreamHashComparison.Mismatch -> base.copy(
                        status = FileStatus.MISMATCH,
                        detail = "differing streams ${c.streams.map { it.index }}, extradata ${c.extradata.map { it.index }}",
                    )
                    is StreamHashComparison.ParseErr -> base.copy(status = FileStatus.PARSE_ERR, detail = c.reason)
                }
            }
        }
    }

    /** Sets the disc's final status and writes its manifest only if it passed. */
    private suspend fun finish(index: Int) {
        val disc = _state.value.discs[index]
        if (disc.status != null) return
        val status = when {
            disc.results.any { it.status in FAILING } -> DiscStatus.FAILED
            disc.results.any { it.status == FileStatus.PATCHED_METADATA } -> DiscStatus.PASSED_WITH_WARNINGS
            else -> DiscStatus.PASSED
        }
        val done = disc.copy(status = status)
        var error: String? = null
        if (status != DiscStatus.FAILED) {
            try {
                val manifest = buildManifest(done, ffmpegVersion, config, clock)
                withContext(Dispatchers.IO) { manifestWriter.write(done.pair.hddRoot, manifest) }
            } catch (e: IOException) {
                error = "manifest write failed: ${e.message}"
            }
        }
        _state.update { s -> s.withDisc(index) { it.copy(status = status, error = error) } }
    }

    private fun ScanState.withDisc(index: Int, change: (DiscProgress) -> DiscProgress) =
        copy(discs = discs.toMutableList().also { it[index] = change(it[index]) })
}

internal val FAILING = setOf(FileStatus.MISMATCH, FileStatus.PARSE_ERR, FileStatus.IO_ERR)

/** One side's read of a file: whole-file SHA-256 (metadata), streamhash (streams), or a per-file failure. */
internal sealed interface Side {
    data class Sha(val sha: String) : Side
    data class Hash(val output: StreamHashOutput) : Side
    data class Failed(val status: FileStatus, val detail: String) : Side
}

/** Reads [entry] with [ScanConfig.retries] fixed-delay retries on transient I/O / ffmpeg exit failures. */
internal suspend fun hashSide(entry: InventoryEntry, config: ScanConfig, streamHash: suspend (Path) -> StreamHashRun): Side =
    if (entry.kind == FileKind.STREAM) {
        retrying(config, { it is StreamHashRun.IoError || it is StreamHashRun.ExitError }) {
            try {
                streamHash(entry.path)
            } catch (e: IOException) {
                StreamHashRun.IoError(e.message ?: e.toString())
            }
        }.toSide()
    } else {
        retrying(config, { it is Side.Failed }) {
            try {
                Side.Sha(withContext(Dispatchers.IO) { sha256(entry.path) })
            } catch (e: IOException) {
                Side.Failed(FileStatus.IO_ERR, "read failed: ${e.message}")
            }
        }
    }

private suspend fun <T> retrying(config: ScanConfig, transient: (T) -> Boolean, attempt: suspend () -> T): T {
    repeat(config.retries) {
        val r = attempt()
        if (!transient(r)) return r
        delay(config.retryDelay)
    }
    return attempt()
}

private fun StreamHashRun.toSide(): Side = when (this) {
    is StreamHashRun.Ok -> Side.Hash(output)
    is StreamHashRun.ParseError -> Side.Failed(FileStatus.PARSE_ERR, reason)
    is StreamHashRun.ExitError -> Side.Failed(FileStatus.IO_ERR, "ffmpeg exit $exitCode: ${stderr.trim().takeLast(500)}")
    is StreamHashRun.Timeout -> Side.Failed(FileStatus.IO_ERR, "ffmpeg timed out after $timeout")
    is StreamHashRun.IoError -> Side.Failed(FileStatus.IO_ERR, message)
}
