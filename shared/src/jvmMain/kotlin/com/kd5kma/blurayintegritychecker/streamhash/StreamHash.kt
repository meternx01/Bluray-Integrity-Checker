package com.kd5kma.blurayintegritychecker.streamhash

/** One `<idx>,<type>,<ALGO>=<hash>` line from `ffmpeg -f streamhash`. */
data class StreamDigest(val index: Int, val mediaType: String, val algorithm: String, val hash: String)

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
            streams.associate { "stream:${it.index}" to "${it.mediaType}:${it.algorithm}=${it.hash}" }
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

private val DIGEST = Regex("""^(\d+),(\w+),(\w+)=([0-9A-Fa-f]+)$""")
private val STREAM_HEADER = Regex("""^#(\w+)\s+(\d+):\s*(.*)$""")
private val GLOBAL_HEADER = Regex("""^#(\w+):?\s*(.*)$""")

fun parseStreamHash(text: String): ParseResult = parseStreamHash(text.lineSequence())

fun parseStreamHash(lines: Sequence<String>): ParseResult {
    val header = mutableMapOf<String, String>()
    val extradata = mutableListOf<ExtradataDigest>()
    val streams = mutableListOf<StreamDigest>()

    for (raw in lines) {
        val line = raw.trim()
        if (line.isEmpty()) continue

        if (line.startsWith("#extradata")) {
            val parts = line.removePrefix("#extradata").split(',').map { it.trim() }
            val index = parts.getOrNull(0)?.toIntOrNull()
            val size = parts.getOrNull(1)?.toLongOrNull()
            val hash = parts.getOrNull(2)?.substringAfter('=')?.lowercase()
            if (parts.size != 3 || index == null || size == null || hash.isNullOrEmpty()) {
                return ParseResult.Error("malformed extradata line: $line")
            }
            extradata += ExtradataDigest(index, size, hash)
            continue
        }

        if (line.startsWith("#")) {
            val m = STREAM_HEADER.matchEntire(line)
            if (m != null) {
                header["${m.groupValues[1]}:${m.groupValues[2]}"] = m.groupValues[3]
            } else {
                GLOBAL_HEADER.matchEntire(line)?.let { header[it.groupValues[1]] = it.groupValues[2] }
            }
            continue
        }

        // Never skip a digest line we can't read: a silently dropped stream could turn into a false MATCH.
        val m = DIGEST.matchEntire(line) ?: return ParseResult.Error("malformed digest line: $line")
        streams += StreamDigest(
            index = m.groupValues[1].toInt(),
            mediaType = m.groupValues[2],
            algorithm = m.groupValues[3].uppercase(),
            hash = m.groupValues[4].lowercase(),
        )
    }

    if (extradata.isEmpty() && streams.isEmpty()) return ParseResult.Error("no digests")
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
