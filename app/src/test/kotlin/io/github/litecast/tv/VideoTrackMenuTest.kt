/*
 * Copyright (C) 2026 LiteCast contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */

package io.github.litecast.tv

import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import io.github.jqssun.airplay.renderer.MediaTrackItem
import io.github.jqssun.airplay.renderer.SubtitleCue
import io.github.jqssun.airplay.renderer.VideoTracksState
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29], qualifiers = "zh-rCN-w960dp-h540dp-land-television-xhdpi")
class VideoTrackMenuTest {

    @get:Rule
    val compose = createComposeRule()

    @Test
    fun unsupportedAudioTrackIsShownDisabledAndSupportedTracksSelectCleanly() {
        val state = VideoTracksState(
            audioTracks = listOf(
                MediaTrackItem(0, 0, "英语", "AAC 5.1", selected = true, supported = true),
                MediaTrackItem(1, 0, "日语", "DTS-HD 7.1", selected = false, supported = false),
                MediaTrackItem(2, 0, "中文", "E-AC-3 5.1", selected = false, supported = true),
            ),
            subtitleTracks = listOf(
                MediaTrackItem(3, 0, "简体中文", "SRT", selected = true, supported = true),
                MediaTrackItem(4, 0, "法语", "ASS", selected = false, supported = true),
            ),
            subtitlesDisabled = false,
        )
        var pickedAudio: MediaTrackItem? = null
        var pickedSub: MediaTrackItem? = null
        var disabledSubs = false

        compose.setContent {
            LiteCastTheme {
                TrackSelectionOverlay(
                    tracks = state,
                    onSelectAudio = { pickedAudio = it },
                    onSelectSubtitle = { pickedSub = it },
                    onDisableSubtitles = { disabledSubs = true },
                )
            }
        }

        // Initial TV remote focus lands on the currently selected supported audio track.
        compose.onNodeWithText("英语").assertIsFocused()

        // Unsupported DTS-HD track must remain visible with "设备不支持" suffix and be disabled.
        compose.onNodeWithText("DTS-HD 7.1 · 设备不支持").assertIsDisplayed()
        compose.onNodeWithText("日语").assertIsNotEnabled()
        compose.onNodeWithText("日语").performClick()
        assertNull(pickedAudio)

        // Supported audio track can be selected cleanly.
        compose.onNodeWithText("中文").assertIsEnabled()
        compose.onNodeWithText("中文").performClick()
        assertEquals(2, pickedAudio?.groupIndex)

        // Subtitle track and "关闭字幕" work cleanly.
        compose.onNodeWithText("关闭字幕").assertIsEnabled()
        compose.onNodeWithText("关闭字幕").performClick()
        assertTrue(disabledSubs)

        compose.onNodeWithText("简体中文").performClick()
        assertEquals(3, pickedSub?.groupIndex)
    }

    @Test
    fun subtitleOverlayRendersTextCue() {
        compose.setContent {
            LiteCastTheme {
                SubtitleOverlay(cues = listOf(SubtitleCue(text = "测试中文字幕")))
            }
        }
        compose.onNodeWithText("测试中文字幕").assertIsDisplayed()
    }
}
