package com.music.laya.ui.screens

import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import com.music.laya.data.model.Song
import com.music.laya.data.spotify.DevicePlaylistExport
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch

internal typealias ExportPlaylist = suspend (String, DevicePlaylistExport.Plan) -> DevicePlaylistExport.Outcome

/**
 * Open device-playlist exports, each kept for the account profile it was opened under.
 *
 * They run in [scope], so an owner that outlives the screen lets it be rebuilt mid-export.
 * Main thread only.
 */
@Stable
class DevicePlaylistExports internal constructor(
    private val scope: CoroutineScope,
    private val export: ExportPlaylist,
) {
    constructor(scope: CoroutineScope) : this(scope, DevicePlaylistExport::export)

    private var byAccount by mutableStateOf(emptyMap<String, DevicePlaylistExportState>())

    operator fun get(account: String?): DevicePlaylistExportState? = byAccount[account]

    /** Keeps the title and songs as they are now. An export [account] has not closed yet stays. */
    fun open(account: String, title: String, songs: List<Song>) {
        if (account in byAccount) return
        byAccount = byAccount + (account to DevicePlaylistExportState(title, songs, scope, export))
    }

    fun close(account: String) {
        byAccount = byAccount - account
    }

    /**
     * Drops what the other accounts never sent. An export that may have written keeps its outcome
     * until its own [account] is back to see it.
     */
    fun accountChanged(account: String?) {
        byAccount = byAccount.filter { (owner, state) -> owner == account || state.mayHaveWritten }
    }
}

/** One export from confirmation to outcome, submitted at most once. */
@Stable
class DevicePlaylistExportState internal constructor(
    internal val title: String,
    songs: List<Song>,
    private val scope: CoroutineScope,
    private val export: ExportPlaylist = DevicePlaylistExport::export,
) {
    internal val plan = DevicePlaylistExport.plan(songs)

    internal var step by mutableStateOf(if (plan.videoIds.isEmpty()) ExportStep.Empty else ExportStep.Confirm)
        private set
    internal var added by mutableIntStateOf(0)
        private set

    internal val mayHaveWritten: Boolean
        get() = when (step) {
            ExportStep.Empty, ExportStep.Confirm, ExportStep.AccountMismatch -> false
            ExportStep.Creating, ExportStep.Created, ExportStep.Incomplete, ExportStep.Unconfirmed -> true
        }

    internal fun submit(isCurrentAccount: () -> Boolean, onCreated: (String) -> Unit) {
        if (step != ExportStep.Confirm) return
        step = ExportStep.Creating
        scope.launch {
            if (!isCurrentAccount()) {
                step = ExportStep.AccountMismatch
                return@launch
            }
            val result = try {
                export(title, plan)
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
}
