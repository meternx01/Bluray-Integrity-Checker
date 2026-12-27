package com.kd5kma.blurayintegritychecker.ffmpeg

import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import java.nio.file.Path
import java.util.concurrent.TimeUnit
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds
import kotlin.time.measureTime

class FfmpegRunnerTest {
    private fun run(mode: String, timeout: Duration = 30.seconds) =
        runBlocking { runStreamHash(FakeFfmpeg.command(mode), FakeFfmpeg.INPUT, timeout) }

    @Test
    fun okPassesExpectedArgvAndParsesFixture() {
        val r = assertIs<StreamHashRun.Ok>(run("ok"))
        assertEquals(19, r.output.streams.size)
        assertEquals(1, r.output.extradata.size)
    }

    @Test
    fun floodedStderrDoesNotDeadlock() {
        val r = assertIs<StreamHashRun.Ok>(run("flood"))
        assertEquals(19, r.output.streams.size)
        assertEquals(4 shl 20, r.stderr.length)
    }

    @Test
    fun nonZeroExitIsExitError() {
        val r = assertIs<StreamHashRun.ExitError>(run("fail"))
        assertEquals(1, r.exitCode)
        assertTrue("boom" in r.stderr)
    }

    @Test
    fun unparsableStdoutIsParseError() {
        assertIs<StreamHashRun.ParseError>(run("garbage"))
    }

    @Test
    fun timeoutKillsProcessAndKeepsStderr() {
        val elapsed = measureTime {
            val r = assertIs<StreamHashRun.Timeout>(run("hang", timeout = 3.seconds))
            assertTrue("partial" in r.stderr)
        }
        assertTrue(elapsed < 15.seconds, "took $elapsed")
        assertNoLiveChildren()
    }

    @Test
    fun cancellationKillsProcess() {
        val elapsed = measureTime {
            runBlocking {
                val job = launch { runStreamHash(FakeFfmpeg.command("hang"), FakeFfmpeg.INPUT, 60.seconds) }
                delay(1.seconds)
                job.cancelAndJoin()
            }
        }
        assertTrue(elapsed < 15.seconds, "took $elapsed")
        assertNoLiveChildren()
    }

    @Test
    fun missingExecutableIsIoError() {
        val r = runBlocking { runStreamHash(listOf("definitely-not-ffmpeg-xyz"), FakeFfmpeg.INPUT, 5.seconds) }
        assertIs<StreamHashRun.IoError>(r)
    }

    /** destroyForcibly() is async; give the fake a moment to exit, then fail if one is still alive. */
    private fun assertNoLiveChildren() {
        // Only java children are fakes; Windows also parents a conhost.exe to the test worker.
        val fakes = { ProcessHandle.current().children().filter { p ->
            val cmd = p.info().command().orElse(null) ?: return@filter false
            Path.of(cmd).fileName.toString().startsWith("java")
        } }
        fakes().forEach { it.onExit().completeOnTimeout(null, 5, TimeUnit.SECONDS).join() }
        val alive = fakes().filter { it.isAlive }.map { it.info().command().orElse("?") }.toList()
        assertTrue(alive.isEmpty(), "still alive: $alive")
    }
}
