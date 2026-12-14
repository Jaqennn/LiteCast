package io.github.litecast.tv

import android.app.Application
import android.content.Context
import android.provider.Settings
import android.text.format.DateFormat
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.assertIsOff
import androidx.compose.ui.test.assertIsOn
import androidx.compose.ui.test.isToggleable
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.test.core.app.ApplicationProvider
import io.github.jqssun.airplay.Prefs
import io.github.jqssun.airplay.audio.TrackInfo
import io.github.litecast.lyrics.LyricLine
import io.github.litecast.lyrics.ONLINE_LYRICS_PREF
import org.junit.Assert.assertFalse
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], application = Application::class, qualifiers = "zh-rCN-w960dp-h540dp-land-television-xhdpi")
class MusicSettingsTest {
    @get:Rule val compose = createComposeRule()

    @Test fun lyricChangesKeepBothRowsOnOneAxisAndClockUses24Hours() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        Settings.System.putString(context.contentResolver, Settings.System.TIME_12_24, "12")
        var position by mutableStateOf(3_600_000L)
        val lines = listOf(LyricLine(position, "街灯下的影子"), LyricLine(position + 10_000, "把今天没说完的话留给明天的海风"))
        fun wallClock() = DateFormat.format("HH:mm", System.currentTimeMillis()).toString()
        val before = wallClock()
        compose.setContent {
            LiteCastTheme {
                MusicContent(TrackInfo(title = "晚风"), position, 7_200_000, true, "DLNA 音频", true, lines)
            }
        }
        fun left(i: Int) = compose.onNodeWithText(lines[i].text).fetchSemanticsNode().boundsInRoot.left
        val axis = left(0)
        assertEquals(axis, left(1), .01f)
        compose.runOnIdle { position += 10_000 }
        assertEquals(axis, left(0), .01f)
        assertEquals(axis, left(1), .01f)
        compose.onNode(hasText(before) or hasText(wallClock())).assertExists()
    }

    @Test fun onlineLyricsDefaultsOnAndPersistsWhenSettingsReopens() {
        val prefs = ApplicationProvider.getApplicationContext<Context>().getSharedPreferences(Prefs.NAME, Context.MODE_PRIVATE)
        var visible by mutableStateOf(true)
        compose.setContent { LiteCastTheme { if (visible) SettingsScreen(null, {}, {}) } }
        compose.onNode(isToggleable()).assertIsOn().performClick()
        compose.onNode(isToggleable()).assertIsOff()
        compose.runOnIdle {
            assertFalse(prefs.getBoolean(ONLINE_LYRICS_PREF, true))
            visible = false
        }
        compose.runOnIdle { visible = true }
        compose.onNode(isToggleable()).assertIsOff()
    }
}
