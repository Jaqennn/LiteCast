package io.github.litecast.lyrics

import android.util.Base64
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.net.URI
import java.net.URLDecoder
import java.util.concurrent.CancellationException

/** Local protocol fixtures exercise Android's actual JSON/Base64 implementations without a server. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], application = android.app.Application::class)
class LyricsSourcesTest {
    private val track = TrackQuery("夜 & 风 (Live)", "甲 ft. 乙", "专辑", 185_000)
    private val lrc = "[00:03.000]第一句\n[00:12.50]第二句"
    private val urls = mutableListOf<String>()

    private fun lookup(track: TrackQuery = this.track, respond: (String) -> String?): LyricsDocument =
        LyricsSources { url -> urls += url; respond(URI(url).path) }.find(track)

    @Test fun exactInstrumentalTerminatesEvenIfSearchWouldReturnVocals() {
        assertTrue(lookup { """{"instrumental":true}""" }.lines.isEmpty())
        assertEquals(1, urls.size)
        val query = URLDecoder.decode(URI(urls.single()).rawQuery, "UTF-8")
        assertTrue(query.contains("track_name=夜 & 风&artist_name=甲&album_name=专辑&duration=185"))
    }

    @Test fun exactHitWithoutValidDurationNeverSearches() {
        for (ms in listOf(0L, 700L, 3_601_000L)) {
            urls.clear()
            val result = lookup(track.copy(durationMs = ms)) { JSONObject().put("syncedLyrics", lrc).toString() }
            assertEquals(2, result.lines.size)
            assertFalse(urls.single().contains("&duration="))
        }
    }

    @Test fun searchIgnoresWrongDurationAndUntimedRecords() {
        fun hit(duration: Double, lyrics: String) = JSONObject().put("trackName", "夜 & 风")
            .put("artistName", "甲").put("duration", duration).put("syncedLyrics", lyrics)
        val result = lookup { path ->
            when (path) {
                "/api/get" -> null
                "/api/search" -> JSONArray().put(hit(185.0, "plain")).put(hit(188.001, lrc + "!"))
                    .put(hit(188.0, lrc)).toString()
                else -> error("Unexpected provider")
            }
        }
        assertEquals(lrc, result.lrc)
        assertEquals(2, urls.size)
    }

    @Test fun matchingInstrumentalSearchHitAlsoProtectsAgainstAnUnrelatedVocalCover() {
        val result = lookup { path ->
            if (path == "/api/get") null else JSONArray().put(JSONObject().put("trackName", "夜 & 风")
                .put("artistName", "甲").put("duration", 185).put("instrumental", true)).toString()
        }
        assertTrue(result.lines.isEmpty())
        assertEquals(2, urls.size)
    }

    @Test fun cancellationDoesNotAdvanceToTheNextSource() {
        assertThrows(CancellationException::class.java) { lookup { throw CancellationException() } }
        assertEquals(1, urls.size)
    }

    @Test fun kugouSelectsWithinThreeSecondsDownloadsUtf8BomAndRejectsBrokenBase64() {
        fun hit(id: Int, duration: Int) = JSONObject().put("id", id).put("accesskey", "a+b")
            .put("song", "夜 & 风").put("singer", "甲").put("duration", duration)
        var content = Base64.encodeToString(("\uFEFF" + lrc).toByteArray(), Base64.NO_WRAP)
        val respond: (String) -> String? = { path ->
            when (path) {
                "/api/get" -> """{"syncedLyrics":"[00:01]only one line"}"""
                "/api/search" -> "[]"
                "/search" -> JSONObject().put("candidates", JSONArray().put(hit(1, 181_999)).put(hit(2, 182_000))).toString()
                "/download" -> JSONObject().put("content", content).toString()
                else -> null
            }
        }
        assertEquals(lrc, lookup(respond = respond).lrc)
        assertTrue(urls[2].contains("duration=185000"))
        assertTrue(urls.last().contains("id=2&accesskey=a%2Bb&fmt=lrc&charset=utf8"))
        content = "="
        assertTrue(lookup(respond = respond).lines.isEmpty())
    }
}
