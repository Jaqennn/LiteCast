package io.github.jqssun.airplay.renderer

import android.content.Context
import android.graphics.SurfaceTexture
import android.media.MediaCodec
import android.media.MediaFormat
import android.opengl.EGL14
import android.opengl.EGLSurface
import android.view.Surface
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.util.ReflectionHelpers
import java.nio.ByteBuffer
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29])
class VideoRendererLifecycleTest {

    @Before
    fun provideEglSentinel() {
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

    private fun h264PFrame(): ByteArray = byteArrayOf(
        0, 0, 0, 1, 0x41, 0x9A.toByte(), 0x24, 0x6C, 0x01,
    )

    private class FakeCodec(
        override val name: String,
        private val events: MutableList<String>,
        private val liveInstances: AtomicInteger,
        private val maxConcurrentInstances: AtomicInteger,
        private val failConfigure: Boolean = false,
        private val failDequeueInput: Boolean = false,
        private val failRender: Boolean = false,
        private val emitOutputOnce: Boolean = true,
        private var delayedPolls: Int = 0,
    ) : VideoCodecHandle {
        private var released = false
        private var outputRemaining = if (emitOutputOnce) 1 else 0
        private val inputBuf = ByteBuffer.allocate(4096)

        init {
            val now = liveInstances.incrementAndGet()
            maxConcurrentInstances.updateAndGet { maxOf(it, now) }
            events.add("create:$name")
        }

        override fun configure(format: MediaFormat, surface: Surface) {
            events.add("configure:$name")
            if (failConfigure) throw IllegalStateException("hw configure rejected")
        }

        override fun start() {
            events.add("start:$name")
        }

        override fun dequeueInputBuffer(timeoutUs: Long): Int {
            if (failDequeueInput) throw IllegalStateException("amlogic omx runtime fault")
            return 0
        }

        override fun getInputBuffer(index: Int): ByteBuffer = inputBuf

        override fun queueInputBuffer(index: Int, offset: Int, size: Int, presentationTimeUs: Long, flags: Int) {
            events.add("queue:$name")
        }

        override fun dequeueOutputBuffer(info: MediaCodec.BufferInfo, timeoutUs: Long): Int {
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
}
