package com.kd5kma.blurayintegritychecker.verify

import com.kd5kma.blurayintegritychecker.ffmpeg.FakeFfmpeg
import com.kd5kma.blurayintegritychecker.ffmpeg.StreamHashRun
import com.kd5kma.blurayintegritychecker.ffmpeg.assertNoLiveChildren
import com.kd5kma.blurayintegritychecker.ffmpeg.awaitJavaChild
import com.kd5kma.blurayintegritychecker.ffmpeg.runStreamHash
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

class BitRotAuditorTest {
    private val fixture = tngFixture()
    private val ok = StreamHashRun.Ok(fixture, "")
    private val altered = StreamHashRun.Ok(
        fixture.copy(streams = fixture.streams.map { if (it.index == 0) it.copy(hash = "0".repeat(64)) else it }),
        "",
    )
    private val config = ScanConfig(smallFileThreshold = 4, retryDelay = Duration.ZERO)
    private val calls = CopyOnWriteArrayList<Path>()

    /** 8-byte MAIN stream, 2-byte SMALL stream, strict + patchable metadata. */
    private val hdd = verifiedRip(
        "BDMV/index.bdmv" to "idx", "BDMV/MovieObject.bdmv" to "mo", "BDMV/CLIPINF/00000.clpi" to "clip",
        "BDMV/STREAM/00000.m2ts" to "12345678", "BDMV/STREAM/00001.m2ts" to "ab",
    )
    private val manifestFile = hdd.resolve(MANIFEST_FILE_NAME)

    private fun audit(ffmpegVersion: String = "7.1-test", answer: (Path) -> StreamHashRun = { ok }): Pair<BitRotAuditor, AuditProgress> {
        val a = BitRotAuditor(ffmpegVersion, config) { calls.add(it); answer(it) }
        return a to runBlocking { a.run(listOf(hdd)) }.single()
    }

    private fun AuditProgress.result(name: String) = results.single { it.key.endsWith(name.lowercase()) }

    private fun write(rel: String, content: String) = Files.writeString(hdd.resolve(rel), content)

    private class Snapshot(val bytes: ByteArray, val modified: Any, val entries: Set<String>)

    private fun snapshot() = Snapshot(
        Files.readAllBytes(manifestFile),
        Files.getLastModifiedTime(manifestFile),
        Files.list(hdd).use { s -> s.map { it.fileName.toString() }.toList().toSet() },
    )

    private fun assertUnchanged(before: Snapshot) {
        val after = snapshot()
        assertContentEquals(before.bytes, after.bytes)
        assertEquals(before.modified, after.modified)
        assertEquals(before.entries, after.entries)
    }

    @Test
    fun cleanRipPasses() {
        val [a, report] = audit()
        assertEquals(DiscStatus.PASSED, report.status, report.toString())
        assertNull(report.error)
        assertEquals(5, report.total)
        assertEquals(FileStatus.SKIP_SMALL, report.result("00001.m2ts").status)
        assertTrue(report.results.filter { !it.key.endsWith("00001.m2ts") }.all { it.status == FileStatus.MATCH })
        assertEquals(3, report.result("00000.m2ts").tier)
        assertEquals(listOf("00000.m2ts"), calls.map { it.fileName.toString() }, "only MAIN streams are streamhashed")
        assertEquals(false, a.state.value.running)
        assertEquals(report, a.state.value.rips.single())
    }

    @Test
    fun corruptMissingAndExtraFilesFail() {
        write("BDMV/CLIPINF/00000.clpi", "clop") // same size, flipped byte
        write("BDMV/STREAM/00000.m2ts", "1234567") // truncated
        Files.delete(hdd.resolve("BDMV/index.bdmv"))
        write("BDMV/STREAM/00009.m2ts", "12345678")
        val report = audit().second

        assertEquals(DiscStatus.FAILED, report.status)
        val clpi = report.result("00000.clpi")
        assertEquals(FileStatus.MISMATCH, clpi.status)
        assertEquals(1, clpi.tier)
        assertTrue(clpi.detail!!.startsWith("sha256"), clpi.detail)
        val truncated = report.result("00000.m2ts")
        assertEquals(FileStatus.MISMATCH, truncated.status)
        assertEquals(2, truncated.tier)
        assertEquals("missing on HDD", report.result("index.bdmv").detail)
        assertEquals("extra on HDD (not in manifest)", report.result("00009.m2ts").detail)
        assertEquals(FileStatus.MATCH, report.result("movieobject.bdmv").status)
        assertTrue(calls.isEmpty(), "size/inventory failures never reach ffmpeg")
    }

    @Test
    fun patchableMetadataMustStillMatchExactly() {
        write("BDMV/MovieObject.bdmv", "mX")
        assertEquals(FileStatus.MISMATCH, audit().second.result("movieobject.bdmv").status)
    }

    @Test
    fun streamDigestMismatchFails() {
        val report = audit { altered }.second
        assertEquals(DiscStatus.FAILED, report.status)
        val r = report.result("00000.m2ts")
        assertEquals(FileStatus.MISMATCH, r.status)
        assertEquals(3, r.tier)
        assertTrue("streams [0]" in r.detail!!, r.detail)
    }

    @Test
    fun parseAndIoErrorsAreReported() {
        val parse = audit { StreamHashRun.ParseError("no stream digests", "") }.second
        assertEquals(FileStatus.PARSE_ERR, parse.result("00000.m2ts").status)
        assertEquals(1, calls.size, "parse errors are not retried")

        calls.clear()
        val io = audit { StreamHashRun.IoError("read error") }.second
        assertEquals(FileStatus.IO_ERR, io.result("00000.m2ts").status)
        assertEquals(DiscStatus.FAILED, io.status)
        assertEquals(3, calls.size, "1 attempt + 2 retries")
    }

    @Test
    fun transientExitErrorIsRetried() {
        var attempts = 0
        val report = audit { if (attempts++ == 0) StreamHashRun.ExitError(1, "glitch") else ok }.second
        assertEquals(FileStatus.MATCH, report.result("00000.m2ts").status)
        assertEquals(2, attempts)
        assertEquals(DiscStatus.PASSED, report.status)
    }

    @Test
    fun manifestGuardrailsFailWithoutHashing() {
        val good = Files.readString(manifestFile)
        val cases = mapOf(
            "missing" to null,
            "corrupt" to good.dropLast(10),
            "schemaVersion 2" to good.replace("\"schemaVersion\": 1", "\"schemaVersion\": 2"),
            "incompatible" to good.replace("\"hashAlgorithm\": \"SHA256\"", "\"hashAlgorithm\": \"XXH3\""),
        )
        for ([expected, text] in cases) {
            if (text == null) Files.delete(manifestFile) else Files.writeString(manifestFile, text)
            val report = audit().second
            assertEquals(DiscStatus.FAILED, report.status, expected)
            assertTrue(expected.substringBefore(' ') in report.error!!, "$expected: ${report.error}")
            assertTrue(report.results.isEmpty())
        }
        assertTrue(calls.isEmpty())
    }

    @Test
    fun ffmpegVersionChangePassesWithWarning() {
        val report = audit(ffmpegVersion = "9.1").second
        assertEquals(DiscStatus.PASSED_WITH_WARNINGS, report.status)
        assertEquals(1, report.warnings.size)
    }

    @Test
    fun auditNeverMutatesManifest() {
        val before = snapshot()
        audit()
        assertUnchanged(before)
        audit { altered }
        assertUnchanged(before)
    }

    @Test
    fun cancellationKillsFfmpegAndLeavesManifestAlone() {
        val before = snapshot()
        val a = BitRotAuditor("7.1-test", config) { runStreamHash(FakeFfmpeg.command("hang"), it, 60.seconds) }
        runBlocking {
            val job = launch { a.run(listOf(hdd)) }
            awaitJavaChild()
            job.cancelAndJoin()
        }
        assertNoLiveChildren()
        assertNull(a.state.value.rips.single().status)
        assertEquals(false, a.state.value.running)
        assertUnchanged(before)
    }
}
