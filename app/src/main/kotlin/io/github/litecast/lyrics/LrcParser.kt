package io.github.litecast.lyrics

internal data class LyricLine(val timeMs: Long, val text: String)

internal object LrcParser {
    private val timestamp = Regex("""\[(\d{1,6}):([0-5]\d)(?:\.(\d{1,3}))?]""")
    private val offset = Regex("""(?i)^\[offset:\s*([+-]?\d+)\s*]$""")
    private val metadata = Regex("""(?i)^\[(ti|ar|al|by|offset|re|ve|length):""")

    private val entity = Regex("""&(#(?:[0-9]{1,7}|[xX][0-9A-Fa-f]{1,6})|[A-Za-z]{2,8});""")

    private fun decodeEntity(match: MatchResult): String {
        val name = match.groupValues[1]
        if (name[0] == '#') {
            val code = if (name[1] == 'x' || name[1] == 'X') name.substring(2).toInt(16) else name.substring(1).toInt()
            return if (code in 1..0x10ffff && code !in 0xd800..0xdfff) String(Character.toChars(code)) else match.value
        }
        return when (name) {
            "amp" -> "&"
            "quot" -> "\""
            "apos" -> "'"
            "lt" -> "<"
            "gt" -> ">"
            "nbsp", "emsp", "ensp", "thinsp" -> " "
            "lsquo" -> "‘"
            "rsquo" -> "’"
            "ldquo" -> "“"
            "rdquo" -> "”"
            "hellip" -> "…"
            "mdash" -> "—"
            "ndash" -> "–"
            "middot" -> "·"
            else -> match.value
        }
    }

    private fun Char.isHan() = this in '\u3400'..'\u9fff' || this in '\uf900'..'\ufaff'

    private fun Char.isHidden() = this == '\ufeff' || this == '\u00ad' || this == '\u200b' ||
        this in '\u200e'..'\u200f' || this in '\u202a'..'\u202e' || this in '\u2060'..'\u2069'

    private fun clean(words: String): String {
        val text = if ('&' in words) entity.replace(words, ::decodeEntity) else words
        val lastRightQuote = text.lastIndexOf('’')
        return buildString(text.length) {
            var space = false
            var closingQuote = '\u0000'
            for ((i, c) in text.withIndex()) {
                if (c.isWhitespace()) { space = isNotEmpty(); continue }
                if (c.isHidden() || c.isISOControl()) continue
                val before = lastOrNull() ?: ' '
                val after = text.getOrNull(i + 1) ?: ' '
                // Drop stray joiners around Chinese/Latin text without breaking emoji sequences.
                if (c == '\u200c' || c == '\u200d') {
                    if (space || before.isHan() || after.isHan() || before < '\u0080' || after < '\u0080') continue
                }
                // Keep ordinary punctuation, English apostrophes and paired quotations.
                if (c in "'‘’＇`｀") {
                    when {
                        c == closingQuote && (before.isHan() || !after.isLetterOrDigit()) -> closingQuote = '\u0000'
                        c == '‘' && i < lastRightQuote -> closingQuote = '’'
                        c in "'＇" && !after.isWhitespace() && (space || !before.isLetterOrDigit()) -> closingQuote = c
                        before.isHan() || (space || isEmpty()) && after.isWhitespace() -> continue
                    }
                }
                if (before.isHan() && after.isWhitespace() && (c in "·•|" || space && c in ",.，。、")) continue
                if (space) append(' ')
                space = false
                append(c)
            }
        }
    }

    fun parse(lrc: String): List<LyricLine> {
        if (lrc.length > 196_608) return emptyList()
        val lines = ArrayList<LyricLine>()
        var advanceMs = 0L
        for (raw in lrc.lineSequence()) {
            val line = raw.trim { it.isWhitespace() || it.isHidden() }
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
                while (index < line.length && (line[index].isWhitespace() || line[index].isHidden())) index++
            }
            if (times.isEmpty()) continue
            val words = clean(line.substring(index))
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
