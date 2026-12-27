package io.github.litecast.tv

import android.app.Application
import android.content.Context
import androidx.test.core.app.ApplicationProvider
import io.github.jqssun.airplay.service.readAudioConfig
import io.github.litecast.lyrics.ONLINE_LYRICS_PREF
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], application = Application::class)
class LyricsSwitchesTest {
    @Test fun turningOnEitherSwitchTurnsOffTheOtherAndBothCanBeOff() {
        val prefs = ApplicationProvider.getApplicationContext<Context>().getSharedPreferences("switch-test", 0)
        fun state() = prefs.getBoolean(ONLINE_LYRICS_PREF, true) to readAudioConfig(prefs).syncMusic
        assertEquals(true to false, state())
        prefs.setDelaySound(true)
        assertEquals(false to true, state())
        prefs.setOnlineLyrics(true)
        assertEquals(true to false, state())
        prefs.setOnlineLyrics(false)
        assertEquals(false to false, state())
        prefs.setDelaySound(true)
        prefs.setDelaySound(false)
        assertEquals(false to false, state())
    }
}
