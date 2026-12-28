package io.github.litecast.lyrics

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

/** Owned by one visible music session. Selection, cancellation and publication run on its UI scope. */
internal class LyricsController(
    private val scope: CoroutineScope,
    private val enabled: () -> Boolean,
    private val lookup: suspend (TrackQuery) -> List<LyricLine>,
) {
    data class Result(val track: TrackQuery, val lines: List<LyricLine>)
    private val mutableResult = MutableStateFlow<Result?>(null)
    val result = mutableResult.asStateFlow()
    private var current: TrackQuery? = null
    private var job: Job? = null

    fun select(track: TrackQuery?) {
        val next = track?.takeIf { enabled() }
        if (current == next) return
        current = next
        job?.cancel()
        mutableResult.value = null
        if (next == null) return
        job = scope.launch {
            val lines = runCatching { lookup(next) }.getOrDefault(emptyList())
            if (isActive && current == next && enabled()) mutableResult.value = Result(next, lines)
        }
    }
}

/** Receiver-side display calibration in milliseconds; independent of the audio timeline. */
internal const val LYRICS_SYNC_OFFSET_MS = 0L

/** How long the current cue stays active, or null after the last one. */
internal fun untilNextLyric(lines: List<LyricLine>, positionMs: Long): Long? =
    lines.getOrNull(activeLyric(lines, positionMs) + 1)?.let { it.timeMs - LYRICS_SYNC_OFFSET_MS - positionMs }

/** Last cue at or before the read-only playback clock. Also works after a backward seek. */
internal fun activeLyric(lines: List<LyricLine>, positionMs: Long): Int {
    val time = positionMs + LYRICS_SYNC_OFFSET_MS
    var low = 0
    var high = lines.size
    while (low < high) {
        val middle = (low + high) ushr 1
        if (lines[middle].timeMs <= time) low = middle + 1 else high = middle
    }
    return low - 1
}
