/*
 * Copyright (C) 2026 LiteCast contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */

package io.github.litecast.tv

import android.graphics.LinearGradient
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.RadialGradient
import android.graphics.Shader
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.drawIntoCanvas
import androidx.compose.ui.graphics.nativeCanvas
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.sp

object Tv {
    val Background = Color(0xFF0A0C0F)
    val BackgroundTop = Color(0xFF13161C)
    val Surface = Color(0xFF1A2026)
    val SurfaceRaised = Color(0xFF252D33)
    val Stroke = Color(0xFF313940)
    val TextPrimary = Color(0xFFEDF1F5)
    val TextSecondary = Color(0xFFC5CDD4)
    val TextTertiary = Color(0xFF8E99A4)
    val LabelColor = Color(0xFFB4BFC8)
    val Focus = Color(0xFFC7D2D9)
    val Accent = Color(0xFF67C7A1)
    val AccentSoft = Color(0x1967C7A1)
    val Warning = Color(0xFFF6C35B)
    val WarningSoft = Color(0x1FF6C35B)
    val Error = Color(0xFFFF6B6B)
    val Scrim = Color(0xB3000000)

    val Display = TextStyle(fontSize = 44.sp, fontWeight = FontWeight.SemiBold, color = TextPrimary, letterSpacing = 0.sp)
    val Title = TextStyle(fontSize = 24.sp, fontWeight = FontWeight.Normal, color = TextPrimary)
    val Body = TextStyle(fontSize = 18.sp, color = TextSecondary, lineHeight = 26.sp)
    val Label = TextStyle(fontSize = 16.sp, fontWeight = FontWeight.Medium, color = TextPrimary)
    val Caption = TextStyle(fontSize = 15.sp, color = TextTertiary)
}

/** Cached, dithered native shaders; no screen-sized bitmap, even on a 4K receiver. */
internal fun Modifier.graphite(albumTint: Color = Color.Transparent, standby: Boolean = false): Modifier = drawWithCache {
    val w = size.width.coerceAtLeast(1f)
    val h = size.height.coerceAtLeast(1f)
    val edge = Tv.Background.toArgb()
    val clear = Tv.Background.copy(alpha = 0f).toArgb()
    fun ellipse(x: Float, y: Float, rx: Float, ry: Float, colors: IntArray, stops: FloatArray): Shader =
        RadialGradient(0f, 0f, 1f, colors, stops, Shader.TileMode.CLAMP).apply {
            setLocalMatrix(Matrix().apply { setScale(w * rx, h * ry); postTranslate(w * x, h * y) })
        }
    val shaders = if (standby) mutableListOf(
        ellipse(.16f, .46f, .82f, .98f, intArrayOf(0xFF283C45.toInt(), 0xFF1B282F.toInt(), 0xFF0C1318.toInt()),
            floatArrayOf(0f, .52f, 1f)),
    ) else mutableListOf(
        ellipse(.14f, .40f, .80f, .84f, intArrayOf(Tv.BackgroundTop.toArgb(), edge), floatArrayOf(0f, 1f)),
        LinearGradient(0f, 0f, .14f * w, 0f, edge, clear, Shader.TileMode.CLAMP),
        LinearGradient(0f, 0f, 0f, h, intArrayOf(edge, clear, clear, edge),
            floatArrayOf(0f, .39f, .47f, 1f), Shader.TileMode.CLAMP),
    )
    if (albumTint.alpha > 0f) {
        shaders += ellipse(.23f, .50f, .77f, 1.02f,
            intArrayOf(albumTint.copy(alpha = .34f).toArgb(), albumTint.copy(alpha = .21f).toArgb(),
                albumTint.copy(alpha = 0f).toArgb()), floatArrayOf(0f, .44f, .96f))
    }
    val paint = Paint(Paint.DITHER_FLAG)
    onDrawBehind {
        drawIntoCanvas { canvas ->
            for (shader in shaders) {
                paint.shader = shader
                canvas.nativeCanvas.drawRect(0f, 0f, w, h, paint)
            }
        }
    }
}

@Composable
fun LiteCastTheme(content: @Composable () -> Unit) {
    MaterialTheme(
        colorScheme = darkColorScheme(
            primary = Tv.Focus,
            onPrimary = Tv.Background,
            secondary = Tv.Accent,
            background = Tv.Background,
            onBackground = Tv.TextPrimary,
            surface = Tv.Surface,
            onSurface = Tv.TextPrimary,
            surfaceVariant = Tv.SurfaceRaised,
            onSurfaceVariant = Tv.TextSecondary,
            outline = Tv.Stroke,
            error = Tv.Error,
        ),
        content = content,
    )
}
