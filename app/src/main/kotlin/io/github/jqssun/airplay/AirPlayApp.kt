package io.github.jqssun.airplay

import android.app.Application
import android.content.Context
import android.content.SharedPreferences
import dagger.hilt.android.HiltAndroidApp
import io.github.litecast.KeepAliveJobService
import io.github.litecast.LiteCast

@HiltAndroidApp
class AirPlayApp : Application() {
    // SharedPreferences only holds a weak reference to its listeners
    private val keepAliveListener = SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
        if (key == Prefs.KEEP_ALIVE_MINUTES.key) KeepAliveJobService.reschedule(this)
    }

    override fun attachBaseContext(base: Context) {
        super.attachBaseContext(base)
        io.github.litecast.diagnostics.Diagnostics.install(this)
    }

    override fun onCreate() {
        super.onCreate()
        // LiteCast: TV-friendly defaults (device name, start on boot) on first run
        LiteCast.applyDefaults(this)
        // LiteCast: optional periodic check that brings the receiver back; follows its setting
        KeepAliveJobService.ensureScheduled(this)
        getSharedPreferences(Prefs.NAME, Context.MODE_PRIVATE).registerOnSharedPreferenceChangeListener(keepAliveListener)
        // LiteCast: a proxy on the TV's Wi-Fi must not swallow LAN and localhost playback
        io.github.litecast.net.LanProxyBypass.install()
    }
}
