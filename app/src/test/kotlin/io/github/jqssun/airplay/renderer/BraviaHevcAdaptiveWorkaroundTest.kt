/* SPDX-License-Identifier: GPL-3.0-only */

package io.github.jqssun.airplay.renderer

import android.annotation.SuppressLint
import android.app.Application
import android.media.MediaFormat
import androidx.media3.common.C
import androidx.media3.common.Format
import androidx.media3.common.MimeTypes
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.mediacodec.MediaCodecUtil
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], application = Application::class)
class BraviaHevcAdaptiveWorkaroundTest {

    @Test
    fun enablesWorkaroundForHevcOnSonyBraviaMt5891UpToAndroid9() {
        for (device in listOf("BRAVIA_ATV2", "BRAVIA_ATV2_CN", "BRAVIA_ATV3_4K", "BRAVIA_ATV3_4K_CN")) {
            assertTrue(needsBraviaAtvHevcNoAdaptivePlaybackDevice(sdkInt = 28, device = device))
            assertTrue(
                needsBraviaAtvHevcNoAdaptivePlaybackWorkaround(
                    codecMimeType = "video/hevc",
                    sdkInt = 28,
                    device = device,
                )
            )
            assertTrue(
                needsBraviaAtvHevcNoAdaptivePlaybackWorkaround(
                    codecMimeType = "video/hevc",
                    sdkInt = 26,
                    device = device,
                )
            )
        }

        assertFalse(needsBraviaAtvHevcNoAdaptivePlaybackDevice(sdkInt = 29, device = "BRAVIA_ATV2"))
        assertFalse(
            needsBraviaAtvHevcNoAdaptivePlaybackWorkaround(
                codecMimeType = "video/hevc",
                sdkInt = 29,
                device = "BRAVIA_ATV2",
            )
        )
        assertFalse(
            needsBraviaAtvHevcNoAdaptivePlaybackWorkaround(
                codecMimeType = "video/avc",
                sdkInt = 28,
                device = "BRAVIA_ATV2",
            )
        )
        for (otherDevice in listOf("BRAVIA_VH2", "BRAVIA_ATV4")) {
            assertFalse(needsBraviaAtvHevcNoAdaptivePlaybackDevice(sdkInt = 28, device = otherDevice))
            assertFalse(
                needsBraviaAtvHevcNoAdaptivePlaybackWorkaround(
                    codecMimeType = "video/hevc",
                    sdkInt = 28,
                    device = otherDevice,
                )
            )
        }
    }

    @Test
    @SuppressLint("InlinedApi")
    @androidx.annotation.OptIn(UnstableApi::class)
    fun buildsHevcMediaFormatWithoutAdaptiveMaxSizeKeys() {
        val csd0 = byteArrayOf(0, 0, 0, 1, 0x40)
        val format = Format.Builder()
            .setSampleMimeType(MimeTypes.VIDEO_H265)
            .setWidth(1920)
            .setHeight(1080)
            .setFrameRate(60f)
            .setRotationDegrees(90)
            .setInitializationData(listOf(csd0))
            .build()

        val mf = buildHevcMediaFormatWithoutAdaptiveMaxSize(
            format = format,
            codecMimeType = MimeTypes.VIDEO_H265,
            maxInputSize = 2_000_000,
            codecOperatingRate = 60f,
            deviceNeedsNoPostProcessWorkaround = false,
            tunnelingAudioSessionId = C.AUDIO_SESSION_ID_UNSET,
        )

        assertFalse(mf.containsKey(MediaFormat.KEY_MAX_WIDTH))
        assertFalse(mf.containsKey(MediaFormat.KEY_MAX_HEIGHT))
        assertEquals(MimeTypes.VIDEO_H265, mf.getString(MediaFormat.KEY_MIME))
        assertEquals(1920, mf.getInteger(MediaFormat.KEY_WIDTH))
        assertEquals(1080, mf.getInteger(MediaFormat.KEY_HEIGHT))
        assertEquals(2_000_000, mf.getInteger(MediaFormat.KEY_MAX_INPUT_SIZE))
        assertEquals(60f, mf.getFloat(MediaFormat.KEY_FRAME_RATE), 0.001f)
        assertEquals(90, mf.getInteger(MediaFormat.KEY_ROTATION))
        assertTrue(mf.containsKey("csd-0"))
        val csdBuf = mf.getByteBuffer("csd-0")!!.duplicate()
        val actualCsd = ByteArray(csdBuf.remaining())
        csdBuf.get(actualCsd)
        assertArrayEquals(csd0, actualCsd)
        assertEquals(0, mf.getInteger(MediaFormat.KEY_PRIORITY))
        assertEquals(60f, mf.getFloat(MediaFormat.KEY_OPERATING_RATE), 0.001f)
    }

    @Test
    @SuppressLint("InlinedApi")
    @androidx.annotation.OptIn(UnstableApi::class)
    fun setsProfileKeyForDolbyVisionSampleMimeType() {
        val format = Format.Builder()
            .setSampleMimeType(MimeTypes.VIDEO_DOLBY_VISION)
            .setCodecs("dvhe.05.06")
            .setWidth(1920)
            .setHeight(1080)
            .build()
        val expected = MediaCodecUtil.getCodecProfileAndLevel(format)
        assertNotNull(expected)

        val mf = buildHevcMediaFormatWithoutAdaptiveMaxSize(
            format = format,
            codecMimeType = MimeTypes.VIDEO_H265,
            maxInputSize = Format.NO_VALUE,
            codecOperatingRate = -1f,
            deviceNeedsNoPostProcessWorkaround = false,
            tunnelingAudioSessionId = C.AUDIO_SESSION_ID_UNSET,
        )

        assertFalse(mf.containsKey(MediaFormat.KEY_MAX_WIDTH))
        assertFalse(mf.containsKey(MediaFormat.KEY_MAX_HEIGHT))
        assertFalse(mf.containsKey(MediaFormat.KEY_MAX_INPUT_SIZE))
        assertEquals(MimeTypes.VIDEO_H265, mf.getString(MediaFormat.KEY_MIME))
        assertTrue(mf.containsKey(MediaFormat.KEY_PROFILE))
        assertEquals(expected!!.first, mf.getInteger(MediaFormat.KEY_PROFILE))
    }
}
