package com.zonik.app.ui.screens.nowplaying

/**
 * Karaoke fill for a synced lyric line: how many characters have been sung at a playback position.
 *
 * Most lyrics give only each line's start time, so the fill is estimated: the line is "sung" from
 * its start to the next line's start, or to start + ~90 ms per character + 0.5 s when the gap is
 * longer (an instrumental break), and the fill then holds at the end of the line. Characters are
 * the weight, so long words take longer. Enhanced LRC word stamps (`<mm:ss.xx>word`) are used
 * exactly when a line carries them.
 */
object Karaoke {
    private val WORD_STAMP = Regex("""<(\d{1,3}):(\d{1,2})(?:[.:](\d{1,3}))?>""")
    private const val MS_PER_CHAR = 90L
    private const val TAIL_MS = 500L
    private const val GAP_MS = 150L

    /** Display text, and the start time of each word as (first char index, ms) when stamped. */
    data class Line(val text: String, val wordStarts: List<Pair<Int, Long>>)

    fun parse(raw: String): Line {
        if (!WORD_STAMP.containsMatchIn(raw)) return Line(raw, emptyList())
        val sb = StringBuilder()
        val starts = mutableListOf<Pair<Int, Long>>()
        var last = 0
        for (m in WORD_STAMP.findAll(raw)) {
            sb.append(raw, last, m.range.first)
            val frac = (m.groupValues[3].ifEmpty { "0" }).padEnd(3, '0').take(3)
            val ms = m.groupValues[1].toLong() * 60_000 + m.groupValues[2].toLong() * 1000 + frac.toLong()
            // The stamp belongs to the word after it; skip leading spaces so the index is the word's.
            var at = sb.length
            val rest = raw.substring(m.range.last + 1)
            at += rest.length - rest.trimStart().length
            starts.add(at to ms)
            last = m.range.last + 1
        }
        sb.append(raw, last, raw.length)
        val text = sb.toString().replace(Regex("\\s+"), " ").trim()
        // Re-map indices after trimming/collapsing is not worth the complexity: clamp instead.
        return Line(text, starts.map { (i, ms) -> i.coerceIn(0, text.length) to ms }.sortedBy { it.second })
    }

    /** Characters of [line] sung at [positionMs], for a line starting at [startMs] whose next line
     *  starts at [nextMs] (or -1 when it is the last). */
    fun filled(line: Line, startMs: Long, nextMs: Long, positionMs: Long): Int {
        val n = line.text.length
        if (n == 0 || positionMs < startMs) return 0
        val estEnd = startMs + n * MS_PER_CHAR + TAIL_MS
        val end = if (nextMs > startMs) minOf(nextMs - GAP_MS, estEnd).coerceAtLeast(startMs + 1) else estEnd
        if (line.wordStarts.isNotEmpty()) {
            val ws = line.wordStarts
            val i = ws.indexOfLast { it.second <= positionMs }
            if (i < 0) return 0
            val (fromChar, fromMs) = ws[i]
            val (toChar, toMs) = if (i + 1 < ws.size) ws[i + 1] else n to maxOf(end, fromMs + 1)
            val f = ((positionMs - fromMs).toDouble() / (toMs - fromMs).coerceAtLeast(1)).coerceIn(0.0, 1.0)
            return (fromChar + (toChar - fromChar) * f).toInt().coerceIn(0, n)
        }
        val f = ((positionMs - startMs).toDouble() / (end - startMs)).coerceIn(0.0, 1.0)
        return (n * f).toInt().coerceIn(0, n)
    }
}
