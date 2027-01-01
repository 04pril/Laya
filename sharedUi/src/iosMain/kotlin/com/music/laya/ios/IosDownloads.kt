package com.music.laya.ios

import com.music.laya.data.TrackLog
import io.ktor.http.isSuccess
import com.music.laya.data.model.artworkFallback
import com.music.laya.data.model.artworkAt
import com.music.laya.data.YtMusicRepository
import com.music.laya.data.innertube.PlayerClient
import com.music.laya.data.innertube.StreamResolver
import com.music.laya.data.model.DetailPage
import com.music.laya.data.model.PartyCatalogueStatus
import com.music.laya.data.model.Song
import com.music.laya.data.model.durationMillis
import com.music.laya.data.model.isPersonalUpload
import com.music.laya.data.model.personalUploadVideoType
import com.music.laya.data.lyrics.Alsong
import com.music.laya.data.lyrics.DownloadedLyricsStore
import com.music.laya.data.lyrics.LyricsPicks
import com.music.laya.data.lyrics.LyricsRepository
import com.music.laya.data.lyrics.LyricsSource
import com.music.laya.data.lyrics.SavedTrackLyrics
import com.music.laya.data.model.UiState
import com.music.laya.data.settings.AppSettings
import com.music.laya.data.settings.DownloadQuality
import com.music.laya.data.sources.SourceResolver
import com.music.laya.data.sources.TrackMatcher
import com.music.laya.data.sources.lossless.DashAudio
import com.music.laya.download.DownloadCutShort
import com.music.laya.download.DownloadHttpFailure
import com.music.laya.download.DownloadMismatch
import com.music.laya.download.DownloadNetworkRefused
import com.music.laya.download.DownloadResponse
import com.music.laya.download.DownloadRetries
import com.music.laya.download.downloadResuming
import com.music.laya.download.hasHlsByteRanges
import com.music.laya.download.matchesDownloadRange
import com.music.laya.download.resumedDownloadEnd
import com.music.laya.platform.ioDispatcher
import com.music.laya.platform.ktorClient
import com.music.laya.playback.PartySyncLogic
import com.music.laya.playback.youtubeSeedFor
import io.ktor.client.plugins.HttpTimeout
import io.ktor.client.plugins.timeout
import io.ktor.client.request.get
import io.ktor.client.request.HttpRequestBuilder
import io.ktor.client.request.header
import io.ktor.client.request.prepareGet
import io.ktor.client.statement.bodyAsBytes
import io.ktor.client.statement.bodyAsChannel
import io.ktor.client.statement.HttpResponse
import io.ktor.http.Url
import io.ktor.utils.io.readAvailable
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.Serializable
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.Json
import platform.Foundation.CFBridgingRelease
import platform.Foundation.CFBridgingRetain
import platform.CoreFoundation.CFURLRef
import platform.AudioToolbox.kAudioFilePropertyEstimatedDuration
import platform.AudioToolbox.kAudioFileReadPermission
import platform.AudioToolbox.AudioFileClose
import platform.AudioToolbox.AudioFileGetProperty
import platform.AudioToolbox.AudioFileOpenURL
import platform.AudioToolbox.AudioFileIDVar
import kotlinx.cinterop.UIntVar
import kotlinx.cinterop.DoubleVar
import kotlinx.cinterop.sizeOf
import kotlinx.cinterop.value
import kotlinx.cinterop.ptr
import kotlinx.cinterop.memScoped
import kotlinx.cinterop.alloc
import kotlin.math.roundToLong
import platform.CoreMedia.CMTimeGetSeconds
import platform.AVFoundation.AVURLAsset
import com.music.laya.download.FlacFromMp4
import okio.BufferedSink
import okio.FileSystem
import okio.Path
import okio.Path.Companion.toPath
import okio.buffer
import okio.use
import platform.Foundation.NSApplicationSupportDirectory
import platform.Foundation.NSDate
import platform.Foundation.NSLock
import platform.Foundation.NSSearchPathForDirectoriesInDomains
import platform.Foundation.NSURL
import platform.Foundation.NSURLIsExcludedFromBackupKey
import platform.Foundation.NSUserDomainMask
import platform.Foundation.timeIntervalSince1970
import com.music.laya.sharedui.resources.Res
import com.music.laya.sharedui.resources.download_failed_generic
import com.music.laya.sharedui.resources.download_http_failed
import com.music.laya.sharedui.resources.download_no_length
import com.music.laya.sharedui.resources.download_no_youtube_match
import com.music.laya.sharedui.resources.download_stalled
import com.music.laya.sharedui.resources.download_stopped
import com.music.laya.sharedui.resources.download_stopped_of
import com.music.laya.sharedui.resources.download_waiting_wifi
import org.jetbrains.compose.resources.getPluralString
import org.jetbrains.compose.resources.getString
import com.music.laya.sharedui.resources.downloads
import com.music.laya.sharedui.resources.song_count_plural

/** Where a track is between "not on this device" and "on it" (Android's DownloadState). */
internal sealed interface IosDownloadState {
    data object Queued : IosDownloadState
    /** 0f until the length is known. */
    data class Running(val fraction: Float) : IosDownloadState
    data class Failed(val reason: String) : IosDownloadState
}

/** Browse id of the Library's Downloads page, the same one Android uses. */
internal const val DOWNLOADS_BROWSE_ID = "local:downloads"

/**
 * Song downloads, the iOS twin of Android's `Downloads`: same quality setting, same source-first
 * route (an addon's bit-exact file when the setting keeps lossless, else YouTube's AAC), saved in
 * Application Support/Downloads (excluded from backup) with an index and the artwork beside it.
 * [IosPlayer] prefers [fileUrl] over any network stream.
 *
 * ponytail: runs in the app's own process, so a transfer survives a short backgrounding (a track is
 * a few MB) but not the app being killed; a background URLSession is the upgrade if that matters.
 */
@OptIn(kotlinx.cinterop.ExperimentalForeignApi::class)
internal object IosDownloads {
    private const val SOURCE_LOOKUP_MS = 20_000L
    private const val CHUNK_BYTES = 2L * 1024 * 1024
    private const val DASH_PLAN_LIMIT = 64
    private const val LYRICS_LOOKUP_MS = 30_000L

    /** URLSession waits 60 s on a silent server; a retry waits this long, or a dead track would hold the queue for four minutes. */
    private const val RETRY_IDLE_MS = 20_000L

    @Serializable
    private data class Entry(
        val id: String, val title: String, val artist: String, val file: String,
        val artwork: String? = null, val thumb: String? = null, val duration: String? = null,
        val album: String? = null, val albumId: String? = null, val artistId: String? = null,
        val explicit: Boolean? = null, val video: Boolean = false, val badge: String? = null, val added: Double = 0.0,
        val streamDurationMs: Long? = null,
        val personalUpload: Boolean? = null,
        val partyCatalogueStatus: PartyCatalogueStatus? = null,
    )

    private class Route(
        val ext: String,
        val badge: String?,
        val streamDurationMs: Long? = null,
        val fetch: suspend (BufferedSink, (Long, Long) -> Unit) -> Unit,
    )

    private val fs = FileSystem.SYSTEM
    private val json = Json { ignoreUnknownKeys = true }
    private val client by lazy { ktorClient { install(HttpTimeout) } }

    /**
     * Tidal's FLAC on iOS is a DASH manifest the player reads as a loopback HLS playlist; the stream a download is
     * handed is that playlist's URL. Its segments, by that URL, so a download fetches them from Tidal directly.
     */
    private val dashPlans = MutableStateFlow<Map<String, DashAudio.Plan>>(emptyMap())

    fun rememberDash(playlistUrl: String, plan: DashAudio.Plan) {
        dashPlans.update { previous ->
            val plans = previous - playlistUrl + (playlistUrl to plan)
            if (plans.size > DASH_PLAN_LIMIT) plans - plans.keys.first() else plans
        }
    }
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private val gate = Mutex() // one transfer at a time, the rest read "Queued"
    private val jobs = mutableMapOf<String, Job>()

    private val dir: Path by lazy {
        val base = NSSearchPathForDirectoriesInDomains(NSApplicationSupportDirectory, NSUserDomainMask, true).first() as String
        (base.toPath() / "Downloads").also {
            fs.createDirectories(it)
            NSURL.fileURLWithPath(it.toString()).setResourceValue(true, NSURLIsExcludedFromBackupKey, null)
        }
    }
    private val indexFile get() = dir / "index.json"
    private val indexLock = NSLock()

    private val _active = MutableStateFlow<Map<String, IosDownloadState>>(emptyMap())
    val active: StateFlow<Map<String, IosDownloadState>> = _active.asStateFlow()

    /** videoId to what was saved for it. Entries are checked against the disk before anything plays them. */
    private val saved: MutableStateFlow<Map<String, Entry>>
    private val indexReadable: Boolean

    init {
        val index = runCatching { readIndex() }
        indexReadable = index.isSuccess
        saved = MutableStateFlow(index.getOrDefault(emptyMap()))
    }

    /** For the mark on rows and the menu row; a change here is also the cue to rebuild [page]. */
    val savedIds: StateFlow<Set<String>> get() = savedIdsFlow
    private val savedIdsFlow = MutableStateFlow(saved.value.keys)

    /** Bumped by every index write, including the length repairs that leave [savedIds] the same. */
    val indexVersion: StateFlow<Int> get() = indexVersionFlow
    private val indexVersionFlow = MutableStateFlow(0)

    private fun readIndex(): Map<String, Entry> {
        val files = fs.list(dir)
        val entries = if (indexFile in files) {
            json.decodeFromString(ListSerializer(Entry.serializer()), fs.read(indexFile) { readUtf8() })
        } else {
            null
        }
        // Without a decoded index, only abandoned transfers are safe to remove.
        val named = entries?.flatMapTo(hashSetOf<String>()) { e -> listOfNotNull(e.file, e.artwork) }
        files.filter { f ->
            if (named == null) f.name.endsWith(".part") else f.name !in named && !f.name.startsWith("index.json")
        }.forEach { f -> fs.delete(f) }
        return entries.orEmpty().associateBy { it.id }
    }

    private inline fun <T> withIndexLock(block: () -> T): T {
        indexLock.lock()
        try {
            return block()
        } finally {
            indexLock.unlock()
        }
    }

    private fun writeIndex(entries: Map<String, Entry>) {
        val tmp = dir / "index.json.tmp"
        try {
            fs.write(tmp) { writeUtf8(json.encodeToString(ListSerializer(Entry.serializer()), entries.values.toList())) }
            fs.atomicMove(tmp, indexFile)
        } catch (error: Throwable) {
            runCatching { fs.delete(tmp, mustExist = false) }
            throw error
        }
        saved.value = entries
        savedIdsFlow.value = entries.keys
        indexVersionFlow.update { it + 1 }
    }

    // ---- Reading ------------------------------------------------------------

    private fun fileOf(e: Entry) = dir / e.file

    private fun onDisk(e: Entry) = fs.metadataOrNull(fileOf(e))?.size?.let { it > 0 } == true

    /** file:// URL of the saved copy of [videoId], or null (and the stale record dropped) when it is gone. */
    fun fileUrl(videoId: String): String? = withIndexLock {
        val e = saved.value[videoId] ?: return@withIndexLock null
        if (!onDisk(e)) {
            writeIndex(saved.value - videoId)
            DownloadedLyricsStore.delete(videoId)
            return@withIndexLock null
        }
        NSURL.fileURLWithPath(fileOf(e).toString()).absoluteString
    }

    fun streamDurationMs(videoId: String): Long = saved.value[videoId]?.streamDurationMs ?: 0L

    private fun localSong(e: Entry) = Song(
        videoId = e.id, title = e.title, artist = e.artist,
        thumbnailUrl = e.artwork?.takeIf { fs.exists(dir / it) }?.let { "file://${dir / it}" } ?: e.thumb,
        durationText = e.duration, artistId = e.artistId, albumId = e.albumId, albumName = e.album,
        isExplicit = e.explicit, isVideo = e.video, videoType = personalUploadVideoType(e.personalUpload == true),
        localUri = NSURL.fileURLWithPath(fileOf(e).toString()).absoluteString, localPath = fileOf(e).toString(), downloadFormat = e.badge,
        partyCatalogueStatus = PartySyncLogic.restoredCatalogueStatus(
            e.id,
            when (e.personalUpload) {
                true -> PartyCatalogueStatus.PRIVATE
                false -> e.partyCatalogueStatus ?: PartyCatalogueStatus.PUBLIC
                null -> e.partyCatalogueStatus
            },
        ),
    )

    /** The Downloads page, newest first. Missing lengths are filled in the background and announced by [indexVersion]. */
    fun page(): DetailPage {
        scope.launch(ioDispatcher) {
            runCatching { fillDurations() }.onFailure {
                TrackLog.w("Laya", "download duration repair failed: ${it.message}")
            }
        }
        val songs = saved.value.values.filter(::onDisk).sortedByDescending { it.added }.map(::localSong)
        return DetailPage(DOWNLOADS_BROWSE_ID, blocking { getString(Res.string.downloads) }, blocking { getPluralString(Res.plurals.song_count_plural, songs.size, songs.size) }, songs.firstOrNull()?.thumbnailUrl, UiState.Success(songs))
    }

    /** Ids whose length has been checked already this session, so each file is opened for it once. Guarded by [indexLock]. */
    private val durationTried = mutableSetOf<String>()

    /**
     * A song saved from a row that carried no length (the player, the queue, some search rows) was stored
     * without one: filled in from the stream's stated length or the file, and kept in the index. Also repairs
     * what an earlier build stored for YouTube's AAC, AVFoundation's doubled reading (see [fileDuration]).
     */
    private fun fillDurations() {
        val candidates = withIndexLock { saved.value.values.filter { e -> durationTried.add(e.id) } }
        val filled = candidates
            .filter { e ->
                onDisk(e) && (e.duration == null || (e.file.endsWith(".m4a") && e.duration == format(avFoundationSeconds(fileOf(e)))))
            }
            .mapNotNull { e ->
                val duration = e.streamDurationMs?.let { format(it / 1000.0) } ?: fileDuration(fileOf(e))
                duration?.takeIf { it != e.duration }?.let { e.id to (e.duration to it) }
            }
        if (filled.isEmpty()) return
        withIndexLock {
            val current = saved.value
            val merged = filled.mapNotNull { (id, change) ->
                current[id]?.takeIf { it.duration == change.first }?.let { id to it.copy(duration = change.second) }
            }
            if (merged.isNotEmpty()) {
                runCatching { writeIndex(current + merged) }.onFailure {
                    TrackLog.w("Laya", "download duration repair write failed: ${it.message}")
                }
            }
        }
    }

    /**
     * The length of the audio file at [path] as "m:ss" (or "h:mm:ss"), or null when nothing can tell. Offline.
     *
     * AudioToolbox first, as the player does for a downloaded file: AVFoundation reads YouTube's fragmented MP4
     * as about twice the track. AVFoundation only for what AudioToolbox can't open, a Dolby Atmos .m4a say.
     */
    internal fun fileDuration(path: Path): String? =
        format(audioToolboxSeconds(path)) ?: format(avFoundationSeconds(path))

    private fun avFoundationSeconds(path: Path): Double =
        CMTimeGetSeconds(AVURLAsset.URLAssetWithURL(NSURL.fileURLWithPath(path.toString()), null).duration)

    private fun audioToolboxSeconds(path: Path): Double = memScoped {
        val url = CFBridgingRetain(NSURL.fileURLWithPath(path.toString())) as CFURLRef? ?: return 0.0
        try {
            val file = alloc<AudioFileIDVar>()
            if (AudioFileOpenURL(url, kAudioFileReadPermission.toByte(), 0u, file.ptr) != 0) return 0.0
            try {
                val seconds = alloc<DoubleVar>()
                val size = alloc<UIntVar>().apply { value = sizeOf<DoubleVar>().toUInt() }
                if (AudioFileGetProperty(file.value, kAudioFilePropertyEstimatedDuration, size.ptr, seconds.ptr) != 0) 0.0
                else seconds.value
            } finally {
                AudioFileClose(file.value)
            }
        } finally {
            CFBridgingRelease(url)
        }
    }

    private fun format(seconds: Double): String? {
        if (!seconds.isFinite() || seconds <= 0.0) return null
        val total = seconds.roundToLong()
        fun two(n: Long) = n.toString().padStart(2, '0')
        return if (total >= 3600) "${total / 3600}:${two(total % 3600 / 60)}:${two(total % 60)}" else "${total / 60}:${two(total % 60)}"
    }

    // ponytail: page() is called from composition and click handlers alike, so it reads its two labels synchronously.
    private fun <T> blocking(block: suspend () -> T): T = kotlinx.coroutines.runBlocking { block() }

    // ---- Asking -------------------------------------------------------------

    fun enqueue(song: Song) {
        if (song.isLocalFile) return
        val id = song.videoId
        if (id in jobs || fileUrl(id) != null) return
        IosDownloadSession.ask(song)
        if (!AppSettings.downloadsAllowedNow) { scope.launch { fail(id, getString(Res.string.download_waiting_wifi)) }; return }
        set(id, IosDownloadState.Queued)
        jobs[id] = scope.launch {
            try {
                gate.withLock {
                    // It may have waited here since the network was last asked about.
                    if (!AppSettings.downloadsAllowedNow) throw DownloadNetworkRefused()
                    withContext(ioDispatcher) { run(song) }
                }
                clear(id)
            } catch (e: CancellationException) {
                clear(id)
                throw e
            } catch (_: DownloadNetworkRefused) {
                fail(id, getString(Res.string.download_waiting_wifi))
            } catch (e: Throwable) {
                TrackLog.w("Laya", "download of $id failed: ${e.message}", about = id)
                fail(id, e.message?.takeIf { it.length < 80 } ?: getString(Res.string.download_failed_generic))
            } finally {
                jobs.remove(id)
            }
        }
    }

    /** A whole playlist or album (#24): queues the songs not saved or on their way yet, and says how many. */
    fun enqueueAll(songs: List<Song>) {
        val ko = com.music.laya.data.settings.IosCustomization.language.value == "ko"
        if (!AppSettings.downloadsAllowedNow) {
            IosPlayerHost.showMessage(if (ko) "Wi-Fi 연결 후 다운로드할 수 있습니다 (설정 > 다운로드)" else "Waiting for Wi-Fi (see Settings, Downloads)")
            return
        }
        val todo = songs.distinctBy { it.videoId }.filter { !it.isLocalFile && it.videoId !in jobs && fileUrl(it.videoId) == null }
        todo.forEach(::enqueue)
        IosPlayerHost.showMessage(
            when {
                todo.isEmpty() -> if (ko) "이미 모두 다운로드했습니다" else "Already downloaded"
                ko -> "${todo.size}곡 다운로드를 시작합니다"
                else -> "Downloading ${todo.size} songs"
            },
        )
    }

    fun cancel(videoId: String) {
        jobs[videoId]?.cancel()
        IosDownloadSession.forget(videoId)
    }

    fun dismissFailure(videoId: String) { if (_active.value[videoId] is IosDownloadState.Failed) clear(videoId) }

    fun delete(videoId: String): Unit = withIndexLock {
        val e = saved.value[videoId] ?: return@withIndexLock
        writeIndex(saved.value - videoId)
        fs.delete(fileOf(e), mustExist = false)
        e.artwork?.let { fs.delete(dir / it, mustExist = false) }
        DownloadedLyricsStore.delete(videoId)
    }

    private fun set(id: String, state: IosDownloadState) = _active.update { it + (id to state) }
    private fun clear(id: String) = _active.update { it - id }
    private fun fail(id: String, reason: String) = set(id, IosDownloadState.Failed(reason))

    // ---- Doing --------------------------------------------------------------

    private suspend fun run(song: Song) {
        check(indexReadable) { "Downloads index could not be read" }
        val id = song.videoId
        set(id, IosDownloadState.Running(0f))
        val quality = AppSettings.downloadQuality.value // pinned for this file
        // Under "Prefer music-only version" a music video is saved as its catalogue song, as it would
        // have played, under that song's own id — so playing it later offers the video again. With no
        // song to find, or the preference off, the video's own audio.
        val track = if (song.isVideo && song.localUri == null && AppSettings.preferMusicOnly.value && !song.isPersonalUpload()) {
            runCatching { YtMusicRepository.resolveAudio(song) }.getOrNull()?.takeIf { it.videoId != id } ?: song
        } else {
            song
        }
        val savedId = track.videoId
        coroutineScope {
            // Alongside the transfer; best effort, so a miss or failure never costs the audio.
            val lyricsDeferred = async { fetchLyricsSnapshot(track) }
            try {
                transfer(id, song, track, savedId, quality, lyricsDeferred)
            } finally {
                lyricsDeferred.cancel()
            }
        }
    }

    private suspend fun transfer(
        id: String, song: Song, track: Song, savedId: String, quality: DownloadQuality,
        lyricsDeferred: kotlinx.coroutines.Deferred<SavedTrackLyrics?>,
    ) {
        val route = routeFor(track, quality)
        val name = savedId.map { if (it.isLetterOrDigit() || it == '-' || it == '_') it else '_' }.joinToString("") + "-" + savedId.hashCode().toUInt().toString(16)
        val target = dir / "$name.${route.ext}"
        val tmp = dir / "$name.part"
        try {
            var shown = -1
            fs.sink(tmp).buffer().use { sink ->
                route.fetch(sink) { done, total ->
                    val pct = if (total > 0) (done * 100 / total).toInt() else 0
                    if (pct != shown) { shown = pct; set(id, IosDownloadState.Running(pct / 100f)) }
                }
            }
            check(fs.metadataOrNull(tmp)?.size?.let { it > 0 } == true) { "Nothing was downloaded" }
            fs.atomicMove(tmp, target)
        } finally {
            fs.delete(tmp, mustExist = false)
        }
        val artwork = track.thumbnailUrl?.takeIf { it.startsWith("http") }?.let { saveArtwork(it, dir / "$name.jpg") }
        val duration = track.durationText ?: route.streamDurationMs?.let { format(it / 1000.0) } ?: fileDuration(target)
        val lyricsSnapshot = lyricsDeferred.await()
        withIndexLock {
            writeIndex(
                saved.value + (savedId to Entry(
                    savedId, track.title, track.artist, target.name, artwork?.name, track.thumbnailUrl, duration,
                    track.albumName ?: song.albumName, track.albumId ?: song.albumId, track.artistId ?: song.artistId,
                    track.isExplicit, track.isVideo, route.badge, NSDate().timeIntervalSince1970, route.streamDurationMs,
                    personalUpload = true.takeIf { track.isPersonalUpload() },
                    partyCatalogueStatus = PartySyncLogic.catalogueStatusForStorage(track),
                )),
            )
        }
        // After the index names the track, so a delete that lands first leaves no orphaned snapshot.
        lyricsSnapshot?.let { snapshot ->
            if (!DownloadedLyricsStore.save(snapshot, allowWrite = { savedId in saved.value }, overwrite = false)) {
                TrackLog.w("Laya", "lyrics snapshot for $savedId not saved", about = id)
            }
        }
        IosDownloadSession.noteSaved(id, savedId)
        TrackLog.d("Laya", "downloaded $id as $savedId, ${target.name} (${route.badge ?: route.ext})", about = id)
    }

    /** The lyrics the player would show for [track], in its order of preference, or null on a miss, failure, or timeout. */
    private suspend fun fetchLyricsSnapshot(track: Song): SavedTrackLyrics? {
        if (!AppSettings.syncedLyrics.value || track.isPersonalUpload()) return null
        val sources = AppSettings.lyricsSources.value.let { if (track.isRegularYouTube) it - LyricsSource.YOUTUBE_MUSIC else it }
        if (sources.isEmpty()) return null
        return try {
            withTimeoutOrNull(LYRICS_LOOKUP_MS) {
                val pinned = AppSettings.alsongPin(track.videoId)?.takeIf { LyricsSource.ALSONG in sources }
                if (pinned != null) {
                    Alsong.lyricsById(pinned)?.takeIf { lines -> lines.any { it.text.isNotBlank() } }?.let { lines ->
                        return@withTimeoutOrNull DownloadedLyricsStore.snapshotFor(
                            track.videoId, track.isVideo, LyricsSource.ALSONG, lines, alsongId = pinned,
                        )
                    }
                }
                val durationMs = track.durationMillis()
                val full = suspend {
                    LyricsRepository.lyrics(
                        track.videoId, track.title, track.artist, durationMs, track.albumName, sources,
                        AppSettings.lyricsSourceOrder.value, AppSettings.prioritizeSyllableSync.value,
                    )
                }
                val pick = LyricsPicks[track.videoId]?.takeIf { it in sources }
                val result = (if (pick != null) {
                    LyricsRepository.lyrics(
                        track.videoId, track.title, track.artist, durationMs, track.albumName, setOf(pick), listOf(pick), false,
                    ) ?: full()
                } else {
                    full()
                }) ?: return@withTimeoutOrNull null
                if (result.lines.none { it.text.isNotBlank() }) return@withTimeoutOrNull null
                DownloadedLyricsStore.snapshotFor(track.videoId, track.isVideo, result.source, result.lines)
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            TrackLog.w("Laya", "lyrics lookup for download ${track.videoId} failed: ${e.message}", about = track.videoId)
            null
        }
    }

    private suspend fun saveArtwork(url: String, to: Path): Path? = runCatching {
        // Rows carry a 120px thumbnail; the saved copy also fills the player and the lock screen. A
        // music video's is its bar-free frame, its 4:3 thumbnail on an old upload with none, cut to
        // the middle square so it sits as an album cover does.
        val sized = url.artworkAt(COVER_PX) ?: url
        val bytes = fetchImage(sized) ?: sized.artworkFallback()?.let { fetchImage(it) } ?: return@runCatching null
        fs.write(to) { write(squareCover(bytes)) }
        to
    }.getOrNull()

    private suspend fun fetchImage(url: String): ByteArray? = runCatching {
        client.get(url).takeIf { it.status.isSuccess() }?.bodyAsBytes()?.takeIf { it.isNotEmpty() }
    }.getOrNull()

    /** The stream to keep: a source's file when one is storable, else YouTube's AAC under the quality's ceiling. */
    private suspend fun routeFor(song: Song, quality: DownloadQuality): Route {
        val uploaded = song.isPersonalUpload()
        if (!uploaded) fromSources(song, quality)?.let { return it }
        // A regular YouTube row (search, YouTube likes and playlists) is kept the way it plays: the guest
        // www.youtube.com player's AAC, which needs no YouTube Music access. The account's own uploads are not
        // public there, so they take the signed-in path below.
        if (song.isRegularYouTube && !uploaded) return regularRoute(song, quality)
        val ytId = youtubeSeedFor(song) ?: error(getString(Res.string.download_no_youtube_match))
        // m4a only: AVPlayer can't play the WebM/Opus rungs.
        val stream = StreamResolver.resolveForDownload(ytId, quality.maxKbps, requireM4a = true)
        val durationMs = Url(stream.url).parameters["dur"]?.toDoubleOrNull()
            ?.takeIf { it.isFinite() && it > 0 }?.let { kotlin.math.round(it * 1000).toLong() }
        return Route("m4a", if (stream.kbps > 0) "AAC · ${stream.kbps} kbps" else null, durationMs) { sink, progress ->
            fetchRanged(stream.url, sink, progress)
        }
    }

    private suspend fun regularRoute(song: Song, quality: DownloadQuality): Route {
        val audio = IosRegularYouTube.resolve(song, lowQuality = quality == DownloadQuality.STANDARD)
        val durationMs = Url(audio.url).parameters["dur"]?.toDoubleOrNull()
            ?.takeIf { it.isFinite() && it > 0 }?.let { kotlin.math.round(it * 1000).toLong() }
        // Some videos have no AAC-only stream and play from the progressive MP4; it is kept as it plays.
        val progressive = audio.mime == "video/mp4"
        val badge = if (!progressive && audio.kbps > 0) "AAC · ${audio.kbps} kbps" else null
        return Route(if (progressive) "mp4" else "m4a", badge, durationMs) { sink, progress ->
            fetchRanged(audio.url, sink, progress, audio.headers, audio.length)
        }
    }

    /** Resolve a downloadable source within the lookup budget, including registered Tidal DASH plans. */
    private suspend fun fromSources(song: Song, quality: DownloadQuality): Route? {
        val stream = withTimeoutOrNull(SOURCE_LOOKUP_MS) {
            try {
                // Tidal included: its FLAC arrives as DASH, saved by fetchDash. Left out, a Qobuz rate limit sent
                // a "Lossless" download to YouTube's AAC with Tidal holding the FLAC.
                SourceResolver.forDownload(TrackMatcher.targetOf(song), SourceResolver.requestForDownload(quality))
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                TrackLog.w("Laya", "source lookup failed for ${song.videoId}: ${e.message}", about = song.videoId)
                null
            }
        } ?: return null
        dashPlans.value[stream.url]?.let { plan ->
            return Route("m4a", "FLAC") { sink, progress -> fetchDash(plan, sink, progress) }
        }
        val path = stream.url.substringBefore('?').lowercase()
        if (path.endsWith(".m3u8") || path.endsWith(".mpd")) return null
        val ext = when (stream.format.codec?.lowercase()?.trim()) {
            "flac", "x-flac" -> "flac"
            "wav", "x-wav", "wave" -> "wav"
            "aiff" -> "aiff"
            "mp3" -> "mp3"
            "aac" -> if (path.endsWith(".aac")) "aac" else "m4a"
            "alac", "m4a", "mp4", "eac3-joc", "ec3-joc", "dolby-atmos" -> "m4a"
            else -> return null
        }
        val badge = when {
            stream.format.isDolbyAtmos -> "DOLBY"
            ext == "flac" -> "FLAC"
            else -> null
        }
        return Route(ext, badge) { sink, progress -> fetchDirect(stream.url, stream.headers, sink, progress) }
    }

    // ---- Fetching -----------------------------------------------------------

    private fun newRetries() = DownloadRetries { AppSettings.downloadsAllowedNow }

    /** Puts what the shared download code reports into the app's words. [DownloadNetworkRefused] is left to [enqueue]. */
    private suspend fun <T> worded(fetch: suspend () -> T): T = try {
        fetch()
    } catch (e: DownloadHttpFailure) {
        error(getString(Res.string.download_http_failed, e.status))
    } catch (e: DownloadCutShort) {
        error(getString(Res.string.download_stopped_of, e.written, e.total.toString()))
    } catch (_: DownloadMismatch) {
        error(getString(Res.string.download_failed_generic))
    }

    private suspend fun <T> open(
        url: String, retries: DownloadRetries, configure: HttpRequestBuilder.() -> Unit, consume: suspend (HttpResponse) -> T,
    ): T {
        // Every range and segment is its own request, and the network can change between two of them.
        if (!AppSettings.downloadsAllowedNow) throw DownloadNetworkRefused()
        return client.prepareGet(url) {
            configure()
            if (retries.retrying) timeout { socketTimeoutMillis = RETRY_IDLE_MS }
        }.execute { response ->
            if (!response.status.isSuccess()) throw DownloadHttpFailure(response.status.value, response.headers["Retry-After"])
            currentCoroutineContext().ensureActive()
            consume(response)
        }
    }

    /** One request, asked again while [retries] lasts: [consume] may only hold what it reads, never write it out. */
    private suspend fun <T> fetchResponse(
        url: String,
        configure: HttpRequestBuilder.() -> Unit = {},
        total: Long? = null,
        retries: DownloadRetries = newRetries(),
        consume: suspend (HttpResponse) -> T,
    ): T = worded {
        retries.attempt {
            var range: String? = null
            open(url, retries, { configure(); range = headers["Range"] }) { response ->
                if (!matchesDownloadRange(range, response.status.value, response.headers["Content-Range"], total)) throw DownloadMismatch()
                consume(response)
            }
        }
    }

    /** googlevideo paces one long GET to playback speed but serves bounded ranges at line rate, hence ranges (as Android's Downloader.fetch). */
    private suspend fun fetchRanged(
        url: String, sink: BufferedSink, progress: (Long, Long) -> Unit,
        headers: Map<String, String> = StreamResolver.mediaHeadersFor(url), knownLength: Long = -1L,
    ) {
        val total = knownLength.takeIf { it > 0 } ?: Url(url).parameters["clen"]?.toLongOrNull()?.takeIf { it > 0 } ?: fetchResponse(url, {
            headers.forEach { (k, v) -> header(k, v) }
            this.headers.remove("Range")
            header("Range", "bytes=0-0")
        }) { it.headers["Content-Range"]?.substringAfter('/', "")?.toLongOrNull() }
            ?: error(getString(Res.string.download_no_length))
        val retries = newRetries()
        var pos = 0L
        while (pos < total) {
            val from = pos
            val len = minOf(CHUNK_BYTES, PlayerClient.rangeBytesFor(url), total - from)
            val bytes = fetchResponse(url, {
                headers.forEach { (k, v) -> header(k, v) }
                this.headers.remove("Range")
                header("Range", "bytes=$from-${from + len - 1}")
            }, total, retries) { response ->
                // Asked for again, a range has to prove it belongs to the file already begun.
                if (from > 0 && retries.retrying &&
                    resumedDownloadEnd(from, total, response.status.value, response.headers["Content-Range"]) == null
                ) throw DownloadMismatch()
                response.bodyAsBytes()
            }
            if (bytes.isEmpty() || bytes.size > len) error(getString(Res.string.download_stalled, pos))
            currentCoroutineContext().ensureActive()
            sink.write(bytes)
            pos += bytes.size
            retries.rangeArrived()
            progress(pos, total)
        }
    }

    /** The playlist [DashToHls] wrote for a Tidal stream, saved where only this device can see it. */
    private fun isLocalPlaylist(url: String) =
        url.startsWith("file://") && url.substringBefore('?').lowercase().endsWith(".m3u8")

    /**
     * An HLS playlist's segments written out as the native FLAC they hold, by the same [FlacFromMp4]
     * Android files its manifest downloads with: the frames are kept bit for bit and only the container
     * changes, so what lands on disk is a `.flac` any player opens rather than an MP4 wearing the name.
     *
     * A window at a time, in playlist order, so a track arrives in a few seconds while only a window of
     * it is ever held in memory. The frames spill to a file first because STREAMINFO goes in front of
     * them and stated the total sample count, which is only known once the last segment is in. Progress
     * counts segments: their lengths are stated nowhere up front, and the bar only wanted a fraction.
     */
    private suspend fun fetchSegments(playlist: String, sink: BufferedSink, progress: (Long, Long) -> Unit) {
        val text = fs.read(playlist.removePrefix("file://").toPath()) { readUtf8() }
        if (hasHlsByteRanges(text)) error(getString(Res.string.download_failed_generic))
        // Without the init segment the media segments describe no track at all.
        val initial = INIT_SEGMENT.find(text)?.groupValues?.get(1) ?: error(getString(Res.string.download_failed_generic))
        val media = text.lineSequence().map { it.trim() }.filter { it.startsWith("http") }.toList()
        if (media.isEmpty()) error(getString(Res.string.download_failed_generic))
        val total = media.size + 1L
        val stream = FlacFromMp4.open(fetchPart(initial))
        progress(1, total)

        val spill = dir / "${playlist.substringAfterLast('/')}.frames"
        try {
            var ticks = 0L
            var done = 1L
            fs.sink(spill).buffer().use { frames ->
                media.chunked(SEGMENT_WINDOW).forEach { window ->
                    coroutineScope { window.map { async { fetchPart(it) } }.awaitAll() }.forEach { bytes ->
                        currentCoroutineContext().ensureActive()
                        ticks += stream.frames(bytes, frames)
                        progress(++done, total)
                    }
                }
            }
            currentCoroutineContext().ensureActive()
            fs.source(spill).buffer().use { frames -> stream.finish(ticks, frames, sink) }
        } finally {
            fs.delete(spill, mustExist = false)
        }
    }

    private suspend fun fetchPart(url: String): ByteArray = fetchResponse(url) { response ->
        response.bodyAsBytes().also { if (it.isEmpty()) error(getString(Res.string.download_stopped, 0L)) }
    }

    /** One plain GET, for a source's file (nothing paces it), resumed when its connection drops. */
    private suspend fun fetchDirect(url: String, headers: Map<String, String>, sink: BufferedSink, progress: (Long, Long) -> Unit) {
        val retries = newRetries()
        worded {
            downloadResuming(headers, sink, retries, progress) { asked, consume ->
                open(url, retries, { asked.forEach { (k, v) -> header(k, v) } }) { response ->
                    val channel = response.bodyAsChannel()
                    consume(DownloadResponse(response.status.value, { response.headers[it] }) { channel.readAvailable(it, 0, it.size) })
                }
            }
        }
    }

    /** A DASH rendition's initialization segment, then each media segment in order, into one file. */
    private suspend fun fetchDash(plan: DashAudio.Plan, sink: BufferedSink, progress: (Long, Long) -> Unit) {
        val parts = listOf(plan.initialization) + plan.media
        parts.forEachIndexed { at, url ->
            val bytes = try {
                fetchPart(url)
            } catch (e: CancellationException) {
                throw e
            } catch (e: DownloadNetworkRefused) {
                throw e
            } catch (_: Exception) {
                error("Tidal download failed at segment $at")
            }
            currentCoroutineContext().ensureActive()
            sink.write(bytes)
            progress(at + 1L, parts.size.toLong())
        }
    }

    /** Segments in the air at once while a playlist is assembled (see fetchSegments). */
    private const val SEGMENT_WINDOW = 8
    private val INIT_SEGMENT = Regex("""#EXT-X-MAP:URI="([^"]+)"""")
}

private const val COVER_PX = 544

/** The middle square of a cover that isn't one — a music video's frame — re-encoded; a square one as it came. */
internal fun squareCover(bytes: ByteArray): ByteArray = runCatching {
    val image = org.jetbrains.skia.Image.makeFromEncoded(bytes)
    val side = minOf(image.width, image.height)
    if (maxOf(image.width, image.height) - side <= side / 50) return bytes
    val surface = org.jetbrains.skia.Surface.makeRasterN32Premul(side, side)
    surface.canvas.drawImageRect(
        image,
        org.jetbrains.skia.Rect.makeXYWH(((image.width - side) / 2).toFloat(), ((image.height - side) / 2).toFloat(), side.toFloat(), side.toFloat()),
        org.jetbrains.skia.Rect.makeWH(side.toFloat(), side.toFloat()),
    )
    surface.makeImageSnapshot().encodeToData(org.jetbrains.skia.EncodedImageFormat.JPEG, 90)?.bytes ?: bytes
}.getOrDefault(bytes)
