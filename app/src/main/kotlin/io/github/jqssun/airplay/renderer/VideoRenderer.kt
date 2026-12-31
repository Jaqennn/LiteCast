package io.github.jqssun.airplay.renderer

import android.content.Context
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.os.Build
import android.util.Log
import android.view.Surface
import io.github.jqssun.airplay.renderer.DecoderSelector.Companion.videoCaps
import io.github.litecast.diagnostics.DiagnosticReport
import java.nio.ByteBuffer
import java.util.concurrent.atomic.AtomicLong

internal interface VideoCodecHandle {
    val name: String
    fun configure(format: MediaFormat, surface: Surface)
    fun start()
    fun dequeueInputBuffer(timeoutUs: Long): Int
    fun getInputBuffer(index: Int): ByteBuffer?
    fun queueInputBuffer(index: Int, offset: Int, size: Int, presentationTimeUs: Long, flags: Int)
    fun dequeueOutputBuffer(info: MediaCodec.BufferInfo, timeoutUs: Long): Int
    fun releaseOutputBuffer(index: Int, render: Boolean)
    fun releaseOutputBuffer(index: Int, renderTimestampNs: Long)
    fun stop()
    fun release()
}

private class PlatformVideoCodec(private val codec: MediaCodec) : VideoCodecHandle {
    override val name: String get() = codec.name
    override fun configure(format: MediaFormat, surface: Surface) = codec.configure(format, surface, null, 0)
    override fun start() = codec.start()
    override fun dequeueInputBuffer(timeoutUs: Long): Int = codec.dequeueInputBuffer(timeoutUs)
    override fun getInputBuffer(index: Int): ByteBuffer? = codec.getInputBuffer(index)
    override fun queueInputBuffer(index: Int, offset: Int, size: Int, presentationTimeUs: Long, flags: Int) =
        codec.queueInputBuffer(index, offset, size, presentationTimeUs, flags)
    override fun dequeueOutputBuffer(info: MediaCodec.BufferInfo, timeoutUs: Long): Int =
        codec.dequeueOutputBuffer(info, timeoutUs)
    override fun releaseOutputBuffer(index: Int, render: Boolean) = codec.releaseOutputBuffer(index, render)
    override fun releaseOutputBuffer(index: Int, renderTimestampNs: Long) =
        codec.releaseOutputBuffer(index, renderTimestampNs)
    override fun stop() = codec.stop()
    override fun release() = codec.release()
}

internal data class VideoCodecCandidate(
    val name: String,
    val isSoftware: Boolean,
    val info: MediaCodecInfo? = null,
)

class VideoRenderer(ctx: Context) {

    // Lock order invariant: whenever both are acquired, ALWAYS acquire [lock] before [gateLock].
    // [beginTeardown] only acquires [gateLock] and never acquires [lock], preventing any AB-BA deadlock.
    private val lock = Object()
    private val gateLock = Object()
    private val surfaceLock = Object()
    private val gate = MirrorFrameGate()
    private var firstInputSessionId = 0L
    private val retryExecutor = java.util.concurrent.ScheduledThreadPoolExecutor(1).apply {
        setKeepAliveTime(5, java.util.concurrent.TimeUnit.SECONDS)
        allowCoreThreadTimeOut(true)
    }
    // GL thread: never acquire the codec lock here (release joins this thread).
    private val pipeline = VideoPipeline(
        onFirstDisplay = { sid ->
            if (!teardownRequested && sid == activeSessionId) {
                firstFrameCallback?.invoke(sid)
                // Both diagnostics and stage tracing can sync a file to disk.
                retryExecutor.execute {
                    if (!teardownRequested && sid == activeSessionId) {
                        stageCallback?.invoke("video.first-display")
                        diagnosticCallback?.invoke("video.first-display sid=$sid")
                    }
                }
            }
        },
        onDisplayError = { sid, cause ->
            retryExecutor.execute {
                if (!teardownRequested && sid == activeSessionId) {
                    diagnosticCallback?.invoke("video.display.error sid=$sid cause=$cause")
                }
            }
        },
    )
    private val implicitSessionSeq = AtomicLong(0L)
    @Volatile private var activeSessionId = 0L

    private data class PendingFrame(val data: ByteArray, val ptsNs: Long, val h265: Boolean)
    var stageCallback: ((String) -> Unit)? = null
    var diagnosticCallback: ((String) -> Unit)? = null
    var firstFrameCallback: ((Long) -> Unit)? = null
    var recoveryFailedCallback: ((Long) -> Unit)? = null

    internal var codecFactory: (String) -> VideoCodecHandle = { name ->
        PlatformVideoCodec(MediaCodec.createByCodecName(name))
    }
    internal var testSurfaceProvider: (() -> Surface?)? = null
    internal var testCandidateProvider: ((mime: String, h265: Boolean, swOnly: Boolean) -> VideoCodecCandidate?)? = null
    internal var testScheduler: ((delayMs: Long, task: () -> Unit) -> Unit)? = null

    private fun _scheduleLocked(delayMs: Long, sid: Long, task: () -> Unit) {
        val guarded = {
            synchronized(lock) {
                if (!teardownRequested && activeSessionId == sid) task()
            }
        }
        val custom = testScheduler
        if (custom != null) {
            custom(delayMs, guarded)
        } else {
            retryExecutor.schedule(guarded, delayMs, java.util.concurrent.TimeUnit.MILLISECONDS)
        }
    }

    private val recovery = VideoStartRecovery<PendingFrame>(
        schedule = { delay, task -> _scheduleLocked(delay, activeSessionId, task) },
        recover = { frames ->
            stageCallback?.invoke("video.decoder.retry")
            startCodec(frames.first().h265)
            check(codec != null) { "video surface unavailable" }
            for (frame in frames) {
                if (teardownRequested) {
                    stopCodec()
                    return@VideoStartRecovery
                }
                val wasEmitted = firstOutputEmitted
                try {
                    if (!_feedToCodec(frame.data, frame.ptsNs)) {
                        if (firstOutputEmitted) break
                        error("retry input queue full")
                    }
                    drainOutput()
                } catch (e: Exception) {
                    if (wasEmitted || firstOutputEmitted) {
                        _resetAfterDecodeError(e)
                        return@VideoStartRecovery
                    }
                    throw e
                }
            }
            stageCallback?.invoke("video.decoder.recovered")
        },
        failedAttempt = {
            val hadCodec = codec != null
            val hadFirstFrame = firstOutputEmitted
            val wasSw = currentCodecIsSw
            lastRecoveryFailureWasStartup = !hadCodec
            stopCodec()
            if (hadCodec) {
                _noteHwPreFrameError(wasSw, hadFirstFrame)
            }
        },
        exhausted = {
            stageCallback?.invoke("video.decoder.retry-exhausted")
            diagnosticCallback?.invoke("video.codec.error stage=recovery-exhausted size=${videoWidth}x${videoHeight} sid=$activeSessionId")
            recoveryFailedCallback?.invoke(activeSessionId)
        },
        onError = { e ->
            Log.w(TAG, "Video recovery attempt failed", e)
            _emitCodecError("recovery", e)
        },
        nextDelayMs = {
            when {
                lastRecoveryFailureWasStartup -> VideoStartRecovery.DEFAULT_RETRY_DELAY_MS
                forceSoftwareForSession -> SW_REPLAY_DELAY_MS
                else -> HW_REPLAY_DELAY_MS
            }
        },
    )
    val selector = DecoderSelector(ctx)
    private var avcDecoder: MediaCodecInfo? = null
    private var hevcDecoder: MediaCodecInfo? = null
    private var maxFps = 0
    private var codec: VideoCodecHandle? = null
    @Volatile private var displaySurface: Surface? = null
    @Volatile private var teardownRequested = false
    private var currentH265 = false
    private var currentCodecIsSw = false
    private var forceSoftwareForSession = false
    private var consecutiveHwPreFrameErrors = 0
    private var lastRecoveryFailureWasStartup = false
    private var videoWidth = 0
    private var videoHeight = 0
    private var firstFrameQueued = false
    private var firstOutputEmitted = false

    // stats
    @Volatile var fps = 0; private set
    @Volatile var bitrateBps = 0L; private set
    @Volatile var frameCount = 0L; private set
    @Volatile var codecName = ""; private set
    @Volatile var droppedFrames = 0L; private set
    @Volatile var framePacingJitterUs = 0L; private set

    var enforceSdr = true
    var keyAllowFrameDrop = true
    var scheduledOutputBufferRelease = true
    var benchmarkLog = false
    var benchmarkLogCallback: ((String) -> Unit)? = null
    private var _framesThisSec = 0
    private var _bytesThisSec = 0L
    private var _lastStatReset = 0L
    private val _frameIntervalsNs = LongArray(120)
    private var _frameIntervalIdx = 0
    private var _frameIntervalCount = 0
    private var _lastOutputFrameNs = 0L
    // anchors that map decoder PTS (us) to System.nanoTime() for scheduled rendering
    private var _ptsBaseUs = Long.MIN_VALUE
    private var _wallBaseNs = 0L

    internal fun currentSessionId(): Long = activeSessionId

    fun setResolution(w: Int, h: Int, sessionId: Long? = null) = synchronized(lock) {
        if (sessionId != null && (sessionId != activeSessionId || teardownRequested)) return@synchronized
        if (w == videoWidth && h == videoHeight) return@synchronized
        recovery.cancel()
        stopCodec()
        videoWidth = w
        videoHeight = h
        if (testSurfaceProvider == null) {
            pipeline.setVideoSize(w, h)
        }
    }

    // doesn't restart codec; decoder renders into pipeline's own persistent surface
    fun setSurface(surface: Surface) = synchronized(surfaceLock) {
        if (surface !== displaySurface) {
            diagnosticCallback?.invoke("video.surface.ready valid=${surface.isValid} sid=$activeSessionId")
        }
        displaySurface = surface
        pipeline.setDisplaySurface(surface)
    }

    fun clearSurface(surface: Surface) = synchronized(surfaceLock) {
        if (displaySurface !== surface) return@synchronized
        displaySurface = null
        pipeline.setDisplaySurface(null)
    }

    fun hasDisplaySurface(): Boolean = displaySurface?.isValid == true

    fun selectDecoders(w: Int, h: Int, fps: Int, h265: Boolean?): Boolean = synchronized(lock) {
        avcDecoder = selector.avc()
        hevcDecoder = if (h265 != false) selector.hevc(avcDecoder, w, h, fps, force = h265 == true) else null
        maxFps = fps
        forceSoftwareForSession = false
        consecutiveHwPreFrameErrors = 0
        Log.i(TAG, "decoders: avc=${avcDecoder?.name} hevc=${hevcDecoder?.name}")
        hevcDecoder != null
    }

    // unknown limits default to 1080p
    fun maxResolution(): Pair<Int, Int> =
        listOfNotNull(avcDecoder?.let { it to DecoderSelector.AVC }, hevcDecoder?.let { it to DecoderSelector.HEVC })
            .map { (info, mime) ->
                runCatching { info.videoCaps(mime).let { it.supportedWidths.upper to it.supportedHeights.upper } }
                    .getOrDefault(1920 to 1080)
            }
            .reduceOrNull { (w1, h1), (w2, h2) -> minOf(w1, w2) to minOf(h1, h2) } ?: (1920 to 1080)

    // Decoder ownership changes under the same lock used for feed, drain and release.
    fun startSession(sessionId: Long = implicitSessionSeq.incrementAndGet()) {
        synchronized(lock) {
            recovery.cancel()
            stopCodec()
            _resetStats()
            forceSoftwareForSession = false
            consecutiveHwPreFrameErrors = 0
            lastRecoveryFailureWasStartup = false
            synchronized(gateLock) {
                pipeline.discardSession()
                activeSessionId = sessionId
                teardownRequested = false
                gate.openImmediate()
            }
        }
    }

    fun armSessionGate(sessionId: Long = implicitSessionSeq.incrementAndGet()) {
        synchronized(lock) {
            recovery.cancel()
            stopCodec()
            _resetStats()
            forceSoftwareForSession = false
            consecutiveHwPreFrameErrors = 0
            lastRecoveryFailureWasStartup = false
            synchronized(gateLock) {
                pipeline.discardSession()
                activeSessionId = sessionId
                teardownRequested = false
                gate.armGate()
            }
        }
    }

    fun beginTeardown(sessionId: Long? = null) {
        synchronized(gateLock) {
            if (sessionId != null && sessionId != activeSessionId) return
            teardownRequested = true
            pipeline.discardSession()
            gate.beginTeardown()
        }
    }

    fun openGateAndFlush(sessionId: Long? = null) {
        synchronized(lock) {
            if (sessionId != null && sessionId != activeSessionId) return
            if (teardownRequested) return
            val firstH265 = synchronized(gateLock) {
                if (teardownRequested || (sessionId != null && sessionId != activeSessionId)) return
                gate.peekFirstKeyframeH265()
            }
            var startupFailure: Exception? = null
            if (firstH265 != null && videoWidth > 0 && videoHeight > 0 && !recovery.pending &&
                (codec == null || firstH265 != currentH265)
            ) {
                // Keep MirrorFrameGate in State.GATED while starting the codec so feedFrame()
                // stays on the non-blocking gateLock buffer path until the decoder is ready.
                try {
                    startCodec(firstH265)
                    if (teardownRequested || (sessionId != null && sessionId != activeSessionId)) {
                        stopCodec()
                        return
                    }
                    check(codec != null) { "video surface unavailable" }
                } catch (e: Exception) {
                    if (teardownRequested || (sessionId != null && sessionId != activeSessionId)) {
                        stopCodec()
                        return
                    }
                    Log.w(TAG, "Video startup failed; retrying after resource release", e)
                    _emitCodecError("startup", e)
                    stopCodec()
                    startupFailure = e
                }
            }
            val buffered = synchronized(gateLock) {
                if (teardownRequested || (sessionId != null && sessionId != activeSessionId)) return
                gate.openAndDrain()
            }
            if (startupFailure != null) {
                if (buffered.isNotEmpty()) {
                    for (frame in buffered) {
                        if (teardownRequested || (sessionId != null && sessionId != activeSessionId)) return
                        val flags = MirrorFrameGate.classifyAnnexB(frame.data, frame.isH265)
                        recovery.retain(
                            PendingFrame(frame.data, frame.ptsNs, frame.isH265),
                            frame.data.size,
                            hasParamSet = (flags and MirrorFrameGate.FLAG_PARAM_SET) != 0,
                            hasIdrSlice = (flags and MirrorFrameGate.FLAG_IDR) != 0,
                        )
                    }
                    stageCallback?.invoke("video.decoder.retry-scheduled")
                    if (!recovery.beginFromRetained(VideoStartRecovery.DEFAULT_RETRY_DELAY_MS)) {
                        val first = buffered.first()
                        recovery.begin(PendingFrame(first.data, first.ptsNs, first.isH265), first.data.size)
                        for (i in 1 until buffered.size) {
                            if (teardownRequested || (sessionId != null && sessionId != activeSessionId)) return
                            val frame = buffered[i]
                            recovery.append(PendingFrame(frame.data, frame.ptsNs, frame.isH265), frame.data.size)
                        }
                    }
                }
                return
            }
            for (frame in buffered) {
                if (teardownRequested || (sessionId != null && sessionId != activeSessionId)) return
                _feedFrameLocked(frame.data, frame.ptsNs, frame.isH265)
            }
        }
    }

    fun stopSession(sessionId: Long? = null) {
        beginTeardown(sessionId)
        synchronized(lock) {
            if (sessionId != null && sessionId != activeSessionId) return
            synchronized(gateLock) {
                if (sessionId != null && sessionId != activeSessionId) return
                teardownRequested = true
                gate.beginTeardown()
            }
            recovery.cancel()
            stopCodec()
        }
    }

    fun releaseSessionSync(sessionId: Long? = null) {
        beginTeardown(sessionId)
        synchronized(lock) {
            if (sessionId != null && sessionId != activeSessionId) return
            synchronized(gateLock) {
                if (sessionId != null && sessionId != activeSessionId) return
                teardownRequested = true
                gate.beginTeardown()
            }
            recovery.cancel()
            stopCodec()
            if (testSurfaceProvider == null) {
                pipeline.release()
            }
            _resetStats()
        }
    }

    private fun _resetStats() {
        fps = 0; bitrateBps = 0; frameCount = 0; codecName = ""
        droppedFrames = 0; framePacingJitterUs = 0
        _framesThisSec = 0; _bytesThisSec = 0
    }

    private fun _updateStats(size: Int) {
        val now = System.currentTimeMillis()
        if (now - _lastStatReset >= 1000) {
            fps = _framesThisSec
            bitrateBps = _bytesThisSec * 8
            framePacingJitterUs = _computeFramePacingJitterUs()
            _framesThisSec = 0
            _bytesThisSec = 0
            _lastStatReset = now
            if (benchmarkLog) _emitBenchmarkLine()
        }
        _framesThisSec++
        _bytesThisSec += size
        frameCount++
    }

    private fun _emitBenchmarkLine() {
        val msg = "fps=$fps bitrate=${bitrateBps / 1000}kbps " +
            "jitter=${framePacingJitterUs}us frames=$frameCount " +
            "dropped=$droppedFrames codec=$codecName " +
            "res=${videoWidth}x${videoHeight}"
        Log.i(BENCH_TAG, msg)
        benchmarkLogCallback?.invoke(msg)
    }

    fun feedFrame(data: ByteArray, ntpTimeNs: Long, isH265: Boolean, sessionId: Long = activeSessionId) {
        if (teardownRequested || sessionId == 0L || data.isEmpty()) return
        val direct = synchronized(gateLock) {
            if (teardownRequested || activeSessionId != sessionId) return
            if (firstInputSessionId != sessionId) {
                firstInputSessionId = sessionId
                stageCallback?.invoke("video.input.first")
                diagnosticCallback?.invoke("video.input.first sid=$sessionId h265=$isH265 gated=${gate.currentState() == MirrorFrameGate.State.GATED}")
            }
            gate.offer(data, ntpTimeNs, isH265)
        }
        if (!direct) return
        synchronized(lock) {
            if (teardownRequested || activeSessionId != sessionId) return
            _feedFrameLocked(data, ntpTimeNs, isH265)
        }
    }

    private fun _feedFrameLocked(data: ByteArray, ntpTimeNs: Long, isH265: Boolean) {
        _updateStats(data.size)
        if (videoWidth == 0 || videoHeight == 0) return

        if (isH265 != currentH265 && (recovery.pending || recovery.hasRetainedData())) {
            recovery.cancel()
        }
        val flags = MirrorFrameGate.classifyAnnexB(data, isH265)
        val hasParams = (flags and MirrorFrameGate.FLAG_PARAM_SET) != 0
        val hasIdr = (flags and MirrorFrameGate.FLAG_IDR) != 0
        val hasKeyframeOrConfig = hasParams || hasIdr

        if (recovery.pending) {
            if (recovery.isRetainedMode && hasParams && hasIdr) {
                recovery.yieldPendingToFreshKeyframe()
            } else {
                val frame = PendingFrame(data.copyOf(), ntpTimeNs, isH265)
                if (recovery.isRetainedMode) {
                    if (hasKeyframeOrConfig) {
                        recovery.retain(frame, data.size, hasParamSet = hasParams, hasIdrSlice = hasIdr)
                    } else {
                        recovery.append(frame, data.size)
                    }
                } else {
                    recovery.append(frame, data.size)
                }
                return
            }
        }
        if (!firstOutputEmitted) {
            recovery.retain(
                PendingFrame(data.copyOf(), ntpTimeNs, isH265),
                data.size,
                hasParamSet = hasParams,
                hasIdrSlice = hasIdr,
            )
        }
        if (codec == null || isH265 != currentH265) {
            // a stale reference frame decodes to corruption, so wait for a keyframe to (re)start
            if (!hasKeyframeOrConfig) {
                if (codec != null) stopCodec()
                return
            }
            stopCodec()
        }

        try {
            if (codec == null) {
                try {
                    startCodec(isH265)
                    check(codec != null) { "video surface unavailable" }
                } catch (e: Exception) {
                    Log.w(TAG, "Video startup failed; retrying after resource release", e)
                    _emitCodecError("startup", e)
                    stopCodec()
                    stageCallback?.invoke("video.decoder.retry-scheduled")
                    if (!recovery.beginFromRetained(VideoStartRecovery.DEFAULT_RETRY_DELAY_MS)) {
                        recovery.begin(PendingFrame(data.copyOf(), ntpTimeNs, isH265), data.size)
                    }
                    return
                }
            }
            _feedToCodec(data, ntpTimeNs)
            drainOutput()
        } catch (e: Exception) {
            _resetAfterDecodeError(e)
        }
    }

    private fun _noteHwPreFrameError(wasSw: Boolean, hadFirstFrame: Boolean) {
        if (!wasSw && !hadFirstFrame) {
            consecutiveHwPreFrameErrors++
            // Resolve the software candidate inside the guarded startCodec path.
            if (consecutiveHwPreFrameErrors == HW_PRE_FRAME_ERROR_THRESHOLD) {
                forceSoftwareForSession = true
                Log.w(TAG, "Switching to software decoder after $consecutiveHwPreFrameErrors HW decode failures before first frame")
                diagnosticCallback?.invoke(
                    "video.codec.fallback reason=hw_runtime_errors count=$consecutiveHwPreFrameErrors " +
                        "size=${videoWidth}x${videoHeight} sid=$activeSessionId"
                )
            }
        }
    }

    private fun _resetAfterDecodeError(e: Exception) {
        val hadFirstFrame = firstOutputEmitted
        val wasSw = currentCodecIsSw
        Log.w(TAG, "Codec error, resetting (codec=$codecName firstFrame=$hadFirstFrame sw=$wasSw)", e)
        _emitCodecError("decode", e, extra = "firstFrame=$hadFirstFrame sw=$wasSw")
        stopCodec()
        _noteHwPreFrameError(wasSw, hadFirstFrame)
        if (!wasSw && !hadFirstFrame && recovery.hasRetainedKeyframe()) {
            recovery.beginFromRetained(if (forceSoftwareForSession) SW_REPLAY_DELAY_MS else HW_REPLAY_DELAY_MS)
        }
    }

    private fun _feedToCodec(data: ByteArray, ntpTimeNs: Long): Boolean {
        val c = codec ?: return false
        // dropping a frame desyncs decoder until the next keyframe, but source would only send one on (re)connect
        val retries = if (firstFrameQueued) FEED_RETRIES else FIRST_FEED_RETRIES
        repeat(retries) {
            if (teardownRequested) return false
            val idx = c.dequeueInputBuffer(FEED_WAIT_US)
            if (idx >= 0) {
                val buf = c.getInputBuffer(idx)
                if (buf == null || data.size > buf.capacity()) {
                    c.queueInputBuffer(idx, 0, 0, 0, 0)
                    droppedFrames++
                    Log.w(TAG, "Decoder input buffer unavailable or too small (${data.size} > ${buf?.capacity() ?: 0}); dropping frame")
                    return false
                }
                buf.clear()
                buf.put(data)
                c.queueInputBuffer(idx, 0, data.size, ntpTimeNs / 1000, 0)
                if (!firstFrameQueued) _awaitFirstOutput(c, activeSessionId, FIRST_OUTPUT_POLLS)
                firstFrameQueued = true
                return true
            }
            drainOutput()
        }
        droppedFrames++
        Log.w(TAG, "Decoder input queue full; dropping frame. drops=$droppedFrames")
        return false
    }

    // A static screen may send just one IDR. The synchronous zero-timeout drain can run
    // before the decoder produces that frame, with no subsequent input to drive another drain.
    private fun _awaitFirstOutput(expected: VideoCodecHandle, sid: Long, remaining: Int) {
        _scheduleLocked(20L, sid) {
            if (codec !== expected || firstOutputEmitted) return@_scheduleLocked
            try {
                drainOutput()
                if (!firstOutputEmitted && remaining > 1) _awaitFirstOutput(expected, sid, remaining - 1)
            } catch (e: Exception) {
                _resetAfterDecodeError(e)
            }
        }
    }

    private fun _acquireInputSurface(): Surface? {
        testSurfaceProvider?.let { return it() }
        pipeline.start(activeSessionId)
        pipeline.setVideoSize(videoWidth, videoHeight)
        return pipeline.inputSurface
    }

    private fun _resolveCandidate(mime: String, h265: Boolean, swOnly: Boolean): VideoCodecCandidate? {
        testCandidateProvider?.let { return it(mime, h265, swOnly) }
        if (swOnly) {
            val sw = selector.software(mime, videoWidth, videoHeight) ?: return null
            return VideoCodecCandidate(name = sw.name, isSoftware = true, info = sw)
        }
        val info = (if (h265) hevcDecoder else avcDecoder) ?: return null
        val isSw = info.name.lowercase().let { it.startsWith("omx.google.") || it.startsWith("c2.android.") }
        return VideoCodecCandidate(name = info.name, isSoftware = isSw, info = info)
    }

    private fun startCodec(h265: Boolean) {
        // Always release any existing MediaCodec instance BEFORE creating a new one so single-slot
        // legacy hardware decoders (e.g. Amlogic Android 5.1.1) are never exhausted by overlapping instances.
        stopCodec()
        currentH265 = h265
        val s = _acquireInputSurface()
            ?: throw IllegalStateException("video surface unavailable")
        val mime = if (h265) DecoderSelector.HEVC else DecoderSelector.AVC

        firstFrameQueued = false
        firstOutputEmitted = false
        stageCallback?.invoke("codec.init")

        val primary = if (forceSoftwareForSession) {
            _resolveCandidate(mime, h265, swOnly = true)
                ?: _resolveCandidate(mime, h265, swOnly = false)
        } else {
            _resolveCandidate(mime, h265, swOnly = false)
        }

        try {
            val candidate = primary ?: error("no decoder selected for $mime")
            _startWithLadder(candidate, mime, s, h265)
        } catch (e: Exception) {
            _emitCodecError("hw-start", e, codecOverride = primary?.name)
            stopCodec()
            // strict hw decoders reject configs beyond their real limits (or no hw decoder was found)
            val sw = _resolveCandidate(mime, h265, swOnly = true)
            if (sw == null || sw.name == primary?.name) throw e
            Log.w(TAG, "Hardware decoder failed (${primary?.name}), trying software fallback (${sw.name})", e)
            _startWithLadder(sw, mime, s, h265)
        }
        Log.i(TAG, "Video codec started: $mime ${videoWidth}x${videoHeight} ($codecName)")
    }

    private fun _startWithLadder(candidate: VideoCodecCandidate, mime: String, s: Surface, h265: Boolean) {
        val cachedTry = DecoderSelector.cachedLadderTry(candidate.name, mime)
        var tryNum = cachedTry
        while (true) {
            val format = _format(mime, candidate.info)
            val more = if (candidate.info != null) {
                selector.lowLatencyOptions(format, candidate.info, mime, tryNum)
            } else {
                false
            }
            try {
                // Defensive release before each configure retry so old instances never linger.
                stopCodec()
                val createStartNs = System.nanoTime()
                val instance = codecFactory(candidate.name)
                val createMs = (System.nanoTime() - createStartNs) / 1_000_000L
                _startDecoder(instance, format, s, h265, candidate.isSoftware, tryNum, createMs)
                DecoderSelector.recordLadderSuccess(candidate.name, mime, tryNum)
                return
            } catch (e: Exception) {
                if (!more) {
                    if (cachedTry > 0) {
                        DecoderSelector.recordLadderSuccess(candidate.name, mime, 0)
                    }
                    throw e
                }
                Log.w(TAG, "configure try $tryNum failed (${candidate.name}): $format", e)
                tryNum++
            }
        }
    }

    private fun _format(mime: String, info: MediaCodecInfo?) = MediaFormat.createVideoFormat(mime, videoWidth, videoHeight).apply {
        setInteger(MediaFormat.KEY_FRAME_RATE, maxFps)
        if (info != null && selector.adaptive(info, mime)) {
            setInteger(MediaFormat.KEY_MAX_WIDTH, videoWidth)
            setInteger(MediaFormat.KEY_MAX_HEIGHT, videoHeight)
        }
        setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, maxOf(videoWidth * videoHeight * 3 / 4, 1024 * 1024))
        if (enforceSdr && Build.VERSION.SDK_INT >= 24) {
            setInteger(MediaFormat.KEY_COLOR_STANDARD, MediaFormat.COLOR_STANDARD_BT709)
            setInteger(MediaFormat.KEY_COLOR_RANGE, MediaFormat.COLOR_RANGE_LIMITED)
            setInteger(MediaFormat.KEY_COLOR_TRANSFER, MediaFormat.COLOR_TRANSFER_SDR_VIDEO)
        }
        if (android.os.Build.VERSION.SDK_INT >= 29) {
            setInteger(MediaFormat.KEY_ALLOW_FRAME_DROP, if (keyAllowFrameDrop) 1 else 0)
        }
    }

    private fun _startDecoder(
        c: VideoCodecHandle,
        format: MediaFormat,
        surface: Surface,
        h265: Boolean,
        isSoftware: Boolean,
        tryNum: Int = 0,
        createMs: Long = 0L,
    ) {
        val configMs: Long
        val startMs: Long
        try {
            val configStartNs = System.nanoTime()
            c.configure(format, surface)
            configMs = (System.nanoTime() - configStartNs) / 1_000_000L
            val startStartNs = System.nanoTime()
            c.start()
            startMs = (System.nanoTime() - startStartNs) / 1_000_000L
        } catch (e: Exception) {
            try { c.stop() } catch (_: Exception) {}
            try { c.release() } catch (_: Exception) {}
            throw e
        }
        codec = c
        currentCodecIsSw = isSoftware
        codecName = (if (h265) "H.265" else "H.264") + " (${c.name})"
        stageCallback?.invoke("codec.start")
        diagnosticCallback?.invoke(
            "video.codec.name codec=$codecName size=${videoWidth}x${videoHeight} sw=$isSoftware " +
                "try=$tryNum createMs=$createMs configMs=$configMs startMs=$startMs sid=$activeSessionId"
        )
    }

    private fun stopCodec() {
        firstOutputEmitted = false
        currentCodecIsSw = false
        _frameIntervalIdx = 0
        _frameIntervalCount = 0
        _lastOutputFrameNs = 0L
        _ptsBaseUs = Long.MIN_VALUE
        _wallBaseNs = 0L
        codec?.let {
            try { it.stop() } catch (_: Exception) {}
            // release must still run when stop throws on an old vendor codec.
            try { it.release() } catch (_: Exception) {}
        }
        codec = null
    }

    private fun drainOutput() {
        val c = codec ?: return
        val info = MediaCodec.BufferInfo()
        while (!teardownRequested) {
            val idx = c.dequeueOutputBuffer(info, 0)
            if (idx == MediaCodec.INFO_TRY_AGAIN_LATER) break
            if (idx < 0) continue // INFO_OUTPUT_FORMAT_CHANGED / INFO_OUTPUT_BUFFERS_CHANGED
            if (scheduledOutputBufferRelease && info.presentationTimeUs > 0L) {
                // schedule frame at VSYNC matching its NTP presentation time; re-anchor on clock jumps/drift
                val ptsUs = info.presentationTimeUs
                val nowNs = System.nanoTime()
                var targetNs = if (_ptsBaseUs == Long.MIN_VALUE) nowNs else _wallBaseNs + (ptsUs - _ptsBaseUs) * 1000L
                if (_ptsBaseUs == Long.MIN_VALUE || kotlin.math.abs(targetNs - nowNs) > 500_000_000L) {
                    _ptsBaseUs = ptsUs
                    _wallBaseNs = nowNs
                    targetNs = nowNs
                }
                c.releaseOutputBuffer(idx, targetNs)
            } else {
                c.releaseOutputBuffer(idx, true)
            }
            if (!firstOutputEmitted) {
                firstOutputEmitted = true
                consecutiveHwPreFrameErrors = 0
                recovery.onFirstFrameEmitted()
                stageCallback?.invoke("video.first-frame")
                diagnosticCallback?.invoke(
                    "video.first-frame codec=$codecName size=${videoWidth}x${videoHeight} sw=$currentCodecIsSw sid=$activeSessionId"
                )
            }
            _recordOutputFrameTime()
        }
    }

    private fun _emitCodecError(stage: String, error: Throwable, codecOverride: String? = null, extra: String = "") {
        val name = (codecOverride ?: codecName).ifBlank { "none" }
        val summary = errorSummary(error)
        val suffix = if (extra.isNotBlank()) " $extra" else ""
        stageCallback?.invoke("video.codec.error")
        diagnosticCallback?.invoke(
            "video.codec.error stage=$stage codec=$name size=${videoWidth}x${videoHeight} error=$summary$suffix sid=$activeSessionId"
        )
    }

    fun release() = releaseSessionSync()

    private fun _recordOutputFrameTime() {
        val now = System.nanoTime()
        if (_lastOutputFrameNs > 0) {
            _frameIntervalsNs[_frameIntervalIdx % _frameIntervalsNs.size] = now - _lastOutputFrameNs
            _frameIntervalIdx++
            _frameIntervalCount++
        }
        _lastOutputFrameNs = now
    }

    private fun _computeFramePacingJitterUs(): Long {
        val count = _frameIntervalCount.coerceAtMost(_frameIntervalsNs.size)
        if (count < 2) return 0

        var sum = 0.0
        var sumSq = 0.0
        for (i in 0 until count) {
            val interval = _frameIntervalsNs[i].toDouble()
            sum += interval
            sumSq += interval * interval
        }
        val mean = sum / count
        val variance = (sumSq / count) - (mean * mean)
        return (kotlin.math.sqrt(variance.coerceAtLeast(0.0)) / 1000.0).toLong()
    }

    companion object {
        private const val TAG = "VideoRenderer"
        private const val BENCH_TAG = "BENCHMARK"
        private const val FEED_WAIT_US = 20_000L
        private const val FEED_RETRIES = 10
        private const val FIRST_FEED_RETRIES = 50
        private const val FIRST_OUTPUT_POLLS = 50
        private const val HW_REPLAY_DELAY_MS = 50L
        private const val SW_REPLAY_DELAY_MS = 20L
        internal const val HW_PRE_FRAME_ERROR_THRESHOLD = 2

        internal fun errorSummary(error: Throwable): String {
            val type = error.javaClass.simpleName.ifEmpty { error.javaClass.name }
            val msg = DiagnosticReport.redact(error.message.orEmpty()).replace('\n', ' ').trim().take(160)
            return if (msg.isEmpty()) type else "$type: $msg"
        }
    }
}
