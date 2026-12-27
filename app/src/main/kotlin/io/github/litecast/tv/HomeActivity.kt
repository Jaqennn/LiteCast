/*
 * Copyright (C) 2026 LiteCast contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */

package io.github.litecast.tv

import android.annotation.SuppressLint
import android.os.Build
import android.Manifest
import android.content.Context
import android.content.Intent
import android.net.ConnectivityManager
import android.net.Uri
import android.os.Bundle
import android.provider.Settings
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.WarningAmber
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Icon
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.withFrameNanos
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.sp
import androidx.compose.material.icons.rounded.Lan
import androidx.compose.material.icons.rounded.Wifi
import io.github.litecast.lyrics.ONLINE_LYRICS_PREF
import androidx.compose.ui.input.InputMode
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalInputModeManager
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.toggleableState
import androidx.compose.ui.state.ToggleableState
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.core.content.edit
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import io.github.jqssun.airplay.MainActivity
import io.github.jqssun.airplay.Prefs
import io.github.jqssun.airplay.R
import io.github.jqssun.airplay.get
import io.github.jqssun.airplay.hasLocalNetwork
import io.github.jqssun.airplay.discovery.AirPlayDiscoveryState
import io.github.jqssun.airplay.observe
import io.github.jqssun.airplay.ui.dpadFocus
import io.github.jqssun.airplay.service.AirPlayService
import io.github.litecast.KeepAliveJobService
import io.github.litecast.LiteCast
import io.github.litecast.dlna.DlnaRenderer
import io.github.litecast.diagnostics.Diagnostics
import java.net.Inet4Address
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/** Launcher entry: one calm screen that says what to do on the phone, plus a short settings list. */
class HomeActivity : ComponentActivity() {
    private val binding = ServiceBinding(this)
    private val homeOwner = Any()
    private val screen = mutableStateOf(Screen.HOME)
    private var feedbackFrom = Screen.HOME
    private var pendingPermissionRetry = false
    private val permissions = registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) {
        if (hasLocalNetwork()) {
            val svc = binding.service.value
            if (svc != null) ensureRunning(svc, retryAfterPermission = true)
            else pendingPermissionRetry = true
        }
    }

    private enum class Screen { HOME, SETTINGS, FEEDBACK }

    private fun openFeedback(from: Screen) {
        feedbackFrom = from
        screen.value = Screen.FEEDBACK
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (Diagnostics.needsRecovery()) {
            startActivity(Intent(this, DiagnosticActivity::class.java))
            finish()
            return
        }
        binding.onConnected = { svc ->
            if (lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)) {
                svc.onHomeResumed(homeOwner)
            }
            val retry = pendingPermissionRetry
            pendingPermissionRetry = false
            ensureRunning(svc, retryAfterPermission = retry)
        }
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.RESUMED) {
                Diagnostics.reports.collect { report ->
                    if (report != null && Diagnostics.needsAttention(report)) {
                        Diagnostics.acknowledge(report)
                        startActivity(Intent(this@HomeActivity, DiagnosticActivity::class.java))
                    }
                }
            }
        }
        // Android 17+ gates LAN access behind a runtime permission
        if (!hasLocalNetwork()) permissions.launch(arrayOf(Manifest.permission.ACCESS_LOCAL_NETWORK))
        setContent {
            LiteCastTheme {
                val svc = binding.service.value
                when (screen.value) {
                    Screen.HOME -> HomeScreen(svc, onSettings = { screen.value = Screen.SETTINGS }, onFeedback = { openFeedback(Screen.HOME) })
                    Screen.SETTINGS -> {
                        BackHandler { screen.value = Screen.HOME }
                        SettingsScreen(svc, onFeedback = { openFeedback(Screen.SETTINGS) }, onBack = { screen.value = Screen.HOME })
                    }
                    Screen.FEEDBACK -> {
                        BackHandler { screen.value = feedbackFrom }
                        FeedbackScreen(onBack = { screen.value = feedbackFrom })
                    }
                }
            }
        }
    }

    override fun onStart() {
        super.onStart()
        if (isFinishing || Diagnostics.needsRecovery()) return
        binding.bind()
        binding.service.value?.let { ensureRunning(it) }
    }

    override fun onResume() {
        super.onResume()
        binding.service.value?.onHomeResumed(homeOwner)
    }

    override fun onPause() {
        binding.service.value?.onHomePaused(homeOwner)
        super.onPause()
    }

    override fun onStop() {
        binding.service.value?.onHomePaused(homeOwner)
        binding.unbind()
        super.onStop()
    }

    private fun ensureRunning(svc: AirPlayService, retryAfterPermission: Boolean = false) {
        if (!hasLocalNetwork()) return
        val prefs = getSharedPreferences(Prefs.NAME, MODE_PRIVATE)
        if (!prefs.getBoolean(LiteCast.PREF_RECEIVER_ENABLED, true)) return
        if (!svc.isReceiverActive && (svc.serverState.value == AirPlayService.ServerState.STOPPED || retryAfterPermission)) {
            ServiceBinding.startReceiver(this)
        } else if (svc.serverState.value == AirPlayService.ServerState.RUNNING) {
            svc.retryDiscoveryIfNeeded()
        }
    }
}

// ---------------------------------------------------------------------------------------- home

internal data class HomeUi(
    val name: String,
    val airplay: AirPlayService.ServerState,
    val dlna: DlnaRenderer.Status,
    val dlnaEnabled: Boolean,
    val ip: String,
    val canPopUp: Boolean,
    val sessionActive: Boolean,
    val receiverPaused: Boolean,
    val packageName: String,
    val networkType: Int? = null,
    val airplayDiscovery: AirPlayDiscoveryState = when (airplay) {
        AirPlayService.ServerState.RUNNING -> AirPlayDiscoveryState.READY
        AirPlayService.ServerState.ERROR -> AirPlayDiscoveryState.FAILED
        AirPlayService.ServerState.STOPPED -> AirPlayDiscoveryState.STOPPED
    },
)

@Composable
private fun HomeScreen(svc: AirPlayService?, onSettings: () -> Unit, onFeedback: () -> Unit) {
    val context = LocalContext.current
    val prefs = remember { context.getSharedPreferences(Prefs.NAME, Context.MODE_PRIVATE) }
    val name by remember { prefs.observe { this[Prefs.SERVER_NAME] } }.collectAsState(prefs[Prefs.SERVER_NAME])
    val serverState = svc?.serverState.collectOr(AirPlayService.ServerState.STOPPED)
    val airplayDiscovery = svc?.discoveryState.collectOr(AirPlayDiscoveryState.STOPPED)
    val dlnaStatus = svc?.dlnaStatus.collectOr(DlnaRenderer.Status.STOPPED)
    val dlnaEnabled by remember { prefs.observe { getBoolean(LiteCast.PREF_DLNA_ENABLED, true) } }.collectAsState(true)
    val castMode = svc.collectCastMode()
    val network = receiverNetwork(svc)
    val canPopUp by produceState(canDrawOverlays(context)) {
        while (true) { value = canDrawOverlays(context); delay(1000) }
    }
    var renaming by remember { mutableStateOf(false) }

    HomeContent(
        ui = HomeUi(
            name = name,
            airplay = serverState,
            airplayDiscovery = airplayDiscovery,
            dlna = dlnaStatus,
            dlnaEnabled = dlnaEnabled,
            ip = network.ip,
            networkType = network.type,
            canPopUp = canPopUp,
            sessionActive = castMode.canReturn,
            receiverPaused = svc != null && serverState == AirPlayService.ServerState.STOPPED,
            packageName = context.packageName,
        ),
        onRename = { renaming = true },
        onSettings = onSettings,
        onBackToCast = {
            if (svc?.currentCastMode()?.canReturn == true) context.startActivity(LiteCast.playerIntent(context))
        },
        onStartReceiver = { svc?.startServer() },
        onAllowPopUp = { openOverlaySettings(context) },
        onFeedback = onFeedback,
    )

    if (renaming) {
        RenameDialog(
            initial = name,
            onDismiss = { renaming = false },
            onSave = { value ->
                prefs.edit { putString(Prefs.SERVER_NAME.key, value) }
                renaming = false
            },
        )
    }
}

@OptIn(androidx.compose.foundation.layout.ExperimentalLayoutApi::class)
@Composable
internal fun HomeContent(
    ui: HomeUi,
    onRename: () -> Unit,
    onSettings: () -> Unit,
    onBackToCast: () -> Unit,
    onStartReceiver: () -> Unit,
    onAllowPopUp: () -> Unit,
    onFeedback: () -> Unit = {},
) {
    val noticeFocus = remember { FocusRequester() }
    val castFocus = remember { FocusRequester() }
    val settingsFocus = remember { FocusRequester() }
    val notice = when {
        ui.receiverPaused -> Notice.PAUSED
        !ui.canPopUp -> Notice.POPUP
        else -> null
    }

    BoxWithConstraints(Modifier.fillMaxSize().graphite(standby = true)) {
        val width = maxWidth
        val height = maxHeight
        val safeX = width * .06f
        val guideName = if (ui.name.codePointCount(0, ui.name.length) <= 18) ui.name
            else ui.name.substring(0, ui.name.offsetByCodePoints(0, 17)) + "…"
        val toolSize = (width.value * .0125f).sp
        Row(
            Modifier.fillMaxWidth().padding(start = safeX, end = safeX, top = height * .0595f),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Icon(TvSymbols.Cast, null, Modifier.size(width * .0145f), tint = Tv.TextTertiary)
            Spacer(Modifier.width(width * .0055f))
            Text(stringResource(R.string.lc_app_name), style = Tv.Caption.copy(fontSize = toolSize))
            Spacer(Modifier.weight(1f))
            if (ui.sessionActive) {
                PillButton(stringResource(R.string.lc_back_to_cast), TvSymbols.Play,
                    Modifier.focusRequester(castFocus), labelSize = toolSize, onClick = onBackToCast)
            }
            PillButton(stringResource(R.string.lc_action_rename), TvSymbols.Edit, labelSize = toolSize, onClick = onRename)
            PillButton(stringResource(R.string.lc_action_feedback), TvSymbols.Feedback, labelSize = toolSize, onClick = onFeedback)
            PillButton(stringResource(R.string.lc_action_settings), TvSymbols.Settings,
                Modifier.focusRequester(settingsFocus), labelSize = toolSize, onClick = onSettings)
        }

        Row(
            Modifier.fillMaxSize().padding(start = safeX, end = safeX,
                top = maxOf(height * .14f, height * .0595f + 48.dp), bottom = height * .12f),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(width * .045f),
        ) {
            Column(Modifier.weight(.45f).verticalScroll(rememberScrollState())) {
                Text(stringResource(R.string.lc_device_label),
                    style = Tv.Caption.copy(fontSize = (width.value * .015f).sp, color = Tv.LabelColor))
                val em = ui.name.sumOf { if (it.code < 128) 0.55 else 1.0 }
                val scale = when { em > 9 -> .0316f; em > 5.5 -> .0435f; else -> .0662f }
                val titleSize = (width.value * scale).sp
                Spacer(Modifier.height(width * .0065f))
                Text(ui.name, style = Tv.Display.copy(fontSize = titleSize, lineHeight = titleSize * 1.21f),
                    maxLines = 2, overflow = TextOverflow.Ellipsis)
                Spacer(Modifier.height(width * .017f))
                FlowRow(horizontalArrangement = Arrangement.spacedBy(width * .0178f)) {
                    when (ui.airplay) {
                        AirPlayService.ServerState.RUNNING -> when (ui.airplayDiscovery) {
                            AirPlayDiscoveryState.READY ->
                                StatusChip(stringResource(R.string.lc_status_airplay_ready), Tv.Accent, width)
                            AirPlayDiscoveryState.REGISTERING ->
                                StatusChip(stringResource(R.string.lc_status_airplay_starting), Tv.TextTertiary, width)
                            AirPlayDiscoveryState.NO_NETWORK ->
                                StatusChip(stringResource(R.string.lc_status_airplay_no_network), Tv.Error, width)
                            AirPlayDiscoveryState.FAILED,
                            AirPlayDiscoveryState.STOPPED ->
                                StatusChip(stringResource(R.string.lc_status_airplay_mdns_failed), Tv.Error, width)
                        }
                        AirPlayService.ServerState.ERROR -> StatusChip(stringResource(R.string.lc_status_airplay_error), Tv.Error, width)
                        AirPlayService.ServerState.STOPPED -> StatusChip(stringResource(R.string.lc_status_airplay_off), Tv.TextTertiary, width)
                    }
                    when {
                        !ui.dlnaEnabled || ui.dlna == DlnaRenderer.Status.STOPPED ->
                            StatusChip(stringResource(R.string.lc_status_dlna_off), Tv.TextTertiary, width)
                        ui.dlna == DlnaRenderer.Status.READY -> StatusChip(stringResource(R.string.lc_status_dlna_ready), Tv.Accent, width)
                        ui.dlna == DlnaRenderer.Status.ERROR -> StatusChip(stringResource(R.string.lc_status_dlna_error), Tv.Error, width)
                        else -> StatusChip(stringResource(R.string.lc_status_dlna_starting), Tv.TextTertiary, width)
                    }
                }
                Spacer(Modifier.height(width * .01f))
                Row(verticalAlignment = Alignment.CenterVertically) {
                    val icon = when (ui.networkType) {
                        ConnectivityManager.TYPE_WIFI -> Icons.Rounded.Wifi
                        ConnectivityManager.TYPE_ETHERNET -> TvSymbols.Ethernet
                        else -> Icons.Rounded.Lan
                    }
                    Icon(icon, null, Modifier.size(width * .0125f), tint = Tv.TextTertiary)
                    Spacer(Modifier.width(width * .0052f))
                    Text(networkLabel(ui.networkType, ui.ip), style = Tv.Caption.copy(fontSize = toolSize))
                }
                if (notice != null) Spacer(Modifier.height(12.dp))
                when (notice) {
                    Notice.PAUSED -> NoticeBar(
                        stringResource(R.string.lc_receiver_paused), stringResource(R.string.lc_receiver_paused_body),
                        stringResource(R.string.lc_receiver_start), actionModifier = Modifier.focusRequester(noticeFocus), onAction = onStartReceiver,
                    )
                    Notice.POPUP -> NoticeBar(
                        stringResource(R.string.lc_overlay_title), stringResource(R.string.lc_overlay_body),
                        stringResource(R.string.lc_overlay_button), stringResource(R.string.lc_overlay_adb, ui.packageName),
                        Modifier.focusRequester(noticeFocus), onAllowPopUp,
                    )
                    null -> Unit
                }
            }
            Column(Modifier.weight(.55f).verticalScroll(rememberScrollState())) {
                ConnectionGuide(TvSymbols.Phone, stringResource(R.string.lc_card_apple_title),
                    stringResource(R.string.lc_card_apple_body, guideName), width)
                Spacer(Modifier.height(width * .0135f))
                ConnectionGuide(TvSymbols.Video, stringResource(R.string.lc_card_apps_title),
                    stringResource(R.string.lc_card_apps_body, guideName), width)
            }
        }
    }

    // Focus the one thing worth doing: fix a problem, return to a cast, or settings.
    LaunchedEffect(notice, ui.sessionActive) {
        runCatching {
            when {
                notice != null -> noticeFocus.requestFocus()
                ui.sessionActive -> castFocus.requestFocus()
                else -> settingsFocus.requestFocus()
            }
        }
    }
}

private enum class Notice { PAUSED, POPUP }

@Composable
private fun NoticeBar(
    title: String,
    body: String,
    action: String,
    footnote: String? = null,
    actionModifier: Modifier = Modifier,
    onAction: () -> Unit,
) {
    Column(Modifier.fillMaxWidth()) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Icon(Icons.Rounded.WarningAmber, contentDescription = null, tint = Tv.Warning, modifier = Modifier.size(22.dp))
            Spacer(Modifier.width(10.dp))
            Text(title, style = Tv.Label.copy(fontSize = Tv.Body.fontSize))
        }
        Spacer(Modifier.height(6.dp))
        Text(body, style = Tv.Caption.copy(color = Tv.TextSecondary, lineHeight = Tv.Caption.fontSize * 1.45f))
        if (footnote != null) {
            Spacer(Modifier.height(6.dp))
            Text(footnote, style = Tv.Caption.copy(fontSize = Tv.Caption.fontSize * 0.8f))
        }
        Spacer(Modifier.height(12.dp))
        PillButton(action, modifier = actionModifier, emphasized = true, onClick = onAction)
    }
}

@Composable
internal fun RenameDialog(initial: String, onDismiss: () -> Unit, onSave: (String) -> Unit) {
    var text by remember(initial) { mutableStateOf(initial) }
    var submitted by remember { mutableStateOf(false) }
    val fieldFocus = remember { FocusRequester() }
    val saveFocus = remember { FocusRequester() }
    val resetFocus = remember { FocusRequester() }
    val cancelFocus = remember { FocusRequester() }
    val keyboard = LocalSoftwareKeyboardController.current
    val valid = text.isNotBlank()
    val scope = rememberCoroutineScope()
    fun save(value: String = text) {
        val name = value.trim()
        if (name.isNotEmpty() && !submitted) {
            submitted = true
            keyboard?.hide()
            onSave(name)
        }
    }
    AlertDialog(
        onDismissRequest = onDismiss,
        containerColor = Tv.Surface,
        shape = RoundedCornerShape(12.dp),
        title = { Text(stringResource(R.string.lc_rename_title), style = Tv.Title) },
        text = {
            // Dialogs have their own window and input-mode/keyboard controllers.
            val dialogInputMode = LocalInputModeManager.current
            val dialogKeyboard = LocalSoftwareKeyboardController.current
            fun focusButton(target: FocusRequester) {
                dialogKeyboard?.hide()
                scope.launch {
                    var stableFrames = 0
                    repeat(10) {
                        dialogInputMode.requestInputMode(InputMode.Keyboard)
                        withFrameNanos { }
                        if (target.requestFocus()) stableFrames++ else stableFrames = 0
                        if (stableFrames >= 3) return@launch
                    }
                }
            }
            Column {
                Text(stringResource(R.string.lc_rename_body), style = Tv.Caption)
                Spacer(Modifier.height(12.dp))
                OutlinedTextField(
                    value = text,
                    onValueChange = { text = it.take(48) },
                    label = { Text(stringResource(R.string.setting_server_name)) },
                    singleLine = true,
                    isError = !valid,
                    keyboardOptions = KeyboardOptions(imeAction = ImeAction.Done),
                    keyboardActions = KeyboardActions(onDone = { save() }),
                    modifier = Modifier.fillMaxWidth()
                        .focusRequester(fieldFocus)
                        .focusProperties { down = if (valid) saveFocus else cancelFocus }
                        .onPreviewKeyEvent { event ->
                            if (event.key == Key.DirectionDown) {
                                if (event.type == KeyEventType.KeyDown) {
                                    focusButton(if (valid) saveFocus else cancelFocus)
                                }
                                true
                            } else false
                        },
                )
                Spacer(Modifier.height(12.dp))
                PillButton(
                    stringResource(R.string.lc_rename_reset),
                    modifier = Modifier.focusRequester(resetFocus)
                        .focusProperties { canFocus = true; up = fieldFocus; down = if (valid) saveFocus else cancelFocus },
                    onClick = { save(LiteCast.DEFAULT_NAME) },
                )
            }
        },
        confirmButton = {
            TextButton(
                onClick = { save() },
                enabled = valid && !submitted,
                modifier = Modifier.focusRequester(saveFocus)
                    .focusProperties { canFocus = valid && !submitted; up = resetFocus; left = cancelFocus }
                    .dpadFocus(),
            ) { Text(stringResource(R.string.lc_save)) }
        },
        dismissButton = {
            TextButton(
                onClick = onDismiss,
                modifier = Modifier.focusRequester(cancelFocus)
                    .focusProperties { canFocus = true; up = resetFocus; right = if (valid) saveFocus else resetFocus }
                    .dpadFocus(),
            ) { Text(stringResource(R.string.lc_cancel)) }
        },
    )
    LaunchedEffect(Unit) {
        repeat(10) {
            withFrameNanos { }
            if (fieldFocus.requestFocus()) return@LaunchedEffect
        }
    }
}

// ---------------------------------------------------------------------------------------- settings

internal data class SettingsUi(
    val receiverOn: Boolean,
    val dlna: Boolean,
    val boot: Boolean,
    val canPopUp: Boolean,
    val pin: Boolean,
    val version: String,
    val popupPermissionRequired: Boolean = true,
    val onlineLyrics: Boolean = true,
    val syncMusic: Boolean = false,
    val name: String = LiteCast.DEFAULT_NAME,
    val ip: String = "",
    val networkType: Int? = null,
    val keepAliveMinutes: Int = 0,
    val needsBatteryExemption: Boolean = false,
)

@Composable
internal fun SettingsScreen(svc: AirPlayService?, onFeedback: () -> Unit, onBack: () -> Unit) {
    val context = LocalContext.current
    val prefs = remember { context.getSharedPreferences(Prefs.NAME, Context.MODE_PRIVATE) }
    val network = receiverNetwork(svc)
    val name by remember { prefs.observe { this[Prefs.SERVER_NAME] } }.collectAsState(prefs[Prefs.SERVER_NAME])
    val lyrics by remember { prefs.observe { getBoolean(ONLINE_LYRICS_PREF, true) } }
        .collectAsState(prefs.getBoolean(ONLINE_LYRICS_PREF, true))
    val syncMusic by remember { prefs.observe { this[Prefs.SYNC_MUSIC] } }.collectAsState(prefs[Prefs.SYNC_MUSIC])
    val serverState = svc?.serverState.collectOr(AirPlayService.ServerState.STOPPED)
    val dlnaState = svc?.dlnaStatus.collectOr(DlnaRenderer.Status.STOPPED)
    val boot by remember { prefs.observe { this[Prefs.BOOT_AUTO_START] } }.collectAsState(prefs[Prefs.BOOT_AUTO_START])
    val keepAlive by remember { prefs.observe { this[Prefs.KEEP_ALIVE_MINUTES] } }.collectAsState(prefs[Prefs.KEEP_ALIVE_MINUTES])
    val dlna by remember { prefs.observe { getBoolean(LiteCast.PREF_DLNA_ENABLED, true) } }.collectAsState(true)
    val pin by remember { prefs.observe { this[Prefs.REQUIRE_PIN] } }.collectAsState(prefs[Prefs.REQUIRE_PIN])
    val canPopUp by produceState(canDrawOverlays(context)) {
        while (true) { value = canDrawOverlays(context); delay(1000) }
    }
    var about by remember { mutableStateOf(false) }
    val running = serverState == AirPlayService.ServerState.RUNNING ||
        (dlnaState != DlnaRenderer.Status.STOPPED && svc?.isReceiverActive == true)

    SettingsContent(
        ui = SettingsUi(
            receiverOn = running,
            onlineLyrics = lyrics, syncMusic = syncMusic, name = name, ip = network.ip, networkType = network.type,
            dlna = dlna,
            boot = boot,
            canPopUp = canPopUp,
            pin = pin,
            version = LiteCast.versionName(context),
            popupPermissionRequired = Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q,
            keepAliveMinutes = keepAlive,
            needsBatteryExemption = remember { KeepAliveJobService.needsBatteryExemption(context) },
        ),
        onToggleReceiver = { if (running) svc?.stopServer() else svc?.startServer() },
        onToggleDlna = { svc?.setDlnaEnabled(!dlna) ?: prefs.edit { putBoolean(LiteCast.PREF_DLNA_ENABLED, !dlna) } },
        onBack = onBack,
        onToggleLyrics = { prefs.setOnlineLyrics(!lyrics) },
        onToggleSyncMusic = { prefs.setDelaySound(!syncMusic) },
        onToggleBoot = { prefs.edit { putBoolean(Prefs.BOOT_AUTO_START.key, !boot) } },
        onCycleKeepAlive = { Prefs.KEEP_ALIVE_MINUTES.write(prefs, KeepAliveJobService.nextChoice(keepAlive)) },
        onPopUp = { openOverlaySettings(context) },
        onTogglePin = { prefs.edit { putBoolean(Prefs.REQUIRE_PIN.key, !pin) } },
        onAdvanced = { context.startActivity(Intent(context, MainActivity::class.java)) },
        onAbout = { about = true },
        onFeedback = onFeedback,
    )

    if (about) {
        AlertDialog(
            onDismissRequest = { about = false },
            containerColor = Tv.Surface,
            title = { Text(stringResource(R.string.lc_app_name), style = Tv.Title) },
            text = { Text(stringResource(R.string.lc_about_body, LiteCast.versionName(context)), style = Tv.Body) },
            confirmButton = { TextButton(onClick = { about = false }) { Text(stringResource(R.string.lc_ok)) } },
        )
    }
}

@Composable
internal fun SettingsContent(
    ui: SettingsUi,
    onToggleReceiver: () -> Unit,
    onToggleDlna: () -> Unit,
    onToggleBoot: () -> Unit,
    onPopUp: () -> Unit,
    onTogglePin: () -> Unit,
    onAdvanced: () -> Unit,
    onAbout: () -> Unit,
    onFeedback: () -> Unit = {},
    onToggleLyrics: () -> Unit = {},
    onToggleSyncMusic: () -> Unit = {},
    onBack: () -> Unit = {},
    onCycleKeepAlive: () -> Unit = {},
) {
    val first = remember { FocusRequester() }
    val on = stringResource(R.string.lc_on)
    val off = stringResource(R.string.lc_off)
    fun flag(value: Boolean) = if (value) on else off

    BoxWithConstraints(Modifier.fillMaxSize().graphite(), contentAlignment = Alignment.Center) {
        Column(Modifier.width(maxWidth * .59f).height(maxHeight * .87f)
            .background(Tv.Surface, RoundedCornerShape(12.dp)).padding(horizontal = 28.dp, vertical = 18.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(stringResource(R.string.lc_settings_title), style = Tv.Title, modifier = Modifier.weight(1f))
                PillButton(stringResource(R.string.lc_feedback_back), onClick = onBack)
            }
            Spacer(Modifier.height(12.dp))
            Row(horizontalArrangement = Arrangement.spacedBy(18.dp)) {
                SettingsFact(stringResource(R.string.setting_server_name), ui.name, Modifier.weight(1f))
                SettingsFact(stringResource(R.string.lc_network), networkLabel(ui.networkType, ui.ip), Modifier.weight(1f))
                SettingsFact(stringResource(R.string.lc_status_ip), ui.ip.ifBlank { "—" }, Modifier.weight(1.15f), mono = true)
            }
            Spacer(Modifier.height(12.dp))
            Box(Modifier.fillMaxWidth().height(1.dp).background(Tv.Stroke))
            Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState())) {
                SettingRow(stringResource(R.string.lc_setting_receiver), stringResource(R.string.lc_setting_receiver_desc),
                    flag(ui.receiverOn), ui.receiverOn, Modifier.focusRequester(first), onToggleReceiver)
                SettingRow(stringResource(R.string.lc_setting_dlna), stringResource(R.string.lc_setting_dlna_desc), flag(ui.dlna), ui.dlna, onClick = onToggleDlna)
                SettingRow(stringResource(R.string.lc_setting_online_lyrics), stringResource(R.string.lc_setting_online_lyrics_desc),
                    flag(ui.onlineLyrics), ui.onlineLyrics, modifier = Modifier.semantics {
                        role = Role.Switch
                        toggleableState = ToggleableState(ui.onlineLyrics)
                    }, onClick = onToggleLyrics)
                SettingRow(stringResource(R.string.lc_setting_sync_music),
                    stringResource(R.string.lc_setting_sync_music_desc),
                    flag(ui.syncMusic), ui.syncMusic, onClick = onToggleSyncMusic)
                SettingRow(stringResource(R.string.lc_setting_boot), stringResource(R.string.lc_setting_boot_desc), flag(ui.boot), ui.boot, onClick = onToggleBoot)
                val keepAliveOn = ui.keepAliveMinutes > 0
                SettingRow(
                    stringResource(R.string.lc_setting_keep_alive),
                    stringResource(if (keepAliveOn && ui.needsBatteryExemption) R.string.lc_setting_keep_alive_exemption else R.string.lc_setting_keep_alive_desc),
                    if (keepAliveOn) stringResource(R.string.lc_setting_keep_alive_minutes, ui.keepAliveMinutes) else off,
                    keepAliveOn,
                    onClick = onCycleKeepAlive,
                )
                val popupDesc = when {
                    !ui.popupPermissionRequired -> stringResource(R.string.lc_setting_popup_not_needed)
                    ui.canPopUp -> stringResource(R.string.lc_setting_popup_on)
                    else -> stringResource(R.string.lc_setting_popup_off)
                }
                SettingRow(
                    stringResource(R.string.lc_setting_popup),
                    popupDesc,
                    flag(ui.canPopUp),
                    ui.canPopUp,
                    onClick = if (ui.popupPermissionRequired) onPopUp else ({}),
                )
                SettingRow(stringResource(R.string.lc_setting_pin), stringResource(R.string.lc_setting_pin_desc), flag(ui.pin), ui.pin, onClick = onTogglePin)
                SettingRow(stringResource(R.string.lc_setting_advanced), stringResource(R.string.lc_setting_advanced_desc), null, onClick = onAdvanced)
                SettingRow(stringResource(R.string.lc_setting_feedback), stringResource(R.string.lc_setting_feedback_desc), null, onClick = onFeedback)
                SettingRow(stringResource(R.string.lc_setting_about), ui.version, null, onClick = onAbout)
            }
        }
    }
    LaunchedEffect(Unit) { runCatching { first.requestFocus() } }
}

@Composable
private fun SettingsFact(label: String, value: String, modifier: Modifier, mono: Boolean = false) {
    Column(modifier) {
        Text(label, style = Tv.Caption)
        Text(value, style = Tv.Body.copy(color = Tv.TextPrimary, fontFamily = if (mono) FontFamily.Monospace else null),
            maxLines = 1, overflow = TextOverflow.Ellipsis)
    }
}

private data class ReceiverNetwork(val ip: String = "", val type: Int? = null)

@Suppress("DEPRECATION")
@Composable
private fun receiverNetwork(svc: AirPlayService?): ReceiverNetwork {
    val context = LocalContext.current
    return produceState(ReceiverNetwork(), svc) {
        val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
        while (true) {
            val ip = svc?.dlnaAddress()?.ifEmpty { null } ?: lanIp(context)
            val type = runCatching { cm.activeNetworkInfo?.takeIf { it.isConnected }?.type }.getOrNull()
            value = ReceiverNetwork(ip, type)
            delay(2000)
        }
    }.value
}

@Suppress("DEPRECATION")
@Composable
private fun networkLabel(type: Int?, ip: String) = stringResource(when (type) {
    ConnectivityManager.TYPE_WIFI -> R.string.lc_network_wifi
    ConnectivityManager.TYPE_ETHERNET -> R.string.lc_network_wired
    else -> if (ip.isNotBlank()) R.string.lc_network_lan else R.string.lc_network_unavailable
})

// ---------------------------------------------------------------------------------------- helpers

// Background Activity launch (BAL) restrictions started in Android 10 (API 29).
// Below API 29, SYSTEM_ALERT_WINDOW is not needed for casts to pop up automatically.
internal fun canDrawOverlays(
    context: Context,
    sdkInt: Int = Build.VERSION.SDK_INT,
    overlayGranted: () -> Boolean = { Build.VERSION.SDK_INT < 23 || Settings.canDrawOverlays(context) },
): Boolean = sdkInt < Build.VERSION_CODES.Q || overlayGranted()

@SuppressLint("QueryPermissionsNeeded")
internal fun openOverlaySettings(context: Context): Boolean {
    val pkg = Uri.parse("package:${context.packageName}")
    val candidates = listOf(
        Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, pkg),
        Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION),
        Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.fromParts("package", context.packageName, null)),
        Intent(Settings.ACTION_SETTINGS),
    )
    val pm = context.packageManager
    for (intent in candidates) {
        intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        if (intent.resolveActivity(pm) == null) continue
        if (runCatching { context.startActivity(intent) }.isSuccess) return true
    }
    Toast.makeText(
        context,
        context.getString(R.string.lc_overlay_open_failed, context.packageName),
        Toast.LENGTH_LONG,
    ).show()
    return false
}

private fun lanIp(context: Context): String {
    val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as android.net.ConnectivityManager
    // activeNetwork needs Android 6.0; on 5.x take the first network that has a LAN address
    val networks = if (Build.VERSION.SDK_INT >= 23) listOfNotNull(cm.activeNetwork) else cm.allNetworks.toList()
    return networks.asSequence()
        .mapNotNull { cm.getLinkProperties(it) }
        .flatMap { it.linkAddresses.asSequence() }
        .map { it.address }
        .firstOrNull { it is Inet4Address && !it.isLoopbackAddress && !it.isLinkLocalAddress }
        ?.hostAddress.orEmpty()
}
