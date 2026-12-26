package com.kd5kma.blurayintegritychecker.streamhash

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs

class StreamHashTest {

    private val v = "a".repeat(64)
    private val a = "b".repeat(64)
    private val x = "c".repeat(64)

    private val sample = """
        #format: frame checksums
        #version: 2
        #hash: SHA256
        #extradata 0,                  31, $x
        #media_type 0: video
        #codec_id 0: h264
        #dimensions 0: 1920x1080
        #sar 0: 1/1
        #media_type 1: audio
        #sample_rate 1: 48000
        #channel_layout_name 1: 5.1(side)
        0,v,SHA256=$v
        1,a,SHA256=$a
    """.trimIndent()

    private fun ok(text: String) = assertIs<ParseResult.Ok>(parseStreamHash(text)).output

    @Test
    fun parsesStandardDigests() {
        assertEquals(
            listOf(StreamDigest(0, "v", "SHA256", v), StreamDigest(1, "a", "SHA256", a)),
            ok(sample).streams,
        )
    }

    @Test
    fun lowercasesHashes() {
        assertEquals(StreamDigest(0, "v", "SHA256", v), ok("0,v,sha256=${v.uppercase()}").streams.single())
    }

    @Test
    fun parsesExtradata() {
        val out = ok(sample)
        assertEquals(listOf(ExtradataDigest(0, 31, x)), out.extradata)
        assertEquals("31:$x", out.digestKeys()["extradata:0"])
    }

    @Test
    fun capturesHeaderMetadata() {
        val h = ok(sample).header
        assertEquals("video", h["media_type:0"])
        assertEquals("1920x1080", h["dimensions:0"])
        assertEquals("5.1(side)", h["channel_layout_name:1"])
        assertEquals("SHA256", h["hash"])
    }

    @Test
    fun ignoresBlankLinesAndWhitespace() {
        val messy = "\n\n   0,v,SHA256=$v   \r\n\t\n  #extradata 0, 31, $x\n\n"
        assertEquals(setOf("stream:0", "extradata:0"), ok(messy).digestKeys().keys)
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
    fun differingExtradataIsMismatch() {
        val hdd = sample.replace("#extradata 0,                  31,", "#extradata 0, 32,")
        val result = compare(parseStreamHash(sample), parseStreamHash(hdd))
        assertEquals(CompareResult.Mismatch(setOf("extradata:0"), emptySet(), emptySet()), result)
    }

    @Test
    fun missingKeysReportedPerSide() {
        val withoutAudio = sample.lines().filterNot { it.startsWith("1,a,") }.joinToString("\n")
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
        assertIs<ParseResult.Error>(parseStreamHash("0,v,SHA256=not-hex"))
        assertIs<ParseResult.Error>(parseStreamHash("#extradata 0, abc, $x"))
    }
}
