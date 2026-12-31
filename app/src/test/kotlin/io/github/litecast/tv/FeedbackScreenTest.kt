/*
 * Copyright (C) 2026 LiteCast contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */

package io.github.litecast.tv

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import io.github.litecast.DeviceInfo
import io.github.litecast.diagnostics.DiagnosticReport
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
class FeedbackScreenTest {

    @get:Rule
    val compose = createComposeRule()

    private val sampleInfo = DeviceInfo.Info(
        brand = "Sony",
        model = "BRAVIA 4K GB ATV3",
        android = "Android 8.0",
        app = "0.2.7",
    )

    @Test
    fun paginateDiagnosticTextSplitsLinesAndWrapsLongEntries() {
        assertTrue(paginateDiagnosticText("", maxLines = 4, maxColumns = 20).isEmpty())

        val pages = paginateDiagnosticText("L1\nL2\nL3\nL4\nL5", maxLines = 2, maxColumns = 20)
        assertEquals(3, pages.size)
        assertEquals("L1\nL2", pages[0])
        assertEquals("L3\nL4", pages[1])
        assertEquals("L5", pages[2])

        val wrapped = paginateDiagnosticText("abcdefghij1234567890", maxLines = 5, maxColumns = 10)
        assertEquals(1, wrapped.size)
        assertEquals("abcdefghij\n1234567890", wrapped[0])
    }

    @Test
    fun emptyRecordsShowPlaceholderAndDeviceDetails() {
        var requested = false
        var backed = false
        compose.setContent {
            LiteCastTheme {
                FeedbackContent(
                    info = sampleInfo,
                    report = null,
                    liveTrace = "",
                    onOpenQr = { requested = true },
                    onBack = { backed = true },
                )
            }
        }

        compose.onNodeWithText("BRAVIA 4K GB ATV3").assertIsDisplayed()
        compose.onNodeWithText("暂无故障记录").assertIsDisplayed()
        compose.onNodeWithText("上一页").assertIsNotEnabled()
        compose.onNodeWithText("下一页").assertIsNotEnabled()

        compose.onNodeWithText("扫码获取日志").performClick()
        assertTrue(requested)

        compose.onNodeWithText("返回").performClick()
        assertTrue(backed)
    }

    @Test
    fun diagnosticReportPaginatesAndRequestsFreshSnapshot() {
        val longDetail = (1..30).joinToString("\n") { "stage.$it event detail line" }
        val report = DiagnosticReport(
            id = "abcd1234",
            time = 1_700_000_000_000L,
            code = "LC-AIRPLAY-LAST-RUN",
            stage = "AirPlay previous process",
            device = "Sony / BRAVIA 4K GB ATV3",
            detail = longDetail,
        )
        var requested = false
        compose.setContent {
            LiteCastTheme {
                FeedbackContent(
                    info = sampleInfo,
                    report = report,
                    liveTrace = "mirror.gate.open",
                    dlnaEvents = listOf("DLNA cover failed HTTP=403 URL=https://music.example/cover.jpg"),
                    onOpenQr = { requested = true },
                    onBack = {},
                )
            }
        }

        compose.onNodeWithText("上一页").assertIsNotEnabled()
        compose.onNodeWithText("下一页").assertIsEnabled()

        compose.onNodeWithText("下一页").performClick()
        compose.onNodeWithText("上一页").assertIsEnabled()

        compose.onNodeWithText("上一页").performClick()
        compose.onNodeWithText("上一页").assertIsNotEnabled()

        compose.onNodeWithText("扫码获取日志").performClick()
        assertTrue(requested)
    }

    @Test
    fun qrDialogShowsUrlAndDismissesOnClose() {
        var qrUrl by mutableStateOf<String?>(null)
        val expectedUrl = "http://192.168.1.25:48123/log/a1b2c3d4"
        compose.setContent {
            LiteCastTheme {
                FeedbackContent(
                    info = sampleInfo,
                    report = null,
                    liveTrace = "mirror.gate.open",
                    qrUrl = qrUrl,
                    onOpenQr = { qrUrl = expectedUrl },
                    onDismissQr = { qrUrl = null },
                    onBack = {},
                )
            }
        }

        compose.onNodeWithText("扫码获取日志").performClick()
        compose.onNodeWithText("手机连接同一局域网，扫码复制精简日志或下载完整日志").assertIsDisplayed()
        compose.onNodeWithText(expectedUrl).assertIsDisplayed()

        compose.onNodeWithText("关闭").performClick()
        assertNull(qrUrl)
    }

    @Test
    fun liveTraceWithoutCrashStillDisplaysNoRecordsNoticeAndStages() {
        compose.setContent {
            LiteCastTheme {
                FeedbackContent(
                    info = sampleInfo,
                    report = null,
                    liveTrace = "mirror.session.start\nmirror.gate.open",
                    onOpenQr = {},
                    onBack = {},
                )
            }
        }

        compose.onNodeWithText("暂无故障记录 · 当前投屏日志").assertIsDisplayed()
        compose.onNodeWithText("mirror.gate.open", substring = true).assertIsDisplayed()
    }

    @Test
    fun dateHotfixVersionAndDeviceFieldsDisplayTogether() {
        val dateVersionInfo = sampleInfo.copy(app = "2026.12.29.2")
        compose.setContent {
            LiteCastTheme {
                FeedbackContent(
                    info = dateVersionInfo,
                    report = null,
                    liveTrace = "",
                    onOpenQr = {},
                    onBack = {},
                )
            }
        }

        compose.onNodeWithText("Sony").assertIsDisplayed()
        compose.onNodeWithText("BRAVIA 4K GB ATV3").assertIsDisplayed()
        compose.onNodeWithText("Android 8.0").assertIsDisplayed()
        compose.onNodeWithText("2026.12.29.2").assertIsDisplayed()
    }
}
