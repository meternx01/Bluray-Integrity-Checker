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
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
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
)

/** Runs one disc-vs-HDD [VerificationPipeline] at a time on [scope]; cancelling [scope] also kills in-flight ffmpeg. */
class DiscVerifyController(
    private val scope: CoroutineScope,
    private val newPipeline: (ffmpegVersion: String, ffmpegPath: String) -> VerificationPipeline = ::defaultPipeline,
) {
    private val _state = MutableStateFlow(DiscVerifyState())
    val state: StateFlow<DiscVerifyState> = _state.asStateFlow()

    private var job: Job? = null

    fun setDiscPath(p: String) = _state.update { it.copy(discPath = p) }
    fun setHddPath(p: String) = _state.update { it.copy(hddPath = p) }

    fun start(ffmpeg: FfmpegPreflight.Available, ffmpegPath: String) {
        synchronized(this) { launchIfValid(ffmpeg, ffmpegPath) }
    }

    private fun launchIfValid(ffmpeg: FfmpegPreflight.Available, ffmpegPath: String) {
        val s = _state.value
        if (s.running) return
        val disc = validDir(s.discPath)
        val hdd = validDir(s.hddPath)
        val problem = when {
            disc == null -> "Disc path is not an existing folder."
            hdd == null -> "HDD rip path is not an existing folder."
            disc.toAbsolutePath().normalize() == hdd.toAbsolutePath().normalize() -> "Disc and HDD paths must differ."
            else -> null
        }
        if (problem != null) {
            _state.update { it.copy(error = problem) }
            return
        }
        val pipeline = newPipeline(ffmpeg.version, ffmpegPath)
        val pair = DiscPair(disc!!, hdd!!, volumeLabel(disc))
        _state.update { it.copy(running = true, progress = null, result = null, error = null) }
        job = scope.launch {
            val mirror = launch { pipeline.state.collect { scan -> _state.update { it.copy(progress = scan.discs.firstOrNull()) } } }
            try {
                val report = pipeline.run(listOf(pair)).single()
                _state.update { it.copy(progress = report, result = report) }
            } catch (e: CancellationException) {
                _state.update { it.copy(error = "Cancelled") }
                throw e
            } catch (e: Exception) {
                _state.update { it.copy(error = e.message ?: e.toString()) }
            } finally {
                mirror.cancel()
                _state.update { it.copy(running = false) }
            }
        }
    }

    suspend fun cancel() {
        job?.cancelAndJoin()
    }
}

private fun validDir(p: String): Path? =
    p.trim().takeIf { it.isNotEmpty() }?.let { runCatching { Paths.get(it) }.getOrNull() }?.takeIf { Files.isDirectory(it) }

/** On Windows [java.nio.file.FileStore.name] is the volume label (e.g. the disc title). */
private fun volumeLabel(disc: Path): String =
    runCatching { Files.getFileStore(disc).name() }.getOrNull()?.ifBlank { null }
        ?: disc.fileName?.toString()
        ?: disc.toString()

private fun defaultPipeline(version: String, ffmpegPath: String): VerificationPipeline {
    val config = ScanConfig()
    return VerificationPipeline(version, config) { runStreamHash(listOf(ffmpegPath), it, config.streamHashTimeout) }
}
