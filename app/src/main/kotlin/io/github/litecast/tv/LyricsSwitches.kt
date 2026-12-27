package io.github.litecast.tv

import android.content.SharedPreferences
import androidx.core.content.edit
import io.github.jqssun.airplay.Prefs
import io.github.litecast.lyrics.ONLINE_LYRICS_PREF

/** The delay is for the phone's lyrics, so turning on either switch turns the other one off. Both can be off. */
internal fun SharedPreferences.setOnlineLyrics(on: Boolean) = edit {
    putBoolean(ONLINE_LYRICS_PREF, on)
    if (on) putBoolean(Prefs.SYNC_MUSIC.key, false)
}

internal fun SharedPreferences.setDelaySound(on: Boolean) = edit {
    putBoolean(Prefs.SYNC_MUSIC.key, on)
    if (on) putBoolean(ONLINE_LYRICS_PREF, false)
}
