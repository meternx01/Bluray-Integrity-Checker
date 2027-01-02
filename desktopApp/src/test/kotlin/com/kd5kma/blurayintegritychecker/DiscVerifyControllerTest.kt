package com.kd5kma.blurayintegritychecker

import com.kd5kma.blurayintegritychecker.ffmpeg.FfmpegPreflight
import com.kd5kma.blurayintegritychecker.verify.DiscPair
import com.kd5kma.blurayintegritychecker.verify.DiscProgress
import com.kd5kma.blurayintegritychecker.verify.DiscStatus
import com.kd5kma.blurayintegritychecker.verify.FileKind
import com.kd5kma.blurayintegritychecker.verify.FileResult
import com.kd5kma.blurayintegritychecker.verify.FileStatus
import com.kd5kma.blurayintegritychecker.verify.MANIFEST_FILE_NAME
import com.kd5kma.blurayintegritychecker.verify.ScanConfig
import com.kd5kma.blurayintegritychecker.verify.VerificationPipeline
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration

private fun rip(vararg files: Pair<String, String>): Path {
    val root = Files.createTempDirectory("rip")
    for ((rel, content) in files) {
        val file = root.resolve(rel)
        Files.createDirectories(file.parent)
        Files.writeString(file, content)
    }
    return root
}

class DiscVerifyControllerTest {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val ffmpeg = FfmpegPreflight.Available("7.1-test", "ffmpeg version 7.1-test")
    private var pipelinesBuilt = 0
    private val stream = "BDMV/STREAM/00000.m2ts"

    @AfterTest
    fun tearDown() = scope.cancel()

    /** Every stream is SKIP_SMALL unless [threshold] is 0, so no streamhash fixture is needed. */
    private fun controller(threshold: Long = Long.MAX_VALUE, streamHash: suspend () -> Nothing = { error("unexpected streamhash") }) =
        DiscVerifyController(scope) { version, _ ->
            pipelinesBuilt++
            VerificationPipeline(version, ScanConfig(smallFileThreshold = threshold, retryDelay = Duration.ZERO)) { streamHash() }
        }

    private fun DiscVerifyController.runTo(disc: Path, hdd: Path): DiscVerifyState = runBlocking {
        setDiscPath(disc.toString())
        setHddPath(hdd.toString())
        start(ffmpeg, "ffmpeg")
        withTimeout(10_000) { state.first { !it.running } }
    }

    @Test
    fun passingDiscSetsResultAndWritesManifest() {
        val hdd = rip(stream to "main")
        val s = controller().runTo(rip(stream to "main"), hdd)
        assertEquals(DiscStatus.PASSED, s.result?.status)
        assertNull(s.error)
        assertTrue(Files.exists(hdd.resolve(MANIFEST_FILE_NAME)))
    }

    @Test
    fun sizeMismatchFails() {
        val hdd = rip(stream to "main-but-longer")
        val s = controller().runTo(rip(stream to "main"), hdd)
        assertEquals(DiscStatus.FAILED, s.result?.status)
        assertEquals(FileStatus.MISMATCH, s.result?.results?.single()?.status)
        assertFalse(Files.exists(hdd.resolve(MANIFEST_FILE_NAME)))
    }

    @Test
    fun invalidPathsSetErrorWithoutRunning() {
        val dir = rip(stream to "main")
        val c = controller()
        for ((disc, hdd) in listOf("" to dir.toString(), "Z:/no/such/disc-${System.nanoTime()}" to dir.toString(), dir.toString() to "$dir/")) {
            c.setDiscPath(disc)
            c.setHddPath(hdd)
            c.start(ffmpeg, "ffmpeg")
            assertNotNull(c.state.value.error, "expected error for disc='$disc' hdd='$hdd'")
            assertFalse(c.state.value.running)
        }
        assertEquals(0, pipelinesBuilt)
    }

    @Test
    fun problemRowsPinFailuresAheadOfPatchedMetadata() {
        fun row(key: String, status: FileStatus) = FileResult(key, FileKind.STREAM, 3, status, 1)
        val report = DiscProgress(
            DiscPair(Path.of("d"), Path.of("h"), "D"),
            results = listOf(
                row("a.mpls", FileStatus.PATCHED_METADATA),
                row("b.m2ts", FileStatus.MATCH),
                row("c.m2ts", FileStatus.IO_ERR),
                row("d.m2ts", FileStatus.SKIP_SMALL),
                row("e.m2ts", FileStatus.PARSE_ERR),
                row("f.mpls", FileStatus.PATCHED_METADATA),
                row("g.clpi", FileStatus.MISMATCH),
            ),
        )
        assertEquals(listOf("e.m2ts", "g.clpi", "c.m2ts", "a.mpls", "f.mpls"), problemRows(report).map { it.key })
    }

    @Test
    fun cancelStopsRunAndReportsCancelled(): Unit = runBlocking {
        val hashing = CompletableDeferred<Unit>()
        val hdd = rip(stream to "main")
        val c = controller(threshold = 0) { hashing.complete(Unit); awaitCancellation() }
        c.setDiscPath(rip(stream to "main").toString())
        c.setHddPath(hdd.toString())
        c.start(ffmpeg, "ffmpeg")
        withTimeout(10_000) { hashing.await() }
        c.cancel()

        val s = c.state.value
        assertFalse(s.running)
        assertNull(s.result)
        assertEquals("Cancelled", s.error)
        assertFalse(Files.exists(hdd.resolve(MANIFEST_FILE_NAME)))
    }
}
