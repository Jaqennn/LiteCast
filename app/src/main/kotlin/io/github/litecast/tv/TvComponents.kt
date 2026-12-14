/*
 * Copyright (C) 2026 LiteCast contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */

package io.github.litecast.tv

import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.East
import androidx.compose.material.icons.rounded.West
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.scale
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.unit.TextUnit
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.flow.StateFlow

/**
 * Focusable for both remote and touch. `clickable` already answers OK/Enter on a focused node;
 * the focused state is the only decoration (no ripple on a TV).
 */
@Composable
fun Modifier.tvClickable(onClick: () -> Unit, enabled: Boolean = true, onFocus: (Boolean) -> Unit = {}): Modifier =
    this
        .onFocusChanged { onFocus(enabled && it.isFocused) }
        .clickable(enabled = enabled, interactionSource = remember { MutableInteractionSource() }, indication = null, onClick = onClick)

@Composable
fun PillButton(
    text: String,
    icon: ImageVector? = null,
    modifier: Modifier = Modifier,
    emphasized: Boolean = false,
    enabled: Boolean = true,
    labelSize: TextUnit = Tv.Label.fontSize,
    onClick: () -> Unit,
) {
    var focused by remember { mutableStateOf(false) }
    val bg by animateColorAsState(
        when {
            focused -> Tv.SurfaceRaised
            enabled && emphasized -> Tv.Surface
            else -> Color.Transparent
        }, animationSpec = tween(120), label = "pillBg"
    )
    val fg = when {
        !enabled -> Tv.TextTertiary
        focused || emphasized -> Tv.TextPrimary
        else -> Tv.LabelColor
    }
    val scale by animateFloatAsState(if (enabled && focused) 1.045f else 1f, tween(120), label = "pillScale")
    val unit = with(LocalDensity.current) { labelSize.toDp() }
    val shape = RoundedCornerShape(50)
    Row(
        modifier = modifier
            .scale(scale)
            .clip(shape)
            .background(bg)
            .then(if (focused) Modifier.border(1.5.dp, Tv.Focus, shape) else Modifier)
            .tvClickable(onClick = onClick, enabled = enabled) { focused = it }
            .heightIn(min = maxOf(32.dp, unit * 2.68f))
            .padding(horizontal = unit * .76f, vertical = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        if (icon != null) {
            Icon(icon, contentDescription = null, tint = fg, modifier = Modifier.size(unit))
            Spacer(Modifier.width(unit * .44f))
        }
        Text(text, style = Tv.Label.copy(color = fg, fontSize = labelSize))
    }
}

@Composable
fun StatusDot(color: Color, diameter: Dp = 10.dp) {
    Box(Modifier.size(diameter).clip(CircleShape).background(color))
}

@Composable
fun StatusChip(label: String, color: Color, screenWidth: Dp) {
    Row(verticalAlignment = Alignment.CenterVertically) {
        StatusDot(color, screenWidth * .00498f)
        Spacer(Modifier.width(screenWidth * .0058f))
        Text(label, style = Tv.Body.copy(fontSize = (screenWidth.value * .015f).sp))
    }
}

@Composable
fun ConnectionGuide(icon: ImageVector, title: String, body: String, screenWidth: Dp) {
    val shape = RoundedCornerShape(5.dp)
    Row(Modifier.fillMaxWidth()
        .background(Color.White.copy(alpha = .04f), shape)
        .border(Dp.Hairline, Color.White.copy(alpha = .105f), shape)
        .padding(horizontal = screenWidth * .018f, vertical = screenWidth * .013f)) {
        Icon(icon, null, Modifier.padding(top = screenWidth * .0037f).size(screenWidth * .0165f), tint = Color(0xFF81AA9E))
        Spacer(Modifier.width(screenWidth * .01f))
        Column {
            Text(title, style = Tv.Title.copy(fontSize = (screenWidth.value * .0198f).sp))
            Spacer(Modifier.height(screenWidth * .0082f))
            Text(body, style = Tv.Body.copy(fontSize = (screenWidth.value * .0162f).sp,
                lineHeight = (screenWidth.value * .0256f).sp))
        }
    }
}

/** Key cap drawn as left/right arrows (fonts disagree on where the ←/→ glyphs sit). */
const val KEY_LEFT_RIGHT = "←→"

/** Remote-control hint: key caps followed by what they do. */
@Composable
fun KeyHints(hints: List<Pair<String, String>>, modifier: Modifier = Modifier) {
    Row(modifier, horizontalArrangement = Arrangement.spacedBy(22.dp), verticalAlignment = Alignment.CenterVertically) {
        for ((key, action) in hints) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Box(
                    Modifier
                        .heightIn(min = 22.dp)
                        .clip(RoundedCornerShape(6.dp))
                        .border(1.dp, Color(0x59FFFFFF), RoundedCornerShape(6.dp))
                        .padding(horizontal = 8.dp),
                    contentAlignment = Alignment.Center,
                ) {
                    if (key == KEY_LEFT_RIGHT) {
                        Row(horizontalArrangement = Arrangement.spacedBy(3.dp)) {
                            Icon(Icons.Rounded.West, contentDescription = null, tint = Tv.TextPrimary, modifier = Modifier.size(15.dp))
                            Icon(Icons.Rounded.East, contentDescription = null, tint = Tv.TextPrimary, modifier = Modifier.size(15.dp))
                        }
                    } else {
                        Text(key, style = Tv.Caption.copy(color = Tv.TextPrimary, fontSize = Tv.Caption.fontSize * 0.9f))
                    }
                }
                Spacer(Modifier.width(8.dp))
                Text(action, style = Tv.Caption.copy(color = Tv.TextSecondary))
            }
        }
    }
}

/** Collects a flow from a service that may not be bound yet, with the same call shape either way. */
@Composable
fun <T> StateFlow<T>?.collectOr(default: T): T {
    val source = this ?: return default
    // collectAsState retains its last value until a new producer runs. A different
    // service/flow must start with its own current value in this composition frame.
    return key(source) { source.collectAsState().value }
}

/** A settings row: title + description on the left, value on the right; OK toggles / opens. */
@Composable
fun SettingRow(
    title: String,
    description: String?,
    value: String?,
    valueOn: Boolean = false,
    modifier: Modifier = Modifier,
    onClick: () -> Unit,
) {
    val width = with(LocalDensity.current) { LocalWindowInfo.current.containerSize.width.toDp().value }
    val shape = RoundedCornerShape((width * .0035f).dp)
    var focused by remember { mutableStateOf(false) }
    val bg by animateColorAsState(if (focused) Tv.SurfaceRaised else Color.Transparent, label = "rowBg")
    Row(
        modifier = modifier
            .fillMaxWidth()
            .clip(shape)
            .background(bg)
            .then(if (focused) Modifier.border(1.5.dp, Tv.Focus, shape) else Modifier)
            .tvClickable(onClick) { focused = it }
            .padding(horizontal = (width * .0075f).dp, vertical = (width * .0065f).dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(Modifier.weight(1f)) {
            Text(title, style = Tv.Label.copy(fontSize = (width * .0148f).sp))
            if (!description.isNullOrEmpty()) {
                Spacer(Modifier.height(4.dp))
                Text(description, style = Tv.Caption.copy(fontSize = (width * .0125f).sp, lineHeight = (width * .0181f).sp))
            }
        }
        if (value != null) {
            Spacer(Modifier.width(16.dp))
            Text(value, style = Tv.Label.copy(fontSize = (width * .013f).sp, color = if (valueOn) Tv.LabelColor else Tv.TextTertiary))
        }
    }
}

@Composable
fun ProgressLine(fraction: Float, modifier: Modifier = Modifier, buffered: Float = 0f) {
    Box(modifier.fillMaxWidth().height(6.dp).clip(RoundedCornerShape(3.dp)).background(Color(0x33FFFFFF))) {
        if (buffered > 0f) {
            Box(Modifier.fillMaxWidth(buffered.coerceIn(0f, 1f)).height(6.dp).background(Color(0x40FFFFFF)))
        }
        Box(Modifier.fillMaxWidth(fraction.coerceIn(0f, 1f)).height(6.dp).clip(RoundedCornerShape(3.dp)).background(Tv.Accent))
    }
}

@Composable
fun SectionPadding(content: @Composable () -> Unit) {
    Box(Modifier.padding(horizontal = 56.dp, vertical = 40.dp)) { content() }
}
