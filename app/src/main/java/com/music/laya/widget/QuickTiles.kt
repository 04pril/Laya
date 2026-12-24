package com.music.laya.widget

import android.graphics.drawable.Icon
import android.os.Build
import android.service.quicksettings.Tile
import android.service.quicksettings.TileService
import com.music.laya.R
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch

class PlaybackTileService : TileService() {
    private var updates: Job? = null

    override fun onStartListening() {
        updates?.cancel()
        updates = CoroutineScope(Dispatchers.Main.immediate).launch {
            MediaWidgetSnapshot.live.collect { snapshot ->
                // The saved title outlives the process, but a saved play request does not.
                draw(snapshot ?: MediaWidgetSnapshot.load(this@PlaybackTileService).copy(isPlaying = false))
            }
        }
    }

    override fun onStopListening() {
        updates?.cancel()
        updates = null
    }

    override fun onDestroy() {
        updates?.cancel()
        super.onDestroy()
    }

    override fun onClick() = MediaWidgetActions.togglePlayback(this)

    private fun draw(snapshot: MediaWidgetSnapshot) {
        val tile = qsTile ?: return
        tile.state = if (snapshot.isPlaying) Tile.STATE_ACTIVE else Tile.STATE_INACTIVE
        val label = getString(R.string.tile_playback)
        tile.label = snapshot.title.ifBlank { label }
        tile.icon = Icon.createWithResource(this, if (snapshot.isPlaying) R.drawable.ic_widget_pause else R.drawable.ic_widget_play)
        tile.contentDescription = label
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            tile.subtitle = when {
                !snapshot.hasTrack -> null
                snapshot.artist.isNotBlank() -> snapshot.artist
                else -> getString(if (snapshot.isPlaying) R.string.tile_playing else R.string.tile_paused)
            }
        }
        tile.updateTile()
    }
}
