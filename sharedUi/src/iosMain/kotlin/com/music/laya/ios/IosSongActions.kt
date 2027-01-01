@file:OptIn(kotlinx.cinterop.ExperimentalForeignApi::class, kotlinx.cinterop.BetaInteropApi::class)

package com.music.laya.ios

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Icon
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Add
import androidx.compose.material3.ListItem
import androidx.compose.material3.ListItemDefaults
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.setValue
import androidx.compose.runtime.getValue
import androidx.compose.runtime.Composable
import androidx.compose.runtime.produceState
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.dp
import com.music.laya.data.NerdStats
import com.music.laya.data.SongInfo
import com.music.laya.data.SongInfoRepository
import com.music.laya.data.TrackLog
import com.music.laya.data.YtMusicRepository
import com.music.laya.data.rows
import com.music.laya.data.model.Song
import com.music.laya.data.model.PlaylistPrivacy
import com.music.laya.data.model.UserPlaylist
import com.music.laya.data.spotify.SpotifyAccount
import com.music.laya.sharedui.resources.ic_youtube_music
import com.music.laya.sharedui.resources.ic_logo
import com.music.laya.sharedui.resources.already_in_playlist
import com.music.laya.sharedui.resources.something_went_wrong
import com.music.laya.sharedui.resources.spotify_logo
import com.music.laya.sharedui.resources.spotify_no_match
import com.music.laya.ui.components.SourceBadge
import androidx.compose.runtime.collectAsState
import org.jetbrains.compose.resources.DrawableResource
import com.music.laya.platform.currentTimeMillis
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch
import platform.Foundation.NSFileManager
import platform.Foundation.NSData
import platform.Foundation.NSTemporaryDirectory
import platform.Foundation.NSURL
import platform.Foundation.create
import platform.Foundation.writeToFile
import kotlinx.cinterop.addressOf
import kotlinx.cinterop.usePinned
import platform.UIKit.UIPasteboard
import com.music.laya.sharedui.resources.Res
import com.music.laya.sharedui.resources.add_to_playlist
import com.music.laya.sharedui.resources.add_to_playlist_failed
import com.music.laya.sharedui.resources.added_to_named_playlist
import com.music.laya.sharedui.resources.after_this_song
import com.music.laya.sharedui.resources.cancel
import com.music.laya.sharedui.resources.done
import com.music.laya.sharedui.resources.minute_count
import com.music.laya.sharedui.resources.new_playlist
import com.music.laya.sharedui.resources.no_playlists
import com.music.laya.sharedui.resources.playlist_name
import com.music.laya.sharedui.resources.rename
import com.music.laya.sharedui.resources.save
import com.music.laya.ui.components.PillTextField
import com.music.laya.sharedui.resources.sleep_timer
import com.music.laya.sharedui.resources.song_info
import com.music.laya.sharedui.resources.turn_off_timer
import org.jetbrains.compose.resources.getString
import org.jetbrains.compose.resources.pluralStringResource
import org.jetbrains.compose.resources.stringResource

@Composable
internal fun playlistPrivacyLabel(privacy: PlaylistPrivacy) = when (privacy) {
    PlaylistPrivacy.PRIVATE -> iosText("비공개", "Private")
    PlaylistPrivacy.UNLISTED -> iosText("일부 공개", "Unlisted")
    PlaylistPrivacy.PUBLIC -> iosText("공개", "Public")
}

/** Android's "Copy log": the same TrackLog export (header, NerdStats, the track's resolver/source/player lines) on the pasteboard. Returns the line count. */
internal suspend fun copyTrackLog(song: Song): Int {
    // The Dynamic Island / lock screen association goes along: why tapping it may not open Laya (#27).
    val text = TrackLog.forTrack(song, NerdStats.current.value) +
        (IosNative.host?.let { "\n${it.proxyRoutingDiagnostics()}\n\n${it.nowPlayingDiagnostics()}\n" } ?: "")
    UIPasteboard.generalPasteboard.string = text
    return text.lines().count()
}

internal fun sharePlaybackLog(text: String): Boolean = shareLogFile("Laya-playback", text)

internal suspend fun shareSessionLog(): Boolean {
    val text = TrackLog.forSession(NerdStats.current.value) +
        (IosNative.host?.let { "\n${it.proxyRoutingDiagnostics()}\n\n${it.nowPlayingDiagnostics()}\n" } ?: "")
    return shareLogFile("Laya-session", text)
}

private fun shareLogFile(prefix: String, text: String): Boolean {
    val path = NSTemporaryDirectory() + "$prefix-${currentTimeMillis()}.txt"
    val bytes = text.encodeToByteArray()
    if (bytes.isEmpty()) return false
    val data = bytes.usePinned { NSData.create(bytes = it.addressOf(0), length = bytes.size.toULong()) }
    if (!data.writeToFile(path, true)) return false
    val cleanup: () -> Unit = { NSFileManager.defaultManager.removeItemAtPath(path, null) }
    return presentShare(listOf(NSURL.fileURLWithPath(path)), onComplete = cleanup).also {
        if (!it) cleanup()
    }
}

@Composable
private fun PickRow(label: String, logo: DrawableResource? = null, onClick: () -> Unit) = ListItem(
    headlineContent = { Text(label) },
    leadingContent = logo?.let { { SourceBadge(it, size = 18.dp) } },
    colors = ListItemDefaults.colors(containerColor = Color.Transparent),
    modifier = Modifier.clickable(onClick = onClick),
)

/** Sleep timer picker with Android's presets (15/30/45/60) plus "end of track" and off. */
@Composable
internal fun IosSleepTimerDialog(player: IosPlayer, onDismiss: () -> Unit) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(iosText("취침 타이머", "Sleep timer")) },
        text = {
            Column {
                listOf(15, 30, 45, 60).forEach { m ->
                    PickRow(iosText("${m}분", "$m minutes") + if (player.sleepMinutes == m) "  ✓" else "") { player.startSleep(m); onDismiss() }
                }
                PickRow(iosText("이 곡이 끝나면", "End of track") + if (player.sleepAfterTrack) "  ✓" else "") { player.startSleepAfterTrack(); onDismiss() }
                if (player.sleepMinutes != null || player.sleepAfterTrack) PickRow(iosText("끄기", "Turn off")) { player.cancelSleep(); onDismiss() }
            }
        },
        confirmButton = { TextButton(onDismiss) { Text(iosText("완료", "Done")) } },
    )
}

@Composable
internal fun IosSongInfoDialog(song: Song, onDismiss: () -> Unit) {
    val info by produceState<SongInfo?>(null, song) { value = SongInfoRepository.load(song) }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(iosText("곡 정보", "Song info")) },
        text = {
            Column {
                Text(song.title)
                Text(song.artist)
                if (info == null) Text(iosText("불러오는 중…", "Loading…"))
                else info.rows(song).forEach { (field, value) ->
                    ListItem(
                        headlineContent = { Text(iosLabel(stringResource(field.label))) },
                        trailingContent = { Text(value ?: "—") },
                        colors = ListItemDefaults.colors(containerColor = Color.Transparent),
                    )
                }
            }
        },
        confirmButton = { TextButton(onDismiss) { Text(iosText("완료", "Done")) } },
    )
}

/** Lists the account's playlists (the call Android's picker makes) and adds [song] to the tapped one. */
@Composable
internal fun IosPlaylistPicker(song: Song, scope: CoroutineScope, onDismiss: () -> Unit, notify: (String) -> Unit, onNewPlaylist: (() -> Unit)? = null) =
    IosPlaylistPicker(listOf(song), scope, onDismiss, notify, onNewPlaylist)

/** The same picker for many tracks — the queue's selection. */
@Composable
internal fun IosPlaylistPicker(
    songs: List<Song>,
    /** Outlives the picker: a pick closes it at once, and the write must still land. */
    scope: CoroutineScope,
    onDismiss: () -> Unit,
    notify: (String) -> Unit,
    /** Android's "New playlist" row: makes one with [songs] in it. Null hides it. */
    onNewPlaylist: (() -> Unit)? = null,
) {
    var query by androidx.compose.runtime.remember { androidx.compose.runtime.mutableStateOf("") }
    val deviceOnly = songs.any { it.isLocalFile || IosDeviceAudio.isImported(it.videoId) }
    // Regular YouTube rows go through www.youtube.com, where the account's playlists are the same ones: the YouTube
    // Music API may be closed to it (no proxy in a blocked region).
    val regular = songs.isNotEmpty() && songs.all { it.isRegularYouTube }
    val playlists by produceState<List<UserPlaylist>?>(null, deviceOnly, regular) {
        value = if (deviceOnly) emptyList() else if (regular && IosAuth.signedIn.value) {
            runCatching { IosRegularYouTube.playlistsForAdding() }.getOrDefault(emptyList())
                .map { (title, id) -> UserPlaylist(playlistId = id, title = title, subtitle = "", thumbnailUrl = null) }
        } else if (IosAuth.signedIn.value) YtMusicRepository.userPlaylists().getOrDefault(emptyList()) else emptyList()
    }
    // The Spotify account's own playlists (Liked Songs first), beneath YouTube's.
    val spotify = SpotifyAccount.playlists.collectAsState().value.filter { !deviceOnly && SpotifyAccount.owns(it) }
    val device by IosLocalPlaylists.playlists.collectAsState()
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(iosText("플레이리스트에 추가", "Add to playlist")) },
        text = {
            Column(Modifier.heightIn(max = 360.dp).verticalScroll(rememberScrollState())) {
                onNewPlaylist?.let { create ->
                    ListItem(
                        headlineContent = { Text(stringResource(Res.string.new_playlist)) },
                        leadingContent = { Icon(Icons.Rounded.Add, null) },
                        colors = ListItemDefaults.colors(containerColor = Color.Transparent),
                        modifier = Modifier.clickable { onDismiss(); create() },
                    )
                }
                androidx.compose.material3.OutlinedTextField(query, { query = it }, label = { Text(iosText("플레이리스트 검색", "Search playlists")) }, singleLine = true)
                val list = playlists?.filter { query.isBlank() || it.title.contains(query.trim(), ignoreCase = true) }
                val spotifyList = spotify.filter { query.isBlank() || it.name.contains(query.trim(), ignoreCase = true) }
                val deviceList = device.filter { query.isBlank() || it.title.contains(query.trim(), ignoreCase = true) }
                if (list == null) Text(iosText("불러오는 중…", "Loading…"))
                else if (list.isEmpty() && spotifyList.isEmpty() && deviceList.isEmpty()) Text(iosText("검색 결과 없음", "No playlists"))
                list?.forEach { p ->
                    PickRow(p.title, Res.drawable.ic_youtube_music) {
                        onDismiss()
                        scope.launch {
                            val ids = songs.map { it.videoId }.distinct()
                            (if (regular) runCatching { IosRegularYouTube.addToPlaylist(p.playlistId, ids) }
                                else YtMusicRepository.addToPlaylist(p.playlistId, ids))
                                .onSuccess { notify(if (com.music.laya.data.settings.IosCustomization.language.value == "ko") "${p.title}에 추가했습니다" else "Added to ${p.title}") }
                                .onFailure { notify(if (com.music.laya.data.settings.IosCustomization.language.value == "ko") "${p.title}에 추가하지 못했습니다" else "Couldn't add to ${p.title}") }
                        }
                    }
                }
                deviceList.forEach { p ->
                    PickRow(p.title, Res.drawable.ic_logo) {
                        onDismiss()
                        scope.launch {
                            val added = runCatching { IosLocalPlaylists.add(p.browseId, songs) }.getOrNull()
                            notify(getString(when (added) {
                                null -> Res.string.add_to_playlist_failed
                                0 -> Res.string.already_in_playlist
                                else -> Res.string.added_to_named_playlist
                            }, p.title))
                        }
                    }
                }
                if (list != null) spotifyList.forEach { p ->
                    PickRow(p.name, Res.drawable.spotify_logo) {
                        onDismiss()
                        // Each YouTube track is matched to Spotify's; the ones without a match are named by count.
                        scope.launch {
                            runCatching { SpotifyAccount.add(p.id, songs.distinctBy { it.videoId }) }
                                .onSuccess { r ->
                                    // One message: the snackbar shows only the latest.
                                    val added = getString(Res.string.added_to_named_playlist, p.name)
                                    val noMatch = getString(Res.string.spotify_no_match, r.unmatched.size)
                                    notify(if (r.added == 0) noMatch else if (r.unmatched.isEmpty()) added else "$added · $noMatch")
                                }
                                .onFailure { notify(getString(Res.string.add_to_playlist_failed, p.name)) }
                        }
                    }
                }
            }
        },
        confirmButton = {},
        dismissButton = { TextButton(onDismiss) { Text(iosText("취소", "Cancel")) } },
    )
}

@Composable
internal fun IosDevicePlaylistRemoval(song: Song, onDismissMenu: () -> Unit, row: @Composable (String, () -> Unit) -> Unit) {
    val id = song.playbackSourceId ?: return
    val playlists by IosLocalPlaylists.playlists.collectAsState()
    if (playlists.none { it.browseId == id && it.songs.any { entry -> entry.videoId == song.videoId } }) return
    var confirming by remember(id, song.videoId) { mutableStateOf(false) }
    val label = iosText("플레이리스트에서 삭제", "Remove from playlist")
    row(label) { confirming = true }
    if (confirming) AlertDialog(
        onDismissRequest = { confirming = false },
        title = { Text(label) },
        text = { Text(song.title) },
        confirmButton = {
            TextButton({
                confirming = false
                runCatching { IosLocalPlaylists.remove(id, song.videoId) }
                    .onSuccess { onDismissMenu() }
                    .onFailure { IosPlayerHost.showMessage(Res.string.something_went_wrong) }
            }) { Text(iosText("삭제", "Remove")) }
        },
        dismissButton = { TextButton({ confirming = false }) { Text(stringResource(Res.string.cancel)) } },
    )
}

/** Rename for one of the account's own playlists; [onSave] gets the trimmed name, only when it changed. */
@Composable
internal fun IosRenamePlaylistDialog(current: String, onDismiss: () -> Unit, onSave: (String) -> Unit) {
    var name by remember { mutableStateOf(current) }
    val trimmed = name.trim()
    val canSave = trimmed.isNotEmpty() && trimmed != current
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(Res.string.rename)) },
        text = { PillTextField(value = name, onValueChange = { name = it }, placeholder = stringResource(Res.string.playlist_name)) },
        confirmButton = {
            TextButton(onClick = { onDismiss(); onSave(trimmed) }, enabled = canSave) { Text(stringResource(Res.string.save)) }
        },
        dismissButton = { TextButton(onDismiss) { Text(stringResource(Res.string.cancel)) } },
    )
}
