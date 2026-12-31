package io.github.jqssun.airplay.renderer

import android.annotation.SuppressLint
import android.content.Context
import android.media.MediaCodecInfo.CodecCapabilities
import android.media.MediaFormat
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.view.Surface
import androidx.media3.common.C
import androidx.media3.common.Format
import androidx.media3.common.MediaItem
import androidx.media3.common.MediaMetadata
import androidx.media3.common.MimeTypes
import androidx.media3.common.PlaybackParameters
import androidx.media3.common.Player
import androidx.media3.common.Timeline
import androidx.media3.common.TrackGroup
import androidx.media3.common.TrackSelectionOverride
import androidx.media3.common.TrackSelectionParameters
import androidx.media3.common.Tracks
import androidx.media3.common.VideoSize
import androidx.media3.common.PlaybackException
import androidx.media3.common.text.CueGroup
import androidx.media3.common.util.MediaFormatUtil
import androidx.media3.datasource.DefaultDataSource
import androidx.media3.datasource.DefaultHttpDataSource
import androidx.media3.datasource.HttpDataSource
import androidx.media3.exoplayer.DecoderReuseEvaluation
import androidx.media3.exoplayer.DefaultLoadControl
import androidx.media3.exoplayer.DefaultRenderersFactory
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.Renderer
import androidx.media3.exoplayer.analytics.AnalyticsListener
import androidx.media3.exoplayer.mediacodec.MediaCodecInfo
import androidx.media3.exoplayer.mediacodec.MediaCodecSelector
import androidx.media3.exoplayer.mediacodec.MediaCodecUtil
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import androidx.media3.exoplayer.video.MediaCodecVideoRenderer
import androidx.media3.exoplayer.video.VideoRendererEventListener
import io.github.litecast.net.LanAwareDataSource
import java.util.Locale
import java.util.concurrent.atomic.AtomicLong

// rate is 0 while buffering; speed is the configured rate regardless of pause state
// native reads the effective rate, overlay reads playWhenReady + speed + skipSilence
data class PlaybackSnapshot(
    val position: Float,
    val duration: Float,
    val rate: Float,
    val ready: Boolean,
    val playWhenReady: Boolean,
    val speed: Float = 1f,
    val skipSilence: Boolean = false,
    val buffering: Boolean = false,
    // LiteCast: extra state for the DLNA renderer
    val live: Boolean = false,
    val seekable: Boolean = false,
    val playerReady: Boolean = false,
)

// LiteCast: options for URLs pushed by DLNA senders (AirPlay keeps the defaults)
data class PlayOptions(
    val mimeType: String? = null,
    val userAgent: String? = null,
    val title: String? = null,
    val liveTargetOffsetMs: Long? = null,
    val playWhenReady: Boolean = true,
    val speed: Float = 1f,
)

// exoplayer calls stay on the main thread; native only reads the onPlaybackInfo snapshot
class AirPlayVideoPlayer(private val context: Context) {

    private val mainHandler = Handler(Looper.getMainLooper())
    private var player: ExoPlayer? = null
    // Invalidate old callbacks as soon as play/stop is requested, before the posted release runs.
    private val generation = AtomicLong()
    private var listener: PlaybackListener? = null
    private var pendingSurface: Surface? = null
    private var clientGain = 1f
    private var currentTracks: Tracks = Tracks.EMPTY

    var onPlaybackInfo: ((PlaybackSnapshot) -> Unit)? = null
    var onVideoSize: ((width: Int, height: Int, aspect: Float) -> Unit)? = null
    var onTitle: ((String?) -> Unit)? = null
    var onMetadata: ((MediaMetadata) -> Unit)? = null
    var onTracksChanged: ((VideoTracksState) -> Unit)? = null
    var onCues: ((List<SubtitleCue>) -> Unit)? = null
    var onEnded: (() -> Unit)? = null
    var diagnosticCallback: ((String) -> Unit)? = null
    // LiteCast: return true when the error was handled (e.g. retried); otherwise onEnded runs
    var onError: ((PlaybackException) -> Boolean)? = null

    @androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
    private inner class PlaybackListener(val id: Long) : Player.Listener, AnalyticsListener, Runnable {
        private var failed = false
        private var receivedVideo = false
        private var rendered = false
        private var ready = false
        private val current get() = !failed && id == generation.get() && listener === this

        fun trace(message: String) {
            if (current) diagnosticCallback?.invoke("exo.$message play=$id")
        }

        override fun run() {
            if (!current) return
            _reportPlaybackInfo()
            if (current) mainHandler.postDelayed(this, REPORT_INTERVAL_MS)
        }

        override fun onPlayerError(error: PlaybackException) {
            if (!current) return
            val summary = errorSummary(error)
            Log.w(TAG, "playback error $summary")
            trace("error $summary")
            failed = true
            mainHandler.removeCallbacks(this)
            if (onError?.invoke(error) == true) return
            if (id == generation.get()) onEnded?.invoke()
        }

        override fun onVideoInputFormatChanged(
            eventTime: AnalyticsListener.EventTime,
            format: Format,
            decoderReuseEvaluation: DecoderReuseEvaluation?,
        ) {
            if (!current || receivedVideo) return
            receivedVideo = true
            trace("video.input.first size=${format.width}x${format.height}")
        }

        override fun onVideoDecoderInitialized(
            eventTime: AnalyticsListener.EventTime,
            decoderName: String,
            initializedTimestampMs: Long,
            initializationDurationMs: Long,
        ) {
            trace("decoder.ready name=$decoderName elapsedMs=$initializationDurationMs")
        }

        override fun onRenderedFirstFrame(eventTime: AnalyticsListener.EventTime, output: Any, renderTimeMs: Long) {
            val surface = pendingSurface ?: return
            if (!current || rendered || output !== surface || !surface.isValid) return
            rendered = true
            trace("first-frame")
        }

        override fun onPlaybackStateChanged(state: Int) {
            if (!current) return
            if (state == Player.STATE_READY && !ready) {
                ready = true
                trace("ready audioOnly=${isAudioOnly(player?.currentTracks ?: currentTracks)}")
                _reportPlaybackInfo()
            }
            if (state == Player.STATE_ENDED) onEnded?.invoke()
        }
        override fun onTimelineChanged(timeline: Timeline, reason: Int) {
            // duration is usually established here (esp. hls): report so the held /play releases
            if (current) _reportPlaybackInfo()
        }
        override fun onMediaMetadataChanged(mediaMetadata: MediaMetadata) {
            if (!current) return
            onTitle?.invoke(mediaMetadata.title?.toString())
            onMetadata?.invoke(mediaMetadata)
        }
        override fun onVideoSizeChanged(videoSize: VideoSize) {
            if (!current || videoSize.width <= 0 || videoSize.height <= 0) return
            val width = (videoSize.width * videoSize.pixelWidthHeightRatio).toInt()
            if (width <= 0) return
            onVideoSize?.invoke(width, videoSize.height, width.toFloat() / videoSize.height)
        }
        override fun onTracksChanged(tracks: Tracks) {
            if (current) _handleTracksChanged(tracks)
        }
        override fun onCues(cueGroup: CueGroup) {
            if (current) _handleCues(cueGroup)
        }
    }

    @androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
    fun play(location: String, startPositionSeconds: Float, options: PlayOptions = PlayOptions()) {
        val id = generation.incrementAndGet()
        mainHandler.post {
            if (id != generation.get()) return@post
            // Recycling must not report the stopped sentinel: senders poll right after /play.
            _stopInternal(reportStopped = false)
            val events = PlaybackListener(id)
            listener = events
            events.trace("init")
            try {
                _prepare(location, startPositionSeconds, options, events)
            } catch (e: Exception) {
                events.onPlayerError(PlaybackException("Player initialization", e, PlaybackException.ERROR_CODE_UNSPECIFIED))
                if (listener === events) _stopInternal(reportStopped = false)
            }
        }
    }

    @androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
    private fun _prepare(location: String, startPositionSeconds: Float, options: PlayOptions, events: PlaybackListener) {
        val builder = if (needsBraviaAtvHevcNoAdaptivePlaybackDevice()) {
            ExoPlayer.Builder(context, _createRenderersFactory())
        } else {
            ExoPlayer.Builder(context)
        }
        // LiteCast: LAN and localhost (the HLS proxy) never go through a proxy set on the TV's
        // Wi-Fi; DLNA URLs also get a browser-like user agent and patient timeouts
        val http = DefaultHttpDataSource.Factory().setAllowCrossProtocolRedirects(true)
        options.userAgent?.let { ua ->
            http.setUserAgent(ua).setConnectTimeoutMs(12_000).setReadTimeoutMs(15_000)
        }
        builder.setLoadControl(createLoadControl())
        builder.setMediaSourceFactory(
            DefaultMediaSourceFactory(LanAwareDataSource.Factory(DefaultDataSource.Factory(context, http)))
        )
        val p = builder.build()
        player = p
        _resetTrackSelectionParameters(p)
        p.addListener(events)
        p.addAnalyticsListener(events)
        pendingSurface?.takeIf { it.isValid }?.let {
            p.setVideoSurface(it)
            events.trace("surface.ready")
        }
        p.volume = clientGain
        val item = MediaItem.Builder().setUri(location)
        options.mimeType?.takeIf { it.isNotEmpty() }?.let { item.setMimeType(it) }
        options.title?.takeIf { it.isNotEmpty() }?.let { item.setMediaMetadata(MediaMetadata.Builder().setTitle(it).build()) }
        options.liveTargetOffsetMs?.let {
            item.setLiveConfiguration(MediaItem.LiveConfiguration.Builder().setTargetOffsetMs(it).build())
        }
        val initialSpeed = options.speed.coerceAtLeast(0.1f)
        if (initialSpeed != 1f) {
            p.playbackParameters = PlaybackParameters(initialSpeed)
        }
        onPlaybackInfo?.invoke(PlaybackSnapshot(startPositionSeconds, 0f, 0f, false, options.playWhenReady, speed = initialSpeed))
        if (startPositionSeconds > 0f && startPositionSeconds.isFinite()) {
            p.setMediaItem(item.build(), (startPositionSeconds * 1000).toLong())
        } else {
            // C.TIME_UNSET: starts VOD at 0 and honors LiveConfiguration.targetOffsetMs for live streams
            p.setMediaItem(item.build())
        }
        p.playWhenReady = options.playWhenReady
        events.trace("prepare")
        p.prepare()
        mainHandler.postDelayed(events, REPORT_INTERVAL_MS)
    }

    fun scrub(positionSeconds: Float) = mainHandler.post {
        player?.seekTo((positionSeconds * 1000).toLong())
    }

    // coalesces the seek spam from drag-seeking
    @androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
    fun setScrubbing(enabled: Boolean) = mainHandler.post {
        player?.isScrubbingModeEnabled = enabled
    }

    fun setRate(rate: Float) = mainHandler.post {
        val p = player ?: return@post
        if (rate <= 0f) {
            p.playWhenReady = false
        } else {
            val speed = resolveAirPlayRateSpeed(rate, p.playWhenReady, p.playbackParameters.speed)
            if (p.playbackParameters.speed != speed) {
                p.playbackParameters = PlaybackParameters(speed)
            }
            p.playWhenReady = true
        }
        _reportPlaybackInfo()
    }

    // local-only: the sender self-syncs from its next /playback-info poll
    fun setPlaying(playing: Boolean) = mainHandler.post {
        player?.playWhenReady = playing
    }

    // local speed toggle: unlike setRate it must not resume a paused player
    fun setSpeed(speed: Float) = mainHandler.post {
        val p = player ?: return@post
        p.playbackParameters = PlaybackParameters(speed.coerceAtLeast(0.1f))
        _reportPlaybackInfo()
    }

    // linear, unity unless sender volume isn't synced to receiver
    fun setClientGain(gain: Float) = mainHandler.post {
        clientGain = gain
        player?.volume = gain
    }

    fun setSkipSilence(enabled: Boolean) = mainHandler.post {
        player?.skipSilenceEnabled = enabled
    }

    fun seekBy(deltaMs: Long) = mainHandler.post {
        val p = player ?: return@post
        var target = (p.currentPosition + deltaMs).coerceAtLeast(0)
        val duration = p.duration
        if (duration != C.TIME_UNSET) {
            target = target.coerceAtMost(duration)
        }
        p.seekTo(target)
    }

    @androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
    private fun _createRenderersFactory(): DefaultRenderersFactory = object : DefaultRenderersFactory(context) {
        override fun buildVideoRenderers(
            context: Context,
            extensionRendererMode: Int,
            mediaCodecSelector: MediaCodecSelector,
            enableDecoderFallback: Boolean,
            eventHandler: Handler,
            eventListener: VideoRendererEventListener,
            allowedVideoJoiningTimeMs: Long,
            out: ArrayList<Renderer>,
        ) {
            val videoBuilder = MediaCodecVideoRenderer.Builder(context)
                .setCodecAdapterFactory(getCodecAdapterFactory())
                .setMediaCodecSelector(mediaCodecSelector)
                .setAllowedJoiningTimeMs(allowedVideoJoiningTimeMs)
                .setEnableDecoderFallback(enableDecoderFallback)
                .setEventHandler(eventHandler)
                .setEventListener(eventListener)
                .setMaxDroppedFramesToNotify(MAX_DROPPED_VIDEO_FRAME_COUNT_TO_NOTIFY)
            out.add(
                object : MediaCodecVideoRenderer(videoBuilder) {
                    @SuppressLint("InlinedApi")
                    override fun getMediaFormat(
                        format: Format,
                        codecMimeType: String,
                        codecMaxValues: CodecMaxValues,
                        codecOperatingRate: Float,
                        deviceNeedsNoPostProcessWorkaround: Boolean,
                        tunnelingAudioSessionId: Int,
                    ): MediaFormat {
                        if (!needsBraviaAtvHevcNoAdaptivePlaybackWorkaround(codecMimeType)) {
                            return super.getMediaFormat(
                                format,
                                codecMimeType,
                                codecMaxValues,
                                codecOperatingRate,
                                deviceNeedsNoPostProcessWorkaround,
                                tunnelingAudioSessionId,
                            )
                        }
                        return buildHevcMediaFormatWithoutAdaptiveMaxSize(
                            format = format,
                            codecMimeType = codecMimeType,
                            maxInputSize = codecMaxValues.inputSize,
                            codecOperatingRate = codecOperatingRate,
                            deviceNeedsNoPostProcessWorkaround = deviceNeedsNoPostProcessWorkaround,
                            tunnelingAudioSessionId = tunnelingAudioSessionId,
                        )
                    }

                    override fun canReuseCodec(
                        codecInfo: MediaCodecInfo,
                        oldFormat: Format,
                        newFormat: Format,
                    ): DecoderReuseEvaluation {
                        if (needsBraviaAtvHevcNoAdaptivePlaybackWorkaround(codecInfo.codecMimeType) &&
                            (oldFormat.width != newFormat.width || oldFormat.height != newFormat.height)
                        ) {
                            return DecoderReuseEvaluation(
                                codecInfo.name,
                                oldFormat,
                                newFormat,
                                DecoderReuseEvaluation.REUSE_RESULT_NO,
                                DecoderReuseEvaluation.DISCARD_REASON_VIDEO_RESOLUTION_CHANGED,
                            )
                        }
                        return super.canReuseCodec(codecInfo, oldFormat, newFormat)
                    }
                }
            )
        }
    }

    private fun _runOnMain(block: () -> Unit) {
        if (Looper.myLooper() == Looper.getMainLooper()) block() else mainHandler.post(block)
    }

    fun setSurface(surface: Surface) = _runOnMain {
        pendingSurface = surface
        _bindSurface(surface.takeIf { it.isValid })
    }

    // no-op if a newer surface already replaced this one; runs synchronously on main so surfaceDestroyed is honored
    fun clearSurface(surface: Surface) = _runOnMain {
        if (pendingSurface !== surface) return@_runOnMain
        pendingSurface = null
        _bindSurface(null)
    }

    private fun _bindSurface(surface: Surface?) {
        val p = player ?: return
        try {
            p.setVideoSurface(surface)
            listener?.trace(if (surface != null) "surface.ready" else "surface.detached")
        } catch (e: RuntimeException) {
            listener?.onPlayerError(PlaybackException("Video surface", e, PlaybackException.ERROR_CODE_UNSPECIFIED))
        }
    }

    @androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
    fun selectAudioTrack(groupIndex: Int, trackIndex: Int) = mainHandler.post {
        val p = player ?: return@post
        val group = currentTracks.groups.getOrNull(groupIndex) ?: return@post
        if (group.type != C.TRACK_TYPE_AUDIO) return@post
        if (trackIndex !in 0 until group.length || !group.isTrackSupported(trackIndex)) return@post
        p.trackSelectionParameters = withSelectedAudio(p.trackSelectionParameters, group.mediaTrackGroup, trackIndex)
    }

    @androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
    fun selectSubtitleTrack(groupIndex: Int, trackIndex: Int) = mainHandler.post {
        val p = player ?: return@post
        val group = currentTracks.groups.getOrNull(groupIndex) ?: return@post
        if (group.type != C.TRACK_TYPE_TEXT) return@post
        if (trackIndex !in 0 until group.length || !group.isTrackSupported(trackIndex)) return@post
        onCues?.invoke(emptyList())
        p.trackSelectionParameters = withSelectedSubtitle(p.trackSelectionParameters, group.mediaTrackGroup, trackIndex)
    }

    @androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
    fun disableSubtitles() = mainHandler.post {
        val p = player ?: return@post
        onCues?.invoke(emptyList())
        p.trackSelectionParameters = withDisabledSubtitles(p.trackSelectionParameters)
        _handleTracksChanged(p.currentTracks)
    }

    fun stop() = _stop(sync = false)

    fun stopSync() = _stop(sync = true)

    private fun _stop(sync: Boolean) {
        val id = generation.incrementAndGet()
        val release = { if (id == generation.get()) _stopInternal(reportStopped = true) }
        if (sync) _runOnMain(release) else mainHandler.post(release)
    }

    private fun _resetTrackSelectionParameters(p: ExoPlayer) {
        p.trackSelectionParameters = withResetTrackSelections(p.trackSelectionParameters)
    }

    @androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
    private fun _stopInternal(reportStopped: Boolean) {
        val old = listener
        listener = null
        if (old != null) mainHandler.removeCallbacks(old)
        currentTracks = Tracks.EMPTY
        onTracksChanged?.invoke(VideoTracksState())
        onCues?.invoke(emptyList())
        val p = player
        player = null
        if (p != null) {
            if (old != null) {
                p.removeListener(old)
                p.removeAnalyticsListener(old)
            }
            runCatching { _resetTrackSelectionParameters(p) }
            try {
                p.release()
            } catch (e: RuntimeException) {
                diagnosticCallback?.invoke("exo.release.failed cause=${e.javaClass.simpleName}")
            }
        }
        // duration=-1 is the "video finished" sentinel for the playback-info handler
        if (reportStopped) {
            onPlaybackInfo?.invoke(PlaybackSnapshot(0f, -1f, 0f, false, false))
        }
    }

    @androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
    private fun _handleTracksChanged(tracks: Tracks) {
        currentTracks = tracks
        val chineseUi = _isChineseUi()
        val audioItems = ArrayList<MediaTrackItem>()
        val subtitleItems = ArrayList<MediaTrackItem>()
        var audioOrdinal = 0
        var subtitleOrdinal = 0

        tracks.groups.forEachIndexed { groupIndex, group ->
            when (group.type) {
                C.TRACK_TYPE_AUDIO -> {
                    for (trackIndex in 0 until group.length) {
                        audioOrdinal++
                        val format = group.getTrackFormat(trackIndex)
                        audioItems.add(
                            MediaTrackItem(
                                groupIndex = groupIndex,
                                trackIndex = trackIndex,
                                label = VideoTrackFormatter.formatAudioLabel(
                                    language = format.language,
                                    rawLabel = format.label,
                                    ordinal = audioOrdinal,
                                    chineseUi = chineseUi,
                                ),
                                detail = VideoTrackFormatter.formatAudioDetail(
                                    mimeType = format.sampleMimeType,
                                    codecs = format.codecs,
                                    channelCount = format.channelCount,
                                ),
                                selected = group.isTrackSelected(trackIndex),
                                supported = group.isTrackSupported(trackIndex),
                            )
                        )
                    }
                }
                C.TRACK_TYPE_TEXT -> {
                    for (trackIndex in 0 until group.length) {
                        subtitleOrdinal++
                        val format = group.getTrackFormat(trackIndex)
                        subtitleItems.add(
                            MediaTrackItem(
                                groupIndex = groupIndex,
                                trackIndex = trackIndex,
                                label = VideoTrackFormatter.formatSubtitleLabel(
                                    language = format.language,
                                    rawLabel = format.label,
                                    ordinal = subtitleOrdinal,
                                    chineseUi = chineseUi,
                                ),
                                detail = VideoTrackFormatter.formatSubtitleDetail(format.sampleMimeType),
                                selected = group.isTrackSelected(trackIndex),
                                supported = group.isTrackSupported(trackIndex),
                            )
                        )
                    }
                }
            }
        }

        val subtitlesDisabled = player?.trackSelectionParameters?.disabledTrackTypes?.contains(C.TRACK_TYPE_TEXT) == true
        onTracksChanged?.invoke(
            VideoTracksState(
                audioTracks = audioItems,
                subtitleTracks = subtitleItems,
                subtitlesDisabled = subtitlesDisabled,
                audioOnly = isAudioOnly(tracks),
            )
        )
    }

    @androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
    private fun _handleCues(cueGroup: CueGroup) {
        if (player?.trackSelectionParameters?.disabledTrackTypes?.contains(C.TRACK_TYPE_TEXT) == true) {
            onCues?.invoke(emptyList())
            return
        }
        val cues = cueGroup.cues.mapNotNull { cue ->
            val text = cue.text?.toString()?.trim().orEmpty()
            val bmp = cue.bitmap
            if (text.isEmpty() && bmp == null) null else SubtitleCue(text = text, bitmap = bmp)
        }
        onCues?.invoke(cues)
    }

    private fun _isChineseUi(): Boolean {
        val cfg = context.resources.configuration
        val locale = if (android.os.Build.VERSION.SDK_INT >= 24) cfg.locales[0] else @Suppress("DEPRECATION") cfg.locale
        return locale?.language?.lowercase(Locale.ROOT) == "zh"
    }

    @androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
    private fun _reportPlaybackInfo() {
        val p = player ?: return
        val durationMs = p.duration
        val position = p.currentPosition / 1000f
        // 0 = live/unknown (TIME_UNSET); a real value only exists for vod
        val duration = if (durationMs == C.TIME_UNSET) 0f else durationMs / 1000f
        val rate = if (p.playWhenReady && p.playbackState == Player.STATE_READY) p.playbackParameters.speed else 0f
        // readyToPlay = the timeline is established, NOT exoplayer's buffering state: for vod that means the duration is known; for live there is no duration so being playable is enough. the sender holds its timeline (and /play) until this, so it must not go true early
        val ready = if (p.isCurrentMediaItemLive) p.playbackState == Player.STATE_READY
                    else durationMs != C.TIME_UNSET
        onPlaybackInfo?.invoke(
            PlaybackSnapshot(
                position = position,
                duration = duration,
                rate = rate,
                ready = ready,
                playWhenReady = p.playWhenReady,
                speed = p.playbackParameters.speed,
                skipSilence = p.skipSilenceEnabled,
                buffering = p.playbackState == Player.STATE_BUFFERING,
                live = p.isCurrentMediaItemLive,
                seekable = p.isCurrentMediaItemSeekable,
                playerReady = p.playbackState == Player.STATE_READY,
            )
        )
    }

    companion object {
        private const val TAG = "AirPlayVideoPlayer"
        private const val REPORT_INTERVAL_MS = 250L
        internal const val BUFFER_FOR_PLAYBACK_MS = 1_000
        internal const val BUFFER_FOR_PLAYBACK_AFTER_REBUFFER_MS = 2_000

        @androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
        internal fun createLoadControl(): DefaultLoadControl =
            DefaultLoadControl.Builder()
                .setBufferDurationsMs(
                    DefaultLoadControl.DEFAULT_MIN_BUFFER_MS,
                    DefaultLoadControl.DEFAULT_MAX_BUFFER_MS,
                    BUFFER_FOR_PLAYBACK_MS,
                    BUFFER_FOR_PLAYBACK_AFTER_REBUFFER_MS,
                )
                .build()

        // LiteCast: AirPlay senders often emit /rate?value=1.0 when resuming from pause;
        // preserve TV-configured speed on resume, while honoring explicit 1.0 resets while playing.
        internal fun resolveAirPlayRateSpeed(requestedRate: Float, wasPlaying: Boolean, currentSpeed: Float): Float {
            val target = requestedRate.coerceAtLeast(0.1f)
            return if (target == 1f && !wasPlaying && currentSpeed != 1f) currentSpeed else target
        }

        // A manifest can advertise video for which this TV has no decoder.
        internal fun isAudioOnly(tracks: Tracks): Boolean =
            tracks.isTypeSelected(C.TRACK_TYPE_AUDIO) && !tracks.isTypeSelected(C.TRACK_TYPE_VIDEO)

        // Exception messages can contain complete signed URLs, request headers and local paths.
        @androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
        internal fun errorSummary(error: PlaybackException): String = buildString {
            append("code=${error.errorCode} name=${error.errorCodeName}")
            generateSequence(error.cause) { it.cause }.take(8).forEach { cause ->
                append(" cause=${cause.javaClass.simpleName}")
                if (cause is HttpDataSource.InvalidResponseCodeException) append(" http=${cause.responseCode}")
                if (cause is android.media.MediaCodec.CodecException && Build.VERSION.SDK_INT >= 23) {
                    append(" codecCode=${cause.errorCode}")
                }
            }
        }

        @androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
        internal fun withSelectedAudio(
            params: TrackSelectionParameters,
            group: TrackGroup,
            trackIndex: Int,
        ): TrackSelectionParameters = params.buildUpon()
            .setTrackTypeDisabled(C.TRACK_TYPE_AUDIO, false)
            .setOverrideForType(TrackSelectionOverride(group, trackIndex))
            .build()

        @androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
        internal fun withSelectedSubtitle(
            params: TrackSelectionParameters,
            group: TrackGroup,
            trackIndex: Int,
        ): TrackSelectionParameters = params.buildUpon()
            .setTrackTypeDisabled(C.TRACK_TYPE_TEXT, false)
            .setOverrideForType(TrackSelectionOverride(group, trackIndex))
            .build()

        internal fun withDisabledSubtitles(params: TrackSelectionParameters): TrackSelectionParameters =
            params.buildUpon()
                .clearOverridesOfType(C.TRACK_TYPE_TEXT)
                .setTrackTypeDisabled(C.TRACK_TYPE_TEXT, true)
                .build()

        internal fun withResetTrackSelections(params: TrackSelectionParameters): TrackSelectionParameters =
            params.buildUpon()
                .clearOverridesOfType(C.TRACK_TYPE_AUDIO)
                .clearOverridesOfType(C.TRACK_TYPE_TEXT)
                .setTrackTypeDisabled(C.TRACK_TYPE_AUDIO, false)
                .setTrackTypeDisabled(C.TRACK_TYPE_TEXT, false)
                .build()
    }
}

// Sony BRAVIA_ATV2 / BRAVIA_ATV3_4K (including regional suffixes such as BRAVIA_ATV3_4K_CN)
// shipped MediaTek OMX.MTK.VIDEO.DECODER.HEVC up to Android 9 (API 28), where
// KEY_MAX_WIDTH/KEY_MAX_HEIGHT triggers OMX_GoogleAndroidIndexPrepareForAdaptivePlayback
// (SEAMLESS_PLAY) and fails 1080p HEVC decoding with MtkOmxVdec ERROR(0x80001001).
internal fun needsBraviaAtvHevcNoAdaptivePlaybackDevice(
    sdkInt: Int = Build.VERSION.SDK_INT,
    device: String = Build.DEVICE,
): Boolean =
    sdkInt <= Build.VERSION_CODES.P &&
        (device.startsWith("BRAVIA_ATV2") || device.startsWith("BRAVIA_ATV3_4K"))

internal fun needsBraviaAtvHevcNoAdaptivePlaybackWorkaround(
    codecMimeType: String,
    sdkInt: Int = Build.VERSION.SDK_INT,
    device: String = Build.DEVICE,
): Boolean =
    codecMimeType == MimeTypes.VIDEO_H265 &&
        needsBraviaAtvHevcNoAdaptivePlaybackDevice(sdkInt = sdkInt, device = device)

// Android 9 (API 28) and below lack MediaFormat.removeKey() (added in API 29), so on affected
// devices we mirror Media3 1.8.1 MediaCodecVideoRenderer.getMediaFormat() while omitting
// KEY_MAX_WIDTH and KEY_MAX_HEIGHT.
@SuppressLint("InlinedApi")
@androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
internal fun buildHevcMediaFormatWithoutAdaptiveMaxSize(
    format: Format,
    codecMimeType: String,
    maxInputSize: Int,
    codecOperatingRate: Float,
    deviceNeedsNoPostProcessWorkaround: Boolean,
    tunnelingAudioSessionId: Int,
): MediaFormat {
    val mf = MediaFormat()
    mf.setString(MediaFormat.KEY_MIME, codecMimeType)
    mf.setInteger(MediaFormat.KEY_WIDTH, format.width)
    mf.setInteger(MediaFormat.KEY_HEIGHT, format.height)
    MediaFormatUtil.setCsdBuffers(mf, format.initializationData)
    MediaFormatUtil.maybeSetFloat(mf, MediaFormat.KEY_FRAME_RATE, format.frameRate)
    MediaFormatUtil.maybeSetInteger(mf, MediaFormat.KEY_ROTATION, format.rotationDegrees)
    MediaFormatUtil.maybeSetColorInfo(mf, format.colorInfo)
    if (format.sampleMimeType == MimeTypes.VIDEO_DOLBY_VISION) {
        val codecProfileAndLevel = MediaCodecUtil.getCodecProfileAndLevel(format)
        if (codecProfileAndLevel != null) {
            MediaFormatUtil.maybeSetInteger(mf, MediaFormat.KEY_PROFILE, codecProfileAndLevel.first)
        }
    }
    MediaFormatUtil.maybeSetInteger(mf, MediaFormat.KEY_MAX_INPUT_SIZE, maxInputSize)
    if (Build.VERSION.SDK_INT >= 23) {
        mf.setInteger(MediaFormat.KEY_PRIORITY, 0)
        if (codecOperatingRate != -1f) {
            mf.setFloat(MediaFormat.KEY_OPERATING_RATE, codecOperatingRate)
        }
    }
    if (deviceNeedsNoPostProcessWorkaround) {
        mf.setInteger("no-post-process", 1)
        mf.setInteger("auto-frc", 0)
    }
    if (tunnelingAudioSessionId != C.AUDIO_SESSION_ID_UNSET) {
        mf.setFeatureEnabled(CodecCapabilities.FEATURE_TunneledPlayback, true)
        mf.setInteger(MediaFormat.KEY_AUDIO_SESSION_ID, tunnelingAudioSessionId)
    }
    return mf
}
