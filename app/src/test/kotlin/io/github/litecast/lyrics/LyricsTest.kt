package io.github.litecast.lyrics

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.currentCoroutineContext
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import kotlin.coroutines.Continuation
import kotlin.coroutines.resume
import kotlin.coroutines.suspendCoroutine

class LyricsTest {
    @get:Rule val temp = TemporaryFolder()
    private val query = TrackQuery("Song (Live)", "Singer ft. Guest", "Album", 120_000L)

    @Test fun cleansCreditsWithoutDestroyingRealTitles() {
        for (suffix in listOf("(Live)", "[Live]", "(Remastered 2018)", "[Remastered]", "(feat. A)",
            "ft. A", "- Single", "（现场版）", "(Live) [Remastered] - Single")) {
            assertEquals(suffix, "Song", cleanCredit(" Song  $suffix "))
        }
        assertEquals("Live and Let Die", cleanCredit("Live and Let Die"))
        assertEquals("歌名 (夏日)", cleanCredit("歌名 （夏日）"))
        assertEquals("The Band", cleanCredit("The   Band [Live]"))
        assertEquals("Singer", query.cleanArtist)
        assertEquals("Song (Live)", query.title)
        assertNotEquals(query.cacheKey, query.copy(title = "Song").cacheKey)
        assertNull(TrackQuery.from("https://lan/stream?ticket=1", "", "", 0))
        assertEquals("", TrackQuery.from("Song", "content://library/1", "", 0)!!.artist)
    }

    @Test fun parsesAllTimestampFormsGlobalOffsetAndMultipleTags() {
        val lines = LrcParser.parse("\uFEFF[ti:Song]\r\n[00:12.00][01:24.50]副歌\r\n" +
            "[00:01]开始\n[00:10.123] 第二行 \n[00:04.99]  \n[00:08][ar:noise]\n[offset:+250]")
        assertEquals(listOf(750L, 9873L, 11750L, 84250L), lines.map { it.timeMs })
        assertEquals(listOf("开始", "第二行", "副歌", "副歌"), lines.map { it.text })
        assertEquals(listOf(1250L, 2250L), LrcParser.parse("[offset:-250]\n[00:01]a\n[00:02]b").map { it.timeMs })
        assertEquals(0L, LrcParser.parse("[00:01]a\n[00:05]b\n[offset:2000]").first().timeMs)
    }

    @Test fun rejectsUntimedBlankOrSingleCueAndIgnoresInvalidTags() {
        for (input in listOf("", "one\ntwo", "[ar:a]\n[al:b]\n[by:c]", "[00:05]one\n[00:60]invalid", "[00:00]\n[00:01]")) {
            assertTrue(LrcParser.parse(input).isEmpty())
        }
        assertEquals(2, LrcParser.parse("[00:12.00][01:24.50]副歌").size)
    }

    @Test fun choosesKnownDurationWithinInclusiveToleranceInMilliseconds() {
        fun candidate(ms: Long?) = Candidate("Song", "Singer", "", ms, "hit")
        for (ms in listOf(117_000L, 123_000L)) assertNotNull(query.bestMatch(sequenceOf(candidate(ms))))
        for (ms in listOf(116_999L, 123_001L, null)) assertNull(query.bestMatch(sequenceOf(candidate(ms))))
        assertNotNull(query.copy(durationMs = 0).bestMatch(sequenceOf(candidate(null))))
        assertEquals(119_999L, query.bestMatch(sequenceOf(candidate(121_500), candidate(119_999)))!!.durationMs)
    }

    @Test fun exactOriginalVersionThenAlbumBreakTiesAndOtherArtistsCannotWin() {
        val studio = Candidate("Song", "Singer", "Album", 120_000L, "studio")
        val live = studio.copy(title = "Song (Live)", album = "Other", value = "live")
        val wrong = live.copy(artist = "Another Singer", value = "wrong")
        assertEquals("live", query.bestMatch(sequenceOf(wrong, studio, live))?.value)
        assertEquals("album", query.bestMatch(sequenceOf(live, live.copy(album = "Album", value = "album")))?.value)
        assertNull(query.bestMatch(sequenceOf(wrong, live.copy(title = "Another Song"))))
    }

    @Test fun syncHandlesSilenceBeforeFirstCuePausesAndBackwardSeeks() {
        val lines = LrcParser.parse("[00:05]one\n[00:15]two")
        assertEquals(-1, activeLyric(lines, 4999))
        assertEquals(1, activeLyric(lines, 15_000))
        assertEquals(1, activeLyric(lines, 15_000))
        assertEquals(0, activeLyric(lines, 5000))
    }

    @Test fun nextCueIsDueToTheMillisecond() {
        val lines = LrcParser.parse("[00:10.25]one\n[00:14.37]two")
        assertEquals(250L, untilNextLyric(lines, 10_000))
        assertEquals(4120L, untilNextLyric(lines, 10_250))
        assertEquals(1L, untilNextLyric(lines, 14_369))
        assertNull(untilNextLyric(lines, 14_370))
        assertNull(untilNextLyric(emptyList(), 0))
    }

    @Test fun carLyricsRevealTheSongSoEveryLineSharesOneLookup() {
        val sent = carLyric("I used to rule the world", "Viva la Vida — Coldplay")!!
        val whilePaused = TrackQuery.from("Viva la Vida", "Coldplay", "Viva la Vida", 242_000)
        assertEquals(whilePaused, TrackQuery.from(sent.title, sent.artist, "Viva la Vida", 242_000))
        assertEquals(CarLyric("Chamaig Hanaas Olhuu", "Maj7_Music 巴音孟克"), carLyric("line", "Chamaig Hanaas Olhuu — Maj7_Music 巴音孟克"))
        for (artist in listOf("Coldplay", "", "Jay-Z", "A - B", " — B", "A — ")) assertNull(artist, carLyric("Song", artist))
        assertNull(carLyric("", "Song — Singer"))
    }

    @Test fun cachesHitsAndMissesAcrossInstancesAndExpiresBothLayersAt24Hours() {
        var now = 1_800_000_000_000L
        val dir = temp.newFolder()
        val cache = LyricsCache(dir) { now }
        val lyrics = LyricsDocument.parse("[00:00]a\n[00:05]b")!!
        cache.write(query.cacheKey, lyrics)
        cache.write("miss", LyricsDocument.Empty)
        val reopened = LyricsCache(dir) { now }
        assertEquals(lyrics.lines, reopened.read(query.cacheKey)?.lines)
        now += 86_399_999L
        assertSame(LyricsDocument.Empty, reopened.read("miss"))
        now++
        assertNull(reopened.read("miss"))
        assertNull(cache.read("miss"))
        assertEquals(lyrics.lines, cache.read(query.cacheKey)?.lines)
    }

    @Test fun switchStopAndRepeatedTrackCannotPublishCancelledWork() {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        var enabled = true
        val requests = mutableListOf<Pair<Job, Continuation<List<LyricLine>>>>()
        val controller = LyricsController(scope, { enabled }) {
            val job = currentCoroutineContext()[Job]!!
            suspendCoroutine { requests += job to it } // Simulate a provider completing after cancellation.
        }
        val lines = LrcParser.parse("[00:01]a\n[00:02]b")
        try {
            controller.select(query)
            controller.select(query.copy(title = "B"))
            controller.select(query)
            assertTrue(requests[0].first.isCancelled)
            assertTrue(requests[1].first.isCancelled)
            requests[0].second.resume(lines)
            requests[1].second.resume(lines)
            assertNull(controller.result.value)
            requests[2].second.resume(lines)
            assertEquals(lines, controller.result.value?.lines)
            enabled = false
            controller.select(query)
            controller.select(query.copy(title = "C"))
            assertNull(controller.result.value)
            assertEquals(3, requests.size)
            enabled = true
            controller.select(query)
            controller.select(null)
            requests[3].second.resume(lines)
            assertTrue(requests[3].first.isCancelled)
            assertNull(controller.result.value)
        } finally {
            scope.cancel()
        }
    }
}
