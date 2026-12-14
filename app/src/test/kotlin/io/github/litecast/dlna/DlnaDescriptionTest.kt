package io.github.litecast.dlna

import android.app.Application
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], application = Application::class)
class DlnaDescriptionTest {
    @Test fun metadataCanAdvanceWithoutReloadingTheSameUri() {
        var loads = 0
        val host = object : AvTransport.Host {
            override fun dlnaLoad(uri: String, title: String, mime: String, autoPlay: Boolean) { loads++ }
            override fun dlnaSetPlaying(playing: Boolean) = Unit
            override fun dlnaStop() = Unit
            override fun dlnaSeek(positionMs: Long) = Unit
            override fun dlnaSetSpeed(speed: Float) = Unit
        }
        val renderer = DlnaRenderer(ApplicationProvider.getApplicationContext(), "id", { "LiteCast" }, "test", host) {}
        fun setTrack(name: String, uri: String) {
            renderer.transport.action("SetAVTransportURI", mapOf(
                "CurrentURI" to uri, "CurrentURIMetaData" to "<item><title>$name</title><artist>singer</artist></item>",
            ))
        }
        try {
            val url = "https://music.example/stream.mp3"
            setTrack("First", url)
            val initial = renderer.description.value!!
            setTrack("Second", url)
            val updated = renderer.description.value!!
            assertEquals(initial.loadId, updated.loadId)
            assertEquals("Second", updated.tags.title)
            assertEquals(1, loads)
            setTrack("Third", "https://music.example/next.mp3")
            assertNotEquals(updated.loadId, renderer.description.value!!.loadId)
            renderer.transport.action("Stop", emptyMap())
            assertNull(renderer.description.value)
        } finally {
            renderer.release()
        }
    }
}
