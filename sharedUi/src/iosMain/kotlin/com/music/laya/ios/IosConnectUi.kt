package com.music.laya.ios

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Check
import androidx.compose.material.icons.rounded.Computer
import androidx.compose.material.icons.rounded.Devices
import androidx.compose.material.icons.rounded.Pause
import androidx.compose.material.icons.rounded.PhoneAndroid
import androidx.compose.material.icons.rounded.PlayArrow
import androidx.compose.material.icons.rounded.SkipNext
import androidx.compose.material.icons.rounded.SkipPrevious
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Slider
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextDirection
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.music.laya.connect.ConnectAction
import com.music.laya.connect.ConnectDevice
import com.music.laya.connect.ConnectPairingPrompt
import com.music.laya.connect.ConnectPlatform
import com.music.laya.connect.ConnectState
import com.music.laya.sharedui.resources.Res
import com.music.laya.sharedui.resources.cancel
import com.music.laya.sharedui.resources.connect_accept
import com.music.laya.sharedui.resources.connect_bring_here
import com.music.laya.sharedui.resources.connect_decline
import com.music.laya.sharedui.resources.connect_forget
import com.music.laya.sharedui.resources.connect_offline
import com.music.laya.sharedui.resources.connect_pair_incoming
import com.music.laya.sharedui.resources.connect_pair_incoming_hint
import com.music.laya.sharedui.resources.connect_pair_outgoing
import com.music.laya.sharedui.resources.connect_pair_outgoing_hint
import com.music.laya.sharedui.resources.connect_paused
import com.music.laya.sharedui.resources.connect_playing_here
import com.music.laya.sharedui.resources.connect_searching
import com.music.laya.sharedui.resources.connect_setting_subtitle
import com.music.laya.sharedui.resources.connect_start_failed
import com.music.laya.sharedui.resources.connect_tap_to_pair
import com.music.laya.sharedui.resources.connect_tap_to_play
import com.music.laya.sharedui.resources.connect_this_device
import com.music.laya.sharedui.resources.connect_title
import com.music.laya.sharedui.resources.connect_turn_on
import com.music.laya.sharedui.resources.pause
import com.music.laya.sharedui.resources.play
import com.music.laya.sharedui.resources.widget_next
import com.music.laya.sharedui.resources.widget_previous
import com.music.laya.ui.screens.SettingsRow
import kotlinx.coroutines.delay
import org.jetbrains.compose.resources.stringResource

@Composable
internal fun IosConnectSettingsRow() {
    val enabled by IosConnect.enabled.collectAsState()
    val state by IosConnect.state.collectAsState()
    val subtitle = stringResource(Res.string.connect_setting_subtitle)
    SettingsRow(
        icon = Icons.Rounded.Devices,
        title = stringResource(Res.string.connect_title),
        subtitle = subtitle,
        subtitleContent = if (state.error != null) {
            {
                Text(subtitle, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                ConnectStartError()
            }
        } else null,
        onClick = { IosConnect.setEnabled(!enabled) },
        trailing = { Switch(checked = enabled, onCheckedChange = IosConnect::setEnabled) },
    )
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun IosConnectOverlay() {
    val enabled by IosConnect.enabled.collectAsState()
    val pickerOpen by IosConnect.pickerOpen.collectAsState()
    val state by IosConnect.state.collectAsState()
    val closePicker = { IosConnect.pickerOpen.value = false }
    if (pickerOpen) {
        ModalBottomSheet(
            onDismissRequest = closePicker,
            sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true),
        ) {
            ConnectPicker(enabled, state, closePicker)
        }
    }
    if (enabled) state.pairing?.let { PairingDialog(it) }
}

@Composable
private fun ConnectPicker(enabled: Boolean, state: ConnectState, closePicker: () -> Unit) {
    val remote = state.remotePlaying
    val devices = state.devices.filter { it.online || it.paired }
    LazyColumn(
        modifier = Modifier.fillMaxWidth().padding(horizontal = 20.dp),
        verticalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        item {
            Text(
                stringResource(Res.string.connect_title),
                style = MaterialTheme.typography.titleLarge,
                modifier = Modifier.padding(bottom = 8.dp),
            )
        }
        if (!enabled) {
            item {
                SettingsRow(
                    title = stringResource(Res.string.connect_turn_on),
                    subtitle = stringResource(Res.string.connect_setting_subtitle),
                    onClick = { IosConnect.setEnabled(true) },
                    trailing = { Switch(checked = false, onCheckedChange = IosConnect::setEnabled) },
                )
            }
        } else {
            item {
                ConnectDeviceRow(
                    icon = Icons.Rounded.PhoneAndroid,
                    name = stringResource(Res.string.connect_this_device),
                    status = if (remote == null) stringResource(Res.string.connect_playing_here)
                        else stringResource(Res.string.connect_bring_here, remote.name),
                    selected = remote == null,
                    busy = remote != null && state.handoffPeer == remote.id,
                    onClick = remote?.let {
                        { IosConnect.takeFrom(it.id); closePicker() }
                    },
                )
            }
            if (state.error != null) {
                item { ConnectStartError() }
            } else if (devices.isEmpty()) {
                item {
                    Text(
                        stringResource(Res.string.connect_searching),
                        style = MaterialTheme.typography.bodySmall,
                        modifier = Modifier.padding(vertical = 8.dp),
                    )
                }
            }
            items(devices, key = { it.id }) { device ->
                ConnectDeviceRow(
                    icon = if (device.platform == ConnectPlatform.DESKTOP) Icons.Rounded.Computer
                        else Icons.Rounded.PhoneAndroid,
                    name = device.name,
                    status = deviceStatus(device),
                    selected = device.isPlaying,
                    busy = device.connecting || state.handoffPeer == device.id,
                    onClick = if (device.online && !device.isPlaying) {
                        {
                            IosConnect.sendTo(device.id)
                            if (device.paired) closePicker()
                        }
                    } else null,
                    trailing = {
                        if (device.paired) {
                            TextButton(onClick = { IosConnect.forget(device.id) }) {
                                Text(stringResource(Res.string.connect_forget))
                            }
                        }
                    },
                )
                if (device.connected && device.playback?.track != null) RemoteControls(device)
            }
        }
    }
}

@Composable
private fun ConnectStartError() {
    Text(
        stringResource(Res.string.connect_start_failed),
        color = MaterialTheme.colorScheme.error,
        style = MaterialTheme.typography.bodySmall,
    )
}

@Composable
private fun deviceStatus(device: ConnectDevice): String {
    val track = device.playback?.track
    return when {
        !device.online -> stringResource(Res.string.connect_offline)
        device.isPlaying && track != null -> listOf(track.title, track.artist).filter { it.isNotBlank() }.joinToString(" · ")
        device.connected && track != null -> stringResource(Res.string.connect_paused, track.title)
        device.paired -> stringResource(Res.string.connect_tap_to_play)
        else -> stringResource(Res.string.connect_tap_to_pair)
    }
}

@Composable
private fun ConnectDeviceRow(
    icon: ImageVector,
    name: String,
    status: String,
    selected: Boolean,
    busy: Boolean,
    onClick: (() -> Unit)?,
    trailing: @Composable () -> Unit = {},
) {
    Row(
        Modifier.fillMaxWidth()
            .then(if (onClick != null) Modifier.clickable(enabled = !busy, onClick = onClick) else Modifier)
            .padding(vertical = 10.dp),
        horizontalArrangement = Arrangement.spacedBy(12.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Icon(icon, contentDescription = null, modifier = Modifier.size(22.dp))
        Column(Modifier.weight(1f)) {
            Text(name, maxLines = 1, overflow = TextOverflow.Ellipsis)
            Text(
                status,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
        }
        if (busy) {
            CircularProgressIndicator(Modifier.size(18.dp), strokeWidth = 2.dp)
        } else if (selected) {
            Icon(Icons.Rounded.Check, contentDescription = null, tint = MaterialTheme.colorScheme.primary)
        }
        trailing()
    }
}

@Composable
private fun PairingDialog(prompt: ConnectPairingPrompt) {
    val decline = {
        if (prompt.incoming) IosConnect.answerPairing(false) else IosConnect.cancelPairing()
        Unit
    }
    AlertDialog(
        onDismissRequest = decline,
        title = {
            Text(stringResource(
                if (prompt.incoming) Res.string.connect_pair_incoming else Res.string.connect_pair_outgoing,
                prompt.peerName,
            ))
        },
        text = {
            Column(
                modifier = Modifier.fillMaxWidth(),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Text(
                    prompt.code.chunked(3).joinToString(" "),
                    style = MaterialTheme.typography.headlineMedium.copy(textDirection = TextDirection.Ltr),
                    fontFamily = FontFamily.Monospace,
                    fontWeight = FontWeight.Bold,
                    letterSpacing = 2.sp,
                )
                Text(
                    if (prompt.incoming) stringResource(Res.string.connect_pair_incoming_hint)
                    else stringResource(Res.string.connect_pair_outgoing_hint, prompt.peerName),
                )
            }
        },
        confirmButton = {
            if (prompt.incoming) {
                TextButton(onClick = { IosConnect.answerPairing(true) }) {
                    Text(stringResource(Res.string.connect_accept))
                }
            }
        },
        dismissButton = {
            TextButton(onClick = decline) {
                Text(stringResource(if (prompt.incoming) Res.string.connect_decline else Res.string.cancel))
            }
        },
    )
}

@Composable
private fun RemoteControls(device: ConnectDevice) {
    val duration = device.playback?.track?.durationMs ?: 0L
    var position by remember(device.id) { mutableLongStateOf(IosConnect.positionOf(device)) }
    var dragging by remember(device.id, device.playback?.track?.videoId) { mutableStateOf<Float?>(null) }
    LaunchedEffect(device) {
        position = IosConnect.positionOf(device)
        while (device.isPlaying) {
            delay(500)
            position = IosConnect.positionOf(device)
        }
    }
    Column(Modifier.fillMaxWidth()) {
        if (duration > 0L) {
            Slider(
                value = dragging ?: (position.toFloat() / duration).coerceIn(0f, 1f),
                onValueChange = { dragging = it },
                onValueChangeFinished = {
                    dragging?.let { IosConnect.control(device.id, ConnectAction.SEEK, (it * duration).toLong()) }
                    dragging = null
                },
            )
        }
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.Center) {
            IconButton(onClick = { IosConnect.control(device.id, ConnectAction.PREVIOUS) }) {
                Icon(Icons.Rounded.SkipPrevious, stringResource(Res.string.widget_previous))
            }
            val playing = device.isPlaying
            IconButton(onClick = { IosConnect.control(device.id, if (playing) ConnectAction.PAUSE else ConnectAction.PLAY) }) {
                Icon(
                    if (playing) Icons.Rounded.Pause else Icons.Rounded.PlayArrow,
                    stringResource(if (playing) Res.string.pause else Res.string.play),
                    Modifier.size(32.dp),
                )
            }
            IconButton(onClick = { IosConnect.control(device.id, ConnectAction.NEXT) }) {
                Icon(Icons.Rounded.SkipNext, stringResource(Res.string.widget_next))
            }
        }
    }
}
