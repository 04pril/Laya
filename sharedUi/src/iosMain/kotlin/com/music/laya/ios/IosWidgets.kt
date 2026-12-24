package com.music.laya.ios

import com.music.laya.data.LikeState
import com.music.laya.data.YtMusicRepository
import com.music.laya.data.model.HEADER_ART_PX
import com.music.laya.data.model.LikeStatus
import com.music.laya.data.model.SearchFilter
import com.music.laya.data.model.SearchResult
import com.music.laya.data.model.Song
import com.music.laya.data.model.artworkAt
import com.music.laya.data.model.isPersonalUpload
import com.music.laya.data.settings.AppSettings
import com.music.laya.data.sources.SourceRegistry
import com.music.laya.data.spotify.SpotifyAccount
import kotlinx.coroutines.Job
import kotlinx.coroutines.MainScope
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.launch
import platform.Foundation.NSString
import platform.Foundation.stringByRemovingPercentEncoding

/**
 * Swift's half of the home-screen widgets (WidgetHostImpl): writes what they draw to the App Group the WidgetKit
 * extension reads, fetching the covers first, and reloads them. Android's MediaWidgetSnapshot + LikedWidgetSongs.
 */
interface WidgetHost {
    fun publish(
        mediaId: String?,
        title: String,
        artist: String,
        artworkUrl: String?,
        isPlaying: Boolean,
        hasPrevious: Boolean,
        hasNext: Boolean,
        isLiked: Boolean,
        canLike: Boolean,
        shuffleEnabled: Boolean,
    )

    /** The first few Liked Music tracks (empty when signed out), as parallel lists. */
    fun publishLiked(ids: List<String>, titles: List<String>, artworkUrls: List<String>)
}

/** What the widgets show of the playing track: the fields of Android's MediaWidgetSnapshot. */
private data class WidgetState(
    val mediaId: String?,
    val title: String,
    val artist: String,
    val artworkUrl: String?,
    val isPlaying: Boolean,
    val hasPrevious: Boolean,
    val hasNext: Boolean,
    val isLiked: Boolean,
    val canLike: Boolean,
    val shuffleEnabled: Boolean,
)

private data class WidgetPlayback(val song: Song?, val playing: Boolean, val hasPrevious: Boolean, val hasNext: Boolean)

internal fun Song?.canUseRemoteHeart(canRate: Boolean, downloaded: Set<String>): Boolean =
    canRate && this != null && localUri == null && !isLocalFile && !IosDeviceAudio.isImported(videoId) &&
        videoId !in downloaded && !isPersonalUpload() && SourceRegistry.parseTrackKey(videoId) == null

/**
 * The widgets' way into the app. Their buttons (an App Intent run in this process) and links (laya://widget/…) arrive
 * here as commands — toggle, next, previous, like, shuffle, open, play:<videoId> — and wait until the player screen,
 * which runs them, exists: an intent can start the app before any UI does.
 */
object IosWidgets {
    var host: WidgetHost? = null

    /** The Swift audio engine, handed over at launch, so a widget tap can build the player with no UI. */
    var engine: AudioEngine? = null

    /** The commands that need no UI, run straight on the shared player when none is up. */
    private val headless = setOf("toggle", "next", "previous", "shuffle")

    private val scope = MainScope()
    private var playbackObserver: Job? = null

    internal fun observePlayback(player: IosPlayer) {
        if (playbackObserver?.isActive == true) return
        playbackObserver = scope.launch {
            val playback = widgetSnapshots {
                WidgetPlayback(player.song, player.isPlaying || player.isLoading, player.hasPrevious, player.hasNext)
            }
            val canRate = combine(IosAuth.signedIn, SpotifyAccount.connected, AppSettings.spotifyLikeSync) { signedIn, connected, sync ->
                signedIn || (connected && sync)
            }
            combine(playback, LikeState.overrides, canRate, AppSettings.shuffleEnabled, IosDownloads.savedIds) { state, likes, allowed, shuffle, downloaded ->
                val song = state.song
                WidgetState(
                    song?.videoId, song?.title.orEmpty(), song?.artist.orEmpty(),
                    song?.artworkAt(HEADER_ART_PX) ?: song?.thumbnailUrl,
                    state.playing, state.hasPrevious, state.hasNext,
                    song != null && likes[song.videoId] == LikeStatus.LIKE,
                    song.canUseRemoteHeart(allowed, downloaded),
                    shuffle,
                )
            }.distinctUntilChanged().collect(::publish)
        }
    }

    private fun observedPlayer(engine: AudioEngine): IosPlayer =
        IosPlayer.shared(engine).also(::observePlayback)

    private fun publish(s: WidgetState) {
        host?.publish(
            s.mediaId, s.title, s.artist, s.artworkUrl, s.isPlaying, s.hasPrevious, s.hasNext, s.isLiked, s.canLike, s.shuffleEnabled,
        )
    }

    private val queue = Channel<String>(Channel.UNLIMITED)
    internal val commands: Flow<String> = queue.receiveAsFlow()

    /** Whether something is collecting [commands]: the app's player is up and will act now. */
    var ready = false
        internal set

    /** Queues [command]; true when it runs now, false when it waits for the app's UI to start. */
    fun perform(command: String): Boolean {
        // The Live Activity's Cancel, run at once: the app is in the background then, listening.
        if (command == "recognize_cancel") {
            com.music.laya.data.recognition.MusicRecognizer.cancel()
            return true
        }
        if (command == "toggle" && (if (ready) IosPlayer.instance?.song == null else engine == null)) return true
        val requestedPlaying = when (command) {
            "transport_play" -> true
            "transport_pause" -> false
            else -> null
        }
        // An AudioPlaybackIntent tap with the app's UI gone: iOS launched this process in the background and
        // refuses to bring any UI up (continue-in-foreground from a widget is denied, NSCocoaErrorDomain 3072),
        // so transport commands run headless on the shared player, which restores its queue in init.
        val e = engine
        if (requestedPlaying != null && e == null) return true
        if (e != null && (requestedPlaying != null || (!ready && command in headless))) {
            platform.darwin.dispatch_async(platform.darwin.dispatch_get_main_queue()) {
                if (IosPlayer.instance == null && IosPlayerStore.load() == null) return@dispatch_async
                val p = observedPlayer(e)
                if (p.song == null) return@dispatch_async
                if (requestedPlaying != null) {
                    if (!requestedPlaying || (!p.isPlaying && !p.isLoading)) p.setPlaying(requestedPlaying)
                    return@dispatch_async
                }
                when (command) {
                    "toggle" -> p.togglePlayPause()
                    "next" -> p.next()
                    "previous" -> p.previous()
                    "shuffle" -> p.setShuffle(!AppSettings.shuffleEnabled.value)
                }
            }
            return true
        }
        queue.trySend(command)
        return ready
    }

    /**
     * Siri and Shortcuts' Play (#25), run on the shared player whether or not the UI is up. A blank [query] carries
     * on with what was playing; otherwise the best song match plays, AutoPlay after it. [done] says whether
     * something is playing now, so a run that played nothing is reported as failed rather than done.
     */
    fun playRequest(query: String?, done: (Boolean) -> Unit) {
        val e = engine ?: return done(false)
        scope.launch {
            val player = observedPlayer(e)
            val words = query?.trim().orEmpty()
            if (words.isEmpty()) {
                if (player.song == null) return@launch done(false)
                if (!player.isPlaying) player.togglePlayPause()
                return@launch done(true)
            }
            val song = YtMusicRepository.search(words, SearchFilter.SONGS).getOrNull()
                ?.filterIsInstance<SearchResult.Track>()?.firstOrNull()?.song
                ?: return@launch done(false)
            player.play(listOf(song), 0)
            done(true)
        }
    }

    /** laya://widget/open and laya://widget/play?v=<id>; false for any other link. */
    fun handleUrl(url: String): Boolean {
        val scheme = platform.Foundation.NSBundle.mainBundle.objectForInfoDictionaryKey("LayaURLScheme") as? String ?: "laya"
        val prefix = "$scheme://widget/"
        if (!url.startsWith(prefix)) return false
        val rest = url.removePrefix(prefix)
        when {
            rest.startsWith("play") -> rest.substringAfter("v=", "").substringBefore('&').takeIf { it.isNotEmpty() }
                ?.let { perform("play:" + it.percentDecoded()) }
            // The Live Activity: back to the page, without starting another listen.
            rest.startsWith("recognize_open") -> perform("recognize_open")
            rest.startsWith("recognize") -> perform("recognize")
            else -> perform("open")
        }
        return true
    }

    @Suppress("CAST_NEVER_SUCCEEDS") // a Kotlin String is an NSString on Apple targets
    private fun String.percentDecoded(): String = (this as NSString).stringByRemovingPercentEncoding ?: this
}
