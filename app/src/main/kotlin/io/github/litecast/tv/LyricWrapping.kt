package io.github.litecast.tv

// Keep punctuation and closing quotes on the preceding line. The parser has normalized spaces.
private val boundary = Regex(""" |[，。！？、：；…!?;,:]+[”’」』）】"]* ?""")

/** Balance whole phrases using caret positions from a single unwrapped layout. */
internal fun balanceLyric(text: String, width: Int, x: (Int) -> Float): String {
    if (text.none { it in '\u3400'..'\u9fff' } || x(text.length) <= width) return text
    val stops = mutableListOf(0)
    for (match in boundary.findAll(text)) {
        val end = match.range.last + 1
        if (end < text.length) stops += end
    }
    if (stops.size == 1) return text
    stops += text.length
    val left = FloatArray(stops.size) { x(stops[it]) }
    val right = FloatArray(stops.size) {
        val end = stops[it]
        if (end > 0 && text[end - 1] == ' ') x(end - 1) else left[it]
    }

    // Minimize squared unused width, including the last line. An oversized phrase can
    // occupy a row by itself and use the platform's balanced line breaking within it.
    val cost = FloatArray(stops.size)
    val next = IntArray(stops.size) { it + 1 }
    for (start in stops.lastIndex - 1 downTo 0) {
        cost[start] = Float.POSITIVE_INFINITY
        for (end in start + 1..stops.lastIndex) {
            val spare = width - (right[end] - left[start])
            if (spare < 0 && end > start + 1) break
            val candidate = spare * spare + cost[end]
            if (candidate < cost[start]) {
                cost[start] = candidate
                next[start] = end
            }
        }
    }
    return buildString {
        var i = 0
        while (i < stops.lastIndex) {
            if (i > 0) append('\n')
            val end = stops[next[i]]
            append(text, stops[i], if (text[end - 1] == ' ') end - 1 else end)
            i = next[i]
        }
    }
}
