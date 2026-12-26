package com.kd5kma.blurayintegritychecker.streamhash

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs

class StreamHashTest {

    private val v = "a".repeat(64)
    private val a = "b".repeat(64)
    private val x = "c".repeat(64)

    private val sample = """
        #format: stream checksums
        #version: 2
        #hash: SHA256
        #extradata 0,                             127, $x
        #software: Lavf63.16.100
        #tb 0: 1/90000
        #media_type 0: video
        #codec_id 0: h264
        #dimensions 0: 1920x1080
        #sar 0: 1/1
        #tb 1: 1/90000
        #media_type 1: audio
        #codec_id 1: dts
        #sample_rate 1: 48000
        #channel_layout_name 1: 7.1
        #stream#, size, hash
        0,  5583436414, $v
        1,  1616519380, $a
    """.trimIndent()

    private fun ok(text: String) = assertIs<ParseResult.Ok>(parseStreamHash(text)).output

    private fun fixture(name: String) =
        checkNotNull(javaClass.getResource("/streamhash/$name")) { "missing fixture $name" }.readText()

    @Test
    fun parsesStandardDigests() {
        assertEquals(
            listOf(StreamDigest(0, 5583436414, v), StreamDigest(1, 1616519380, a)),
            ok(sample).streams,
        )
    }

    @Test
    fun lowercasesHashes() {
        assertEquals(StreamDigest(0, 10, v), ok("0, 10, ${v.uppercase()}").streams.single())
    }

    @Test
    fun parsesExtradata() {
        val out = ok(sample)
        assertEquals(listOf(ExtradataDigest(0, 127, x)), out.extradata)
        assertEquals("127:$x", out.digestKeys()["extradata:0"])
    }

    @Test
    fun capturesHeaderMetadata() {
        val h = ok(sample).header
        assertEquals("stream checksums", h["format"])
        assertEquals("2", h["version"])
        assertEquals("SHA256", h["hash"])
        assertEquals("Lavf63.16.100", h["software"])
        assertEquals("1/90000", h["tb:0"])
        assertEquals("video", h["media_type:0"])
        assertEquals("h264", h["codec_id:0"])
        assertEquals("1920x1080", h["dimensions:0"])
        assertEquals("1/1", h["sar:0"])
        assertEquals("48000", h["sample_rate:1"])
        assertEquals("7.1", h["channel_layout_name:1"])
        assertEquals(null, h["stream"]) // the `#stream#, size, hash` column header is not metadata
    }

    @Test
    fun ignoresBlankLinesAndWhitespace() {
        val messy = "\n\n   0 ,   10 ,  $v   \r\n\t\n  #extradata   0 ,  31 , $x\n\n"
        assertEquals(mapOf("stream:0" to "10:$v", "extradata:0" to "31:$x"), ok(messy).digestKeys())
    }

    @Test
    fun capturedFfmpegOutputParses() {
        val out = ok(fixture("tng-s2d1-00000.m2ts.txt"))
        assertEquals(19, out.streams.size)
        assertEquals((0..18).toList(), out.streams.map { it.index })
        assertEquals(
            StreamDigest(0, 5583436414, "316c9be4b5f6775f119e46a8e817e679e454293bc96944b79ed4a2456df27c1e"),
            out.streams.first(),
        )
        assertEquals(
            StreamDigest(18, 11264128, "6bd52bbd639d4161126430c897eed02d6d4b416804ea5347f5608e9bcedad85d"),
            out.streams.last(),
        )
        assertEquals(
            listOf(ExtradataDigest(0, 127, "d7fb8dfcb964173e1eda6d4225d957467ca1c3a25f41be6ea7281360f850b18d")),
            out.extradata,
        )
        assertEquals("stream checksums", out.header["format"])
        assertEquals("dts", out.header["codec_id:1"])
        assertEquals("hdmv_pgs_subtitle", out.header["codec_id:18"])
        assertEquals(20, out.digestKeys().size)
    }

    @Test
    fun capturedFfmpegOutputComparison() {
        val disc = fixture("tng-s2d1-00000.m2ts.txt")
        assertEquals(CompareResult.Match, compare(parseStreamHash(disc), parseStreamHash(disc)))

        val corrupted = disc.replace(
            "60b558fe29efc986b2c44253d0d6f84b15988db8454431eb9da46c415db32d77",
            "60b558fe29efc986b2c44253d0d6f84b15988db8454431eb9da46c415db32d78",
        )
        assertEquals(
            CompareResult.Mismatch(setOf("stream:10"), emptySet(), emptySet()),
            compare(parseStreamHash(disc), parseStreamHash(corrupted)),
        )
    }

    @Test
    fun identicalOutputsMatch() {
        assertEquals(CompareResult.Match, compare(parseStreamHash(sample), parseStreamHash(sample)))
    }

    @Test
    fun hashCaseDoesNotMatter() {
        val upper = sample.replace(v, v.uppercase()).replace(x, x.uppercase())
        assertEquals(CompareResult.Match, compare(parseStreamHash(sample), parseStreamHash(upper)))
    }

    @Test
    fun differingHashIsMismatch() {
        val result = compare(parseStreamHash(sample), parseStreamHash(sample.replace(a, "d".repeat(64))))
        assertEquals(CompareResult.Mismatch(setOf("stream:1"), emptySet(), emptySet()), result)
    }

    @Test
    fun differingSizeIsMismatch() {
        val result = compare(parseStreamHash(sample), parseStreamHash(sample.replace("1616519380", "1616519381")))
        assertEquals(CompareResult.Mismatch(setOf("stream:1"), emptySet(), emptySet()), result)
    }

    @Test
    fun differingExtradataIsMismatch() {
        val hdd = sample.replace("127, $x", "128, $x")
        val result = compare(parseStreamHash(sample), parseStreamHash(hdd))
        assertEquals(CompareResult.Mismatch(setOf("extradata:0"), emptySet(), emptySet()), result)
    }

    @Test
    fun missingKeysReportedPerSide() {
        val withoutAudio = sample.lines().filterNot { it.startsWith("1,") }.joinToString("\n")
        assertEquals(
            CompareResult.Mismatch(emptySet(), emptySet(), setOf("stream:1")),
            compare(parseStreamHash(sample), parseStreamHash(withoutAudio)),
        )
        assertEquals(
            CompareResult.Mismatch(emptySet(), setOf("stream:1"), emptySet()),
            compare(parseStreamHash(withoutAudio), parseStreamHash(sample)),
        )
    }

    @Test
    fun emptyOutputIsParseErr() {
        assertIs<ParseResult.Error>(parseStreamHash(""))
        assertIs<ParseResult.Error>(parseStreamHash("  \n\n "))
        assertIs<CompareResult.ParseErr>(compare(parseStreamHash(""), parseStreamHash(sample)))
        assertIs<CompareResult.ParseErr>(compare(parseStreamHash(sample), parseStreamHash("")))
    }

    @Test
    fun headerOnlyIsParseErr() {
        val headerOnly = sample.lines().filter { it.startsWith("#") && !it.startsWith("#extradata") }.joinToString("\n")
        assertIs<ParseResult.Error>(parseStreamHash(headerOnly))
    }

    @Test
    fun malformedLinesAreParseErr() {
        assertIs<ParseResult.Error>(parseStreamHash("$sample\ngarbage"))
        assertIs<ParseResult.Error>(parseStreamHash("0, 10, not-hex"))
        assertIs<ParseResult.Error>(parseStreamHash("0, $v")) // size column missing
        assertIs<ParseResult.Error>(parseStreamHash("0,v,SHA256=$v")) // not the streamhash layout
        assertIs<ParseResult.Error>(parseStreamHash("#extradata 0, abc, $x"))
    }

    @Test
    fun duplicateIndexesAreParseErr() {
        assertIs<ParseResult.Error>(parseStreamHash("0, 10, $v\n0, 10, $a"))
        assertIs<ParseResult.Error>(parseStreamHash("#extradata 0, 31, $x\n#extradata 0, 31, $v\n0, 10, $v"))
        // A lossy map would keep only the last line and Match the HDD side.
        assertIs<CompareResult.ParseErr>(
            compare(parseStreamHash("0, 10, $a\n0, 10, $v"), parseStreamHash("0, 10, $v")),
        )
    }

    @Test
    fun invalidExtradataIsParseErr() {
        assertIs<ParseResult.Error>(parseStreamHash("#extradata 0, -1, $x\n0, 10, $v"))
        assertIs<ParseResult.Error>(parseStreamHash("#extradata 0, 31, not-a-hash\n0, 10, $v"))
        assertIs<ParseResult.Error>(parseStreamHash("#extradata 0, 31,\n0, 10, $v"))
    }

    @Test
    fun invalidOrOverflowingIndexIsParseErr() {
        assertIs<ParseResult.Error>(parseStreamHash("12345678901234567890, 10, $v"))
        assertIs<ParseResult.Error>(parseStreamHash("-1, 10, $v"))
        assertIs<ParseResult.Error>(parseStreamHash("#extradata 12345678901234567890, 31, $x"))
        assertIs<ParseResult.Error>(parseStreamHash("0, 99999999999999999999, $v")) // size overflows Long
    }

    @Test
    fun sha256DigestsMustBe64HexChars() {
        val short = v.dropLast(1)
        assertIs<ParseResult.Error>(parseStreamHash("#hash: SHA256\n0, 10, $short"))
        assertIs<ParseResult.Error>(parseStreamHash("#hash: SHA256\n0, 10, ${v}0"))
        assertIs<ParseResult.Error>(parseStreamHash("#hash: SHA256\n#extradata 0, 31, $short\n0, 10, $v"))
        // Length is only enforced for SHA256; other algorithms keep their own digest length.
        assertIs<ParseResult.Ok>(parseStreamHash("#hash: MD5\n0, 10, ${"e".repeat(32)}"))
    }
}
