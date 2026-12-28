package com.kd5kma.blurayintegritychecker.ffmpeg

import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.TimeUnit
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.test.fail
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds
import kotlin.time.measureTime

class FfmpegRunnerTest {
    private fun run(vararg mode: String, timeout: Duration = 30.seconds) =
        runBlocking { runStreamHash(FakeFfmpeg.command(*mode), FakeFfmpeg.INPUT, timeout) }

    private fun withPidFile(block: (Path) -> Unit) {
        val file = Files.createTempFile("fake-ffmpeg", ".pid")
        try {
            block(file)
        } finally {
            // Never leak a sleeping grandchild if an assertion failed first.
            Files.readString(file).toLongOrNull()?.let { ProcessHandle.of(it).ifPresent(ProcessHandle::destroyForcibly) }
            Files.deleteIfExists(file)
        }
    }

    private suspend fun awaitPid(file: Path): Long {
        repeat(150) {
            Files.readString(file).trim().toLongOrNull()?.let { return it }
            delay(100)
        }
        fail("grandchild never reported its pid")
    }

    private fun assertDead(pid: Long) {
        ProcessHandle.of(pid).ifPresent { it.onExit().completeOnTimeout(null, 5, TimeUnit.SECONDS).join() }
        assertTrue(ProcessHandle.of(pid).map { !it.isAlive }.orElse(true), "grandchild $pid still alive")
    }

    @Test
    fun okPassesExpectedArgvAndParsesFixture() {
        val r = assertIs<StreamHashRun.Ok>(run("ok"))
        assertEquals(19, r.output.streams.size)
        assertEquals(1, r.output.extradata.size)
    }

    @Test
    fun floodedStderrDoesNotDeadlockAndKeepsOnlyTail() {
        val r = assertIs<StreamHashRun.Ok>(run("flood"))
        assertEquals(19, r.output.streams.size)
        assertEquals(STDERR_TAIL, r.stderr.length)
        assertTrue(r.stderr.endsWith(FakeFfmpeg.TAIL_MARKER))
    }

    @Test
    fun oversizedStdoutIsIoError() {
        val r = assertIs<StreamHashRun.IoError>(run("bloat"))
        assertTrue("stdout exceeded" in r.message, r.message)
        assertNoLiveChildren()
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
    fun timeoutKillsGrandchildHoldingPipes() = withPidFile { pidFile ->
        val elapsed = measureTime {
            assertIs<StreamHashRun.Timeout>(run("tree", pidFile.toString(), timeout = 5.seconds))
        }
        assertTrue(elapsed < 15.seconds, "took $elapsed")
        assertNoLiveChildren()
        assertDead(runBlocking { awaitPid(pidFile) })
    }

    @Test
    fun cancellationKillsGrandchildHoldingPipes() = withPidFile { pidFile ->
        var pid = 0L
        val elapsed = measureTime {
            runBlocking {
                val job = launch {
                    runStreamHash(FakeFfmpeg.command("tree", pidFile.toString()), FakeFfmpeg.INPUT, 60.seconds)
                }
                pid = awaitPid(pidFile)
                job.cancelAndJoin()
            }
        }
        assertTrue(elapsed < 20.seconds, "took $elapsed")
        assertNoLiveChildren()
        assertDead(pid)
    }

    @Test
    fun missingExecutableIsIoError() {
        val r = runBlocking { runStreamHash(listOf("definitely-not-ffmpeg-xyz"), FakeFfmpeg.INPUT, 5.seconds) }
        assertIs<StreamHashRun.IoError>(r)
    }

    private fun preflight(vararg mode: String, timeout: Duration = 30.seconds) =
        runBlocking { checkFfmpeg(FakeFfmpeg.command(*mode), timeout) }

    @Test
    fun preflightParsesVersion() {
        val r = assertIs<FfmpegPreflight.Available>(preflight("version"))
        assertEquals("7.1-test", r.version)
        assertTrue(r.banner.startsWith("ffmpeg version 7.1-test"), r.banner)
    }

    @Test
    fun preflightRejectsBuildWithoutStreamhashMuxer() {
        val r = assertIs<FfmpegPreflight.Failed>(preflight("version-nomux"))
        assertEquals(0, r.exitCode)
        assertTrue("lacks the streamhash muxer" in r.stderr && "Unknown format" in r.stderr, r.stderr)
    }

    @Test
    fun preflightMissingBinary() {
        assertIs<FfmpegPreflight.Missing>(runBlocking { checkFfmpeg(listOf("definitely-not-ffmpeg-xyz")) })
    }

    @Test
    fun preflightNonZeroExit() {
        val r = assertIs<FfmpegPreflight.Failed>(preflight("fail"))
        assertEquals(1, r.exitCode)
        assertTrue("boom" in r.stderr)
    }

    @Test
    fun preflightTimeoutKillsProcess() {
        val elapsed = measureTime { assertIs<FfmpegPreflight.Timeout>(preflight("hang", timeout = 2.seconds)) }
        assertTrue(elapsed < 15.seconds, "took $elapsed")
        assertNoLiveChildren()
    }

    @Test
    fun preflightRejectsNonFfmpegOutput() {
        val r = assertIs<FfmpegPreflight.Failed>(preflight("garbage"))
        assertEquals(0, r.exitCode)
        assertTrue("not streamhash" in r.stderr, r.stderr)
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
