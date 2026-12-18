package io.github.litecast.lyrics

import android.content.Context
import io.github.litecast.LiteCast
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import java.io.ByteArrayOutputStream
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.CancellationException
import java.util.concurrent.atomic.AtomicReference
import kotlin.coroutines.EmptyCoroutineContext
import kotlin.coroutines.resume

internal const val MAX_RESPONSE_BYTES = 1_048_576
internal const val ONLINE_LYRICS_PREF = "online_match_lyrics"

internal class LyricsRepository private constructor(context: Context) {
    private val cache = LyricsCache(File(context.cacheDir, "lyrics-v1"))
    private val agent = "LiteCast/${LiteCast.versionName(context)} (https://github.com/Jaqennn/LiteCast)"

    suspend fun lookup(track: TrackQuery, simplify: Boolean, enabled: () -> Boolean): List<LyricLine> =
        suspendCancellableCoroutine { result ->
            val connection = AtomicReference<HttpURLConnection?>()
            fun checkActive() {
                if (!result.isActive || !enabled()) throw CancellationException()
            }
            result.invokeOnCancellation {
                // disconnect can wait inside a vendor HTTP implementation. Never run it on the UI thread.
                connection.getAndSet(null)?.let { open ->
                    Dispatchers.IO.dispatch(EmptyCoroutineContext) { runCatching { open.disconnect() } }
                }
            }
            Dispatchers.IO.dispatch(EmptyCoroutineContext) {
                val lines = runCatching {
                    checkActive()
                    val cached = cache.read(track.cacheKey)
                    if (cached != null) return@runCatching cached.linesFor(simplify)
                    val document = LyricsSources { url ->
                        checkActive()
                        val http = URL(url).openConnection() as HttpURLConnection
                        connection.set(http)
                        try {
                            checkActive()
                            http.connectTimeout = 3000
                            http.readTimeout = 4000
                            http.instanceFollowRedirects = false
                            http.useCaches = false
                            http.setRequestProperty("User-Agent", agent)
                            http.setRequestProperty("Accept", "application/json")
                            checkActive()
                            if (http.responseCode != HttpURLConnection.HTTP_OK) return@LyricsSources null
                            http.inputStream.use { input ->
                                val bytes = ByteArrayOutputStream()
                                val buffer = ByteArray(8192)
                                while (true) {
                                    checkActive()
                                    val n = input.read(buffer)
                                    if (n < 0) break
                                    if (bytes.size() + n > MAX_RESPONSE_BYTES) return@LyricsSources null
                                    bytes.write(buffer, 0, n)
                                }
                                bytes.toString("UTF-8")
                            }
                        } finally {
                            connection.compareAndSet(http, null)
                            http.disconnect()
                        }
                    }.find(track)
                    checkActive()
                    cache.write(track.cacheKey, document)
                    document.linesFor(simplify)
                }.getOrDefault(emptyList())
                if (result.isActive) result.resume(lines)
            }
        }

    companion object {
        @Volatile private var shared: LyricsRepository? = null
        fun get(context: Context): LyricsRepository = shared ?: synchronized(this) {
            shared ?: LyricsRepository(context.applicationContext).also { shared = it }
        }
    }
}
