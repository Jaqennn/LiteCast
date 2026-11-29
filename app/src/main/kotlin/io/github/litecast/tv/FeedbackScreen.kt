/*
 * Copyright (C) 2026 LiteCast contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */

package io.github.litecast.tv

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.widget.Toast
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import io.github.jqssun.airplay.R
import io.github.litecast.DeviceInfo
import io.github.litecast.diagnostics.DiagnosticReport
import io.github.litecast.diagnostics.Diagnostics

@Composable
internal fun FeedbackScreen(onBack: () -> Unit) {
    val context = LocalContext.current
    val info = remember { DeviceInfo.current(context) }
    val report by Diagnostics.reports.collectAsState()
    val liveTrace = remember(report) { Diagnostics.nativeTraceText() }
    LaunchedEffect(report?.id) { report?.let(Diagnostics::acknowledge) }
    FeedbackContent(
        info = info,
        report = report,
        liveTrace = liveTrace,
        onCopy = { fullText ->
            (context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager)
                .setPrimaryClip(ClipData.newPlainText("LiteCast diagnostic", fullText))
            Toast.makeText(context, R.string.lc_diag_copied, Toast.LENGTH_SHORT).show()
        },
        onBack = onBack,
    )
}

@Composable
internal fun FeedbackContent(
    info: DeviceInfo.Info,
    report: DiagnosticReport? = null,
    liveTrace: String = "",
    onCopy: ((String) -> Unit)? = null,
    onBack: () -> Unit,
) {
    val nextFocus = remember { FocusRequester() }
    val backFocus = remember { FocusRequester() }
    val trimmedTrace = remember(liveTrace) { liveTrace.trim() }
    val hasReport = report != null
    val hasTrace = trimmedTrace.isNotEmpty()
    val hasContent = hasReport || hasTrace

    val summary = stringResource(
        when (report?.code) {
            "LC-AIRPLAY-LAST-RUN" -> R.string.lc_diag_stages
            "LC-NATIVE-LOAD" -> R.string.lc_diag_native
            "LC-START-INTERRUPTED" -> R.string.lc_diag_interrupted
            "LC-JAVA-CRASH" -> R.string.lc_diag_crash
            null -> R.string.lc_diag_empty
            else -> R.string.lc_diag_start
        }
    )

    val deviceCopyHeader = remember(info) {
        "${info.brand} / ${info.model}\n${info.android}\nLiteCast ${info.app}"
    }
    val liveStagesSection = remember(trimmedTrace) {
        if (trimmedTrace.isEmpty()) "" else "AirPlay 当前运行阶段 / Current process stages\n$trimmedTrace"
    }
    val fullCopyText = remember(report, deviceCopyHeader, liveStagesSection) {
        when {
            report != null && liveStagesSection.isNotEmpty() -> "${report.text()}\n\n$liveStagesSection"
            report != null -> report.text()
            liveStagesSection.isNotEmpty() -> "$deviceCopyHeader\n\n$liveStagesSection"
            else -> deviceCopyHeader
        }
    }

    var page by remember(report?.id, trimmedTrace) { mutableIntStateOf(0) }

    BoxWithConstraints(
        Modifier
            .fillMaxSize()
            .background(Brush.verticalGradient(listOf(Tv.BackgroundTop, Tv.Background)))
    ) {
        val logWidthDp = (maxWidth.value - 136f).coerceAtLeast(320f)
        val bannerReserve = if (!hasReport && hasTrace) 26f else 0f
        val logHeightDp = (maxHeight.value - 316f - bannerReserve).coerceAtLeast(96f)
        val maxColumns = (logWidthDp / 8.6f).toInt().coerceAtLeast(36)
        val maxLines = (logHeightDp / 19f).toInt().coerceAtLeast(5)

        val pages = remember(report, summary, trimmedTrace, liveStagesSection, maxLines, maxColumns) {
            buildDiagnosticPages(
                report = report,
                summary = summary,
                liveStagesSection = liveStagesSection,
                maxLines = maxLines,
                maxColumns = maxColumns,
            )
        }
        val safePage = if (pages.isEmpty()) 0 else page.coerceIn(0, pages.lastIndex)

        Column(Modifier.fillMaxSize().padding(horizontal = 48.dp, vertical = 26.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(stringResource(R.string.lc_feedback_title), style = Tv.Title, modifier = Modifier.weight(1f))
                if (pages.isNotEmpty()) {
                    Box(
                        Modifier
                            .clip(RoundedCornerShape(10.dp))
                            .background(if (hasReport) Tv.AccentSoft else Tv.SurfaceRaised)
                            .padding(horizontal = 14.dp, vertical = 6.dp)
                    ) {
                        Text(
                            stringResource(R.string.lc_diag_page, safePage + 1, pages.size),
                            style = Tv.Caption.copy(color = if (hasReport) Tv.Accent else Tv.TextSecondary),
                        )
                    }
                }
            }

            Spacer(Modifier.height(6.dp))
            Text(
                "${stringResource(R.string.lc_feedback_body)} ${stringResource(R.string.lc_feedback_channels)}",
                style = Tv.Caption.copy(color = Tv.TextSecondary, lineHeight = 19.sp),
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )

            Spacer(Modifier.height(10.dp))
            Row(
                Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(16.dp))
                    .background(Tv.Surface)
                    .border(1.dp, Tv.Stroke, RoundedCornerShape(16.dp))
                    .padding(horizontal = 20.dp, vertical = 12.dp),
                horizontalArrangement = Arrangement.spacedBy(20.dp),
            ) {
                DeviceField(stringResource(R.string.lc_feedback_brand), info.brand, Modifier.weight(1f))
                DeviceField(stringResource(R.string.lc_feedback_model), info.model, Modifier.weight(1.2f))
                DeviceField(stringResource(R.string.lc_feedback_android), info.android, Modifier.weight(0.9f))
                DeviceField(stringResource(R.string.lc_feedback_version), info.app, Modifier.weight(0.7f))
            }

            Spacer(Modifier.height(12.dp))
            Box(
                Modifier
                    .weight(1f)
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(16.dp))
                    .background(Color(0xFF14181F))
                    .border(1.dp, Tv.Stroke, RoundedCornerShape(16.dp))
                    .padding(horizontal = 20.dp, vertical = 14.dp),
            ) {
                if (!hasContent) {
                    Column(
                        Modifier.align(Alignment.Center),
                        horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        Text(stringResource(R.string.lc_diag_no_records), style = Tv.Title.copy(color = Tv.TextSecondary))
                        Text(stringResource(R.string.lc_diag_empty), style = Tv.Caption)
                    }
                } else {
                    Column(Modifier.fillMaxSize()) {
                        if (!hasReport && hasTrace) {
                            Text(
                                stringResource(R.string.lc_diag_no_records_with_stages),
                                style = Tv.Caption.copy(color = Tv.Accent),
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                            Spacer(Modifier.height(6.dp))
                        }
                        Text(
                            pages[safePage],
                            color = Tv.TextPrimary,
                            fontFamily = FontFamily.Monospace,
                            fontSize = 13.5.sp,
                            lineHeight = 19.sp,
                        )
                    }
                }
            }

            Spacer(Modifier.height(14.dp))
            Row(
                Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(12.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                PillButton(
                    text = stringResource(R.string.lc_diag_previous),
                    enabled = pages.isNotEmpty() && safePage > 0,
                    onClick = { page = (safePage - 1).coerceAtLeast(0) },
                )
                PillButton(
                    text = stringResource(R.string.lc_diag_next),
                    modifier = Modifier.focusRequester(nextFocus),
                    emphasized = pages.size > 1 && safePage < pages.lastIndex,
                    enabled = pages.isNotEmpty() && safePage < pages.lastIndex,
                    onClick = { page = (safePage + 1).coerceAtMost(pages.lastIndex) },
                )
                PillButton(
                    text = stringResource(R.string.lc_diag_copy),
                    onClick = { onCopy?.invoke(fullCopyText) },
                )
                Spacer(Modifier.weight(1f))
                PillButton(
                    text = stringResource(R.string.lc_feedback_back),
                    icon = Icons.AutoMirrored.Rounded.ArrowBack,
                    modifier = Modifier.focusRequester(backFocus),
                    emphasized = pages.size <= 1,
                    onClick = onBack,
                )
            }
        }

        LaunchedEffect(pages.size > 1) {
            runCatching {
                if (pages.size > 1) nextFocus.requestFocus() else backFocus.requestFocus()
            }
        }
    }
}

@Composable
private fun DeviceField(label: String, value: String, modifier: Modifier = Modifier) {
    Column(modifier) {
        Text(label, style = Tv.Caption, maxLines = 1, overflow = TextOverflow.Ellipsis)
        Spacer(Modifier.height(2.dp))
        Text(value, style = Tv.Label, maxLines = 1, overflow = TextOverflow.Ellipsis)
    }
}

internal fun buildDiagnosticPages(
    report: DiagnosticReport?,
    summary: String,
    liveStagesSection: String,
    maxLines: Int,
    maxColumns: Int,
): List<String> {
    if (report == null) {
        return if (liveStagesSection.isBlank()) emptyList()
        else paginateDiagnosticText(liveStagesSection, maxLines, maxColumns)
    }
    val detailLines = report.detail.lineSequence().take(3).toList()
    val needsExtraDetailPages = detailLines.size > 2 || report.detail.length > 400 || liveStagesSection.isNotBlank()
    if (!needsExtraDetailPages) {
        return paginateDiagnosticText("$summary\n\n${report.text()}", maxLines, maxColumns)
    }
    val overviewDetail = report.detail.lineSequence().take(2).joinToString("\n").take(400)
    val overview = "$summary\n\n${report.copy(detail = overviewDetail).text()}"
    val tail = buildString {
        append(report.detail)
        if (liveStagesSection.isNotBlank()) {
            if (isNotEmpty()) append("\n\n")
            append(liveStagesSection)
        }
    }
    return paginateDiagnosticText(overview, maxLines, maxColumns) +
        paginateDiagnosticText(tail, maxLines, maxColumns)
}

internal fun paginateDiagnosticText(text: String, maxLines: Int, maxColumns: Int): List<String> {
    if (text.isBlank()) return emptyList()
    val linesCap = maxLines.coerceAtLeast(1)
    val colsCap = maxColumns.coerceAtLeast(8)
    val wrapped = ArrayList<String>()
    for (rawLine in text.split('\n')) {
        if (rawLine.isEmpty()) {
            wrapped.add("")
            continue
        }
        val current = StringBuilder()
        var cols = 0
        for (ch in rawLine) {
            val w = if (ch.code >= 0x1100) 2 else 1
            if (cols > 0 && cols + w > colsCap) {
                wrapped.add(current.toString())
                current.setLength(0)
                cols = 0
            }
            current.append(ch)
            cols += w
        }
        wrapped.add(current.toString())
    }
    val pages = ArrayList<String>()
    var i = 0
    while (i < wrapped.size) {
        val end = minOf(i + linesCap, wrapped.size)
        pages.add(wrapped.subList(i, end).joinToString("\n"))
        i = end
    }
    return pages
}
