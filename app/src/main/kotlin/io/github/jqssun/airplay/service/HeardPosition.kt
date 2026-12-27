package io.github.jqssun.airplay.service

/** Places an RTP time in the track. Null when it does not belong there, for example right after a seek. */
internal fun heardMs(rtp: Long, start: Long, durationMs: Long): Long? {
    if (rtp < 0 || start < 0 || durationMs <= 0) return null
    val ms = (rtp.toInt() - start.toInt()) * 1000L / 44_100 // 32-bit sample times wrap around
    return if (ms in -5_000L..durationMs + 5_000L) ms.coerceIn(0, durationMs) else null
}
