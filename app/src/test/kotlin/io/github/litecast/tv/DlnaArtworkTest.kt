package io.github.litecast.tv

import android.app.Application
import android.graphics.Bitmap
import java.io.ByteArrayOutputStream
import java.net.HttpURLConnection
import java.net.InetSocketAddress
import java.net.URL
import com.sun.net.httpserver.HttpServer
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class DlnaArtworkTest {
    private val logs = mutableListOf<String>()
    private lateinit var server: HttpServer
    private lateinit var loader: DlnaArtwork
    private lateinit var png: ByteArray
    private val stream = "http://sender.example/music/song.mp3"

    @Before fun setUp() {
        png = ByteArrayOutputStream().use { out ->
            Bitmap.createBitmap(6, 4, Bitmap.Config.ARGB_8888).compress(Bitmap.CompressFormat.PNG, 100, out)
            out.toByteArray()
        }
        server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/") { request ->
            request.use {
                when (it.requestURI.rawPath) {
                    "/cover" -> {
                        it.responseHeaders.add("Location", "/art.jpg?a=A%26B&size=600")
                        it.sendResponseHeaders(302, -1)
                    }
                    "/art.jpg" -> {
                        it.sendResponseHeaders(200, png.size.toLong())
                        it.responseBody.write(png)
                    }
                    "/bad" -> {
                        it.sendResponseHeaders(200, 2)
                        it.responseBody.write(byteArrayOf(1, 2))
                    }
                    else -> it.sendResponseHeaders(403, -1)
                }
            }
        }
        server.start()
        // Route the sender's URL to the test server; exercise normal HTTP, redirect and image decoding.
        loader = DlnaArtwork({ logs += it }) { url ->
            URL("http://127.0.0.1:${server.address.port}${url.file}").openConnection() as HttpURLConnection
        }
    }

    @After fun close() = server.stop(0)

    @Test fun resolvesRelativeArtAndLogsTheFinalUrlAndStatus() = runBlocking {
        val cover = loader.load("../cover", stream, null)
        assertEquals(6, cover?.width)
        assertEquals(4, cover?.height)
        assertTrue(logs.contains("DLNA cover request URL=http://sender.example/cover"))
        assertTrue(logs.contains("DLNA cover success HTTP=200 URL=http://sender.example/art.jpg?a=A%26B&size=600"))
    }

    @Test fun distinguishesHttpAndDecodeFailuresAndCanUseEmbeddedArt() = runBlocking {
        assertNull(loader.load("/denied", stream, null))
        assertTrue(logs.any { it.contains("HTTP=403 URL=http://sender.example/denied: java.io.IOException: HTTP 403") })
        assertEquals(6, loader.load("/bad", stream, png)?.width)
        assertTrue(logs.any { it.contains("HTTP=200 URL=http://sender.example/bad: java.io.IOException: Unrecognized cover image") })
        assertTrue(logs.contains("DLNA cover embedded success"))
        assertNull(loader.load("", stream, null))
        assertTrue(logs.contains("DLNA cover URL=empty source=none"))
    }
}
