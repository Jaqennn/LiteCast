package io.github.litecast.tv

import android.view.KeyEvent
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.focusGroup
import androidx.compose.foundation.focusable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.input.InputMode
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.onKeyEvent
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.platform.LocalInputModeManager
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import io.github.jqssun.airplay.R
import kotlinx.coroutines.delay

private const val HIDE_AFTER_MS = 5_000L
private val openKeys = setOf(KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_ENTER, KeyEvent.KEYCODE_NUMPAD_ENTER,
    KeyEvent.KEYCODE_DPAD_DOWN)

/** The music page: OK or down opens the controls, which [content] draws on top while open. */
@Composable
internal fun MusicKeys(content: @Composable BoxScope.(open: Boolean, close: () -> Unit) -> Unit) {
    val page = remember { FocusRequester() }
    var open by remember { mutableStateOf(false) }
    var pressed by remember { mutableStateOf(false) }
    Box(Modifier.fillMaxSize().focusRequester(page).onKeyEvent { event ->
        if (open || event.nativeKeyEvent.keyCode !in openKeys) return@onKeyEvent false
        // Open on release, so the same press cannot also reach the button that takes the focus.
        if (event.type == KeyEventType.KeyDown) pressed = true
        else if (pressed) { pressed = false; open = true }
        true
    }.focusable()) { content(open) { open = false } }
    LaunchedEffect(open) { if (!open) page.requestFocus() }
}

@Composable
internal fun MusicControls(
    playing: Boolean, onlineLyrics: Boolean, delaySound: Boolean,
    onPrevious: () -> Unit, onPlayPause: () -> Unit, onNext: () -> Unit,
    onToggleLyrics: () -> Unit, onToggleDelay: () -> Unit, onClose: () -> Unit,
) {
    val first = remember { FocusRequester() }
    var keys by remember { mutableIntStateOf(0) }
    val input = LocalInputModeManager.current
    LaunchedEffect(Unit) {
        // Buttons refuse the focus in touch mode, which a cast can start in before any key is pressed.
        input.requestInputMode(InputMode.Keyboard)
        first.requestFocus()
    }
    LaunchedEffect(keys) { delay(HIDE_AFTER_MS); onClose() }
    BackHandler(onBack = onClose)
    BoxWithConstraints(Modifier.fillMaxSize().background(Color(0xB81B2026))
        .onPreviewKeyEvent { if (it.type == KeyEventType.KeyDown) keys++; false }
        .focusProperties { onExit = { cancelFocusChange() } }.focusGroup()) {
        val unit = maxWidth / 960
        Row(Modifier.align(Alignment.Center).offset(y = unit * -18), Arrangement.spacedBy(unit * 56), Alignment.CenterVertically) {
            RoundButton(TvSymbols.Previous, stringResource(R.string.lc_cd_previous), 64, unit, onClick = onPrevious)
            RoundButton(if (playing) TvSymbols.Pause else TvSymbols.Play,
                stringResource(if (playing) R.string.lc_control_pause else R.string.lc_control_play), 80, unit,
                Modifier.focusRequester(first), onPlayPause)
            RoundButton(TvSymbols.Next, stringResource(R.string.lc_cd_next), 64, unit, onClick = onNext)
        }
        Column(Modifier.align(Alignment.BottomCenter).padding(bottom = unit * 72), horizontalAlignment = Alignment.CenterHorizontally) {
            Row(horizontalArrangement = Arrangement.spacedBy(unit * 20)) {
                Switch(stringResource(R.string.lc_setting_online_lyrics), onlineLyrics, unit, onClick = onToggleLyrics)
                Switch(stringResource(R.string.lc_setting_sync_music), delaySound, unit, onClick = onToggleDelay)
            }
            Spacer(Modifier.height(unit * 10))
            Text(stringResource(R.string.lc_control_hint), style = Tv.Caption.copy(color = Tv.TextSecondary, fontSize = (unit.value * 13).sp))
        }
    }
}

@Composable
private fun RoundButton(icon: ImageVector, label: String, size: Int, unit: Dp, modifier: Modifier = Modifier, onClick: () -> Unit) {
    var focused by remember { mutableStateOf(false) }
    Column(horizontalAlignment = Alignment.CenterHorizontally) {
        Box(Modifier.size(unit * 84), Alignment.Center) {
            Box(modifier.size(unit * size).clip(CircleShape).background(if (focused) Tv.TextPrimary else Color(0x33FFFFFF))
                .tvClickable(onClick) { focused = it }, Alignment.Center) {
                Icon(icon, label, Modifier.size(unit * (size * .46f)), tint = if (focused) Tv.BackgroundTop else Tv.TextPrimary)
            }
        }
        Text(label, style = Tv.Caption.copy(color = if (focused) Tv.TextPrimary else Tv.TextSecondary, fontSize = (unit.value * 14).sp))
    }
}

@Composable
private fun Switch(title: String, on: Boolean, unit: Dp, onClick: () -> Unit) {
    var focused by remember { mutableStateOf(false) }
    val shape = RoundedCornerShape(50)
    val text = Tv.Label.copy(fontSize = (unit.value * 15).sp)
    Row(Modifier.clip(shape).background(Color(if (focused) 0x40FFFFFF else 0x26FFFFFF))
        .then(if (focused) Modifier.border(1.5.dp, Tv.Focus, shape) else Modifier)
        .tvClickable(onClick) { focused = it }
        .padding(horizontal = unit * 20, vertical = unit * 11), verticalAlignment = Alignment.CenterVertically) {
        Text(title, style = text)
        Spacer(Modifier.width(unit * 14))
        Box(Modifier.size(unit * 38, unit * 22).clip(CircleShape).background(if (on) Color(0xFF6FB3F2) else Color(0x40FFFFFF))
            .padding(unit * 3), if (on) Alignment.CenterEnd else Alignment.CenterStart) {
            Box(Modifier.size(unit * 16).clip(CircleShape).background(Color.White))
        }
        Spacer(Modifier.width(unit * 10))
        Text(stringResource(if (on) R.string.lc_on else R.string.lc_off),
            style = text.copy(color = if (on) Tv.TextPrimary else Tv.TextTertiary))
    }
}
