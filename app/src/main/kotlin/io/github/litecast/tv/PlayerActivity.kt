/*
 * Copyright (C) 2026 LiteCast contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */

package io.github.litecast.tv

import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.os.PowerManager
import android.os.SystemClock
import android.view.KeyEvent
import android.view.Surface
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
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shadow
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
import io.github.jqssun.airplay.service.CastMode as Mode
import io.github.jqssun.airplay.service.Preparation
import io.github.jqssun.airplay.renderer.MediaTrackItem
import io.github.jqssun.airplay.renderer.SubtitleCue
import io.github.jqssun.airplay.renderer.VideoTracksState
import io.github.jqssun.airplay.service.AirPlayService
import io.github.jqssun.airplay.service.VideoPlaybackInfo
import io.github.jqssun.airplay.ui.VideoSurfaceView
import io.github.litecast.diagnostics.Diagnostics
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import java.util.Locale
import kotlin.math.abs
import kotlin.math.round

/**
 * Full-screen player that the service pops up for a real session (mirroring, a pushed video,
 * AirPlay music or a PIN prompt) and that closes itself shortly after the session ends.
 */
class PlayerActivity : ComponentActivity() {
    private val binding = ServiceBinding(this)
    private val playerOwner = Any()
    private val pin = mutableStateOf<String?>(null)
    private val pinCallback: (String?) -> Unit = { value -> runOnUiThread { pin.value = value } }
    private val surfaceVisible = mutableStateOf(true)
    private var activeSurfaceView: SurfaceView? = null
    private var visualReleased = false
    private var userLeaving = false
    private var boundMirrorSessionId = 0L
    private var boundVideoSeq = 0L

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
            val sid = svc.mirrorSessionId.value
            boundMirrorSessionId = sid
            boundVideoSeq = svc.videoPlaySeq.value
            if (lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)) {
                svc.onPlayerResumed(playerOwner)
                svc.onPlayerWindowFocusChanged(playerOwner, hasWindowFocus())
            }
        }
        setContent {
            LiteCastTheme {
                PlayerScreen(
                    svc = binding.service.value,
                    pin = pin.value,
                    surfaceVisible = surfaceVisible.value,
                    onSurfaceReady = { surface -> binding.service.value?.onPlayerSurfaceAvailable(playerOwner, surface) },
                    onSurfaceGone = { surface -> binding.service.value?.onPlayerSurfaceDestroyed(playerOwner, surface) },
                    onPlaybackSurfaceReady = { surface -> binding.service.value?.onPlayerPlaybackSurfaceAvailable(playerOwner, surface) },
                    onPlaybackSurfaceGone = { surface -> binding.service.value?.onPlayerPlaybackSurfaceDestroyed(playerOwner, surface) },
                    onSurfaceView = { activeSurfaceView = it },
                    onSessionBound = { sid, seq ->
                        if (!isFinishing) {
                            boundMirrorSessionId = sid
                            boundVideoSeq = seq
                        }
                    },
                    onFinishReason = ::finishWithReason,
                    onFinish = { finishWithReason("compose") },
                )
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        userLeaving = false
        visualReleased = false
        surfaceVisible.value = true
        Diagnostics.appendAirPlay("player.new-intent sid=$boundMirrorSessionId")
    }

    override fun onStart() {
        super.onStart()
        binding.bind()
    }

    override fun onResume() {
        super.onResume()
        visualReleased = false
        userLeaving = false
        surfaceVisible.value = true
        binding.service.value?.let { svc ->
            val sid = svc.mirrorSessionId.value
            boundMirrorSessionId = sid
            boundVideoSeq = svc.videoPlaySeq.value
            svc.onPlayerResumed(playerOwner)
            svc.onPlayerWindowFocusChanged(playerOwner, hasWindowFocus())
        }
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        binding.service.value?.onPlayerWindowFocusChanged(playerOwner, hasFocus)
    }

    override fun onUserLeaveHint() {
        super.onUserLeaveHint()
        userLeaving = true
        releaseVisualSessionIfNeeded(reason = "user_leave")
    }

    override fun onPause() {
        val interactive = isScreenInteractive()
        val releaseNow = !visualReleased &&
            shouldReleaseVisualOnPause(isFinishing, isChangingConfigurations, interactive)
        val action = when {
            visualReleased -> "already_released"
            isChangingConfigurations -> "config_change"
            releaseNow && isFinishing -> "release_finishing"
            releaseNow -> "release_screen_off"
            else -> "defer_transient"
        }
        Diagnostics.appendAirPlay(
            "player.pause isFinishing=$isFinishing userLeaving=$userLeaving " +
                "changingConfig=$isChangingConfigurations interactive=$interactive " +
                "sid=$boundMirrorSessionId action=$action"
        )
        binding.service.value?.onPlayerPaused(playerOwner)
        if (releaseNow) {
            releaseVisualSessionIfNeeded(reason = if (isFinishing) "pause_finishing" else "pause_screen_off")
        }
        super.onPause()
    }

    override fun onStop() {
        if (!visualReleased && !isChangingConfigurations) {
            releaseVisualSessionIfNeeded(reason = "stop")
        }
        binding.service.value?.let {
            it.onPlayerStopped(playerOwner)
            if (it.pinCallback === pinCallback) it.pinCallback = null
        }
        binding.unbind()
        super.onStop()
    }

    private fun isScreenInteractive(): Boolean = runCatching {
        (getSystemService(Context.POWER_SERVICE) as? PowerManager)?.isInteractive ?: true
    }.getOrDefault(true)

    private fun finishWithReason(reason: String) {
        if (reason == "idle_timeout") {
            val svc = binding.service.value ?: return
            if (!svc.canFinishIdle()) return
            // onPause of this idle Activity must not release a new cast started after finish().
            visualReleased = true
        }
        activeSurfaceView?.visibility = View.GONE
        activeSurfaceView = null
        surfaceVisible.value = false
        Diagnostics.appendAirPlay("player.finish isFinishing=$isFinishing reason=$reason sid=$boundMirrorSessionId")
        binding.service.value?.let {
            // A new cast can arrive before Android delivers the final onPause.
            if (visualReleased) it.onPlayerStopped(playerOwner) else it.onPlayerPaused(playerOwner)
            it.traceStage("player.finish")
        }
        if (!isFinishing) finish()
    }

    private fun releaseVisualSessionIfNeeded(reason: String) {
        if (visualReleased) return
        val svc = binding.service.value ?: return
        if (!svc.isCurrentPlayer(playerOwner)) return
        // Pure AirPlay MUSIC is allowed to continue in the background until permanent AUDIOFOCUS_LOSS.
        val activeSid = svc.mirrorSessionId.value
        val expectedSid = boundMirrorSessionId.takeIf { it != 0L }
        val mirrorOwned = svc.mirroringActive.value && activeSid == expectedSid
        val videoActive = svc.videoPlaybackActive.value && svc.videoPlaySeq.value == boundVideoSeq
        if (svc.videoPlaybackActive.value && !videoActive) return
        val preparing = svc.preparingVisualSession() && svc.videoPlaySeq.value == boundVideoSeq
        if (!mirrorOwned && !videoActive && !preparing) return
        visualReleased = true
        svc.releaseVisualSessionSync(
            expectedMirrorSessionId = if (mirrorOwned) expectedSid else null,
            reason = reason,
        )
        activeSurfaceView?.visibility = View.GONE
        activeSurfaceView = null
        surfaceVisible.value = false
        finishWithReason(reason)
    }
}

internal fun shouldReleaseVisualOnPause(
    isFinishing: Boolean,
    isChangingConfigurations: Boolean,
    isInteractive: Boolean,
): Boolean = !isChangingConfigurations && (isFinishing || !isInteractive)

@Composable
internal fun AirPlayService?.collectCastMode(): Mode {
    val receiver = this ?: return Mode.IDLE
    return key(receiver) { receiver.castModes.collectAsState(receiver.currentCastMode()).value }
}

@Composable
internal fun PlayerScreen(
    svc: AirPlayService?,
    pin: String?,
    surfaceVisible: Boolean = true,
    onSurfaceReady: (Surface) -> Unit = {},
    onSurfaceGone: (Surface) -> Unit = {},
    onPlaybackSurfaceReady: (Surface) -> Unit = {},
    onPlaybackSurfaceGone: (Surface) -> Unit = {},
    onSurfaceView: (SurfaceView?) -> Unit = {},
    onSessionBound: (Long, Long) -> Unit = { _, _ -> },
    onFinishReason: ((String) -> Unit)? = null,
    onFinish: () -> Unit,
) {
    // An unbound/replaced receiver owns a different session, including remembered
    // playback, pending polls, surfaces and seek state.
    key(svc) {
        PlayerSession(
            svc = svc,
            pin = pin,
            onFinish = { reason -> onFinishReason?.invoke(reason) ?: onFinish() },
            surfaceVisible = surfaceVisible,
            onSurfaceReady = onSurfaceReady,
            onSurfaceGone = onSurfaceGone,
            onPlaybackSurfaceReady = onPlaybackSurfaceReady,
            onPlaybackSurfaceGone = onPlaybackSurfaceGone,
            onSurfaceView = onSurfaceView,
            onSessionBound = onSessionBound,
        )
    }
}

@Composable
private fun PlayerSession(
    svc: AirPlayService?,
    pin: String?,
    onFinish: (String) -> Unit,
    surfaceVisible: Boolean,
    onSurfaceReady: (Surface) -> Unit,
    onSurfaceGone: (Surface) -> Unit,
    onPlaybackSurfaceReady: (Surface) -> Unit,
    onPlaybackSurfaceGone: (Surface) -> Unit,
    onSurfaceView: (SurfaceView?) -> Unit,
    onSessionBound: (Long, Long) -> Unit,
) {
    val cast = svc.collectCastMode()
    val phase = svc?.preparation.collectOr(Preparation.NONE)
    val sid = svc?.mirrorSessionId.collectOr(0L)
    val seq = svc?.videoPlaySeq.collectOr(0L)
    val mode = if (pin != null && svc != null) Mode.PIN else cast
    LaunchedEffect(sid, seq) { onSessionBound(sid, seq) }
    LaunchedEffect(mode, phase, sid, seq) {
        if (svc != null) Diagnostics.appendAirPlay("player.mode selected=$mode reason=${svc.sessionSummary()}")
    }

    // Only IDLE gets the short dismissal delay. Preparing and first-frame deadlines belong to
    // the service, so an Activity rebind cannot restart them. Recheck before committing to finish.
    val openedAt = remember { SystemClock.elapsedRealtime() }
    LaunchedEffect(mode, svc, sid, seq) {
        if (mode != Mode.IDLE || svc == null) return@LaunchedEffect
        delay(if (SystemClock.elapsedRealtime() - openedAt < 4000) 4000 else 1500)
        // A queued announcement may be retired before Compose observes a mode change.
        // A real cast changes the key and cancels this effect.
        while (!svc.canFinishIdle()) delay(250)
        Diagnostics.appendAirPlay("player.idle_timeout ${svc.sessionSummary()}")
        onFinish("idle_timeout")
    }

    Box(Modifier.fillMaxSize().background(Color.Black).testTag("player-${mode.name}"), contentAlignment = Alignment.Center) {
        val receiver = svc ?: return@Box
        when (mode) {
            Mode.PIN -> PinView(pin.orEmpty())
            Mode.VIDEO -> VideoView(receiver, { onFinish("video_exit") }, surfaceVisible, onPlaybackSurfaceReady, onPlaybackSurfaceGone, onSurfaceView)
            Mode.MIRROR -> MirrorView(receiver, { onFinish("back_mirror") }, surfaceVisible, onSurfaceReady, onSurfaceGone, onSurfaceView)
            Mode.MUSIC -> AirPlayMusic(receiver) { onFinish("back_music") }
            Mode.POLL, Mode.PREPARING -> Waiting(stringResource(R.string.lc_player_preparing))
            Mode.ERROR -> receiver.airPlayFailure.collectOr(null)?.let { ErrorCard(it, fatal = true) }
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
    onPlaybackSurfaceReady: (Surface) -> Unit,
    onPlaybackSurfaceGone: (Surface) -> Unit,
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
    val dlnaMusic = source == AirPlayService.VideoSource.DLNA && tracks.audioOnly && error == null

    var overlayUntil by remember { mutableLongStateOf(0L) }
    var speedHudUntil by remember { mutableLongStateOf(0L) }
    var now by remember { mutableLongStateOf(SystemClock.elapsedRealtime()) }
    var seekTarget by remember { mutableStateOf<Long?>(null) }
    var lastSeekAt by remember { mutableLongStateOf(0L) }
    var trackMenuOpen by remember { mutableStateOf(false) }
    var suppressDownKeyUp by remember { mutableStateOf(false) }
    var suppressMenuKeyUp by remember { mutableStateOf(false) }
    var speedCommittedAt by remember { mutableLongStateOf(0L) }
    val latestInfo = rememberUpdatedState(info)
    val scope = rememberCoroutineScope()
    val focus = remember { FocusRequester() }
    val speedController = remember(svc, scope) {
        SpeedUpKeyController(
            scope = scope,
            clock = SystemClock::elapsedRealtime,
            currentSpeed = { latestInfo.value.speed },
            onHudShow = { _, hudUntil ->
                overlayUntil = 0L
                speedHudUntil = hudUntil
            },
            onCommitSpeed = { target, committedAt ->
                speedCommittedAt = committedAt
                svc.setVideoSpeed(target)
            },
        )
    }

    fun dismissSpeedHud() {
        speedHudUntil = 0L
        speedController.cancelPress()
    }
    fun resetSpeedControls() {
        speedHudUntil = 0L
        speedController.reset()
    }
    fun showOverlay(ms: Long = 4000) {
        dismissSpeedHud()
        overlayUntil = SystemClock.elapsedRealtime() + ms
    }
    LaunchedEffect(sequence) {
        resetSpeedControls()
        showOverlay(5000)
        seekTarget = null
        trackMenuOpen = false
    }
    LaunchedEffect(tracks.hasSelectableMenu, error) {
        if (!tracks.hasSelectableMenu || error != null) trackMenuOpen = false
    }
    LaunchedEffect(info.live, error) {
        if (info.live || error != null) resetSpeedControls()
    }
    LaunchedEffect(Unit) {
        while (true) {
            now = SystemClock.elapsedRealtime()
            if (seekTarget != null && now - lastSeekAt > 1200) seekTarget = null
            val targetSpeed = speedController.pendingSpeed
            if (targetSpeed != null && !speedController.isDebounceActive &&
                (abs(latestInfo.value.speed - targetSpeed) < 0.01f || now - speedCommittedAt > 600)
            ) {
                speedController.clearPending()
            }
            delay(200)
        }
    }
    val displayedSpeed = speedController.pendingSpeed ?: info.speed
    val speedHudVisible = !trackMenuOpen && !info.live && error == null && now < speedHudUntil
    val overlayVisible = !trackMenuOpen && !speedHudVisible && (now < overlayUntil || !info.playing || error != null || seekTarget != null)

    BackHandler {
        when {
            dlnaMusic -> onFinish()
            trackMenuOpen -> trackMenuOpen = false
            overlayVisible && info.playing && error == null -> overlayUntil = 0L
            else -> {
                resetSpeedControls()
                svc.stopVideoPlayback()
                onFinish()
            }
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
                if (dlnaMusic) return@onPreviewKeyEvent false
                val native = event.nativeKeyEvent
                if (event.type == KeyEventType.KeyUp) {
                    when (native.keyCode) {
                        KeyEvent.KEYCODE_DPAD_UP -> {
                            val allowShortPress = !trackMenuOpen && !info.live && error == null
                            if (speedController.onKeyUp(allowShortPress = allowShortPress)) {
                                return@onPreviewKeyEvent true
                            }
                        }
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
                    KeyEvent.KEYCODE_MEDIA_STOP -> { resetSpeedControls(); svc.stopVideoPlayback(); onFinish(); true }
                    KeyEvent.KEYCODE_DPAD_DOWN, KeyEvent.KEYCODE_MENU -> {
                        if (tracks.hasSelectableMenu && error == null) {
                            if (native.repeatCount == 0) {
                                dismissSpeedHud()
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
                    KeyEvent.KEYCODE_DPAD_UP -> {
                        if (info.live || error != null) {
                            showOverlay()
                        } else {
                            speedController.onKeyDown(native.repeatCount)
                        }
                        true
                    }
                    KeyEvent.KEYCODE_INFO -> { showOverlay(); true }
                    else -> false
                }
            },
        contentAlignment = Alignment.Center,
    ) {
        if (surfaceVisible) {
            VideoSurfaceView(
                onSurfaceAvailable = onPlaybackSurfaceReady,
                onSurfaceDestroyed = onPlaybackSurfaceGone,
                aspectRatio = aspect,
                onSurfaceView = onSurfaceView,
            )
        }

        // Audio-only DLNA uses the same underlying Surface and its original lifecycle.
        if (dlnaMusic) {
            key(sequence) { DlnaMusic(svc, title, info, onFinish) }
            return@Box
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
                speed = displayedSpeed,
            )
        }

        AnimatedVisibility(
            visible = speedHudVisible,
            enter = fadeIn(),
            exit = fadeOut(),
            modifier = Modifier
                .align(Alignment.TopCenter)
                .padding(top = 32.dp, start = 48.dp, end = 48.dp),
        ) {
            SpeedHudOverlay(currentSpeed = displayedSpeed)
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

internal val VIDEO_SPEED_STEPS = listOf(1.0f, 1.25f, 1.5f, 2.0f, 3.0f, 0.25f, 0.5f)
private val VIDEO_SPEED_STEPS_SORTED = VIDEO_SPEED_STEPS.sorted()
private const val SPEED_FAST_GROUP_END = 3.0f
internal const val SPEED_DEBOUNCE_MS = 150L
internal const val SPEED_LONG_PRESS_MS = 450L
internal const val SPEED_HUD_DURATION_MS = 2000L
private const val KEY_UP = "↑"

internal class SpeedUpKeyController(
    private val scope: CoroutineScope,
    private val clock: () -> Long,
    private val currentSpeed: () -> Float,
    private val onHudShow: (speed: Float, hudUntilMs: Long) -> Unit,
    private val onCommitSpeed: (speed: Float, committedAtMs: Long) -> Unit,
) {
    var pendingSpeed by mutableStateOf<Float?>(null)
        private set
    private var pressActive = false
    private var longPressFired = false
    private var longPressJob: Job? = null
    private var debounceJob: Job? = null

    val isDebounceActive: Boolean
        get() = debounceJob?.isActive == true

    fun onKeyDown(repeatCount: Int) {
        if (repeatCount != 0) return
        pressActive = true
        longPressFired = false
        longPressJob?.cancel()
        longPressJob = scope.launch {
            delay(SPEED_LONG_PRESS_MS)
            longPressFired = true
            longPressJob = null
            debounceJob?.cancel()
            debounceJob = null
            val now = clock()
            pendingSpeed = 1.0f
            onCommitSpeed(1.0f, now)
            onHudShow(1.0f, now + SPEED_HUD_DURATION_MS)
        }
    }

    fun onKeyUp(allowShortPress: Boolean = true): Boolean {
        longPressJob?.cancel()
        longPressJob = null
        if (!pressActive) return false
        val wasLongPress = longPressFired
        pressActive = false
        longPressFired = false
        if (!wasLongPress && allowShortPress) {
            val next = nextVideoSpeed(pendingSpeed ?: currentSpeed())
            val now = clock()
            pendingSpeed = next
            onHudShow(next, now + SPEED_HUD_DURATION_MS)
            debounceJob?.cancel()
            debounceJob = scope.launch {
                delay(SPEED_DEBOUNCE_MS)
                debounceJob = null
                onCommitSpeed(next, clock())
            }
        }
        return true
    }

    fun clearPending() {
        pendingSpeed = null
    }

    fun cancelPress() {
        longPressJob?.cancel()
        longPressJob = null
        pressActive = false
        longPressFired = false
    }

    fun reset() {
        cancelPress()
        debounceJob?.cancel()
        debounceJob = null
        pendingSpeed = null
    }
}

internal fun isNormalSpeed(speed: Float): Boolean = abs(speed - 1.0f) < 0.01f

internal fun nextVideoSpeed(current: Float): Float {
    val exactIndex = VIDEO_SPEED_STEPS.indexOfFirst { abs(it - current) < 0.01f }
    if (exactIndex >= 0) return VIDEO_SPEED_STEPS[(exactIndex + 1) % VIDEO_SPEED_STEPS.size]
    return VIDEO_SPEED_STEPS_SORTED.firstOrNull { it > current + 0.01f } ?: VIDEO_SPEED_STEPS_SORTED.first()
}

internal fun formatSpeed(speed: Float): String {
    val hundredths = round(speed * 100f).toInt()
    val number = if (hundredths % 10 == 0) {
        String.format(Locale.US, "%.1f", hundredths / 100f)
    } else {
        String.format(Locale.US, "%.2f", hundredths / 100f)
    }
    return "${number}x"
}

@Composable
internal fun SpeedHudOverlay(currentSpeed: Float, modifier: Modifier = Modifier) {
    Column(
        modifier = modifier.testTag("speed-hud"),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Row(
            modifier = Modifier
                .clip(RoundedCornerShape(50))
                .background(Color(0xE6151A22))
                .border(1.dp, Tv.Stroke, RoundedCornerShape(50))
                .padding(horizontal = 7.dp, vertical = 5.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(3.dp),
        ) {
            VIDEO_SPEED_STEPS.forEach { step ->
                val active = abs(step - currentSpeed) < 0.01f
                Box(
                    modifier = Modifier
                        .widthIn(min = 58.dp)
                        .height(32.dp)
                        .clip(RoundedCornerShape(50))
                        .then(
                            if (active) {
                                Modifier
                                    .background(Color(0x2B67C7A1))
                                    .border(1.dp, Color(0x6B67C7A1), RoundedCornerShape(50))
                            } else {
                                Modifier
                            }
                        )
                        .padding(horizontal = 12.dp),
                    contentAlignment = Alignment.Center,
                ) {
                    Text(
                        text = formatSpeed(step),
                        style = if (active) {
                            Tv.Label.copy(
                                color = Tv.Accent,
                                fontWeight = FontWeight.SemiBold,
                                fontFeatureSettings = "tnum",
                            )
                        } else {
                            Tv.Caption.copy(
                                color = Color(0xFF9CA7B2),
                                fontWeight = FontWeight.Medium,
                                fontFeatureSettings = "tnum",
                            )
                        },
                    )
                }
                if (step == SPEED_FAST_GROUP_END) {
                    Box(
                        Modifier
                            .padding(horizontal = 3.dp)
                            .width(1.dp)
                            .height(14.dp)
                            .background(Color(0x21FFFFFF))
                    )
                }
            }
        }
        Spacer(Modifier.height(8.dp))
        Text(
            text = stringResource(R.string.lc_speed_hud_hint),
            style = Tv.Caption.copy(
                fontSize = 13.sp,
                color = Tv.TextSecondary,
                shadow = Shadow(
                    color = Color(0xE6000000),
                    offset = Offset(0f, 1f),
                    blurRadius = 6f,
                ),
            ),
        )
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
    speed: Float = info.speed,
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
                if (!info.live && !isNormalSpeed(speed)) {
                    Spacer(Modifier.width(8.dp))
                    SpeedChip(formatSpeed(speed))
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
                    if (!info.live) KEY_UP to stringResource(R.string.lc_key_speed) else null,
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
private fun SpeedChip(text: String) {
    val shape = RoundedCornerShape(8.dp)
    Box(
        Modifier
            .clip(shape)
            .background(Color(0x2467C7A1))
            .border(1.dp, Color(0x6B67C7A1), shape)
            .padding(horizontal = 10.dp, vertical = 4.dp)
    ) {
        Text(
            text,
            style = Tv.Caption.copy(
                color = Tv.Accent,
                fontWeight = FontWeight.SemiBold,
                fontFeatureSettings = "tnum",
            ),
        )
    }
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
    onSurfaceReady: (Surface) -> Unit,
    onSurfaceGone: (Surface) -> Unit,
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
            svc.releaseVisualSessionSync(
                expectedMirrorSessionId = svc.mirrorSessionId.value.takeIf { it != 0L },
                reason = "back_mirror",
            )
            onFinish()
        } else {
            backArmedUntil = t + 2500
        }
    }

    Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
        if (surfaceVisible) {
            VideoSurfaceView(
                onSurfaceAvailable = onSurfaceReady,
                onSurfaceDestroyed = onSurfaceGone,
                aspectRatio = aspect,
                onSurfaceView = onSurfaceView,
            )
        }
        if (svc.preparation.collectOr(Preparation.NONE) == Preparation.MIRROR_FRAME) {
            Waiting(stringResource(R.string.lc_player_preparing))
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

internal fun formatTime(ms: Long): String {
    val total = (ms / 1000).coerceAtLeast(0)
    val h = total / 3600
    val m = total / 60 % 60
    val s = total % 60
    return if (h > 0) "%d:%02d:%02d".format(h, m, s) else "%02d:%02d".format(m, s)
}
