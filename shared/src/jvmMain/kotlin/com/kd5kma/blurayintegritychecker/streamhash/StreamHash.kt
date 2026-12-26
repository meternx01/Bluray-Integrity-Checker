package com.kd5kma.blurayintegritychecker.streamhash

/** One `<idx>, <size>, <hash>` line following `#stream#, size, hash` in `ffmpeg -f streamhash` output. */
data class StreamDigest(val index: Int, val size: Long, val hash: String)

/** One `#extradata <idx>, <size>, <hash>` line. */
data class ExtradataDigest(val index: Int, val size: Long, val hash: String)

data class StreamHashOutput(
    /** Per-stream entries keyed `"<name>:<idx>"` (e.g. `media_type:0`), global ones by `<name>` (e.g. `hash`). */
    val header: Map<String, String>,
    val extradata: List<ExtradataDigest>,
    val streams: List<StreamDigest>,
) {
    fun digestKeys(): Map<String, String> =
        extradata.associate { "extradata:${it.index}" to "${it.size}:${it.hash}" } +
            streams.associate { "stream:${it.index}" to "${it.size}:${it.hash}" }
}

sealed interface ParseResult {
    data class Ok(val output: StreamHashOutput) : ParseResult
    data class Error(val reason: String) : ParseResult
}

sealed interface CompareResult {
    data object Match : CompareResult
    data class Mismatch(
        val differing: Set<String>,
        val missingOnDisc: Set<String>,
        val missingOnHdd: Set<String>,
    ) : CompareResult
    data class ParseErr(val reason: String) : CompareResult
}

private val DIGEST = Regex("""^(\d+)\s*,\s*(\d+)\s*,\s*([0-9A-Fa-f]+)$""")
private val EXTRADATA = Regex("""^#extradata\s+(\d+)\s*,\s*(\d+)\s*,\s*([0-9A-Fa-f]+)$""")
private val STREAM_HEADER = Regex("""^#(\w+)\s+(\d+):\s*(.*)$""")
private val GLOBAL_HEADER = Regex("""^#(\w+):\s*(.*)$""")
private const val COLUMN_HEADER = "#stream#, size, hash"
private const val SHA256_HEX_LENGTH = 64

fun parseStreamHash(text: String): ParseResult = parseStreamHash(text.lineSequence())

fun parseStreamHash(lines: Sequence<String>): ParseResult {
    val header = mutableMapOf<String, String>()
    val extradata = mutableListOf<ExtradataDigest>()
    val streams = mutableListOf<StreamDigest>()

    for (raw in lines) {
        val line = raw.trim()
        if (line.isEmpty() || line == COLUMN_HEADER) continue

        if (line.startsWith("#extradata")) {
            val m = EXTRADATA.matchEntire(line)
            val index = m?.groupValues?.get(1)?.toIntOrNull()
            val size = m?.groupValues?.get(2)?.toLongOrNull()
            if (index == null || size == null) return ParseResult.Error("malformed extradata line: $line")
            if (extradata.any { it.index == index }) return ParseResult.Error("duplicate extradata index: $line")
            extradata += ExtradataDigest(index, size, m.groupValues[3].lowercase())
            continue
        }

        if (line.startsWith("#")) {
            val m = STREAM_HEADER.matchEntire(line)
            if (m != null) {
                header["${m.groupValues[1]}:${m.groupValues[2]}"] = m.groupValues[3]
            } else {
                val g = GLOBAL_HEADER.matchEntire(line)
                if (g != null) {
                    val name = g.groupValues[1]
                    // `#hash` gates digest validation; a second one must not override the first.
                    if (name == "hash" && name in header) return ParseResult.Error("duplicate #hash header: $line")
                    header[name] = g.groupValues[2]
                }
            }
            continue
        }

        // Never skip a digest line we can't read: a silently dropped stream could turn into a false MATCH.
        val m = DIGEST.matchEntire(line)
        val index = m?.groupValues?.get(1)?.toIntOrNull()
        val size = m?.groupValues?.get(2)?.toLongOrNull()
        if (index == null || size == null) return ParseResult.Error("malformed digest line: $line")
        if (streams.any { it.index == index }) return ParseResult.Error("duplicate stream index: $line")
        streams += StreamDigest(index, size, m.groupValues[3].lowercase())
    }

    if (streams.isEmpty()) return ParseResult.Error("no stream digests")
    // The runner always passes `-hash sha256`; anything else means the digests can't be length-checked or compared.
    if (!header["hash"].equals("SHA256", ignoreCase = true)) {
        return ParseResult.Error("unsupported or missing #hash header: ${header["hash"]}")
    }
    val bad = (extradata.map { it.hash } + streams.map { it.hash }).firstOrNull { it.length != SHA256_HEX_LENGTH }
    if (bad != null) return ParseResult.Error("not a SHA-256 digest: $bad")
    return ParseResult.Ok(StreamHashOutput(header, extradata, streams))
}

fun compare(disc: ParseResult, hdd: ParseResult): CompareResult {
    if (disc is ParseResult.Error) return CompareResult.ParseErr("disc: ${disc.reason}")
    if (hdd is ParseResult.Error) return CompareResult.ParseErr("hdd: ${hdd.reason}")
    val d = (disc as ParseResult.Ok).output.digestKeys()
    val h = (hdd as ParseResult.Ok).output.digestKeys()

    val missingOnDisc = h.keys - d.keys
    val missingOnHdd = d.keys - h.keys
    val differing = (d.keys intersect h.keys).filterTo(sortedSetOf()) { d[it] != h[it] }
    return if (missingOnDisc.isEmpty() && missingOnHdd.isEmpty() && differing.isEmpty()) {
        CompareResult.Match
    } else {
        CompareResult.Mismatch(differing, missingOnDisc, missingOnHdd)
    }
}
