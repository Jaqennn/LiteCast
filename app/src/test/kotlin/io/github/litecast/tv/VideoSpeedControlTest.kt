/*
 * Copyright (C) 2026 LiteCast contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */

package io.github.litecast.tv

import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import io.github.jqssun.airplay.service.VideoPlaybackInfo
import kotlinx.coroutines.CoroutineScope
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29], qualifiers = "zh-rCN-w960dp-h540dp-land-television-xhdpi")
class VideoSpeedControlTest {

    @get:Rule
    val compose = createComposeRule()

    private fun withController(
        initialSpeed: Float,
        block: (
            controller: SpeedUpKeyController,
            hudEvents: MutableList<Pair<Float, Long>>,
            commits: MutableList<Float>,
            advance: (Long) -> Unit,
        ) -> Unit,
    ) {
        compose.mainClock.autoAdvance = false
        var scope: CoroutineScope? = null
        compose.setContent { scope = rememberCoroutineScope() }
        compose.mainClock.advanceTimeByFrame()
        var current = initialSpeed
        val hudEvents = mutableListOf<Pair<Float, Long>>()
        val commits = mutableListOf<Float>()
        val controller = SpeedUpKeyController(
            scope = scope!!,
            clock = { compose.mainClock.currentTime },
            currentSpeed = { current },
            onHudShow = { speed, until -> hudEvents += speed to until },
            onCommitSpeed = { speed, _ ->
                current = speed
                commits += speed
            },
        )
        block(controller, hudEvents, commits) { ms ->
            compose.mainClock.advanceTimeBy(ms, ignoreFrameDuration = true)
            compose.waitForIdle()
        }
        controller.reset()
    }

    @Test
    fun longPressResetsDirectlyToOneXWithoutPrematureNextStep() = withController(1.5f) { ctrl, hudEvents, commits, advance ->
        ctrl.onKeyDown(repeatCount = 0)
        // Holding past the 150ms debounce window must NOT advance to 2.0x or call player.
        advance(150L)
        assertTrue(commits.isEmpty())
        assertTrue(hudEvents.isEmpty())

        // Repeat KeyDown events while holding must be ignored and must not reset the 450ms timer.
        ctrl.onKeyDown(repeatCount = 1)
        advance(150L)
        ctrl.onKeyDown(repeatCount = 2)
        advance(149L)
        assertTrue(commits.isEmpty())
        assertTrue(hudEvents.isEmpty())

        // At 450ms total hold, resets immediately to 1.0x and shows HUD for 2000ms.
        advance(1L)
        assertEquals(listOf(1.0f), commits)
        assertEquals(1, hudEvents.size)
        assertEquals(1.0f, hudEvents.single().first)
        assertEquals(compose.mainClock.currentTime + SPEED_HUD_DURATION_MS, hudEvents.single().second)

        // Releasing after long press must NOT trigger an additional short-press step.
        assertTrue(ctrl.onKeyUp())
        advance(300L)
        assertEquals(listOf(1.0f), commits)
        assertEquals(1, hudEvents.size)
    }

    @Test
    fun shortPressSwitchesOnKeyUpAndDebouncesPlayerCommit() = withController(1.0f) { ctrl, hudEvents, commits, advance ->
        ctrl.onKeyDown(repeatCount = 0)
        advance(100L)
        assertTrue(hudEvents.isEmpty())
        assertTrue(commits.isEmpty())

        // KeyUp cancels the 450ms long-press timer, updates HUD immediately, and debounces commit by 150ms.
        assertTrue(ctrl.onKeyUp())
        assertEquals(listOf(1.25f), hudEvents.map { it.first })
        assertTrue(commits.isEmpty())

        advance(149L)
        assertTrue(commits.isEmpty())

        advance(1L)
        assertEquals(listOf(1.25f), commits)

        // Long-press timer was cancelled; staying past 450ms from KeyDown must NOT reset to 1.0x.
        advance(400L)
        assertEquals(listOf(1.25f), commits)
    }

    @Test
    fun rapidShortPressesUpdateHudImmediatelyAndCommitOnlyFinalSpeed() = withController(1.0f) { ctrl, hudEvents, commits, advance ->
        // Tap 1: 1.0x -> 1.25x
        ctrl.onKeyDown(0)
        advance(40L)
        ctrl.onKeyUp()
        advance(50L)

        // Tap 2: 1.25x -> 1.5x (cancels 1.25x debounce)
        ctrl.onKeyDown(0)
        advance(40L)
        ctrl.onKeyUp()
        advance(50L)

        // Tap 3: 1.5x -> 2.0x (cancels 1.5x debounce)
        ctrl.onKeyDown(0)
        advance(40L)
        ctrl.onKeyUp()

        assertEquals(listOf(1.25f, 1.5f, 2.0f), hudEvents.map { it.first })
        assertTrue(commits.isEmpty())

        advance(SPEED_DEBOUNCE_MS)
        assertEquals(listOf(2.0f), commits)
    }

    @Test
    fun speedCycleMatchesSevenStepOrderAndHandlesOffListPhoneSpeeds() {
        assertEquals(listOf(1.0f, 1.25f, 1.5f, 2.0f, 3.0f, 0.25f, 0.5f), VIDEO_SPEED_STEPS)
        assertEquals(1.25f, nextVideoSpeed(1.0f))
        assertEquals(1.5f, nextVideoSpeed(1.25f))
        assertEquals(2.0f, nextVideoSpeed(1.5f))
        assertEquals(3.0f, nextVideoSpeed(2.0f))
        assertEquals(0.25f, nextVideoSpeed(3.0f))
        assertEquals(0.5f, nextVideoSpeed(0.25f))
        assertEquals(1.0f, nextVideoSpeed(0.5f))

        // Off-list speeds set by phones advance cleanly to the next step in ascending order.
        assertEquals(1.0f, nextVideoSpeed(0.75f))
        assertEquals(0.25f, nextVideoSpeed(0.2f))
        assertEquals(0.5f, nextVideoSpeed(0.35f))
        assertEquals(2.0f, nextVideoSpeed(1.75f))
        assertEquals(0.25f, nextVideoSpeed(4.0f))
    }

    @Test
    fun speedFormattingAndNormalSpeedCheckAreConsistent() {
        assertEquals("0.25x", formatSpeed(0.25f))
        assertEquals("0.5x", formatSpeed(0.5f))
        assertEquals("0.75x", formatSpeed(0.75f))
        assertEquals("1.0x", formatSpeed(1.0f))
        assertEquals("1.25x", formatSpeed(1.25f))
        assertEquals("1.5x", formatSpeed(1.5f))
        assertEquals("2.0x", formatSpeed(2.0f))
        assertEquals("3.0x", formatSpeed(3.0f))
        assertTrue(isNormalSpeed(1.0f))
        assertFalse(isNormalSpeed(1.5f))
    }

    @Test
    fun speedHudOverlayDisplaysAllSevenStepsAndHint() {
        compose.setContent {
            LiteCastTheme {
                SpeedHudOverlay(currentSpeed = 1.5f)
            }
        }
        compose.onNodeWithTag("speed-hud").assertIsDisplayed()
        for (label in listOf("1.0x", "1.25x", "1.5x", "2.0x", "3.0x", "0.25x", "0.5x")) {
            compose.onNodeWithText(label).assertIsDisplayed()
        }
        compose.onNodeWithText("↑ 切换 · 长按 1.0x").assertIsDisplayed()
    }

    @Test
    fun videoOverlayShowsSpeedChipAndUpKeyHintForVodNonNormalSpeed() {
        compose.setContent {
            LiteCastTheme {
                VideoOverlay(
                    title = "测试影片",
                    source = "DLNA",
                    info = VideoPlaybackInfo(positionMs = 60_000, durationMs = 600_000, playing = true, speed = 1.5f, live = false, seekable = true),
                    seekTarget = null,
                    quality = "4K",
                    hasTrackMenu = true,
                )
            }
        }
        compose.onNodeWithText("1.5x").assertIsDisplayed()
        compose.onNodeWithText("↑").assertIsDisplayed()
        compose.onNodeWithText("倍速").assertIsDisplayed()
    }

    @Test
    fun videoOverlayHidesSpeedChipAtNormalSpeedOnVod() {
        compose.setContent {
            LiteCastTheme {
                VideoOverlay(
                    title = "测试影片",
                    source = "AirPlay",
                    info = VideoPlaybackInfo(positionMs = 60_000, durationMs = 600_000, playing = true, speed = 1.0f, live = false, seekable = true),
                    seekTarget = null,
                    quality = "1080P",
                    hasTrackMenu = false,
                )
            }
        }
        compose.onNodeWithText("1.0x").assertDoesNotExist()
        compose.onNodeWithText("↑").assertIsDisplayed()
        compose.onNodeWithText("倍速").assertIsDisplayed()
    }

    @Test
    fun videoOverlayHidesSpeedChipAtNormalSpeedAndHidesSpeedControlsOnLive() {
        compose.setContent {
            LiteCastTheme {
                VideoOverlay(
                    title = "新闻直播",
                    source = "DLNA",
                    info = VideoPlaybackInfo(playing = true, speed = 1.5f, live = true, seekable = false),
                    seekTarget = null,
                    quality = "1080P",
                    hasTrackMenu = false,
                )
            }
        }
        compose.onNodeWithText("1.5x").assertDoesNotExist()
        compose.onNodeWithText("倍速").assertDoesNotExist()
    }
}
