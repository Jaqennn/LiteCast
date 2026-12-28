package io.github.jqssun.airplay.renderer

import android.content.Context
import android.graphics.SurfaceTexture
import android.media.MediaCodec
import android.media.MediaFormat
import android.opengl.EGL14
import android.opengl.EGLContext
import android.opengl.EGLDisplay
import android.opengl.EGLSurface
import android.os.Looper
import android.view.Surface
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements
import org.robolectric.shadows.ShadowEGL14
import org.robolectric.util.ReflectionHelpers
import java.nio.ByteBuffer
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29])
class VideoRendererLifecycleTest {

    @Before
    fun provideEglSentinel() {
        DecoderSelector.clearCachesForTest()
        ReflectionHelpers.setStaticField(
            EGL14::class.java,
            "EGL_NO_SURFACE",
            ReflectionHelpers.callConstructor<EGLSurface>(
                EGLSurface::class.java,
                ReflectionHelpers.ClassParameter.from(java.lang.Long.TYPE, 0L),
            ),
        )
    }

    private fun h264Idr(): ByteArray = byteArrayOf(
        0, 0, 0, 1, 0x67, 0x42, 0x00, 0x1E,
        0, 0, 0, 1, 0x68, 0xCE.toByte(), 0x3C, 0x80.toByte(),
        0, 0, 0, 1, 0x65, 0x88.toByte(), 0x84.toByte(), 0x21, 0x11,
    )

    private fun h264ParamSets(): ByteArray = byteArrayOf(
        0, 0, 0, 1, 0x67, 0x42, 0x00, 0x1E,
        0, 0, 0, 1, 0x68, 0xCE.toByte(), 0x3C, 0x80.toByte(),
    )

    private fun h264BareIdr(): ByteArray = byteArrayOf(
        0, 0, 0, 1, 0x65, 0x88.toByte(), 0x84.toByte(), 0x21, 0x11,
    )

    private fun h264PFrame(): ByteArray = byteArrayOf(
        0, 0, 0, 1, 0x41, 0x9A.toByte(), 0x24, 0x6C, 0x01,
    )

    private fun h265ParamSets(): ByteArray = byteArrayOf(
        0, 0, 0, 1, 0x40, 0x01, 0x0C, 0x01, // VPS (type 32)
        0, 0, 0, 1, 0x42, 0x01, 0x01, 0x01, // SPS (type 33)
        0, 0, 0, 1, 0x44, 0x01, 0xC1.toByte(), 0x72, // PPS (type 34)
    )

    private fun h265BareIdr(): ByteArray = byteArrayOf(
        0, 0, 0, 1, 0x26, 0x01, 0xAF.toByte(), 0x06, 0x11, // IDR_W_RADL (type 19)
    )

    private fun h265PFrame(): ByteArray = byteArrayOf(
        0, 0, 0, 1, 0x02, 0x01, 0xD0.toByte(), 0x03, 0x01, // TRAIL_R (type 1)
    )

    private class FakeCodec(
        override val name: String,
        private val events: MutableList<String>,
        private val liveInstances: AtomicInteger,
        private val maxConcurrentInstances: AtomicInteger,
        private val failConfigure: Boolean = false,
        private val failDequeueInput: Boolean = false,
        private val inputQueueFullAfterQueues: Int = -1,
        private val failDequeueOutputAfterPolls: Int = -1,
        private val failRender: Boolean = false,
        private val emitOutputOnce: Boolean = true,
        private var delayedPolls: Int = 0,
        private val queuedFrames: MutableList<ByteArray>? = null,
    ) : VideoCodecHandle {
        lateinit var outputSurface: Surface
        private var released = false
        private var outputRemaining = if (emitOutputOnce) 1 else 0
        private var outputPolls = 0
        private var queuedCount = 0
        private val inputBuf = ByteBuffer.allocate(4096)

        init {
            val now = liveInstances.incrementAndGet()
            maxConcurrentInstances.updateAndGet { maxOf(it, now) }
            events.add("create:$name")
        }

        override fun configure(format: MediaFormat, surface: Surface) {
            outputSurface = surface
            events.add("configure:$name")
            if (failConfigure) throw IllegalStateException("hw configure rejected")
        }

        override fun start() {
            events.add("start:$name")
        }

        override fun dequeueInputBuffer(timeoutUs: Long): Int {
            if (failDequeueInput) throw IllegalStateException("amlogic omx runtime fault")
            if (inputQueueFullAfterQueues >= 0 && queuedCount >= inputQueueFullAfterQueues) {
                return MediaCodec.INFO_TRY_AGAIN_LATER
            }
            return 0
        }

        override fun getInputBuffer(index: Int): ByteBuffer = inputBuf

        override fun queueInputBuffer(index: Int, offset: Int, size: Int, presentationTimeUs: Long, flags: Int) {
            queuedCount++
            events.add("queue:$name")
            if (queuedFrames != null && size > 0) {
                val copy = ByteArray(size)
                val dup = inputBuf.duplicate()
                dup.position(offset)
                dup.get(copy)
                queuedFrames.add(copy)
            }
        }

        override fun dequeueOutputBuffer(info: MediaCodec.BufferInfo, timeoutUs: Long): Int {
            outputPolls++
            if (failDequeueOutputAfterPolls > 0 && outputPolls >= failDequeueOutputAfterPolls) {
                throw IllegalStateException("mtk omx async fault 0x80001000")
            }
            if (delayedPolls > 0) {
                delayedPolls--
                return MediaCodec.INFO_TRY_AGAIN_LATER
            }
            if (outputRemaining > 0) {
                outputRemaining--
                info.presentationTimeUs = 1000L
                return 0
            }
            return MediaCodec.INFO_TRY_AGAIN_LATER
        }

        override fun releaseOutputBuffer(index: Int, render: Boolean) {
            if (failRender) throw IllegalStateException("renderer rejected output")
            events.add("render:$name")
        }

        override fun releaseOutputBuffer(index: Int, renderTimestampNs: Long) {
            events.add("render:$name")
        }

        override fun stop() {
            events.add("stop:$name")
        }

        override fun release() {
            if (!released) {
                released = true
                liveInstances.decrementAndGet()
                events.add("release:$name")
            }
        }
    }

    @Test
    fun staticScreenDrainsDelayedOutputWithoutAnotherInputFrame() {
        val (renderer, surface) = newRenderer()
        val rendered = CountDownLatch(1)
        val events = CopyOnWriteArrayList<String>()
        val live = AtomicInteger()
        renderer.testCandidateProvider = { _, _, _ -> VideoCodecCandidate("hw", false) }
        renderer.codecFactory = { FakeCodec(it, events, live, AtomicInteger(), delayedPolls = 2) }
        renderer.stageCallback = { if (it == "video.first-frame") rendered.countDown() }

        try {
            renderer.setResolution(1280, 720)
            renderer.startSession(12L)
            renderer.feedFrame(h264Idr(), 1_000_000L, false)
            assertTrue(rendered.await(2, TimeUnit.SECONDS))
            assertEquals(1, events.count { it == "queue:hw" })
            assertEquals(1, events.count { it == "render:hw" })
        } finally {
            renderer.stopSession(12L)
            surface.release()
        }
        assertEquals(0, live.get())
    }

    @Test
    fun lateKeyframeCannotOpenReplacementStreamOrClaimItsFirstInput() {
        val (renderer, surface) = newRenderer()
        val diagnostics = CopyOnWriteArrayList<String>()
        renderer.diagnosticCallback = { diagnostics.add(it) }
        try {
            renderer.armSessionGate(10L)
            renderer.armSessionGate(11L)
            renderer.feedFrame(h264Idr(), 1_000_000L, false, sessionId = 10L)
            assertTrue(diagnostics.isEmpty())
            renderer.feedFrame(h264Idr(), 2_000_000L, false, sessionId = 11L)
            renderer.feedFrame(h264PFrame(), 3_000_000L, false, sessionId = 11L)
            assertTrue(diagnostics.single().contains("video.input.first sid=11"))
            assertTrue(diagnostics.single().contains("gated=true"))
        } finally {
            renderer.stopSession(11L)
            surface.release()
        }
    }

    private fun newRenderer(): Pair<VideoRenderer, Surface> {
        val ctx = ApplicationProvider.getApplicationContext<Context>()
        val renderer = VideoRenderer(ctx)
        val surface = Surface(SurfaceTexture(1))
        renderer.testSurfaceProvider = { surface }
        renderer.scheduledOutputBufferRelease = false
        return renderer to surface
    }

    @Implements(EGL14::class)
    class TransientEglFailure : ShadowEGL14() {
        companion object {
            @Volatile var reject = false

            @JvmStatic
            @Implementation(methodName = "eglMakeCurrent")
            @Suppress("UNUSED_PARAMETER")
            fun makeCurrent(display: EGLDisplay?, draw: EGLSurface?, read: EGLSurface?, context: EGLContext?) = !reject
        }
    }

    @Test
    @Config(shadows = [TransientEglFailure::class])
    fun failedMakeCurrentPreservesStaticFrameAndCodecInputUntilRebind() {
        val displayed = LinkedBlockingQueue<Long>()
        val errors = LinkedBlockingQueue<String>()
        val pipeline = VideoPipeline({ displayed.add(it) }, { _, cause -> errors.add(cause) })
        val old = Surface(SurfaceTexture(1))
        val replacement = Surface(SurfaceTexture(2))
        try {
            pipeline.start(8L)
            val input = checkNotNull(pipeline.inputSurface)
            pipeline.setDisplaySurface(old)
            TransientEglFailure.reject = true
            input.unlockCanvasAndPost(input.lockCanvas(null))
            shadowOf(Looper.getMainLooper()).idle()
            assertTrue(errors.poll(3, TimeUnit.SECONDS)?.startsWith("eglMakeCurrent") == true)
            pipeline.setDisplaySurface(null)
            assertTrue(input.isValid)
            assertTrue(displayed.isEmpty())

            TransientEglFailure.reject = false
            pipeline.setDisplaySurface(replacement)
            assertEquals(8L, displayed.poll(3, TimeUnit.SECONDS))
        } finally {
            TransientEglFailure.reject = false
            pipeline.release()
            old.release()
            replacement.release()
        }
    }

    @Test
    fun mirrorRestartReusesInputAndOnlyReportsNewSwapsWithOffThreadDiagnostics() {
        val (renderer, display) = newRenderer()
        renderer.testSurfaceProvider = null // Exercise the GL worker and Robolectric's EGL shadow.
        val frames = LinkedBlockingQueue<Pair<Long, Thread>>()
        val diagnostics = LinkedBlockingQueue<Thread>()
        renderer.firstFrameCallback = { frames.add(it to Thread.currentThread()) }
        renderer.diagnosticCallback = {
            if (it.startsWith("video.first-display ")) diagnostics.add(Thread.currentThread())
        }
        lateinit var codec: FakeCodec
        renderer.testCandidateProvider = { _, _, _ -> VideoCodecCandidate("hw", false) }
        renderer.codecFactory = {
            FakeCodec(it, mutableListOf(), AtomicInteger(), AtomicInteger()).also { codec = it }
        }

        fun postFrame(input: Surface) {
            input.unlockCanvasAndPost(input.lockCanvas(null))
        }
        try {
            renderer.setResolution(1280, 720)
            renderer.setSurface(display)
            renderer.startSession(1L)
            renderer.feedFrame(h264Idr(), 1_000_000L, false)
            val input = codec.outputSurface
            postFrame(input)
            shadowOf(Looper.getMainLooper()).idle()
            val first = checkNotNull(frames.poll(3, TimeUnit.SECONDS))
            assertEquals(1L, first.first)
            assertNotSame(first.second, checkNotNull(diagnostics.poll(3, TimeUnit.SECONDS)))

            postFrame(input) // Leave a SurfaceTexture callback queued for the old session.
            renderer.stopSession(1L)
            assertTrue(input.isValid)
            renderer.startSession(2L)
            renderer.feedFrame(h264Idr(), 2_000_000L, false)
            assertSame(input, codec.outputSurface)
            shadowOf(Looper.getMainLooper()).idle()
            renderer.setSurface(display)
            renderer.clearSurface(display)
            assertTrue(frames.isEmpty())

            // A lone static frame decoded offscreen must paint when a display returns.
            postFrame(input)
            shadowOf(Looper.getMainLooper()).idle()
            renderer.setSurface(display)
            assertEquals(2L, frames.poll(3, TimeUnit.SECONDS)?.first)
        } finally {
            renderer.release()
            display.release()
        }
    }

    @Test
    fun oldSurfaceDestructionDoesNotClearNewDisplay() {
        val (renderer, old) = newRenderer()
        val replacement = Surface(SurfaceTexture(2))
        try {
            renderer.setSurface(old)
            renderer.setSurface(replacement)
            renderer.clearSurface(old)
            assertTrue(renderer.hasDisplaySurface())
            renderer.clearSurface(replacement)
            assertFalse(renderer.hasDisplaySurface())
        } finally {
            old.release()
            replacement.release()
        }
    }

    @Test
    fun reconfigAlwaysStopsAndReleasesOldCodecBeforeCreatingNewInstance() {
        val (renderer, surface) = newRenderer()
        val events = CopyOnWriteArrayList<String>()
        val live = AtomicInteger(0)
        val maxLive = AtomicInteger(0)
        val stages = CopyOnWriteArrayList<String>()
        val diagnostics = CopyOnWriteArrayList<String>()

        renderer.stageCallback = { stages.add(it) }
        renderer.diagnosticCallback = { diagnostics.add(it) }
        renderer.testCandidateProvider = { _, _, swOnly ->
            if (swOnly) VideoCodecCandidate("OMX.google.h264.decoder", isSoftware = true)
            else VideoCodecCandidate("OMX.amlogic.avc.decoder.awesome", isSoftware = false)
        }
        renderer.codecFactory = { name ->
            FakeCodec(name, events, live, maxLive)
        }

        try {
            renderer.setResolution(1920, 1080)
            renderer.armSessionGate(sessionId = 1L)
            renderer.feedFrame(h264Idr(), 1_000_000L, isH265 = false)
            renderer.openGateAndFlush(sessionId = 1L)

            // Resolution change from another thread must stop+release before next codec create
            renderer.setResolution(1440, 1080)
            renderer.feedFrame(h264Idr(), 2_000_000L, isH265 = false)
            renderer.stopSession(sessionId = 1L)

            assertEquals("Must never overlap two MediaCodec instances", 1, maxLive.get())
            assertEquals("All MediaCodec instances must be released after stopSession", 0, live.get())

            val firstCreate = events.indexOf("create:OMX.amlogic.avc.decoder.awesome")
            val firstRelease = events.indexOf("release:OMX.amlogic.avc.decoder.awesome")
            val secondCreate = events.lastIndexOf("create:OMX.amlogic.avc.decoder.awesome")
            assertTrue(firstCreate in 0 until firstRelease)
            assertTrue("Old codec must be released before creating replacement", firstRelease < secondCreate)

            assertTrue("Stage trace must use hyphenated video.first-frame", stages.contains("video.first-frame"))
            assertTrue(diagnostics.any { it.startsWith("video.codec.name ") && it.contains("OMX.amlogic.avc.decoder.awesome") })
            assertTrue(diagnostics.any { it.startsWith("video.first-frame ") })
        } finally {
            surface.release()
        }
    }

    @Test
    fun staleSessionStopNeverKillsNewerSession() {
        val (renderer, surface) = newRenderer()
        val events = CopyOnWriteArrayList<String>()
        val live = AtomicInteger(0)
        val maxLive = AtomicInteger(0)

        renderer.testCandidateProvider = { _, _, _ ->
            VideoCodecCandidate("OMX.amlogic.avc.decoder.awesome", isSoftware = false)
        }
        renderer.codecFactory = { name -> FakeCodec(name, events, live, maxLive) }

        try {
            renderer.setResolution(1280, 720)
            renderer.armSessionGate(sessionId = 1L)
            renderer.armSessionGate(sessionId = 2L)

            // Delayed teardown callbacks from session 1 must be ignored
            renderer.beginTeardown(sessionId = 1L)
            renderer.stopSession(sessionId = 1L)
            renderer.releaseSessionSync(sessionId = 1L)

            renderer.feedFrame(h264Idr(), 10_000_000L, isH265 = false)
            renderer.openGateAndFlush(sessionId = 2L)
            renderer.setResolution(1920, 1080, sessionId = 1L)
            renderer.feedFrame(h264PFrame(), 20_000_000L, isH265 = false)

            assertEquals("Session 2 must remain active with 1 live codec", 1, live.get())
            assertTrue(events.any { it == "render:OMX.amlogic.avc.decoder.awesome" })

            renderer.stopSession(sessionId = 2L)
            assertEquals(0, live.get())
        } finally {
            surface.release()
        }
    }

    @Test
    fun repeatedHwRuntimeErrorsBeforeFirstFrameLogErrorAndFallbackToSoftware() {
        val (renderer, surface) = newRenderer()
        val events = CopyOnWriteArrayList<String>()
        val live = AtomicInteger(0)
        val maxLive = AtomicInteger(0)
        val diagnostics = CopyOnWriteArrayList<String>()

        renderer.diagnosticCallback = { diagnostics.add(it) }
        renderer.testCandidateProvider = { _, _, swOnly ->
            if (swOnly) VideoCodecCandidate("OMX.google.h264.decoder", isSoftware = true)
            else VideoCodecCandidate("OMX.amlogic.avc.decoder.awesome", isSoftware = false)
        }
        renderer.codecFactory = { name ->
            val isHw = name.contains("amlogic")
            FakeCodec(
                name = name,
                events = events,
                liveInstances = live,
                maxConcurrentInstances = maxLive,
                failDequeueInput = isHw,
                emitOutputOnce = !isHw,
            )
        }

        try {
            renderer.setResolution(1280, 720)
            renderer.startSession(sessionId = 3L)

            // Two consecutive HW runtime decode failures before any first frame
            renderer.feedFrame(h264Idr(), 1_000_000L, isH265 = false)
            renderer.feedFrame(h264Idr(), 2_000_000L, isH265 = false)

            // Third keyframe must switch to software decoder and render first frame
            renderer.feedFrame(h264Idr(), 3_000_000L, isH265 = false)

            assertEquals("Must never overlap codec instances during error fallback", 1, maxLive.get())
            assertTrue(diagnostics.any { it.startsWith("video.codec.error ") && it.contains("IllegalStateException") })
            assertTrue(diagnostics.any { it.startsWith("video.codec.fallback ") })
            assertTrue(diagnostics.any { it.startsWith("video.first-frame ") && it.contains("OMX.google.h264.decoder") })
            assertTrue(renderer.codecName.contains("OMX.google.h264.decoder"))

            renderer.stopSession(sessionId = 3L)
            assertEquals(0, live.get())
        } finally {
            surface.release()
        }
    }

    @Test
    fun failedOutputSubmissionDoesNotCountAsFirstFrameOrPreventFallback() {
        val (renderer, surface) = newRenderer()
        val events = mutableListOf<String>()
        val live = AtomicInteger()
        val maxLive = AtomicInteger()
        renderer.diagnosticCallback = { events.add(it) }
        renderer.testCandidateProvider = { _, _, sw -> VideoCodecCandidate(if (sw) "sw" else "hw", sw) }
        renderer.codecFactory = { name -> FakeCodec(name, events, live, maxLive, failRender = name == "hw") }
        try {
            renderer.setResolution(1280, 720)
            renderer.startSession(6L)
            repeat(VideoRenderer.HW_PRE_FRAME_ERROR_THRESHOLD) {
                renderer.feedFrame(h264Idr(), 1_000_000L, false)
            }
            assertFalse(events.any { it.startsWith("video.first-frame ") })
            renderer.feedFrame(h264Idr(), 2_000_000L, false)
            assertTrue(events.single { it.startsWith("video.first-frame ") }.contains("sw=true"))
        } finally {
            renderer.stopSession(6L)
            surface.release()
        }
    }

    @Test
    fun asyncHwErrorAfterSplitParamSetsAndBareIdrReplaysCompleteSequenceOnSoftware() {
        val (renderer, surface) = newRenderer()
        val events = CopyOnWriteArrayList<String>()
        val live = AtomicInteger()
        val maxLive = AtomicInteger()
        val diagnostics = CopyOnWriteArrayList<String>()
        val swQueued = mutableListOf<ByteArray>()
        val scheduled = ArrayDeque<Pair<Long, () -> Unit>>()
        renderer.testScheduler = { delayMs, task -> scheduled.addLast(delayMs to task) }
        renderer.diagnosticCallback = { diagnostics.add(it) }
        renderer.testCandidateProvider = { _, _, swOnly ->
            if (swOnly) VideoCodecCandidate("OMX.google.h264.decoder", isSoftware = true)
            else VideoCodecCandidate("OMX.MTK.VIDEO.DECODER.AVC", isSoftware = false)
        }
        renderer.codecFactory = { name ->
            val isHw = name.contains("MTK")
            FakeCodec(
                name = name,
                events = events,
                liveInstances = live,
                maxConcurrentInstances = maxLive,
                // Three synchronous drains (spsPps, bareIdr, pFrame) return TRY_AGAIN_LATER;
                // the 4th poll runs asynchronously in _awaitFirstOutput and throws.
                failDequeueOutputAfterPolls = if (isHw) 4 else -1,
                emitOutputOnce = !isHw,
                queuedFrames = if (isHw) null else swQueued,
            )
        }
        val spsPps = h264ParamSets()
        val bareIdr = h264BareIdr()
        val pFrame = h264PFrame()
        try {
            renderer.setResolution(498, 1080)
            renderer.startSession(7L)
            // Split [SPS+PPS] followed by bare [IDR] and a [P-frame], with no second IDR.
            renderer.feedFrame(spsPps, 1_000_000L, isH265 = false)
            renderer.feedFrame(bareIdr, 2_000_000L, isH265 = false)
            renderer.feedFrame(pFrame, 3_000_000L, isH265 = false)

            assertFalse(
                "Async HW error must not have fired synchronously during feedFrame",
                diagnostics.any { it.startsWith("video.codec.error ") },
            )

            var steps = 0
            while (scheduled.isNotEmpty() && steps < 20) {
                steps++
                scheduled.removeFirst().second.invoke()
            }

            assertEquals("Must never overlap codec instances during replay fallback", 1, maxLive.get())
            assertTrue(diagnostics.any { it.startsWith("video.codec.fallback ") })
            assertTrue(diagnostics.any { it.startsWith("video.first-frame ") && it.contains("OMX.google.h264.decoder") })
            assertEquals(3, swQueued.size)
            assertArrayEquals(spsPps, swQueued[0])
            assertArrayEquals(bareIdr, swQueued[1])
            assertArrayEquals(pFrame, swQueued[2])
        } finally {
            renderer.stopSession(7L)
            surface.release()
        }
    }

    @Test
    fun asyncHwErrorAfterSplitH265ParamSetsAndBareIdrReplaysCompleteSequenceOnSoftware() {
        val (renderer, surface) = newRenderer()
        val events = CopyOnWriteArrayList<String>()
        val live = AtomicInteger()
        val maxLive = AtomicInteger()
        val diagnostics = CopyOnWriteArrayList<String>()
        val swQueued = mutableListOf<ByteArray>()
        val scheduled = ArrayDeque<Pair<Long, () -> Unit>>()
        renderer.testScheduler = { delayMs, task -> scheduled.addLast(delayMs to task) }
        renderer.diagnosticCallback = { diagnostics.add(it) }
        renderer.testCandidateProvider = { _, h265, swOnly ->
            assertTrue(h265)
            if (swOnly) VideoCodecCandidate("OMX.google.hevc.decoder", isSoftware = true)
            else VideoCodecCandidate("OMX.MTK.VIDEO.DECODER.HEVC", isSoftware = false)
        }
        renderer.codecFactory = { name ->
            val isHw = name.contains("MTK")
            FakeCodec(
                name = name,
                events = events,
                liveInstances = live,
                maxConcurrentInstances = maxLive,
                failDequeueOutputAfterPolls = if (isHw) 4 else -1,
                emitOutputOnce = !isHw,
                queuedFrames = if (isHw) null else swQueued,
            )
        }
        val vpsSpsPps = h265ParamSets()
        val bareIdr = h265BareIdr()
        val pFrame = h265PFrame()
        try {
            renderer.setResolution(1920, 1080)
            renderer.startSession(17L)
            renderer.feedFrame(vpsSpsPps, 1_000_000L, isH265 = true)
            renderer.feedFrame(bareIdr, 2_000_000L, isH265 = true)
            renderer.feedFrame(pFrame, 3_000_000L, isH265 = true)

            assertFalse(diagnostics.any { it.startsWith("video.codec.error ") })

            var steps = 0
            while (scheduled.isNotEmpty() && steps < 20) {
                steps++
                scheduled.removeFirst().second.invoke()
            }

            assertEquals(1, maxLive.get())
            assertTrue(diagnostics.any { it.startsWith("video.codec.fallback ") })
            assertTrue(diagnostics.any { it.startsWith("video.first-frame ") && it.contains("OMX.google.hevc.decoder") })
            assertEquals(3, swQueued.size)
            assertArrayEquals(vpsSpsPps, swQueued[0])
            assertArrayEquals(bareIdr, swQueued[1])
            assertArrayEquals(pFrame, swQueued[2])
        } finally {
            renderer.stopSession(17L)
            surface.release()
        }
    }

    @Test
    fun startupFailureKeeps300msRetryWindowWithoutCountingHwPreFrameErrors() {
        val (renderer, surface) = newRenderer()
        val events = CopyOnWriteArrayList<String>()
        val live = AtomicInteger()
        val maxLive = AtomicInteger()
        val diagnostics = CopyOnWriteArrayList<String>()
        val scheduled = ArrayDeque<Pair<Long, () -> Unit>>()
        var surfaceAvailable = false
        renderer.testSurfaceProvider = { if (surfaceAvailable) surface else null }
        renderer.testScheduler = { delayMs, task -> scheduled.addLast(delayMs to task) }
        renderer.diagnosticCallback = { diagnostics.add(it) }
        renderer.testCandidateProvider = { _, _, swOnly ->
            if (swOnly) VideoCodecCandidate("OMX.google.h264.decoder", isSoftware = true)
            else VideoCodecCandidate("OMX.amlogic.avc.decoder.awesome", isSoftware = false)
        }
        renderer.codecFactory = { name -> FakeCodec(name, events, live, maxLive) }

        try {
            renderer.setResolution(1280, 720)
            renderer.startSession(18L)
            renderer.feedFrame(h264Idr(), 1_000_000L, isH265 = false)

            // Initial retry + two more startup failures must all keep the 300ms delay.
            assertEquals(1, scheduled.size)
            val (delay1, task1) = scheduled.removeFirst()
            assertEquals(VideoStartRecovery.DEFAULT_RETRY_DELAY_MS, delay1)
            task1()

            assertEquals(1, scheduled.size)
            val (delay2, task2) = scheduled.removeFirst()
            assertEquals(VideoStartRecovery.DEFAULT_RETRY_DELAY_MS, delay2)
            task2()

            assertEquals(1, scheduled.size)
            val (delay3, task3) = scheduled.removeFirst()
            assertEquals(VideoStartRecovery.DEFAULT_RETRY_DELAY_MS, delay3)

            // Surface becomes ready on the 3rd attempt: must still use HW decoder, not SW fallback.
            surfaceAvailable = true
            task3()

            assertFalse(diagnostics.any { it.startsWith("video.codec.fallback ") })
            assertTrue(
                diagnostics.any {
                    it.startsWith("video.first-frame ") &&
                        it.contains("OMX.amlogic.avc.decoder.awesome") &&
                        it.contains("sw=false")
                },
            )
            assertEquals(1, live.get())
        } finally {
            renderer.stopSession(18L)
            surface.release()
        }
    }

    @Test
    fun splitParamSetsAndBareIdrDuringRecoveryWaitPreserveParamSets() {
        val (renderer, surface) = newRenderer()
        val events = CopyOnWriteArrayList<String>()
        val live = AtomicInteger()
        val maxLive = AtomicInteger()
        val swQueued = mutableListOf<ByteArray>()
        val scheduled = ArrayDeque<Pair<Long, () -> Unit>>()
        renderer.testScheduler = { delayMs, task -> scheduled.addLast(delayMs to task) }
        renderer.testCandidateProvider = { _, _, swOnly ->
            if (swOnly) VideoCodecCandidate("OMX.google.h264.decoder", isSoftware = true)
            else VideoCodecCandidate("OMX.MTK.VIDEO.DECODER.AVC", isSoftware = false)
        }
        renderer.codecFactory = { name ->
            val isHw = name.contains("MTK")
            FakeCodec(
                name = name,
                events = events,
                liveInstances = live,
                maxConcurrentInstances = maxLive,
                failDequeueInput = isHw,
                emitOutputOnce = !isHw,
                queuedFrames = if (isHw) null else swQueued,
            )
        }
        val spsPps = h264ParamSets()
        val bareIdr = h264BareIdr()
        try {
            renderer.setResolution(498, 1080)
            renderer.startSession(19L)
            // Initial HW failure schedules retained replay.
            renderer.feedFrame(h264Idr(), 1_000_000L, isH265 = false)
            assertTrue(scheduled.isNotEmpty())
            val createsBeforeSplit = events.count { it.startsWith("create:") }

            // During the pending wait window, split [SPS+PPS] + [bare IDR] arrive.
            // Bare IDR must NOT yieldPendingToFreshKeyframe() and feed without [SPS+PPS].
            renderer.feedFrame(spsPps, 2_000_000L, isH265 = false)
            renderer.feedFrame(bareIdr, 3_000_000L, isH265 = false)
            assertEquals(createsBeforeSplit, events.count { it.startsWith("create:") })

            var steps = 0
            while (scheduled.isNotEmpty() && steps < 20) {
                steps++
                scheduled.removeFirst().second.invoke()
            }

            assertEquals(2, swQueued.size)
            assertArrayEquals(spsPps, swQueued[0])
            assertArrayEquals(bareIdr, swQueued[1])
        } finally {
            renderer.stopSession(19L)
            surface.release()
        }
    }

    @Test
    fun syncFirstFrameDuringReplaySurvivesSubsequentPFrameQueueFull() {
        val (renderer, surface) = newRenderer()
        val events = CopyOnWriteArrayList<String>()
        val live = AtomicInteger()
        val maxLive = AtomicInteger()
        val diagnostics = CopyOnWriteArrayList<String>()
        val swQueued = mutableListOf<ByteArray>()
        val scheduled = ArrayDeque<Pair<Long, () -> Unit>>()
        renderer.testScheduler = { delayMs, task -> scheduled.addLast(delayMs to task) }
        renderer.diagnosticCallback = { diagnostics.add(it) }
        renderer.testCandidateProvider = { _, _, swOnly ->
            if (swOnly) VideoCodecCandidate("OMX.google.h264.decoder", isSoftware = true)
            else VideoCodecCandidate("OMX.MTK.VIDEO.DECODER.AVC", isSoftware = false)
        }
        renderer.codecFactory = { name ->
            val isHw = name.contains("MTK")
            FakeCodec(
                name = name,
                events = events,
                liveInstances = live,
                maxConcurrentInstances = maxLive,
                failDequeueOutputAfterPolls = if (isHw) 4 else -1,
                // SW emits first frame on spsPps+bareIdr, then reports input queue full on the 3rd frame (pFrame).
                inputQueueFullAfterQueues = if (isHw) -1 else 2,
                emitOutputOnce = !isHw,
                queuedFrames = if (isHw) null else swQueued,
            )
        }
        val spsPps = h264ParamSets()
        val bareIdr = h264BareIdr()
        val pFrame = h264PFrame()
        try {
            renderer.setResolution(498, 1080)
            renderer.startSession(20L)
            renderer.feedFrame(spsPps, 1_000_000L, isH265 = false)
            renderer.feedFrame(bareIdr, 2_000_000L, isH265 = false)
            renderer.feedFrame(pFrame, 3_000_000L, isH265 = false)

            var steps = 0
            while (scheduled.isNotEmpty() && steps < 20) {
                steps++
                scheduled.removeFirst().second.invoke()
            }

            assertTrue(diagnostics.any { it.startsWith("video.first-frame ") && it.contains("OMX.google.h264.decoder") })
            assertFalse(diagnostics.any { it.contains("stage=recovery-exhausted") })
            assertEquals("Active SW decoder must remain alive after emitting first frame", 1, live.get())
            assertEquals(2, swQueued.size)
            assertArrayEquals(spsPps, swQueued[0])
            assertArrayEquals(bareIdr, swQueued[1])
        } finally {
            renderer.stopSession(20L)
            surface.release()
        }
    }

    @Test
    fun stopSessionAndResolutionChangeInvalidatePendingPreFirstFrameReplay() {
        val (renderer, surface) = newRenderer()
        val events = CopyOnWriteArrayList<String>()
        val live = AtomicInteger()
        val maxLive = AtomicInteger()
        val scheduled = ArrayDeque<Pair<Long, () -> Unit>>()
        renderer.testScheduler = { delayMs, task -> scheduled.addLast(delayMs to task) }
        renderer.testCandidateProvider = { _, _, swOnly ->
            if (swOnly) VideoCodecCandidate("OMX.google.h264.decoder", isSoftware = true)
            else VideoCodecCandidate("OMX.MTK.VIDEO.DECODER.AVC", isSoftware = false)
        }
        renderer.codecFactory = { name ->
            FakeCodec(
                name = name,
                events = events,
                liveInstances = live,
                maxConcurrentInstances = maxLive,
                failDequeueInput = name.contains("MTK"),
                emitOutputOnce = true,
            )
        }
        try {
            // Case 1: stopSession invalidates queued replay
            renderer.setResolution(498, 1080)
            renderer.startSession(8L)
            renderer.feedFrame(h264Idr(), 1_000_000L, isH265 = false)
            assertTrue(scheduled.isNotEmpty())
            val createsBeforeStop = events.count { it.startsWith("create:") }
            renderer.stopSession(8L)
            while (scheduled.isNotEmpty()) scheduled.removeFirst().second.invoke()
            assertEquals(createsBeforeStop, events.count { it.startsWith("create:") })
            assertEquals(0, live.get())

            // Case 2: setResolution in the same session invalidates stale replay
            renderer.startSession(9L)
            renderer.feedFrame(h264Idr(), 2_000_000L, isH265 = false)
            assertTrue(scheduled.isNotEmpty())
            val createsBeforeResize = events.count { it.startsWith("create:") }
            renderer.setResolution(1080, 498, sessionId = 9L)
            while (scheduled.isNotEmpty()) scheduled.removeFirst().second.invoke()
            assertEquals(createsBeforeResize, events.count { it.startsWith("create:") })
            assertEquals(0, live.get())
        } finally {
            renderer.stopSession(9L)
            surface.release()
        }
    }

    @Test
    fun hwConfigureFailureLogsAndImmediatelyFallsBackToSoftwareWithoutLeakingInstance() {
        val (renderer, surface) = newRenderer()
        val events = CopyOnWriteArrayList<String>()
        val live = AtomicInteger(0)
        val maxLive = AtomicInteger(0)
        val diagnostics = CopyOnWriteArrayList<String>()

        renderer.diagnosticCallback = { diagnostics.add(it) }
        renderer.testCandidateProvider = { _, _, swOnly ->
            if (swOnly) VideoCodecCandidate("OMX.google.h264.decoder", isSoftware = true)
            else VideoCodecCandidate("OMX.amlogic.avc.decoder.awesome", isSoftware = false)
        }
        renderer.codecFactory = { name ->
            FakeCodec(
                name = name,
                events = events,
                liveInstances = live,
                maxConcurrentInstances = maxLive,
                failConfigure = name.contains("amlogic"),
                emitOutputOnce = true,
            )
        }

        try {
            renderer.setResolution(1280, 720)
            renderer.startSession(sessionId = 4L)
            renderer.feedFrame(h264Idr(), 1_000_000L, isH265 = false)

            assertEquals(1, maxLive.get())
            assertEquals(1, live.get())
            assertTrue(diagnostics.any { it.startsWith("video.codec.error stage=hw-start") && it.contains("hw configure rejected") })
            assertTrue(diagnostics.any { it.startsWith("video.codec.name ") && it.contains("OMX.google.h264.decoder") && it.contains("sw=true") })
            assertTrue(diagnostics.any { it.startsWith("video.first-frame ") })

            renderer.stopSession(sessionId = 4L)
            assertEquals(0, live.get())
        } finally {
            surface.release()
        }
    }

    @Test
    fun concurrentOpenGateFeedAndResolutionChangeStaySerialized() {
        val (renderer, surface) = newRenderer()
        val events = CopyOnWriteArrayList<String>()
        val live = AtomicInteger(0)
        val maxLive = AtomicInteger(0)

        renderer.testCandidateProvider = { _, _, _ ->
            VideoCodecCandidate("OMX.amlogic.avc.decoder.awesome", isSoftware = false)
        }
        renderer.codecFactory = { name -> FakeCodec(name, events, live, maxLive) }

        val pool = Executors.newFixedThreadPool(2)
        try {
            renderer.setResolution(1280, 720)
            renderer.armSessionGate(sessionId = 5L)
            renderer.feedFrame(h264Idr(), 1_000_000L, isH265 = false)

            val ready = CountDownLatch(2)
            val go = CountDownLatch(1)
            val f1 = pool.submit {
                ready.countDown()
                go.await(2, TimeUnit.SECONDS)
                renderer.openGateAndFlush(sessionId = 5L)
            }
            val f2 = pool.submit {
                ready.countDown()
                go.await(2, TimeUnit.SECONDS)
                repeat(20) { i ->
                    if (i % 5 == 0) renderer.setResolution(1280 + i, 720)
                    renderer.feedFrame(h264Idr(), (i + 2) * 1_000_000L, isH265 = false)
                }
            }
            assertTrue(ready.await(2, TimeUnit.SECONDS))
            go.countDown()
            f1.get(5, TimeUnit.SECONDS)
            f2.get(5, TimeUnit.SECONDS)
            renderer.stopSession(sessionId = 5L)

            assertFalse("Must never exceed 1 concurrent MediaCodec instance", maxLive.get() > 1)
            assertEquals(0, live.get())
        } finally {
            pool.shutdownNow()
            surface.release()
        }
    }

    @Test
    fun openGateAndFlushStartsCodecWhileGatedWithoutBlockingConcurrentFeedFrameAndReleasesOnTeardown() {
        val (renderer, surface) = newRenderer()
        val events = CopyOnWriteArrayList<String>()
        val live = AtomicInteger(0)
        val maxLive = AtomicInteger(0)
        val startEntered = CountDownLatch(1)
        val allowStartFinish = CountDownLatch(1)
        val feedFinished = CountDownLatch(1)
        val gateStatesDuringStart = CopyOnWriteArrayList<MirrorFrameGate.State>()
        val gate = ReflectionHelpers.getField<MirrorFrameGate>(renderer, "gate")

        renderer.testCandidateProvider = { _, _, _ -> VideoCodecCandidate("slow-hw", false) }
        renderer.codecFactory = { name ->
            object : VideoCodecHandle {
                override val name = name
                init {
                    live.incrementAndGet()
                    events.add("create:$name")
                }
                override fun configure(format: MediaFormat, surface: Surface) { events.add("configure:$name") }
                override fun start() {
                    gateStatesDuringStart.add(gate.currentState())
                    startEntered.countDown()
                    allowStartFinish.await(5, TimeUnit.SECONDS)
                    events.add("start:$name")
                }
                override fun dequeueInputBuffer(timeoutUs: Long) = 0
                override fun getInputBuffer(index: Int): ByteBuffer = ByteBuffer.allocate(4096)
                override fun queueInputBuffer(index: Int, offset: Int, size: Int, presentationTimeUs: Long, flags: Int) {}
                override fun dequeueOutputBuffer(info: MediaCodec.BufferInfo, timeoutUs: Long) = MediaCodec.INFO_TRY_AGAIN_LATER
                override fun releaseOutputBuffer(index: Int, render: Boolean) {}
                override fun releaseOutputBuffer(index: Int, renderTimestampNs: Long) {}
                override fun stop() { events.add("stop:$name") }
                override fun release() {
                    live.decrementAndGet()
                    events.add("release:$name")
                }
            }
        }

        val pool = Executors.newFixedThreadPool(2)
        try {
            renderer.setResolution(1280, 720)
            renderer.armSessionGate(sessionId = 42L)
            renderer.feedFrame(h264Idr(), 1_000_000L, isH265 = false, sessionId = 42L)

            val opener = pool.submit { renderer.openGateAndFlush(sessionId = 42L) }
            assertTrue(startEntered.await(2, TimeUnit.SECONDS))
            assertEquals(listOf(MirrorFrameGate.State.GATED), gateStatesDuringStart.toList())

            // Concurrent feedFrame must buffer under gateLock and finish without blocking on start().
            val feeder = pool.submit {
                renderer.feedFrame(h264PFrame(), 2_000_000L, isH265 = false, sessionId = 42L)
                feedFinished.countDown()
            }
            assertTrue("feedFrame must not block during codec start", feedFinished.await(1, TimeUnit.SECONDS))
            feeder.get(1, TimeUnit.SECONDS)

            // Disconnect during codec.start(); codec must be released cleanly once start() returns.
            renderer.beginTeardown(sessionId = 42L)
            allowStartFinish.countDown()
            opener.get(2, TimeUnit.SECONDS)
            assertEquals("Codec created before teardown must be released", 0, live.get())
            assertTrue(events.contains("release:slow-hw"))
        } finally {
            allowStartFinish.countDown()
            pool.shutdownNow()
            surface.release()
        }
    }

    @Test
    fun ladderCachesWinningTryAndEmitsStartupPhaseTimings() {
        val (renderer, surface) = newRenderer()
        val diagnostics = CopyOnWriteArrayList<String>()
        val seenLowLatency = AtomicInteger(0)
        val live = AtomicInteger(0)
        val maxLive = AtomicInteger(0)
        val events = CopyOnWriteArrayList<String>()
        val fakeInfo = ReflectionHelpers.callConstructor(
            android.media.MediaCodecInfo::class.java,
            ReflectionHelpers.ClassParameter.from(String::class.java, "OMX.test.avc"),
            ReflectionHelpers.ClassParameter.from(String::class.java, "OMX.test.avc"),
            ReflectionHelpers.ClassParameter.from(Int::class.javaPrimitiveType, 0),
            ReflectionHelpers.ClassParameter.from(Array<android.media.MediaCodecInfo.CodecCapabilities>::class.java, emptyArray()),
        )
        renderer.diagnosticCallback = { diagnostics.add(it) }
        renderer.testCandidateProvider = { _, _, _ ->
            VideoCodecCandidate("OMX.test.avc", isSoftware = false, info = fakeInfo)
        }
        renderer.codecFactory = { name ->
            val attempt = seenLowLatency.getAndIncrement()
            FakeCodec(name, events, live, maxLive, failConfigure = attempt < 2)
        }
        try {
            renderer.setResolution(1280, 720)
            renderer.startSession(sessionId = 50L)
            renderer.feedFrame(h264Idr(), 1_000_000L, isH265 = false, sessionId = 50L)
            val firstDiag = diagnostics.single { it.startsWith("video.codec.name ") }
            assertTrue(firstDiag, firstDiag.contains("try=2"))
            assertTrue(firstDiag, firstDiag.contains("createMs="))
            assertTrue(firstDiag, firstDiag.contains("configMs="))
            assertTrue(firstDiag, firstDiag.contains("startMs="))

            // Second start must jump directly to cached try=2 (1 create instead of 3).
            val createsBefore = events.count { it == "create:OMX.test.avc" }
            renderer.startSession(sessionId = 51L)
            renderer.feedFrame(h264Idr(), 2_000_000L, isH265 = false, sessionId = 51L)
            val createsAfter = events.count { it == "create:OMX.test.avc" }
            assertEquals(1, createsAfter - createsBefore)
            assertEquals(2, DecoderSelector.cachedLadderTry("OMX.test.avc", DecoderSelector.AVC))
        } finally {
            renderer.stopSession(sessionId = 51L)
            surface.release()
        }
    }
}
