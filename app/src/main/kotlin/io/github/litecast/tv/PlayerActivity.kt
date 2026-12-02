/*
 * Copyright (C) 2026 LiteCast contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */

package io.github.litecast.tv

import android.os.Bundle
import android.os.SystemClock
import android.view.KeyEvent
import android.view.SurfaceView
import android.view.View
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.lifecycle.Lifecycle
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.focusable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Check
import androidx.compose.material.icons.rounded.MusicNote
import androidx.compose.material.icons.rounded.Pause
import androidx.compose.material.icons.rounded.PlayArrow
import androidx.compose.material.icons.rounded.WarningAmber
import androidx.compose.material.icons.rounded.Cast
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import io.github.jqssun.airplay.R
import io.github.jqssun.airplay.audio.TrackInfo
import io.github.jqssun.airplay.renderer.MediaTrackItem
import io.github.jqssun.airplay.renderer.SubtitleCue
import io.github.jqssun.airplay.renderer.VideoTracksState
import io.github.jqssun.airplay.service.AirPlayService
import io.github.jqssun.airplay.service.VideoPlaybackInfo
import io.github.jqssun.airplay.ui.VideoSurfaceView
import kotlinx.coroutines.delay

/**
 * Full-screen player that the service pops up for a real session (mirroring, a pushed video,
 * AirPlay music or a PIN prompt) and that closes itself shortly after the session ends.
 */
class PlayerActivity : ComponentActivity() {
    private val binding = ServiceBinding(this)
    private val pin = mutableStateOf<String?>(null)
    private val pinCallback: (String?) -> Unit = { value -> runOnUiThread { pin.value = value } }
    private val surfaceVisible = mutableStateOf(true)
    private var activeSurfaceView: SurfaceView? = null
    private var visualReleased = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        WindowCompat.setDecorFitsSystemWindows(window, false)
        WindowInsetsControllerCompat(window, window.decorView).apply {
            hide(WindowInsetsCompat.Type.systemBars())
            systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
        }
        binding.onConnected = { svc ->
            svc.pinCallback = pinCallback
            if (lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)) {
                svc.onPlayerResumed()
            }
            if (hasWindowFocus()) {
                svc.onPlayerWindowFocusChanged(true)
            }
        }
        setContent {
            LiteCastTheme {
                PlayerScreen(
                    svc = binding.service.value,
                    pin = pin.value,
                    onFinish = ::finish,
                    surfaceVisible = surfaceVisible.value,
                    onSurfaceReady = { binding.service.value?.onPlayerSurfaceReady() },
                    onSurfaceGone = { binding.service.value?.onPlayerSurfaceDestroyed() },
                    onSurfaceView = { activeSurfaceView = it },
                )
            }
        }
    }

    override fun onStart() {
        super.onStart()
        binding.bind()
    }

    override fun onResume() {
        super.onResume()
        visualReleased = false
        surfaceVisible.value = true
        binding.service.value?.onPlayerResumed()
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        binding.service.value?.onPlayerWindowFocusChanged(hasFocus)
    }

    override fun onUserLeaveHint() {
        super.onUserLeaveHint()
        releaseVisualSessionIfNeeded()
    }

    override fun onPause() {
        releaseVisualSessionIfNeeded()
        super.onPause()
    }

    override fun onStop() {
        binding.service.value?.let { if (it.pinCallback === pinCallback) it.pinCallback = null }
        binding.unbind()
        super.onStop()
    }

    private fun releaseVisualSessionIfNeeded() {
        if (visualReleased) return
        val svc = binding.service.value ?: return
        // Pure AirPlay MUSIC is allowed to continue in the background until permanent AUDIOFOCUS_LOSS.
        if (!svc.mirroringActive.value && !svc.videoPlaybackActive.value) return
        visualReleased = true
        svc.releaseVisualSessionSync()
        activeSurfaceView?.visibility = View.GONE
        activeSurfaceView = null
        surfaceVisible.value = false
        if (!isFinishing) finish()
    }
}

private enum class Mode { PIN, VIDEO, MIRROR, MUSIC, PREPARING, IDLE }

@Composable
internal fun PlayerScreen(
    svc: AirPlayService?,
    pin: String?,
    surfaceVisible: Boolean = true,
    onSurfaceReady: () -> Unit = {},
    onSurfaceGone: () -> Unit = {},
    onSurfaceView: (SurfaceView?) -> Unit = {},
    onFinish: () -> Unit,
) {
    // An unbound/replaced receiver owns a different session, including remembered
    // playback, pending polls, surfaces and seek state.
    key(svc) { PlayerSession(svc, pin, onFinish, surfaceVisible, onSurfaceReady, onSurfaceGone, onSurfaceView) }
}

@Composable
private fun PlayerSession(
    svc: AirPlayService?,
    pin: String?,
    onFinish: () -> Unit,
    surfaceVisible: Boolean,
    onSurfaceReady: () -> Unit,
    onSurfaceGone: () -> Unit,
    onSurfaceView: (SurfaceView?) -> Unit,
) {
    val video = svc?.videoPlaybackActive.collectOr(false)
    val mirroring = svc?.mirroringActive.collectOr(false)
    val music = svc?.audioOnly.collectOr(false)
    val connections = svc?.connectionCount.collectOr(0)
    val track = svc?.trackInfo.collectOr(TrackInfo())
    val musicDuration = svc?.durationMs.collectOr(0L)
    // audio-only is also reported for a moment after mirroring stops; only real music gets a card
    val musicPlaying = music && connections > 0 && (track.title.isNotEmpty() || musicDuration > 0)
    val pending by produceState(false, svc) {
        while (true) { value = svc?.videoSessionPending() ?: false; delay(250) }
    }
    val mode = when {
        svc == null -> Mode.IDLE
        pin != null -> Mode.PIN
        video -> Mode.VIDEO
        mirroring -> Mode.MIRROR
        musicPlaying -> Mode.MUSIC
        pending -> Mode.PREPARING
        else -> Mode.IDLE
    }

    // Close shortly after the last session ends (grace for the session flags to settle at start).
    val openedAt = remember { SystemClock.elapsedRealtime() }
    LaunchedEffect(mode, svc) {
        if (mode != Mode.IDLE || svc == null) return@LaunchedEffect
        delay(if (SystemClock.elapsedRealtime() - openedAt < 4000) 4000 else 1500)
        onFinish()
    }

    Box(Modifier.fillMaxSize().background(Color.Black).testTag("player-${mode.name}"), contentAlignment = Alignment.Center) {
        val receiver = svc ?: return@Box
        when (mode) {
            Mode.PIN -> PinView(pin.orEmpty())
            Mode.VIDEO -> VideoView(receiver, onFinish, surfaceVisible, onSurfaceView)
            Mode.MIRROR -> MirrorView(receiver, onFinish, surfaceVisible, onSurfaceReady, onSurfaceGone, onSurfaceView)
            Mode.MUSIC -> MusicView(receiver, onFinish)
            Mode.PREPARING -> Waiting(stringResource(R.string.lc_player_preparing))
            Mode.IDLE -> Unit
        }
    }
}

// ------------------------------------------------------------------------------------ video

@Composable
private fun VideoView(
    svc: AirPlayService,
    onFinish: () -> Unit,
    surfaceVisible: Boolean,
    onSurfaceView: (SurfaceView?) -> Unit,
) {
    val aspect = svc.videoPlaybackAspect.collectOr(16f / 9f)
    val info = svc.videoPlaybackInfo.collectOr(VideoPlaybackInfo())
    val title = svc.videoTitle.collectOr("")
    val source = svc.videoSource.collectOr(AirPlayService.VideoSource.AIRPLAY)
    val error = svc.videoError.collectOr(null)
    val errorFatal = svc.videoErrorFatal.collectOr(false)
    val sequence = svc.videoPlaySeq.collectOr(0L)
    val size = svc.videoPlaybackSize.collectOr(null)
    val tracks = svc.videoTracks.collectOr(VideoTracksState())
    val cues = svc.videoCues.collectOr(emptyList())

    var overlayUntil by remember { mutableLongStateOf(0L) }
    var now by remember { mutableLongStateOf(SystemClock.elapsedRealtime()) }
    var seekTarget by remember { mutableStateOf<Long?>(null) }
    var lastSeekAt by remember { mutableLongStateOf(0L) }
    var trackMenuOpen by remember { mutableStateOf(false) }
    var suppressDownKeyUp by remember { mutableStateOf(false) }
    var suppressMenuKeyUp by remember { mutableStateOf(false) }
    val focus = remember { FocusRequester() }

    fun showOverlay(ms: Long = 4000) { overlayUntil = SystemClock.elapsedRealtime() + ms }
    LaunchedEffect(sequence) {
        showOverlay(5000)
        seekTarget = null
        trackMenuOpen = false
    }
    LaunchedEffect(tracks.hasSelectableMenu, error) {
        if (!tracks.hasSelectableMenu || error != null) trackMenuOpen = false
    }
    LaunchedEffect(Unit) {
        while (true) {
            now = SystemClock.elapsedRealtime()
            if (seekTarget != null && now - lastSeekAt > 1200) seekTarget = null
            delay(200)
        }
    }
    val overlayVisible = !trackMenuOpen && (now < overlayUntil || !info.playing || error != null || seekTarget != null)

    BackHandler {
        when {
            trackMenuOpen -> trackMenuOpen = false
            overlayVisible && info.playing && error == null -> overlayUntil = 0L
            else -> { svc.stopVideoPlayback(); onFinish() }
        }
    }

    fun seekBy(delta: Long) {
        val duration = info.durationMs
        val base = seekTarget ?: info.positionMs
        val target = (base + delta).coerceAtLeast(0L).let { if (duration > 0) it.coerceAtMost(duration) else it }
        seekTarget = target
        lastSeekAt = SystemClock.elapsedRealtime()
        svc.seekVideoTo(target)
        showOverlay()
    }

    Box(
        Modifier
            .fillMaxSize()
            .focusRequester(focus)
            .focusable()
            .onPreviewKeyEvent { event ->
                val native = event.nativeKeyEvent
                if (event.type == KeyEventType.KeyUp) {
                    when (native.keyCode) {
                        KeyEvent.KEYCODE_DPAD_DOWN -> if (suppressDownKeyUp) {
                            suppressDownKeyUp = false
                            return@onPreviewKeyEvent true
                        }
                        KeyEvent.KEYCODE_MENU -> if (suppressMenuKeyUp) {
                            suppressMenuKeyUp = false
                            return@onPreviewKeyEvent true
                        }
                    }
                    return@onPreviewKeyEvent false
                }
                if (event.type != KeyEventType.KeyDown) return@onPreviewKeyEvent false
                if (trackMenuOpen) {
                    return@onPreviewKeyEvent when (native.keyCode) {
                        KeyEvent.KEYCODE_MENU -> {
                            if (native.repeatCount == 0) {
                                trackMenuOpen = false
                                suppressMenuKeyUp = true
                            }
                            true
                        }
                        KeyEvent.KEYCODE_MEDIA_STOP -> {
                            trackMenuOpen = false
                            svc.stopVideoPlayback()
                            onFinish()
                            true
                        }
                        else -> false
                    }
                }
                when (native.keyCode) {
                    KeyEvent.KEYCODE_DPAD_LEFT, KeyEvent.KEYCODE_DPAD_RIGHT,
                    KeyEvent.KEYCODE_MEDIA_REWIND, KeyEvent.KEYCODE_MEDIA_FAST_FORWARD -> {
                        val forward = native.keyCode == KeyEvent.KEYCODE_DPAD_RIGHT || native.keyCode == KeyEvent.KEYCODE_MEDIA_FAST_FORWARD
                        val held = native.eventTime - native.downTime
                        val tooSoon = native.repeatCount > 0 && SystemClock.elapsedRealtime() - lastSeekAt < 250
                        if (!info.seekable) showOverlay()
                        else if (!tooSoon) seekBy((if (forward) 1 else -1) * seekStep(held))
                        true
                    }
                    KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_ENTER, KeyEvent.KEYCODE_NUMPAD_ENTER,
                    KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE, KeyEvent.KEYCODE_SPACE -> {
                        if (native.repeatCount == 0) { svc.setVideoPlaying(!info.playing); showOverlay() }
                        true
                    }
                    KeyEvent.KEYCODE_MEDIA_PLAY -> { svc.setVideoPlaying(true); showOverlay(); true }
                    KeyEvent.KEYCODE_MEDIA_PAUSE -> { svc.setVideoPlaying(false); showOverlay(); true }
                    KeyEvent.KEYCODE_MEDIA_STOP -> { svc.stopVideoPlayback(); onFinish(); true }
                    KeyEvent.KEYCODE_DPAD_DOWN, KeyEvent.KEYCODE_MENU -> {
                        if (tracks.hasSelectableMenu && error == null) {
                            if (native.repeatCount == 0) {
                                trackMenuOpen = true
                                overlayUntil = 0L
                                if (native.keyCode == KeyEvent.KEYCODE_DPAD_DOWN) suppressDownKeyUp = true
                                else suppressMenuKeyUp = true
                            }
                        } else {
                            showOverlay()
                        }
                        true
                    }
                    KeyEvent.KEYCODE_DPAD_UP, KeyEvent.KEYCODE_INFO -> { showOverlay(); true }
                    else -> false
                }
            },
        contentAlignment = Alignment.Center,
    ) {
        if (surfaceVisible) {
            VideoSurfaceView(
                onSurfaceAvailable = { svc.setVideoPlaybackSurface(it) },
                onSurfaceDestroyed = { svc.clearVideoPlaybackSurface(it) },
                aspectRatio = aspect,
                onSurfaceView = onSurfaceView,
            )
        }

        if (cues.isNotEmpty() && error == null) {
            SubtitleOverlay(
                cues = cues,
                bottomPaddingDp = if (overlayVisible) 136 else 44,
                modifier = Modifier.align(Alignment.BottomCenter),
            )
        }

        if (error != null) {
            ErrorCard(error, fatal = errorFatal)
        } else if (info.buffering) {
            CircularProgressIndicator(color = Tv.Accent, strokeWidth = 4.dp, modifier = Modifier.size(56.dp))
        }

        AnimatedVisibility(overlayVisible && error == null, enter = fadeIn(), exit = fadeOut(), modifier = Modifier.fillMaxSize()) {
            VideoOverlay(
                title = title,
                source = if (source == AirPlayService.VideoSource.DLNA) "DLNA" else "AirPlay",
                info = info,
                seekTarget = seekTarget,
                quality = size?.let { (w, h) -> qualityLabel(w, h) },
                hasTrackMenu = tracks.hasSelectableMenu,
            )
        }

        if (trackMenuOpen && error == null) {
            TrackSelectionOverlay(
                tracks = tracks,
                onSelectAudio = { svc.selectVideoAudioTrack(it.groupIndex, it.trackIndex) },
                onSelectSubtitle = { svc.selectVideoSubtitleTrack(it.groupIndex, it.trackIndex) },
                onDisableSubtitles = { svc.disableVideoSubtitles() },
            )
        }
    }
    LaunchedEffect(trackMenuOpen) {
        if (!trackMenuOpen) runCatching { focus.requestFocus() }
    }
}

/** 10 s per press; holding accelerates to 20/30/40/60 s per step, like a TV remote should. */
private fun seekStep(heldMs: Long): Long = 10_000L * when {
    heldMs < 2000 -> 1
    heldMs < 3000 -> 2
    heldMs < 4000 -> 3
    heldMs < 5000 -> 4
    else -> 6
}

/**
 * "4K", "1080P", … from the decoded size, so it is obvious what quality the app really sent.
 * Looks at both sides: vertical phone videos (1080x1920) and wide films (3840x1600) read right.
 */
internal fun qualityLabel(width: Int, height: Int): String? {
    val long = maxOf(width, height)
    val short = minOf(width, height)
    if (short <= 0) return null
    return when {
        long >= 3800 || short >= 2000 -> "4K"
        long >= 2500 || short >= 1400 -> "2K"
        long >= 1900 || short >= 1000 -> "1080P"
        long >= 1250 || short >= 700 -> "720P"
        else -> "${short}P"
    }
}

@Composable
internal fun VideoOverlay(
    title: String,
    source: String,
    info: VideoPlaybackInfo,
    seekTarget: Long?,
    quality: String? = null,
    hasTrackMenu: Boolean = false,
) {
    Box(Modifier.fillMaxSize()) {
        // top: title
        Box(
            Modifier
                .fillMaxWidth()
                .background(Brush.verticalGradient(listOf(Color(0xCC000000), Color.Transparent)))
                .padding(horizontal = 48.dp, vertical = 32.dp)
                .align(Alignment.TopCenter)
        ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                SourceChip(source)
                if (quality != null) {
                    Spacer(Modifier.width(8.dp))
                    QualityChip(quality)
                }
                Spacer(Modifier.width(14.dp))
                Text(title.ifEmpty { " " }, style = Tv.Title, maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
        }
        // centre: paused state
        if (!info.playing && !info.buffering) {
            Box(
                Modifier.align(Alignment.Center).size(96.dp).clip(CircleShape).background(Tv.Scrim),
                contentAlignment = Alignment.Center,
            ) { Icon(Icons.Rounded.PlayArrow, contentDescription = null, tint = Tv.TextPrimary, modifier = Modifier.size(56.dp)) }
        }
        // bottom: progress
        Column(
            Modifier
                .fillMaxWidth()
                .align(Alignment.BottomCenter)
                .background(Brush.verticalGradient(listOf(Color.Transparent, Color(0xD9000000))))
                .padding(start = 48.dp, end = 48.dp, top = 48.dp, bottom = 32.dp)
        ) {
            val shown = seekTarget ?: info.positionMs
            // live: a badge instead of a time bar; unknown length (still opening): neither
            Row(Modifier.height(28.dp), verticalAlignment = Alignment.CenterVertically) {
                if (info.live) {
                    StatusDot(Tv.Error)
                    Spacer(Modifier.width(8.dp))
                    Text(stringResource(R.string.lc_player_live), style = Tv.Label)
                } else if (info.durationMs > 0) {
                    Text(formatTime(shown), style = Tv.Label.copy(color = if (seekTarget != null) Tv.Accent else Tv.TextPrimary))
                    Spacer(Modifier.width(18.dp))
                    ProgressLine(shown.toFloat() / info.durationMs, Modifier.weight(1f))
                    Spacer(Modifier.width(18.dp))
                    Text(formatTime(info.durationMs), style = Tv.Label.copy(color = Tv.TextSecondary))
                }
            }
            Spacer(Modifier.height(14.dp))
            KeyHints(
                listOfNotNull(
                    if (info.seekable) KEY_LEFT_RIGHT to stringResource(R.string.lc_key_seek) else null,
                    stringResource(R.string.lc_key_ok) to stringResource(R.string.lc_key_pause),
                    if (hasTrackMenu) stringResource(R.string.lc_key_tracks_menu) to stringResource(R.string.lc_key_audio_subtitles) else null,
                    stringResource(R.string.lc_key_back) to stringResource(R.string.lc_key_exit),
                )
            )
        }
    }
}

@Composable
internal fun SubtitleOverlay(
    cues: List<SubtitleCue>,
    bottomPaddingDp: Int = 44,
    modifier: Modifier = Modifier,
) {
    Column(
        modifier = modifier
            .fillMaxWidth()
            .padding(start = 64.dp, end = 64.dp, bottom = bottomPaddingDp.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        for (cue in cues) {
            val bmp = cue.bitmap
            if (bmp != null) {
                Image(
                    bitmap = bmp.asImageBitmap(),
                    contentDescription = null,
                    contentScale = ContentScale.Fit,
                    modifier = Modifier.fillMaxWidth(0.85f).heightIn(max = 180.dp),
                )
            }
            if (cue.text.isNotEmpty()) {
                Box(
                    Modifier
                        .clip(RoundedCornerShape(8.dp))
                        .background(Color(0xB8000000))
                        .padding(horizontal = 16.dp, vertical = 6.dp)
                ) {
                    Text(
                        text = cue.text,
                        color = Color.White,
                        fontSize = 26.sp,
                        lineHeight = 34.sp,
                        fontWeight = FontWeight.Medium,
                        textAlign = TextAlign.Center,
                    )
                }
            }
        }
    }
}

@Composable
internal fun TrackSelectionOverlay(
    tracks: VideoTracksState,
    onSelectAudio: (MediaTrackItem) -> Unit,
    onSelectSubtitle: (MediaTrackItem) -> Unit,
    onDisableSubtitles: () -> Unit,
) {
    val initialFocus = remember { FocusRequester() }
    val showAudio = tracks.audioTracks.isNotEmpty()
    val showSubtitles = tracks.subtitleTracks.isNotEmpty()
    val unsupportedTag = stringResource(R.string.lc_track_unsupported)

    val initialTarget = remember {
        (if (tracks.audioTracks.size > 1) {
            tracks.audioTracks.indexOfFirst { it.selected && it.supported }.takeIf { it >= 0 }?.let { "audio:$it" }
                ?: tracks.audioTracks.indexOfFirst { it.supported }.takeIf { it >= 0 }?.let { "audio:$it" }
        } else null)
            ?: (if (showSubtitles) {
                tracks.subtitleTracks.indexOfFirst { it.selected && it.supported }.takeIf { it >= 0 }?.let { "sub:$it" }
                    ?: "sub:off"
            } else null)
            ?: tracks.audioTracks.indexOfFirst { it.supported }.takeIf { it >= 0 }?.let { "audio:$it" }
    }

    Box(
        Modifier
            .fillMaxSize()
            .background(Color(0x99000000))
            .padding(horizontal = 56.dp, vertical = 40.dp)
            .testTag("track-menu"),
        contentAlignment = Alignment.BottomCenter,
    ) {
        Column(
            Modifier
                .widthIn(max = 820.dp)
                .fillMaxWidth()
                .heightIn(max = 390.dp)
                .clip(RoundedCornerShape(22.dp))
                .background(Color(0xF2151A22))
                .border(1.dp, Tv.Stroke, RoundedCornerShape(22.dp))
                .padding(horizontal = 28.dp, vertical = 22.dp),
        ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(stringResource(R.string.lc_track_menu_title), style = Tv.Title, modifier = Modifier.weight(1f))
                Text(stringResource(R.string.lc_track_menu_hint), style = Tv.Caption)
            }
            Spacer(Modifier.height(16.dp))
            Row(
                Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(24.dp),
            ) {
                if (showAudio) {
                    Column(Modifier.weight(1f)) {
                        Text(stringResource(R.string.lc_track_audio), style = Tv.Caption.copy(color = Tv.Accent))
                        Spacer(Modifier.height(8.dp))
                        Column(
                            Modifier.verticalScroll(rememberScrollState()),
                            verticalArrangement = Arrangement.spacedBy(4.dp),
                        ) {
                            tracks.audioTracks.forEachIndexed { idx, item ->
                                val detailText = if (item.supported) {
                                    item.detail
                                } else {
                                    listOf(item.detail, unsupportedTag).filter { it.isNotEmpty() }.joinToString(" · ")
                                }
                                TrackOptionRow(
                                    label = item.label,
                                    detail = detailText,
                                    selected = item.selected,
                                    enabled = item.supported,
                                    modifier = if (initialTarget == "audio:$idx") Modifier.focusRequester(initialFocus) else Modifier,
                                    onClick = { onSelectAudio(item) },
                                )
                            }
                        }
                    }
                }
                if (showSubtitles) {
                    Column(Modifier.weight(1f)) {
                        Text(stringResource(R.string.lc_track_subtitles), style = Tv.Caption.copy(color = Tv.Accent))
                        Spacer(Modifier.height(8.dp))
                        Column(
                            Modifier.verticalScroll(rememberScrollState()),
                            verticalArrangement = Arrangement.spacedBy(4.dp),
                        ) {
                            TrackOptionRow(
                                label = stringResource(R.string.lc_track_subtitle_off),
                                detail = "",
                                selected = tracks.isSubtitleOffSelected,
                                enabled = true,
                                modifier = if (initialTarget == "sub:off") Modifier.focusRequester(initialFocus) else Modifier,
                                onClick = onDisableSubtitles,
                            )
                            tracks.subtitleTracks.forEachIndexed { idx, item ->
                                val detailText = if (item.supported) {
                                    item.detail
                                } else {
                                    listOf(item.detail, unsupportedTag).filter { it.isNotEmpty() }.joinToString(" · ")
                                }
                                TrackOptionRow(
                                    label = item.label,
                                    detail = detailText,
                                    selected = !tracks.subtitlesDisabled && item.selected,
                                    enabled = item.supported,
                                    modifier = if (initialTarget == "sub:$idx") Modifier.focusRequester(initialFocus) else Modifier,
                                    onClick = { onSelectSubtitle(item) },
                                )
                            }
                        }
                    }
                }
            }
        }
    }

    LaunchedEffect(Unit) {
        if (initialTarget != null) runCatching { initialFocus.requestFocus() }
    }
}

@Composable
private fun TrackOptionRow(
    label: String,
    detail: String,
    selected: Boolean,
    enabled: Boolean,
    modifier: Modifier = Modifier,
    onClick: () -> Unit,
) {
    var focused by remember { mutableStateOf(false) }
    val bg by animateColorAsState(
        when {
            !enabled -> Color.Transparent
            focused -> Tv.SurfaceRaised
            selected -> Tv.AccentSoft
            else -> Color.Transparent
        },
        label = "trackRowBg",
    )
    val labelColor = when {
        !enabled -> Tv.TextTertiary
        selected -> Tv.Accent
        else -> Tv.TextPrimary
    }
    Row(
        modifier = modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(12.dp))
            .background(bg)
            .border(1.dp, if (enabled && focused) Tv.Accent else Color.Transparent, RoundedCornerShape(12.dp))
            .tvClickable(onClick = onClick, enabled = enabled) { focused = it }
            .padding(horizontal = 14.dp, vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(Modifier.size(20.dp), contentAlignment = Alignment.Center) {
            if (selected) {
                Icon(Icons.Rounded.Check, contentDescription = null, tint = Tv.Accent, modifier = Modifier.size(18.dp))
            }
        }
        Spacer(Modifier.width(10.dp))
        Column(Modifier.weight(1f)) {
            Text(
                text = label,
                style = Tv.Label.copy(color = labelColor),
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            if (detail.isNotEmpty()) {
                Text(
                    text = detail,
                    style = Tv.Caption.copy(color = if (enabled) Tv.TextSecondary else Tv.TextTertiary),
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
    }
}

@Composable
private fun SourceChip(text: String) {
    Box(
        Modifier.clip(RoundedCornerShape(8.dp)).background(Tv.AccentSoft).padding(horizontal = 10.dp, vertical = 4.dp)
    ) { Text(text, style = Tv.Caption.copy(color = Tv.Accent, fontWeight = FontWeight.SemiBold)) }
}

@Composable
private fun QualityChip(text: String) {
    Box(
        Modifier.clip(RoundedCornerShape(8.dp)).background(Color(0x26FFFFFF)).padding(horizontal = 10.dp, vertical = 4.dp)
    ) { Text(text, style = Tv.Caption.copy(color = Tv.TextPrimary, fontWeight = FontWeight.SemiBold)) }
}

@Composable
internal fun ErrorCard(message: String, fatal: Boolean = false) {
    Column(
        Modifier
            .widthIn(max = 560.dp)
            .clip(RoundedCornerShape(20.dp))
            .background(Tv.Scrim)
            .padding(horizontal = 32.dp, vertical = 26.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(14.dp),
    ) {
        if (fatal) {
            Icon(Icons.Rounded.WarningAmber, contentDescription = null, tint = Tv.Warning, modifier = Modifier.size(36.dp))
        } else {
            CircularProgressIndicator(color = Tv.Warning, strokeWidth = 3.dp, modifier = Modifier.size(32.dp))
        }
        Text(message, style = Tv.Body.copy(color = Tv.TextPrimary))
        if (fatal) Text(stringResource(R.string.lc_error_feedback_hint), style = Tv.Caption)
    }
}

// ------------------------------------------------------------------------------------ mirroring

@Composable
private fun MirrorView(
    svc: AirPlayService,
    onFinish: () -> Unit,
    surfaceVisible: Boolean,
    onSurfaceReady: () -> Unit,
    onSurfaceGone: () -> Unit,
    onSurfaceView: (SurfaceView?) -> Unit,
) {
    val aspect = svc.videoAspect.collectOr(16f / 9f)
    var hintUntil by remember { mutableLongStateOf(SystemClock.elapsedRealtime() + 3000) }
    var backArmedUntil by remember { mutableLongStateOf(0L) }
    var now by remember { mutableLongStateOf(SystemClock.elapsedRealtime()) }
    LaunchedEffect(Unit) { while (true) { now = SystemClock.elapsedRealtime(); delay(250) } }

    BackHandler {
        val t = SystemClock.elapsedRealtime()
        if (t < backArmedUntil) {
            svc.releaseVisualSessionSync()
            onFinish()
        } else {
            backArmedUntil = t + 2500
        }
    }

    Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
        if (surfaceVisible) {
            VideoSurfaceView(
                onSurfaceAvailable = {
                    svc.setVideoSurface(it)
                    onSurfaceReady()
                },
                onSurfaceDestroyed = {
                    svc.clearVideoSurface(it)
                    onSurfaceGone()
                },
                aspectRatio = aspect,
                onSurfaceView = onSurfaceView,
            )
        }
        AnimatedVisibility(now < hintUntil, enter = fadeIn(), exit = fadeOut(), modifier = Modifier.align(Alignment.TopStart)) {
            MirrorBadge()
        }
        BackHint(visible = now < backArmedUntil)
    }
}

@Composable
internal fun MirrorBadge() {
    Row(
        Modifier.padding(32.dp).clip(RoundedCornerShape(12.dp)).background(Tv.Scrim).padding(horizontal = 16.dp, vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Icon(Icons.Rounded.Cast, contentDescription = null, tint = Tv.Accent, modifier = Modifier.size(20.dp))
        Spacer(Modifier.width(10.dp))
        Text(stringResource(R.string.lc_player_mirroring), style = Tv.Label)
    }
}

@Composable
internal fun BoxScope.BackHint(visible: Boolean) {
    AnimatedVisibility(visible, enter = fadeIn(), exit = fadeOut(), modifier = Modifier.align(Alignment.BottomCenter)) {
        Box(
            Modifier.padding(bottom = 40.dp).clip(RoundedCornerShape(50)).background(Tv.Scrim).padding(horizontal = 22.dp, vertical = 12.dp)
        ) { Text(stringResource(R.string.lc_player_back_again), style = Tv.Label) }
    }
}

// ------------------------------------------------------------------------------------ music

@Composable
private fun MusicView(svc: AirPlayService, onFinish: () -> Unit) {
    val track = svc.trackInfo.collectOr(TrackInfo())
    val duration = svc.durationMs.collectOr(0L)
    val playing = svc.playing.collectOr(true)
    val position by produceState(0L, svc) { while (true) { value = svc.currentPositionMs(); delay(500) } }
    var backArmedUntil by remember { mutableLongStateOf(0L) }
    var now by remember { mutableLongStateOf(SystemClock.elapsedRealtime()) }
    val focus = remember { FocusRequester() }
    LaunchedEffect(Unit) { while (true) { now = SystemClock.elapsedRealtime(); delay(250) } }

    BackHandler {
        val t = SystemClock.elapsedRealtime()
        if (t < backArmedUntil) { svc.disconnectClients(); onFinish() } else backArmedUntil = t + 2500
    }

    Box(
        Modifier
            .fillMaxSize()
            .focusRequester(focus)
            .focusable()
            .onPreviewKeyEvent { event ->
                if (event.type != KeyEventType.KeyDown || event.nativeKeyEvent.repeatCount > 0) return@onPreviewKeyEvent false
                when (event.nativeKeyEvent.keyCode) {
                    KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_ENTER, KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE -> { svc.togglePlayPause(); true }
                    KeyEvent.KEYCODE_DPAD_RIGHT, KeyEvent.KEYCODE_MEDIA_NEXT -> { svc.dacpController?.nextItem(); true }
                    KeyEvent.KEYCODE_DPAD_LEFT, KeyEvent.KEYCODE_MEDIA_PREVIOUS -> { svc.dacpController?.prevItem(); true }
                    else -> false
                }
            },
    ) {
        MusicContent(track, position, duration, playing, backHint = now < backArmedUntil)
    }
    LaunchedEffect(Unit) { runCatching { focus.requestFocus() } }
}

@Composable
internal fun MusicContent(track: TrackInfo, position: Long, duration: Long, playing: Boolean, backHint: Boolean) {
    Box(
        Modifier.fillMaxSize().background(Brush.verticalGradient(listOf(Tv.BackgroundTop, Tv.Background))),
        contentAlignment = Alignment.Center,
    ) {
        Row(Modifier.padding(horizontal = 80.dp), verticalAlignment = Alignment.CenterVertically) {
            Box(
                Modifier.size(260.dp).clip(RoundedCornerShape(24.dp)).background(Tv.SurfaceRaised),
                contentAlignment = Alignment.Center,
            ) {
                val art = track.coverArt
                if (art != null) {
                    Image(art.asImageBitmap(), contentDescription = null, contentScale = ContentScale.Crop, modifier = Modifier.fillMaxSize())
                } else {
                    Icon(Icons.Rounded.MusicNote, contentDescription = null, tint = Tv.TextTertiary, modifier = Modifier.size(96.dp))
                }
            }
            Spacer(Modifier.width(48.dp))
            Column(Modifier.widthIn(max = 560.dp)) {
                Text(stringResource(R.string.lc_player_music), style = Tv.Caption.copy(color = Tv.Accent))
                Spacer(Modifier.height(10.dp))
                Text(track.title.ifEmpty { " " }, style = Tv.Display.copy(fontSize = 36.sp), maxLines = 2, overflow = TextOverflow.Ellipsis)
                Spacer(Modifier.height(8.dp))
                Text(listOf(track.artist, track.album).filter { it.isNotEmpty() }.joinToString(" · "), style = Tv.Body, maxLines = 1, overflow = TextOverflow.Ellipsis)
                Spacer(Modifier.height(28.dp))
                if (duration > 0) {
                    ProgressLine(position.toFloat() / duration)
                    Spacer(Modifier.height(10.dp))
                    Row {
                        Text(formatTime(position), style = Tv.Caption)
                        Spacer(Modifier.weight(1f))
                        Text(formatTime(duration), style = Tv.Caption)
                    }
                }
                Spacer(Modifier.height(18.dp))
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Icon(if (playing) Icons.Rounded.Pause else Icons.Rounded.PlayArrow, contentDescription = null, tint = Tv.TextSecondary, modifier = Modifier.size(22.dp))
                    Spacer(Modifier.width(14.dp))
                    KeyHints(
                        listOf(
                            stringResource(R.string.lc_key_ok) to stringResource(R.string.lc_key_pause),
                            KEY_LEFT_RIGHT to stringResource(R.string.lc_key_tracks),
                            stringResource(R.string.lc_key_back_twice) to stringResource(R.string.lc_key_disconnect),
                        )
                    )
                }
            }
        }
        BackHint(visible = backHint)
    }
}

// ------------------------------------------------------------------------------------ pin / waiting

@Composable
internal fun PinView(pin: String) {
    Column(horizontalAlignment = Alignment.CenterHorizontally) {
        Text("AirPlay", style = Tv.Caption.copy(color = Tv.Accent))
        Spacer(Modifier.height(18.dp))
        Text(pin.toCharArray().joinToString("  "), style = Tv.Display.copy(fontSize = 96.sp, fontWeight = FontWeight.Bold, letterSpacing = 4.sp))
        Spacer(Modifier.height(18.dp))
        Text(stringResource(R.string.lc_player_pin), style = Tv.Body)
    }
}

@Composable
internal fun Waiting(text: String) {
    Column(horizontalAlignment = Alignment.CenterHorizontally) {
        CircularProgressIndicator(color = Tv.Accent, strokeWidth = 4.dp, modifier = Modifier.size(48.dp))
        Spacer(Modifier.height(20.dp))
        Text(text, style = Tv.Body)
    }
}

private fun formatTime(ms: Long): String {
    val total = (ms / 1000).coerceAtLeast(0)
    val h = total / 3600
    val m = total / 60 % 60
    val s = total % 60
    return if (h > 0) "%d:%02d:%02d".format(h, m, s) else "%02d:%02d".format(m, s)
}
