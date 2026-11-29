/*
 * Copyright (C) 2026 LiteCast contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */

package io.github.litecast.tv

import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import io.github.litecast.DeviceInfo
import io.github.litecast.diagnostics.DiagnosticReport
import org.junit.Assert.assertEquals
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
        var copied: String? = null
        var backed = false
        compose.setContent {
            LiteCastTheme {
                FeedbackContent(
                    info = sampleInfo,
                    report = null,
                    liveTrace = "",
                    onCopy = { copied = it },
                    onBack = { backed = true },
                )
            }
        }

        compose.onNodeWithText("BRAVIA 4K GB ATV3").assertIsDisplayed()
        compose.onNodeWithText("暂无故障记录").assertIsDisplayed()
        compose.onNodeWithText("上一页").assertIsNotEnabled()
        compose.onNodeWithText("下一页").assertIsNotEnabled()

        compose.onNodeWithText("复制完整记录").performClick()
        assertTrue(copied.orEmpty().contains("BRAVIA 4K GB ATV3"))

        compose.onNodeWithText("返回").performClick()
        assertTrue(backed)
    }

    @Test
    fun diagnosticReportPaginatesAndCopiesFullRecord() {
        val longDetail = (1..30).joinToString("\n") { "stage.$it event detail line" }
        val report = DiagnosticReport(
            id = "abcd1234",
            time = 1_700_000_000_000L,
            code = "LC-AIRPLAY-LAST-RUN",
            stage = "AirPlay previous process",
            device = "Sony / BRAVIA 4K GB ATV3",
            detail = longDetail,
        )
        var copied: String? = null
        compose.setContent {
            LiteCastTheme {
                FeedbackContent(
                    info = sampleInfo,
                    report = report,
                    liveTrace = "mirror.gate.open",
                    onCopy = { copied = it },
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

        compose.onNodeWithText("复制完整记录").performClick()
        assertTrue(copied.orEmpty().contains("LC-AIRPLAY-LAST-RUN"))
        assertTrue(copied.orEmpty().contains("stage.30"))
        assertTrue(copied.orEmpty().contains("mirror.gate.open"))
    }

    @Test
    fun liveTraceWithoutCrashStillDisplaysNoRecordsNoticeAndStages() {
        compose.setContent {
            LiteCastTheme {
                FeedbackContent(
                    info = sampleInfo,
                    report = null,
                    liveTrace = "mirror.session.start\nmirror.gate.open",
                    onCopy = {},
                    onBack = {},
                )
            }
        }

        compose.onNodeWithText("暂无故障记录 · 当前 AirPlay 运行阶段").assertIsDisplayed()
        compose.onNodeWithText("mirror.gate.open", substring = true).assertIsDisplayed()
    }
}
