package com.kd5kma.blurayintegritychecker

import com.kd5kma.blurayintegritychecker.ffmpeg.FfmpegPreflight
import com.kd5kma.blurayintegritychecker.ffmpeg.runStreamHash
import com.kd5kma.blurayintegritychecker.verify.DiscPair
import com.kd5kma.blurayintegritychecker.verify.DiscProgress
import com.kd5kma.blurayintegritychecker.verify.DiscReport
import com.kd5kma.blurayintegritychecker.verify.ScanConfig
import com.kd5kma.blurayintegritychecker.verify.VerificationPipeline
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.Paths

/** [progress] mirrors the live scan; [result] is set only when the run completes; [error] covers validation, engine failures and cancellation. */
data class DiscVerifyState(
    val discPath: String = "",
    val hddPath: String = "",
    val running: Boolean = false,
    val progress: DiscProgress? = null,
    val result: DiscReport? = null,
    val error: String? = null,
    /** Set instead of scanning when the disc label doesn't match the HDD folder; `start(ignoreLabel = true)` proceeds. */
    val labelWarning: String? = null,
)

/** Runs one disc-vs-HDD [VerificationPipeline] at a time on [scope]; cancelling [scope] also kills in-flight ffmpeg. */
class DiscVerifyController(
    private val scope: CoroutineScope,
    private val newPipeline: (ffmpegVersion: String, ffmpegPath: String) -> VerificationPipeline = ::defaultPipeline,
    /** Optical volume label, or null when the filesystem reports none. */
    private val labelOf: (Path) -> String? = ::fileStoreLabel,
) {
    private val _state = MutableStateFlow(DiscVerifyState())
    val state: StateFlow<DiscVerifyState> = _state.asStateFlow()

    private var job: Job? = null

    /** A new path invalidates the previous run's outcome, so it can't be shown beside paths it never verified. */
    fun setDiscPath(p: String) = _state.update { if (it.discPath == p) it else it.cleared().copy(discPath = p) }
    fun setHddPath(p: String) = _state.update { if (it.hddPath == p) it else it.cleared().copy(hddPath = p) }

    private fun DiscVerifyState.cleared() = copy(progress = null, result = null, error = null, labelWarning = null)

    /** Publishes `running` immediately; all filesystem access (validation, volume label, scan) happens on [scope]. */
    fun start(ffmpeg: FfmpegPreflight.Available, ffmpegPath: String, ignoreLabel: Boolean = false) {
        synchronized(this) {
            val s = _state.value
            if (s.running) return
            _state.update { it.cleared().copy(running = true) }
            job = scope.launch { verify(s.discPath, s.hddPath, ffmpeg.version, ffmpegPath, ignoreLabel) }
        }
    }

    private suspend fun verify(discPath: String, hddPath: String, version: String, ffmpegPath: String, ignoreLabel: Boolean) {
        try {
            val disc = validDir(discPath) ?: return fail("Disc path is not an existing folder.")
            val hdd = validDir(hddPath) ?: return fail("HDD rip path is not an existing folder.")
            // isSameFile compares filesystem identity, so symlinks/junctions to the same rip are caught.
            val same = try {
                Files.isSameFile(disc, hdd)
            } catch (e: IOException) {
                return fail("Cannot compare disc and HDD paths: ${e.message}")
            }
            if (same) return fail("Disc and HDD paths point to the same folder.")

            // Guidelines Tier 1 step 1: warn/confirm before an hours-long scan of a possibly wrong disc.
            val label = labelOf(disc)?.ifBlank { null }
            val folder = hdd.toAbsolutePath().normalize().fileName?.toString().orEmpty()
            if (label != null && !ignoreLabel && !labelMatches(label, folder)) {
                _state.update { it.copy(labelWarning = "Disc label \"$label\" does not match HDD folder \"$folder\".") }
                return
            }

            val pipeline = newPipeline(version, ffmpegPath)
            val pair = DiscPair(disc, hdd, label ?: disc.fileName?.toString() ?: disc.toString())
            coroutineScope {
                val mirror = launch { pipeline.state.collect { scan -> _state.update { it.copy(progress = scan.discs.firstOrNull()) } } }
                try {
                    val report = pipeline.run(listOf(pair)).single()
                    _state.update { it.copy(progress = report, result = report) }
                } finally {
                    mirror.cancel()
                }
            }
        } catch (e: CancellationException) {
            _state.update { it.copy(error = "Cancelled") }
            throw e
        } catch (e: Exception) {
            fail(e.message ?: e.toString())
        } finally {
            _state.update { it.copy(running = false) }
        }
    }

    private fun fail(message: String) = _state.update { it.copy(error = message) }

    /** Non-cancellable so the reset survives the caller's scope going away (e.g. switching tabs mid-cancel). */
    suspend fun cancel() = withContext(NonCancellable) {
        val j = job ?: return@withContext
        j.cancelAndJoin()
        // A job cancelled while still queued never enters verify(), so its finally never ran.
        _state.update { if (job === j && j.isCancelled) it.copy(running = false, error = "Cancelled", labelWarning = null, result = null) else it }
    }
}

/** Letters/digits only, case-insensitive: `STAR_TREK_TNG_S2D1` matches a folder named `Star Trek TNG S2D1`. */
internal fun labelMatches(label: String, folder: String): Boolean {
    fun norm(s: String) = s.lowercase().filter { it.isLetterOrDigit() }
    return norm(label) == norm(folder)
}

private fun validDir(p: String): Path? =
    p.trim().takeIf { it.isNotEmpty() }?.let { runCatching { Paths.get(it) }.getOrNull() }?.takeIf { Files.isDirectory(it) }

/** On Windows [java.nio.file.FileStore.name] is the volume label (e.g. the disc title). */
private fun fileStoreLabel(disc: Path): String? = runCatching { Files.getFileStore(disc).name() }.getOrNull()

private fun defaultPipeline(version: String, ffmpegPath: String): VerificationPipeline {
    val config = ScanConfig()
    return VerificationPipeline(version, config) { runStreamHash(listOf(ffmpegPath), it, config.streamHashTimeout) }
}
