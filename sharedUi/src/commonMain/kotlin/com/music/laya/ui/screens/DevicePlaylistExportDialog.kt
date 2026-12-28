package com.music.laya.ui.screens

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.DialogProperties
import com.music.laya.data.model.Song
import com.music.laya.data.spotify.DevicePlaylistExport
import com.music.laya.sharedui.resources.*
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import org.jetbrains.compose.resources.StringResource
import org.jetbrains.compose.resources.pluralStringResource
import org.jetbrains.compose.resources.stringResource

private enum class ExportStep(val heading: StringResource) {
    Empty(Res.string.playlist_export_empty),
    Confirm(Res.string.export_to_ytm),
    AccountMismatch(Res.string.playlist_export_not_started),
    Creating(Res.string.export_to_ytm),
    Created(Res.string.playlist_export_created),
    Incomplete(Res.string.playlist_export_incomplete),
    Unconfirmed(Res.string.playlist_export_unconfirmed),
}

@Composable
fun DevicePlaylistExportDialog(
    title: String,
    songs: List<Song>,
    isCurrentAccount: () -> Boolean,
    onDismiss: () -> Unit,
    onCreated: (String) -> Unit,
) {
    // Keep the confirmed selection stable even if the parent refreshes its library.
    val playlistTitle = remember { title }
    val plan = remember { DevicePlaylistExport.plan(songs) }
    val eligible = plan.videoIds.size
    val scope = rememberCoroutineScope()
    var step by remember { mutableStateOf(if (eligible == 0) ExportStep.Empty else ExportStep.Confirm) }
    var added by remember { mutableIntStateOf(0) }
    val creating = step == ExportStep.Creating
    val dismiss = { if (step != ExportStep.Creating) onDismiss() }

    fun submit() {
        if (step != ExportStep.Confirm) return
        step = ExportStep.Creating
        scope.launch(Dispatchers.Main.immediate) {
            if (!isCurrentAccount()) {
                step = ExportStep.AccountMismatch
                return@launch
            }
            val result = try {
                DevicePlaylistExport.export(playlistTitle, plan)
            } catch (_: Exception) {
                ensureActive()
                step = ExportStep.Unconfirmed
                return@launch
            }
            ensureActive()
            val id = result.playlistId
            added = result.added
            step = when {
                id == null -> ExportStep.Unconfirmed
                result.complete -> ExportStep.Created
                else -> ExportStep.Incomplete
            }
            if (id != null && isCurrentAccount()) onCreated(id)
        }
    }

    AlertDialog(
        onDismissRequest = dismiss,
        properties = DialogProperties(dismissOnBackPress = !creating, dismissOnClickOutside = !creating),
        title = { Text(stringResource(step.heading)) },
        text = {
            Column(
                modifier = Modifier.verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                val message = when (step) {
                    ExportStep.Empty -> stringResource(Res.string.playlist_export_no_songs)
                    ExportStep.Confirm -> stringResource(Res.string.playlist_export_confirm, playlistTitle)
                    ExportStep.AccountMismatch -> stringResource(Res.string.playlist_export_account_mismatch)
                    ExportStep.Creating -> stringResource(Res.string.playlist_export_creating, playlistTitle)
                    ExportStep.Created -> pluralStringResource(
                        Res.plurals.playlist_export_added, added, added, playlistTitle,
                    )
                    ExportStep.Incomplete -> stringResource(
                        Res.string.playlist_export_partial, playlistTitle, added, eligible,
                    )
                    ExportStep.Unconfirmed -> stringResource(Res.string.playlist_export_check_library, playlistTitle)
                }
                Text(message, Modifier.semantics { liveRegion = LiveRegionMode.Polite })
                if (step == ExportStep.Confirm || step == ExportStep.Empty) {
                    Text(stringResource(Res.string.playlist_export_counts, eligible, plan.skipped))
                }
                if (creating) LinearProgressIndicator(Modifier.fillMaxWidth())
            }
        },
        confirmButton = {
            if (step == ExportStep.Confirm) {
                TextButton(onClick = ::submit) { Text(stringResource(Res.string.create_playlist)) }
            } else if (!creating) {
                TextButton(onClick = dismiss) { Text(stringResource(Res.string.close)) }
            }
        },
        dismissButton = {
            if (step == ExportStep.Confirm) {
                TextButton(onClick = dismiss) { Text(stringResource(Res.string.cancel)) }
            }
        },
    )
}
