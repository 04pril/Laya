package com.music.laya.data.spotify

import android.content.Context
import com.music.laya.data.model.Song
import com.music.laya.data.model.isPersonalUpload
import com.music.laya.data.model.personalUploadVideoType
import java.util.UUID
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json

data class LocalPlaylist(
    val id: String,
    val title: String,
    val songs: List<Song>,
) {
    val browseId: String get() = "$PAGE_PREFIX$id"
}

private const val KEY_PLAYLISTS = "playlists_json"
private const val PAGE_PREFIX = "local:playlist:"
private val YOUTUBE_VIDEO_ID = Regex("[A-Za-z0-9_-]{11}")

internal val Song.isDeviceFile: Boolean
    get() = (localUri != null || localPath != null) && !YOUTUBE_VIDEO_ID.matches(videoId)

private fun Song.forDevicePlaylist(): Song {
    val local = isDeviceFile
    return copy(
        localUri = localUri.takeIf { local },
        localPath = localPath.takeIf { local },
        downloadFormat = downloadFormat.takeIf { local },
        trackNumber = trackNumber.takeIf { local },
        videoType = personalUploadVideoType(isPersonalUpload()) ?: videoType,
        partyCatalogueStatus = com.music.laya.playback.PartySyncLogic.catalogueStatusForStorage(this),
    )
}

object LocalPlaylistStore : DevicePlaylistStorage() {
    fun init(context: Context) {
        val prefs = context.getSharedPreferences("laya_local_playlists", Context.MODE_PRIVATE)
        load(prefs.getString(KEY_PLAYLISTS, null)) { raw ->
            prefs.edit().putString(KEY_PLAYLISTS, raw).apply()
        }
    }
}

open class DevicePlaylistStorage internal constructor() {
    private val json = Json { ignoreUnknownKeys = true }
    private var write: (String) -> Unit = {}

    private val _playlists = MutableStateFlow<List<LocalPlaylist>>(emptyList())
    val playlists = _playlists.asStateFlow()

    @Synchronized
    internal fun load(raw: String?, write: (String) -> Unit) {
        this.write = write
        _playlists.value = raw?.let {
            runCatching {
                json.decodeFromString<List<SavedPlaylist>>(it).map { saved ->
                    LocalPlaylist(saved.id, saved.title, saved.songs.map { it.toSong().forDevicePlaylist() })
                }
            }.getOrDefault(emptyList())
        }.orEmpty()
    }

    @Synchronized
    fun savePlaylist(title: String, songs: List<Song>): LocalPlaylist {
        val playlist = LocalPlaylist("sp_local_${UUID.randomUUID()}", title, songs.map { it.forDevicePlaylist() })
        update(listOf(playlist) + _playlists.value)
        return playlist
    }

    @Synchronized
    fun addSongs(id: String, songs: List<Song>): Int? {
        val playlist = getPlaylist(id) ?: return null
        val known = playlist.songs.mapTo(HashSet()) { it.videoId }
        val missing = songs.filter { known.add(it.videoId) }.map { it.forDevicePlaylist() }
        if (missing.isNotEmpty()) replace(playlist.copy(songs = playlist.songs + missing))
        return missing.size
    }

    @Synchronized
    fun removeSong(id: String, videoId: String, position: Int? = null) {
        val playlist = getPlaylist(id) ?: return
        val at = position ?: playlist.songs.indexOfFirst { it.videoId == videoId }
        if (playlist.songs.getOrNull(at)?.videoId != videoId) return
        replace(playlist.copy(songs = playlist.songs.toMutableList().also { it.removeAt(at) }))
    }

    @Synchronized
    fun deletePlaylist(id: String) {
        val playlist = getPlaylist(id) ?: return
        update(_playlists.value.filterNot { it.id == playlist.id })
    }

    @Synchronized
    fun renamePlaylist(id: String, newTitle: String) {
        val playlist = getPlaylist(id) ?: return
        val title = newTitle.trim().takeIf(String::isNotEmpty) ?: return
        replace(playlist.copy(title = title))
    }

    fun getPlaylist(id: String): LocalPlaylist? {
        val cleanId = id.removePrefix("VL").removePrefix(PAGE_PREFIX).removePrefix("VL")
        return _playlists.value.firstOrNull { it.id == cleanId || it.id == id || it.browseId == id }
    }

    private fun replace(playlist: LocalPlaylist) =
        update(_playlists.value.map { if (it.id == playlist.id) playlist else it })

    private fun update(list: List<LocalPlaylist>) {
        if (list == _playlists.value) return
        write(json.encodeToString(list.map { playlist ->
            SavedPlaylist(playlist.id, playlist.title, playlist.songs.map { song ->
                SavedSong(
                    videoId = song.videoId,
                    title = song.title,
                    artist = song.artist,
                    thumbnailUrl = song.thumbnailUrl,
                    durationText = song.durationText,
                    artistId = song.artistId,
                    albumId = song.albumId,
                    albumName = song.albumName,
                    isVideo = song.isVideo,
                    localUri = song.localUri,
                    localPath = song.localPath,
                    downloadFormat = song.downloadFormat,
                    trackNumber = song.trackNumber,
                    isRegularYouTube = song.isRegularYouTube,
                    partyCatalogueStatus = com.music.laya.playback.PartySyncLogic.catalogueStatusForStorage(song),
                    videoType = song.videoType,
                    sourceQuality = song.sourceQuality,
                )
            })
        }))
        _playlists.value = list
    }
}

@Serializable
private data class SavedPlaylist(val id: String, val title: String, val songs: List<SavedSong>)

@Serializable
private data class SavedSong(
    val videoId: String = "",
    val title: String = "",
    val artist: String = "",
    val thumbnailUrl: String? = null,
    val durationText: String? = null,
    val artistId: String? = null,
    val albumId: String? = null,
    val albumName: String? = null,
    val isVideo: Boolean = false,
    val localUri: String? = null,
    val localPath: String? = null,
    val downloadFormat: String? = null,
    val trackNumber: Int? = null,
    val isRegularYouTube: Boolean = false,
    val videoType: String? = null,
    val partyCatalogueStatus: com.music.laya.data.model.PartyCatalogueStatus? = null,
    val sourceQuality: String? = null,
) {
    fun toSong() = Song(
        videoId = videoId,
        title = title,
        artist = artist,
        thumbnailUrl = thumbnailUrl.storedValue(),
        durationText = durationText.storedValue(),
        artistId = artistId.storedValue(),
        albumId = albumId.storedValue(),
        albumName = albumName.storedValue(),
        isVideo = isVideo,
        localUri = localUri.storedValue(),
        localPath = localPath.storedValue(),
        downloadFormat = downloadFormat.storedValue(),
        trackNumber = trackNumber?.takeIf { it > 0 },
        isRegularYouTube = isRegularYouTube,
        videoType = videoType,
        partyCatalogueStatus = com.music.laya.playback.PartySyncLogic.restoredCatalogueStatus(videoId, partyCatalogueStatus),
        sourceQuality = sourceQuality,
    )

    private fun String?.storedValue() = takeUnless { it.isNullOrBlank() || it == "null" }
}
