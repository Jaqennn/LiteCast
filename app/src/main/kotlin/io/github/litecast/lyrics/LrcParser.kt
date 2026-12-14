package io.github.litecast.lyrics

internal data class LyricLine(val timeMs: Long, val text: String)

internal object LrcParser {
    private val timestamp = Regex("""\[(\d{1,6}):([0-5]\d)(?:\.(\d{1,3}))?]""")
    private val offset = Regex("""(?i)^\[offset:\s*([+-]?\d+)\s*]$""")
    private val metadata = Regex("""(?i)^\[(ti|ar|al|by|offset|re|ve|length):""")

    fun parse(lrc: String): List<LyricLine> {
        if (lrc.length > 196_608) return emptyList()
        val lines = ArrayList<LyricLine>()
        var advanceMs = 0L
        for (raw in lrc.removePrefix("\uFEFF").lineSequence()) {
            val line = raw.trim()
            val shift = offset.matchEntire(line)
            if (shift != null) {
                shift.groupValues[1].toIntOrNull()?.let { advanceMs = it.toLong() }
                continue
            }
            var index = 0
            val times = mutableListOf<Long>()
            while (index < line.length) {
                val tag = timestamp.matchAt(line, index) ?: break
                val (minutes, seconds, fraction) = tag.destructured
                times += minutes.toLong() * 60_000 + seconds.toLong() * 1000 + fraction.padEnd(3, '0').toInt()
                index = tag.range.last + 1
                while (index < line.length && line[index].isWhitespace()) index++
            }
            val words = line.substring(index).trim()
            if (words.isNotEmpty() && !metadata.containsMatchIn(words)) {
                if (lines.size + times.size > 4096) return emptyList()
                for (time in times) lines += LyricLine(time, words)
            }
        }
        if (lines.size < 2) return emptyList()
        // Positive LRC offset advances the words. Apply the global tag even when it follows the lyrics.
        return lines.sortedBy { it.timeMs }.map { it.copy(timeMs = (it.timeMs - advanceMs).coerceAtLeast(0)) }
    }
}
