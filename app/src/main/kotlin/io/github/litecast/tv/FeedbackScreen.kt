/*
 * Copyright (C) 2026 LiteCast contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */

package io.github.litecast.tv

import android.widget.Toast
import androidx.compose.foundation.Canvas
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
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import io.github.jqssun.airplay.R
import io.github.litecast.DeviceInfo
import io.github.litecast.diagnostics.DiagnosticReport
import io.github.litecast.diagnostics.Diagnostics
import io.github.litecast.diagnostics.LanIpSelector
import io.github.litecast.diagnostics.LogShareServer
import io.github.litecast.diagnostics.QrCode
import java.util.concurrent.atomic.AtomicInteger
import kotlin.math.floor
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

@Composable
internal fun FeedbackScreen(onBack: () -> Unit) {
    val context = LocalContext.current
    val lifecycleOwner = LocalLifecycleOwner.current
    val scope = rememberCoroutineScope()
    val info = remember { DeviceInfo.current(context) }
    val report by Diagnostics.reports.collectAsState()
    val liveTrace = remember(report) { Diagnostics.nativeTraceText() }
    LaunchedEffect(report?.id) { report?.let(Diagnostics::acknowledge) }

    var activeServer by remember { mutableStateOf<LogShareServer?>(null) }
    val shareGen = remember { AtomicInteger(0) }

    fun closeQrShare() {
        shareGen.incrementAndGet()
        activeServer?.close()
        activeServer = null
    }

    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_STOP || event == Lifecycle.Event.ON_DESTROY) {
                closeQrShare()
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose {
            lifecycleOwner.lifecycle.removeObserver(observer)
            closeQrShare()
        }
    }

    val deviceSummary = remember(info) {
        "${info.brand} / ${info.model} · ${info.android} · LiteCast ${info.app}"
    }

    FeedbackContent(
        info = info,
        report = report,
        liveTrace = liveTrace,
        qrUrl = activeServer?.url,
        onOpenQr = { fullText ->
            closeQrShare()
            val gen = shareGen.incrementAndGet()
            val appContext = context.applicationContext ?: context
            scope.launch {
                val lanIp = withContext(Dispatchers.IO) { LanIpSelector.findLanIpv4(appContext) }
                if (gen != shareGen.get()) return@launch
                if (lanIp.isNullOrBlank()) {
                    Toast.makeText(context, R.string.lc_diag_qr_no_network, Toast.LENGTH_SHORT).show()
                    return@launch
                }
                val started = withContext(Dispatchers.IO) {
                    runCatching {
                        LogShareServer.start(
                            hostIp = lanIp,
                            deviceSummary = deviceSummary,
                            fullLogText = fullText,
                        )
                    }.getOrNull()
                }
                if (gen != shareGen.get()) {
                    started?.close()
                    return@launch
                }
                if (started != null) {
                    activeServer = started
                } else {
                    Toast.makeText(context, R.string.lc_diag_qr_start_failed, Toast.LENGTH_SHORT).show()
                }
            }
        },
        onDismissQr = ::closeQrShare,
        onBack = {
            closeQrShare()
            onBack()
        },
    )
}

@Composable
internal fun FeedbackContent(
    info: DeviceInfo.Info,
    report: DiagnosticReport? = null,
    liveTrace: String = "",
    qrUrl: String? = null,
    onOpenQr: ((String) -> Unit)? = null,
    onDismissQr: () -> Unit = {},
    onBack: () -> Unit,
) {
    val nextFocus = remember { FocusRequester() }
    val qrButtonFocus = remember { FocusRequester() }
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
    var hadQrDialog by remember { mutableStateOf(false) }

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
                    text = stringResource(R.string.lc_diag_qr),
                    modifier = Modifier.focusRequester(qrButtonFocus),
                    onClick = { onOpenQr?.invoke(fullCopyText) },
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

        if (qrUrl != null) {
            LogQrDialog(url = qrUrl, onDismiss = onDismissQr)
        }

        LaunchedEffect(pages.size > 1) {
            if (qrUrl == null) {
                runCatching {
                    if (pages.size > 1) nextFocus.requestFocus() else backFocus.requestFocus()
                }
            }
        }

        LaunchedEffect(qrUrl) {
            if (qrUrl != null) {
                hadQrDialog = true
            } else if (hadQrDialog) {
                hadQrDialog = false
                runCatching { qrButtonFocus.requestFocus() }
            }
        }
    }
}

@Composable
private fun LogQrDialog(url: String, onDismiss: () -> Unit) {
    val closeFocus = remember { FocusRequester() }
    val matrix = remember(url) { runCatching { QrCode.encode(url) }.getOrNull() }

    Dialog(
        onDismissRequest = onDismiss,
        properties = DialogProperties(
            dismissOnBackPress = true,
            dismissOnClickOutside = true,
            usePlatformDefaultWidth = false,
        ),
    ) {
        Column(
            modifier = Modifier
                .widthIn(min = 340.dp, max = 460.dp)
                .clip(RoundedCornerShape(24.dp))
                .background(Tv.Surface)
                .border(1.dp, Tv.Stroke, RoundedCornerShape(24.dp))
                .onPreviewKeyEvent { ev ->
                    if (ev.type == KeyEventType.KeyDown && (ev.key == Key.Back || ev.key == Key.Escape)) {
                        onDismiss()
                        true
                    } else {
                        false
                    }
                }
                .padding(horizontal = 28.dp, vertical = 22.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            if (matrix != null) {
                Box(
                    modifier = Modifier
                        .size(240.dp)
                        .clip(RoundedCornerShape(16.dp))
                        .background(Color.White),
                    contentAlignment = Alignment.Center,
                ) {
                    QrCodeCanvas(matrix = matrix, modifier = Modifier.fillMaxSize())
                }
                Spacer(Modifier.height(16.dp))
            }

            Text(
                text = stringResource(R.string.lc_diag_qr_hint),
                style = Tv.Body.copy(color = Tv.TextPrimary),
                textAlign = TextAlign.Center,
            )
            Spacer(Modifier.height(8.dp))
            Text(
                text = url,
                color = Tv.TextSecondary,
                fontFamily = FontFamily.Monospace,
                fontSize = 13.sp,
                lineHeight = 18.sp,
                textAlign = TextAlign.Center,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
            Spacer(Modifier.height(18.dp))
            PillButton(
                text = stringResource(R.string.lc_diag_qr_close),
                emphasized = true,
                modifier = Modifier.focusRequester(closeFocus),
                onClick = onDismiss,
            )
        }
    }

    LaunchedEffect(url) {
        runCatching { closeFocus.requestFocus() }
    }
}

@Composable
private fun QrCodeCanvas(matrix: QrCode.Matrix, modifier: Modifier = Modifier) {
    Canvas(modifier) {
        val quietZone = 4
        val totalModules = matrix.size + quietZone * 2
        val sidePx = minOf(size.width, size.height)
        val modulePx = floor(sidePx / totalModules).coerceAtLeast(1f)
        val gridPx = modulePx * totalModules
        val originX = floor((size.width - gridPx) / 2f)
        val originY = floor((size.height - gridPx) / 2f)

        drawRect(color = Color.White, size = size)
        val cell = Size(modulePx, modulePx)
        for (r in 0 until matrix.size) {
            val y = originY + (r + quietZone) * modulePx
            for (c in 0 until matrix.size) {
                if (matrix[r, c]) {
                    val x = originX + (c + quietZone) * modulePx
                    drawRect(color = Color.Black, topLeft = Offset(x, y), size = cell)
                }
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
