package io.github.litecast.lyrics

import android.util.Base64
import org.json.JSONArray
import org.json.JSONObject
import java.net.URLEncoder
import java.util.concurrent.CancellationException
import kotlin.math.roundToLong

internal class LyricsDocument private constructor(val lrc: String, val lines: List<LyricLine>) {
    // Only simplify a selected document, on the lookup worker. Keep the original LRC for
    // disk cache and other locales, and reuse a single conversion across repeated timestamps.
    private val simplified by lazy {
        val converted = HashMap<String, String>()
        lines.map { line ->
            val text = converted.getOrPut(line.text) { LyricSimplifier.convert(line.text) }
            if (text == line.text) line else line.copy(text = text)
        }
    }

    fun linesFor(simplify: Boolean): List<LyricLine> = if (simplify) simplified else lines

    companion object {
        val Empty = LyricsDocument("", emptyList())

        fun parse(raw: String): LyricsDocument? {
            if (raw.isBlank()) return null
            val lines = LrcParser.parse(raw)
            return if (lines.isEmpty()) null else LyricsDocument(raw, lines)
        }
    }
}

private fun encode(value: String) = URLEncoder.encode(value, "UTF-8")
private fun JSONArray.objects() = (0 until length()).asSequence().mapNotNull { optJSONObject(it) }

/** A broken endpoint is a miss for that step. Cancellation must bypass all remaining providers. */
private inline fun <T> attempt(read: () -> T): T? = try {
    read()
} catch (cancelled: CancellationException) {
    throw cancelled
} catch (_: Exception) {
    null
}

internal class LyricsSources(private val get: (String) -> String?) {
    fun find(track: TrackQuery): LyricsDocument {
        val query = "track_name=${encode(track.cleanTitle)}&artist_name=${encode(track.cleanArtist)}"
        val precise = buildString {
            append("https://lrclib.net/api/get?$query&album_name=${encode(track.album)}")
            if (track.durationMs in 1000..3_600_000) append("&duration=${(track.durationMs / 1000.0).roundToLong()}")
        }
        val exact = attempt { get(precise)?.let(::JSONObject) }
        if (exact?.optBoolean("instrumental") == true) return LyricsDocument.Empty
        LyricsDocument.parse(exact?.optString("syncedLyrics").orEmpty())?.let { return it }

        val searched = attempt {
            val hits = get("https://lrclib.net/api/search?$query")?.let(::JSONArray)
            val candidates = hits?.objects().orEmpty().mapNotNull { item ->
                val lyrics = if (item.optBoolean("instrumental")) LyricsDocument.Empty
                    else LyricsDocument.parse(item.optString("syncedLyrics")) ?: return@mapNotNull null
                val seconds = item.optDouble("duration")
                val ms = if (seconds.isFinite() && seconds > 0) (seconds * 1000).roundToLong() else null
                Candidate(item.optString("trackName"), item.optString("artistName"), item.optString("albumName"), ms, lyrics)
            }.toList()
            track.bestMatch(candidates.asSequence().filter { it.value !== LyricsDocument.Empty })?.value
                ?: track.bestMatch(candidates.asSequence().filter { it.value === LyricsDocument.Empty })?.value
        }
        if (searched != null) return searched

        return attempt { kugou(track) } ?: LyricsDocument.Empty
    }

    private fun kugou(track: TrackQuery): LyricsDocument? {
        val keyword = listOf(track.cleanArtist, track.cleanTitle).filter { it.isNotBlank() }.joinToString(" - ")
        val duration = if (track.durationMs > 0) "&duration=${track.durationMs}" else ""
        val response = get("https://lyrics.kugou.com/search?ver=1&man=yes&client=pc&keyword=${encode(keyword)}$duration")
        val items = response?.let(::JSONObject)?.optJSONArray("candidates") ?: return null
        val best = track.bestMatch(items.objects().mapNotNull { item ->
            val id = item.optString("id")
            val key = item.optString("accesskey")
            if (id.isBlank() || key.isBlank()) return@mapNotNull null
            Candidate(item.optString("song"), item.optString("singer"), item.optString("album"),
                item.optLong("duration", -1L).takeIf { it > 0 }, id to key)
        }) ?: return null
        val (id, key) = best.value
        val json = get("https://lyrics.kugou.com/download?ver=1&client=pc&id=${encode(id)}&accesskey=${encode(key)}&fmt=lrc&charset=utf8")
        val content = json?.let(::JSONObject)?.optString("content") ?: return null
        return LyricsDocument.parse(Base64.decode(content, Base64.DEFAULT).toString(Charsets.UTF_8).removePrefix("\uFEFF"))
    }
}
