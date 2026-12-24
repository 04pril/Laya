package com.music.laya.ui.addsongs

import androidx.compose.foundation.background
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
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Add
import androidx.compose.material.icons.rounded.Check
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.PrimaryTabRow
import androidx.compose.material3.Tab
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import com.music.laya.data.YtMusicRepository
import com.music.laya.data.model.SearchFilter
import com.music.laya.data.model.SearchResult
import com.music.laya.data.model.Song
import com.music.laya.data.spotify.SPOTIFY_PAGE_PREFIX
import com.music.laya.data.spotify.SpotifyAccount
import com.music.laya.data.spotify.SpotifyTrack
import com.music.laya.data.spotify.asPendingSong
import com.music.laya.data.spotify.matchedRow
import com.music.laya.data.spotify.spotifyTrackIdOfRow
import com.music.laya.data.spotify.spotifyTrackUri
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import com.music.laya.ui.keyboard.dismissKeyboardOnTouchOutside
import com.music.laya.ui.keyboard.keyboardField

private object PendingPlaylistAdds {
    private val writes = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val _pending = MutableStateFlow<Map<String, Set<String>>>(emptyMap())
    val pending: StateFlow<Map<String, Set<String>>> = _pending.asStateFlow()

    fun submit(
        browseId: String,
        key: String,
        add: suspend () -> Pair<Song, String>?,
        onAdded: (Song, String?) -> Unit,
    ) {
        val map = _pending.value
        val current = map[browseId].orEmpty()
        if (key in current) return
        _pending.value = map + (browseId to (current + key))
        writes.launch {
            try {
                val (row, rowId) = runCatching { add() }.getOrNull() ?: return@launch
                onAdded(row, rowId.ifEmpty { null })
            } finally {
                _pending.update { map ->
                    val rest = map[browseId].orEmpty() - key
                    if (rest.isEmpty()) map - browseId else map + (browseId to rest)
                }
            }
        }
    }
}

class DeviceSongs(
    val tabLabel: String,
    val searchTabLabel: String,
    val emptyLabel: String,
    val load: suspend () -> List<Song>,
    val add: suspend (Song) -> String?,
)

/**
 * [onAdded] gets each added song and its row id so the playlist can update immediately.
 * [alreadyIn] contains the playlist's video ids and row ids.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun AddSongsDialog(
    browseId: String,
    alreadyIn: Set<String>,
    title: String,
    placeholder: String,
    doneLabel: String,
    onAdded: (song: Song, rowId: String?) -> Unit,
    onDismiss: () -> Unit,
    artwork: @Composable (url: String?, modifier: Modifier) -> Unit,
    device: DeviceSongs? = null,
) {
    val spotify = device == null && browseId.startsWith(SPOTIFY_PAGE_PREFIX)
    val deviceAvailable = device != null
    var deviceTab by remember(browseId, deviceAvailable) { mutableStateOf(deviceAvailable) }
    val deviceSongs by produceState<List<Song>?>(null, browseId, deviceAvailable) {
        value = device?.load?.invoke().orEmpty()
    }
    var query by remember { mutableStateOf("") }
    var results by remember { mutableStateOf<List<Song>>(emptyList()) }
    var spotifyTracks by remember { mutableStateOf(emptyMap<String, SpotifyTrack>()) }
    var searching by remember { mutableStateOf(false) }
    val pendingByPlaylist by PendingPlaylistAdds.pending.collectAsState()
    val adding = pendingByPlaylist[browseId].orEmpty()
    val existing = remember(alreadyIn) {
        alreadyIn.mapTo(HashSet()) { id -> spotifyTrackIdOfRow(id)?.let(::spotifyTrackUri) ?: id }
    }
    var added by remember(browseId) { mutableStateOf(emptySet<String>()) }
    val currentOnAdded by rememberUpdatedState(onAdded)
    val focus = remember { FocusRequester() }
    LaunchedEffect(Unit) { focus.requestFocus() }
    LaunchedEffect(query, deviceTab, spotify, browseId) {
        searching = false
        if (deviceTab || query.isBlank()) {
            results = emptyList()
            spotifyTracks = emptyMap()
            return@LaunchedEffect
        }
        delay(350) // typing settles before a search goes out
        searching = true
        if (spotify) {
            val tracks = try {
                SpotifyAccount.search(query.trim())
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                emptyList()
            }
            spotifyTracks = tracks.associateBy { spotifyTrackUri(it.id) }
            results = spotifyTracks.values.map(SpotifyTrack::asPendingSong)
        } else {
            results = searchSongs(query)
        }
        searching = false
    }

    fun contains(song: Song): Boolean =
        song.addKey() in existing || song.videoId in existing || song.addKey() in added

    fun add(song: Song) {
        val key = song.addKey()
        if (key in adding || contains(song)) return
        val track = if (spotify) spotifyTracks[key] else null
        PendingPlaylistAdds.submit(browseId, key, add = {
            val rowId = (if (device != null) device.add(song) else addToPage(browseId, song))
                ?: return@submit null
            val row = track?.matchedRow() ?: song
            row to rowId
        }) { addedSong, rowId ->
            added = added + key
            currentOnAdded(addedSong, rowId)
        }
    }

    Dialog(onDismissRequest = onDismiss) {
        Column(
            Modifier.dismissKeyboardOnTouchOutside().widthIn(max = 480.dp).fillMaxWidth()
                .background(MaterialTheme.colorScheme.surface, RoundedCornerShape(16.dp)).padding(vertical = 16.dp),
        ) {
            Text(
                title,
                style = MaterialTheme.typography.titleMedium,
                color = MaterialTheme.colorScheme.onSurface,
                modifier = Modifier.padding(horizontal = 20.dp),
            )
            if (device != null) {
                PrimaryTabRow(selectedTabIndex = if (deviceTab) 0 else 1) {
                    Tab(deviceTab, onClick = { deviceTab = true }, text = { Text(device.tabLabel) })
                    Tab(!deviceTab, onClick = { deviceTab = false }, text = { Text(device.searchTabLabel) })
                }
            }
            Spacer(Modifier.height(12.dp))
            Box(
                Modifier.padding(horizontal = 20.dp).fillMaxWidth()
                    .background(MaterialTheme.colorScheme.surfaceVariant, RoundedCornerShape(10.dp)).padding(12.dp),
            ) {
                if (query.isEmpty()) Text(placeholder, color = MaterialTheme.colorScheme.onSurfaceVariant)
                BasicTextField(
                    value = query,
                    onValueChange = { query = it },
                    singleLine = true,
                    textStyle = MaterialTheme.typography.bodyLarge.copy(color = MaterialTheme.colorScheme.onSurface),
                    cursorBrush = SolidColor(MaterialTheme.colorScheme.primary),
                    modifier = Modifier.keyboardField().fillMaxWidth().focusRequester(focus),
                )
            }
            Box(Modifier.fillMaxWidth().heightIn(min = 120.dp, max = 420.dp)) {
                val shown = if (deviceTab) {
                    val filter = query.trim()
                    deviceSongs?.filter { it.title.contains(filter, ignoreCase = true) || it.artist.contains(filter, ignoreCase = true) }
                } else results
                if (shown == null || !deviceTab && searching && shown.isEmpty()) {
                    CircularProgressIndicator(Modifier.align(Alignment.Center).size(24.dp), strokeWidth = 2.dp)
                } else if (deviceTab && device != null && deviceSongs.isNullOrEmpty()) {
                    Text(
                        device.emptyLabel,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.align(Alignment.Center).padding(horizontal = 24.dp),
                    )
                }
                LazyColumn(Modifier.fillMaxWidth().padding(top = 8.dp)) {
                    items(shown.orEmpty(), key = Song::addKey) { song ->
                        Row(
                            Modifier.fillMaxWidth().padding(start = 20.dp, end = 8.dp, top = 6.dp, bottom = 6.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            artwork(song.thumbnailUrl, Modifier.size(44.dp).clip(RoundedCornerShape(6.dp)))
                            Spacer(Modifier.width(12.dp))
                            Column(Modifier.weight(1f)) {
                                Text(song.title, maxLines = 1, overflow = TextOverflow.Ellipsis, color = MaterialTheme.colorScheme.onSurface)
                                Text(
                                    song.artist,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            }
                            when {
                                song.addKey() in adding -> CircularProgressIndicator(Modifier.padding(12.dp).size(20.dp), strokeWidth = 2.dp)
                                contains(song) -> Icon(Icons.Rounded.Check, null, Modifier.padding(12.dp), tint = MaterialTheme.colorScheme.primary)
                                else -> IconButton(onClick = { add(song) }) {
                                    Icon(Icons.Rounded.Add, title, tint = MaterialTheme.colorScheme.onSurface)
                                }
                            }
                        }
                    }
                }
            }
            TextButton(onClick = onDismiss, modifier = Modifier.align(Alignment.End).padding(end = 12.dp)) { Text(doneLabel) }
        }
    }
}

private fun Song.addKey(): String = spotifyTrackIdOfRow(setVideoId)?.let(::spotifyTrackUri) ?: videoId

private suspend fun searchSongs(query: String): List<Song> =
    YtMusicRepository.search(query.trim(), SearchFilter.SONGS).getOrNull().orEmpty().mapNotNull {
        when (it) {
            is SearchResult.Track -> it.song
            is SearchResult.TopTrack -> it.song
            else -> null
        }
    }.distinctBy(Song::videoId)

/** Puts [song] on [browseId]; its new row id ("" when the service gave none), or null when it didn't go in. */
private suspend fun addToPage(browseId: String, song: Song): String? =
    if (browseId.startsWith(SPOTIFY_PAGE_PREFIX)) {
        SpotifyAccount.add(browseId.removePrefix(SPOTIFY_PAGE_PREFIX), listOf(song)).uris[song.videoId]
    } else {
        YtMusicRepository.addToPlaylist(browseId.removePrefix("VL"), listOf(song.videoId)).getOrNull()
            ?.let { it[song.videoId].orEmpty() }
    }
