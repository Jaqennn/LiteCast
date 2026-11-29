/*
 * Copyright (C) 2026 LiteCast contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */

package io.github.litecast.tv

import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.animateFloatAsState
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
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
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
    onClick: () -> Unit,
) {
    var focused by remember { mutableStateOf(false) }
    val bg by animateColorAsState(
        when {
            !enabled -> Tv.Surface
            focused -> Tv.Accent
            emphasized -> Tv.AccentSoft
            else -> Tv.SurfaceRaised
        }, label = "pillBg"
    )
    val fg = when {
        !enabled -> Tv.TextTertiary
        focused -> Color(0xFF04140E)
        emphasized -> Tv.Accent
        else -> Tv.TextPrimary
    }
    val scale by animateFloatAsState(if (enabled && focused) 1.05f else 1f, label = "pillScale")
    Row(
        modifier = modifier
            .scale(scale)
            .clip(RoundedCornerShape(50))
            .background(bg)
            .tvClickable(onClick = onClick, enabled = enabled) { focused = it }
            .padding(horizontal = 22.dp, vertical = 11.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        if (icon != null) {
            Icon(icon, contentDescription = null, tint = fg, modifier = Modifier.size(20.dp))
            Spacer(Modifier.width(8.dp))
        }
        Text(text, style = Tv.Label.copy(color = fg))
    }
}

@Composable
fun StatusDot(color: Color, modifier: Modifier = Modifier) {
    Box(modifier.size(10.dp).clip(CircleShape).background(color))
}

@Composable
fun StatusChip(label: String, color: Color) {
    Row(verticalAlignment = Alignment.CenterVertically) {
        StatusDot(color)
        Spacer(Modifier.width(8.dp))
        Text(label, style = Tv.Body.copy(color = Tv.TextSecondary))
    }
}

@Composable
fun InfoCard(icon: ImageVector, title: String, body: String, modifier: Modifier = Modifier) {
    Column(
        modifier = modifier
            .clip(RoundedCornerShape(20.dp))
            .background(Tv.Surface)
            .border(1.dp, Tv.Stroke, RoundedCornerShape(20.dp))
            .padding(horizontal = 24.dp, vertical = 20.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Box(
                Modifier.size(36.dp).clip(RoundedCornerShape(11.dp)).background(Tv.AccentSoft),
                contentAlignment = Alignment.Center,
            ) { Icon(icon, contentDescription = null, tint = Tv.Accent, modifier = Modifier.size(20.dp)) }
            Spacer(Modifier.width(14.dp))
            Text(title, style = Tv.Label.copy(fontSize = Tv.Body.fontSize), maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
        Text(body, style = Tv.Body.copy(fontSize = Tv.Body.fontSize * 0.92f, lineHeight = Tv.Body.lineHeight * 0.95f))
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
    var focused by remember { mutableStateOf(false) }
    val bg by animateColorAsState(if (focused) Tv.SurfaceRaised else Color.Transparent, label = "rowBg")
    Row(
        modifier = modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(16.dp))
            .background(bg)
            .border(1.dp, if (focused) Tv.Accent else Color.Transparent, RoundedCornerShape(16.dp))
            .tvClickable(onClick) { focused = it }
            .padding(horizontal = 22.dp, vertical = 16.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(Modifier.weight(1f)) {
            Text(title, style = Tv.Label.copy(fontSize = Tv.Body.fontSize))
            if (!description.isNullOrEmpty()) {
                Spacer(Modifier.height(4.dp))
                Text(description, style = Tv.Caption)
            }
        }
        if (value != null) {
            Spacer(Modifier.width(16.dp))
            Text(value, style = Tv.Label.copy(color = if (valueOn) Tv.Accent else Tv.TextTertiary))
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
