package com.kd5kma.blurayintegritychecker.verify

import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNull

/** Creates [files] (relative path with any casing -> content) under a fresh temp dir and returns the dir. */
internal fun rip(vararg files: Pair<String, String>): Path {
    val root = Files.createTempDirectory("rip")
    for ([rel, content] in files) {
        val file = root.resolve(rel)
        Files.createDirectories(file.parent)
        Files.writeString(file, content)
    }
    return root
}

class InventoryTest {
    @Test
    fun pairsAcrossCasingDifferences() {
        val disc = rip("BDMV/STREAM/00000.M2TS" to "x", "BDMV/CLIPINF/00000.CLPI" to "c", "BDMV/index.bdmv" to "i")
        val hdd = rip("bdmv/stream/00000.m2ts" to "x", "bdmv/clipinf/00000.clpi" to "c", "bdmv/INDEX.BDMV" to "i")
        val d = assertIs<Inventory.Ok>(inventory(disc)).files
        val h = assertIs<Inventory.Ok>(inventory(hdd)).files
        val pairs = pairByKey(d, h)
        assertEquals(
            listOf("bdmv/clipinf/00000.clpi", "bdmv/index.bdmv", "bdmv/stream/00000.m2ts"),
            pairs.map { it.key },
        )
        assertEquals(true, pairs.all { it.disc != null && it.hdd != null })
    }

    @Test
    fun unpairedSidesAreNull() {
        val pairs = pairByKey(
            assertIs<Inventory.Ok>(inventory(rip("BDMV/STREAM/00000.m2ts" to "x"))).files,
            assertIs<Inventory.Ok>(inventory(rip("BDMV/STREAM/00001.m2ts" to "x"))).files,
        )
        assertNull(pairs.single { it.key.endsWith("00000.m2ts") }.hdd)
        assertNull(pairs.single { it.key.endsWith("00001.m2ts") }.disc)
    }

    @Test
    fun bucketsAtTenMiB() {
        assertEquals(10_485_760L, SMALL_FILE_THRESHOLD)
        assertEquals(Bucket.SMALL, bucketOf(SMALL_FILE_THRESHOLD - 1))
        assertEquals(Bucket.MAIN, bucketOf(SMALL_FILE_THRESHOLD))
        assertEquals(Bucket.MAIN, bucketOf(5_583_436_414L))
        assertEquals(Bucket.SMALL, bucketOf(0))
    }

    @Test
    fun classifiesByLastSegments() {
        assertEquals(FileKind.STRICT_METADATA, classify("bdmv/index.bdmv"))
        assertEquals(FileKind.STRICT_METADATA, classify("bdmv/clipinf/00000.clpi"))
        assertEquals(FileKind.STRICT_METADATA, classify("bdmv/backup/clipinf/00000.clpi"))
        assertEquals(FileKind.PATCHABLE_METADATA, classify("bdmv/movieobject.bdmv"))
        assertEquals(FileKind.PATCHABLE_METADATA, classify("bdmv/backup/playlist/00000.mpls"))
        assertEquals(FileKind.STREAM, classify("BDMV/STREAM/00000.M2TS"))
        assertNull(classify("bdmv/stream/ssif/00000.ssif"))
        assertNull(classify("bdmv/meta/dl/bdmt_eng.xml"))
    }

    @Test
    fun metadataClassification() {
        val strict = FileKind.STRICT_METADATA
        val patchable = FileKind.PATCHABLE_METADATA
        assertEquals(FileStatus.MATCH, classifyMetadata(strict, 4, 4, "a", "a"))
        assertEquals(FileStatus.MISMATCH, classifyMetadata(strict, 4, 4, "a", "b"))
        assertEquals(FileStatus.PATCHED_METADATA, classifyMetadata(patchable, 4, 4, "a", "b"))
        assertEquals(FileStatus.MISMATCH, classifyMetadata(patchable, 4, 5, "a", "a"))
    }

    @Test
    fun missingRootOrBdmvIsError() {
        assertIs<Inventory.Error>(inventory(Path.of("definitely-missing-rip-xyz")))
        assertIs<Inventory.Error>(inventory(rip("VIDEO_TS/VTS_01_1.VOB" to "x")))
    }

    @Test
    fun sha256IsLowercaseHex() {
        val file = rip("f" to "abc").resolve("f")
        assertEquals("ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad", sha256(file))
    }
}
