package io.github.jqssun.airplay.service

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.SharedPreferences
import android.content.pm.ServiceInfo
import android.content.res.Configuration
import android.graphics.BitmapFactory
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.net.ConnectivityManager
import android.net.LinkProperties
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.os.Binder
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import android.os.SystemClock
import android.support.v4.media.MediaMetadataCompat
import android.support.v4.media.session.MediaSessionCompat
import android.support.v4.media.session.PlaybackStateCompat
import android.util.Log
import android.view.Surface
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import androidx.core.os.ConfigurationCompat
import androidx.lifecycle.LifecycleService
import androidx.lifecycle.lifecycleScope
import androidx.media.app.NotificationCompat as MediaNotificationCompat
import io.github.jqssun.airplay.Prefs
import io.github.jqssun.airplay.R
import io.github.jqssun.airplay.changes
import io.github.jqssun.airplay.get
import io.github.jqssun.airplay.hasLocalNetwork
import io.github.jqssun.airplay.observe
import io.github.jqssun.airplay.realDisplaySize
import io.github.jqssun.airplay.audio.DacpController
import io.github.jqssun.airplay.audio.DacpPlayer
import io.github.jqssun.airplay.audio.DmapParser
import io.github.jqssun.airplay.audio.TrackInfo
import io.github.jqssun.airplay.audio.VolumeBroadcast
import io.github.jqssun.airplay.bridge.LogListener
import io.github.jqssun.airplay.bridge.NativeBridge
import io.github.jqssun.airplay.bridge.RaopCallbackHandler
import io.github.jqssun.airplay.discovery.AirPlayDiscoveryState
import io.github.jqssun.airplay.discovery.AirPlayIdentity
import io.github.jqssun.airplay.discovery.AirPlayMdnsTracker
import io.github.jqssun.airplay.discovery.MdnsService
import io.github.jqssun.airplay.discovery.NsdServiceManager
import io.github.jqssun.airplay.discovery.UsbMdnsAdvertiser
import io.github.jqssun.airplay.download.VideoDownloader
import io.github.jqssun.airplay.renderer.AirPlayVideoPlayer
import io.github.jqssun.airplay.renderer.PlayOptions
import io.github.jqssun.airplay.renderer.AudioRenderer
import io.github.jqssun.airplay.renderer.SubtitleCue
import io.github.jqssun.airplay.renderer.VideoRenderer
import io.github.jqssun.airplay.renderer.VideoTracksState
import io.github.jqssun.airplay.ui.isTvDevice
import io.github.litecast.net.LanProxyBypass
import io.github.jqssun.airplay.viewmodel.DebugInfo
import io.github.litecast.LiteCast
import io.github.litecast.diagnostics.DiagnosticProtocol
import io.github.litecast.diagnostics.Diagnostics
import io.github.litecast.diagnostics.LanIpSelector
import io.github.litecast.dlna.AvTransport
import io.github.litecast.dlna.DlnaRenderer
import io.github.litecast.dlna.MediaProbe
import androidx.media3.common.PlaybackException
import androidx.media3.common.MediaMetadata
import androidx.media3.datasource.HttpDataSource
import java.util.IdentityHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import kotlin.math.abs
import kotlin.math.pow
import kotlin.math.roundToInt
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.updateAndGet
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.debounce
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.launch

data class VideoPlaybackInfo(
    val positionMs: Long = 0,
    val durationMs: Long = 0,
    val playing: Boolean = true,
    val speed: Float = 1f,
    val skipSilence: Boolean = false,
    val buffering: Boolean = false,
    // LiteCast: the TV player hides the time bar for live streams and only seeks where it can
    val live: Boolean = false,
    val seekable: Boolean = true,
)

open class AirPlayService : LifecycleService(), RaopCallbackHandler, LogListener {

    private var nativeHandle = 0L
    private var nsdManager: NsdServiceManager? = null
    private var usbAdvertiser: UsbMdnsAdvertiser? = null
    private var wakeLock: PowerManager.WakeLock? = null
    private var foregroundStarted = false
    private var lastOrientation = Configuration.ORIENTATION_UNDEFINED

    val videoRenderer = VideoRenderer(this)
    val audioRenderer = AudioRenderer()
    private val audioManager by lazy { getSystemService(Context.AUDIO_SERVICE) as AudioManager }
    val airPlayVideoPlayer by lazy { AirPlayVideoPlayer(this) }
    val videoDownloader by lazy { VideoDownloader(this) }

    // hls urls point at the native httpd, valid only while the session lives
    private val _videoLocation = MutableStateFlow<String?>(null)
    val videoLocation = _videoLocation.asStateFlow()

    // LiteCast: the shared URL player serves both AirPlay video and DLNA
    enum class VideoSource { AIRPLAY, DLNA }
    private val _videoSource = MutableStateFlow(VideoSource.AIRPLAY)
    val videoSource = _videoSource.asStateFlow()
    private val _videoError = MutableStateFlow<String?>(null)
    val videoError = _videoError.asStateFlow()
    // true: playback gave up (message lingers, then the player closes); false: retrying / probing
    private val _videoErrorFatal = MutableStateFlow(false)
    val videoErrorFatal = _videoErrorFatal.asStateFlow()
    private val _dlnaStatus = MutableStateFlow(DlnaRenderer.Status.STOPPED)
    val dlnaStatus = _dlnaStatus.asStateFlow()
    private val _serverPort = MutableStateFlow(0)
    val serverPort = _serverPort.asStateFlow()
    private var dlnaRenderer: DlnaRenderer? = null
    val isReceiverActive: Boolean
        get() = _serverState.value == ServerState.RUNNING || dlnaRenderer != null
    private var _dlnaUri = ""
    private var _dlnaTitle = ""
    private var _dlnaMime = ""
    private var _dlnaSpeed = 1f
    private var _dlnaRetries = 0
    private var _dlnaProbed = false
    private var _dlnaPlayingSince = 0L
    private val _dlnaProbe = Executors.newSingleThreadExecutor()
    private val _dlnaRetry = Runnable { _retryDlna() }
    private val _dlnaFailEnd = Runnable { _endVideoPlayback("DLNA playback failed") }
    // LiteCast: say why a video doesn't start instead of spinning forever
    private val _airplayFailEnd = Runnable { _airPlayFailure.value = null }
    @Volatile private var _videoEverReady = false
    private val _slowStart = Runnable {
        if (_videoPlaybackActive.value && !_videoEverReady && _videoError.value == null) {
            _videoErrorFatal.value = false
            _videoError.value = getString(R.string.lc_error_slow_start)
            if (_isDlnaActive()) Diagnostics.appendDlna("DLNA slow start after ${SLOW_START_MS / 1000}s")
            log("Video still not ready after ${SLOW_START_MS / 1000}s")
        }
    }

    private val prefs: SharedPreferences by lazy {
        getSharedPreferences(Prefs.NAME, Context.MODE_PRIVATE)
    }
    private val _serverState = MutableStateFlow(ServerState.STOPPED)
    val serverState = _serverState.asStateFlow()

    private val _discoveryState = MutableStateFlow(AirPlayDiscoveryState.STOPPED)
    val discoveryState = _discoveryState.asStateFlow()

    private val connectivityManager by lazy {
        getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
    }
    private var airplayNetworkCallback: ConnectivityManager.NetworkCallback? = null
    private var legacyConnectivityReceiver: BroadcastReceiver? = null
    private val _mdnsTracker = AirPlayMdnsTracker()
    private var _activeMdnsServices: List<MdnsService> = emptyList()
    private var _activeBoundPort = 0
    private var _lastMdnsIp = ""
    private var _mdnsRetryCount = 0
    private val _refreshAirPlayNetworkTask = Runnable { _refreshAirPlayNetwork(forceReregister = false) }
    private val _mdnsRetryRunnable = Runnable { _retryAirPlayMdns() }

    private val _connectionCount = MutableStateFlow(0)
    private val _connectionSeq = AtomicLong()
    private var _cancelledScreenThrough = -1L
    val connectionCount = _connectionCount.asStateFlow()

    private val _videoAspect = MutableStateFlow(16f / 9f)
    val videoAspect = _videoAspect.asStateFlow()

    private val _videoResolution = MutableStateFlow("")
    val videoResolution = _videoResolution.asStateFlow()

    private val _audioOnly = MutableStateFlow(false)
    val audioOnly = _audioOnly.asStateFlow()

    private val _videoPlaybackActive = MutableStateFlow(false)
    val videoPlaybackActive = _videoPlaybackActive.asStateFlow()

    private val _videoPlaybackInfo = MutableStateFlow(VideoPlaybackInfo())
    val videoPlaybackInfo = _videoPlaybackInfo.asStateFlow()

    // bumped per /play so the ui resets transport state on back-to-back plays too
    private val _videoPlaySeq = MutableStateFlow(0L)
    val videoPlaySeq = _videoPlaySeq.asStateFlow()

    private val _videoPlaybackAspect = MutableStateFlow(16f / 9f)
    val videoPlaybackAspect = _videoPlaybackAspect.asStateFlow()

    private val _videoPlaybackSize = MutableStateFlow<Pair<Int, Int>?>(null)
    val videoPlaybackSize = _videoPlaybackSize.asStateFlow()

    // container/manifest metadata
    private val _videoTitle = MutableStateFlow("")
    val videoTitle = _videoTitle.asStateFlow()

    private val _dlnaMediaMetadata = MutableStateFlow<MediaMetadata?>(null)
    val dlnaMediaMetadata = _dlnaMediaMetadata.asStateFlow()
    internal val dlnaDescriptions get() = dlnaRenderer?.description
    internal val dlnaLoadId get() = _dlnaLoadId
    internal val dlnaLoadTitle get() = _dlnaTitle

    private val _videoTracks = MutableStateFlow(VideoTracksState())
    val videoTracks = _videoTracks.asStateFlow()

    private val _videoCues = MutableStateFlow<List<SubtitleCue>>(emptyList())
    val videoCues = _videoCues.asStateFlow()

    // Native ids are process-local counters. Only the owner may publish a snapshot or end a play.
    private var _playId = 0L
    // The HTTP worker can receive /play while main is still releasing a previous decoder.
    @Volatile private var _announcedPlayId = 0L
    // Native assigns URL plays and mirror listeners IDs from the same monotonic sequence.
    private var _handledVisualId = 0L
    private val _pendingAudioStarts = AtomicInteger()
    private val _senderEpoch = AtomicLong()
    @Volatile private var _serverEpoch = 0L
    private val _preparation = MutableStateFlow(Preparation.NONE)
    internal val preparation = _preparation.asStateFlow()
    private var _prepareTimeout: Runnable? = null
    private val _airPlayFailure = MutableStateFlow<String?>(null)
    internal val airPlayFailure = _airPlayFailure.asStateFlow()
    private var _videoPollSuppressed = false

    fun videoSessionPending(): Boolean = when (_preparation.value) {
        Preparation.POLL, Preparation.SCREEN, Preparation.HLS, Preparation.QUEUE -> true
        else -> false
    }

    // set once mirroring starts; stops with session or foreground exit
    private val _mirroringActive = MutableStateFlow(false)
    val mirroringActive = _mirroringActive.asStateFlow()

    // Dedicated worker for potentially blocking MediaCodec / Oboe start & release calls
    private val _hardwareExecutor = Executors.newSingleThreadExecutor { r ->
        Thread(r, "LiteCast-Hw").apply { isDaemon = true }
    }
    private val _audioFocusLock = Object()
    private var _audioFocusHeld = false
    private var _audioFocusRequest: Any? = null
    private var _audioFocusGen = 0L
    // Strictly monotonically increasing mirror session ID allocated on every mirror.session.start.
    private val _mirrorSessionSeq = AtomicLong(0L)
    private val _activeMirrorSessionId = AtomicLong(0L)
    private val _mirrorSessionId = MutableStateFlow(0L)
    val mirrorSessionId = _mirrorSessionId.asStateFlow()
    @Volatile private var _mirrorSessionActive = false
    @Volatile private var _mirrorGateOpened = false
    private class AudioSetup(val id: Long, val ct: Int, val spf: Int, val usingScreen: Boolean) {
        // Main thread only. Never reuse a previous stream's title or duration for takeover.
        var receivedPayload = false
        var identifiedTrack = false
    }
    @Volatile private var _pendingMirrorAudio: AudioSetup? = null
    private var _playerOwner: Any? = null
    private var _playerResumed = false
    private var _playerSurfaceReady = false
    private var _playerWindowFocused = false
    private val _ownerMirrorSurfaces = IdentityHashMap<Any, Surface>()
    private val _ownerPlaybackSurfaces = IdentityHashMap<Any, Surface>()
    private var _homeOwner: Any? = null
    private var _lastPlayerLaunchAtMs = 0L
    private var _screenPrepForegroundOrigin = false
    private var _mirrorForegroundOrigin = false
    private var _mirrorGateScheduledSid = 0L
    private val _mirrorGateRunnable = Runnable { _openMirrorHardwareGate() }

    private val _audioFocusListener = AudioManager.OnAudioFocusChangeListener { focusChange ->
        // Only tear down on permanent loss; transient focus dips (e.g. system chimes) must not kill casts.
        if (focusChange != AudioManager.AUDIOFOCUS_LOSS) return@OnAudioFocusChangeListener
        val focusGen = synchronized(_audioFocusLock) { _audioFocusGen }
        val lossSid = _activeMirrorSessionId.get()
        val lossSeq = _mirrorSessionSeq.get()
        val lossVideo = _videoPlaySeq.value
        val sender = _senderEpoch.get()
        _trace("audio.focus.lost")
        logAirPlayEvent("audio.focus.lost sid=$lossSid seq=$lossSeq")
        _mainHandler.post {
            val stale = synchronized(_audioFocusLock) {
                if (_audioFocusGen != focusGen) {
                    true
                } else {
                    _audioFocusHeld = false
                    _audioFocusRequest = null
                    false
                }
            }
            if (stale || _mirrorSessionSeq.get() != lossSeq || _videoPlaySeq.value != lossVideo ||
                _senderEpoch.get() != sender) return@post
            when {
                _mirroringActive.value || _mirrorSessionActive || _videoPlaybackActive.value -> {
                    releaseVisualSessionSync(
                        timeoutMs = RELEASE_TIMEOUT_MS,
                        expectedMirrorSessionId = lossSid.takeIf { it != 0L },
                        reason = "audio_focus_loss",
                    )
                }
                _audioOnly.value -> {
                    _hardwareExecutor.execute {
                        if (_mirrorSessionSeq.get() != lossSeq || _videoPlaySeq.value != lossVideo ||
                            _senderEpoch.get() != sender || !_audioOnly.value) return@execute
                        _trace("audio.output.stop.begin")
                        audioRenderer.stop()
                        _trace("audio.output.stop.done")
                        _mainHandler.post {
                            if (_senderEpoch.get() == sender && _mirrorSessionSeq.get() == lossSeq &&
                                _videoPlaySeq.value == lossVideo && _audioOnly.value &&
                                synchronized(_audioFocusLock) { _audioFocusGen == focusGen }) {
                                _trace("mirror.disconnect")
                                disconnectClients()
                            }
                        }
                    }
                    _setPlaying(false)
                }
            }
        }
    }

    private val _trackInfo = MutableStateFlow(TrackInfo())
    val trackInfo = _trackInfo.asStateFlow()

    private val _positionMs = MutableStateFlow(0L)
    val positionMs = _positionMs.asStateFlow()

    // LiteCast: counts sender progress reports. A repeat reports the same 0 again, which positionMs cannot show.
    private val _progressReports = MutableStateFlow(0)
    internal val progressReports = _progressReports.asStateFlow()

    private val _durationMs = MutableStateFlow(0L)
    val durationMs = _durationMs.asStateFlow()

    private val _hasAudioData = MutableStateFlow(false)
    private val _musicSession = combine(
        _audioOnly, _connectionCount, _trackInfo, _durationMs, _hasAudioData,
    ) { audio, count, track, duration, received ->
        isMusicSession(audio, count, track.title, duration, received)
    }.distinctUntilChanged()
    internal val castModes = combine(
        _videoPlaybackActive, _mirroringActive, _musicSession, _preparation, _airPlayFailure, ::castMode
    ).distinctUntilChanged()

    internal fun currentCastMode() = castMode(
        _videoPlaybackActive.value, _mirroringActive.value,
        isMusicSession(_audioOnly.value, _connectionCount.value, _trackInfo.value.title, _durationMs.value, _hasAudioData.value),
        _preparation.value, _airPlayFailure.value,
    )

    internal fun sessionSummary() =
        "mode=${currentCastMode()} phase=${_preparation.value} connections=${_connectionCount.value} " +
            "sid=${_activeMirrorSessionId.get()} mirror=${_mirroringActive.value} gate=$_mirrorGateOpened " +
            "video=${_videoPlaybackActive.value} source=${_videoSource.value} seq=${_videoPlaySeq.value} " +
            "playId=$_playId ready=$_videoEverReady audio=${_audioOnly.value} " +
            "title=${_trackInfo.value.title.isNotBlank()} duration=${_durationMs.value > 0} " +
            "hasPin=${_lastPin != null} resumed=$_playerResumed focused=$_playerWindowFocused " +
            "mirrorSurface=$_playerSurfaceReady error=${_airPlayFailure.value != null || _videoError.value != null}"

    internal fun canFinishIdle() = _lastPin == null && _activeMirrorSessionId.get() == 0L &&
        currentCastMode() == CastMode.IDLE && _pendingAudioStarts.get() == 0 &&
        maxOf(_mirrorSessionSeq.get(), _announcedPlayId) <= _handledVisualId

    internal fun preparingVisualSession() =
        _preparation.value == Preparation.SCREEN || _preparation.value == Preparation.HLS ||
            _preparation.value == Preparation.QUEUE

    private val _playing = MutableStateFlow(true)
    val playing = _playing.asStateFlow()

    @Volatile private var _progressBaseMs = 0L
    @Volatile private var _progressBaseTime = 0L

    fun currentPositionMs(): Long {
        if (_progressBaseTime == 0L || !_playing.value) return _positionMs.value
        val elapsed = SystemClock.elapsedRealtime() - _progressBaseTime
        return (_progressBaseMs + elapsed).coerceIn(0, _durationMs.value)
    }

    var dacpController: DacpController? = null
        private set
    lateinit var dacpPlayer: DacpPlayer
        private set
    private val _mainHandler = Handler(Looper.getMainLooper())
    @Volatile private var _coverArtBytes: ByteArray? = null
    private var mediaSession: MediaSessionCompat? = null
    private var mediaReceiver: BroadcastReceiver? = null
    private var volumeReceiver: BroadcastReceiver? = null
    @Volatile private var _syncClientVol = Prefs.SYNC_CLIENT_VOLUME.def
    private var _pendingServerVolEchoes = 0
    // senders park volume at -30 as route closes
    private var _serverPreZeroIdx = -1
    @Volatile private var _clientVol: Float? = null
    private var _clientVolTarget = -1f
    private var _clientVolHint = 0
    private var _clientVolDir = 0
    private var _clientVolSteps = 0
    private val _clientVolTimeout = Runnable { _clientVolDriveEnd() }

    var logCallback: ((String) -> Unit)? = null

    @Volatile private var _lastPin: String? = null
    @Volatile var pinCallback: ((String?) -> Unit)? = null
        set(value) {
            field = value
            value?.invoke(_lastPin)
        }

    private fun log(msg: String) {
        Log.i(TAG, msg)
        logCallback?.invoke(msg)
    }

    private fun logDlna(msg: String) {
        log(Diagnostics.appendDlna(msg))
    }

    private fun logAirPlayEvent(msg: String) {
        log(Diagnostics.appendAirPlay(msg))
    }

    private fun _trace(stage: String) {
        runCatching { NativeBridge.nativeTraceStage(stage) }
    }

    fun traceStage(stage: String) = _trace(stage)

    private fun requestMediaAudioFocus(contentType: Int) = synchronized(_audioFocusLock) {
        _audioFocusGen++
        _trace("audio.focus.request")
        val result = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val attrs = AudioAttributes.Builder()
                .setUsage(AudioAttributes.USAGE_MEDIA)
                .setContentType(contentType)
                .build()
            val req = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN)
                .setAudioAttributes(attrs)
                .setOnAudioFocusChangeListener(_audioFocusListener, _mainHandler)
                .build()
            _audioFocusRequest = req
            audioManager.requestAudioFocus(req)
        } else {
            @Suppress("DEPRECATION")
            audioManager.requestAudioFocus(
                _audioFocusListener,
                AudioManager.STREAM_MUSIC,
                AudioManager.AUDIOFOCUS_GAIN,
            )
        }
        _audioFocusHeld = result == AudioManager.AUDIOFOCUS_REQUEST_GRANTED
        _trace(if (_audioFocusHeld) "audio.focus.granted" else "audio.focus.denied")
    }

    private fun abandonMediaAudioFocus() = synchronized(_audioFocusLock) {
        if (!_audioFocusHeld && _audioFocusRequest == null) return@synchronized
        _trace("audio.focus.abandon")
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            (_audioFocusRequest as? AudioFocusRequest)?.let { audioManager.abandonAudioFocusRequest(it) }
            _audioFocusRequest = null
        } else {
            @Suppress("DEPRECATION")
            audioManager.abandonAudioFocus(_audioFocusListener)
        }
        _audioFocusHeld = false
    }

    internal fun isCurrentPlayer(owner: Any) = _playerOwner === owner

    fun onHomeResumed(owner: Any) {
        _homeOwner = owner
    }

    fun onHomePaused(owner: Any) {
        if (_homeOwner === owner) _homeOwner = null
    }

    private fun _isLiteCastForeground(): Boolean = _homeOwner != null || _playerResumed

    fun onPlayerResumed(owner: Any) {
        if (!isCurrentPlayer(owner)) {
            _suspendMirrorWait()
            _playerWindowFocused = false
            _playerOwner = owner
            _playerSurfaceReady = false
        }
        _playerResumed = true
        _lastPlayerLaunchAtMs = 0L
        val ownedMirror = _ownerMirrorSurfaces[owner]
        if (ownedMirror != null && ownedMirror.isValid) {
            videoRenderer.setSurface(ownedMirror)
            _playerSurfaceReady = true
        } else if (!videoRenderer.hasDisplaySurface()) {
            _playerSurfaceReady = false
        }
        val ownedPlayback = _ownerPlaybackSurfaces[owner]
        if (ownedPlayback != null && ownedPlayback.isValid) {
            airPlayVideoPlayer.setSurface(ownedPlayback)
        }
        _trace("player.resume")
        _maybeArmMirrorGate()
    }

    fun onPlayerPaused(owner: Any) {
        if (!isCurrentPlayer(owner)) return
        _playerResumed = false
        _lastPlayerLaunchAtMs = 0L
        // LiteCast: a transient pause can resume without a new window focus callback.
        _trace("player.pause")
        _suspendMirrorWait()
    }

    fun onPlayerStopped(owner: Any) {
        _ownerMirrorSurfaces.remove(owner)?.let { videoRenderer.clearSurface(it) }
        _ownerPlaybackSurfaces.remove(owner)?.let { airPlayVideoPlayer.clearSurface(it) }
        if (!isCurrentPlayer(owner)) return
        _playerOwner = null
        _playerResumed = false
        _playerSurfaceReady = false
        _playerWindowFocused = false
        _lastPlayerLaunchAtMs = 0L
        _suspendMirrorWait()
    }

    fun onPlayerSurfaceAvailable(owner: Any, surface: Surface, legacyFallback: Boolean = false) {
        if (legacyFallback && _playerOwner != null) return
        if (!legacyFallback && _playerOwner != null && !isCurrentPlayer(owner)) return
        _ownerMirrorSurfaces[owner] = surface
        videoRenderer.setSurface(surface)
        val wasReady = _playerSurfaceReady
        _playerSurfaceReady = true
        if (!wasReady) {
            _trace("surface.ready")
            logAirPlayEvent("mirror.surface.ready sid=${_activeMirrorSessionId.get()}")
        }
        _maybeArmMirrorGate()
    }

    fun onPlayerSurfaceDestroyed(owner: Any, surface: Surface, legacyFallback: Boolean = false) {
        if (_ownerMirrorSurfaces[owner] === surface) {
            _ownerMirrorSurfaces.remove(owner)
        }
        if (legacyFallback && _playerOwner != null) return
        videoRenderer.clearSurface(surface)
        if (!legacyFallback && _playerOwner != null && !isCurrentPlayer(owner)) return
        if (videoRenderer.hasDisplaySurface()) return
        _playerSurfaceReady = false
        _suspendMirrorWait()
    }

    fun onPlayerPlaybackSurfaceAvailable(owner: Any, surface: Surface, legacyFallback: Boolean = false) {
        if (legacyFallback && _playerOwner != null) return
        if (!legacyFallback && _playerOwner != null && !isCurrentPlayer(owner)) return
        _ownerPlaybackSurfaces[owner] = surface
        airPlayVideoPlayer.setSurface(surface)
    }

    fun onPlayerPlaybackSurfaceDestroyed(owner: Any, surface: Surface, legacyFallback: Boolean = false) {
        if (_ownerPlaybackSurfaces[owner] === surface) {
            _ownerPlaybackSurfaces.remove(owner)
        }
        if (legacyFallback && _playerOwner != null) return
        airPlayVideoPlayer.clearSurface(surface)
    }

    fun onPlayerWindowFocusChanged(owner: Any, hasFocus: Boolean) {
        if (!isCurrentPlayer(owner)) return
        val wasFocused = _playerWindowFocused
        _playerWindowFocused = hasFocus
        if (hasFocus) {
            if (!wasFocused) _trace("focus.gained")
            _maybeArmMirrorGate()
        } else {
            _suspendMirrorWait()
        }
    }

    private fun _suspendMirrorWait() {
        _cancelPendingMirrorGate()
        if (_preparation.value == Preparation.MIRROR_FRAME) _cancelPrepareTimeout()
    }

    private fun _canDisplayMirror() =
        _playerResumed && _playerWindowFocused && _playerSurfaceReady && videoRenderer.hasDisplaySurface()

    private fun _maybeArmMirrorGate() {
        val sid = _activeMirrorSessionId.get()
        if (sid == 0L || !_mirrorSessionActive || !_mirroringActive.value || !_canDisplayMirror()) return
        if (_mirrorGateOpened) {
            if (_preparation.value == Preparation.MIRROR_FRAME && _prepareTimeout == null) {
                _armPrepareTimeout(Preparation.MIRROR_FRAME, sid)
            }
            return
        }
        if (_mirrorGateScheduledSid == sid) return
        _mirrorGateScheduledSid = sid
        _mainHandler.removeCallbacks(_mirrorGateRunnable)
        val delayMs = mirrorGateDelayMs(_mirrorForegroundOrigin)
        _trace("mirror.gate.wait")
        logAirPlayEvent("mirror.gate.wait sid=$sid delayMs=$delayMs foreground=$_mirrorForegroundOrigin")
        _mainHandler.postDelayed(_mirrorGateRunnable, delayMs)
    }

    private fun _cancelPendingMirrorGate() {
        _mainHandler.removeCallbacks(_mirrorGateRunnable)
        _mirrorGateScheduledSid = 0L
    }

    private fun _openMirrorHardwareGate() {
        val sid = _activeMirrorSessionId.get()
        if (sid == 0L || !_mirrorSessionActive || !_mirroringActive.value || _mirrorGateOpened) return
        if (sid != _mirrorGateScheduledSid || sid != _mirrorSessionSeq.get()) return
        _mirrorGateScheduledSid = 0L
        if (!_canDisplayMirror()) return
        _mirrorGateOpened = true
        _maybeArmMirrorGate()
        _trace("mirror.gate.open")
        val pendingAudio = _pendingMirrorAudio
        _hardwareExecutor.execute {
            if (_activeMirrorSessionId.get() != sid || !_mirrorGateOpened) return@execute
            if (pendingAudio != null) {
                audioRenderer.start()
                audioRenderer.setFormat(pendingAudio.ct, pendingAudio.spf)
            }
            videoRenderer.openGateAndFlush(sid)
        }
    }

    /**
     * Synchronously releases active visual cast hardware (MIRROR or VIDEO) when leaving
     * PlayerActivity (e.g. switching TV input to HDMI). Potentially blocking MediaCodec/Oboe
     * calls run on [_hardwareExecutor] with a hard [timeoutMs] wait on the caller thread.
     * When [expectedMirrorSessionId] is supplied, a stale teardown for an older mirror session
     * is ignored and will never terminate a newer session.
     */
    fun releaseVisualSessionSync(
        timeoutMs: Long = RELEASE_TIMEOUT_MS,
        expectedMirrorSessionId: Long? = null,
        reason: String = "unspecified",
    ) {
        val hadVideo = _videoPlaybackActive.value || _preparation.value == Preparation.HLS ||
            _preparation.value == Preparation.QUEUE
        val currentSid = _activeMirrorSessionId.get()
        if (expectedMirrorSessionId != null && (currentSid == 0L || currentSid != expectedMirrorSessionId)) {
            logAirPlayEvent(
                "player.release.ignored reason=$reason expectedSid=$expectedMirrorSessionId activeSid=$currentSid"
            )
            return
        }
        val hadMirror = _mirroringActive.value || _mirrorSessionActive || currentSid != 0L
        if (!hadVideo && !hadMirror && !preparingVisualSession()) return

        if (_preparation.value == Preparation.SCREEN && _announcedPlayId <= _handledVisualId) {
            // Disconnect before returning to the launcher. The HTTP worker removes sockets
            // on its next pass, so also retire SETUP callbacks already in flight.
            _cancelledScreenThrough = _connectionSeq.get()
            disconnectClients()
        }
        if (preparingVisualSession()) {
            _pendingMirrorAudio = null
            _videoPollSuppressed = true
        }
        _clearPreparation()
        _trace("player.pause.release.begin")
        logAirPlayEvent(
            "player.release.begin reason=$reason sid=$currentSid expectedSid=${expectedMirrorSessionId ?: -1} " +
                "video=$hadVideo mirror=$hadMirror"
        )
        _cancelPendingMirrorGate()
        _playerResumed = false
        _playerSurfaceReady = false
        _playerWindowFocused = false
        _lastPlayerLaunchAtMs = 0L
        _screenPrepForegroundOrigin = false
        _mirrorForegroundOrigin = false

        if (hadVideo) {
            _endVideoPlayback("Video stopped: $reason", sync = true)
        }

        if (!hadMirror) {
            _trace("player.pause.release.done")
            return
        }

        if (currentSid != 0L && !_activeMirrorSessionId.compareAndSet(currentSid, 0L)) {
            logAirPlayEvent(
                "player.release.ignored reason=concurrent_session_change expectedSid=$currentSid " +
                    "activeSid=${_activeMirrorSessionId.get()}"
            )
            _trace("player.pause.release.done")
            return
        }
        val releaseVideo = _videoPlaySeq.value
        val sender = _senderEpoch.get()
        logAirPlayEvent("mirror.session.end sid=$currentSid reason=$reason")
        Diagnostics.sessions.end(DiagnosticProtocol.MIRROR, currentSid, reason)
        fun stillReleased() = _activeMirrorSessionId.get() == 0L && _mirrorSessionSeq.get() == currentSid &&
            _announcedPlayId < currentSid &&
            _videoPlaySeq.value == releaseVideo && _senderEpoch.get() == sender && !_audioOnly.value
        _mirrorSessionActive = false
        _mirrorGateOpened = false
        _pendingMirrorAudio = null
        _mirrorSessionId.value = 0L
        _mirroringActive.value = false
        _hasAudioData.value = false
        _audioOnly.value = false
        mediaSession?.isActive = false
        if (currentSid != 0L) {
            videoRenderer.beginTeardown(currentSid)
        } else {
            videoRenderer.beginTeardown()
        }

        val latch = CountDownLatch(1)
        _hardwareExecutor.execute {
            try {
                if (currentSid != 0L) {
                    _trace("codec.release.begin")
                    videoRenderer.releaseSessionSync(currentSid)
                    _trace("codec.release.done")
                } else {
                    _trace("codec.release.begin")
                    videoRenderer.releaseSessionSync()
                    _trace("codec.release.done")
                }
                if (stillReleased()) {
                    _trace("audio.output.stop.begin")
                    audioRenderer.stop()
                    _trace("audio.output.stop.done")
                    // Only main owns the native handle. A timed-out hardware release can
                    // finish after server shutdown or while a new /play is queued.
                    _mainHandler.post {
                        if (stillReleased()) {
                            abandonMediaAudioFocus()
                            _trace("mirror.disconnect")
                            disconnectClients()
                        }
                    }
                } else {
                    logAirPlayEvent(
                        "player.release.skip-disconnect reason=newer_session_started " +
                            "releasedSid=$currentSid activeSid=${_activeMirrorSessionId.get()}"
                    )
                }
            } finally {
                latch.countDown()
            }
        }
        val completed = try {
            latch.await(timeoutMs, TimeUnit.MILLISECONDS)
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
            false
        }
        _trace(if (completed) "player.pause.release.done" else "player.pause.release.timeout")
        logAirPlayEvent("player.release.done reason=$reason sid=$currentSid completed=$completed")
    }

    override fun onLog(msg: String) {
        logCallback?.invoke(msg)
    }

    inner class LocalBinder : Binder() {
        val service: AirPlayService
            get() = this@AirPlayService
    }

    override fun onBind(intent: Intent): IBinder {
        super.onBind(intent)
        return LocalBinder()
    }

    override fun onCreate() {
        super.onCreate()
        createNotificationChannel()
        if (_isTv) _holdWakeLockWhileCasting()
        dacpController = DacpController(this)
        dacpPlayer = DacpPlayer(
            mainLooper,
            dacp = { dacpController },
            snapshot = {
                DacpPlayer.Snapshot(
                    track = _trackInfo.value,
                    artworkData = _coverArtBytes,
                    durationMs = _durationMs.value,
                    playing = _playing.value,
                    active = _audioOnly.value && _connectionCount.value > 0,
                )
            },
            positionMs = ::currentPositionMs,
            setPlaying = ::_setPlaying,
        )
        mediaSession = MediaSessionCompat(this, "AirPlay").apply {
            setCallback(object : MediaSessionCompat.Callback() {
                override fun onPlay() {
                    if (_videoPlaybackActive.value) {
                        airPlayVideoPlayer.setPlaying(true)
                        return
                    }
                    _setPlaying(true)
                    dacpController?.play()
                }
                override fun onPause() {
                    if (_videoPlaybackActive.value) {
                        airPlayVideoPlayer.setPlaying(false)
                        return
                    }
                    _setPlaying(false)
                    dacpController?.pause()
                }
                override fun onStop() {
                    if (_videoPlaybackActive.value) stopVideoPlayback()
                }
                override fun onFastForward() {
                    if (_videoPlaybackActive.value) airPlayVideoPlayer.seekBy(VIDEO_SEEK_STEP_MS)
                }
                override fun onRewind() {
                    if (_videoPlaybackActive.value) airPlayVideoPlayer.seekBy(-VIDEO_SEEK_STEP_MS)
                }
                override fun onSeekTo(pos: Long) {
                    if (_videoPlaybackActive.value) airPlayVideoPlayer.scrub(pos / 1000f)
                }
                override fun onSkipToNext() {
                    if (!_videoPlaybackActive.value) dacpController?.nextItem()
                }
                override fun onSkipToPrevious() {
                    if (!_videoPlaybackActive.value) dacpController?.prevItem()
                }
            })
        }
        mediaReceiver = object : BroadcastReceiver() {
            override fun onReceive(ctx: Context, intent: Intent) {
                when (intent.action) {
                    ACTION_PLAY_PAUSE -> togglePlayPause()
                    ACTION_NEXT -> dacpController?.nextItem()
                    ACTION_PREV -> dacpController?.prevItem()
                }
            }
        }
        val filter = IntentFilter().apply {
            addAction(ACTION_PLAY_PAUSE)
            addAction(ACTION_NEXT)
            addAction(ACTION_PREV)
        }
        ContextCompat.registerReceiver(this, mediaReceiver, filter, ContextCompat.RECEIVER_NOT_EXPORTED)

        volumeReceiver = object : BroadcastReceiver() {
            override fun onReceive(ctx: Context, intent: Intent) {
                if (intent.getIntExtra(VolumeBroadcast.EXTRA_STREAM_TYPE, -1) != AudioManager.STREAM_MUSIC) return
                val idx = intent.getIntExtra(VolumeBroadcast.EXTRA_VALUE, -1)
                val prev = intent.getIntExtra(VolumeBroadcast.EXTRA_PREV_VALUE, -1)
                if (idx < 0 || prev < 0 || idx == prev) return
                if (_pendingServerVolEchoes > 0) { _pendingServerVolEchoes--; return }
                if (!_syncClientVol || _connectionCount.value == 0) return
                val max = _serverVolMax()
                if (max <= 0) return
                val target = idx.toFloat() / max
                Log.d(TAG, "receiver volume $prev -> $idx, sync sender to $target")
                _serverPreZeroIdx = -1
                _driveClientVol(target, if (idx > prev) 1 else -1)
            }
        }
        ContextCompat.registerReceiver(this, volumeReceiver, IntentFilter(VolumeBroadcast.ACTION),
            ContextCompat.RECEIVER_NOT_EXPORTED)

        videoRenderer.firstFrameCallback = { sid ->
            _mainHandler.post {
                if (sid == _activeMirrorSessionId.get() && _preparation.value == Preparation.MIRROR_FRAME) {
                    _clearPreparation()
                }
            }
        }
        videoRenderer.recoveryFailedCallback = { sid ->
            _mainHandler.post {
                if (sid != 0L && sid == _activeMirrorSessionId.get()) {
                    _failMirror(sid, "decoder_failed", R.string.lc_mirror_retry_failed)
                }
            }
        }
        airPlayVideoPlayer.diagnosticCallback = { event ->
            if (_isDlnaActive()) logDlna(event) else logAirPlayEvent("playId=$_playId $event")
        }
        airPlayVideoPlayer.onVideoSize = { width, height, aspect ->
            _videoPlaybackAspect.value = aspect
            _videoPlaybackSize.value = width to height
        }
        airPlayVideoPlayer.onTitle = { _videoTitle.value = it ?: "" }
        airPlayVideoPlayer.onMetadata = { if (_isDlnaActive()) _dlnaMediaMetadata.value = it }
        airPlayVideoPlayer.onTracksChanged = { _videoTracks.value = it }
        airPlayVideoPlayer.onCues = { _videoCues.value = it }
        airPlayVideoPlayer.onEnded = { _endVideoPlayback("AirPlay Video stopped (player)") }
        airPlayVideoPlayer.onError = { error -> _onVideoError(error) }
        airPlayVideoPlayer.onPlaybackInfo = { snapshot ->
            if (nativeHandle != 0L && _playId != 0L && _videoPlaybackActive.value && snapshot.duration >= 0f) {
                NativeBridge.nativeUpdatePlaybackInfo(
                    nativeHandle, snapshot.position, snapshot.duration, snapshot.rate, snapshot.ready, _playId
                )
            }
            if (_videoSource.value == VideoSource.DLNA && _videoPlaybackActive.value) _onDlnaSnapshot(snapshot)
            if (_videoPlaybackActive.value && snapshot.playerReady && !_videoEverReady) {
                _videoEverReady = true
                _mainHandler.removeCallbacks(_slowStart)
                if (_videoError.value == getString(R.string.lc_error_slow_start)) _videoError.value = null
            }
            if (_videoPlaybackActive.value) {
                _updateVideoPlaybackState(snapshot.position, snapshot.rate)
                _videoPlaybackInfo.value = VideoPlaybackInfo(
                    positionMs = (snapshot.position * 1000).toLong(),
                    durationMs = if (snapshot.duration > 0f) (snapshot.duration * 1000).toLong() else 0L,
                    playing = snapshot.playWhenReady,
                    speed = snapshot.speed,
                    skipSilence = snapshot.skipSilence,
                    buffering = snapshot.buffering,
                    live = snapshot.live,
                    seekable = snapshot.seekable || !snapshot.live,
                )
            }
        }
        lifecycleScope.launch {
            // Metadata and SETUP may arrive in either order. Live streams may only send RTP.
            _musicSession.collect { valid ->
                if (valid && !_mirrorSessionActive && !_videoPlaybackActive.value && _playId == 0L &&
                    _preparation.value != Preparation.SCREEN) {
                    _clearAirPlayFailure()
                    launchVisualSession()
                }
            }
        }
        lifecycleScope.launch {
            prefs.audioConfigFlow()
                .debounce(AUDIO_CONFIG_DEBOUNCE_MS)
                .collect { audioRenderer.updateConfig(it) }
        }
        lifecycleScope.launch {
            prefs.observe { this[Prefs.SYNC_CLIENT_VOLUME] }.collect {
                _syncClientVol = it
                _clientVolDriveEnd()
                _applyClientVol()
            }
        }
        lifecycleScope.launch {
            prefs.changes()
                .filter { Prefs.all[it]?.restart == true }
                .debounce(SERVER_RESTART_DEBOUNCE_MS)
                .collect { _restartServer() }
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        super.onStartCommand(intent, flags, startId)
        if (Diagnostics.needsRecovery()) {
            stopSelf(startId)
            return START_NOT_STICKY
        }
        // LiteCast (after sony-airplay-tv): a TV receiver must come back after the system reclaims it
        if (intent?.action == ACTION_START_SERVER ||
            (intent == null && prefs.getBoolean(LiteCast.PREF_RECEIVER_ENABLED, true))) {
            // Android 12+ can refuse a foreground start after a sticky restart or from a background check; give up quietly
            // instead of crash-looping (the receiver comes back when the app or the TV starts)
            val mayBeRefused = intent == null || intent.getBooleanExtra(EXTRA_BACKGROUND_RECOVERY, false)
            try {
                promoteToForeground()
            } catch (e: IllegalStateException) {
                log("Foreground start refused: ${e.message}")
                if (!mayBeRefused) Diagnostics.record("LC-SERVICE-START", "foreground service", e)
                stopSelf(startId)
                return START_NOT_STICKY
            } catch (e: SecurityException) {
                log("Foreground start refused: ${e.message}")
                if (!mayBeRefused) Diagnostics.record("LC-SERVICE-START", "foreground service", e)
                stopSelf(startId)
                return START_NOT_STICKY
            }
            _startServer(ensureServiceStarted = false)
            if (!isReceiverActive) stopSelf(startId)
        }
        return if (isReceiverActive) START_STICKY else START_NOT_STICKY
    }

    // LiteCast: always-on TV receiver; a permanent wake lock would keep the TV awake in standby
    private val _isTv by lazy { isTvDevice() }

    private fun _holdWakeLockWhileCasting() {
        lifecycleScope.launch {
            combine(_connectionCount, _videoPlaybackActive) { senders, video -> senders > 0 || video }
                .distinctUntilChanged()
                .collect { casting ->
                    val lock = wakeLock ?: return@collect
                    if (casting) lock.acquire() else if (lock.isHeld) lock.release()
                }
        }
    }

    fun startServer() {
        prefs.edit().putBoolean(LiteCast.PREF_RECEIVER_ENABLED, true).apply()
        _startServer(ensureServiceStarted = true)
    }

    private fun _ensureReceiverWakeLock() {
        if (wakeLock != null) return
        val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
        wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "airplay:server").apply {
            setReferenceCounted(false)
            if (!_isTv) acquire()
        }
    }

    private fun _promoteReceiverToForeground(ensureServiceStarted: Boolean): Boolean {
        return try {
            if (ensureServiceStarted) {
                ContextCompat.startForegroundService(this, Intent(this, AirPlayService::class.java))
            }
            promoteToForeground()
            true
        } catch (e: IllegalStateException) {
            log("Foreground start refused: ${e.message}")
            false
        } catch (e: SecurityException) {
            log("Foreground start refused: ${e.message}")
            false
        }
    }

    private fun _startServer(ensureServiceStarted: Boolean) {
        if (isReceiverActive || Diagnostics.needsRecovery()) return
        if (!hasLocalNetwork()) {
            _serverState.value = ServerState.ERROR
            if (foregroundStarted) {
                ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
                foregroundStarted = false
            }
            Diagnostics.record("LC-NETWORK-PERMISSION", "receiver startup", "Local network permission denied")
            return
        }
        val effectiveName = prefs[Prefs.SERVER_NAME].ifBlank { Prefs.SERVER_NAME.def }
        _ensureReceiverWakeLock()
        // Each receiver owns its startup and cleanup. AirPlay failure must not take DLNA down.
        _tryStartDlna(effectiveName)
        Diagnostics.beginStartup("AirPlay native load / initialization")
        try {
            startAirplay(effectiveName)
        } catch (error: LinkageError) {
            Diagnostics.record("LC-NATIVE-LOAD", "AirPlay native load / initialization", error)
            _failStart()
        } catch (error: Exception) {
            Diagnostics.record("LC-AIRPLAY-START", "AirPlay startup", error)
            _failStart()
        } finally {
            Diagnostics.endStartup()
        }
        if (isReceiverActive) {
            io.github.litecast.KeepAliveJobService.markStarted(this)
            _promoteReceiverToForeground(ensureServiceStarted)
        } else {
            wakeLock?.takeIf { it.isHeld }?.release()
            wakeLock = null
            if (foregroundStarted) ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
            foregroundStarted = false
        }
    }

    private fun _tryStartDlna(name: String) {
        try {
            _startDlna(name)
        } catch (error: Exception) {
            _stopDlna()
            _dlnaStatus.value = DlnaRenderer.Status.ERROR
            logDlna("DLNA startup failed: $error")
            Diagnostics.record("LC-DLNA-START", "DLNA startup", error)
        } catch (error: LinkageError) {
            _stopDlna()
            _dlnaStatus.value = DlnaRenderer.Status.ERROR
            logDlna("DLNA startup failed: $error")
            Diagnostics.record("LC-DLNA-START", "DLNA startup", error)
        }
    }

    protected open fun startAirplay(effectiveName: String) {
        NativeBridge.ensureLoaded()
        NativeBridge.nativeSetDiagnosticPath(Diagnostics.nativeTracePath())

        val hwAddr = getHwAddr()
        val keyFile = filesDir.resolve("airplay.pem").absolutePath
        val nohold = prefs[Prefs.ALLOW_NEW_CONN]
        val requirePin = prefs[Prefs.REQUIRE_PIN]

        // oboe's OpenSL ES backend (pre-AAudio devices, API < 27) can't discover native
        // rate / burst size itself; feed it AudioManager values so low-latency buffer
        // sizing works there
        // see: https://github.com/google/oboe/blob/main/docs/GettingStarted.md#obtaining-optimal-latency
        NativeBridge.nativeSetDefaultStreamValues(
            audioManager.getProperty(AudioManager.PROPERTY_OUTPUT_SAMPLE_RATE)?.toIntOrNull() ?: 0,
            audioManager.getProperty(AudioManager.PROPERTY_OUTPUT_FRAMES_PER_BUFFER)?.toIntOrNull() ?: 0
        )
        nativeHandle = NativeBridge.nativeInit(this, hwAddr, effectiveName, keyFile, nohold, requirePin)
        if (nativeHandle == 0L) {
            throw IllegalStateException("AirPlay nativeInit returned no server")
        }
        audioRenderer.attachEngine(nativeHandle)

        // apply settings from preferences
        val maxFps = prefs[Prefs.MAX_FPS]
        val overscanned = prefs[Prefs.OVERSCANNED]
        val audioLatencyMs = prefs[Prefs.AUDIO_LATENCY_MS]
        val (reqW, reqH) = _displaySize(clamp = false)
        val h265 = videoRenderer.selectDecoders(reqW, reqH, maxFps, Prefs.forced(prefs[Prefs.H265]))
        val alac = prefs[Prefs.ALAC_ENABLED]
        val aac = prefs[Prefs.AAC_ENABLED]

        videoRenderer.enforceSdr = prefs[Prefs.ENFORCE_SDR]
        videoRenderer.keyAllowFrameDrop = prefs[Prefs.KEY_ALLOW_FRAME_DROP]
        videoRenderer.selector.maxOperatingRate = Prefs.forced(prefs[Prefs.OPERATING_RATE])
        videoRenderer.stageCallback = { _trace(it) }
        videoRenderer.diagnosticCallback = { logAirPlayEvent(it) }
        videoRenderer.benchmarkLog = prefs[Prefs.BENCHMARK_LOG]
        videoRenderer.benchmarkLogCallback = { msg -> logCallback?.invoke(msg) }
        videoRenderer.scheduledOutputBufferRelease = prefs[Prefs.SCHEDULED_OUTPUT_BUFFER_RELEASE]
        NativeBridge.nativeSetH265Enabled(nativeHandle, h265)
        NativeBridge.nativeSetCodecs(nativeHandle, alac, aac)
        val advertiseVideo = prefs[Prefs.ADVERTISE_VIDEO]
        val advertiseMirroring = prefs[Prefs.ADVERTISE_MIRRORING]
        val advertiseAudio = prefs[Prefs.ADVERTISE_AUDIO]
        NativeBridge.nativeSetHlsEnabled(nativeHandle, advertiseVideo)
        NativeBridge.nativeSetLang(nativeHandle, ConfigurationCompat.getLocales(resources.configuration).toLanguageTags().replace(',', ':'))
        NativeBridge.nativeSetFeature(nativeHandle, NativeBridge.FT_MIRROR, advertiseMirroring)
        NativeBridge.nativeSetFeature(nativeHandle, NativeBridge.FT_AUDIO, advertiseAudio)
        NativeBridge.nativeSetPlist(nativeHandle, "maxFPS", maxFps)
        NativeBridge.nativeSetPlist(nativeHandle, "overscanned", if (overscanned) 1 else 0)
        if (audioLatencyMs >= 0) {
            NativeBridge.nativeSetPlist(nativeHandle, "audio_delay_micros", audioLatencyMs * 1000)
        }

        // set display params
        lastOrientation = resources.configuration.orientation
        val (w, h) = _displaySize()
        videoRenderer.setResolution(w, h)
        _videoResolution.value = "${w}x${h}"
        _videoAspect.value = w.toFloat() / h
        NativeBridge.nativeSetDisplaySize(nativeHandle, w, h, maxFps)

        val requestedPort = prefs[Prefs.SERVER_PORT]
        var port = NativeBridge.nativeStart(nativeHandle, requestedPort)
        var usedFallbackPort = false
        if (port < 0) {
            // LiteCast: a pre-installed receiver (e.g. 乐播 / built-in AirPlay) may already hold the port
            _trace("server.bind.fail")
            logAirPlayEvent("server.bind.fail requestedPort=$requestedPort reason=port_busy_or_bind_failed")
            port = NativeBridge.nativeStart(nativeHandle, 0)
            usedFallbackPort = true
        }
        if (port < 0) {
            _trace("server.bind.fail")
            logAirPlayEvent("server.bind.fail requestedPort=0 reason=no_free_port")
            throw IllegalStateException("AirPlay could not bind a listening port")
        }
        _trace("server.bind.ok")
        logAirPlayEvent(
            "server.bind.ok requestedPort=$requestedPort boundPort=$port fallback=$usedFallbackPort"
        )

        // register mdns services using the actual bound port
        val raopTxt = NativeBridge.nativeGetRaopTxtRecords(nativeHandle) ?: emptyMap()
        val airplayTxt = NativeBridge.nativeGetAirplayTxtRecords(nativeHandle) ?: emptyMap()
        val raopName = NativeBridge.nativeGetRaopServiceName(nativeHandle) ?: "AirPlay"
        val resolvedName = NativeBridge.nativeGetServerName(nativeHandle) ?: effectiveName

        val services = buildList {
            if (advertiseAudio) add(MdnsService(raopName, "_raop._tcp", port, raopTxt))
            add(MdnsService(resolvedName, "_airplay._tcp", port, airplayTxt))
        }
        _activeMdnsServices = services
        _activeBoundPort = port
        _lastMdnsIp = ""
        _mdnsRetryCount = 0

        _serverState.value = ServerState.RUNNING
        _serverPort.value = port

        if (prefs[Prefs.USB_ONLY]) {
            _discoveryState.value = AirPlayDiscoveryState.NO_NETWORK
            usbAdvertiser = UsbMdnsAdvertiser(services) { iface, _ ->
                if (iface == null) {
                    _discoveryState.value = AirPlayDiscoveryState.NO_NETWORK
                    logAirPlayEvent("mdns.register.fail type=usb port=$port reason=usb_link_down")
                } else {
                    _discoveryState.value = AirPlayDiscoveryState.READY
                    logAirPlayEvent("mdns.register.ok type=usb port=$port")
                }
            }.apply { start() }
        } else {
            _registerAirPlayNetworkMonitor()
            _refreshAirPlayNetwork(forceReregister = true)
        }

        log("AirPlay server started on port $port")
    }

    fun retryDiscoveryIfNeeded() {
        _mainHandler.post {
            if (_serverState.value != ServerState.RUNNING || prefs[Prefs.USB_ONLY]) return@post
            if (_discoveryState.value == AirPlayDiscoveryState.FAILED ||
                _discoveryState.value == AirPlayDiscoveryState.NO_NETWORK
            ) {
                _mdnsRetryCount = 0
                _refreshAirPlayNetwork(forceReregister = true)
            }
        }
    }

    private fun _registerAirPlayNetworkMonitor() {
        _unregisterAirPlayNetworkMonitor()
        val cb = object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: Network) {
                _mainHandler.removeCallbacks(_refreshAirPlayNetworkTask)
                _mainHandler.postDelayed(_refreshAirPlayNetworkTask, NETWORK_SETTLE_DELAY_MS)
            }

            override fun onLost(network: Network) {
                _mainHandler.removeCallbacks(_refreshAirPlayNetworkTask)
                _mainHandler.post(_refreshAirPlayNetworkTask)
            }

            override fun onLinkPropertiesChanged(network: Network, linkProperties: LinkProperties) {
                _mainHandler.removeCallbacks(_refreshAirPlayNetworkTask)
                _mainHandler.post(_refreshAirPlayNetworkTask)
            }
        }
        airplayNetworkCallback = cb
        runCatching {
            connectivityManager.registerNetworkCallback(
                NetworkRequest.Builder()
                    .addCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN)
                    .build(),
                cb,
            )
        }.onFailure {
            logAirPlayEvent("mdns.network-monitor.fail reason=${it.javaClass.simpleName}")
        }
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.N) {
            @Suppress("DEPRECATION")
            val filter = IntentFilter(ConnectivityManager.CONNECTIVITY_ACTION)
            val receiver = object : BroadcastReceiver() {
                override fun onReceive(context: Context, intent: Intent) {
                    _mainHandler.removeCallbacks(_refreshAirPlayNetworkTask)
                    _mainHandler.postDelayed(_refreshAirPlayNetworkTask, NETWORK_SETTLE_DELAY_MS)
                }
            }
            legacyConnectivityReceiver = receiver
            runCatching {
                ContextCompat.registerReceiver(this, receiver, filter, ContextCompat.RECEIVER_EXPORTED)
            }.onFailure {
                legacyConnectivityReceiver = null
            }
        }
    }

    private fun _unregisterAirPlayNetworkMonitor() {
        _mainHandler.removeCallbacks(_refreshAirPlayNetworkTask)
        _mainHandler.removeCallbacks(_mdnsRetryRunnable)
        airplayNetworkCallback?.let { cb ->
            runCatching { connectivityManager.unregisterNetworkCallback(cb) }
        }
        airplayNetworkCallback = null
        legacyConnectivityReceiver?.let { receiver ->
            runCatching { unregisterReceiver(receiver) }
        }
        legacyConnectivityReceiver = null
    }

    private fun _refreshAirPlayNetwork(forceReregister: Boolean) {
        if (_serverState.value != ServerState.RUNNING || prefs[Prefs.USB_ONLY]) return
        if (_activeMdnsServices.isEmpty()) return

        val ip = LanIpSelector.findLanIpv4(applicationContext)
        if (ip.isNullOrBlank()) {
            _mainHandler.removeCallbacks(_mdnsRetryRunnable)
            val prevState = _discoveryState.value
            runCatching { nsdManager?.release() }
            nsdManager = null
            _lastMdnsIp = ""
            _discoveryState.value = _mdnsTracker.onNoNetwork()
            if (forceReregister || prevState != AirPlayDiscoveryState.NO_NETWORK) {
                _trace("mdns.register.fail")
                logAirPlayEvent(
                    "mdns.register.fail port=$_activeBoundPort reason=no_lan_ip"
                )
            }
            return
        }

        val current = _discoveryState.value
        val needsRegister = forceReregister ||
            ip != _lastMdnsIp ||
            current == AirPlayDiscoveryState.NO_NETWORK ||
            current == AirPlayDiscoveryState.STOPPED ||
            current == AirPlayDiscoveryState.FAILED
        if (!needsRegister) return

        _mainHandler.removeCallbacks(_mdnsRetryRunnable)
        _lastMdnsIp = ip
        _mdnsRetryCount = 0
        _registerAirPlayMdns()
    }

    private fun _retryAirPlayMdns() {
        if (_serverState.value != ServerState.RUNNING || prefs[Prefs.USB_ONLY]) return
        val ip = LanIpSelector.findLanIpv4(applicationContext)
        if (ip.isNullOrBlank()) {
            _refreshAirPlayNetwork(forceReregister = false)
            return
        }
        _lastMdnsIp = ip
        _registerAirPlayMdns()
    }

    private fun _registerAirPlayMdns() {
        val services = _activeMdnsServices
        if (services.isEmpty()) return

        runCatching { nsdManager?.release() }
        val manager = NsdServiceManager(this)
        val lockHeld = manager.acquireMulticastLock()
        nsdManager = manager

        val gen = _mdnsTracker.beginRegistration(services.map { it.type }.toSet())
        _discoveryState.value = _mdnsTracker.state

        val listener = object : NsdServiceManager.Listener {
            override fun onRegisterBegin(service: MdnsService) {
                _trace("mdns.register.begin")
                logAirPlayEvent(
                    "mdns.register.begin type=${service.type} port=${service.port} multicastLock=$lockHeld"
                )
            }

            override fun onRegistered(service: MdnsService, registeredName: String) {
                _mainHandler.post {
                    if (_serverState.value != ServerState.RUNNING) return@post
                    val next = _mdnsTracker.onRegistered(gen, service.type) ?: return@post
                    _discoveryState.value = next
                    if (next == AirPlayDiscoveryState.READY) {
                        _mainHandler.removeCallbacks(_mdnsRetryRunnable)
                        _mdnsRetryCount = 0
                    }
                    _trace("mdns.register.ok")
                    logAirPlayEvent(
                        "mdns.register.ok type=${service.type} renamed=${registeredName != service.name} port=${service.port}"
                    )
                }
            }

            override fun onRegisterFailed(service: MdnsService, errorCode: Int, error: Throwable?) {
                _mainHandler.post {
                    if (_serverState.value != ServerState.RUNNING) return@post
                    // Both RAOP and AirPlay can fail in one attempt. Retry the pair only once.
                    val alreadyFailed = _mdnsTracker.state == AirPlayDiscoveryState.FAILED
                    val next = _mdnsTracker.onFailed(gen, service.type) ?: return@post
                    _discoveryState.value = next
                    val reason = error?.javaClass?.simpleName
                        ?: "${NsdServiceManager.errorName(errorCode)}($errorCode)"
                    _trace("mdns.register.fail")
                    logAirPlayEvent(
                        "mdns.register.fail type=${service.type} port=${service.port} reason=$reason"
                    )
                    if (!alreadyFailed && _mdnsRetryCount < MDNS_RETRY_DELAYS_MS.size) {
                        val delayMs = MDNS_RETRY_DELAYS_MS[_mdnsRetryCount++]
                        _mainHandler.removeCallbacks(_mdnsRetryRunnable)
                        _mainHandler.postDelayed(_mdnsRetryRunnable, delayMs)
                        logAirPlayEvent(
                            "mdns.register.retry-scheduled attempt=$_mdnsRetryCount delayMs=$delayMs"
                        )
                    }
                }
            }
        }
        manager.register(services, listener)
    }

    private fun _orientationFollowsDevice(): Boolean =
        prefs[Prefs.RESOLUTION] == Prefs.AUTO

    private fun _displaySize(clamp: Boolean = true): Pair<Int, Int> {
        val res = prefs[Prefs.RESOLUTION]
        val portrait = when (res) {
            Prefs.PORTRAIT -> true
            Prefs.LANDSCAPE -> false
            else -> resources.configuration.orientation == Configuration.ORIENTATION_PORTRAIT
        }
        val (rawW, rawH) = realDisplaySize()
        val device = if (portrait != rawH >= rawW) rawH to rawW else rawW to rawH
        if (res == Prefs.PORTRAIT || res == Prefs.LANDSCAPE) return device
        val (w, h) = if (res.contains("x")) {
            res.split("x").let { it[0].toInt() to it[1].toInt() }
        } else device
        if (!clamp) return w to h
        // strict decoders black-screen past their limits; advertised size is only upper bound for senders
        val (maxW, maxH) = videoRenderer.maxResolution()
        return w.coerceAtMost(maxW) to h.coerceAtMost(maxH)
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        if (newConfig.orientation == lastOrientation) return
        lastOrientation = newConfig.orientation
        if (nativeHandle == 0L || _serverState.value != ServerState.RUNNING) return
        if (!_orientationFollowsDevice()) return
        val (w, h) = _displaySize()
        NativeBridge.nativeSetDisplaySize(nativeHandle, w, h, prefs[Prefs.MAX_FPS])
        log("Advertising ${w}x${h} from next session")
    }

    private fun _failStart() {
        _unregisterAirPlayNetworkMonitor()
        _activeMdnsServices = emptyList()
        _lastMdnsIp = ""
        _mdnsRetryCount = 0
        _mdnsTracker.resetStopped()
        audioRenderer.detachEngine()
        if (nativeHandle != 0L) {
            runCatching { NativeBridge.nativeStop(nativeHandle) }
            runCatching { NativeBridge.nativeDestroy(nativeHandle) }
            nativeHandle = 0L
        }
        runCatching { usbAdvertiser?.stop() }
        usbAdvertiser = null
        runCatching { nsdManager?.release() }
        nsdManager = null
        _serverPort.value = 0
        _serverState.value = ServerState.ERROR
        _discoveryState.value = AirPlayDiscoveryState.FAILED
    }

    fun stopServer() {
        prefs.edit().putBoolean(LiteCast.PREF_RECEIVER_ENABLED, false).apply()
        _shutdown()
        ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
        foregroundStarted = false
        stopSelf()
    }

    private fun _restartServer() {
        if (!isReceiverActive) return
        _shutdown()
        _startServer(ensureServiceStarted = false)
        if (!isReceiverActive) stopSelf()
    }

    private fun _shutdown() {
        Diagnostics.sessions.shutdown()
        _stopDlna()
        _unregisterAirPlayNetworkMonitor()
        _activeMdnsServices = emptyList()
        _lastMdnsIp = ""
        _mdnsRetryCount = 0
        _discoveryState.value = _mdnsTracker.resetStopped()
        _serverPort.value = 0
        _cancelPendingMirrorGate()
        _activeMirrorSessionId.set(0L)
        _mirrorSessionId.value = 0L
        _clearPreparation()
        _clearAirPlayFailure()
        _finishNativePlay()
        _mirrorSessionActive = false
        _mirrorGateOpened = false
        _pendingMirrorAudio = null
        _playerOwner = null
        _playerResumed = false
        _playerSurfaceReady = false
        _playerWindowFocused = false
        _ownerMirrorSurfaces.clear()
        _ownerPlaybackSurfaces.clear()
        _lastPlayerLaunchAtMs = 0L
        _screenPrepForegroundOrigin = false
        _mirrorForegroundOrigin = false
        audioRenderer.detachEngine()
        if (nativeHandle != 0L) {
            NativeBridge.nativeStop(nativeHandle)
            NativeBridge.nativeDestroy(nativeHandle)
            nativeHandle = 0L
        }
        _senderEpoch.incrementAndGet()
        _handledVisualId = maxOf(_handledVisualId, _announcedPlayId, _mirrorSessionSeq.get())
        _serverEpoch++
        dacpController?.reset()
        usbAdvertiser?.stop()
        usbAdvertiser = null
        nsdManager?.release()
        nsdManager = null
        wakeLock?.takeIf { it.isHeld }?.release()
        wakeLock = null
        videoRenderer.release()
        abandonMediaAudioFocus()
        _mainHandler.removeCallbacks(_dlnaFailEnd)
        _mainHandler.removeCallbacks(_airplayFailEnd)
        _mainHandler.removeCallbacks(_slowStart)
        clearPin()
        airPlayVideoPlayer.stop()
        mediaSession?.isActive = false
        _hasAudioData.value = false
        _audioOnly.value = false
        _videoPlaybackActive.value = false
        _mirroringActive.value = false
        _videoPlaybackInfo.value = VideoPlaybackInfo()
        _videoTracks.value = VideoTracksState()
        _videoCues.value = emptyList()
        _videoPollSuppressed = false
        _coverArtBytes = null
        _trackInfo.value = TrackInfo()
        _positionMs.value = 0
        _durationMs.value = 0
        _serverState.value = ServerState.STOPPED
        _connectionCount.value = 0
        _clientVol = null
        _clientVolDriveEnd()
        _applyClientVol()
        _refreshDacpPlayer()
        log("Server stopped")
    }

    fun setVideoSurface(surface: Surface) {
        videoRenderer.setSurface(surface)
    }

    fun clearVideoSurface(surface: Surface) {
        videoRenderer.clearSurface(surface)
    }

    fun setVideoPlaybackSurface(surface: Surface) {
        airPlayVideoPlayer.setSurface(surface)
    }

    fun clearVideoPlaybackSurface(surface: Surface) {
        airPlayVideoPlayer.clearSurface(surface)
    }

    fun setVideoPlaying(playing: Boolean) {
        airPlayVideoPlayer.setPlaying(playing)
    }

    fun seekVideoTo(positionMs: Long) {
        airPlayVideoPlayer.scrub(positionMs / 1000f)
    }

    fun setVideoScrubbing(enabled: Boolean) {
        airPlayVideoPlayer.setScrubbing(enabled)
    }

    fun setVideoSpeed(speed: Float) {
        val clamped = speed.coerceAtLeast(0.1f)
        if (_isDlnaActive()) _dlnaSpeed = clamped
        airPlayVideoPlayer.setSpeed(clamped)
    }

    fun setVideoSkipSilence(enabled: Boolean) {
        airPlayVideoPlayer.setSkipSilence(enabled)
    }

    fun seekVideoBy(deltaMs: Long) {
        airPlayVideoPlayer.seekBy(deltaMs)
    }

    fun selectVideoAudioTrack(groupIndex: Int, trackIndex: Int) {
        airPlayVideoPlayer.selectAudioTrack(groupIndex, trackIndex)
    }

    fun selectVideoSubtitleTrack(groupIndex: Int, trackIndex: Int) {
        airPlayVideoPlayer.selectSubtitleTrack(groupIndex, trackIndex)
    }

    fun disableVideoSubtitles() {
        _videoCues.value = emptyList()
        airPlayVideoPlayer.disableSubtitles()
    }

    fun stopVideoPlayback() = _endVideoPlayback("AirPlay Video stopped (local)")

    fun downloadVideo() {
        _videoLocation.value?.let { videoDownloader.start(it) }
    }

    // Native callbacks arrive on the HTTP and RTP threads. Invalidate work queued before a
    // disconnect/restart, including callbacks that would otherwise run after a new /play.
    private fun _postSender(startsAudio: Boolean = false, block: () -> Unit) {
        val epoch = _senderEpoch.get()
        // Screen SETUP and the first standalone packet can arrive before the player
        // commits its idle finish. Retire their announcements even on disconnect.
        if (startsAudio) _pendingAudioStarts.incrementAndGet()
        _mainHandler.post {
            if (startsAudio) _pendingAudioStarts.decrementAndGet()
            if (epoch == _senderEpoch.get()) block()
        }
    }

    private fun _cancelPrepareTimeout() {
        _prepareTimeout?.let { _mainHandler.removeCallbacks(it) }
        _prepareTimeout = null
    }

    private fun _clearPreparation() {
        _cancelPrepareTimeout()
        _preparation.value = Preparation.NONE
    }

    private fun _prepare(phase: Preparation, id: Long = 0L) {
        _clearPreparation()
        _preparation.value = phase
        // A listener can wait indefinitely for permission to open the player. Only count
        // time spent trying to render while the foreground window owns a usable Surface.
        if (phase != Preparation.MIRROR_FRAME) _armPrepareTimeout(phase, id)
    }

    private fun _armPrepareTimeout(phase: Preparation, id: Long) {
        logAirPlayEvent("video.prepare phase=$phase id=$id limitMs=${phase.timeoutMs}")
        val timeout = Runnable {
            if (_preparation.value != phase) return@Runnable
            when (phase) {
                Preparation.POLL -> _clearPreparation()
                Preparation.SCREEN -> {
                    if (_activeMirrorSessionId.get() != 0L) return@Runnable
                    _pendingMirrorAudio = null
                    _clearPreparation()
                    Diagnostics.sessions.failedAttempt(DiagnosticProtocol.MIRROR, 0L, "screen_setup_timeout")
                    _showAirPlayFailure(R.string.lc_error_video_timeout, "screen_setup_timeout")
                }
                Preparation.MIRROR_FRAME -> {
                    _prepareTimeout = null
                    if (_mirrorGateOpened && _canDisplayMirror()) {
                        _failMirror(id, "mirror_frame_timeout", R.string.lc_error_video_timeout)
                    }
                }
                Preparation.HLS, Preparation.QUEUE -> if (id == _playId) {
                    Diagnostics.sessions.error(DiagnosticProtocol.VIDEO, _videoPlaySeq.value, "timeout_$phase")
                    _endVideoPlayback("AirPlay preparation timed out: $phase")
                    _showAirPlayFailure(R.string.lc_error_video_timeout, "timeout_$phase")
                }
                Preparation.NONE -> Unit
            }
        }
        _prepareTimeout = timeout
        _mainHandler.postDelayed(timeout, phase.timeoutMs)
    }

    private fun _clearAirPlayFailure() {
        _mainHandler.removeCallbacks(_airplayFailEnd)
        _airPlayFailure.value = null
    }

    private fun _showAirPlayFailure(message: Int, reason: String) {
        logAirPlayEvent("airplay.failed reason=$reason")
        _mainHandler.removeCallbacks(_airplayFailEnd)
        _airPlayFailure.value = getString(message)
        _mainHandler.postDelayed(_airplayFailEnd, DLNA_ERROR_LINGER_MS)
    }

    private fun _failMirror(sid: Long, reason: String, message: Int) {
        if (sid == 0L || _activeMirrorSessionId.get() != sid || sid != _mirrorSessionSeq.get() ||
            sid < _announcedPlayId) return
        // Keep the real Activity focus state while the error card is on screen.
        // A new sender can reuse this window without another onResume/focus callback.
        Diagnostics.sessions.error(DiagnosticProtocol.MIRROR, sid, reason)
        _endMirror(sid, reason)
        if (sid == _mirrorSessionSeq.get()) disconnectClients()
        _showAirPlayFailure(message, reason)
    }

    private fun _finishNativePlay() {
        val id = _playId
        if (id == 0L) return
        _playId = 0L
        // Release a held direct /play now, independently of Exo release or the error card.
        if (nativeHandle != 0L) NativeBridge.nativeUpdatePlaybackInfo(nativeHandle, 0f, -1f, 0f, false, id)
    }

    private fun _endVideoPlayback(message: String, sync: Boolean = false) {
        if (!_videoPlaybackActive.value && _playId == 0L) return
        Diagnostics.sessions.end(
            if (_videoSource.value == VideoSource.DLNA) DiagnosticProtocol.DLNA else DiagnosticProtocol.VIDEO,
            _videoPlaySeq.value, message,
        )
        logAirPlayEvent("video.end seq=${_videoPlaySeq.value} playId=$_playId reason=$message")
        _finishNativePlay()
        _clearPreparation()
        _videoPollSuppressed = true
        _videoPlaybackActive.value = false
        _videoEverReady = false
        if (_videoSource.value == VideoSource.DLNA) _releaseDlnaSession()
        _videoSource.value = VideoSource.AIRPLAY
        _videoLocation.value = null
        _videoError.value = null
        _videoTracks.value = VideoTracksState()
        _videoCues.value = emptyList()
        _mainHandler.removeCallbacks(_dlnaFailEnd)
        _mainHandler.removeCallbacks(_slowStart)
        if (sync) {
            _trace("codec.release.begin")
            airPlayVideoPlayer.stopSync()
            _trace("codec.release.done")
        } else {
            airPlayVideoPlayer.stop()
        }
        if (!_audioOnly.value && !_mirroringActive.value) {
            mediaSession?.isActive = false
            abandonMediaAudioFocus()
        }
    }

    override fun onDestroy() {
        // LiteCast (as in sony-airplay-tv): a system-initiated destroy must not persist "receiver off"
        _shutdown()
        _dlnaProbe.shutdownNow()
        _hardwareExecutor.shutdownNow()
        dacpPlayer.release()
        mediaReceiver?.let {
            try { unregisterReceiver(it) } catch (_: Exception) {}
        }
        mediaReceiver = null
        volumeReceiver?.let {
            try { unregisterReceiver(it) } catch (_: Exception) {}
        }
        volumeReceiver = null
        dacpController?.release()
        dacpController = null
        mediaSession?.release()
        mediaSession = null
        super.onDestroy()
    }

    // RaopCallbackHandler (called from native threads)

    override fun onVideoData(data: ByteArray, ntpTimeNs: Long, isH265: Boolean, runId: Long) {
        // The gate is armed synchronously, before the handler publishes the new UI state.
        if (runId == _mirrorSessionSeq.get()) {
            videoRenderer.feedFrame(data, ntpTimeNs, isH265, sessionId = runId)
        }
    }

    override fun onVideoSessionPoll() {
        _postSender {
            if (!_videoPollSuppressed && _preparation.value == Preparation.NONE &&
                !_videoPlaybackActive.value && !_mirrorSessionActive && _airPlayFailure.value == null) {
                _videoPollSuppressed = true
                _prepare(Preparation.POLL)
            }
        }
    }

    override fun onVideoPreparing(playId: Long) {
        if (playId < _announcedPlayId) return
        _announcedPlayId = playId
        _postSender {
            if (!_claimAirPlayVideo(playId)) return@_postSender
            _prepare(Preparation.HLS, playId)
            launchVisualSession()
        }
    }

    override fun onVideoPlaylistRemove(playId: Long) {
        if (playId < _announcedPlayId) return
        _announcedPlayId = playId
        _postSender {
            if (playId != _announcedPlayId || playId <= _mirrorSessionSeq.get()) return@_postSender
            if (!((_videoPlaybackActive.value && _videoSource.value == VideoSource.AIRPLAY) ||
                    _preparation.value == Preparation.HLS)
            ) return@_postSender
            _handledVisualId = maxOf(_handledVisualId, playId)
            _playId = playId
            _videoPlaybackActive.value = false
            _videoEverReady = false
            _mainHandler.removeCallbacks(_slowStart)
            _mainHandler.removeCallbacks(_dlnaFailEnd)
            _videoError.value = null
            airPlayVideoPlayer.stop()
            _prepare(Preparation.QUEUE, playId)
            logAirPlayEvent("video.playlist.remove playId=$playId seq=${_videoPlaySeq.value}")
        }
    }

    override fun onVideoPlay(location: String, startPositionSeconds: Float, playId: Long) {
        if (playId < _announcedPlayId) return
        _announcedPlayId = playId
        _postSender {
            if (playId != _announcedPlayId || playId <= _mirrorSessionSeq.get()) return@_postSender
            if ((playId == _playId && (_preparation.value == Preparation.HLS || _preparation.value == Preparation.QUEUE)) ||
                _claimAirPlayVideo(playId)) {
                _startAirPlayVideo(location, startPositionSeconds)
            }
        }
    }

    private fun _claimAirPlayVideo(id: Long): Boolean {
        // HLS playlist retrieval can complete after stop, another cast or a return to mirroring.
        if (id != _announcedPlayId || id <= _handledVisualId || id <= _mirrorSessionSeq.get()) return false
        _handledVisualId = id
        clearPin()
        _clearAirPlayFailure()
        _endVideoPlayback("Replaced by AirPlay video")
        _endMirror(_activeMirrorSessionId.get(), "url_play")
        _pendingMirrorAudio = null
        _stopStandaloneAudio()
        _playId = id
        _videoPlaySeq.value++
        Diagnostics.sessions.start(DiagnosticProtocol.VIDEO, _videoPlaySeq.value)
        _videoPollSuppressed = true
        return true
    }

    private fun _startAirPlayVideo(location: String, startPositionSeconds: Float) {
        _videoSource.value = VideoSource.AIRPLAY
        _videoError.value = null
        _videoErrorFatal.value = false
        _videoLocation.value = location
        _videoPlaybackInfo.value = VideoPlaybackInfo(positionMs = (startPositionSeconds * 1000).toLong(), buffering = true)
        _videoPlaybackAspect.value = 16f / 9f
        _videoPlaybackSize.value = null
        _videoTitle.value = ""
        _videoTracks.value = VideoTracksState()
        _videoCues.value = emptyList()
        _videoPlaybackActive.value = true
        // Buffering (including a slow source or an audio-only fallback) is not a decoder failure.
        _clearPreparation()
        _armSlowStart()
        requestMediaAudioFocus(AudioAttributes.CONTENT_TYPE_MOVIE)
        // Some TVs expose just one decoder. Queue behind the old mirror's release.
        val owner = _playId
        _hardwareExecutor.execute {
            _mainHandler.post {
                if (owner == _playId && owner == _announcedPlayId && owner > _mirrorSessionSeq.get()) {
                    airPlayVideoPlayer.play(location, startPositionSeconds)
                }
            }
        }
        launchVisualSession()
        mediaSession?.isActive = true
        logAirPlayEvent("video.play playId=$_playId seq=${_videoPlaySeq.value}")
    }

    override fun onVideoScrub(positionSeconds: Float) {
        _postSender { if (_playId != 0L && _videoPlaybackActive.value) airPlayVideoPlayer.scrub(positionSeconds) }
    }

    override fun onVideoRate(rate: Float) {
        _postSender { if (_playId != 0L && _videoPlaybackActive.value) airPlayVideoPlayer.setRate(rate) }
    }

    override fun onVideoStop(playId: Long) {
        _postSender {
            if (playId != 0L && _playId == playId) _endVideoPlayback("AirPlay sender stop")
        }
    }

    override fun onAudioFormat(ct: Int, spf: Int, usingScreen: Boolean, audioId: Long) {
        val connection = _connectionSeq.get()
        _postSender(startsAudio = usingScreen) {
            if (connection <= _cancelledScreenThrough) return@_postSender
            clearPin()
            val sid = _activeMirrorSessionId.get()
            logAirPlayEvent("audio.format ct=$ct spf=$spf usingScreen=$usingScreen sid=$sid playId=$_playId")
            // SETUP 96 can precede 110, even while a URL is playing. Keep the format across
            // the handoff. A silent companion SETUP by itself must never interrupt video.
            val setup = AudioSetup(audioId, ct, spf, usingScreen)
            _pendingMirrorAudio = setup
            if (sid != 0L && _mirrorSessionActive) {
                if (_mirrorGateOpened) {
                    _hardwareExecutor.execute {
                        if (_activeMirrorSessionId.get() != sid || !_mirrorGateOpened) return@execute
                        audioRenderer.start()
                        audioRenderer.setFormat(ct, spf)
                    }
                }
            } else if (_playId != 0L || _videoPlaybackActive.value) {
                // Keep the format for a later mirror or confirmed music stream.
                return@_postSender
            } else if (usingScreen || _preparation.value == Preparation.SCREEN) {
                if (_preparation.value != Preparation.SCREEN) {
                    _screenPrepForegroundOrigin = _isLiteCastForeground()
                    _clearAirPlayFailure()
                    _stopStandaloneAudio()
                    _prepare(Preparation.SCREEN)
                    launchVisualSession()
                }
            } else {
                _startStandaloneAudio(setup)
            }
        }
    }

    override fun onAudioDataStarted(audioId: Long) {
        _postSender(startsAudio = true) {
            val setup = _pendingMirrorAudio ?: return@_postSender
            if (setup.id != audioId) return@_postSender
            setup.receivedPayload = true
            _acceptStandaloneAudio(setup)
        }
    }

    private fun _airPlayVideoOwnsPlayer() = _playId != 0L ||
        (_videoPlaybackActive.value && _videoSource.value == VideoSource.AIRPLAY)

    private fun _identifyAudioTrack() {
        if (!_airPlayVideoOwnsPlayer()) return
        val setup = _pendingMirrorAudio ?: return
        setup.identifiedTrack = true
        // Native reports just the first payload. Metadata can arrive on either side of it.
        if (setup.receivedPayload) _acceptStandaloneAudio(setup)
    }

    private fun _acceptStandaloneAudio(setup: AudioSetup) {
        if (setup.usingScreen || _mirrorSessionActive || _connectionCount.value == 0 ||
            _mirrorSessionSeq.get() > _handledVisualId) return
        // iOS can send real ALAC packets on a companion stream during URL playback.
        // DLNA has no such companion, so a live radio stream can still take it over.
        if (_airPlayVideoOwnsPlayer() && !setup.identifiedTrack) {
            logAirPlayEvent("audio.companion playId=$_playId ct=${setup.ct}")
            return
        }
        if (_preparation.value == Preparation.SCREEN) _clearPreparation()
        // Finish Exo on main before the hardware worker opens Oboe.
        if (_videoPlaybackActive.value || _playId != 0L) {
            _endVideoPlayback("Replaced by AirPlay audio", sync = true)
        }
        if (!_audioOnly.value) _startStandaloneAudio(setup)
        _hasAudioData.value = true
        logAirPlayEvent("audio.input.first ct=${setup.ct}")
    }

    private fun _startStandaloneAudio(setup: AudioSetup) {
        _setAudioOnly(true)
        _setPlaying(true)
        requestMediaAudioFocus(AudioAttributes.CONTENT_TYPE_MUSIC)
        _hardwareExecutor.execute {
            if (!_audioOnly.value || _mirrorSessionActive || _pendingMirrorAudio !== setup) return@execute
            audioRenderer.start()
            audioRenderer.setFormat(setup.ct, setup.spf)
        }
    }

    private fun _stopStandaloneAudio() {
        if (!_audioOnly.value) return
        _setAudioOnly(false)
        _hardwareExecutor.execute { if (!_audioOnly.value && !_mirrorSessionActive) audioRenderer.stop() }
        abandonMediaAudioFocus()
    }

    override fun onVideoSize(srcW: Float, srcH: Float, w: Float, h: Float, runId: Long) {
        if (runId != _mirrorSessionSeq.get() || w <= 0 || h <= 0) return
        videoRenderer.setResolution(w.toInt(), h.toInt(), sessionId = runId)
        _postSender {
            if (runId != _activeMirrorSessionId.get()) return@_postSender
            _videoAspect.value = w / h
            _videoResolution.value = "${w.toInt()}x${h.toInt()}"
            log("Video size: ${srcW}x$srcH -> ${w}x$h")
        }
    }

    override fun onClientVolume(db: Float) {
        val frac = _dbToFrac(db)
        _clientVol = frac
        Log.d(TAG, "sender volume ${db}dB, frac $frac")
        _mainHandler.post {
            val driving = _clientVolTarget >= 0f
            if (driving) _clientVolStep()
            if (!driving || !_syncClientVol) _applyClientVol()
        }
    }

    override fun onClientVolumeQuery(): Float {
        val db = _fracToDb(_clientVolExpected())
        Log.d(TAG, "sender volume query -> ${db}dB")
        return db
    }

    private fun _clientVolExpected(): Float = if (_syncClientVol) _serverVolFrac() else _clientVol ?: 1f

    fun clientVolume(): Float = _clientVol ?: _clientVolExpected()

    // synced: receiver volume broadcast then drives sender
    fun setClientVolume(frac: Float) {
        if (_syncClientVol) {
            audioManager.setStreamVolume(AudioManager.STREAM_MUSIC, _serverVolIdx(frac), 0)
            return
        }
        _driveClientVol(frac, if (frac > clientVolume()) 1 else -1)
    }

    private fun _applyClientVol() {
        val frac = _clientVol
        if (!_syncClientVol) {
            _setClientGain(_clientGain(frac ?: 1f))
            return
        }
        _setClientGain(1f)
        if (frac == null) return
        val cur = audioManager.getStreamVolume(AudioManager.STREAM_MUSIC)
        val idx = _serverVolIdx(frac)
        _serverPreZeroIdx = if (idx == 0) (if (_serverPreZeroIdx < 0) cur else _serverPreZeroIdx) else -1
        if (idx != cur) {
            _pendingServerVolEchoes++
            audioManager.setStreamVolume(AudioManager.STREAM_MUSIC, idx, 0)
        }
    }

    private fun _setClientGain(gain: Float) {
        if (gain == audioRenderer.clientGain) return
        audioRenderer.setClientGain(gain)
        airPlayVideoPlayer.setClientGain(gain)
    }

    private fun _serverVolMax() = audioManager.getStreamMaxVolume(AudioManager.STREAM_MUSIC)
    private fun _serverVolIdx(frac: Float) = (frac * _serverVolMax()).roundToInt()
    private fun _serverVolFrac(): Float {
        val max = _serverVolMax()
        return if (max <= 0) 1f else audioManager.getStreamVolume(AudioManager.STREAM_MUSIC).toFloat() / max
    }

    private fun _driveClientVol(target: Float, hint: Int) {
        val active = _clientVolTarget >= 0f
        _clientVolTarget = target
        _clientVolHint = hint
        _clientVolDir = 0
        _clientVolSteps = 0
        if (!active) _clientVolStep()
    }

    private fun _clientVolStep() {
        _mainHandler.removeCallbacks(_clientVolTimeout)
        val target = _clientVolTarget
        if (target < 0f) return
        val frac = _clientVol
        val want = when {
            frac == null -> _clientVolHint
            abs(target - frac) <= CLIENT_VOL_EPS -> 0
            target > frac -> 1
            else -> -1
        }
        if (want == 0 || (_clientVolDir != 0 && want != _clientVolDir) || _clientVolSteps >= CLIENT_VOL_MAX_STEPS) {
            _clientVolDriveEnd()
            return
        }
        _clientVolDir = want
        _clientVolSteps++
        if (want > 0) dacpController?.volumeUp() else dacpController?.volumeDown()
        _mainHandler.postDelayed(_clientVolTimeout, CLIENT_VOL_TIMEOUT_MS)
    }

    private fun _clientVolDriveEnd() {
        _mainHandler.removeCallbacks(_clientVolTimeout)
        if (_clientVolTarget >= 0f) Log.d(TAG, "sender volume drive done: sender $_clientVol, target $_clientVolTarget")
        _clientVolTarget = -1f
        _clientVolDir = 0
    }

    override fun onConnectionInit() {
        _connectionSeq.incrementAndGet()
        val count = _connectionCount.updateAndGet { it + 1 }
        log("Sender connected ($count)")
        // LiteCast: senders probe /info when the AirPlay list opens; only real sessions pop the UI
        if (count == 1) log("Sender probing")
    }

    override fun onConnectionDestroy() {
        val count = _connectionCount.updateAndGet { (it - 1).coerceAtLeast(0) }
        if (count == 0) _senderDisconnected("disconnect")
        log("Sender disconnected ($count)")
    }

    override fun onSenderReplaced() = _senderDisconnected("sender_replaced")

    private fun _senderDisconnected(reason: String) {
        val epoch = _senderEpoch.incrementAndGet()
        val sid = _activeMirrorSessionId.get()
        val video = _videoPlaySeq.value
        val announced = _mirrorSessionSeq.get()
        val retiredPlay = _announcedPlayId
        _mainHandler.post {
            if (_senderEpoch.get() != epoch) return@post
            _handledVisualId = maxOf(_handledVisualId, retiredPlay, announced)
            clearPin()
            if (_videoSource.value == VideoSource.AIRPLAY && _videoPlaySeq.value == video) {
                _endVideoPlayback("AirPlay $reason")
            }
            _endMirror(sid, reason)
            // The worker may have armed the gate just before its queued start was invalidated.
            if (announced != 0L && announced != sid && announced == videoRenderer.currentSessionId()) {
                videoRenderer.beginTeardown(announced)
                _hardwareExecutor.execute { videoRenderer.stopSession(announced) }
            }
            if (!_mirrorSessionActive && _playId == 0L) {
                _clearPreparation()
                _pendingMirrorAudio = null
                _videoPollSuppressed = false
                _hasAudioData.value = false
                _audioOnly.value = false
                if (!_videoPlaybackActive.value) {
                    mediaSession?.isActive = false
                    abandonMediaAudioFocus()
                }
                _hardwareExecutor.execute {
                    if (_senderEpoch.get() == epoch && !_mirrorSessionActive && !_audioOnly.value) audioRenderer.stop()
                }
            }
            _coverArtBytes = null
            _trackInfo.value = TrackInfo()
            _positionMs.value = 0
            _durationMs.value = 0
            dacpController?.reset()
            _clientVol = null
            _clientVolDriveEnd()
            if (_serverPreZeroIdx >= 0) {
                audioManager.setStreamVolume(AudioManager.STREAM_MUSIC, _serverPreZeroIdx, 0)
                _serverPreZeroIdx = -1
            }
            _applyClientVol()
            _refreshDacpPlayer()
            _updateMediaNotification()
        }
    }

    override fun onConnectionReset(reason: Int) {
        log("Connection reset: $reason")
    }

    override fun onDisplayPin(pin: String) {
        if (_lastPin == pin) return
        _lastPin = pin
        pinCallback?.invoke(pin)
        launchVisualSession()
        _updateMediaNotification()
    }

    override fun onMetadata(data: ByteArray) {
        val map = DmapParser.parse(data)
        _postSender {
            val info = TrackInfo.fromDmap(map, _trackInfo.value.coverArt)
            _trackInfo.value = info
            if (info.durationMs > 0) _durationMs.value = info.durationMs
            if (info.title.isNotBlank() || info.durationMs > 0) _identifyAudioTrack()
            _updateMediaMetadata()
            _refreshDacpPlayer()
            log("Track metadata received")
        }
    }

    override fun onCoverArt(data: ByteArray) {
        // LiteCast: senders with car lyrics can resend the same cover with every line. Skip the decode and redraw.
        val repeated = data.contentEquals(_coverArtBytes)
        val decoded = if (repeated) null else BitmapFactory.decodeByteArray(data, 0, data.size) ?: return
        _postSender {
            // Compared again: another cover or a reset may have been queued before this callback.
            if (repeated && data.contentEquals(_coverArtBytes) && _trackInfo.value.coverArt != null) return@_postSender
            val bmp = decoded ?: BitmapFactory.decodeByteArray(data, 0, data.size) ?: return@_postSender
            _coverArtBytes = data
            _trackInfo.value = _trackInfo.value.copy(coverArt = bmp)
            _updateMediaMetadata()
            _refreshDacpPlayer()
        }
    }

    override fun onProgress(start: Long, curr: Long, end: Long) {
        val rate = 44100.0
        val posMs = ((curr - start) / rate * 1000).toLong().coerceAtLeast(0)
        val durMs = ((end - start) / rate * 1000).toLong().coerceAtLeast(0)
        // pause/resume transitions emit degenerate progress; keep the last good value
        if (durMs <= 0) return
        _postSender {
            _positionMs.value = posMs
            _durationMs.value = durMs
            _identifyAudioTrack()
            _progressBaseMs = posMs
            _progressBaseTime = SystemClock.elapsedRealtime()
            _progressReports.value++
            _playing.value = true
            _updatePlaybackState()
            _refreshDacpPlayer()
        }
    }

    override fun onAudioTeardown() {
        _postSender {
            _pendingMirrorAudio = null
            _hasAudioData.value = false
            if (_preparation.value == Preparation.SCREEN) {
                _screenPrepForegroundOrigin = false
                _clearPreparation()
            }
            if (_audioOnly.value) {
                _setPlaying(false)
                // A paused music track remains resumable. A silent companion has no such UI.
                if (!isMusicSession(true, _connectionCount.value, _trackInfo.value.title, _durationMs.value, false)) {
                    _stopStandaloneAudio()
                }
            }
        }
    }

    override fun onDacpId(dacpId: String, activeRemote: String) {
        dacpController?.update(dacpId, activeRemote)
        log("DACP controller updated")
    }

    override fun onMirrorError(runId: Long, reason: Int) {
        // Listener failures are followed immediately by a native disconnect. Keep the
        // failure card across that disconnect, but never a receiver restart or newer cast.
        val server = _serverEpoch
        val connection = _connectionSeq.get()
        _mainHandler.post {
            if (server != _serverEpoch || connection <= _cancelledScreenThrough) return@post
            if (runId < _mirrorSessionSeq.get() || runId <= _announcedPlayId) return@post
            if (reason == 1 || reason == 2) {
                // Socket/thread creation failed before the listener ever became active.
                if (_activeMirrorSessionId.get() != 0L || _videoPlaybackActive.value || _playId != 0L) return@post
                clearPin()
                _mirrorSessionSeq.set(runId)
                _handledVisualId = runId
                _clearPreparation()
                _pendingMirrorAudio = null
                Diagnostics.sessions.failedAttempt(DiagnosticProtocol.MIRROR, runId, "mirror_start_$reason")
                _showAirPlayFailure(R.string.lc_error_mirror_start, "mirror_start_$reason")
                launchVisualSession()
            } else {
                _failMirror(runId, "mirror_stream_$reason",
                    if (reason == 3) R.string.lc_error_decode else R.string.lc_error_network)
            }
        }
    }

    override fun onMirrorRunning(running: Boolean, runId: Long) {
        if (!running) {
            _postSender { _endMirror(runId, "stream_stopped") }
            return
        }
        // The HTTP worker announces listeners in order. Buffer the first SPS/IDR immediately,
        // but serialize ownership changes with timeout, disconnect, /play and DLNA on main.
        if (runId <= _mirrorSessionSeq.get() || runId <= _announcedPlayId) return
        val connection = _connectionSeq.get()
        _mirrorSessionSeq.set(runId)
        videoRenderer.armSessionGate(runId)
        _postSender {
            if (runId != _mirrorSessionSeq.get()) return@_postSender
            if (runId <= _announcedPlayId || connection <= _cancelledScreenThrough) {
                _handledVisualId = maxOf(_handledVisualId, runId)
                videoRenderer.beginTeardown(runId)
                _hardwareExecutor.execute { videoRenderer.stopSession(runId) }
                return@_postSender
            }
            _handledVisualId = runId
            _cancelPendingMirrorGate()
            val previous = _activeMirrorSessionId.getAndSet(runId)
            if (previous != 0L) logAirPlayEvent("mirror.session.end sid=$previous reason=replaced")
            _mirrorForegroundOrigin = if (_preparation.value == Preparation.SCREEN) {
                _screenPrepForegroundOrigin
            } else {
                _isLiteCastForeground()
            }
            _screenPrepForegroundOrigin = false
            _mirrorSessionId.value = runId
            _mirrorSessionActive = true
            _mirrorGateOpened = false
            Diagnostics.sessions.start(DiagnosticProtocol.MIRROR, runId)
            _trace("mirror.session.start")
            logAirPlayEvent("mirror.session.start sid=$runId reason=setup_110")
            clearPin()
            _clearAirPlayFailure()
            _endVideoPlayback("Replaced by mirroring")
            _setAudioOnly(false)
            _mirroringActive.value = true
            _prepare(Preparation.MIRROR_FRAME, runId)
            requestMediaAudioFocus(AudioAttributes.CONTENT_TYPE_MOVIE)
            _trace("player.launch")
            logAirPlayEvent("player.launch sid=$runId resumed=$_playerResumed")
            launchVisualSession()
            _maybeArmMirrorGate()
        }
    }

    private fun _endMirror(sid: Long, reason: String) {
        if (sid == 0L || !_activeMirrorSessionId.compareAndSet(sid, 0L)) return
        Diagnostics.sessions.end(DiagnosticProtocol.MIRROR, sid, reason)
        _mirrorSessionActive = false
        _mirrorGateOpened = false
        _mirrorForegroundOrigin = false
        _pendingMirrorAudio = null
        _mirrorSessionId.value = 0L
        _mirroringActive.value = false
        _cancelPendingMirrorGate()
        if (_preparation.value == Preparation.MIRROR_FRAME) _clearPreparation()
        videoRenderer.beginTeardown(sid)
        _hardwareExecutor.execute {
            videoRenderer.stopSession(sid)
            if (_mirrorSessionSeq.get() == sid && !_audioOnly.value) audioRenderer.stop()
        }
        if (!_videoPlaybackActive.value && !_audioOnly.value) abandonMediaAudioFocus()
        logAirPlayEvent("mirror.session.end sid=$sid reason=$reason")
    }

    private fun _setAudioOnly(audioOnly: Boolean) {
        val prev = _audioOnly.value
        if (!audioOnly) _hasAudioData.value = false
        _audioOnly.value = audioOnly
        _refreshDacpPlayer()
        if (audioOnly && !prev) {
            mediaSession?.isActive = true
            log("Audio mode")
        } else if (!audioOnly && prev) {
            mediaSession?.isActive = false
            _coverArtBytes = null
            _trackInfo.value = TrackInfo()
            _positionMs.value = 0
            _durationMs.value = 0
            _updateMediaNotification()
            log("Mirror mode")
        }
    }

    private fun _updateMediaMetadata() {
        val info = _trackInfo.value
        val builder = MediaMetadataCompat.Builder()
            .putString(MediaMetadataCompat.METADATA_KEY_TITLE, info.title)
            .putString(MediaMetadataCompat.METADATA_KEY_ARTIST, info.artist)
            .putString(MediaMetadataCompat.METADATA_KEY_ALBUM, info.album)
            .putLong(MediaMetadataCompat.METADATA_KEY_DURATION, _durationMs.value)
        info.coverArt?.let { builder.putBitmap(MediaMetadataCompat.METADATA_KEY_ALBUM_ART, it) }
        mediaSession?.setMetadata(builder.build())
        _updateMediaNotification()
    }

    fun togglePlayPause() {
        val nowPlaying = !_playing.value
        _setPlaying(nowPlaying)
        dacpController?.let { if (nowPlaying) it.play() else it.pause() }
    }

    private fun _setPlaying(playing: Boolean) {
        if (!playing) {
            // capture extrapolated position before flipping _playing to false
            _positionMs.value = currentPositionMs()
            _progressBaseTime = 0
        }
        _playing.value = playing
        _refreshDacpPlayer()
        if (playing) {
            // resume extrapolation from current position
            _progressBaseMs = _positionMs.value
            _progressBaseTime = SystemClock.elapsedRealtime()
        }
        _updatePlaybackState()
    }

    private fun _updatePlaybackState() {
        // the sender's silent raop audio session must not overwrite video session state
        if (_videoPlaybackActive.value) return
        val isPlaying = _playing.value
        val pbState = if (isPlaying) PlaybackStateCompat.STATE_PLAYING else PlaybackStateCompat.STATE_PAUSED
        val speed = if (isPlaying) 1f else 0f
        val state = PlaybackStateCompat.Builder()
            .setActions(
                PlaybackStateCompat.ACTION_PLAY or
                    PlaybackStateCompat.ACTION_PAUSE or
                    PlaybackStateCompat.ACTION_PLAY_PAUSE or
                    PlaybackStateCompat.ACTION_SKIP_TO_NEXT or
                    PlaybackStateCompat.ACTION_SKIP_TO_PREVIOUS
            )
            .setState(pbState, _positionMs.value, speed, SystemClock.elapsedRealtime())
            .build()
        mediaSession?.setPlaybackState(state)
        _updateMediaNotification()
    }

    // consumers extrapolate position from (position, speed, updateTime): push only discontinuities
    private fun _updateVideoPlaybackState(positionSeconds: Float, rate: Float) {
        val playing = rate > 0f
        val posMs = (positionSeconds * 1000).toLong()
        val now = SystemClock.elapsedRealtime()
        val expectedMs = _lastVideoStatePosMs +
            if (_lastVideoStateRate > 0f) ((now - _lastVideoStateAtMs) * _lastVideoStateRate).toLong() else 0L
        if (rate == _lastVideoStateRate && abs(posMs - expectedMs) < 1000) return
        _lastVideoStateRate = rate
        _lastVideoStatePosMs = posMs
        _lastVideoStateAtMs = now
        val state = PlaybackStateCompat.Builder()
            .setActions(
                PlaybackStateCompat.ACTION_PLAY or
                    PlaybackStateCompat.ACTION_PAUSE or
                    PlaybackStateCompat.ACTION_PLAY_PAUSE or
                    PlaybackStateCompat.ACTION_STOP or
                    PlaybackStateCompat.ACTION_FAST_FORWARD or
                    PlaybackStateCompat.ACTION_REWIND or
                    PlaybackStateCompat.ACTION_SEEK_TO
            )
            .setState(
                if (playing) PlaybackStateCompat.STATE_PLAYING else PlaybackStateCompat.STATE_PAUSED,
                posMs,
                rate,
                now
            )
            .build()
        mediaSession?.setPlaybackState(state)
    }

    private var _lastVideoStateRate = -1f
    private var _lastVideoStatePosMs = 0L
    private var _lastVideoStateAtMs = 0L

    private fun _refreshDacpPlayer() {
        _mainHandler.post { dacpPlayer.refresh() }
    }

    private fun clearPin() {
        _lastPin = null
        pinCallback?.invoke(null)
        _updateMediaNotification()
    }

    fun collectDebugInfo() = DebugInfo(
        videoCodec = videoRenderer.codecName,
        videoRes = _videoResolution.value,
        videoFps = videoRenderer.fps,
        videoBitrate = videoRenderer.bitrateBps,
        videoFrames = videoRenderer.frameCount,
        droppedFrames = videoRenderer.droppedFrames,
        framePacingJitterUs = videoRenderer.framePacingJitterUs,
        audioCodec = audioRenderer.codecLabel,
        serverVolume = _serverVolMax().let { max ->
            if (max <= 0) 0 else 100 * audioManager.getStreamVolume(AudioManager.STREAM_MUSIC) / max
        },
        clientVolume = (100 * clientVolume()).roundToInt(),
        audio = audioRenderer.audioDebug(),
        connections = _connectionCount.value,
    )

    // ---------------------------------------------------------------- LiteCast: DLNA + TV controls

    /** Ends mirroring/audio sessions from the TV side (remote's Back key). */
    open fun disconnectClients() {
        if (nativeHandle != 0L) NativeBridge.nativeDisconnectClients(nativeHandle)
    }

    fun dlnaAddress(): String = dlnaRenderer?.address.orEmpty()

    fun setDlnaEnabled(enabled: Boolean) {
        prefs.edit().putBoolean(LiteCast.PREF_DLNA_ENABLED, enabled).apply()
        if (!enabled) {
            if (_isDlnaActive()) _endVideoPlayback("DLNA turned off")
            _stopDlna()
        } else if (prefs.getBoolean(LiteCast.PREF_RECEIVER_ENABLED, true) && hasLocalNetwork()) {
            _tryStartDlna(prefs[Prefs.SERVER_NAME])
        }
        if (isReceiverActive && !foregroundStarted) {
            _ensureReceiverWakeLock()
            _promoteReceiverToForeground(ensureServiceStarted = true)
        } else if (!isReceiverActive && foregroundStarted) {
            ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
            foregroundStarted = false
            wakeLock?.takeIf { it.isHeld }?.release()
            wakeLock = null
            stopSelf()
        }
    }

    private fun _startDlna(name: String) {
        if (!prefs.getBoolean(LiteCast.PREF_DLNA_ENABLED, true) || dlnaRenderer != null) return
        val renderer = DlnaRenderer(
            context = applicationContext,
            uuid = LiteCast.dlnaUuid(prefs),
            friendlyName = { prefs[Prefs.SERVER_NAME].ifBlank { name } },
            version = LiteCast.versionName(this),
            host = _dlnaHost,
            log = ::logDlna,
        )
        renderer.onStatusChanged = { if (dlnaRenderer === renderer) _dlnaStatus.value = it }
        dlnaRenderer = renderer
        renderer.start()
    }

    private fun _stopDlna() {
        _mainHandler.removeCallbacks(_dlnaRetry)
        dlnaRenderer?.release()
        dlnaRenderer = null
        _dlnaStatus.value = DlnaRenderer.Status.STOPPED
    }

    private fun _isDlnaActive() = _videoPlaybackActive.value && _videoSource.value == VideoSource.DLNA

    private var _dlnaLoadId = -1L

    private val _dlnaHost = object : AvTransport.Host {
        override fun dlnaLoad(uri: String, title: String, mime: String, autoPlay: Boolean) {
            val loadId = dlnaRenderer?.transport?.currentLoadId() ?: -1L
            _mainHandler.post { _startDlnaPlayback(uri, title, mime, autoPlay, loadId) }
        }
        override fun dlnaSetPlaying(playing: Boolean) {
            _mainHandler.post { if (_isDlnaActive()) airPlayVideoPlayer.setPlaying(playing) }
        }
        override fun dlnaStop() {
            val loadId = dlnaRenderer?.transport?.currentLoadId() ?: -1L
            _mainHandler.post {
                if (_isDlnaActive() && (loadId < 0L || loadId == _dlnaLoadId)) {
                    _endVideoPlayback("DLNA stopped by sender")
                }
            }
        }
        override fun dlnaSeek(positionMs: Long) {
            _mainHandler.post { if (_isDlnaActive()) airPlayVideoPlayer.scrub(positionMs / 1000f) }
        }
        override fun dlnaSetSpeed(speed: Float) {
            _mainHandler.post {
                if (_isDlnaActive()) {
                    val clamped = speed.coerceAtLeast(0.1f)
                    _dlnaSpeed = clamped
                    airPlayVideoPlayer.setSpeed(clamped)
                }
            }
        }
    }

    private fun _dlnaOptions(playWhenReady: Boolean, speed: Float = 1f) = PlayOptions(
        mimeType = _dlnaMime.ifEmpty { null },
        userAgent = MediaProbe.USER_AGENT,
        title = _dlnaTitle,
        liveTargetOffsetMs = DLNA_LIVE_OFFSET_MS,
        playWhenReady = playWhenReady,
        speed = speed,
    )

    private fun _startDlnaPlayback(uri: String, title: String, mime: String, autoPlay: Boolean, loadId: Long = -1L) {
        _mainHandler.removeCallbacks(_dlnaRetry)
        _mainHandler.removeCallbacks(_dlnaFailEnd)
        clearPin()
        _clearAirPlayFailure()
        _clearPreparation()
        _finishNativePlay()
        _endMirror(_activeMirrorSessionId.get(), "dlna")
        _pendingMirrorAudio = null
        _stopStandaloneAudio()
        if (_connectionCount.value > 0) disconnectClients() // newest cast wins
        _dlnaLoadId = loadId
        _dlnaUri = uri
        _dlnaTitle = title
        _dlnaMediaMetadata.value = null
        _dlnaMime = mime
        _dlnaSpeed = 1f
        _dlnaRetries = 0
        _dlnaProbed = false
        _dlnaFailing = false
        _dlnaPlayingSince = 0L
        _videoSource.value = VideoSource.DLNA
        _videoError.value = null
        _videoLocation.value = null
        _videoPlaySeq.value++
        Diagnostics.sessions.start(DiagnosticProtocol.DLNA, _videoPlaySeq.value)
        _videoPollSuppressed = true
        _videoPlaybackInfo.value = VideoPlaybackInfo(playing = autoPlay)
        _videoPlaybackAspect.value = 16f / 9f
        _videoPlaybackSize.value = null
        _videoTitle.value = title
        _videoTracks.value = VideoTracksState()
        _videoCues.value = emptyList()
        _videoPlaybackActive.value = true
        _armSlowStart()
        requestMediaAudioFocus(AudioAttributes.CONTENT_TYPE_MOVIE)
        airPlayVideoPlayer.play(uri, 0f, _dlnaOptions(autoPlay))
        launchVisualSession()
        mediaSession?.isActive = true
        logDlna("DLNA play")
    }

    private fun _onDlnaSnapshot(snapshot: io.github.jqssun.airplay.renderer.PlaybackSnapshot) {
        val now = SystemClock.elapsedRealtime()
        if (snapshot.playerReady && snapshot.playWhenReady) {
            if (_dlnaPlayingSince == 0L) _dlnaPlayingSince = now
            // a minute of healthy playback earns a fresh retry budget
            if (now - _dlnaPlayingSince > 60_000) _dlnaRetries = 0
            if (_videoError.value != null && !_dlnaFailing) _videoError.value = null
        } else {
            _dlnaPlayingSince = 0L
        }
        dlnaRenderer?.transport?.onSnapshot(
            AvTransport.Snapshot(
                positionMs = (snapshot.position * 1000).toLong(),
                durationMs = (snapshot.duration * 1000).toLong(),
                playWhenReady = snapshot.playWhenReady,
                ready = snapshot.playerReady,
                buffering = snapshot.buffering,
                live = snapshot.live,
                seekable = snapshot.seekable,
                speed = snapshot.speed,
            ),
            _dlnaLoadId,
        )
    }

    private var _dlnaFailing = false

    private fun _releaseDlnaSession() {
        _dlnaMediaMetadata.value = null
        _dlnaSpeed = 1f
        _mainHandler.removeCallbacks(_dlnaRetry)
        _mainHandler.removeCallbacks(_dlnaFailEnd)
        _dlnaFailing = false
        dlnaRenderer?.transport?.onInactive(_dlnaLoadId)
    }

    private fun _armSlowStart() {
        _videoEverReady = false
        _mainHandler.removeCallbacks(_slowStart)
        _mainHandler.postDelayed(_slowStart, SLOW_START_MS)
    }

    private fun _onVideoError(error: PlaybackException): Boolean {
        if (_videoPlaybackActive.value && _videoSource.value == VideoSource.AIRPLAY) {
            val status = _httpStatus(error)
            Diagnostics.sessions.error(DiagnosticProtocol.VIDEO, _videoPlaySeq.value, error.errorCodeName, status)
            val message = when {
                status in EXPIRED_STATUS -> R.string.lc_error_link_expired
                error.errorCode in 2000..2999 -> R.string.lc_error_unreachable
                error.errorCode in 4000..4999 -> R.string.lc_error_decode
                else -> R.string.lc_error_unplayable
            }
            _endVideoPlayback("AirPlay player error")
            _showAirPlayFailure(message, error.errorCodeName)
            return true
        }
        if (!_isDlnaActive()) return false
        val status = _httpStatus(error)
        Diagnostics.sessions.error(DiagnosticProtocol.DLNA, _videoPlaySeq.value, error.errorCodeName, status)
        when {
            status in EXPIRED_STATUS -> _failDlna(getString(R.string.lc_error_link_expired))
            !_dlnaProbed && error.errorCode in PlaybackException.ERROR_CODE_PARSING_CONTAINER_MALFORMED..PlaybackException.ERROR_CODE_PARSING_MANIFEST_UNSUPPORTED -> _probeDlna()
            error.errorCode in 2000..2999 -> _scheduleDlnaRetry()
            error.errorCode in 4000..4999 -> _failDlna(getString(R.string.lc_error_decode))
            else -> _failDlna(getString(R.string.lc_error_unplayable))
        }
        logDlna("DLNA error ${AirPlayVideoPlayer.errorSummary(error)}")
        return true
    }

    private fun _scheduleDlnaRetry() {
        if (_dlnaRetries >= DLNA_RETRY_DELAYS_S.size) {
            _failDlna(getString(R.string.lc_error_network))
            return
        }
        val delay = DLNA_RETRY_DELAYS_S[_dlnaRetries++]
        logDlna("DLNA retry $_dlnaRetries scheduled in ${delay}s")
        _videoErrorFatal.value = false
        _videoError.value = getString(R.string.lc_error_retrying, delay)
        _mainHandler.removeCallbacks(_dlnaRetry)
        _mainHandler.postDelayed(_dlnaRetry, delay * 1000L)
    }

    private fun _retryDlna() {
        if (!_isDlnaActive()) return
        val info = _videoPlaybackInfo.value
        val resumeAt = if (info.durationMs > 0) info.positionMs / 1000f else 0f
        val resumeSpeed = if (info.live) 1f else _dlnaSpeed
        airPlayVideoPlayer.play(_dlnaUri, resumeAt, _dlnaOptions(playWhenReady = true, speed = resumeSpeed))
        logDlna("DLNA retry $_dlnaRetries")
    }

    private fun _probeDlna() {
        _dlnaProbed = true
        _videoErrorFatal.value = false
        _videoError.value = getString(R.string.lc_error_probing)
        val uri = _dlnaUri
        val seq = _videoPlaySeq.value
        _dlnaProbe.execute {
            LanProxyBypass.install()
            val result = runCatching { MediaProbe.fetch(uri) }
                .onFailure { logDlna("DLNA format probe failed cause=${it.javaClass.simpleName}") }.getOrNull()
            if (result != null && result.status() !in 200..299) logDlna("DLNA format probe HTTP=${result.status()}")
            _mainHandler.post {
                if (!_isDlnaActive() || _videoPlaySeq.value != seq || uri != _dlnaUri) return@post
                if (result != null && result.status() in 400..599) {
                    Diagnostics.sessions.error(DiagnosticProtocol.DLNA, seq, "probe", result.status())
                }
                val format = result?.format()
                when {
                    result == null || format == null -> _failDlna(getString(R.string.lc_error_unplayable))
                    result.status() in EXPIRED_STATUS -> _failDlna(getString(R.string.lc_error_link_expired))
                    result.status() !in 200..299 -> _scheduleDlnaRetry()
                    format.nonMedia() -> _failDlna(getString(R.string.lc_error_not_media))
                    format.mime().isNotEmpty() && !format.mime().equals(_dlnaMime, ignoreCase = true) -> {
                        _dlnaMime = format.mime()
                        _videoError.value = null
                        logDlna("DLNA format corrected to ${format.kind()}")
                        val resumeSpeed = if (_videoPlaybackInfo.value.live) 1f else _dlnaSpeed
                        airPlayVideoPlayer.play(_dlnaUri, 0f, _dlnaOptions(playWhenReady = true, speed = resumeSpeed))
                    }
                    else -> _failDlna(getString(R.string.lc_error_unplayable))
                }
            }
        }
    }

    private fun _failDlna(message: String) {
        logDlna("DLNA AVTransport ERROR_OCCURRED: $message")
        _mainHandler.removeCallbacks(_dlnaRetry)
        _dlnaFailing = true
        _videoErrorFatal.value = true
        _videoError.value = message
        dlnaRenderer?.transport?.onError(_dlnaLoadId)
        _mainHandler.removeCallbacks(_dlnaFailEnd)
        _mainHandler.postDelayed(_dlnaFailEnd, DLNA_ERROR_LINGER_MS)
    }

    private fun _httpStatus(error: Throwable): Int {
        var e: Throwable? = error
        while (e != null) {
            if (e is HttpDataSource.InvalidResponseCodeException) return e.responseCode
            e = e.cause
        }
        return 0
    }

    // helpers

    // Always use a LiteCast-exclusive persisted Locally Administered Unicast MAC (LAA) so
    // AirPlay `deviceid` and `_raop._tcp` hwAddr never collide with a TV's built-in AirPlay service
    // (on Android 5.x/API 22, NetworkInterface.hardwareAddress exposes the TV's real wlan0/eth0 MAC).
    private fun getHwAddr(): ByteArray = AirPlayIdentity.loadOrCreateMac(prefs)

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
        val channel = NotificationChannel(
            CHANNEL_ID,
            getString(R.string.notification_channel),
            NotificationManager.IMPORTANCE_LOW
        )
        (getSystemService(NOTIFICATION_SERVICE) as NotificationManager).createNotificationChannel(channel)
    }

    private fun buildNotification(): Notification {
        return _buildMediaNotification()
    }

    private fun promoteToForeground() {
        ServiceCompat.startForeground(
            this,
            NOTIFICATION_ID,
            buildNotification(),
            ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE
        )
        foregroundStarted = true
    }

    private fun shouldLaunchOnConnect(): Boolean {
        return prefs[Prefs.LAUNCH_ON_CONNECT]
    }

    private fun _buildMediaNotification(): Notification {
        val intent = LiteCast.homeIntent(this)
        val pi = PendingIntent.getActivity(this, 0, intent, PendingIntent.FLAG_IMMUTABLE)
        val info = _trackInfo.value
        val isAudio = _audioOnly.value && info.title.isNotEmpty()

        val builder = NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.ic_media_play)
            .setContentIntent(pi)
            .setOngoing(true)

        if (isAudio) {
            builder.setContentTitle(info.title).setContentText(info.artist).setSubText(info.album)
            info.coverArt?.let { builder.setLargeIcon(it) }
            mediaSession?.sessionToken?.let { token ->
                builder.setStyle(
                    MediaNotificationCompat.MediaStyle()
                        .setMediaSession(token)
                        .setShowActionsInCompactView(0, 1, 2)
                )
                // transport action buttons
                builder.addAction(android.R.drawable.ic_media_previous, "Prev", _mediaAction(ACTION_PREV))
                builder.addAction(android.R.drawable.ic_media_pause, "Pause", _mediaAction(ACTION_PLAY_PAUSE))
                builder.addAction(android.R.drawable.ic_media_next, "Next", _mediaAction(ACTION_NEXT))
            }
        } else {
            if (_lastPin != null) {
                builder.setContentTitle(getString(R.string.notification_pin_title))
                    .setContentText(getString(R.string.notification_pin_text, _lastPin))
            } else {
                builder.setContentTitle(getString(R.string.notification_title))
                    .setContentText(getString(R.string.notification_text))
            }
        }
        return builder.build()
    }

    private fun launchVisualSession() {
        _mainHandler.post {
            if (_lastPin == null && !currentCastMode().canReturn && _airPlayFailure.value == null) return@post
            val now = SystemClock.elapsedRealtime()
            // LiteCast: a second singleTask launch pauses the player on some TVs.
            if (!shouldLaunchPlayerActivity(
                    launchOnConnect = shouldLaunchOnConnect(),
                    playerResumed = _playerResumed,
                    nowMs = now,
                    lastLaunchMs = _lastPlayerLaunchAtMs,
                )
            ) {
                _trace("player.launch.skip")
                return@post
            }
            _lastPlayerLaunchAtMs = now.coerceAtLeast(1L)
            // LiteCast: the full-screen TV player replaces the upstream activity
            val launchIntent = LiteCast.playerIntent(this)
            try {
                startActivity(launchIntent)
            } catch (e: Exception) {
                _lastPlayerLaunchAtMs = 0L
                Log.w(TAG, "Failed to launch activity", e)
            }
        }
    }

    private fun _mediaAction(action: String): PendingIntent {
        val intent = Intent(action).setPackage(packageName)
        return PendingIntent.getBroadcast(
            this,
            action.hashCode(),
            intent,
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
    }

    private fun _updateMediaNotification() {
        if (!isReceiverActive) return
        val nm = getSystemService(NOTIFICATION_SERVICE) as NotificationManager
        nm.notify(NOTIFICATION_ID, _buildMediaNotification())
    }

    enum class ServerState {
        STOPPED,
        RUNNING,
        ERROR
    }

    companion object {
        private const val TAG = "AirPlayService"
        private const val CLIENT_VOL_EPS = 0.033f
        private const val CLIENT_VOL_MAX_STEPS = 32
        private const val CLIENT_VOL_TIMEOUT_MS = 800L
        private const val CHANNEL_ID = "airplay_service"
        private const val NOTIFICATION_ID = 1
        const val ACTION_PLAY_PAUSE = "io.github.jqssun.airplay.PLAY_PAUSE"
        const val ACTION_NEXT = "io.github.jqssun.airplay.NEXT"
        const val ACTION_PREV = "io.github.jqssun.airplay.PREV"
        const val ACTION_START_SERVER = "io.github.jqssun.airplay.START_SERVER"
        /** LiteCast: set by KeepAliveJobService */
        const val EXTRA_BACKGROUND_RECOVERY = "io.github.litecast.BACKGROUND_RECOVERY"
        // shared with dpad/double-tap seeks
        const val VIDEO_SEEK_STEP_MS = 10_000L

        // LiteCast
        private const val DLNA_LIVE_OFFSET_MS = 8_000L
        private const val DLNA_ERROR_LINGER_MS = 5_000L
        private const val SLOW_START_MS = 15_000L
        private val DLNA_RETRY_DELAYS_S = intArrayOf(2, 5, 10)
        private val EXPIRED_STATUS = setOf(401, 403, 404, 410)

        private const val AUDIO_CONFIG_DEBOUNCE_MS = 500L
        private const val SERVER_RESTART_DEBOUNCE_MS = 500L
        private const val MIRROR_GATE_DELAY_MS = 500L
        private const val MIRROR_GATE_FOREGROUND_DELAY_MS = 50L
        private const val RELEASE_TIMEOUT_MS = 500L
        private const val NETWORK_SETTLE_DELAY_MS = 500L
        private val MDNS_RETRY_DELAYS_MS = longArrayOf(2_000L, 5_000L, 10_000L)

        // airplay volume is linear in dB along sender slider
        private fun _dbToFrac(db: Float) = if (db <= -144f) 0f else ((db + 30f) / 30f).coerceIn(0f, 1f)
        private fun _fracToDb(frac: Float) = if (frac <= 0f) -144f else -30f + 30f * frac
        private fun _clientGain(frac: Float) = if (frac <= 0f) 0f else 10f.pow(_fracToDb(frac) / 20f)
    }
}

internal const val PLAYER_LAUNCH_DEDUP_MS = 800L

internal fun mirrorGateDelayMs(foregroundOrigin: Boolean): Long =
    if (foregroundOrigin) 50L else 500L

internal fun shouldLaunchPlayerActivity(
    launchOnConnect: Boolean,
    playerResumed: Boolean,
    nowMs: Long = 0L,
    lastLaunchMs: Long = 0L,
    dedupWindowMs: Long = PLAYER_LAUNCH_DEDUP_MS,
): Boolean {
    if (!launchOnConnect || playerResumed) return false
    if (lastLaunchMs > 0L && nowMs - lastLaunchMs in 0L until dedupWindowMs) return false
    return true
}
