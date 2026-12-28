package com.music.laya.ui.screens

import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import com.music.laya.data.model.Song
import com.music.laya.data.model.shufflePreparedSongs
import com.music.laya.sharedui.resources.Res
import com.music.laya.sharedui.resources.playlist_shuffle_none_prepared
import com.music.laya.sharedui.resources.playlist_shuffle_partially_prepared
import com.music.laya.ui.player.PlayerPlatform
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch
import org.jetbrains.compose.resources.getString

@Composable
internal fun rememberPlaylistShuffle(onShuffle: (List<Song>) -> Unit): (List<Song>) -> Unit {
    val currentOnShuffle by rememberUpdatedState(onShuffle)
    val scope = rememberCoroutineScope()
    return remember(scope) {
        { songs -> shufflePlaylist(songs, scope, currentOnShuffle) }
    }
}

fun shufflePlaylist(songs: List<Song>, scope: CoroutineScope, onShuffle: (List<Song>) -> Unit) {
    val total = songs.size
    val prepared = songs.shufflePreparedSongs(onShuffle)
    if (prepared == total) return
    val message = if (prepared == 0) {
        Res.string.playlist_shuffle_none_prepared
    } else {
        Res.string.playlist_shuffle_partially_prepared
    }
    scope.launch {
        PlayerPlatform.host.showMessage(getString(message, prepared, total))
    }
}
