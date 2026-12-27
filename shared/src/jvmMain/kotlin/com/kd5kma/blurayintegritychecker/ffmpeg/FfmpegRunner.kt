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
    withContext(Dispatchers.IO) {
        val process = try {
            ProcessBuilder(ffmpeg + streamHashArgs(input)).start()
        } catch (e: IOException) {
            return@withContext StreamHashRun.IoError("failed to start ${ffmpeg.firstOrNull()}: ${e.message}")
        }
        try {
            coroutineScope {
                // Both pipes drained concurrently: a full stderr buffer must never block ffmpeg's stdout.
                val out = async { process.inputStream.use { readCapped(it, STDOUT_CAP) } }
                val err = async { process.errorStream.use { readTail(it, STDERR_TAIL) } }
                // Kill inside the scope body so blocked readers hit EOF before the scope waits on them.
                try {
                    process.outputStream.close()
                    if (withTimeoutOrNull(timeout) { process.onExit().await() } == null) {
                        process.destroyTree()
                        val stderr = withTimeoutOrNull(2.seconds) { err.await() } ?: ""
                        return@coroutineScope StreamHashRun.Timeout(timeout, stderr)
                    }
                    val stdout = out.await()
                    val stderr = err.await()
                    val code = process.exitValue()
                    if (code != 0) return@coroutineScope StreamHashRun.ExitError(code, stderr)
                    when (val parsed = parseStreamHash(stdout)) {
                        is ParseResult.Ok -> StreamHashRun.Ok(parsed.output, stderr)
                        is ParseResult.Error -> StreamHashRun.ParseError(parsed.reason, stderr)
                    }
                } finally {
                    process.destroyTree()
                }
            }
        } catch (e: IOException) {
            StreamHashRun.IoError("ffmpeg pipe failed: ${e.message}")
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
