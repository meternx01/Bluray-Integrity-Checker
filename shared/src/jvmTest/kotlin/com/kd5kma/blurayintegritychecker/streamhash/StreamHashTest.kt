package com.kd5kma.blurayintegritychecker.streamhash

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue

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

    /** Prefix the mandatory `#hash: SHA256` header so a test exercises its own check, not the header check. */
    private fun sha(body: String) = "#hash: SHA256\n$body"

    private fun err(text: String, reason: String) {
        val e = assertIs<ParseResult.Error>(parseStreamHash(text))
        assertTrue(e.reason.startsWith(reason), "expected '$reason…' but was '${e.reason}'")
    }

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
        assertEquals(StreamDigest(0, 10, v), ok(sha("0, 10, ${v.uppercase()}")).streams.single())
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
        val messy = "\n  #hash:   SHA256  \n   0 ,   10 ,  $v   \r\n\t\n  #extradata   0 ,  31 , $x\n\n"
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
        err(headerOnly, "no stream digests")
    }

    @Test
    fun extradataWithoutStreamDigestsIsParseErr() {
        // Valid header + valid extradata, but zero stream lines: extradata alone must never verify a file.
        err(sha("#extradata 0, 127, $x\n#stream#, size, hash"), "no stream digests")
        val noStreams = sample.lines().filterNot { it.matches(Regex("""^\d+,.*""")) }.joinToString("\n")
        err(noStreams, "no stream digests")
    }

    @Test
    fun malformedLinesAreParseErr() {
        err("$sample\ngarbage", "malformed digest line")
        err(sha("0, 10, not-hex"), "malformed digest line")
        err(sha("0, $v"), "malformed digest line") // size column missing
        err(sha("0,v,SHA256=$v"), "malformed digest line") // not the streamhash layout
        err(sha("#extradata 0, abc, $x"), "malformed extradata line")
    }

    @Test
    fun duplicateIndexesAreParseErr() {
        err(sha("0, 10, $v\n0, 10, $a"), "duplicate stream index")
        err(sha("#extradata 0, 31, $x\n#extradata 0, 31, $v\n0, 10, $v"), "duplicate extradata index")
        // A lossy map would keep only the last line and Match the HDD side.
        assertIs<CompareResult.ParseErr>(
            compare(parseStreamHash(sha("0, 10, $a\n0, 10, $v")), parseStreamHash(sha("0, 10, $v"))),
        )
    }

    @Test
    fun invalidExtradataIsParseErr() {
        err(sha("#extradata 0, -1, $x\n0, 10, $v"), "malformed extradata line")
        err(sha("#extradata 0, 31, not-a-hash\n0, 10, $v"), "malformed extradata line")
        err(sha("#extradata 0, 31,\n0, 10, $v"), "malformed extradata line")
    }

    @Test
    fun invalidOrOverflowingIndexIsParseErr() {
        err(sha("12345678901234567890, 10, $v"), "malformed digest line")
        err(sha("-1, 10, $v"), "malformed digest line")
        err(sha("#extradata 12345678901234567890, 31, $x"), "malformed extradata line")
        err(sha("0, 99999999999999999999, $v"), "malformed digest line") // size overflows Long
    }

    @Test
    fun sha256DigestsMustBe64HexChars() {
        val short = v.dropLast(1)
        err(sha("0, 10, $short"), "not a SHA-256 digest")
        err(sha("0, 10, ${v}0"), "not a SHA-256 digest")
        err(sha("#extradata 0, 31, $short\n0, 10, $v"), "not a SHA-256 digest")
    }

    @Test
    fun duplicateHashHeaderIsParseErr() {
        // A later SHA256 header must not launder an earlier MD5 one past validation.
        err("#hash: MD5\n#hash: SHA256\n0, 10, $v", "duplicate #hash header")
        err("#hash: SHA256\n#hash: MD5\n0, 10, $v", "duplicate #hash header")
        err("#hash: SHA256\n#hash: SHA256\n0, 10, $v", "duplicate #hash header")
        err(sample.replace("#stream#, size, hash", "#hash: SHA256\n#stream#, size, hash"), "duplicate #hash header")
    }

    @Test
    fun missingOrUnsupportedHashHeaderIsParseErr() {
        err("0, 10, $v", "unsupported or missing #hash header")
        err(sample.replace("#hash: SHA256", "#hash: MD5"), "unsupported or missing #hash header")
        err("#hash: MD5\n0, 10, ${"e".repeat(32)}", "unsupported or missing #hash header")
        err(sample.lines().filterNot { it.startsWith("#hash") }.joinToString("\n"), "unsupported or missing #hash header")
        // ...so two non-SHA256 outputs with identical digests can never Match.
        val md5 = "#hash: MD5\n0, 10, ${"e".repeat(32)}"
        assertIs<CompareResult.ParseErr>(compare(parseStreamHash(md5), parseStreamHash(md5)))
        assertIs<ParseResult.Ok>(parseStreamHash(sample.replace("#hash: SHA256", "#hash: sha256")))
    }
}
