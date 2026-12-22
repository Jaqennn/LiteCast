package io.github.jqssun.airplay.service

// A poll may bridge a gap in an open player. It cannot open one or keep extending the gap.
internal enum class Preparation(val timeoutMs: Long) {
    NONE(0), POLL(3_000), SCREEN(12_000), HLS(15_000), QUEUE(8_000), MIRROR_FRAME(15_000)
}

internal enum class CastMode(val canReturn: Boolean = false) {
    IDLE, PIN, POLL, PREPARING(true), VIDEO(true), MIRROR(true), MUSIC(true), ERROR
}

internal fun isMusicSession(audio: Boolean, connections: Int, trackTitle: String, duration: Long, hasAudioData: Boolean) =
    audio && connections > 0 && (hasAudioData || trackTitle.isNotBlank() || duration > 0)

internal fun castMode(
    video: Boolean, mirror: Boolean, music: Boolean, preparing: Preparation, failure: String?,
) = when {
    video -> CastMode.VIDEO
    mirror -> CastMode.MIRROR
    preparing == Preparation.SCREEN || preparing == Preparation.HLS || preparing == Preparation.QUEUE -> CastMode.PREPARING
    music -> CastMode.MUSIC
    failure != null -> CastMode.ERROR
    preparing == Preparation.POLL -> CastMode.POLL
    else -> CastMode.IDLE
}
