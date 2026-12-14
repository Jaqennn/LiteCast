package io.github.litecast.tv

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import io.github.litecast.dlna.MediaProbe
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runInterruptible
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL

/** Cover requests belong to the visible music page and never use the player's data source. */
internal class DlnaArtwork(
    private val log: (String) -> Unit,
    private val open: (URL) -> HttpURLConnection = { it.openConnection() as HttpURLConnection },
) {
    suspend fun load(artUri: String, mediaUri: String, embedded: ByteArray?, preferEmbedded: Boolean = false): Bitmap? =
        runInterruptible(Dispatchers.IO) {
            if (preferEmbedded && embedded != null) decodeEmbedded(embedded)?.let { return@runInterruptible it }
            if (artUri.isNotBlank()) remote(artUri, mediaUri)?.let { return@runInterruptible it }
            if (artUri.isBlank() && embedded == null) log("DLNA cover URL=empty source=none")
            if (!preferEmbedded && embedded != null) decodeEmbedded(embedded) else null
        }

    private fun decodeEmbedded(bytes: ByteArray): Bitmap? = try {
        decode(bytes).also { log("DLNA cover embedded success") }
    } catch (e: Exception) {
        log("DLNA cover embedded failed: $e")
        null
    } catch (e: OutOfMemoryError) {
        log("DLNA cover embedded failed: $e")
        null
    }

    private fun remote(artUri: String, mediaUri: String): Bitmap? {
        var requested = artUri
        var status: Int? = null
        try {
            var url = URL(URL(mediaUri), artUri)
            for (hop in 0..4) {
                checkInterrupted()
                requested = url.toExternalForm()
                status = null
                if (url.protocol !in listOf("http", "https") || url.userInfo != null ||
                    MediaProbe.isLoopbackOrUnspecifiedHost(url.host)) throw IOException("Unsupported cover URL")
                log("DLNA cover request URL=$requested")
                val http = open(url)
                try {
                    http.connectTimeout = 3000
                    http.readTimeout = 4000
                    http.instanceFollowRedirects = false
                    http.useCaches = false
                    http.setRequestProperty("Accept", "image/*")
                    val code = http.responseCode
                    status = code.takeIf { it > 0 }
                    if (code in setOf(301, 302, 303, 307, 308)) {
                        val location = http.getHeaderField("Location") ?: throw IOException("Missing redirect Location")
                        if (hop == 4) throw IOException("Too many cover redirects")
                        log("DLNA cover redirect HTTP=$code URL=$requested")
                        url = URL(url, location)
                        continue
                    }
                    if (code !in 200..299) throw IOException("HTTP $code ${http.responseMessage.orEmpty()}")
                    if (http.contentLength > MAX_BYTES) throw IOException("Cover exceeds $MAX_BYTES bytes")
                    val bytes = http.inputStream.use { input ->
                        val out = ByteArrayOutputStream()
                        val buffer = ByteArray(8192)
                        while (true) {
                            checkInterrupted()
                            val n = input.read(buffer)
                            if (n < 0) break
                            if (n > MAX_BYTES - out.size()) throw IOException("Cover exceeds $MAX_BYTES bytes")
                            out.write(buffer, 0, n)
                        }
                        out.toByteArray()
                    }
                    return decode(bytes).also { log("DLNA cover success HTTP=$code URL=$requested") }
                } finally {
                    http.disconnect()
                }
            }
        } catch (e: InterruptedException) {
            throw e
        } catch (e: Exception) {
            checkInterrupted()
            log("DLNA cover failed HTTP=${status ?: "n/a"} URL=$requested: $e")
        } catch (e: OutOfMemoryError) {
            log("DLNA cover failed HTTP=${status ?: "n/a"} URL=$requested: $e")
        }
        return null
    }

    private fun checkInterrupted() {
        if (Thread.currentThread().isInterrupted) throw InterruptedException()
    }

    private fun decode(bytes: ByteArray): Bitmap {
        val options = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, options)
        if (options.outWidth <= 0 || options.outHeight <= 0) throw IOException("Unrecognized cover image")
        options.inJustDecodeBounds = false
        options.inSampleSize = 1
        while (maxOf(options.outWidth, options.outHeight) / options.inSampleSize > 1024) options.inSampleSize *= 2
        return BitmapFactory.decodeByteArray(bytes, 0, bytes.size, options) ?: throw IOException("Cover decode failed")
    }

    private companion object {
        const val MAX_BYTES = 8 * 1024 * 1024
    }
}
