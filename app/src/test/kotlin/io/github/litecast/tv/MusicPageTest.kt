package io.github.litecast.tv

import android.app.Application
import android.graphics.Bitmap
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.text.TextLayoutResult
import io.github.jqssun.airplay.audio.TrackInfo
import io.github.litecast.lyrics.LyricLine
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/** Real text shaping, because legacy Robolectric measures every glyph as one pixel. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35], application = Application::class, qualifiers = "zh-rCN-w960dp-h540dp-land-television-xhdpi")
class MusicPageTest {
    @get:Rule val compose = createComposeRule()

    private val english = "I've been walking down this empty road for so long that I can't remember where I started from"
    private val chinese = "如果有一天我们在陌生的城市街头再次相遇你会不会还记得当年那个夏天的晚风和我说过的话"

    private fun show(title: String, lines: List<LyricLine> = emptyList(), line: String? = null) = compose.setContent {
        LiteCastTheme {
            MusicContent(TrackInfo(title = title, artist = "歌手"), 0, 200_000, true, "AirPlay", lines = lines, carLine = line)
        }
    }

    private fun layout(text: String): TextLayoutResult {
        val results = mutableListOf<TextLayoutResult>()
        compose.onNodeWithText(text).performSemanticsAction(SemanticsActions.GetTextLayoutResult) { it(results) }
        return results.single()
    }

    private fun assertComplete(text: String) {
        val result = layout(text)
        assertFalse(result.hasVisualOverflow)
        assertFalse((0 until result.lineCount).any(result::isLineEllipsized))
    }

    @Test fun longEnglishLyricSentAsTitleIsNotCut() { show("Song", line = english); assertComplete(english) }

    @Test fun longChineseLyricSentAsTitleIsNotCut() { show("Song", line = chinese); assertComplete(chinese) }

    @Test fun shortTitleKeepsTheLargeSize() {
        show("夏夜晚风")
        assertEquals(960 * .048f, layout("夏夜晚风").layoutInput.style.fontSize.value, .01f)
    }

    @Test fun longOrdinaryTitleStaysAtTwoLargeLines() {
        show(english)
        assertEquals(2, layout(english).lineCount)
        assertEquals(960 * .048f, layout(english).layoutInput.style.fontSize.value, .01f)
    }

    @Test fun carLyricLengthNeverMovesTheCredits() {
        var line by mutableStateOf("短句")
        compose.setContent {
            LiteCastTheme { MusicContent(TrackInfo(title = "夏夜晚风", artist = "歌手"), 0, 200_000, true, "AirPlay", carLine = line) }
        }
        fun bounds(text: String) = compose.onNodeWithText(text).fetchSemanticsNode().boundsInRoot
        fun place() = bounds("夏夜晚风")
        val place = place()
        val middle = bounds("短句").center.y
        val size = layout("短句").layoutInput.style.fontSize
        compose.runOnIdle { line = english }
        assertEquals(place, place())
        assertEquals(size, layout(english).layoutInput.style.fontSize)
        assertEquals(middle, bounds(english).center.y, 1f)
        assertTrue(compose.onNodeWithText(english).fetchSemanticsNode().boundsInRoot.top >= place.bottom)
    }

    @Test fun lyricClockIgnoresSmallDifferencesButFollowsASeek() {
        val heard = HeardAt(10_000, 500)
        assertTrue(heard === heard.follow(10_150, 700))
        assertTrue(heard === heard.follow(10_260, 700))
        assertEquals(HeardAt(60_000, 700), heard.follow(60_000, 700))
    }

    @Test fun cuesChangeWhenDueAndFollowASeek() {
        val lines = listOf(LyricLine(1_000, "a"), LyricLine(5_370, "b"), LyricLine(9_000, "c"))
        compose.mainClock.autoAdvance = false
        var offset = 1_000L
        var anchor by mutableStateOf(0)
        var active = -2
        compose.setContent {
            active = rememberActiveLyric(lines, true, LyricClock(anchor) { compose.mainClock.currentTime + offset })
        }
        fun at(position: Long) { compose.mainClock.advanceTimeBy(position - offset - compose.mainClock.currentTime) }
        at(5_300)
        assertEquals(0, active)
        at(5_450)
        assertEquals(1, active)
        compose.runOnUiThread { offset -= 4_000; anchor++ }
        compose.waitForIdle()
        compose.mainClock.advanceTimeBy(64)
        assertEquals(0, active)
    }

    @Test fun changingTheCoverNeverDropsTheBackgroundTint() {
        fun cover(color: Int) = Bitmap.createBitmap(16, 16, Bitmap.Config.ARGB_8888).apply { eraseColor(color) }
        var art by mutableStateOf(cover(0xFF2040A0.toInt()))
        val seen = mutableListOf<Color>()
        compose.setContent { val tint = rememberCoverTint(art).value; SideEffect { seen += tint } }
        compose.waitUntil(5000) { seen.last() == Color(0xFF2040A0) }
        seen.clear()
        compose.runOnIdle { art = cover(0xFFA04020.toInt()) }
        compose.waitForIdle()
        compose.waitUntil(5000) { seen.lastOrNull() == Color(0xFFA04020) }
        assertFalse(Color.Transparent in seen)
    }

    @Test fun longHighlightedCueStaysClearOfTheFadedEdges() {
        show("Song", listOf(LyricLine(0, english), LyricLine(10_000, "Next")))
        assertComplete(english)
        val viewport = minOf(960 * .273f, 540 * .60f) * 2 // xhdpi: two pixels per dp
        assertTrue(layout(english).size.height <= viewport * .58f + 1)
    }
}
