package com.kd5kma.blurayintegritychecker.verify

import com.kd5kma.blurayintegritychecker.ffmpeg.StreamHashRun
import com.kd5kma.blurayintegritychecker.streamhash.ParseResult
import com.kd5kma.blurayintegritychecker.streamhash.parseStreamHash
import kotlinx.coroutines.runBlocking
import java.nio.file.Files
import java.nio.file.Path
import java.time.Clock
import java.time.Instant
import java.time.ZoneOffset
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.time.Duration

/** Rip [files] to a disc + HDD pair, verify them with a fake streamhash, and return the HDD rip holding the manifest. */
internal fun verifiedRip(vararg files: Pair<String, String>, ffmpegVersion: String = "7.1-test"): Path {
    val ok = StreamHashRun.Ok(tngFixture(), "")
    val hdd = rip(*files)
    val pipeline = VerificationPipeline(
        ffmpegVersion, ScanConfig(smallFileThreshold = 4, retryDelay = Duration.ZERO), AtomicManifestWriter(),
        Clock.fixed(Instant.parse("2026-12-28T12:00:00Z"), ZoneOffset.UTC),
    ) { ok }
    val report = runBlocking { pipeline.run(listOf(DiscPair(rip(*files), hdd, "TEST_DISC"))) }.single()
    check(report.status != DiscStatus.FAILED) { report.toString() }
    return hdd
}

internal fun tngFixture() = (parseStreamHash(
    ManifestReaderTest::class.java.getResource("/streamhash/tng-s2d1-00000.m2ts.txt")!!.readText(),
) as ParseResult.Ok).output

class ManifestReaderTest {
    private val hdd = verifiedRip("BDMV/index.bdmv" to "idx", "BDMV/STREAM/00000.m2ts" to "12345678")
    private val manifestFile = hdd.resolve(MANIFEST_FILE_NAME)

    private fun edit(from: String, to: String) {
        val text = Files.readString(manifestFile)
        check(from in text) { "fixture lacks $from" }
        Files.writeString(manifestFile, text.replace(from, to))
    }

    @Test
    fun roundTripsWrittenManifest() {
        val load = assertIs<ManifestLoad.Ok>(loadManifest(hdd, "7.1-test"))
        assertEquals(emptyList(), load.warnings)
        assertEquals("TEST_DISC", load.manifest.volumeLabel)
        assertEquals(listOf("bdmv/stream/00000.m2ts"), load.manifest.streams.map { it.relativePath })
    }

    @Test
    fun missingManifest() {
        Files.delete(manifestFile)
        assertEquals(ManifestLoad.Missing(manifestFile), loadManifest(hdd, "7.1-test"))
    }

    @Test
    fun corruptJson() {
        Files.writeString(manifestFile, Files.readString(manifestFile).dropLast(20))
        assertIs<ManifestLoad.Corrupt>(loadManifest(hdd, "7.1-test"))
        Files.writeString(manifestFile, "[]")
        assertEquals(ManifestLoad.UnsupportedSchema(null), loadManifest(hdd, "7.1-test"))
    }

    @Test
    fun wrongShapeIsCorrupt() {
        edit("\"status\": \"MATCH\"", "\"status\": \"BOGUS\"")
        assertIs<ManifestLoad.Corrupt>(loadManifest(hdd, "7.1-test"))
    }

    @Test
    fun unsupportedSchemaVersion() {
        edit("\"schemaVersion\": 1", "\"schemaVersion\": 2")
        assertEquals(ManifestLoad.UnsupportedSchema(2), loadManifest(hdd, "7.1-test"))
    }

    @Test
    fun incompatibleHashAlgorithm() {
        edit("\"hashAlgorithm\": \"SHA256\"", "\"hashAlgorithm\": \"MD5\"")
        val load = assertIs<ManifestLoad.Incompatible>(loadManifest(hdd, "7.1-test"))
        assertTrue("MD5" in load.reason, load.reason)
    }

    @Test
    fun incompatibleStreamhashVersion() {
        edit("\"streamhashVersion\": 2", "\"streamhashVersion\": 1")
        assertIs<ManifestLoad.Incompatible>(loadManifest(hdd, "7.1-test"))
    }

    @Test
    fun duplicateEntryIsCorrupt() {
        val m = (loadManifest(hdd, "7.1-test") as ManifestLoad.Ok).manifest
        val dup = m.streams.single().copy(relativePath = "BDMV/STREAM/00000.M2TS")
        Files.writeString(manifestFile, ManifestJson.encodeToString(m.copy(streams = m.streams + dup)))
        assertIs<ManifestLoad.Corrupt>(loadManifest(hdd, "7.1-test"))
    }

    @Test
    fun ffmpegVersionMismatchIsAWarning() {
        val load = assertIs<ManifestLoad.Ok>(loadManifest(hdd, "9.1"))
        assertEquals(listOf("manifest written by ffmpeg 7.1-test, auditing with 9.1"), load.warnings)
    }
}
