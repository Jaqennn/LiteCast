package io.github.litecast.lyrics

import java.text.Normalizer
import java.util.Locale
import kotlin.math.abs

private val version = Regex(
    """(?i)\s*(?:[\[(]\s*(?:(?:live|(?:\d{4}\s+)?remaster(?:ed)?|feat\.?|ft\.?|featuring)\b[^)\]]*|现场(?:版)?|現場(?:版)?)\s*[)\]]|\s+[-–—]\s*(?:single|live|(?:\d{4}\s+)?remaster(?:ed)?(?:\s+\d{4})?)|\s+(?:feat\.?|ft\.?|featuring)\s+.+)\s*$"""
)
private val spaces = Regex("""\s+""")
private val punctuation = Regex("""[^\p{L}\p{M}\p{N}]+""")

internal fun cleanCredit(raw: String): String {
    var value = Normalizer.normalize(raw, Normalizer.Form.NFKC).trim()
    while (true) {
        val stripped = value.replace(version, "").trim()
        if (stripped == value || stripped.isEmpty()) return value.replace(spaces, " ")
        value = stripped
    }
}

private fun folded(value: String) = Normalizer.normalize(value, Normalizer.Form.NFKC)
    .lowercase(Locale.ROOT).replace(punctuation, "")

internal data class TrackQuery(
    val title: String,
    val artist: String,
    val album: String,
    val durationMs: Long,
) {
    val cleanTitle = cleanCredit(title)
    val cleanArtist = cleanCredit(artist)
    val cacheKey = listOf(title, artist, album, durationMs.toString()).joinToString("") { "${it.length}:$it" }

    companion object {
        // Some senders use the stream URL as the display title. Never send a media location.
        private fun credit(value: String) = value.trim().takeIf {
            it.length <= 512 && !it.contains("://") && !it.startsWith("/") && !it.startsWith("content:", true)
        }.orEmpty()

        fun from(title: String, artist: String, album: String, durationMs: Long): TrackQuery? {
            val name = credit(title).takeIf { it.isNotBlank() } ?: return null
            return TrackQuery(name, credit(artist), credit(album), durationMs.coerceAtLeast(0))
        }
    }
}

/** The song behind a title field that carries the current lyric line. */
internal data class CarLyric(val title: String, val artist: String)

/**
 * With car Bluetooth lyrics on, QQ Music sends the current line as the title and moves the real
 * credits into the artist field as "title — artist". Null for ordinary credits.
 */
internal fun carLyric(title: String, artist: String): CarLyric? {
    val at = artist.lastIndexOf(" — ")
    if (title.isBlank() || at <= 0) return null
    val song = artist.substring(0, at).trim()
    val singer = artist.substring(at + 3).trim()
    return if (song.isEmpty() || singer.isEmpty()) null else CarLyric(song, singer)
}

internal data class Candidate<T>(
    val title: String, val artist: String, val album: String, val durationMs: Long?, val value: T,
)

/** Both providers use milliseconds here. Missing duration cannot pass a known-duration filter. */
internal fun <T> TrackQuery.bestMatch(candidates: Sequence<Candidate<T>>): Candidate<T>? {
    val titleKey = folded(cleanTitle)
    val artistKey = folded(cleanArtist)
    val originalTitle = folded(title)
    val originalArtist = folded(artist)
    val albumKey = folded(album)
    return candidates.filter {
        val duration = it.durationMs
        (durationMs == 0L || (duration != null && duration > 0 && abs(duration - durationMs) <= 3_000L)) &&
            titleKey.isNotEmpty() && folded(cleanCredit(it.title)) == titleKey &&
            (artistKey.isEmpty() || folded(cleanCredit(it.artist)) == artistKey)
    }.maxWithOrNull(compareBy<Candidate<T>>(
        { folded(it.title) == originalTitle },
        { folded(it.artist) == originalArtist },
        { albumKey.isNotEmpty() && folded(it.album) == albumKey },
        { if (durationMs > 0) -abs(it.durationMs!! - durationMs) else 0L },
    ))
}
