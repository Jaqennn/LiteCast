package io.github.litecast.tv

import android.content.Context
import android.content.SharedPreferences
import android.graphics.Bitmap
import android.os.SystemClock
import android.text.format.DateFormat
import androidx.core.graphics.scale
import androidx.core.os.ConfigurationCompat
import androidx.activity.compose.BackHandler
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.ProgressBarRangeInfo
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.progressBarRangeInfo
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import io.github.jqssun.airplay.Prefs
import io.github.jqssun.airplay.R
import io.github.jqssun.airplay.audio.TrackInfo
import io.github.jqssun.airplay.get
import io.github.jqssun.airplay.observe
import io.github.jqssun.airplay.service.AirPlayService
import io.github.jqssun.airplay.service.VideoPlaybackInfo
import io.github.litecast.diagnostics.Diagnostics
import io.github.litecast.lyrics.LyricLine
import io.github.litecast.lyrics.LyricsController
import io.github.litecast.lyrics.LyricsRepository
import io.github.litecast.lyrics.ONLINE_LYRICS_PREF
import io.github.litecast.lyrics.TrackQuery
import io.github.litecast.lyrics.activeLyric
import io.github.litecast.lyrics.carLyric
import io.github.litecast.lyrics.untilNextLyric
import io.github.litecast.lyrics.prefersSimplifiedLyrics
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import java.util.Locale
import kotlin.math.abs

@Composable
internal fun AirPlayMusic(svc: AirPlayService, onBack: () -> Unit) {
    val track = svc.trackInfo.collectOr(TrackInfo())
    val duration = svc.durationMs.collectOr(0L)
    val playing = svc.playing.collectOr(true)
    val position by produceState(svc.currentPositionMs(), svc) {
        while (true) { value = svc.currentPositionMs(); delay(200) }
    }
    // Lyrics follow the sound of the TV, which can be ahead of the phone.
    val heard by produceState(HeardAt(svc.currentPositionMs(), SystemClock.elapsedRealtime()), svc) {
        while (true) {
            val at = withContext(Dispatchers.Default) { svc.heardPositionMs() }
            value = value.follow(at, SystemClock.elapsedRealtime())
            delay(200)
        }
    }
    val prefs = LocalContext.current.getSharedPreferences(Prefs.NAME, Context.MODE_PRIVATE)
    val name by remember(prefs) { prefs.observe { this[Prefs.SERVER_NAME] } }.collectAsState(prefs[Prefs.SERVER_NAME])
    BackHandler(onBack = onBack)
    val onlineLyrics by remember(prefs) { prefs.observe { getBoolean(ONLINE_LYRICS_PREF, true) } }
        .collectAsState(prefs.getBoolean(ONLINE_LYRICS_PREF, true))
    val delaySound by remember(prefs) { prefs.observe { this[Prefs.SYNC_MUSIC] } }.collectAsState(prefs[Prefs.SYNC_MUSIC])
    MusicKeys { open, close ->
        MusicWithLyrics(track, position, duration, playing, stringResource(R.string.lc_player_music, name), false, onBack,
            clock = LyricClock(heard) { heard.at(SystemClock.elapsedRealtime()) })
        if (open) MusicControls(playing, onlineLyrics, delaySound,
            onPrevious = { svc.dacpController?.prevItem() },
            onPlayPause = svc::togglePlayPause,
            onNext = { svc.dacpController?.nextItem() },
            onToggleLyrics = { prefs.setOnlineLyrics(!onlineLyrics) },
            onToggleDelay = { prefs.setDelaySound(!delaySound) },
            onClose = close)
    }
}

@Composable
internal fun DlnaMusic(svc: AirPlayService, title: String, info: VideoPlaybackInfo, onBack: () -> Unit) {
    val metadata = svc.dlnaMediaMetadata.collectOr(null)
    val snapshot = svc.dlnaDescriptions.collectOr(null)?.takeIf { it.loadId == svc.dlnaLoadId }
    val credits = snapshot?.tags
    // A sender can revise DIDL without reloading the URL. Embedded radio titles can also advance
    // independently of the sender's initial station title.
    val embeddedTitle = metadata?.title?.toString().orEmpty()
    val senderRetitled = !credits?.title.isNullOrBlank() && credits?.title != svc.dlnaLoadTitle
    val embeddedTrack = !senderRetitled && embeddedTitle.isNotBlank() && embeddedTitle != svc.dlnaLoadTitle
    fun credit(sender: String?, embedded: CharSequence?): String {
        val tag = embedded?.toString().orEmpty()
        return if (embeddedTrack) tag.ifBlank { sender.orEmpty() } else sender.orEmpty().ifBlank { tag }
    }
    val trackTitle = credit(credits?.title, embeddedTitle).ifBlank { title }
    // On a reused stream the previous track's embedded picture may outlive its DIDL description.
    val embeddedArt = metadata?.takeIf { !senderRetitled || embeddedTitle.equals(credits?.title, ignoreCase = true) }
    val bytes = embeddedArt?.artworkData
    val artUri = credit(credits?.albumArtUri, embeddedArt?.artworkUri?.toString())
    val artwork = remember { DlnaArtwork(Diagnostics::appendDlna) }
    // The title is not a key: it can change with every lyric line while the cover stays the same.
    // The previous cover stays up while the next one loads, so the page never blinks to the placeholder.
    val mediaUri = snapshot?.mediaUri
    val cover by produceState<Bitmap?>(null, mediaUri, artUri, bytes, embeddedTrack) {
        if (mediaUri != null) value = artwork.load(artUri, mediaUri, bytes, preferEmbedded = embeddedTrack)
    }
    val track = TrackInfo(
        title = trackTitle,
        artist = credit(credits?.artist, metadata?.artist),
        album = credit(credits?.album, metadata?.albumTitle),
        coverArt = cover,
    )
    MusicWithLyrics(track, info.positionMs, info.durationMs, info.playing, stringResource(R.string.lc_music_dlna),
        true, onBack, creditsReady = credits != null,
        clock = remember(info) {
            // The player reports four times a second; count on from its last report.
            val since = SystemClock.elapsedRealtime()
            val rate = if (info.playing && !info.buffering) info.speed else 0f
            LyricClock(info) { info.positionMs + ((SystemClock.elapsedRealtime() - since) * rate).toLong() }
        })
}

@Composable
private fun MusicWithLyrics(track: TrackInfo, position: Long, duration: Long, playing: Boolean,
                            source: String, dlna: Boolean, onBack: () -> Unit, creditsReady: Boolean = true,
                            clock: LyricClock) {
    val car = remember(track.title, track.artist, dlna) { if (dlna) null else carLyric(track.title, track.artist) }
    val song = if (car == null) track else track.copy(title = car.title, artist = car.artist)
    val context = LocalContext.current
    val prefs = remember(context) { context.getSharedPreferences(Prefs.NAME, Context.MODE_PRIVATE) }
    val scope = rememberCoroutineScope()
    val configuration = LocalConfiguration.current
    val simplify = remember(configuration) {
        prefersSimplifiedLyrics(ConfigurationCompat.getLocales(configuration)[0] ?: Locale.getDefault())
    }
    val controller = remember(prefs, scope, simplify) {
        val enabled = { prefs.getBoolean(ONLINE_LYRICS_PREF, true) }
        val repository = LyricsRepository.get(context)
        LyricsController(scope, enabled) { query -> repository.lookup(query, simplify, enabled) }
    }
    // Metadata and progress reports round the length differently; that is still the same song.
    val length = remember(song.title, song.artist) { longArrayOf(duration) }
    if (abs(length[0] - duration) > 3_000L) length[0] = duration
    val query = remember(song.title, song.artist, song.album, length[0], creditsReady) {
        if (creditsReady) TrackQuery.from(song.title, song.artist, song.album, length[0]) else null
    }
    DisposableEffect(controller, query) {
        val listener = SharedPreferences.OnSharedPreferenceChangeListener { _, changed ->
            if (changed == ONLINE_LYRICS_PREF || changed == null) controller.select(query)
        }
        prefs.registerOnSharedPreferenceChangeListener(listener)
        controller.select(query)
        onDispose {
            prefs.unregisterOnSharedPreferenceChangeListener(listener)
            controller.select(null)
        }
    }
    val result by key(controller) { controller.result.collectAsState() }
    val lines = result?.takeIf { it.track == query }?.lines.orEmpty()
    // Full lyrics replace the sender's single line; without them that line is all there is.
    // The real title returns for a moment when the phone locks or pauses, so the last line stays for the song.
    val line = remember(song.title, song.artist) { arrayOfNulls<String>(1) }
    if (car != null) line[0] = track.title
    MusicContent(song, position, duration, playing, source, dlna, lines, onBack, clock, carLine = line[0])
}

/** A position and when it was measured. It then just runs on; only a real jump, such as a seek, replaces it. */
internal data class HeardAt(val positionMs: Long, val sinceMs: Long) {
    fun at(nowMs: Long) = positionMs + nowMs - sinceMs
    fun follow(positionMs: Long, nowMs: Long) =
        if (abs(at(nowMs) - positionMs) <= 250L) this else HeardAt(positionMs, nowMs)
}

/** Reads the playback position now. [anchor] changes whenever the position is corrected, e.g. by a seek. */
internal class LyricClock(val anchor: Any?, val now: () -> Long)

/** Wakes up when the next cue is due instead of polling. A seek, pause or new song starts over. */
@Composable
internal fun rememberActiveLyric(lines: List<LyricLine>, playing: Boolean, clock: LyricClock): Int {
    val active by produceState(activeLyric(lines, clock.now()), lines, playing, clock.anchor) {
        while (true) {
            val now = clock.now()
            value = activeLyric(lines, now)
            if (!playing) break
            // Checked again within a second in case the clock was held up meanwhile.
            delay((untilNextLyric(lines, now) ?: break).coerceIn(1L, 1000L))
        }
    }
    return active
}

@Composable
internal fun MusicContent(
    track: TrackInfo, position: Long, duration: Long, playing: Boolean,
    source: String, dlna: Boolean = false, lines: List<LyricLine> = emptyList(), onBack: () -> Unit = {},
    lyricClock: LyricClock = LyricClock(position) { position }, carLine: String? = null,
) {
    val art = track.coverArt
    val brightness by animateFloatAsState(if (playing) 1f else .9f, tween(120), label = "musicBrightness")
    val tint by rememberCoverTint(art)
    val clock by produceState("") {
        while (true) {
            val now = System.currentTimeMillis()
            value = DateFormat.format("HH:mm", now).toString()
            delay(60_000L - now % 60_000L)
        }
    }
    BoxWithConstraints(Modifier.fillMaxSize().graphite(tint)) {
        val width = maxWidth
        val height = maxHeight
        val hasLyrics = lines.isNotEmpty()
        val mono = Tv.Caption.copy(fontFamily = FontFamily.Monospace, fontSize = (width.value * .0125f).sp)
        Row(Modifier.fillMaxWidth().padding(start = width * .06f, end = width * .06f, top = height * .0595f),
            verticalAlignment = Alignment.CenterVertically) {
            Icon(if (dlna) TvSymbols.Cast else TvSymbols.AirPlayAudio, null,
                Modifier.size(width * .015f), tint = Tv.TextTertiary)
            Spacer(Modifier.width(width * .0068f))
            Text(source, style = Tv.Caption.copy(fontSize = mono.fontSize), maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f))
            PillButton(stringResource(R.string.lc_feedback_back), TvSymbols.Back, labelSize = mono.fontSize, onClick = onBack)
            Spacer(Modifier.width(width * .0155f))
            Text(clock, style = mono)
        }
        // Without lyrics the credits run to the same right margin as the header and progress bar.
        Row(Modifier.fillMaxSize().padding(start = width * if (hasLyrics) .06f else .125f, end = width * .06f, top = height * .14f, bottom = height * .15f),
            verticalAlignment = Alignment.CenterVertically) {
            if (hasLyrics) {
                Column(Modifier.width(width * (.88f * .42f))) {
                    Sleeve(art, minOf(width * .246f, height * .49f), brightness)
                    Spacer(Modifier.height(width * .0123f))
                    TrackCredits(track, width, compact = true)
                }
                LyricViewport(lines, rememberActiveLyric(lines, playing, lyricClock), brightness, width, Modifier.weight(1f).height(minOf(width * .273f, height * .60f)))
            } else {
                Sleeve(art, minOf(width * .306f, height * .59f), brightness)
                Spacer(Modifier.weight(1f))
                if (carLine == null) Box(Modifier.width(width * .397f)) { TrackCredits(track, width, compact = false) }
                // The line is centred on the cover; credits sit apart at the top, so neither moves the other.
                else Box(Modifier.width(width * .397f).fillMaxHeight()) {
                    Box(Modifier.align(Alignment.TopStart)) { TrackCredits(track, width, compact = true) }
                    Box(Modifier.align(Alignment.CenterStart)) { CarLine(carLine, width) }
                }
            }
        }
        Column(Modifier.align(Alignment.BottomCenter).fillMaxWidth()
            .padding(start = width * .06f, end = width * .06f, bottom = height * .0595f)) {
            val fraction = if (duration > 0) (position.toFloat() / duration).coerceIn(0f, 1f) else 0f
            val progressLabel = stringResource(R.string.lc_music_progress)
            Box(Modifier.fillMaxWidth().height(maxOf(1.dp, width * .00105f)).background(Color(0xFF3C464D))
                .semantics { contentDescription = progressLabel; progressBarRangeInfo = ProgressBarRangeInfo(fraction, 0f..1f) }) {
                Box(Modifier.fillMaxHeight().fillMaxWidth(fraction).background(Color(0xFFC6D1D5)))
            }
            Spacer(Modifier.height(width * .0056f))
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(formatTime(position), style = mono.copy(color = Tv.LabelColor))
                Spacer(Modifier.width(width * .011f))
                Icon(if (playing) TvSymbols.Play else TvSymbols.Pause, null,
                    Modifier.size(width * .011f), tint = Tv.TextTertiary)
                Spacer(Modifier.width(4.dp))
                Text(stringResource(if (playing) R.string.lc_music_playing else R.string.lc_music_paused),
                    style = Tv.Caption.copy(fontSize = mono.fontSize))
                Spacer(Modifier.weight(1f))
                Text(if (duration > 0) formatTime(duration) else "—", style = mono)
            }
        }
    }
}

/** One size for every car lyric, as a fraction of the screen width, and its lines. Smaller only if that is not enough. */
private val carLineSteps = listOf(.034f to 5, .028f to 6)

private fun titleStyle(width: Dp, fraction: Float): TextStyle {
    val size = (width.value * fraction).sp
    return Tv.Title.copy(fontSize = size, lineHeight = size * 1.2f, fontWeight = FontWeight.Normal)
}

/** The single line a sender with car Bluetooth lyrics (QQ Music and others) provides. */
@Composable
private fun CarLine(title: String, width: Dp) {
    val measurer = rememberTextMeasurer()
    BoxWithConstraints {
        val available = constraints.maxWidth
        val (fraction, lines) = remember(title, width, available, measurer) {
            carLineSteps.firstOrNull { (fraction, lines) ->
                !measurer.measure(title, titleStyle(width, fraction), maxLines = lines,
                    constraints = Constraints(maxWidth = available)).hasVisualOverflow
            } ?: carLineSteps.last()
        }
        Text(title, style = titleStyle(width, fraction), maxLines = lines, overflow = TextOverflow.Ellipsis)
    }
}

@Composable
private fun TrackCredits(track: TrackInfo, width: Dp, compact: Boolean) {
    Column(Modifier.padding(end = if (compact) width * .03f else 0.dp)) {
        Text(track.title, style = titleStyle(width, if (compact) .0265f else .048f), maxLines = 2, overflow = TextOverflow.Ellipsis)
        Spacer(Modifier.height(width * if (compact) .0043f else .011f))
        Text(listOf(track.artist, track.album).filter { it.isNotBlank() }.joinToString(" · "),
            style = Tv.Body.copy(color = Tv.LabelColor, fontSize = (width.value * if (compact) .0142f else .0175f).sp),
            maxLines = 2, overflow = TextOverflow.Ellipsis)
    }
}

@Composable
private fun Sleeve(art: Bitmap?, side: Dp, brightness: Float) {
    val shape = RoundedCornerShape(side * .018f)
    Box(Modifier.size(side).shadow(12.dp, shape).clip(shape).background(Tv.Surface)
        .border(1.dp, Color.White.copy(alpha = .07f), shape)) {
        if (art != null) Image(art.asImageBitmap(), stringResource(R.string.lc_music_art),
            Modifier.fillMaxSize(), contentScale = ContentScale.Crop)
        else RecordSleeve()
        if (brightness < 1f) Box(Modifier.fillMaxSize().background(Color.Black.copy(alpha = 1f - brightness)))
    }
}

@Composable
private fun RecordSleeve() {
    Box(Modifier.fillMaxSize().drawWithCache {
        val radius = size.minDimension * .379f
        val sleeve = Brush.linearGradient(listOf(Color(0xFF29353D), Color(0xFF151D23)))
        val vinyl = Brush.sweepGradient(listOf(Color(0xFF10161B), Color(0xFF35414A), Color(0xFF12171C),
            Color(0xFF29343D), Color(0xFF10161B)))
        val groove = Stroke(width = (radius * .006f).coerceAtLeast(1f))
        val grooves = floatArrayOf(1f, .89f, .78f, .67f)
        onDrawBehind {
            drawRect(sleeve)
            drawCircle(vinyl, radius)
            for (fraction in grooves) {
                drawCircle(Color.White.copy(alpha = .115f), radius * fraction, style = groove)
            }
            drawCircle(Color(0xFF78868D), radius * .215f)
            drawCircle(Color(0xFF20282F), radius * .035f)
        }
    })
}

/** Keeps the previous tint until the next is ready. Resetting it in between flashes the whole background. */
@Composable
internal fun rememberCoverTint(art: Bitmap?): State<Color> = produceState(Color.Transparent, art) {
    value = if (art == null) Color.Transparent else withContext(Dispatchers.Default) { coverTint(art) }
}

/** A 16×16 sample quantized into 512 RGB buckets. No large copy of the session artwork. */
private fun coverTint(art: Bitmap): Color = runCatching {
    val sample = art.scale(16, 16)
    try {
        val counts = IntArray(512)
        val pixels = IntArray(256)
        sample.getPixels(pixels, 0, 16, 0, 0, 16, 16)
        fun bucket(pixel: Int) = ((pixel ushr 15) and 448) or ((pixel ushr 10) and 56) or ((pixel ushr 5) and 7)
        for (pixel in pixels) if (pixel ushr 24 >= 128) counts[bucket(pixel)]++
        val winner = counts.indices.maxByOrNull { counts[it] } ?: return@runCatching Color.Transparent
        val n = counts[winner]
        if (n == 0) return@runCatching Color.Transparent
        var red = 0
        var green = 0
        var blue = 0
        for (pixel in pixels) if (pixel ushr 24 >= 128 && bucket(pixel) == winner) {
            red += pixel ushr 16 and 255
            green += pixel ushr 8 and 255
            blue += pixel and 255
        }
        Color(red / n, green / n, blue / n)
    } finally {
        if (sample !== art) sample.recycle()
    }
}.getOrDefault(Color.Transparent)
