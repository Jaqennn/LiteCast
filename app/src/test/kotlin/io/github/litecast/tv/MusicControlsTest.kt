package io.github.litecast.tv

import android.app.Application
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performKeyInput
import androidx.compose.ui.test.pressKey
import io.github.jqssun.airplay.audio.TrackInfo
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@OptIn(ExperimentalTestApi::class, ExperimentalComposeUiApi::class)
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35], application = Application::class, qualifiers = "zh-rCN-w960dp-h540dp-land-television-xhdpi")
class MusicControlsTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    private val done = mutableListOf<String>()
    private var online by mutableStateOf(false)
    private var delayed by mutableStateOf(false)

    @Before fun show() {
        compose.setContent {
            LiteCastTheme {
                BackHandler { done += "leave" }
                MusicKeys { open, close ->
                    MusicContent(TrackInfo(title = "歌", artist = "歌手"), 0, 200_000, true, "AirPlay", onBack = { done += "leave" })
                    if (open) MusicControls(true, online, delayed, { done += "previous" }, { done += "pause" },
                        { done += "next" }, { done += "lyrics" }, { done += "delay" }, close)
                }
            }
        }
        compose.waitForIdle()
    }

    private fun press(keys: List<Key>) = keys.forEach { key ->
        if (key == Key.Back) compose.runOnUiThread { compose.activity.onBackPressedDispatcher.onBackPressed() }
        else compose.onRoot().performKeyInput { pressKey(key) }
        compose.waitForIdle()
    }

    private fun closed() = compose.onNodeWithContentDescription("暂停").assertDoesNotExist()

    @Test fun okOpensOnPauseAndDoesNothingElse() {
        closed()
        press(listOf(Key.DirectionCenter))
        compose.onNodeWithContentDescription("暂停").assertIsFocused()
        assertEquals(emptyList<String>(), done)
        press(listOf(Key.DirectionCenter))
        assertEquals(listOf("pause"), done)
    }

    @Test fun arrowsReachEveryControlAndStayInside() {
        press(listOf(Key.DirectionCenter, Key.DirectionLeft, Key.DirectionLeft, Key.DirectionUp, Key.DirectionCenter))
        press(listOf(Key.DirectionRight, Key.DirectionRight, Key.DirectionRight, Key.DirectionCenter))
        press(listOf(Key.DirectionDown, Key.DirectionDown, Key.DirectionCenter, Key.DirectionLeft, Key.DirectionCenter))
        assertEquals(listOf("previous", "next", "delay", "lyrics"), done)
    }

    @Test fun backClosesTheControlsBeforeLeaving() {
        press(listOf(Key.DirectionCenter, Key.Back))
        closed()
        assertEquals(emptyList<String>(), done)
        press(listOf(Key.DirectionCenter))
        compose.onNodeWithContentDescription("暂停").assertIsFocused()
        press(listOf(Key.Back, Key.Back))
        assertEquals(listOf("leave"), done)
    }

    @Test fun hidesFiveSecondsAfterTheLastKey() {
        press(listOf(Key.DirectionCenter))
        compose.mainClock.autoAdvance = false
        compose.mainClock.advanceTimeBy(4_000)
        press(listOf(Key.DirectionLeft))
        compose.mainClock.advanceTimeBy(4_000)
        compose.onNodeWithContentDescription("暂停").assertExists()
        compose.mainClock.advanceTimeBy(1_500)
        closed()
    }

    @Test fun downOpensOnPauseToo() {
        press(listOf(Key.DirectionDown))
        compose.onNodeWithContentDescription("暂停").assertIsFocused()
        assertEquals(emptyList<String>(), done)
    }
}
