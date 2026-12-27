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
import java.nio.file.Path
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

sealed interface StreamHashRun {
    data class Ok(val output: StreamHashOutput, val stderr: String) : StreamHashRun
    data class ExitError(val exitCode: Int, val stderr: String) : StreamHashRun
    /** Exit 0, but stdout was rejected by [parseStreamHash]. */
    data class ParseError(val reason: String, val stderr: String) : StreamHashRun
    data class Timeout(val timeout: Duration, val stderr: String) : StreamHashRun
    /** Process could not be started or its pipes failed. */
    data class IoError(val message: String) : StreamHashRun
}

fun streamHashArgs(input: Path): List<String> = listOf(
    "-nostdin", "-v", "error", "-i", input.toString(),
    "-map", "0", "-c", "copy", "-f", "streamhash", "-hash", "sha256", "-",
)

/**
 * Runs `<ffmpeg> -nostdin -v error -i <input> -map 0 -c copy -f streamhash -hash sha256 -`.
 * [ffmpeg] is the executable plus any prefix args (normally `listOf(configuredPath)`).
 * Coroutine cancellation propagates; the process is killed on every exit path.
 */
suspend fun runStreamHash(ffmpeg: List<String>, input: Path, timeout: Duration): StreamHashRun =
    withContext(Dispatchers.IO) {
        val process = try {
            ProcessBuilder(ffmpeg + streamHashArgs(input)).start()
        } catch (e: IOException) {
            return@withContext StreamHashRun.IoError("failed to start ${ffmpeg.firstOrNull()}: ${e.message}")
        }
        process.outputStream.close()
        try {
            coroutineScope {
                // Both pipes drained concurrently: a full stderr buffer must never block ffmpeg's stdout.
                val out = async { process.inputStream.bufferedReader().use { it.readText() } }
                val err = async { process.errorStream.bufferedReader().use { it.readText() } }
                // Kill inside the scope body so blocked readers hit EOF before the scope waits on them.
                try {
                    if (withTimeoutOrNull(timeout) { process.onExit().await() } == null) {
                        process.destroyForcibly()
                        // ponytail: relies on EOF after the kill; a grandchild holding the pipe could stall the
                        // scope. Kill process.descendants() too if that ever shows up.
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
                    process.destroyForcibly()
                }
            }
        } catch (e: IOException) {
            StreamHashRun.IoError("ffmpeg pipe failed: ${e.message}")
        }
    }
