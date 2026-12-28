package com.kd5kma.blurayintegritychecker.ffmpeg

import com.kd5kma.blurayintegritychecker.streamhash.ParseResult
import com.kd5kma.blurayintegritychecker.streamhash.StreamHashOutput
import com.kd5kma.blurayintegritychecker.streamhash.parseStreamHash
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.future.await
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.io.IOException
import java.io.InputStream
import java.nio.file.Path
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TimeSource

sealed interface StreamHashRun {
    data class Ok(val output: StreamHashOutput, val stderr: String) : StreamHashRun
    data class ExitError(val exitCode: Int, val stderr: String) : StreamHashRun
    /** Exit 0, but stdout was rejected by [parseStreamHash]. */
    data class ParseError(val reason: String, val stderr: String) : StreamHashRun
    data class Timeout(val timeout: Duration, val stderr: String) : StreamHashRun
    /** Process could not be started, its pipes failed, or stdout exceeded [STDOUT_CAP]. */
    data class IoError(val message: String) : StreamHashRun
}

/** streamhash output is a few lines per stream; anything near this is not a streamhash. */
const val STDOUT_CAP = 1 shl 20
/** Only the tail of stderr is kept for diagnostics; the rest is drained and discarded. */
const val STDERR_TAIL = 64 shl 10

fun streamHashArgs(input: Path): List<String> = listOf(
    "-nostdin", "-v", "error", "-i", input.toString(),
    "-map", "0", "-c", "copy", "-f", "streamhash", "-hash", "sha256", "-",
)

/**
 * Runs `<ffmpeg> -nostdin -v error -i <input> -map 0 -c copy -f streamhash -hash sha256 -`.
 * [ffmpeg] is the executable plus any prefix args (normally `listOf(configuredPath)`).
 * Coroutine cancellation propagates; the whole process tree is killed on every exit path.
 */
suspend fun runStreamHash(ffmpeg: List<String>, input: Path, timeout: Duration): StreamHashRun =
    when (val r = runBounded(ffmpeg + streamHashArgs(input), timeout, STDOUT_CAP)) {
        is Bounded.StartFailed -> StreamHashRun.IoError(r.message)
        is Bounded.PipeFailed -> StreamHashRun.IoError(r.message)
        is Bounded.TimedOut -> StreamHashRun.Timeout(timeout, r.stderr)
        is Bounded.Exited ->
            if (r.code != 0) StreamHashRun.ExitError(r.code, r.stderr)
            else when (val parsed = parseStreamHash(r.stdout)) {
                is ParseResult.Ok -> StreamHashRun.Ok(parsed.output, r.stderr)
                is ParseResult.Error -> StreamHashRun.ParseError(parsed.reason, r.stderr)
            }
    }

sealed interface FfmpegPreflight {
    /** [version] is the token after `ffmpeg version`; [banner] is the whole first line. */
    data class Available(val version: String, val banner: String) : FfmpegPreflight
    data class Missing(val message: String) : FfmpegPreflight
    data class Timeout(val timeout: Duration) : FfmpegPreflight
    /**
     * [exitCode] null = pipe failure. Exit 0 lands here when the banner isn't ffmpeg's or the
     * streamhash muxer is missing; [stderr] then holds that reason instead of raw stderr.
     */
    data class Failed(val exitCode: Int?, val stderr: String) : FfmpegPreflight
}

val VERSION_ARGS = listOf("-nostdin", "-version")
val MUXER_PROBE_ARGS = listOf("-hide_banner", "-nostdin", "-h", "muxer=streamhash")

/** Real `-version` output is ~2 KB. */
private const val VERSION_STDOUT_CAP = 64 shl 10
private val VERSION_LINE = Regex("""^ffmpeg version (\S+)""")

/**
 * Runs `<ffmpeg> -nostdin -version`, then `-h muxer=streamhash`, both within one overall [timeout].
 * Same process-tree cleanup as [runStreamHash].
 */
suspend fun checkFfmpeg(ffmpeg: List<String>, timeout: Duration = 5.seconds): FfmpegPreflight {
    val deadline = TimeSource.Monotonic.markNow() + timeout
    val v = runBounded(ffmpeg + VERSION_ARGS, timeout, VERSION_STDOUT_CAP)
    if (v !is Bounded.Exited || v.code != 0) return v.toFailure(timeout)
val banner = v.stdout.lineSequence().firstOrNull()?.trim() ?: ""
    val version = VERSION_LINE.find(banner)?.groupValues?.get(1)
        ?: return FfmpegPreflight.Failed(0, "unrecognized -version output: ${banner.take(200)}")

    val m = runBounded(ffmpeg + MUXER_PROBE_ARGS, -deadline.elapsedNow(), VERSION_STDOUT_CAP)
    if (m !is Bounded.Exited || m.code != 0) return m.toFailure(timeout)
    // ffmpeg exits 0 for an unknown muxer too (error goes to stderr); only this stdout line proves support.
    if (m.stdout.lineSequence().none { it.startsWith("Muxer streamhash") }) {
        return FfmpegPreflight.Failed(0, "ffmpeg $version lacks the streamhash muxer: ${m.stderr.trim().take(200)}")
    }
    return FfmpegPreflight.Available(version, banner)
}

private fun Bounded.toFailure(timeout: Duration): FfmpegPreflight = when (this) {
    is Bounded.StartFailed -> FfmpegPreflight.Missing(message)
    is Bounded.PipeFailed -> FfmpegPreflight.Failed(null, message)
    is Bounded.TimedOut -> FfmpegPreflight.Timeout(timeout)
    is Bounded.Exited -> FfmpegPreflight.Failed(code, stderr)
}

private sealed interface Bounded {
    data class Exited(val code: Int, val stdout: String, val stderr: String) : Bounded
    data class TimedOut(val stderr: String) : Bounded
    data class StartFailed(val message: String) : Bounded
    /** Pipe I/O failed or stdout exceeded its cap. */
    data class PipeFailed(val message: String) : Bounded
}

/** Coroutine cancellation propagates; the whole process tree is killed on every exit path. */
private suspend fun runBounded(cmd: List<String>, timeout: Duration, stdoutCap: Int): Bounded =
    withContext(Dispatchers.IO) {
        val process = try {
            ProcessBuilder(cmd).start()
        } catch (e: IOException) {
            return@withContext Bounded.StartFailed("failed to start ${cmd.firstOrNull()}: ${e.message}")
        }
        try {
            coroutineScope {
                // Both pipes drained concurrently: a full stderr buffer must never block ffmpeg's stdout.
                val out = async { process.inputStream.use { readCapped(it, stdoutCap) } }
                val err = async { process.errorStream.use { readTail(it, STDERR_TAIL) } }
                // Kill inside the scope body so blocked readers hit EOF before the scope waits on them.
                try {
                    process.outputStream.close()
                    if (withTimeoutOrNull(timeout) { process.onExit().await() } == null) {
                        process.destroyTree()
                        val stderr = withTimeoutOrNull(2.seconds) { err.await() } ?: ""
                        return@coroutineScope Bounded.TimedOut(stderr)
                    }
                    Bounded.Exited(process.exitValue(), out.await(), err.await())
                } finally {
                    process.destroyTree()
                }
            }
        } catch (e: IOException) {
            Bounded.PipeFailed("ffmpeg pipe failed: ${e.message}")
        }
    }

/** Descendants first: a grandchild inheriting our pipes would otherwise keep the readers from seeing EOF. */
private fun Process.destroyTree() {
    descendants().forEach { it.destroyForcibly() }
    destroyForcibly()
    // Normally already closed by the readers' `use`; once the tree is dead these can't block.
    for (stream in listOf(inputStream, errorStream)) {
        try {
            stream.close()
        } catch (_: IOException) {
        }
    }
}

/** Throws (failing the scope, which kills the tree) instead of buffering unbounded stdout. */
private fun readCapped(input: InputStream, cap: Int): String {
    val bytes = input.readNBytes(cap + 1)
    if (bytes.size > cap) throw IOException("stdout exceeded $cap bytes")
    return bytes.decodeToString()
}

/** Drains to EOF, keeping only the last [cap] bytes in a ring buffer. */
private fun readTail(input: InputStream, cap: Int): String {
    val ring = ByteArray(cap)
    val buf = ByteArray(8192)
    var total = 0L
    while (true) {
        val n = input.read(buf)
        if (n < 0) break
        for (i in 0 until n) ring[((total + i) % cap).toInt()] = buf[i]
        total += n
    }
    if (total <= cap) return ring.decodeToString(0, total.toInt())
    val start = (total % cap).toInt()
    return (ring.copyOfRange(start, cap) + ring.copyOfRange(0, start)).decodeToString()
}
