@file:OptIn(kotlinx.cinterop.ExperimentalForeignApi::class)

package com.music.laya.ios

import com.music.laya.data.LocalFileInfo
import com.music.laya.data.NonMusicAudio
import com.music.laya.data.TagText
import com.music.laya.data.model.BrowseType
import com.music.laya.data.model.DetailPage
import com.music.laya.data.model.PartyCatalogueStatus
import com.music.laya.data.model.ShelfItem
import com.music.laya.data.model.Song
import com.music.laya.data.model.UiState
import com.music.laya.data.model.durationMillis
import com.music.laya.data.model.personalUploadVideoType
import com.music.laya.data.settings.AppSettings
import com.music.laya.playback.PartySyncLogic
import com.music.laya.platform.ioDispatcher
import com.music.laya.sharedui.resources.Res
import com.music.laya.sharedui.resources.couldnt_import_music
import com.music.laya.sharedui.resources.imported_songs
import com.music.laya.sharedui.resources.local_music
import com.music.laya.sharedui.resources.local_music_empty
import com.music.laya.sharedui.resources.local_playlist_subtitle
import com.music.laya.sharedui.resources.song_count_plural
import kotlinx.cinterop.BooleanVar
import kotlinx.cinterop.alloc
import kotlinx.cinterop.memScoped
import kotlinx.cinterop.ptr
import kotlinx.cinterop.value
import kotlinx.coroutines.MainScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.Json
import okio.ByteString.Companion.encodeUtf8
import okio.FileSystem
import okio.Path
import okio.Path.Companion.toPath
import okio.use
import org.jetbrains.compose.resources.getPluralString
import org.jetbrains.compose.resources.getString
import platform.AVFAudio.AVAudioFile
import platform.AVFAudio.AVEncoderBitDepthHintKey
import platform.AVFAudio.AVLinearPCMBitDepthKey
import platform.AVFoundation.AVMetadataCommonKeyAlbumName
import platform.AVFoundation.AVMetadataCommonKeyArtist
import platform.AVFoundation.AVMetadataCommonKeyArtwork
import platform.AVFoundation.AVMetadataCommonKeyCreationDate
import platform.AVFoundation.AVMetadataCommonKeyTitle
import platform.AVFoundation.AVMetadataItem
import platform.AVFoundation.AVURLAsset
import platform.AVFoundation.commonKey
import platform.AVFoundation.commonMetadata
import platform.AVFoundation.dataValue
import platform.AVFoundation.identifier
import platform.AVFoundation.metadata
import platform.AVFoundation.stringValue
import platform.Foundation.NSApplicationSupportDirectory
import platform.Foundation.NSCachesDirectory
import platform.Foundation.NSData
import platform.Foundation.NSDocumentDirectory
import platform.Foundation.NSFileManager
import platform.Foundation.NSLock
import platform.Foundation.NSSearchPathForDirectoriesInDomains
import platform.Foundation.NSURL
import platform.Foundation.NSUUID
import platform.Foundation.NSUserDomainMask
import platform.Foundation.base64EncodedStringWithOptions
import platform.Foundation.create
import platform.Foundation.writeToFile
import platform.UIKit.UIApplication
import platform.UIKit.UIDocumentPickerDelegateProtocol
import platform.UIKit.UIDocumentPickerViewController
import platform.UniformTypeIdentifiers.UTTypeAudio
import platform.UniformTypeIdentifiers.UTTypeFolder
import platform.darwin.NSObject

internal const val LOCAL_MUSIC_BROWSE_ID = "local:all"
internal const val LOCAL_IMPORT_ID = "local:import"
internal const val LOCAL_PLAYLIST_PREFIX = "local:playlist:"
private const val LOCAL_FILE_PREFIX = "local:file:"
private const val LOCAL_FOLDER_PREFIX = "local:folder:"

internal val Song.isLocalFile: Boolean
    get() = videoId.startsWith(LOCAL_FILE_PREFIX) || videoId.startsWith(LOCAL_FOLDER_PREFIX)

internal fun isLocalPage(browseId: String) =
    browseId == LOCAL_MUSIC_BROWSE_ID || browseId.startsWith(LOCAL_PLAYLIST_PREFIX)

internal fun localPage(browseId: String): DetailPage? = when {
    browseId == LOCAL_MUSIC_BROWSE_ID -> IosLocalMusic.page()
    browseId.startsWith(LOCAL_PLAYLIST_PREFIX) -> IosLocalPlaylists.page(browseId)
    else -> null
}

private val fs = FileSystem.SYSTEM
private fun directory(kind: ULong): Path =
    (NSSearchPathForDirectoriesInDomains(kind, NSUserDomainMask, true).first() as String)
        .toPath().also { fs.createDirectories(it) }

internal object IosLocalMusic {
    private val docs by lazy { directory(NSDocumentDirectory) }
    private val artDir by lazy { directory(NSCachesDirectory) / "LocalArt" }
    private val extensions = setOf("mp3", "m4a", "aac", "flac", "wav", "aif", "aiff", "caf", "alac")
    private val scope = MainScope()
    private val scanning = Mutex()
    private data class Read(val path: Path, val stamp: String, val song: Song, val nonMusic: Boolean)
    private var read = emptyMap<String, Read>()
    private val _songs = MutableStateFlow<List<Song>?>(null)
    val songs = _songs.asStateFlow()
    private val scanned = MutableStateFlow<Map<String, Song>>(emptyMap())

    private fun urlOf(path: Path) = NSURL.fileURLWithPath(path.toString())
    private fun pathOf(id: String): Path? {
        val (root, relative) = when {
            id.startsWith(LOCAL_FILE_PREFIX) -> docs to id.removePrefix(LOCAL_FILE_PREFIX)
            id.startsWith(LOCAL_FOLDER_PREFIX) -> {
                val entry = id.removePrefix(LOCAL_FOLDER_PREFIX)
                val active = folder() ?: return null
                if (entry.substringBefore(':') != active.id) return null
                active.path to entry.substringAfter(':', "")
            }
            else -> return null
        }
        if (relative.isEmpty() || relative.startsWith('/') || relative.split('/').any { it == ".." }) return null
        return root / relative
    }

    fun fileUrl(id: String): String? =
        pathOf(id)?.takeIf { fs.metadataOrNull(it)?.isRegularFile == true }?.let { urlOf(it).absoluteString }

    fun fresh(song: Song): Song {
        if (!song.isLocalFile) return song
        val path = pathOf(song.videoId)
        return scanned.value[song.videoId]?.takeIf { it.localPath == path?.toString() }
            ?: song.copy(localUri = fileUrl(song.videoId), localPath = path?.toString(), thumbnailUrl = null)
    }

    suspend fun refresh(): List<Song> = scanning.withLock {
        withContext(ioDispatcher) {
            val next = mutableMapOf<String, Read>()
            fun scan(root: Path, prefix: String) {
                val files = runCatching { fs.listRecursively(root).toList() }.getOrDefault(emptyList())
                for (path in files) {
                    if (path.name.startsWith('.')) {
                        if (path.name.endsWith(".icloud")) {
                            val real = path.parent!! / path.name.removePrefix(".").removeSuffix(".icloud")
                            if (real.extension() in extensions) {
                                NSFileManager.defaultManager.startDownloadingUbiquitousItemAtURL(urlOf(real), null)
                            }
                        }
                        continue
                    }
                    if (path.extension() !in extensions) continue
                    val id = prefix + path.relativeTo(root).toString()
                    runCatching {
                        val meta = fs.metadataOrNull(path)?.takeIf { it.isRegularFile } ?: return@runCatching
                        val stamp = "${meta.size}:${meta.lastModifiedAtMillis}"
                        next[id] = read[id]?.takeIf { it.stamp == stamp && it.path == path }
                            ?: readSong(path, id, stamp, meta.lastModifiedAtMillis)
                    }
                }
            }
            scan(docs, LOCAL_FILE_PREFIX)
            folder(retryFailed = true)?.let { selected ->
                val root = selected.path
                if (root != docs && !root.toString().startsWith("$docs/")) scan(root, "$LOCAL_FOLDER_PREFIX${selected.id}:")
            }
            read = next
            scanned.value = next.mapValues { it.value.song }
            val filter = AppSettings.filterNonMusicAudio.value
            next.values.filterNot { filter && it.nonMusic }.map { it.song }.sortedBy { it.title.lowercase() }
                .also { _songs.value = it }
        }
    }

    private fun Path.extension() = name.substringAfterLast('.', "").lowercase()

    private fun List<AVMetadataItem>.tag(key: String?) =
        firstOrNull { it.commonKey == key }?.stringValue?.trim()?.takeIf { it.isNotEmpty() }

    private fun List<AVMetadataItem>.genre() =
        firstOrNull { it.identifier?.let { id -> id.endsWith("TCON") || id.endsWith("%A9gen") } == true }
            ?.stringValue?.trim()?.takeIf { it.isNotEmpty() }

    private fun readSong(path: Path, id: String, stamp: String, modified: Long?): Read {
        val url = urlOf(path)
        val asset = AVURLAsset.URLAssetWithURL(url, null)
        val tags = asset.commonMetadata.filterIsInstance<AVMetadataItem>()
        val named = path.name.substringBeforeLast('.').split(" - ", limit = 2)
        val art = tags.firstOrNull { it.commonKey == AVMetadataCommonKeyArtwork }?.dataValue?.let { data ->
            fs.createDirectories(artDir)
            val file = artDir / "${path.hashCode().toUInt()}-${stamp.hashCode().toUInt()}.img"
            if (fs.exists(file) || data.writeToFile(file.toString(), true)) urlOf(file).absoluteString else null
        }
        val song = Song(
            videoId = id,
            title = tags.tag(AVMetadataCommonKeyTitle) ?: named.last(),
            artist = tags.tag(AVMetadataCommonKeyArtist) ?: named.first().takeIf { named.size == 2 }.orEmpty(),
            thumbnailUrl = art,
            durationText = IosDownloads.fileDuration(path),
            albumName = tags.tag(AVMetadataCommonKeyAlbumName),
            localUri = url.absoluteString,
            localPath = path.toString(),
            localDateModifiedSeconds = modified?.div(1000),
        )
        val metadata = asset.metadata.filterIsInstance<AVMetadataItem>()
        val nonMusic = path.extension() == "wav" || metadata.any { it.identifier?.endsWith("pcst") == true } ||
            NonMusicAudio.isNonMusicGenre(metadata.genre()) || NonMusicAudio.isNonMusic(path.toString(), song.durationMillis())
        return Read(path, stamp, song, nonMusic)
    }

    fun songInfo(song: Song): LocalFileInfo? {
        val path = if (song.isLocalFile) pathOf(song.videoId) else {
            song.localPath?.toPath() ?: localPathOf(song.localUri) ?: localPathOf(IosDownloads.fileUrl(song.videoId))
        }
        path ?: return null
        val meta = fs.metadataOrNull(path)?.takeIf { it.isRegularFile } ?: return null
        val url = urlOf(path)
        val asset = AVURLAsset.URLAssetWithURL(url, null)
        val common = asset.commonMetadata.filterIsInstance<AVMetadataItem>()
        val format = runCatching { AVAudioFile(forReading = url, error = null).fileFormat }.getOrNull()
        val bits = format?.settings?.let { (it[AVLinearPCMBitDepthKey] ?: it[AVEncoderBitDepthHintKey]) as? Number }?.toInt()
        val millis = song.durationMillis().takeIf { it > 0 }
            ?: song.copy(durationText = IosDownloads.fileDuration(path)).durationMillis()
        val size = meta.size
        return LocalFileInfo(
            album = common.tag(AVMetadataCommonKeyAlbumName),
            date = common.tag(AVMetadataCommonKeyCreationDate),
            genre = asset.metadata.filterIsInstance<AVMetadataItem>().genre()?.takeUnless { it.matches(Regex("\\(\\d+\\)")) },
            codec = path.extension().uppercase().let { if (it == "M4A") "AAC" else it }.ifEmpty { null },
            bitsPerSample = bits,
            sampleRateHz = format?.sampleRate?.toInt(),
            bitrateKbps = if (size != null && millis > 0) (size * 8 / millis).toInt() else null,
            sizeBytes = size,
            texts = runCatching {
                fs.openReadOnly(path).use { handle ->
                    TagText.of(TagText.Source(size ?: handle.size()) { offset, length ->
                        val buffer = ByteArray(length)
                        var got = 0
                        while (got < length) {
                            val n = handle.read(offset + got, buffer, got, length - got)
                            if (n <= 0) break
                            got += n
                        }
                        buffer.copyOf(got)
                    })
                }
            }.getOrDefault(emptyList()),
        )
    }

    private fun localPathOf(uri: String?): Path? =
        uri?.takeIf { it.startsWith("file:", ignoreCase = true) }?.let { NSURL.URLWithString(it) }?.path?.toPath()

    private const val BOOKMARK = "ios-bookmark:"
    private data class Folder(val id: String, val path: Path)
    private val folderLock = NSLock()
    private var resolvedFor: String? = null
    private var resolved: NSURL? = null

    private fun folder(retryFailed: Boolean = false): Folder? {
        folderLock.lock()
        try {
            val saved = AppSettings.localMusicFolderUri.value
            val payload = saved.takeIf { it.startsWith(BOOKMARK) }?.removePrefix(BOOKMARK)
            var id = payload?.substringBefore(':', "")?.takeIf { it.isNotEmpty() }
            val encoded = payload?.substringAfter(':')
            if (saved != resolvedFor || (retryFailed && resolved == null && encoded != null)) {
                resolved?.stopAccessingSecurityScopedResource()
                resolvedFor = saved
                resolved = encoded
                    ?.let { NSData.create(base64EncodedString = it, options = 0u) }
                    ?.let { data ->
                        memScoped {
                            val stale = alloc<BooleanVar>()
                            NSURL.URLByResolvingBookmarkData(data, 0u, null, stale.ptr, null)
                                ?.takeIf { it.startAccessingSecurityScopedResource() }
                                ?.also { url ->
                                    val existingId = id
                                    val token = existingId ?: folderId(url)
                                    id = token
                                    if (token != null) {
                                        val refreshed = if (stale.value) bookmarkOf(url, token) else null
                                        val updated = refreshed ?: if (existingId == null) "$BOOKMARK$token:$encoded" else null
                                        updated?.let {
                                            resolvedFor = it
                                            AppSettings.setLocalMusicFolderUri(it)
                                        }
                                    }
                                }
                        }
                    }
            }
            return id?.let { token -> resolved?.path?.toPath()?.let { Folder(token, it) } }
        } finally {
            folderLock.unlock()
        }
    }

    private fun folderId(url: NSURL): String? {
        val path = url.URLByResolvingSymlinksInPath?.path ?: url.standardizedURL?.path ?: url.path ?: return null
        return path.trimEnd('/').ifEmpty { "/" }.encodeUtf8().sha256().hex()
    }

    private fun bookmarkOf(url: NSURL, id: String) =
        url.bookmarkDataWithOptions(0u, null, null, null)?.base64EncodedStringWithOptions(0u)?.let { "$BOOKMARK$id:$it" }

    private fun setFolderBookmark(bookmark: String) {
        folderLock.lock()
        try {
            AppSettings.setLocalMusicFolderUri(bookmark)
        } finally {
            folderLock.unlock()
        }
        scope.launch { refresh() }
    }

    fun folderLabel(lost: String): String? =
        if (AppSettings.localMusicFolderUri.value.startsWith(BOOKMARK)) folder()?.path?.name ?: lost else null

    fun pickFolder() {
        present(UIDocumentPickerViewController(forOpeningContentTypes = listOf(UTTypeFolder))) { urls ->
            val url = urls.firstOrNull() ?: return@present
            if (!url.startAccessingSecurityScopedResource()) return@present
            val bookmark = try { folderId(url)?.let { bookmarkOf(url, it) } } finally { url.stopAccessingSecurityScopedResource() }
            if (bookmark != null) setFolderBookmark(bookmark)
        }
    }

    fun clearFolder() = setFolderBookmark("")

    fun page(): DetailPage {
        val rows = songs.value
        return DetailPage(
            LOCAL_MUSIC_BROWSE_ID,
            runBlocking { getString(Res.string.local_music) },
            when {
                rows == null -> ""
                rows.isEmpty() -> runBlocking { getString(Res.string.local_music_empty) }
                else -> runBlocking { getPluralString(Res.plurals.song_count_plural, rows.size, rows.size) }
            },
            rows?.firstNotNullOfOrNull { it.thumbnailUrl },
            rows?.let { UiState.Success(it) } ?: UiState.Loading,
        )
    }

    private var picker: PickerDelegate? = null

    private class PickerDelegate(val onPicked: (List<NSURL>) -> Unit) : NSObject(), UIDocumentPickerDelegateProtocol {
        override fun documentPicker(controller: UIDocumentPickerViewController, didPickDocumentsAtURLs: List<*>) {
            picker = null
            onPicked(didPickDocumentsAtURLs.filterIsInstance<NSURL>())
        }

        override fun documentPickerWasCancelled(controller: UIDocumentPickerViewController) {
            picker = null
        }
    }

    fun import(notify: (String) -> Unit) {
        val controller = UIDocumentPickerViewController(forOpeningContentTypes = listOf(UTTypeAudio), asCopy = true)
        controller.allowsMultipleSelection = true
        present(controller) { urls ->
            if (urls.isEmpty()) return@present
            val count = urls.count { url -> url.path?.toPath()?.takeIf { it.extension() in extensions }?.let(::adopt) == true }
            scope.launch {
                refresh()
                notify(if (count == 0) getString(Res.string.couldnt_import_music)
                    else getPluralString(Res.plurals.imported_songs, count, count))
            }
        }
    }

    private fun present(controller: UIDocumentPickerViewController, onPicked: (List<NSURL>) -> Unit) {
        var top = UIApplication.sharedApplication.keyWindow?.rootViewController ?: return
        while (true) top = top.presentedViewController ?: break
        val delegate = PickerDelegate(onPicked)
        picker = delegate
        controller.delegate = delegate
        top.presentViewController(controller, true, null)
    }

    private fun adopt(from: Path): Boolean = runCatching {
        val stem = from.name.substringBeforeLast('.')
        val extension = from.name.substringAfterLast('.', "")
        val to = generateSequence(0) { it + 1 }
            .map { docs / if (it == 0) from.name else "$stem ($it).$extension" }
            .first { !fs.exists(it) }
        runCatching { fs.atomicMove(from, to) }.getOrElse { fs.copy(from, to); fs.delete(from) }
    }.isSuccess
}

internal object IosLocalPlaylists {
    @Serializable
    private data class Track(
        val id: String, val title: String, val artist: String, val thumb: String?, val duration: String?,
        val album: String?, val albumId: String?, val artistId: String?, val video: Boolean,
        val regularYouTube: Boolean = false, val videoType: String? = null,
        val personalUpload: Boolean = false,
        val partyCatalogueStatus: PartyCatalogueStatus? = null,
        val sourceQuality: String? = null,
    )

    @Serializable
    private data class Stored(val id: String, val title: String, val tracks: List<Track>)

    data class Playlist(val id: String, val title: String, val songs: List<Song>) {
        val browseId get() = LOCAL_PLAYLIST_PREFIX + id
    }

    private val json = Json { ignoreUnknownKeys = true }
    private val file by lazy { directory(NSApplicationSupportDirectory) / "local-playlists.json" }
    private val serializer = ListSerializer(Stored.serializer())
    private val loaded = runCatching {
        if (!fs.exists(file)) emptyList() else json.decodeFromString(serializer, fs.read(file) { readUtf8() }).map { p ->
            Playlist(p.id, p.title, p.tracks.map { t ->
                Song(t.id, t.title, t.artist, t.thumb, durationText = t.duration, albumName = t.album,
                    albumId = t.albumId, artistId = t.artistId, isVideo = t.video, isRegularYouTube = t.regularYouTube,
                    videoType = personalUploadVideoType(t.personalUpload || IosPlayerStore.isDownloadedUpload(t.id)) ?: t.videoType,
                    partyCatalogueStatus = PartySyncLogic.restoredCatalogueStatus(t.id, t.partyCatalogueStatus),
                    sourceQuality = t.sourceQuality)
            })
        }
    }
    private val state = MutableStateFlow(loaded.getOrDefault(emptyList()))
    val playlists = state.asStateFlow()

    private fun save(list: List<Playlist>): List<Playlist> {
        loaded.getOrThrow()
        val (stored, retained) = list.map { p ->
            val (tracks, songs) = p.songs.map { s ->
                val personalUpload = IosPlayerStore.isPersonalUpload(s)
                val catalogueStatus = PartySyncLogic.catalogueStatusForStorage(s)
                val catalogue = !personalUpload && PartySyncLogic.isShareableId(s.videoId)
                val track = Track(s.videoId, s.title, s.artist, s.thumbnailUrl?.takeUnless { s.isLocalFile || it.startsWith("file:") },
                    s.durationText, s.albumName, s.albumId, s.artistId, s.isVideo, s.isRegularYouTube, s.videoType,
                    personalUpload, catalogueStatus,
                    sourceQuality = s.sourceQuality)
                track to s.copy(
                    localUri = s.localUri.takeUnless { catalogue },
                    localPath = s.localPath.takeUnless { catalogue },
                    videoType = personalUploadVideoType(personalUpload) ?: s.videoType,
                    partyCatalogueStatus = catalogueStatus,
                )
            }.unzip()
            Stored(p.id, p.title, tracks) to p.copy(songs = songs)
        }.unzip()
        val tmp = file.parent!! / "local-playlists.json.tmp"
        fs.write(tmp) { writeUtf8(json.encodeToString(serializer, stored)) }
        fs.atomicMove(tmp, file)
        state.value = retained
        return retained
    }

    fun get(browseId: String) = state.value.firstOrNull { it.browseId == browseId }

    fun create(title: String, songs: List<Song>): Playlist {
        val made = Playlist(NSUUID().UUIDString, title, songs.distinctBy { it.videoId })
        return save(listOf(made) + state.value).first()
    }

    fun add(browseId: String, songs: List<Song>): Int? {
        val playlist = get(browseId) ?: return null
        val known = playlist.songs.mapTo(HashSet()) { it.videoId }
        val missing = songs.distinctBy { it.videoId }.filterNot { it.videoId in known }
        if (missing.isNotEmpty()) update(browseId) { it.copy(songs = it.songs + missing) }
        return missing.size
    }

    fun remove(browseId: String, videoId: String) =
        update(browseId) { it.copy(songs = it.songs.filterNot { song -> song.videoId == videoId }) }

    fun rename(browseId: String, title: String) = update(browseId) { it.copy(title = title) }

    private fun update(browseId: String, change: (Playlist) -> Playlist) {
        val next = state.value.map { if (it.browseId == browseId) change(it) else it }
        if (next != state.value) save(next)
    }

    fun delete(browseId: String) {
        val next = state.value.filterNot { it.browseId == browseId }
        if (next != state.value) save(next)
    }

    private fun subtitle(size: Int) = runBlocking { getString(Res.string.local_playlist_subtitle, size) }

    fun page(browseId: String): DetailPage? = get(browseId)?.let { p ->
        val songs = p.songs.map(IosLocalMusic::fresh)
        DetailPage(p.browseId, p.title, subtitle(songs.size), songs.firstNotNullOfOrNull { it.thumbnailUrl },
            UiState.Success(songs), BrowseType.PLAYLIST)
    }

    fun shelfItems(): List<ShelfItem> = state.value.map { p ->
        ShelfItem(p.title, subtitle(p.songs.size), p.songs.firstNotNullOfOrNull { IosLocalMusic.fresh(it).thumbnailUrl },
            videoId = null, browseId = p.browseId)
    }
}
