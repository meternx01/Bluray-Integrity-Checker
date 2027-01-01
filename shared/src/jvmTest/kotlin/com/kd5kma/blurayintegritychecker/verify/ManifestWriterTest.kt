package com.kd5kma.blurayintegritychecker.verify

import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path
import kotlin.io.path.listDirectoryEntries
import kotlin.io.path.name
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

class ManifestWriterTest {
    private val manifest = VerifyManifest(
        schemaVersion = 1,
        verifiedAtUtc = "2026-12-28T12:00:00Z",
        volumeLabel = "STAR_TREK_TNG_S2_D1",
        discIdentity = DiscIdentity("a".repeat(64), "b".repeat(64), 12345),
        tool = ToolInfo("n9.1-latest-win64-gpl-9.1", 2, "SHA256", SMALL_FILE_THRESHOLD, false),
        summary = ManifestSummary(DiscStatus.PASSED_WITH_WARNINGS, 0, 1, 0, 0, 0),
        metadataFiles = listOf(
            MetadataFileEntry("bdmv/playlist/00000.mpls", 8192, "c".repeat(64), FileStatus.PATCHED_METADATA),
        ),
        streams = listOf(
            StreamEntry(
                "bdmv/stream/00000.m2ts", 5_583_436_414, Bucket.MAIN, FileStatus.MATCH,
                listOf(DigestEntry(0, 127, "d".repeat(64))),
                listOf(DigestEntry(0, 5_583_436_414, "e".repeat(64))),
            ),
        ),
    )

    private fun tmpFiles(dir: Path) = dir.listDirectoryEntries().filter { it.name.endsWith(".tmp") }

    @Test
    fun writesDecodableManifestWithoutLeftovers() {
        val dir = Files.createTempDirectory("rip")
        AtomicManifestWriter().write(dir, manifest)
        val json = Files.readString(dir.resolve(MANIFEST_FILE_NAME))
        assertTrue("\"schemaVersion\": 1" in json, json)
        assertTrue("\"status\": \"PASSED_WITH_WARNINGS\"" in json, json)
        assertEquals(manifest, ManifestJson.decodeFromString<VerifyManifest>(json))
        assertTrue(tmpFiles(dir).isEmpty())
    }

    @Test
    fun replacesExistingManifest() {
        val dir = Files.createTempDirectory("rip")
        Files.writeString(dir.resolve(MANIFEST_FILE_NAME), "old")
        AtomicManifestWriter().write(dir, manifest)
        assertEquals(manifest, ManifestJson.decodeFromString<VerifyManifest>(Files.readString(dir.resolve(MANIFEST_FILE_NAME))))
        assertTrue(tmpFiles(dir).isEmpty())
    }

    @Test
    fun failedMoveLeavesTargetAndNoTempFile() {
        val dir = Files.createTempDirectory("rip")
        // A non-empty directory squatting on the target name makes the rename fail.
        val blocker = Files.createDirectory(dir.resolve(MANIFEST_FILE_NAME))
        Files.writeString(blocker.resolve("keep"), "x")
        assertFailsWith<IOException> { AtomicManifestWriter().write(dir, manifest) }
        assertEquals("x", Files.readString(blocker.resolve("keep")))
        assertTrue(tmpFiles(dir).isEmpty())
    }

    @Test
    fun missingRipRootThrows() {
        assertFailsWith<IOException> { AtomicManifestWriter().write(Path.of("definitely-missing-rip-xyz"), manifest) }
    }
}
