package com.kd5kma.blurayintegritychecker.streamhash

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue

class StreamHashCompareTest {

    private val disc = checkNotNull(javaClass.getResource("/streamhash/tng-s2d1-00000.m2ts.txt")).readText()

    private val hash10 = "60b558fe29efc986b2c44253d0d6f84b15988db8454431eb9da46c415db32d77"
    private val hash10Bad = "60b558fe29efc986b2c44253d0d6f84b15988db8454431eb9da46c415db32d78"
    private val stream10 = StreamDigest(10, 12763794, hash10)
    private val stream18 = StreamDigest(18, 11264128, "6bd52bbd639d4161126430c897eed02d6d4b416804ea5347f5608e9bcedad85d")
    private val extradata0 = ExtradataDigest(0, 127, "d7fb8dfcb964173e1eda6d4225d957467ca1c3a25f41be6ea7281360f850b18d")

    private fun cmp(discText: String, hddText: String) = compare(parseStreamHash(discText), parseStreamHash(hddText))

    private fun withoutLine(text: String, prefix: String) =
        text.lines().filterNot { it.startsWith(prefix) }.joinToString("\n")

    @Test
    fun exactMatch() {
        assertEquals(StreamHashComparison.Match, cmp(disc, disc))
        val upper = disc.lines().joinToString("\n") { if (it.startsWith("#")) it else it.uppercase() }
        assertEquals(StreamHashComparison.Match, cmp(disc, upper))
    }

    @Test
    fun singleStreamHashChange() {
        assertEquals(
            StreamHashComparison.Mismatch(
                streams = listOf(EntryDiff.Changed(10, stream10, stream10.copy(hash = hash10Bad))),
                extradata = emptyList(),
            ),
            cmp(disc, disc.replace(hash10, hash10Bad)),
        )
    }

    @Test
    fun singleStreamSizeChange() {
        val result = assertIs<StreamHashComparison.Mismatch>(cmp(disc, disc.replace("1616519380", "1616519381")))
        val changed = assertIs<EntryDiff.Changed<StreamDigest>>(result.streams.single())
        assertEquals(1, changed.index)
        assertEquals(1616519380, changed.disc.size)
        assertEquals(1616519381, changed.hdd.size)
        assertEquals(changed.disc.hash, changed.hdd.hash)
        assertTrue(result.extradata.isEmpty())
    }

    @Test
    fun extradataChange() {
        assertEquals(
            StreamHashComparison.Mismatch(
                streams = emptyList(),
                extradata = listOf(EntryDiff.Changed(0, extradata0, extradata0.copy(size = 128))),
            ),
            cmp(disc, disc.replace("127, d7fb", "128, d7fb")),
        )
    }

    @Test
    fun missingExtradata() {
        assertEquals(
            StreamHashComparison.Mismatch(emptyList(), listOf(EntryDiff.MissingOnHdd(0, extradata0))),
            cmp(disc, withoutLine(disc, "#extradata")),
        )
    }

    @Test
    fun missingAndExtraStream() {
        val without18 = withoutLine(disc, "18,")
        assertEquals(
            StreamHashComparison.Mismatch(listOf(EntryDiff.MissingOnHdd(18, stream18)), emptyList()),
            cmp(disc, without18),
        )
        assertEquals(
            StreamHashComparison.Mismatch(listOf(EntryDiff.ExtraOnHdd(18, stream18)), emptyList()),
            cmp(without18, disc),
        )
    }

    @Test
    fun conflictingStreamSets() {
        // HDD lost stream 18, gained an unknown stream 19, and stream 10 is corrupted — all reported, in index order.
        val stream19 = StreamDigest(19, 42, "e".repeat(64))
        val hdd = withoutLine(disc.replace(hash10, hash10Bad), "18,") + "\n19, 42, ${stream19.hash}"
        assertEquals(
            StreamHashComparison.Mismatch(
                streams = listOf(
                    EntryDiff.Changed(10, stream10, stream10.copy(hash = hash10Bad)),
                    EntryDiff.MissingOnHdd(18, stream18),
                    EntryDiff.ExtraOnHdd(19, stream19),
                ),
                extradata = emptyList(),
            ),
            cmp(disc, hdd),
        )
    }

    @Test
    fun parseErrorOnEitherSide() {
        assertEquals(StreamHashComparison.ParseErr("disc: no stream digests"), cmp("#hash: SHA256", disc))
        assertEquals(StreamHashComparison.ParseErr("hdd: no stream digests"), cmp(disc, "#hash: SHA256"))
    }
}
