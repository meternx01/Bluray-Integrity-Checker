package com.kd5kma.blurayintegritychecker.streamhash

/** One disagreement between disc and HDD for the stream (or extradata) at [index]. */
sealed interface EntryDiff<out T> {
    val index: Int

    /** Present on the disc, absent from the HDD rip. */
    data class MissingOnHdd<T>(override val index: Int, val disc: T) : EntryDiff<T>

    /** Present on the HDD rip, absent from the disc. */
    data class ExtraOnHdd<T>(override val index: Int, val hdd: T) : EntryDiff<T>

    /** Present on both sides; size and/or hash differ. */
    data class Changed<T>(override val index: Int, val disc: T, val hdd: T) : EntryDiff<T>
}

sealed interface StreamHashComparison {
    data object Match : StreamHashComparison

    /** Diffs are sorted by index; at least one list is non-empty. */
    data class Mismatch(
        val streams: List<EntryDiff<StreamDigest>>,
        val extradata: List<EntryDiff<ExtradataDigest>>,
    ) : StreamHashComparison

    data class ParseErr(val reason: String) : StreamHashComparison
}

fun compare(disc: ParseResult, hdd: ParseResult): StreamHashComparison {
    if (disc is ParseResult.Error) return StreamHashComparison.ParseErr("disc: ${disc.reason}")
    if (hdd is ParseResult.Error) return StreamHashComparison.ParseErr("hdd: ${hdd.reason}")
    val d = (disc as ParseResult.Ok).output
    val h = (hdd as ParseResult.Ok).output

    // The parser rejects duplicate indexes, so keying by index is lossless.
    val streams = diffByIndex(d.streams.associateBy { it.index }, h.streams.associateBy { it.index })
    val extradata = diffByIndex(d.extradata.associateBy { it.index }, h.extradata.associateBy { it.index })
    if (streams.isEmpty() && extradata.isEmpty()) return StreamHashComparison.Match
    return StreamHashComparison.Mismatch(streams, extradata)
}

private fun <T> diffByIndex(disc: Map<Int, T>, hdd: Map<Int, T>): List<EntryDiff<T>> {
    val diffs = mutableListOf<EntryDiff<T>>()
    for (index in (disc.keys + hdd.keys).sorted()) {
        val d = disc[index]
        val h = hdd[index]
        if (d != null && h == null) {
            diffs += EntryDiff.MissingOnHdd(index, d)
        } else if (d == null && h != null) {
            diffs += EntryDiff.ExtraOnHdd(index, h)
        } else if (d != null && h != null && d != h) {
            diffs += EntryDiff.Changed(index, d, h)
        }
    }
    return diffs
}
