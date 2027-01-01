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
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.DialogProperties
import com.music.laya.data.model.Song
import com.music.laya.sharedui.resources.*
import kotlinx.coroutines.Dispatchers
import org.jetbrains.compose.resources.StringResource
import org.jetbrains.compose.resources.pluralStringResource
import org.jetbrains.compose.resources.stringResource

internal enum class ExportStep(val heading: StringResource) {
    Empty(Res.string.playlist_export_empty),
    Confirm(Res.string.export_to_ytm),
    AccountMismatch(Res.string.playlist_export_not_started),
    Creating(Res.string.export_to_ytm),
    Created(Res.string.playlist_export_created),
    Incomplete(Res.string.playlist_export_incomplete),
    Unconfirmed(Res.string.playlist_export_unconfirmed),
}

/** An export that ends with this dialog. A screen that can be rebuilt under it passes a retained state instead. */
@Composable
fun DevicePlaylistExportDialog(
    title: String,
    songs: List<Song>,
    isCurrentAccount: () -> Boolean,
    onDismiss: () -> Unit,
    onCreated: (String) -> Unit,
) {
    val scope = rememberCoroutineScope { Dispatchers.Main.immediate }
    // Keep the confirmed selection stable even if the parent refreshes its library.
    val export = remember { DevicePlaylistExportState(title, songs, scope) }
    DevicePlaylistExportDialog(export, isCurrentAccount, onDismiss, onCreated)
}

@Composable
fun DevicePlaylistExportDialog(
    export: DevicePlaylistExportState,
    isCurrentAccount: () -> Boolean,
    onDismiss: () -> Unit,
    onCreated: (String) -> Unit,
) {
    val playlistTitle = export.title
    val eligible = export.plan.videoIds.size
    val step = export.step
    val added = export.added
    val creating = step == ExportStep.Creating
    val dismiss = { if (export.step != ExportStep.Creating) onDismiss() }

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
                    Text(stringResource(Res.string.playlist_export_counts, eligible, export.plan.skipped))
                }
                if (creating) LinearProgressIndicator(Modifier.fillMaxWidth())
            }
        },
        confirmButton = {
            if (step == ExportStep.Confirm) {
                TextButton(onClick = { export.submit(isCurrentAccount, onCreated) }) {
                    Text(stringResource(Res.string.create_playlist))
                }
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
