package com.kd5kma.blurayintegritychecker.verify

import com.kd5kma.blurayintegritychecker.ffmpeg.FakeFfmpeg
import com.kd5kma.blurayintegritychecker.ffmpeg.StreamHashRun
import com.kd5kma.blurayintegritychecker.ffmpeg.assertNoLiveChildren
import com.kd5kma.blurayintegritychecker.ffmpeg.awaitJavaChild
import com.kd5kma.blurayintegritychecker.ffmpeg.runStreamHash
import com.kd5kma.blurayintegritychecker.streamhash.ParseResult
import com.kd5kma.blurayintegritychecker.streamhash.parseStreamHash
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import java.nio.file.Path
import java.time.Clock
import java.time.Instant
import java.time.ZoneOffset
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

class VerificationPipelineTest {
    private val fixture = (parseStreamHash(
        javaClass.getResource("/streamhash/tng-s2d1-00000.m2ts.txt")!!.readText(),
    ) as ParseResult.Ok).output
    private val ok = StreamHashRun.Ok(fixture, "")
    private val altered = StreamHashRun.Ok(
        fixture.copy(streams = fixture.streams.map { if (it.index == 0) it.copy(hash = "0".repeat(64)) else it }),
        "",
    )

    /** 8 bytes: MAIN under the 4-byte test threshold. */
    private val main = "12345678"
    private val config = ScanConfig(smallFileThreshold = 4, retryDelay = Duration.ZERO)
    private val clock = Clock.fixed(Instant.parse("2026-12-28T12:00:00Z"), ZoneOffset.UTC)
    private val writer = RecordingWriter()
    private val calls = CopyOnWriteArrayList<Path>()

    private class RecordingWriter : ManifestWriter {
        val written = CopyOnWriteArrayList<Pair<Path, VerifyManifest>>()
        override fun write(ripRoot: Path, manifest: VerifyManifest) {
            written.add(ripRoot to manifest)
        }
    }

    private fun scan(
        vararg pairs: DiscPair,
        config: ScanConfig = this.config,
        answer: (Path) -> StreamHashRun = { ok },
    ): Pair<VerificationPipeline, List<DiscReport>> {
        val p = VerificationPipeline("7.1-test", config, writer, clock) { calls.add(it); answer(it) }
        return p to runBlocking { p.run(pairs.toList()) }
    }

    private fun callsFor(name: String) = calls.count { it.fileName.toString().equals(name, ignoreCase = true) }

    private fun DiscReport.result(name: String) = results.single { it.key.endsWith(name.lowercase()) }

    @Test
    fun casingDifferencesPassAndWriteManifest() {
        val disc = rip(
            "BDMV/index.bdmv" to "idx", "BDMV/MovieObject.bdmv" to "mo",
            "BDMV/CLIPINF/00000.CLPI" to "clip", "BDMV/STREAM/00000.M2TS" to main,
        )
        val hdd = rip(
            "bdmv/INDEX.BDMV" to "idx", "bdmv/movieobject.bdmv" to "mo",
            "bdmv/clipinf/00000.clpi" to "clip", "bdmv/stream/00000.m2ts" to main,
        )
        val [p, reports] = scan(DiscPair(disc, hdd, "TEST_DISC"))
        val report = reports.single()
        assertEquals(DiscStatus.PASSED, report.status, report.results.toString())
        assertEquals(4, report.total)
        assertTrue(report.results.all { it.status == FileStatus.MATCH })
        assertEquals(false, p.state.value.running)

        val [root, manifest] = writer.written.single()
        assertEquals(hdd, root)
        assertEquals(1, manifest.schemaVersion)
        assertEquals("2026-12-28T12:00:00Z", manifest.verifiedAtUtc)
        assertEquals("TEST_DISC", manifest.volumeLabel)
        assertEquals(sha256(disc.resolve("BDMV/index.bdmv")), manifest.discIdentity.indexBdmvSha256)
        assertEquals(2L, manifest.discIdentity.movieObjectSizeBytes)
        assertEquals(3, manifest.metadataFiles.size)
        val stream = manifest.streams.single()
        assertEquals("bdmv/stream/00000.m2ts", stream.relativePath)
        assertEquals(Bucket.MAIN, stream.bucket)
        assertEquals(fixture.streams.size, stream.digests.size)
        assertEquals(1, stream.extradata.size)
    }

    @Test
    fun smallFilesAreSkippedUnlessDeepScan() {
        val disc = rip("BDMV/STREAM/00000.m2ts" to main, "BDMV/STREAM/00001.m2ts" to "ab")
        val hdd = rip("BDMV/STREAM/00000.m2ts" to main, "BDMV/STREAM/00001.m2ts" to "ab")

        val shallow = scan(DiscPair(disc, hdd, "D")).second.single()
        assertEquals(DiscStatus.PASSED, shallow.status)
        assertEquals(FileStatus.SKIP_SMALL, shallow.result("00001.m2ts").status)
        assertEquals(2, shallow.result("00001.m2ts").tier)
        assertEquals(0, callsFor("00001.m2ts"))
        val skipped = writer.written.single().second.streams.single { it.bucket == Bucket.SMALL }
        assertEquals(FileStatus.SKIP_SMALL, skipped.status)
        assertTrue(skipped.digests.isEmpty())

        calls.clear()
        val deep = scan(DiscPair(disc, hdd, "D"), config = config.copy(deepScanSmallFiles = true)).second.single()
        assertEquals(FileStatus.MATCH, deep.result("00001.m2ts").status)
        assertEquals(2, callsFor("00001.m2ts"))
    }

    @Test
    fun emptyOrMissingDirsFailOnlyThatDisc() {
        val good = DiscPair(rip("BDMV/STREAM/00000.m2ts" to main), rip("BDMV/STREAM/00000.m2ts" to main), "GOOD")
        val empty = DiscPair(rip("BDMV/index.bdmv" to "i"), rip("BDMV/index.bdmv" to "i"), "EMPTY")
        val missingHdd = DiscPair(rip("BDMV/STREAM/00000.m2ts" to main), Path.of("definitely-missing-rip-xyz"), "GONE")
        val missingOnHdd = DiscPair(rip("BDMV/STREAM/00000.m2ts" to main), rip("BDMV/STREAM/x.txt" to ""), "NOFILE")

        val reports = scan(good, empty, missingHdd, missingOnHdd).second
        assertEquals(
            listOf(DiscStatus.PASSED, DiscStatus.FAILED, DiscStatus.FAILED, DiscStatus.FAILED),
            reports.map { it.status },
        )
        assertTrue("no .m2ts" in reports[1].error!!, reports[1].error)
        assertTrue(reports[2].error!!.startsWith("hdd:"), reports[2].error)
        assertEquals("missing on HDD", reports[3].result("00000.m2ts").detail)
        assertEquals(listOf(good.hddRoot), writer.written.map { it.first })
    }

    @Test
    fun mixedResultsAreIsolatedAndBlockManifest() {
        val files = (0..3).map { "BDMV/STREAM/0000$it.m2ts" to main }.toTypedArray()
        val disc = rip(*files, "BDMV/STREAM/00004.m2ts" to "123456789")
        val hdd = rip(*files, "BDMV/STREAM/00004.m2ts" to "1234567890")
        val report = scan(DiscPair(disc, hdd, "MIXED")) { path ->
            when (path.fileName.toString()) {
                "00001.m2ts" -> if (path.startsWith(hdd)) altered else ok
                "00002.m2ts" -> StreamHashRun.ParseError("no stream digests", "")
                "00003.m2ts" -> StreamHashRun.IoError("read error")
                else -> ok
            }
        }.second.single()

        assertEquals(DiscStatus.FAILED, report.status)
        assertEquals(FileStatus.MATCH, report.result("00000.m2ts").status)
        assertEquals(FileStatus.MISMATCH, report.result("00001.m2ts").status)
        assertEquals(3, report.result("00001.m2ts").tier)
        assertEquals(FileStatus.PARSE_ERR, report.result("00002.m2ts").status)
        assertEquals(1, callsFor("00002.m2ts"), "parse errors are not retried")
        val ioErr = report.result("00003.m2ts")
        assertEquals(FileStatus.IO_ERR, ioErr.status)
        assertTrue(ioErr.detail!!.startsWith("disc:"), ioErr.detail)
        assertEquals(3, callsFor("00003.m2ts"), "1 attempt + 2 retries, HDD side never read")
        val sized = report.result("00004.m2ts")
        assertEquals(FileStatus.MISMATCH, sized.status)
        assertEquals(2, sized.tier)
        assertEquals(0, callsFor("00004.m2ts"))
        assertEquals(5, report.results.size)
        assertTrue(writer.written.isEmpty())
    }

    @Test
    fun transientExitErrorIsRetried() {
        val disc = rip("BDMV/STREAM/00000.m2ts" to main)
        val hdd = rip("BDMV/STREAM/00000.m2ts" to main)
        var discAttempts = 0
        val report = scan(DiscPair(disc, hdd, "D")) { path ->
            if (path.startsWith(disc) && discAttempts++ == 0) StreamHashRun.ExitError(1, "glitch") else ok
        }.second.single()
        assertEquals(FileStatus.MATCH, report.result("00000.m2ts").status)
        assertEquals(2, discAttempts)
        assertEquals(DiscStatus.PASSED, report.status)
    }

    @Test
    fun patchedPlaylistPassesWithWarnings() {
        val disc = rip("BDMV/PLAYLIST/00000.mpls" to "AAAA", "BDMV/CLIPINF/00000.clpi" to "c", "BDMV/STREAM/00000.m2ts" to main)
        val hdd = rip("BDMV/PLAYLIST/00000.mpls" to "AAAB", "BDMV/CLIPINF/00000.clpi" to "c", "BDMV/STREAM/00000.m2ts" to main)
        val report = scan(DiscPair(disc, hdd, "D")).second.single()
        assertEquals(DiscStatus.PASSED_WITH_WARNINGS, report.status)
        assertEquals(FileStatus.PATCHED_METADATA, report.result("00000.mpls").status)

        val manifest = writer.written.single().second
        assertEquals(DiscStatus.PASSED_WITH_WARNINGS, manifest.summary.status)
        assertEquals(1, manifest.summary.tier1PatchedWarnings)
        assertEquals(0, manifest.summary.tier1StrictMismatches)
        val mpls = manifest.metadataFiles.single { it.relativePath == "bdmv/playlist/00000.mpls" }
        assertEquals(sha256(hdd.resolve("BDMV/PLAYLIST/00000.mpls")), mpls.sha256)
        assertEquals(FileStatus.PATCHED_METADATA, mpls.status)
    }

    @Test
    fun playlistsAndControlFilesNeverReachFfmpeg() {
        val files = arrayOf(
            "BDMV/index.bdmv" to "i",
            "BDMV/MovieObject.bdmv" to "mo",
            "BDMV/PLAYLIST/00000.mpls" to "AAAA",
            "BDMV/PLAYLIST/00800.mpls" to "BBBB",
            "BDMV/CLIPINF/00000.clpi" to "c",
            "BDMV/STREAM/00000.m2ts" to main,
        )
        val disc = rip(*files)
        val hdd = rip(*files.map { if (it.first.endsWith("00800.mpls")) it.first to "BBBC" else it }.toTypedArray())
        // ffmpeg can't parse playlists as media; if one ever reached streamhash it would come back PARSE_ERR.
        val report = scan(DiscPair(disc, hdd, "D")) {
            if (it.toString().endsWith(".m2ts", ignoreCase = true)) ok else StreamHashRun.ParseError("not a media file", "")
        }.second.single()

        assertTrue(calls.all { it.toString().endsWith(".m2ts", ignoreCase = true) }, "ffmpeg called on $calls")
        assertTrue(report.results.none { it.status == FileStatus.PARSE_ERR })
        assertEquals(FileStatus.MATCH, report.result("00000.mpls").status)
        assertEquals(FileStatus.PATCHED_METADATA, report.result("00800.mpls").status)
        assertEquals(DiscStatus.PASSED_WITH_WARNINGS, report.status)
        assertEquals(1, writer.written.size)
    }

    @Test
    fun strictMetadataMismatchFails() {
        val disc = rip("BDMV/CLIPINF/00000.clpi" to "c1", "BDMV/STREAM/00000.m2ts" to main)
        val hdd = rip("BDMV/CLIPINF/00000.clpi" to "c2", "BDMV/STREAM/00000.m2ts" to main)
        val report = scan(DiscPair(disc, hdd, "D")).second.single()
        assertEquals(DiscStatus.FAILED, report.status)
        assertEquals(FileStatus.MISMATCH, report.result("00000.clpi").status)
        assertTrue(writer.written.isEmpty())
    }

    @Test
    fun cancellationMidScanKillsFfmpegAndWritesNothing() {
        val disc = rip("BDMV/STREAM/00000.m2ts" to main)
        val hdd = rip("BDMV/STREAM/00000.m2ts" to main)
        val p = VerificationPipeline("7.1-test", config, writer, clock) {
            runStreamHash(FakeFfmpeg.command("hang"), it, 60.seconds)
        }
        runBlocking {
            val job = launch { p.run(listOf(DiscPair(disc, hdd, "D"))) }
            awaitJavaChild()
            job.cancelAndJoin()
        }
        assertNoLiveChildren()
        assertNull(p.state.value.discs.single().status)
        assertEquals(false, p.state.value.running)
        assertTrue(writer.written.isEmpty())
    }

    @Test
    fun overlappingRunIsRejectedAndLockReleasedAfterCancel() {
        val pair = DiscPair(rip("BDMV/STREAM/00000.m2ts" to main), rip("BDMV/STREAM/00000.m2ts" to main), "D")
        var hang = true
        val p = VerificationPipeline("7.1-test", config, writer, clock) {
            if (hang) runStreamHash(FakeFfmpeg.command("hang"), it, 60.seconds) else ok
        }
        runBlocking {
            val first = launch { p.run(listOf(pair)) }
            awaitJavaChild()
            val e = assertFailsWith<IllegalStateException> { p.run(listOf(pair)) }
            assertTrue("A verification scan is already running" in e.message.orEmpty(), e.message)
            assertTrue(p.state.value.running, "rejected run must not disturb the active scan")
            first.cancelAndJoin()
        }
        assertNoLiveChildren()
        assertEquals(false, p.state.value.running)
        assertTrue(writer.written.isEmpty())

        hang = false
        val report = runBlocking { p.run(listOf(pair)) }.single()
        assertEquals(DiscStatus.PASSED, report.status, report.results.toString())
        assertEquals(pair.hddRoot, writer.written.single().first)
    }
}
