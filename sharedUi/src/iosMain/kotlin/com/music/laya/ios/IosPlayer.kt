package com.music.laya.ios

import com.music.laya.data.SongInfoRepository
import com.music.laya.data.model.isPersonalUpload
import com.music.laya.data.model.personalUploadVideoType
import com.music.laya.data.settings.MusicVideoChoice
import com.music.laya.data.aifilter.AiSongs
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import com.music.laya.data.LosslessMissReason
import com.music.laya.data.LosslessOutcomes
import com.music.laya.data.MonotonicClock
import com.music.laya.data.NerdStats
import com.music.laya.data.TelemetryProvenance
import com.music.laya.data.TrackLog
import com.music.laya.data.canvas.CanvasRepository
import com.music.laya.data.canvas.SpotifyCanvas
import com.music.laya.data.stats.ListeningRecorder
import com.music.laya.platform.currentTimeMillis
import io.ktor.http.Url
import com.music.laya.data.listentogether.PartyTrack
import com.music.laya.data.listentogether.ListenTogether
import com.music.laya.playback.toQueueSong
import com.music.laya.data.YtMusicRepository
import com.music.laya.data.innertube.PlaybackTracker
import com.music.laya.data.innertube.PlayerClient
import com.music.laya.data.innertube.StreamResolver
import com.music.laya.data.innertube.Innertube
import com.music.laya.data.innertube.UploadedTracks
import com.music.laya.data.model.QueueEntryIdentity
import com.music.laya.data.model.QueueTier
import com.music.laya.data.model.Song
import com.music.laya.data.model.durationMillis
import com.music.laya.data.model.entryIdentityAt
import com.music.laya.playback.AutoMixVisualFeed
import com.music.laya.playback.AutoplayRepeatPolicy
import com.music.laya.data.model.artworkAt
import com.music.laya.data.settings.AppSettings
import com.music.laya.data.settings.IosCustomization
import com.music.laya.data.settings.IosPlaybackMode
import com.music.laya.data.settings.AudioQuality
import com.music.laya.data.settings.SmartAnalysis
import com.music.laya.data.settings.TrackAnalysisState
import com.music.laya.data.settings.TransitionWindow
import com.music.laya.playback.smart.AnalysisSource
import com.music.laya.playback.smart.AutomixAnalyzer
import com.music.laya.playback.smart.CrossfadeMode
import com.music.laya.playback.smart.TrackAnalysis
import com.music.laya.playback.smart.TransitionTrackInfo
import com.music.laya.playback.smart.planTransition
import com.music.laya.data.sources.LosslessSource
import com.music.laya.data.sources.SourceKind
import com.music.laya.data.sources.SourceRegistry
import com.music.laya.data.sources.PlaybackFailures
import com.music.laya.data.sources.SourceResolver
import com.music.laya.data.sources.SourceStream
import com.music.laya.data.sources.StreamFormat
import com.music.laya.data.sources.StreamRequest
import com.music.laya.data.sources.TrackMatcher
import com.music.laya.playback.youtubeSeedFor
import com.music.laya.platform.ioDispatcher
import com.music.laya.playback.Karaoke
import com.music.laya.playback.karaoke.IosKaraoke
import com.music.laya.playback.karaoke.IosPcmStream
import com.music.laya.playback.karaoke.KaraokeStems
import com.music.laya.playback.PlaybackPosition
import com.music.laya.playback.EqLayout
import com.music.laya.data.settings.EqualizerMode
import com.music.laya.playback.QueueBuilder
import com.music.laya.playback.manualCurve
import com.music.laya.playback.toneCurve
import com.music.laya.playback.QueueEdits
import com.music.laya.playback.QueueTimeline
import com.music.laya.playback.QueueTimeline.asQueueEntry
import com.music.laya.ui.player.ExhaustedLookup
import com.music.laya.ui.player.InFlightNextPreparation
import com.music.laya.ui.player.NextPolicy
import com.music.laya.ui.player.QualitySwapDecision
import com.music.laya.ui.player.RepeatModes
import com.music.laya.ui.player.SharedPreparationLookup
import com.music.laya.ui.player.canKeepInFlightNextPreparation
import com.music.laya.ui.player.canReattachPreparedTrack
import com.music.laya.ui.player.evaluateQualitySwap
import com.music.laya.ui.player.handoffPlayerVersion
import com.music.laya.ui.player.isAllowedForPlayback
import com.music.laya.ui.player.pendingSwapStillAllowed
import com.music.laya.ui.player.preparedSourcesStillValid
import com.music.laya.ui.player.VersionPlaybackMode
import kotlin.concurrent.Volatile
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.isActive
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.cinterop.addressOf
import kotlinx.cinterop.usePinned
import com.music.laya.playback.karaoke.KaraokeNative
import kotlinx.coroutines.delay
import kotlinx.coroutines.selects.select
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.yield
import platform.Foundation.NSDate
import platform.Foundation.NSNotificationCenter
import platform.Foundation.NSOperationQueue
import platform.Foundation.NSProcessInfo
import platform.Foundation.NSUUID
import com.music.laya.data.sources.SourceConfig
import com.music.laya.sharedui.resources.Res
import com.music.laya.sharedui.resources.cant_cast_track
import com.music.laya.sharedui.resources.couldnt_play_song
import com.music.laya.sharedui.resources.no_better_copy
import com.music.laya.sharedui.resources.switch_to_youtube_failed

/** A real YouTube video ID: the only kind an upload has (an addon's track key is not one). */
private val UPLOAD_ID = Regex("[A-Za-z0-9_-]{11}")

private fun Song.withDownloadedUploadMarker(): Song =
    if (!isPersonalUpload() && IosPlayerStore.isDownloadedUpload(videoId)) copy(videoType = personalUploadVideoType(true)) else this

/** Android's rule: googlevideo in bounded ranges (it throttles one long read), any other host in one open request. */
private fun chunkBytesFor(url: String) = PlayerClient.rangeBytesFor(url)

/** Retries of one broken track before it is left paused for the listener; reset by a different track or a quiet minute. */
private const val MAX_RECOVERIES = 3

private const val AUTOPLAY_LOOKUP_TIMEOUT_MS = 6_000L
// Music radio can spend 12 seconds checking the recommendations for AI-generated songs.
private const val MUSIC_AUTOPLAY_LOOKUP_TIMEOUT_MS = 20_000L
private const val AUTOPLAY_RETRY_DELAY_MS = 2_000L

/** How long a source ranked above YouTube gets before a track starts on YouTube regardless (Android's SUBSTITUTE_TIMEOUT_MS). */
private const val SUBSTITUTE_TIMEOUT_MS = 20_000L
/** How long the first background lossless lookup in [open] may continue after YouTube starts, avoiding mid-flight abort and duplicate second-look retries. */
private const val FIRST_SUBSTITUTE_TIMEOUT_MS = 35_000L
/** How long a failed track waits for another source to find it before YouTube is asked instead. */
private const val OTHER_SOURCE_TIMEOUT_MS = 8_000L
/** Minimum gap before retrying the same queue item locally after a loopback HLS socket drop (-1004). */
private const val LOOPBACK_RETRY_COOLDOWN_MS = 15_000L
/** Android's UPGRADE_MIN_REMAINING_MS: an upgrade this close to the end is not worth the swap. */
private const val UPGRADE_MIN_REMAINING_MS = 20_000L
/**
 * How far ahead of a transition the next track is resolved under Direct Source Stream. Android's gate uses 25 s, but
 * here the lookup (up to [SUBSTITUTE_TIMEOUT_MS]) and YouTube's answer come first, and the engine wants the next item
 * 45 s ahead to buffer it; started 25 s out, the next track landed after the end and the join became a gap. No audio
 * is fetched earlier because of this: the engine still builds the item only when it is near.
 */
private const val DIRECT_WINDOW_MS = 75_000L
/** Android's DirectSourceGate.LOOKUP_TIMEOUT_MS: how long a start waits on the sources before YouTube. */
private const val DIRECT_LOOKUP_TIMEOUT_MS = 15_000L
private const val DIRECT_MISS_KEPT_MS = 30 * 60_000L

/** Android's DEFAULT_SMART_FALLBACK_SECONDS: the fade a pair gets before it is analysed, when the slider says Off. */
private const val DEFAULT_SMART_FALLBACK_SECONDS = 6.0
/** How far ahead of an Automix blend its artwork pair is armed, for the incoming cover's decode. */
private const val AUTOMIX_VISUAL_ARM_LEAD_SEC = 8.0

/** Tracks kept queued on the receiver after the playing one (Android CastPlayback.AHEAD), so it moves on alone with the phone asleep. */
private const val CAST_AHEAD = 3

private data class UpgradeAnswer(val stream: SourceStream?, val exhaustedLookup: ExhaustedLookup? = null)

/** [direct] when what it lands on is Direct Source Stream's answer (see [Opened.direct]). */
private class PendingUpgrade(val job: Job, val direct: Boolean = false, val await: suspend () -> UpgradeAnswer) {
    constructor(stream: Deferred<SourceStream?>, direct: Boolean = false) : this(stream, direct, { UpgradeAnswer(stream.await()) })
}

/** What [IosPlayer.open] hands the engine, and what the source said about it. */
private class Opened(
    val url: String,
    val headers: Map<String, String>,
    val mime: String,
    val length: Long,
    val sourceName: String,
    val format: StreamFormat? = null,
    /** A better copy that may still arrive (a lossless search that outlasted the quick answer). */
    val pending: PendingUpgrade? = null,
    val pendingSources: List<SourceConfig>? = null,
    val pendingQuality: AudioQuality? = null,
    /** The source config that served it, when it is not YouTube: what a playback failure rules out next time. */
    val configId: String? = null,
    val fileDurationMs: Long = 0,
    /** The source serving it, so the second look ([SourceResolver.upgradeFor]) doesn't ask it again. */
    val sourceConfigId: String? = null,
    /** Direct Source Stream's answer: its first failure may only be its link (see onError). Started on, it gets no second look. */
    val direct: Boolean = false,
    /** True only for local downloaded or imported device files, never remote sources. */
    val localFile: Boolean = false,
    /** Snapshot of a clean exhaustive miss, so the playback-start second look is not repeated unchanged. */
    val exhaustedLookup: ExhaustedLookup? = null,
    val sourceTrackId: String? = null,
) {
    var losslessLookup: LosslessOutcomes.Track? = null

    fun withUrl(newUrl: String): Opened = Opened(
        url = newUrl,
        headers = headers,
        mime = mime,
        length = length,
        sourceName = sourceName,
        format = format,
        pending = pending,
        pendingSources = pendingSources,
        pendingQuality = pendingQuality,
        configId = configId,
        fileDurationMs = fileDurationMs,
        sourceConfigId = sourceConfigId,
        direct = direct,
        localFile = localFile,
        exhaustedLookup = exhaustedLookup,
        sourceTrackId = sourceTrackId,
    )

    fun withExhaustedLookup(lookup: ExhaustedLookup): Opened = Opened(
        url = url,
        headers = headers,
        mime = mime,
        length = length,
        sourceName = sourceName,
        format = format,
        pending = pending,
        pendingSources = pendingSources,
        pendingQuality = pendingQuality,
        configId = configId,
        fileDurationMs = fileDurationMs,
        sourceConfigId = sourceConfigId,
        direct = direct,
        localFile = localFile,
        exhaustedLookup = lookup,
        sourceTrackId = sourceTrackId,
    )
}

private class KaraokeSource(
    val url: String,
    val headers: Map<String, String>,
    val mime: String,
    val length: Long,
    val rendition: Long,
)

/**
 * Queue + transport state driving the Swift [AudioEngine]. Swift holds the listener weakly, so
 * whoever composes this must `remember` it.
 */
class IosPlayer(private val engine: AudioEngine, private val scope: CoroutineScope) : AudioEngineListener {
    companion object {
        internal var instance: IosPlayer? = null
            private set

        /**
         * The process's one player. A widget's AudioPlaybackIntent can start the app in the background, where
         * iOS refuses to bring up any UI (continue-in-foreground from a widget is denied), so the player must
         * be buildable with none: it restores its persisted queue in init, and the UI adopts the same instance
         * when it later starts. Its scope is the process's, not a composition's, for the same reason.
         */
        fun shared(engine: AudioEngine): IosPlayer =
            instance ?: IosPlayer(engine, CoroutineScope(SupervisorJob() + Dispatchers.Main)).also { instance = it }

        /** What [videoId] was last opened from, for the lyrics share video to cut the song from. */
        internal fun shareStream(videoId: String): IosShareStream? =
            instance?.streams?.get(videoId)?.let { IosShareStream(it.url, it.headers, it.mime, it.length, chunkBytesFor(it.url)) }
    }

    var queue by mutableStateOf(emptyList<Song>()); private set
    var index by mutableStateOf(-1); private set
    var isPlaying by mutableStateOf(false); private set
    var isLoading by mutableStateOf(false); private set
    var durationMs by mutableStateOf(0L); private set
    val position = PlaybackPosition()
    internal val playbackLog = IosPlaybackLog(engine)
    private val nowPlayingArtworkSong = MutableStateFlow<Song?>(null)
    /** The track playing comes from a source ranked above YouTube (the player menu offers "Revert to original"). */
    var playingFromSource by mutableStateOf(false); private set
    /** A hand-asked "Upgrade quality" lookup is running (the menu row waits). */
    var upgrading by mutableStateOf(false); private set

    val song: Song? get() = queue.getOrNull(index)
    val hasNext get() = manualNext() >= 0 || mixContinuation != null
    val hasPrevious get() = index > 0

    /** Sleep timer, as Android's SleepTimer: a minutes preset (null = off) or "pause when this track ends". */
    var sleepMinutes by mutableStateOf<Int?>(null); private set
    var sleepAfterTrack by mutableStateOf(false); private set
    /** When a minutes timer fires, in NSDate seconds (Android's SleepTimer.deadline), for the menu's m:ss countdown. */
    var sleepDeadline by mutableStateOf<Double?>(null); private set
    private var sleepJob: Job? = null

    fun startSleep(minutes: Int) {
        cancelSleep()
        sleepMinutes = minutes
        sleepDeadline = NSDate().timeIntervalSinceReferenceDate + minutes * 60.0
        sleepJob = scope.launch {
            delay(minutes * 60_000L)
            cancelSleep()
            dropPendingStart()
            pauseOut()
        }
    }
    fun startSleepAfterTrack() { cancelSleep(); sleepAfterTrack = true; syncTransition() }
    fun cancelSleep() { sleepJob?.cancel(); sleepJob = null; sleepMinutes = null; sleepDeadline = null; sleepAfterTrack = false; syncTransition() }

    private var startJob: Job? = null
    private var nextJob: Job? = null
    private var upgradeJob: Job? = null
    private var autoplayJob: Job? = null
    private var autoplayEndJob: Job? = null
    private var repeatAutoplayStash = emptyList<Song>()
    private var repeatAutoplayStashSeed: String? = null
    private var mixContinuation: String? = null
    private var mixPageJob: Job? = null
    private val loadedMixTokens = mutableSetOf<String>()
    private var preloaded = -1
    /** Tracks whose current stream came from a source above YouTube, so a failure can fall back once. */
    private val offSite = mutableSetOf<String>()
    /** What failed for the queue entry that started last. */
    private val entryFailures = EntryFailures()
    private val recoveryBudget = RecoveryBudget(MAX_RECOVERIES)
    private val lastSeek = LastSeek()
    private val slowStarts = mutableListOf<Opened>()
    private var patientSlowStart = false
    /** Sources that never started the current track, waiting for another source to play it (see onProgress). */
    private var unproven: Pair<String, Set<String>>? = null
    /** What [resolveInto] last handed the engine for each track, so Karaoke can decode the same bytes. */
    private val streams = mutableMapOf<String, KaraokeSource>()
    /** Entry ids of the upcoming tracks as they were before Shuffle, so turning it off can restore them. */
    private var preShuffle = emptyList<String?>()
    /** Set while a restored track sits paused and unloaded; the first play loads it and seeks here. */
    private var pendingMs: Long? = null
    /** The queue entry playback gave up on (see [giveUp]), until something starts. */
    private var gaveUpEntry: String? = null
    /** Nothing but the listener's own Play starts the current track again. */
    internal val awaitsListener: Boolean
        get() = IosPlaybackStartPolicy.awaitsListener(gaveUpEntry, song?.let(::versionEntryKey), pendingMs != null)
    private var lastSavedAt = 0L
    private val party = IosPartySync(scope, this)

    /**
     * Drops upcoming radio/AutoPlay songs known to be AI-generated, when the filter is on: the ones
     * whose lookup was still in flight when [YtMusicRepository.radio] handed them over. The
     * listener's own picks stay. True when the queue changed (and [queueChanged] has run for it).
     */
    private fun dropAiAutoplay(flagged: Set<String>): Boolean {
        if (!AiSongs.hide.value || flagged.isEmpty() || locked()) return false
        val kept = queue.filterIndexed { i, s -> i <= index || !(s.fromAutoplay && s.videoId in flagged) }
        if (kept.size == queue.size) return false
        queue = kept
        queueChanged()
        return true
    }

    init {
        scope.launch {
            AppSettings.autoplayQueueSize.collect { size ->
                if (!ListenTogether.state.value.inParty) {
                    autoplayJob?.cancel()
                    autoplayJob = null
                    var remaining = size
                    val kept = queue.filterIndexed { i, track ->
                        i <= index || !track.fromAutoplay || remaining-- > 0
                    }
                    if (kept.size != queue.size) {
                        queue = kept
                        IosPlayerStore.saveQueue(queue, index)
                        announce()
                        preResolveNext()
                    }
                    topUpAutoplay(allowQueued = true)
                }
            }
        }
        if (engine.supportsNowPlayingCanvas()) scope.launch {
            val settings = combine(
                AppSettings.animatedCanvas, AppSettings.canvasOverCellular,
                AppSettings.meteredConnection, AppSettings.prioritizeSpotifyCanvas, AppSettings.spotifySpdcToken,
            ) { enabled, cellular, metered, preferSpotify, token ->
                Triple(enabled && (metered != true || cellular), preferSpotify, token)
            }
            combine(nowPlayingArtworkSong, settings, ::Pair).collectLatest { (song, policy) ->
                if (song == null) return@collectLatest
                val (allowed, _, spotifyToken) = policy
                // Imported files have no catalogue identity or a verified clip to show on the lock screen.
                if (!allowed || song.isLocalFile || song.isPersonalUpload() || IosDeviceAudio.isImported(song.videoId)) {
                    engine.setNowPlayingCanvas(song.videoId, null)
                    return@collectLatest
                }
                val canvas = CanvasRepository.cached(song) ?: CanvasRepository.canvasFor(song)
                val remote = listOfNotNull(canvas?.url, canvas?.fallbackUrl)
                    .firstOrNull { !it.substringBefore('?').endsWith(".m3u8", ignoreCase = true) }
                    ?: if (canvas != null && spotifyToken.isNotBlank()) {
                        SpotifyCanvas.search(song.title, song.artist, song.albumName)
                            ?.takeIf { it.matches(song.title, song.artist, song.albumName) }?.url
                    } else null
                kotlinx.coroutines.currentCoroutineContext().ensureActive()
                engine.setNowPlayingCanvas(song.videoId, remote)
            }
        }
        engine.setListener(this)
        // Broker expiry disables the source before recording its reverification marker.
        scope.launch(Dispatchers.Main) {
            combine(
                SourceRegistry.configs,
                AppSettings.audioQualityWifi,
                AppSettings.audioQualityCellular,
                AppSettings.meteredConnection,
                AppSettings.streamCeilingOverride,
            ) { configs, _, _, _, _ -> configs to AppSettings.effectiveAudioQuality }
                .distinctUntilChanged()
                .collect { onSourcePolicyChanged() }
        }
        scope.launch { combine(AiSongs.hide, AiSongs.flagged) { _, flagged -> flagged }.collect { dropAiAutoplay(it) } }
        IosCast.player = this
        IosMusicVideo.player = this
        IosScrobbler.attach(scope)
        SongInfoRepository.localFiles = { IosLocalMusic.songInfo(it) }
        scope.launch { snapshotFlow { song?.takeIf { isPlaying } }.collect { SongInfoRepository.playing(it) } }
        IosVolume.level.value = localVolume()
        IosVolume.setter = ::setLocalVolume
        // "In-app volume" on or off, or its level moved: the engine plays at it, and the bar shows it.
        scope.launch {
            combine(AppSettings.independentVolume, AppSettings.appVolume) { _, _ -> AppSettings.appGain() }.collect {
                engine.setAppVolume(it)
                if (!IosCast.active) IosVolume.level.value = localVolume()
            }
        }
        IosPlayerStore.load()?.let { s ->
            queue = s.songs; index = s.index; pendingMs = s.positionMs; durationMs = s.durationMs
            position.report(s.positionMs)
            if (!isAutoplayPausedByRepeat() || !updateAutoplayQueue(::stashAutoplayTracks)) announce()
        }
        scope.launch {
            AppSettings.keepAutoplayInRepeatOne.drop(1).collect { keep ->
                if (AppSettings.repeatMode.value != RepeatModes.ONE) return@collect
                if (!ListenTogether.state.value.inParty) {
                    updateAutoplayQueue {
                        if (keep) restoreAutoplayTracks() else stashAutoplayTracks()
                    }
                }
                if (keep) topUpAutoplay(allowQueued = true) else pauseAutoplayForRepeat()
            }
        }
        // Same moments Android saves: leaving the foreground (the progress cadence covers the rest).
        listOf("UIApplicationWillResignActiveNotification", "UIApplicationDidEnterBackgroundNotification").forEach {
            NSNotificationCenter.defaultCenter.addObserverForName(it, null, NSOperationQueue.mainQueue) { _ -> saveState() }
        }
        party.start()
        scope.launch { AppSettings.spatialAudio.collect { IosDsp.setSpatial(it) } }
        scope.launch { AppSettings.playbackSpeed.collect { engine.setSpeed(it) } }
        scope.launch {
            combine(AppSettings.crossfadeSeconds, AppSettings.smartFadeEnabled, AppSettings.repeatMode, ListenTogether.state.map { it.inParty }) { _, _, _, _ -> }
                .collect { syncTransition() }
        }
        scope.launch { combine(AppSettings.reverbEnabled, AppSettings.reverb) { on, r -> on to r }.collect { (on, r) -> IosDsp.setReverb(on, r) } }
        scope.launch { combine(Karaoke.enabled, Karaoke.level) { on, l -> on to l }.collect { (on, l) -> IosDsp.setKaraoke(on, l) } }
        scope.launch { combine(Karaoke.enabled, Karaoke.warm) { on, warm -> on || warm }.distinctUntilChanged().collect { bindKaraoke() } }
        scope.launch {
            combine(AppSettings.reverbEnabled, Karaoke.enabled, AppSettings.spatialAudio, AppSettings.skipSilence) { r, k, sp, s -> (r || k || sp) to s }
                .distinctUntilChanged().collect { (dsp, silence) -> engine.setEffects(dsp, silence) }
        }
        scope.launch {
            combine(
                AppSettings.equalizerEnabled, AppSettings.equalizerMode, AppSettings.equalizerBands,
                AppSettings.equalizerToneX, AppSettings.equalizerToneY, AppSettings.equalizerFocused,
                AppSettings.equalizerBalance,
            ) { it }.collect { v ->
                val c = when (v[1] as EqualizerMode) {
                    EqualizerMode.DYNAMIC -> toneCurve(v[3] as Int, v[4] as Int, v[5] as Boolean)
                    EqualizerMode.MANUAL -> manualCurve(@Suppress("UNCHECKED_CAST") (v[2] as List<Float>))
                }
                val on = v[0] as Boolean
                // Off = a flat curve, so the filters glide out instead of clicking.
                engine.setEqualizer(
                    if (on) c.gainsDb.toList() else List(EqLayout.SLOTS) { 0f }, c.qs.toList(),
                    if (on) c.preampDb else 0f, if (on) v[6] as Float else 0f,
                )
            }
        }
    }

    /**
     * Tells the engine whether the queued track is joined by a crossfade, under Android's CrossfadeController rules:
     * never in a party (each member would start the next song at its own moment), on Cast, on repeat-one (a track
     * fading into itself), or with the sleep timer due at this track's end (the pause would land mid-fade).
     * A skip or a seek is never a fade: they restart or cancel the engine's.
     */
    private fun syncTransition() {
        val off = IosCast.active || ListenTogether.state.value.inParty || sleepAfterTrack || autoNext() == index
        when {
            off -> noTransition()
            AppSettings.smartFadeEnabled.value -> automix(position.positionMs)
            else -> {
                AppSettings.smartTransitionWindow.value = null // Automix's seek-bar marker goes with it (CrossfadeController)
                // Android's classic crossfade: the shared renderer at its defaults (equal power, nothing filtered).
                val fadeMs = AppSettings.crossfadeSeconds.value * 1000L
                val next = queue.getOrNull(autoNext())
                IosTransition.setPlan(
                    if (fadeMs <= 0) null else IosTransitionPlan(
                        source = null, cueSec = 0.0, inRate = 1.0, outRate = 1.0, beatMs = 0, startMs = -1, fadeMs = fadeMs,
                        outAnalysis = TrackAnalysis(), inAnalysis = TrackAnalysis(), inDurationSec = next?.let(::secondsOf) ?: 0.0,
                    ),
                )
                engine.setTransition(-1, fadeMs, 0, 1f, 1f)
                transitionAtMs = if (fadeMs > 0 && durationMs > 0) durationMs - fadeMs else -1
            }
        }
    }

    private fun noTransition() {
        if (IosTransition.live == null) cancelAutoMixVisual()
        AppSettings.smartTransitionWindow.value = null
        IosTransition.setPlan(null)
        engine.setTransition(-1, 0, 0, 1f, 1f)
        transitionAtMs = -1
    }

    /** Where the queued track's fade is due to start in this one (ms), or -1 for none: Direct Source's window counts to it. */
    private var transitionAtMs = -1L

    // ---- Automix (Android's CrossfadeController.considerSmartTransition; the blend itself is rendered by IosTransition) ----

    private val analyzer = AutomixAnalyzer(scope, ::chunkBytesFor)
    private var lastVerdict = ""

    private fun source(s: Song) = streams[s.videoId]?.let { AnalysisSource(it.url, it.headers, it.mime, it.length) }

    /** "3:45" / "1:02:03" as seconds, or 0 when the row states none. */
    private fun secondsOf(s: Song) = s.durationText?.split(':')?.mapNotNull { it.trim().toIntOrNull() }
        ?.fold(0) { acc, part -> acc * 60 + part }?.toDouble() ?: 0.0

    /**
     * Asks for the analysis of the playing and the next track (a no-op once measured), publishes the stats line's
     * state, and hands the engine the planner's window for this pair. The decode, the DSP and the beat model all run
     * on the analyzer's worker; this only reads what they have finished.
     */
    private fun automix(positionMs: Long) {
        val cur = song ?: return
        val next = queue.getOrNull(autoNext())
        // A restored queue not started yet has its saved length but nothing loaded: no plan, no "analysed" in nerd stats.
        if (pendingMs != null) return
        val dur = durationMs.takeIf { it > 0 } ?: return
        // A video's own audio only; one switched to its audio release mixes as music.
        if (next == null || cur.isVideo || next.isVideo) {
            AppSettings.smartTransitionWindow.value = null
            noTransition()
            return
        }
        source(cur)?.let { analyzer.request(cur.videoId, it, dur / 1000.0) }
        source(next)?.let { analyzer.request(next.videoId, it, secondsOf(next)) }
        val state = SmartAnalysis(analyzer.stateOf(cur.videoId), analyzer.stateOf(next.videoId))
        if (AppSettings.smartAnalysis.value != state) AppSettings.smartAnalysis.value = state

        val a = analyzer.analysisFor(cur.videoId)
        val b = analyzer.analysisFor(next.videoId)
        val plan = planTransition(
            analysis = a,
            nextAnalysis = b,
            currentTrack = TransitionTrackInfo(cur.videoId, dur, cur.title, cur.artist),
            nextTrack = TransitionTrackInfo(next.videoId, (secondsOf(next) * 1000).toLong(), next.title, next.artist),
            currentTime = positionMs / 1000.0,
            duration = dur / 1000.0,
            fadeSeconds = AppSettings.crossfadeSeconds.value.takeIf { it > 0 }?.toDouble() ?: DEFAULT_SMART_FALLBACK_SECONDS,
            mode = CrossfadeMode.SMART,
            advanced = true,
        )
        val verdict = "${plan.reason}|${plan.transitionStyle}|start=${plan.transitionStart}|fade=${plan.fadeMs}|cue=${plan.incomingCueTime}" +
            "|rate=${plan.incomingPlaybackRate}/${plan.outgoingPlaybackRate}|blocked=${plan.blocked}|bpm=${a.bpm}/${b.bpm}"
        if (verdict != lastVerdict) { lastVerdict = verdict; println("Automix plan ${cur.videoId}->${next.videoId}: $verdict") }

        val measured = setOf(TrackAnalysisState.ANALYSED, TrackAnalysisState.REFINING)
        AppSettings.smartTransitionWindow.value = if (!plan.blocked && plan.markerVisible && state.current in measured && state.next in measured) {
            TransitionWindow((plan.transitionStart * 1000.0 / dur).toFloat().coerceIn(0f, 1f), (plan.transitionEnd * 1000.0 / dur).toFloat().coerceIn(0f, 1f))
        } else null
        if (plan.blocked || plan.fadeMs <= 0) return noTransition()
        IosTransition.setPlan(
            IosTransitionPlan(
                source = plan, cueSec = plan.incomingCueTime, inRate = plan.incomingPlaybackRate, outRate = plan.outgoingPlaybackRate,
                beatMs = (plan.beatSeconds * 1000).toLong(), startMs = (plan.transitionStart * 1000).toLong(), fadeMs = plan.fadeMs,
                outAnalysis = a, inAnalysis = b, inDurationSec = secondsOf(next),
            ),
        )
        transitionAtMs = (plan.transitionStart * 1000).toLong()
        engine.setTransition(
            (plan.transitionStart * 1000).toLong(), plan.fadeMs, (plan.incomingCueTime * 1000).toLong(),
            plan.incomingPlaybackRate.toFloat(), plan.outgoingPlaybackRate.toFloat(),
        )
        armAutoMixVisual(autoNext(), plan.transitionStart, positionMs)
    }

    /**
     * Arms the artwork's AutoMix pair a few seconds ahead of the blend, so the incoming cover can be decoded before
     * the reveal (Android arms it with the standby player). Never while a blend runs: after its handoff this is the
     * next pair being planned, and the one on screen is still dissolving.
     */
    private fun armAutoMixVisual(nextIndex: Int, startSec: Double, positionMs: Long) {
        if (IosTransition.live != null) return
        val armed = AutoMixVisualFeed.pending(IosTransition.visualGeneration)
        if (armed != null) {
            if (armed.outgoing.identity == queue.entryIdentityAt(index) && armed.incoming.identity == queue.entryIdentityAt(nextIndex)) return
            cancelAutoMixVisual()
        }
        if (positionMs / 1000.0 < startSec - AUTOMIX_VISUAL_ARM_LEAD_SEC) return
        IosTransition.visualGeneration = AutoMixVisualFeed.arm(queue, index, nextIndex)
    }

    private fun cancelAutoMixVisual() {
        AutoMixVisualFeed.cancel(IosTransition.visualGeneration)
        IosTransition.visualGeneration = null
    }

    /** A host that holds the controls takes them from every listener: the call does nothing. */
    private fun locked() = ListenTogether.state.value.controlsLocked

    /** A user action: refused while locked, and told to the party once done. */
    private inline fun intent(block: () -> Unit) {
        if (locked()) return
        block()
        party.onLocalIntent()
    }

    private fun playbackRequest() = IosPlaybackRequest(NSUUID().UUIDString, NSProcessInfo.processInfo.systemUptime)

    fun play(songs: List<Song>, startIndex: Int, continuation: String? = null) = intent {
        val request = playbackRequest()
        resetMix(continuation.takeUnless { ListenTogether.state.value.inParty })
        autoplayJob?.cancel()
        clearAutoplayStash()
        val entries = songs.map { it.withDownloadedUploadMarker().asQueueEntry(QueueTier.CONTEXT) }
        if (AppSettings.shuffleEnabled.value) {
            queue = QueueTimeline.shuffledStartingOrder(entries, startIndex)
            start(0, request = request)
        } else {
            queue = entries
            start(startIndex, request = request)
        }
    }

    /** Where Next goes: the following track, wrapping to the top under Repeat all. */
    private fun manualNext() = when {
        index + 1 < queue.size -> index + 1
        mixContinuation != null -> -1
        AppSettings.repeatMode.value == RepeatModes.ALL && queue.isNotEmpty() -> 0
        else -> -1
    }

    /** Where playback goes by itself: the same track under Repeat one. */
    private fun autoNext() = if (AppSettings.repeatMode.value == RepeatModes.ONE) index else manualNext()

    fun next() = intent {
        val request = playbackRequest()
        if (manualNext() < 0 && continueMix { manualNext().takeIf { it >= 0 }?.let { start(it, request = request) } }) return@intent
        manualNext().takeIf { it >= 0 }?.let { start(it, request = request, promote = true) }
    }
    fun previous() = intent { if (hasPrevious) start(index - 1) else rawSeek(0) }
    fun jumpTo(i: Int) = intent { if (i in queue.indices) start(i) }
    /**
     * Stalled, buffering, starting or waiting for AutoPlay count as playing: the press that means Pause pauses them.
     * A cast load the receiver has not answered goes by what it was asked to do.
     */
    fun togglePlayPause() = setPlaying(
        !(castPlaybackIntent
            ?: (isPlaying || isLoading || startJob?.isActive == true || autoplayEndJob?.isActive == true)),
    )
    fun setPlaying(play: Boolean) {
        val rejoins = play && ListenTogether.state.value.let {
            it.inParty && IosPlaybackStartPolicy.rejoinsParty(
                awaitsListener, it.playback.isPlaying, it.playback.track?.videoId, song?.videoId,
            )
        }
        if (play) gaveUpEntry = null
        if (party.handleLockedPlayPause(play)) return
        val at = pendingMs
        if (rejoins && at != null) {
            start(index, ListenTogether.partyPositionMs() ?: at)
            // As back from a pause of this device's own, which is not published: its lag would seek everyone back,
            // and a second failure would pause them.
            party.onSystemPause()
            party.onLocalIntent()
            return
        }
        if (castPlaybackIntent != null) {
            updateCastLoadPlay(play)
            if (!play) pauseOut()
        } else if (!play) {
            if (cancelAutoplayWait()) finishAtQueueEnd()
            cancelAutoMixVisual()
            dropPendingStart()
            pauseOut()
        } else if (at != null) start(index, at, recovering = at > 0L && currentTrackSounded) else resumeOut()
        party.onLocalIntent()
    }

    /**
     * A start not yet sounding (a cold start, a fallback source, a retry's wait, an item the engine is still
     * building) is dropped rather than left to sound after the pause; Play starts it again from here.
     */
    private fun dropPendingStart() {
        if (IosCast.active || (startJob?.isActive != true && startupRequest == null)) return
        val at = pendingMs ?: position.positionMs
        startJob?.cancel()
        startJob = null
        versionJob?.cancel()
        versionJob = null
        engine.stop()
        isPlaying = false
        isLoading = false
        handing = false
        startupRequest = null
        pendingMs = at
        unproven = null // what a later Play plays from says nothing of this attempt's failures
        saveState()
        announce()
    }

    /** Whether Play has something to start: a loaded deck is checked by the engine itself. */
    override fun canResumePlayback() = song != null && (
        (IosCast.active && (IosCast.native?.currentMediaId() != null || castLoading != null)) ||
            pendingMs != null || isLoading || handing || startJob?.isActive == true ||
            autoplayEndJob?.isActive == true || ListenTogether.state.value.inParty
        )

    private fun saveState() { if (song != null) IosPlayerStore.saveState(pendingMs ?: position.positionMs, durationMs) }

    fun seekTo(ms: Long) = intent { rawSeek(ms) }

    private fun rawSeek(ms: Long) {
        recoveryBudget.progress(null)
        val request = playbackRequest()
        song?.let { TrackLog.d("Laya", "iosPlayback id=${request.id} event=seekRequested targetMs=$ms", about = it.videoId) }
        song?.let { playbackLog.event(it.videoId, "seek requested fromMs=${position.positionMs} toMs=$ms") }
        cancelAutoMixVisual()
        song?.let { lastSeek.record(versionEntryKey(it), ms) }
        if (pendingMs != null) { pendingMs = ms; position.seeks++; position.report(ms); return }
        if (IosCast.active) { castSeekAt = NSDate().timeIntervalSinceReferenceDate; IosCast.native?.seekTo(ms) } else
        engine.seekTo(ms, request)
        position.seeks++
        position.report(ms)
    }

    fun playNext(song: Song) = enqueue(listOf(song), next = true)
    fun addToQueue(song: Song) = enqueue(listOf(song), next = false)
    /** A whole release, kept in its own order. */
    fun playNext(songs: List<Song>) = enqueue(songs, next = true)
    fun addToQueue(songs: List<Song>) = enqueue(songs, next = false)

    private fun enqueue(songs: List<Song>, next: Boolean) = intent {
        if (songs.isEmpty()) return@intent
        // Songs picked from the player or the queue carry their row's id, and asQueueEntry would keep it.
        val added = songs.map { it.copy(queueEntryId = null) }
        if (queue.isEmpty()) return@intent play(added, 0)
        val at = QueueTimeline.findUserQueueInsertionIndex(queue, index, next)
        queue = queue.toMutableList().apply { addAll(at, added.map { it.withDownloadedUploadMarker().asQueueEntry(QueueTier.USER_QUEUE) }) }
        queueChanged()
    }

    private var dismissalGeneration = 0
    private var removal by mutableStateOf<com.music.laya.playback.QueueBatchRemoval?>(null)
    val canUndoRemoval: Boolean get() = removal?.canUndo(queue, index) == true

    fun removeUpcoming(ids: Set<String>) = intent {
        val change = com.music.laya.playback.QueueBatchRemoval.create(queue, index, ids) ?: return@intent
        queue = change.after
        removal = change
        queueChanged()
    }

    fun undoRemoval() = intent {
        val undo = removal ?: return@intent
        if (!canUndoRemoval) { removal = null; return@intent }
        queue = undo.before
        index = queue.indexOfFirst { it.queueEntryId == undo.currentId }
        removal = null
        queueChanged()
    }

    fun stopAndDismiss() = intent {
        dismissalGeneration++
        startupRequest = null
        clearPreparations()
        nextGeneration++
        castReconcileJob?.cancel(); castLoading = null; castLoadSubmitted = false
        versionJob?.cancel(); versionJob = null
        versionSwitching = false; upgrading = false; playingFromSource = false; handing = false
        startJob?.cancel(); cancelNextJob(); upgradeJob?.cancel(); autoplayJob?.cancel()
        cancelAutoplayWait()
        clearAutoplayStash()
        resetMix()
        playingOpened = null; pendingSwap = null; pendingVersionRevert = null; refusedAutoVersionEntries.clear()
        queuedOpened = null; versionOpened.clear(); offSite.clear(); streams.clear()
        entryFailures.clear()
        unproven = null
        loopbackRetryFor = null; loopbackRetryAtMs = 0L
        cancelSleep()
        IosMusicVideo.stopAndDismiss()
        if (IosCast.active) IosCast.native?.pause()
        engine.stop()
        ListeningRecorder.onStopped()
        PlaybackTracker.onTrackChanged(trackedSec); trackedSec = 0
        queue = emptyList(); index = -1; preloaded = -1; pendingMs = null
        isPlaying = false; isLoading = false; durationMs = 0; currentTrackSounded = false; position.report(0)
        removal = null
        Karaoke.trackChanged(null)
        IosPlayerStore.clear()
        nowPlayingArtworkSong.value = null
        engine.dismissNowPlaying()
    }

    fun removeAt(i: Int) = intent {
        if (i !in queue.indices || i == index) return@intent
        queue = queue.toMutableList().apply { removeAt(i) }
        if (i < index) index--
        queueChanged()
    }

    private class Removal(val token: Long, val before: List<Song>, val removed: List<Int>)
    private var lastRemoval: Removal? = null
    private var removalTokens = 0L

    /** The queue screen's removal: rows by identity, one Undo token for the lot. Null when nothing went. */
    fun removeEntries(entries: List<QueueEntryIdentity>): Long? {
        var token: Long? = null
        intent {
            val before = queue
            val indices = QueueEdits.resolve(before, entries, QueueEdits.songKey).filter { it != index }
            if (indices.isEmpty()) return@intent
            val (kept, at) = QueueEdits.remove(before, index, indices)
            queue = kept
            index = at
            token = ++removalTokens
            lastRemoval = Removal(removalTokens, before, indices)
            queueChanged()
        }
        return token
    }

    /** Puts back what [removeEntries] answered [token] for, unless the queue has moved on too far. */
    fun undoRemoval(token: Long): Boolean {
        val removal = lastRemoval?.takeIf { it.token == token } ?: return false
        lastRemoval = null
        var done = false
        intent {
            val (restored, at) = QueueEdits.restore(removal.before, removal.removed, queue, index, QueueEdits.sameSong)
                ?: return@intent
            queue = restored
            index = at
            done = true
            queueChanged()
        }
        return done
    }

    /** A swipe into Next in queue: its head or tail, per the swipe setting. */
    fun moveToUserQueue(entry: QueueEntryIdentity): Boolean {
        var done = false
        intent {
            val from = QueueEdits.resolve(queue, listOf(entry), QueueEdits.songKey).singleOrNull() ?: return@intent
            val (moved, at) = QueueEdits.moveToUserQueue(queue, index, from, AppSettings.swipeToPlayNext.value) ?: return@intent
            queue = moved
            index = at
            done = true
            queueChanged()
        }
        return done
    }

    fun move(from: Int, to: Int) = intent {
        if (from !in queue.indices || to !in queue.indices || from == to) return@intent
        queue = queue.toMutableList().apply { add(to, removeAt(from)) }
        index = when {
            from == index -> to
            from < index && to >= index -> index - 1
            from > index && to <= index -> index + 1
            else -> index
        }
        queueChanged()
    }

    /** Clear drops the listener's own queued tracks; the album / playlist and AutoPlay stay. */
    fun clearUserQueue() = intent {
        val drop = QueueTimeline.upcomingUserQueueIndices(queue.map { it.queueTier }, index).toSet()
        if (drop.isEmpty()) return@intent
        queue = queue.filterIndexed { i, _ -> i !in drop }
        queueChanged()
    }

    /** Shuffle as an edit to the upcoming queue (same rules as Android's QueueShuffle): your queue stays pinned first. */
    fun setShuffle(on: Boolean) = intent {
        AppSettings.setShuffleEnabled(on)
        if (index !in queue.indices) return@intent
        val head = queue.take(index + 1)
        val upcoming = queue.drop(index + 1)
        val stashed = repeatAutoplayStash
        val tiers = upcoming.map { it.queueTier }
        val order = if (on) {
            preShuffle = (upcoming + stashed).map { it.queueEntryId }
            repeatAutoplayStash = QueueTimeline.shuffledUpcomingOrder(stashed.map { it.queueTier }).map(stashed::get)
            QueueTimeline.shuffledUpcomingOrder(tiers)
        } else {
            val at = preShuffle.withIndex().associate { (i, id) -> id to i }
            repeatAutoplayStash = stashed.sortedBy { at[it.queueEntryId] ?: Int.MAX_VALUE }
            preShuffle = emptyList()
            QueueTimeline.sectionedOrder(upcoming.indices.sortedBy { at[upcoming[it].queueEntryId] ?: Int.MAX_VALUE }, tiers)
        }
        queue = head + order.map { upcoming[it] }
        queueChanged()
    }

    fun cycleRepeat() {
        val previous = AppSettings.repeatMode.value
        val next = when (previous) {
            RepeatModes.OFF -> RepeatModes.ALL
            RepeatModes.ALL -> RepeatModes.ONE
            else -> RepeatModes.OFF
        }
        val pausesAutoplay = isAutoplayPausedByRepeat(next)
        val resumesAutoplay = !pausesAutoplay && isAutoplayPausedByRepeat(previous)
        updateAutoplayQueue {
            AppSettings.setRepeatMode(next)
            when {
                pausesAutoplay -> stashAutoplayTracks()
                resumesAutoplay -> restoreAutoplayTracks()
                else -> false
            }
        }
        if (pausesAutoplay) pauseAutoplayForRepeat()
        if (resumesAutoplay) topUpAutoplay(allowQueued = true)
    }

    private inline fun updateAutoplayQueue(update: () -> Boolean): Boolean {
        val previousRepeat = AppSettings.repeatMode.value
        val previousNext = autoNext()
        val previousEntry = queue.getOrNull(previousNext)
        val changed = update()
        val repeatChanged = AppSettings.repeatMode.value != previousRepeat
        if (changed) IosPlayerStore.saveQueue(queue, index)
        if (changed || repeatChanged) announce()
        if (song == null) return changed
        if (IosCast.active) {
            if (changed || repeatChanged) castReconcile()
            return changed
        }
        val next = autoNext()
        if (next == previousNext && queue.getOrNull(next) == previousEntry) return changed

        cancelNextJob()
        // AVQueuePlayer can advance on its own before onEnded sees the new mode.
        // Remove the old successor now, even if it is on the other deck.
        preloaded = -1
        clearPreparations()
        queuedOpened = null
        engine.clearNext(cancelTransition = true)
        if (pendingMs == null && !handing && autoplayEndJob == null) preResolveNext()
        return changed
    }

    private fun usesRegularYouTube(song: Song): Boolean =
        song.isRegularYouTube || IosCustomization.playbackMode.value.usesRegularYouTube

    internal fun allowsAddons(song: Song): Boolean =
        !song.isLocalFile && (!usesRegularYouTube(song) ||
            IosCustomization.playbackMode.value == IosPlaybackMode.REGULAR_YOUTUBE_WITH_ADDONS)

    private fun addonSources() = SourceRegistry.activeForPlayback()
        .takeWhile { it.kind != SourceKind.YOUTUBE }
        .filter { it.kind.canServeLossless }

    internal fun canSubstitute(song: Song): Boolean =
        allowsAddons(song) && !song.isVideo && !IosDeviceAudio.isImported(song.videoId) &&
            !song.isPersonalUpload() &&
            if (usesRegularYouTube(song)) addonSources().isNotEmpty() else SourceResolver.canSubstituteForYouTube()

    private var lastSourcePolicy: Pair<List<SourceConfig>, AudioQuality> =
        SourceRegistry.configs.value to AppSettings.effectiveAudioQuality

    private fun onSourcePolicyChanged() {
        val current = SourceRegistry.configs.value to AppSettings.effectiveAudioQuality
        if (current == lastSourcePolicy) return
        lastSourcePolicy = current
        directLookups.clear()
        directMissed.clear()
        if (pendingSwap != null && !canCommitSourceSwap()) {
            engine.cancelPendingSwap()
        }
        if (song == null) return
        if (IosCast.active) {
            cancelNextJob()
            IosCast.native?.trimAhead(0)
            return castReconcile()
        }
        val candidates = buildList {
            queuedPreparations.values.forEach(::add)
            queuedNext?.let(::add)
            preparedNext?.let(::add)
        }.distinct()
        if (candidates.any { !it.policy.allowsPreparation(nextPolicy(it.song), it.song, it.opened) }) {
            clearPreparations()
            queuedOpened = null
            preloaded = -1
            engine.clearNext(cancelTransition = true)
            if (pendingMs == null && !handing) preResolveNext()
        } else if ((candidates.isEmpty() || nextJob?.isActive == true) && pendingMs == null && !handing && autoNext() >= 0) {
            preResolveNext()
        }
    }

    fun reorderSources(orderedIds: List<String>) {
        val previous = SourceRegistry.configs.value
        SourceRegistry.reorderAddons(orderedIds)
        if (previous == SourceRegistry.configs.value) return
        onSourcePolicyChanged()
    }

    fun setPlaybackMode(mode: IosPlaybackMode) {
        if (IosCustomization.playbackMode.value == mode) return
        IosCustomization.setPlaybackMode(mode)
        val current = song ?: return
        val at = pendingMs ?: position.positionMs
        val resume = isPlaying || isLoading
        dismissalGeneration++
        startJob?.cancel()
        cancelNextJob()
        upgradeJob?.cancel()
        autoplayJob?.cancel()
        cancelAutoplayWait()
        castReconcileJob?.cancel()
        versionJob?.cancel(); versionJob = null
        versionSwitching = false
        playingFromSource = false
        playingOpened = null
        pendingSwap = null
        pendingVersionRevert = null
        refusedAutoVersionEntries.clear()
        clearPreparations()
        queuedOpened = null
        versionOpened.clear()
        streams.clear()
        offSite.clear()
        entryFailures.clear()
        unproven = null
        gaveUpEntry = null
        preloaded = -1
        PlaybackTracker.onTrackChanged(trackedSec)
        trackedSec = 0
        IosMusicVideo.stopAndDismiss()
        engine.stop()
        isPlaying = false
        isLoading = false
        handing = false
        currentTrackSounded = false
        pendingMs = at
        if (IosCast.active) {
            IosCast.native?.pause()
            IosCast.native?.trimAhead(0)
            castLoad(current, at, play = resume, reuseQueued = false)
        } else if (resume) {
            start(index, at)
        }
    }

    fun toggleAutoplay() {
        val party = ListenTogether.state.value
        val currentlyEnabled = if (party.inParty) party.playback.autoplayEnabled else AppSettings.autoplay.value
        val decision = AutoplayRepeatPolicy.resolveToggle(
            currentlyEnabled, AppSettings.repeatMode.value, AppSettings.keepAutoplayInRepeatOne.value,
        )
        if (!party.inParty) AppSettings.setAutoplay(decision.autoplayEnabled)
        updateAutoplayQueue {
            if (decision.clearRepeat) AppSettings.setRepeatMode(RepeatModes.OFF)
            when {
                !decision.autoplayEnabled -> {
                    clearAutoplayStash()
                    dropUpcomingAutoplayTracks().isNotEmpty()
                }
                decision.clearRepeat -> restoreAutoplayTracks()
                else -> false
            }
        }
        if (!decision.autoplayEnabled && cancelAutoplayLoading()) finishAtQueueEnd()
        if (party.inParty && currentlyEnabled != decision.autoplayEnabled) {
            ListenTogether.setAutoplay(decision.autoplayEnabled)
        } else if (decision.autoplayEnabled) {
            topUpAutoplay(allowQueued = decision.clearRepeat)
        }
    }

    // ---- Listen Together: the party's writes to the engine, which are never intents ----

    internal fun partyPause() {
        if (castPlaybackIntent != null) updateCastLoadPlay(false)
        dropPendingStart()
        pauseOut()
    }
    internal fun partyResume() {
        if (awaitsListener) return
        if (castPlaybackIntent != null) updateCastLoadPlay(true)
        else if (pendingMs != null) start(index, pendingMs ?: 0) else resumeOut()
    }
    internal fun partySeek(ms: Long) { if (!awaitsListener) rawSeek(ms) }

    /** Puts the party's running order on this device and starts the track at [at]. */
    internal fun partyLoad(tracks: List<PartyTrack>, at: Int) {
        resetMix()
        clearAutoplayStash()
        queue = tracks.map { it.toQueueSong().let { s -> s.asQueueEntry(s.queueTier) } }
        start(at)
    }

    // The handoff carries running order; its shuffle flag can be a placeholder.
    internal fun connectLoad(tracks: List<PartyTrack>, at: Int, positionMs: Long, play: Boolean): String {
        require(at in tracks.indices)
        val entries = tracks.map { it.toQueueSong().let { s -> s.asQueueEntry(s.queueTier) } }
        val entryId = requireNotNull(entries[at].queueEntryId)
        val fromMs = positionMs.coerceAtLeast(0)
        if (!play) stopAndDismiss()
        resetMix()
        clearAutoplayStash()
        preShuffle = emptyList()
        connectCastFailedEntry = null
        if (play) {
            start(at, fromMs, connectQueue = entries)
        } else {
            queue = entries
            index = at
            pendingMs = fromMs
            durationMs = tracks[at].durationMs ?: 0L
            position.seeks++
            position.report(fromMs)
            IosPlayerStore.saveQueue(queue, index)
            saveState()
            if (IosCast.active) castLoad(entries[at], fromMs, play = false, connect = true)
            announce()
        }
        return entryId
    }

    internal val connectIsPlaying: Boolean
        get() = transportPlaying

    internal fun connectLoadFailed(entryId: String, play: Boolean): Boolean =
        connectCastFailedEntry == entryId || (play && !isLoading && !isPlaying && pendingMs != null)

    internal fun connectPause(entryId: String) {
        if (song?.queueEntryId != entryId || ListenTogether.state.value.inParty) return
        if (IosCast.active) {
            startJob?.cancel()
            startJob = null
            castReconcileJob?.cancel()
            castLoading = null
            castLoadSubmitted = false
            castLoadPlay = false
            handing = false
            startupRequest = null
            pendingMs = position.positionMs
            isLoading = false
            isPlaying = false
            publishCastPlayback()
        }
        setPlaying(false)
    }

    /** Replaces what follows the playing track with the party's, keeping the entries already here. */
    internal fun partyUpcoming(tracks: List<PartyTrack>) {
        val head = queue.take(index + 1)
        val have = queue.drop(index + 1)
        if (have.map { it.videoId to (it.queueTier == QueueTier.AUTOPLAY) } == tracks.map { it.videoId to it.fromAutoplay }) return
        clearAutoplayStash()
        val reuse = have.groupBy { it.videoId }.mapValues { it.value.toMutableList() }
        queue = head + tracks.map { t ->
            reuse[t.videoId]?.takeIf { it.isNotEmpty() }?.removeAt(0)
                ?.let { it.copy(queueTier = if (t.fromAutoplay) QueueTier.AUTOPLAY else QueueTier.USER_QUEUE) }
                ?: t.toQueueSong().let { s -> s.asQueueEntry(s.queueTier) }
        }
        IosPlayerStore.saveQueue(queue, index)
        announce()
        preResolveNext()
    }

    private fun queueChanged() {
        if (dropAiAutoplay(AiSongs.flagged.value)) return
        AiSongs.request(queue.drop(index + 1).filter { it.fromAutoplay }.map { it.videoId })
        IosPlayerStore.saveQueue(queue, index)
        announce()
        preResolveNext()
        topUpAutoplay()
    }

    private fun resetMix(token: String? = null) {
        mixPageJob?.cancel()
        mixPageJob = null
        loadedMixTokens.clear()
        mixContinuation = token
    }

    /** Radio continuations belong to the playing queue, even when regular AutoPlay is off. */
    private fun loadMixPage(): Job? {
        val token = mixContinuation ?: return null
        mixPageJob?.takeIf { it.isActive }?.let { return it }
        val seed = song ?: return null
        return scope.launch {
            val page = withContext(ioDispatcher) { YtMusicRepository.moreSongs(token).getOrNull() }
            val known = queue.mapTo(HashSet()) { it.videoId }
            val added = page?.songs.orEmpty().filter { known.add(it.videoId) }
            loadedMixTokens += token
            mixContinuation = page?.continuation?.takeIf { added.isNotEmpty() && it !in loadedMixTokens }
            queue = queue + added.map {
                it.copy(
                    playbackSource = seed.playbackSource,
                    playbackSourceId = seed.playbackSourceId,
                    playbackSourceType = seed.playbackSourceType,
                ).asQueueEntry(QueueTier.CONTEXT)
            }
            IosPlayerStore.saveQueue(queue, index)
            announce()
            if (IosCast.active) castReconcile() else preResolveNext()
        }.also { mixPageJob = it }
    }

    /** If the queue reached the boundary before prefetch finished, advance after that same request. */
    private fun continueMix(advance: () -> Unit): Boolean {
        val entry = song?.queueEntryId ?: return false
        val job = loadMixPage() ?: return false
        scope.launch {
            job.join()
            if (!job.isCancelled && song?.queueEntryId == entry) {
                advance()
                party.onLocalIntent()
            }
        }
        return true
    }

    private fun isAutoplayPausedByRepeat(
        repeatMode: Int = AppSettings.repeatMode.value,
        keepInRepeatOne: Boolean = AppSettings.keepAutoplayInRepeatOne.value,
    ): Boolean = AutoplayRepeatPolicy.isPausedByRepeat(repeatMode, keepInRepeatOne)

    private fun cancelAutoplayLoading(): Boolean {
        autoplayJob?.cancel()
        autoplayJob = null
        return cancelAutoplayWait()
    }

    private fun pauseAutoplayForRepeat() {
        if (!cancelAutoplayLoading()) return
        if (ListenTogether.state.value.inParty) finishAtQueueEnd() else advanceAfterTrackEnd()
    }

    private fun dropUpcomingAutoplayTracks(): List<Song> {
        if (ListenTogether.state.value.inParty) return emptyList()
        val dropped = queue.drop(index + 1).filter { it.fromAutoplay }
        if (dropped.isNotEmpty()) queue = queue.filterIndexed { i, track -> i <= index || !track.fromAutoplay }
        return dropped
    }

    private fun stashAutoplayTracks(): Boolean {
        if (repeatAutoplayStash.isNotEmpty()) return false
        val seed = song?.videoId ?: return false
        val dropped = dropUpcomingAutoplayTracks()
        if (dropped.isEmpty()) return false
        repeatAutoplayStash = dropped
        repeatAutoplayStashSeed = seed
        return true
    }

    private fun restoreAutoplayTracks(): Boolean {
        val stashed = repeatAutoplayStash
        val seed = repeatAutoplayStashSeed
        clearAutoplayStash()
        if (stashed.isEmpty() || ListenTogether.state.value.inParty || !AppSettings.autoplay.value || song?.videoId != seed) return false
        val room = AppSettings.autoplayQueueSize.value - queue.drop(index + 1).count { it.fromAutoplay }
        if (room <= 0) return false
        val present = queue.mapTo(mutableSetOf()) { it.videoId }
        val flagged = if (AiSongs.hide.value) AiSongs.flagged.value else emptySet()
        val restored = stashed.asSequence().filter { it.videoId !in flagged && present.add(it.videoId) }.take(room).toList()
        if (restored.isEmpty()) return false
        queue = queue + restored
        return true
    }

    private fun clearAutoplayStash() {
        repeatAutoplayStash = emptyList()
        repeatAutoplayStashSeed = null
    }

    private fun autoplayQueueLimit(party: ListenTogether.State): Int =
        if (party.inParty) AppSettings.DEFAULT_AUTOPLAY_QUEUE_SIZE else AppSettings.autoplayQueueSize.value

    private fun canTopUpAutoplay(seed: Song, allowQueued: Boolean = false): Boolean {
        if (seed.queueEntryId != song?.queueEntryId || seed.isLocalFile || IosDeviceAudio.isImported(seed.videoId) ||
            isAutoplayPausedByRepeat()
        ) return false
        val inParty = ListenTogether.state.value
        val upcoming = queue.drop(index + 1)
        if (upcoming.isNotEmpty() && (!allowQueued || upcoming.any { !it.fromAutoplay } ||
                upcoming.size >= autoplayQueueLimit(inParty))
        ) return false
        // Only the elected member supplies recommendations to a party.
        return if (inParty.inParty) {
            inParty.playback.autoplayEnabled && inParty.you?.memberId == partyAutoplaySupplier(inParty)
        } else mixContinuation == null && AppSettings.autoplay.value
    }

    /** Append recommendations while the last queued track plays, or when it ends with the list still empty. */
    private fun topUpAutoplay(allowQueued: Boolean = false): Job? {
        val seed = song ?: return null
        val inParty = ListenTogether.state.value
        if (mixContinuation != null && !inParty.inParty) {
            if (queue.lastIndex - index <= 1) loadMixPage()
            return null
        }
        if (!canTopUpAutoplay(seed, allowQueued)) return null
        val limit = autoplayQueueLimit(inParty)
        autoplayJob?.takeIf { it.isActive }?.let { return it }
        val regular = usesRegularYouTube(seed) && !inParty.inParty
        val directFirst = regular && IosNative.host?.savedProxyMode() != IosAppProxyMode.ListsOnly
        suspend fun recommendations(source: String, timeoutMs: Long, load: suspend (Song) -> List<Song>): List<Song> {
            val candidates = try {
                withTimeoutOrNull(timeoutMs) { load(seed) } ?: run {
                    TrackLog.w("Laya", "AutoPlay: $source recommendations timed out", about = seed.videoId)
                    emptyList()
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                TrackLog.w("Laya", "AutoPlay: $source recommendations failed (${failure::class.simpleName})", about = seed.videoId)
                emptyList()
            }
            val room = limit - queue.drop(index + 1).count { it.fromAutoplay }
            return QueueBuilder.extendAutoplay(queue, candidates, room, more = load)
        }
        suspend fun musicMix() = recommendations("YouTube Music", MUSIC_AUTOPLAY_LOOKUP_TIMEOUT_MS) {
            youtubeSeedFor(it)?.let { id -> YtMusicRepository.radio(id).getOrThrow() }.orEmpty()
        }
        suspend fun youtubeMix() = recommendations("YouTube", AUTOPLAY_LOOKUP_TIMEOUT_MS, IosRegularYouTube::autoplay)

        return scope.launch {
            repeat(2) { attempt ->
                if (!canTopUpAutoplay(seed, allowQueued)) return@launch
                val suggestions = when {
                    directFirst -> youtubeMix()
                    regular -> musicMix().ifEmpty { if (canTopUpAutoplay(seed, allowQueued)) youtubeMix() else emptyList() }
                    else -> musicMix()
                }
                if (!canTopUpAutoplay(seed, allowQueued)) return@launch
                val remaining = limit - queue.drop(index + 1).count { it.fromAutoplay }
                val extra = suggestions.filterNot { candidate ->
                    queue.any { QueueBuilder.isSameRecording(it, candidate, matchAlternateCredits = true) }
                }.take(remaining.coerceAtLeast(0))
                if (extra.isNotEmpty()) {
                    TrackLog.d("Laya", "AutoPlay: queued ${extra.size} recommendations", about = seed.videoId)
                    queue = queue + extra.map { it.asQueueEntry(QueueTier.AUTOPLAY) }
                    IosPlayerStore.saveQueue(queue, index)
                    announce()
                    // At the end the engine has no item to queue against; the waiter starts it as the current track.
                    if (autoplayEndJob?.isActive != true) preResolveNext()
                    party.onLocalIntent()
                    return@launch
                }
                TrackLog.d("Laya", "AutoPlay: no usable recommendations (attempt ${attempt + 1})", about = seed.videoId)
                if (attempt == 0) delay(AUTOPLAY_RETRY_DELAY_MS)
            }
        }.also { autoplayJob = it }
    }

    private fun cancelAutoplayWait(): Boolean {
        val job = autoplayEndJob ?: return false
        autoplayEndJob = null
        job.cancel()
        isLoading = false
        return true
    }

    private fun continueAutoplay(advance: () -> Unit): Boolean {
        if (ListenTogether.state.value.inParty) return false
        if (autoplayEndJob?.isActive == true) return true
        val seed = song ?: return false
        val job = topUpAutoplay() ?: return false
        TrackLog.d("Laya", "AutoPlay: waiting for recommendations at queue end", about = seed.videoId)
        isPlaying = false
        isLoading = true
        autoplayEndJob = scope.launch {
            job.join()
            autoplayEndJob = null
            isLoading = false
            if (song?.queueEntryId == seed.queueEntryId && !ListenTogether.state.value.inParty) {
                advance()
                party.onLocalIntent()
            }
        }
        return true
    }

    fun seekFraction(f: Float) { if (durationMs > 0) seekTo((f * durationMs).toLong()) }

    /** YouTube's own stream for [videoId], the only path before addons existed. */
    private suspend fun youtube(videoId: String, foreground: Boolean = true): Opened {
        val url = StreamResolver.resolve(videoId, foreground = foreground)
        val length = StreamResolver.parseContentLength(url)
        // googlevideo URLs carry the format as ?mime=audio%2Fmp4
        val mime = url.substringAfter("mime=", "audio%2Fmp4").substringBefore('&').replace("%2F", "/")
        val headers = StreamResolver.mediaHeadersFor(url)
        // Long audio can use HLS over the same file's byte ranges when it has a usable index.
        IosLongStream.hlsFor(videoId, url, headers, mime)?.let { hls ->
            return Opened(hls, emptyMap(), "application/vnd.apple.mpegurl", -1L, "YouTube")
        }
        return Opened(url, headers, mime, length ?: -1L, "YouTube")
    }

    private suspend fun regularYouTube(song: Song, foreground: Boolean = true): Opened {
        val mode = when (IosCustomization.playbackMode.value) {
            IosPlaybackMode.REGULAR_YOUTUBE -> " (YouTube-only mode)"
            IosPlaybackMode.REGULAR_YOUTUBE_WITH_ADDONS -> " (YouTube + addons mode)"
            IosPlaybackMode.YOUTUBE_MUSIC -> ""
        }
        TrackLog.d("Laya", "Regular YouTube: resolving$mode", about = song.videoId)
        // The account's own YouTube Music uploads are private: the guest www.youtube.com player answers "video
        // unavailable" whatever the region (#69). Only the signed-in, upload-hinted resolver can open them.
        if (song.isPersonalUpload()) {
            TrackLog.d("Laya", "Regular YouTube: own upload; asking the signed-in resolver", about = song.videoId)
            return youtube(song.videoId, foreground)
        }
        val audio = try {
            IosRegularYouTube.resolve(song, AppSettings.effectiveAudioQuality == AudioQuality.LOW)
        } catch (unavailable: StreamResolver.PermanentlyUnplayableException) {
            TrackLog.w("Laya", "Regular YouTube: ${unavailable.message}", about = song.videoId)
            val signedIn = !Innertube.cookie.isNullOrBlank()
            // In YouTube Music mode this track only took the guest path for being a regular YouTube result; the guest
            // player can be bot-challenged on a proxy IP, so try the ordinary signed-in resolver before guessing upload.
            if (signedIn && !IosCustomization.playbackMode.value.usesRegularYouTube) {
                try {
                    return youtube(song.videoId, foreground).also {
                        TrackLog.d("Laya", "Regular YouTube: playing via signed-in YouTube Music resolver", about = song.videoId)
                    }
                } catch (cancelled: kotlinx.coroutines.CancellationException) {
                    throw cancelled
                } catch (failure: Exception) {
                    TrackLog.w("Laya", "Regular YouTube: signed-in YouTube Music fallback failed (${failure::class.simpleName})", about = song.videoId)
                }
            }
            // Signed in, a refused video may be an upload the list it came from never flagged: ask once as one.
            if (signedIn && UPLOAD_ID.matches(song.videoId)) {
                UploadedTracks.mark(song.videoId)
                try {
                    return youtube(song.videoId, foreground).also {
                        TrackLog.d("Laya", "Regular YouTube: playing it as the account's own upload", about = song.videoId)
                    }
                } catch (cancelled: kotlinx.coroutines.CancellationException) {
                    UploadedTracks.forgetHint(song.videoId)
                    throw cancelled
                } catch (failure: Exception) {
                    UploadedTracks.forgetHint(song.videoId)
                    TrackLog.w("Laya", "Regular YouTube: not playable as an upload either (${failure::class.simpleName})", about = song.videoId)
                }
            }
            throw unavailable
        }
        val encoding = if (audio.mime == "video/mp4") "AAC in MP4" else "AAC at ${audio.kbps} kbps"
        TrackLog.d("Laya", "Regular YouTube: resolved $encoding (www.youtube.com player, ${audio.profile.clientName})", about = song.videoId)
        return Opened(
            audio.url, audio.headers, audio.mime, audio.length, "YouTube",
            format = StreamFormat(kbps = audio.kbps.takeIf { it > 0 }),
        )
    }

    private suspend fun youtubeFallback(song: Song): Opened {
        if (usesRegularYouTube(song)) return regularYouTube(song)
        val id = youtubeSeedFor(song) ?: error("no YouTube match for ${song.title}")
        return youtube(id)
    }

    private fun playbackMatchTarget(song: Song): TrackMatcher.Target {
        val target = TrackMatcher.targetOf(song)
        return if (usesRegularYouTube(song)) target.copy(artist = target.artist.removeSuffix(" - Topic")) else target
    }

    private suspend fun directAddonMatch(song: Song, patient: Boolean = false): SourceStream? {
        val target = playbackMatchTarget(song)
        if (target.title.isBlank() || target.isVideo) return null
        val skipped = PlaybackFailures.ruledOut(target)
        val sources = addonSources().filterNot { it.configId in skipped }
        if (sources.isEmpty()) return null
        val request = SourceResolver.requestForNow()
        return SourceResolver.bestAcross(
            sources, target, request, waitForAll = patient,
            strictLength = target.durationSec != null, requireSharedArtist = true, respectSourceOrder = true,
        ) { _, stream ->
            (request !is StreamRequest.Lossless || stream.format.isLossless == true || stream.format.isDolbyAtmos) &&
                (!IosCast.active || (stream.headers.isEmpty() && !IosLongStream.isLoopback(stream.url)))
        }?.second
    }

    private suspend fun tryDirectAddonMatch(song: Song, patient: Boolean = false): SourceStream? =
        try {
            var completed = false
            withTimeoutOrNull(SUBSTITUTE_TIMEOUT_MS) {
                directAddonMatch(song, patient).also { completed = true }
            }.also { if (!completed) LosslessOutcomes.currentLookup()?.overall(LosslessMissReason.TIMEOUT) }
        } catch (cancelled: kotlinx.coroutines.CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            TrackLog.w("Laya", "Regular YouTube addon lookup failed (${failure::class.simpleName})", about = song.videoId)
            null
        }

    /** A source's answer as the engine wants it. A YouTube answer goes back through [youtube] for its headers and length. */
    private suspend fun fromSource(
        stream: SourceStream,
        pending: Deferred<SourceStream?>? = null,
        pendingSources: List<SourceConfig>? = null,
        pendingQuality: AudioQuality? = null,
        direct: Boolean = false,
    ): Opened {
        val config = stream.sourceConfigId?.let(SourceRegistry::config)
        if (config?.kind == SourceKind.YOUTUBE && stream.matchedId != null) return youtube(stream.matchedId!!)
        return Opened(
            url = stream.url,
            headers = stream.headers,
            mime = mimeOf(stream),
            length = -1L, // the loader learns the size from the first Content-Range
            sourceName = config?.displayName ?: "Source",
            format = stream.format,
            pending = pending?.let { PendingUpgrade(it) },
            pendingSources = if (pending != null) pendingSources else null,
            pendingQuality = if (pending != null) pendingQuality else null,
            configId = stream.sourceConfigId,
            sourceConfigId = stream.sourceConfigId,
            direct = direct,
            sourceTrackId = stream.matchedId,
        )
    }

    /** The container AVPlayer should expect, from the codec the source stated or else the file extension. */
    private fun mimeOf(stream: SourceStream): String {
        val ext = stream.url.substringBefore('?').substringAfterLast('.', "").lowercase()
        return when (stream.format.codec ?: ext) {
            "flac" -> "audio/flac"
            "wav" -> "audio/wav"
            "aiff" -> "audio/aiff"
            "mp3" -> "audio/mpeg"
            "aac" -> if (ext == "aac") "audio/aac" else "audio/mp4" // bare ADTS vs AAC in MP4
            else -> "audio/mp4" // alac, m4a, mp4
        }
    }

    /** An explicit source row plays from its own source. Catalogue rows use the saved source priority. */
    private suspend fun open(
        song: Song, patient: Boolean, onFailure: suspend (LosslessOutcomes.Track) -> Unit = {},
    ): Opened {
        val outcome = SourceResolver.beginLosslessOutcome(
            song.videoId, playbackMatchTarget(song).takeIf { SourceRegistry.parseTrackKey(song.videoId) == null },
            speculative = true,
        )
        return try {
            withContext(outcome) { openStream(song, patient) }.also {
                if (it.losslessLookup == null) it.losslessLookup = outcome
            }
        } catch (failure: Throwable) {
            if (failure !is kotlinx.coroutines.CancellationException) onFailure(outcome)
            throw failure
        }
    }

    private suspend fun openStream(song: Song, patient: Boolean): Opened {
        val outcome = LosslessOutcomes.currentLookup() ?: LosslessOutcomes.track(null)
        if (song.isLocalFile) {
            val url = IosLocalMusic.fileUrl(song.videoId) ?: error("Local Music file is unavailable")
            val mime = when (url.substringAfterLast('.').lowercase()) {
                "flac" -> "audio/flac"; "wav" -> "audio/wav"; "aif", "aiff" -> "audio/aiff"
                "mp3" -> "audio/mpeg"; "aac" -> "audio/aac"; "caf" -> "audio/x-caf"
                else -> "audio/mp4"
            }
            return Opened(url, emptyMap(), mime, -1L, "On device", fileDurationMs = song.durationMillis(), localFile = true)
        }
        if (IosDeviceAudio.isImported(song.videoId)) {
            val url = IosNative.host?.deviceAudioFileUrl(song.videoId.removePrefix(DEVICE_AUDIO_TRACK_PREFIX))
                ?: error("Imported audio file is unavailable")
            return Opened(url, emptyMap(), "audio/*", -1L, "On device", fileDurationMs = song.durationMillis(), localFile = true)
        }
        val direct = usesRegularYouTube(song)
        // A downloaded copy always wins, in every playback mode: no lookup, no network (a bad file falls back to
        // the stream like any failed source).
        IosDownloads.fileUrl(song.videoId)?.let { url ->
            val mime = when (url.substringAfterLast('.')) {
                "flac" -> "audio/flac"; "wav" -> "audio/wav"; "aiff" -> "audio/aiff"; "mp3" -> "audio/mpeg"; "aac" -> "audio/aac"
                "mp4" -> "video/mp4"
                else -> "audio/mp4"
            }
            return Opened(url, emptyMap(), mime, -1L, "Downloaded", fileDurationMs = IosDownloads.streamDurationMs(song.videoId), localFile = true)
        }
        if (song.isPersonalUpload()) {
            TrackLog.d("Laya", "YouTube Music: resolving the account's upload", about = song.videoId)
            return youtube(song.videoId, foreground = !patient)
        }
        if (direct && !allowsAddons(song)) {
            outcome.overall(LosslessMissReason.DISABLED)
            return regularYouTube(song, foreground = !patient)
        }
        // Reverted by hand: YouTube's own audio, whatever the track was queued from, until "Upgrade quality".
        if (IosOriginalVersion.isPinned(song.videoId)) {
            if (direct) return regularYouTube(song, foreground = !patient)
            youtubeSeedFor(song)?.let { return youtube(it, foreground = !patient) }
        }
        val target = playbackMatchTarget(song)
        val sourceRow = SourceRegistry.parseTrackKey(song.videoId)
        sourceRow?.let { (configId, trackId) ->
            val explicit = song.queueTier != QueueTier.AUTOPLAY
            // This is the same picked-addon marker the shared resolver uses, including unlabelled rows (MIX_ANY).
            val mix = if (explicit && SourceRegistry.config(configId)?.kind == SourceKind.ADDON) {
                when (song.sourceQuality) {
                    null -> SourceResolver.MIX_ANY
                    "DOLBY" -> SourceResolver.MIX_ATMOS
                    else -> SourceResolver.MIX_STEREO
                }
            } else null
            val pendingSources = SourceRegistry.configs.value
            val pendingQuality = AppSettings.effectiveAudioQuality
            val late = CompletableDeferred<SourceStream?>()
            var handedLate = false
            try {
                val askedAt = com.music.laya.platform.currentTimeMillis()
                var completed = false
                val stream = withTimeoutOrNull(SUBSTITUTE_TIMEOUT_MS * 6) {
                    sourceRequest(patient) {
                        // The shared resolver's mix marker only exempts addons. An explicit catalogue ID is also a pick.
                        val picked = if (IosPlaybackStartPolicy.retryRecordedPick(explicit, mix, configId in PlaybackFailures.ruledOut(target))) {
                            val source = SourceRegistry.activeForPlayback().firstOrNull { it.configId == configId }
                            try {
                                source?.stream(trackId, SourceResolver.requestForNow())?.copy(sourceConfigId = configId)
                            } catch (cancelled: CancellationException) {
                                throw cancelled
                            } catch (_: Exception) {
                                null
                            }
                        } else null
                        if (picked != null) late.complete(null)
                        picked ?: SourceResolver.resolve(
                            configId, trackId, target, mix, late, allowYouTubeFallback = !direct, respectSourceOrder = true,
                        )
                    }.also { completed = true }
                }
                if (!completed) outcome.overall(LosslessMissReason.TIMEOUT)
                TrackLog.d(
                    "Laya",
                    "iOS resolve of '${song.title}' (${SourceRegistry.config(configId)?.displayName ?: configId}) took " +
                        "${com.music.laya.platform.currentTimeMillis() - askedAt}ms → ${stream?.format?.summary ?: "nothing"}",
                    about = song.videoId,
                )
                if (stream == null) {
                    if (direct) return regularYouTube(song, foreground = !patient)
                    error("No enabled source could serve ${song.title}")
                }
                val pendingLate = late.takeIf { !it.isCompleted }
                val opened = fromSource(stream, pendingLate, pendingSources, pendingQuality)
                handedLate = opened.pending?.job === late
                return opened
            } finally {
                if (!handedLate) late.cancel()
            }
        }
        if (!canSubstitute(song)) {
            outcome.overall(LosslessMissReason.DISABLED)
            return if (direct) regularYouTube(song, foreground = !patient) else youtube(song.videoId, foreground = !patient)
        }
        if (SourceResolver.skipsLongTrackSubstitution(target)) {
            TrackLog.d("Laya", "skipping lossless lookup for '${target.title}' (${target.durationSec}s > ${SourceResolver.MAX_SUBSTITUTE_DURATION_SEC}s)", about = song.videoId)
            return if (direct) regularYouTube(song, foreground = !patient) else youtube(song.videoId, foreground = !patient)
        }
        if (!direct && directActive()) {
            // Direct Source Stream (Android's DirectSourceGate): the sources are waited for and their answer plays
            // from the first note. YouTube only when nothing answered in time; a lookup still going swaps in later.
            return openDirect(song, target, patient)
        }
        if (direct) return openWithDirectAddons(song, patient)
        if (patient) {
            val sourcesSnapshot = SourceRegistry.configs.value
            val qualitySnapshot = AppSettings.effectiveAudioQuality
            val ruledOutSnapshot = PlaybackFailures.ruledOut(target)
            val answer = try {
                SourceResolver.prefetchSubstituteAnswer(target, patient = true, respectSourceOrder = true)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Throwable) {
                TrackLog.w("Laya", "Lossless prefetch failed (${failure::class.simpleName})", about = song.videoId)
                SourceResolver.PrefetchAnswer(null, exhausted = false)
            }
            answer.stream?.let { return fromSource(it) }
            val yt = youtube(song.videoId, foreground = false)
            val targetDuration = target.durationSec
            return if (answer.exhausted && targetDuration != null) {
                yt.withExhaustedLookup(ExhaustedLookup(sourcesSnapshot, qualitySnapshot, ruledOutSnapshot, targetDuration))
            } else {
                yt
            }
        }
        val sourcesSnapshot = SourceRegistry.configs.value
        val qualitySnapshot = AppSettings.effectiveAudioQuality
        val ruledOutSnapshot = PlaybackFailures.ruledOut(target)
        val late = CompletableDeferred<SourceStream?>()
        val lookupStartedAt = NSProcessInfo.processInfo.systemUptime
        val lookup = scope.async(ioDispatcher + outcome) {
            val answer = withTimeoutOrNull(FIRST_SUBSTITUTE_TIMEOUT_MS) {
                SourceResolver.substituteForYouTubeAnswer(target, late, respectSourceOrder = true)
            }
            if (answer == null) {
                TrackLog.d("Laya", "Lossless lookup timed out after ${FIRST_SUBSTITUTE_TIMEOUT_MS}ms", about = song.videoId)
                outcome.overall(LosslessMissReason.TIMEOUT)
            }
            val exhausted = target.durationSec?.takeIf { answer?.exhausted == true }?.let {
                ExhaustedLookup(sourcesSnapshot, qualitySnapshot, ruledOutSnapshot, it)
            }
            UpgradeAnswer(answer?.stream, exhausted)
        }
        var handedPending: Job? = null
        try {
            return coroutineScope {
                val fallback = async { runCatching { youtube(song.videoId) } }
                // First past the post. A YouTube answer that failed has not won anything,
                // and when YouTube fails we keep the original startup deadline instead of waiting in silence.
                val quick: SourceStream? = select {
                    lookup.onAwait { it.stream }
                    fallback.onAwait { r ->
                        if (r.isSuccess) {
                            null
                        } else {
                            val elapsedMs = ((NSProcessInfo.processInfo.systemUptime - lookupStartedAt) * 1000).toLong()
                            val remainingMs = (SUBSTITUTE_TIMEOUT_MS - elapsedMs).coerceAtLeast(0L)
                            if (remainingMs == 0L) null else withTimeoutOrNull(remainingMs) { lookup.await().stream }
                        }
                    }
                }
                if (quick != null) {
                    fallback.cancel()
                    val pendingLate = late.takeIf { !it.isCompleted }
                    val opened = fromSource(quick, pendingLate, sourcesSnapshot, qualitySnapshot)
                    handedPending = opened.pending?.job
                    return@coroutineScope opened
                }
                val onYouTube = fallback.await().getOrThrow()
                // The lookup is still looking (or missed): what it lands on later swaps in mid-song.
                if (lookup.isActive) {
                    lookup.invokeOnCompletion { late.cancel() }
                    handedPending = lookup
                    Opened(
                        onYouTube.url, onYouTube.headers, onYouTube.mime, onYouTube.length, onYouTube.sourceName,
                        pending = PendingUpgrade(lookup) { lookup.await() },
                        pendingSources = sourcesSnapshot, pendingQuality = qualitySnapshot,
                    )
                } else if (!lookup.isCancelled) {
                    lookup.await().exhaustedLookup?.let(onYouTube::withExhaustedLookup) ?: onYouTube
                } else {
                    onYouTube
                }
            }
        } finally {
            if (handedPending !== lookup) lookup.cancel()
            if (handedPending !== late && handedPending !== lookup) late.cancel()
        }
    }

    private suspend fun <T> sourceRequest(patient: Boolean, block: suspend () -> T): T =
        if (patient) SourceResolver.withBackgroundPriority(block) else block()

    private suspend fun openDirect(song: Song, target: TrackMatcher.Target, patient: Boolean): Opened {
        var retried = false
        while (true) {
            val (entry, pending) = directLookup(song, target, patient)
            var handedOff = false
            try {
                val found = withTimeoutOrNull(DIRECT_LOOKUP_TIMEOUT_MS) {
                    try { pending.await() } catch (cancelled: CancellationException) { throw cancelled } catch (_: Throwable) { null }
                }
                if (found == null && pending.isActive) entry.outcome.overall(LosslessMissReason.TIMEOUT)
                if (found != null && isDirectLookupStillValid(song, entry, found)) {
                    return fromSource(found, direct = true).also { it.losslessLookup = entry.outcome }
                }
                val stale = found != null || (!pending.isActive && !entry.isCurrent())
                if (stale) {
                    if (!retried && directActive()) {
                        retried = true
                        continue
                    }
                    return youtube(song.videoId, foreground = !patient)
                }
                val yt = youtube(song.videoId, foreground = !patient)
                if (!pending.isActive || !entry.isCurrent()) return yt.also { it.losslessLookup = entry.outcome }
                return Opened(
                    yt.url, yt.headers, yt.mime, yt.length, yt.sourceName,
                    pending = PendingUpgrade(pending, direct = true), pendingSources = entry.sources, pendingQuality = entry.quality,
                ).also { handedOff = true; it.losslessLookup = entry.outcome }
            } finally {
                if (!handedOff) pending.cancel()
            }
        }
    }

    private suspend fun openWithDirectAddons(song: Song, patient: Boolean): Opened {
        if (!canSubstitute(song) || SourceResolver.skipsLongTrackSubstitution(playbackMatchTarget(song))) {
            return regularYouTube(song, foreground = !patient)
        }
        if (patient || IosCast.active) {
            val match = sourceRequest(patient) { tryDirectAddonMatch(song, patient = true) }
            val opened = match?.let { fromSource(it) }
            if (opened != null && (!IosCast.active || opened.headers.isEmpty() && !IosLongStream.isLoopback(opened.url))) {
                return opened
            }
            return regularYouTube(song, foreground = !patient)
        }
        // The lookup may continue after the direct stream is handed to the player.
        val outcome = LosslessOutcomes.currentLookup() ?: LosslessOutcomes.track(null)
        val lookup = scope.async(ioDispatcher + outcome) { tryDirectAddonMatch(song) }
        var handedOff = false
        try {
            return coroutineScope {
                val fallback = async { runCatching { regularYouTube(song) } }
                val match = select {
                    lookup.onAwait { it }
                    fallback.onAwait { if (it.isSuccess) null else lookup.await() }
                }
                if (match != null) {
                    fallback.cancel()
                    return@coroutineScope fromSource(match)
                }
                val youtube = fallback.await().getOrThrow()
                handedOff = true
                Opened(youtube.url, youtube.headers, youtube.mime, youtube.length, youtube.sourceName, youtube.format, pending = PendingUpgrade(lookup))
            }
        } finally {
            if (!handedOff) lookup.cancel()
        }
    }

    private fun NextPolicy.allowsPreparation(now: NextPolicy, song: Song, opened: Opened): Boolean =
        allowsPreparation(
            now, opened.sourceConfigId, SourceRegistry.parseTrackKey(song.videoId)?.first,
            isLocal = opened.localFile, hasPending = opened.pending != null,
        )

    private fun nextPolicy(song: Song) = NextPolicy(
        IosCustomization.playbackMode.value, AppSettings.effectiveAudioQuality, StreamResolver.premiumAudio(),
        SourceRegistry.configs.value, directActive(), song.isPersonalUpload(),
        IosOriginalVersion.isPinned(song.videoId), IosDownloads.fileUrl(song.videoId),
        PlaybackFailures.ruledOut(playbackMatchTarget(song)),
        IosAuth.sessionVersion.value, StreamResolver.sessionEpoch,
    )

    private data class PreparedNext(
        val generation: Long, val song: Song, val policy: NextPolicy, val opened: Opened,
    )
    private var nextGeneration = 0L
    private var inFlightNext: InFlightNextPreparation? = null
    private var retainedNextGeneration: Long? = null
    private var preparedNext: PreparedNext? = null
    /** Policy record for the successor currently owned by the native engine's next deck. */
    private var queuedNext: PreparedNext? = null
    /** Preparations handed to native [AudioEngine.setNext], keyed by generation for exact handoff lookup. */
    private val queuedPreparations = mutableMapOf<Long, PreparedNext>()

    private fun cancelNextJob() {
        nextJob?.cancel()
        nextJob = null
        inFlightNext = null
        retainedNextGeneration = null
    }

    private fun swapAheadWanted(song: Song): Boolean =
        MusicVideoChoice.swapAheadWanted(
            song, ListenTogether.state.value.inParty, regularYouTube = usesRegularYouTube(song),
            preserveEdition = true,
        )

    private fun clearPreparations(keep: Opened? = null) {
        val playingPending = playingOpened?.second?.pending?.job
        fun cancel(opened: Opened?) {
            opened?.pending?.job?.takeIf { it !== keep?.pending?.job && it !== playingPending }?.cancel()
        }
        cancel(preparedNext?.opened)
        cancel(queuedNext?.opened)
        queuedPreparations.values.forEach { cancel(it.opened) }
        preparedNext = null
        queuedNext = null
        queuedPreparations.clear()
    }

    private fun cancelDiscardedPreparation(opened: Opened) {
        val pending = opened.pending?.job ?: return
        if (pending !== preparedNext?.opened?.pending?.job &&
            pending !== queuedNext?.opened?.pending?.job &&
            pending !== playingOpened?.second?.pending?.job &&
            queuedPreparations.values.none { it.opened.pending?.job === pending }
        ) pending.cancel()
    }

    private fun pathOf(o: Opened) = when {
        o.url.startsWith("file:") -> "download"
        IosLongStream.isLoopback(o.url) -> "hls"
        else -> "cold"
    }

    private suspend fun resolveInto(
        song: Song,
        request: IosPlaybackRequest? = null,
        preparation: Long? = null,
        policy: NextPolicy? = null,
        retried: Boolean = false,
    ) = withContext(ioDispatcher) {
        val began = NSProcessInfo.processInfo.systemUptime
        val o = open(song, patient = preparation != null) { outcome ->
            if (preparation == null) withContext(Dispatchers.Main.immediate) {
                val current = this@IosPlayer.song
                if (current?.videoId == song.videoId && current.queueEntryId == song.queueEntryId) outcome.activate()
            }
        }
        try {
            // Commit the resolved item on the same thread that cancels or replaces the queue.
            withContext(Dispatchers.Main.immediate) commit@{
                if (preparation != null) {
                    if (inFlightNext?.generation == preparation) inFlightNext = null
                    if (retainedNextGeneration == preparation) retainedNextGeneration = null
                    val preparedPolicy = checkNotNull(policy)
                    if (preparation != nextGeneration || queue.getOrNull(autoNext()) != song) {
                        cancelDiscardedPreparation(o)
                        return@commit
                    }
                    val nowPolicy = nextPolicy(song)
                    if (!preparedPolicy.allowsPreparation(nowPolicy, song, o)) {
                        cancelDiscardedPreparation(o)
                        if (!retried &&
                            preparedPolicy.sessionVersion == nowPolicy.sessionVersion &&
                            preparedPolicy.sessionEpoch == nowPolicy.sessionEpoch &&
                            pendingMs == null && !handing && !IosCast.active
                        ) {
                            preResolveNext(retried = true)
                        }
                        return@commit
                    }
                    queuePreparedNext(PreparedNext(preparation, song, preparedPolicy, o))
                } else {
                    checkNotNull(request)
                    TrackLog.d("Laya", "iosPlayback id=${request.id} event=resolved path=${pathOf(o)} " +
                        "resolveMs=${((NSProcessInfo.processInfo.systemUptime - began) * 1000).toLong()} " +
                        "elapsedMs=${((NSProcessInfo.processInfo.systemUptime - request.uptime) * 1000).toLong()}", about = song.videoId)
                    hand(song, o, next = false, request = request)
                    watchUpgrade(song, o)
                }
            }
        } catch (failure: Throwable) {
            if (o.pending != null) {
                withContext(NonCancellable + Dispatchers.Main.immediate) { cancelDiscardedPreparation(o) }
            }
            throw failure
        }
    }

    private fun queuePreparedNext(prepared: PreparedNext) {
        queuedPreparations[prepared.generation] = prepared
        preparedNext = prepared
        queuedNext = prepared
        if (queuedPreparations.size > 8) {
            queuedPreparations.keys.minOrNull()?.let { oldest ->
                queuedPreparations.remove(oldest)?.opened?.let(::cancelDiscardedPreparation)
            }
        }
        hand(prepared.song, prepared.opened, next = true)
    }

    /** Gives the engine [o] and records what it is, for Karaoke and the nerd stats. */
    private fun hand(
        song: Song,
        o: Opened,
        next: Boolean,
        swap: Boolean = false,
        request: IosPlaybackRequest? = null,
        minSwapRemainingMs: Long = 0L,
        allowSlowStart: Boolean = false,
    ) {
        if (swap) {
            pendingSwap = song.videoId to o
            TrackLog.d(
                "Laya",
                "iOS player swap requested via ${o.sourceName} (${runCatching { Url(o.url).host }.getOrDefault("?")}) " +
                    "mime=${o.mime} declared=${o.format?.summary ?: "nothing"} ua=${if (o.headers.containsKey("User-Agent")) "custom" else "default"}",
                about = song.videoId,
            )
            engine.swapCurrent(o.url, o.headers, o.mime, o.length, chunkBytesFor(o.url), minSwapRemainingMs)
            return
        }
        if (!next) {
            pendingSwap = null
            pendingVersionRevert = null
        }
        note(song, o, next, if (next) "queued" else "opened")
        if (next) {
            syncTransition() // plan first: the engine parks the track by it
            engine.setNext(o.url, o.headers, o.mime, o.length, chunkBytesFor(o.url), o.fileDurationMs, nextGeneration)
        } else {
            val trace = request ?: playbackRequest()
            startupRequest = trace
            engine.play(o.url, o.headers, o.mime, o.length, chunkBytesFor(o.url), o.fileDurationMs, trace, pathOf(o),
                IosPlaybackStartPolicy.allowSlowStart(currentTrackSounded, allowSlowStart))
            handing = false
        }
    }

    /**
     * The replacement copy requested via [AudioEngine.swapCurrent], promoted into [playingOpened] only once
     * [onSourceSwap] confirms native takeover so a failure on the opening copy never penalises the replacement.
     */
    private data class PendingVersionSwap(
        val previous: Song,
        val swapped: Song,
        val automatic: Boolean,
    )

    private var pendingSwap: Pair<String, Opened>? = null
    /** Previous queue row for an in-flight version swap, restored by queueEntryId if native refuses the swap. */
    private var pendingVersionRevert: PendingVersionSwap? = null
    /** Queue entries whose automatic version switch failed/was refused, so Prefer music-only does not retry in a loop. */
    private val refusedAutoVersionEntries = mutableSetOf<String>()

    private var nextStreamRendition = 0L

    private fun versionEntryKey(song: Song): String = song.queueEntryId ?: song.videoId

    private fun beginEntry(song: Song) {
        if (!entryFailures.begin(versionEntryKey(song))) return
        recoveryBudget.reset()
        autoplayJob?.cancel()
        unproven = null
        refusedAutoVersionEntries.clear()
    }

    private fun audibleSong(): Song? = pendingVersionRevert
        ?.takeIf { song?.queueEntryId == it.swapped.queueEntryId && song?.videoId == it.swapped.videoId }
        ?.previous
        ?: song

    private fun isActiveStreamId(videoId: String): Boolean =
        videoId == song?.videoId || videoId == audibleSong()?.videoId

    private fun restorePendingVersion(versionRevert: PendingVersionSwap) {
        val targetEntryId = versionRevert.swapped.queueEntryId
        val revertIdx = if (targetEntryId != null) {
            queue.indexOfFirst { it.queueEntryId == targetEntryId && it.videoId == versionRevert.swapped.videoId }
        } else {
            index.takeIf { queue.getOrNull(it)?.videoId == versionRevert.swapped.videoId } ?: -1
        }
        if (revertIdx >= 0) {
            queue = queue.toMutableList().also { it[revertIdx] = versionRevert.previous }
            if (revertIdx == index) announce()
            IosPlayerStore.saveQueue(queue, index)
        }
    }

    private fun restorePendingVersion() {
        val versionRevert = pendingVersionRevert ?: return
        restorePendingVersion(versionRevert)
        pendingVersionRevert = null
    }

    override fun canCommitSourceSwap(): Boolean {
        val pending = pendingSwap?.second ?: return false
        val configId = pending.sourceConfigId
        val config = configId?.let(SourceRegistry::config)
        val losslessSessionExpired = config != null && config.kind.isLossless && !config.enabled &&
            LosslessSource.providerFor(config.kind).session.expired.value
        return pendingSwapStillAllowed(
            configId,
            config,
            AppSettings.effectiveAudioQuality,
            losslessSessionExpired,
            pendingReverify = losslessSessionExpired && configId in LosslessSource.pendingReverify(),
        )
    }

    override fun onSourceSwap(applied: Boolean, windowMissed: Boolean) {
        val pending = pendingSwap ?: return
        val versionRevert = pendingVersionRevert
        pendingSwap = null
        pendingVersionRevert = null
        val now = song ?: return
        if (now.videoId != pending.first) return
        if (applied) {
            note(now, pending.second, next = false, why = "swapped")
            bindKaraoke()
            if (versionRevert != null &&
                now.queueEntryId == versionRevert.swapped.queueEntryId &&
                now.videoId == versionRevert.swapped.videoId
            ) {
                PlaybackTracker.onVersionSwapped(versionRevert.previous, versionRevert.swapped)
            }
        } else {
            if (versionRevert != null) {
                if (versionRevert.automatic) refusedAutoVersionEntries.add(versionEntryKey(versionRevert.previous))
                restorePendingVersion(versionRevert)
            } else if (pending.second.sourceName == "YouTube" && playingFromSource) {
                IosOriginalVersion.unpin(now.videoId)
            } else if (windowMissed) {
                pending.second.format?.let { LosslessOutcomes.recordSwapWindowMissed(now.videoId, it) }
            } else {
                LosslessOutcomes.recordSwapFailed(
                    now.videoId, pending.second.sourceName, pending.second.format, pending.second.sourceConfigId,
                )
            }
            TrackLog.d("Laya", "iOS player swap refused, staying on ${playingOpened?.second?.sourceName ?: "current"}", about = now.videoId)
        }
        // The engine drops the queued next track when it lines a swap up (insertSwap), so re-queue once settled.
        if (!IosCast.active && !handing && !reattachPreparedNext()) {
            if (hasMatchingInFlightNext()) {
                retainedNextGeneration = inFlightNext?.generation
            } else {
                preResolveNext()
            }
        }
    }

    private fun hasMatchingInFlightNext(): Boolean {
        val at = autoNext()
        val upcoming = queue.getOrNull(at) ?: return false
        return canKeepInFlightNextPreparation(
            inFlight = inFlightNext,
            isJobActive = nextJob?.isActive == true,
            currentGeneration = nextGeneration,
            upcomingIndex = at,
            upcoming = upcoming,
            nowPolicy = nextPolicy(upcoming),
            nowSwapAheadWanted = swapAheadWanted(upcoming),
        )
    }

    private fun reattachPreparedNext(): Boolean {
        val at = autoNext()
        val upcoming = queue.getOrNull(at) ?: return false
        val policyNow = nextPolicy(upcoming)
        val nowSec = com.music.laya.platform.currentTimeMillis() / 1_000
        val existing = sequenceOf(preparedNext, queuedNext).filterNotNull().firstOrNull { prepared ->
            val opened = prepared.opened
            canReattachPreparedTrack(
                prepared.song, upcoming, opened.url, IosLongStream.isLoopback(opened.url), opened.pending?.job, nowSec,
            ) && prepared.policy.allowsPreparation(policyNow, upcoming, opened)
        } ?: return false
        cancelNextJob()
        preloaded = at
        queuePreparedNext(existing.copy(generation = ++nextGeneration, song = upcoming))
        return true
    }

    private fun recordStream(song: Song, o: Opened) {
        // A loopback HLS playlist has no file behind it to decode: karaoke and analysis stay off for it.
        if (IosLongStream.isLoopback(o.url)) {
            streams.remove(song.videoId)
            return
        }
        val existing = streams[song.videoId]
        if (existing != null &&
            existing.url == o.url &&
            existing.headers == o.headers &&
            existing.mime == o.mime &&
            existing.length == o.length
        ) return
        streams[song.videoId] = KaraokeSource(o.url, o.headers, o.mime, o.length, rendition = ++nextStreamRendition)
    }

    private fun recordNerdStats(song: Song, o: Opened) {
        if (o.sourceName == "YouTube" || o.format == null) NerdStats.clearDeclared(song.videoId)
        NerdStats.recordSource(song.videoId, o.sourceName)
        o.format?.let {
            if (o.sourceName == "YouTube") NerdStats.onStreamPicked(song.videoId, it.kbps ?: 0, "YouTube")
            else NerdStats.onSourceStream(song.videoId, it, o.sourceName)
        }
    }

    private fun recordAcceptedLossless(song: Song, o: Opened) {
        o.losslessLookup?.activate()
        LosslessOutcomes.recordDelivered(song.videoId, o.sourceName, o.format, o.sourceConfigId)
    }

    /** Records [o] as the playing (or queued) copy of [song]: the source line, Karaoke's stream, the nerd stats. */
    private fun note(song: Song, o: Opened, next: Boolean, why: String) {
        if (!next) recordAcceptedLossless(song, o)
        playbackLog.source(song.videoId, o.sourceName, o.url, o.mime, why)
        val fromAddon = o.sourceName != "YouTube" && !IosDeviceAudio.isImported(song.videoId) && !song.isLocalFile
        if (!next) playingFromSource = fromAddon && !o.localFile
        // Host only: addon URLs carry the owner's token in the path or query.
        TrackLog.d(
            "Laya",
            "iOS player $why via ${o.sourceName} (${runCatching { Url(o.url).host }.getOrDefault("?")}) " +
                "mime=${o.mime} declared=${o.format?.summary ?: "nothing"} ua=${if (o.headers.containsKey("User-Agent")) "custom" else "default"}",
            about = song.videoId,
        )
        if (!next || !isActiveStreamId(song.videoId)) {
            if (fromAddon) offSite += song.videoId else offSite -= song.videoId
            recordStream(song, o)
            recordNerdStats(song, o)
        }
        if (!next) playingOpened = song.videoId to o else queuedOpened = song.videoId to o
    }

    /**
     * Between [start] and the engine being handed the new track, its progress is still the old track's. Taken as
     * the new one's, it cleared [isLoading] and put the old position on the new song: a party was told the new
     * track at the old one's playhead (past the end of a shorter song, so it never played), and a retry resumed there.
     */
    private var handing = false
    // Native promotion can report the incoming deck before [start] changes the queue index.
    private var promoting = false
    private var currentTrackSounded = false
    private var startupRequest: IosPlaybackRequest? = null

    /** What the engine was last handed as the next track, for the second look when it starts by itself. */
    @Volatile private var queuedOpened: Pair<String, Opened>? = null

    /** Direct Source Stream is on and has a source above YouTube to stream from; never in a party. */
    private fun directActive(): Boolean =
        AppSettings.directSourceStream.value && !ListenTogether.state.value.inParty && SourceResolver.directSources().isNotEmpty()

    private class DirectLookupEntry(
        val sources: List<SourceConfig>,
        val quality: AudioQuality,
        val background: Boolean,
        val lookup: SharedPreparationLookup<SourceStream?>,
        val outcome: LosslessOutcomes.Track,
    ) {
        fun isCurrent() = sources == SourceRegistry.configs.value && quality == AppSettings.effectiveAudioQuality
    }

    private data class DirectMissEntry(
        val sources: List<SourceConfig>,
        val quality: AudioQuality,
        val at: Long,
        val outcome: LosslessOutcomes.Track,
    )

    /** One lookup per track, shared by the next-track prefetch and the play itself. */
    private val directLookups = com.music.laya.platform.ConcurrentMap<String, DirectLookupEntry>()
    private val directLookupMutex = Mutex()
    /** Tracks no source had (a clean miss), so a later play doesn't wait out the lookup again. ponytail: session-long. */
    private val directMissed = com.music.laya.platform.ConcurrentMap<String, DirectMissEntry>()

    private fun isDirectLookupStillValid(song: Song, entry: DirectLookupEntry, found: SourceStream): Boolean =
        entry.quality == AppSettings.effectiveAudioQuality &&
            isSourceStillAllowed(found.sourceConfigId) &&
            preparedSourcesStillValid(
                oldSources = entry.sources,
                newSources = SourceRegistry.configs.value,
                servedConfigId = found.sourceConfigId,
                quality = AppSettings.effectiveAudioQuality,
                explicitConfigId = SourceRegistry.parseTrackKey(song.videoId)?.first,
            )

    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    private suspend fun directLookup(
        song: Song, target: TrackMatcher.Target, patient: Boolean,
    ): Pair<DirectLookupEntry, Deferred<SourceStream?>> = directLookupMutex.withLock {
        val sources = SourceRegistry.configs.value
        val quality = AppSettings.effectiveAudioQuality
        val now = com.music.laya.platform.currentTimeMillis()
        directMissed[song.videoId]?.let { miss ->
            if (miss.sources == sources && miss.quality == quality && now - miss.at < DIRECT_MISS_KEPT_MS) {
                val result = CompletableDeferred<SourceStream?>(value = null)
                return@withLock DirectLookupEntry(sources, quality, patient, SharedPreparationLookup(result), miss.outcome) to result
            }
        }
        directLookups[song.videoId]?.takeIf { entry ->
            if (entry.sources != sources || entry.quality != quality) return@takeIf false
            if (!entry.lookup.result.isCompleted) return@takeIf patient || !entry.background
            val cached = runCatching { entry.lookup.result.getCompleted() }.getOrNull() ?: return@takeIf false
            isDirectLookupStillValid(song, entry, cached)
        }?.let { entry -> entry.lookup.join()?.let { return@withLock entry to it } }
        if (directLookups.size > 32) directLookups.clear()
        if (directMissed.size > 256) directMissed.clear()
        val outcome = SourceResolver.beginLosslessOutcome(song.videoId, target, speculative = true)
        val deferred = scope.async(ioDispatcher + outcome) {
            // A row queued without a runtime can't be held to one; YouTube's is one metadata call away.
            val withLength = if (target.durationSec != null) target else target.copy(
                durationSec = withTimeoutOrNull(5_000) {
                    YtMusicRepository.trackLinks(song.videoId).getOrNull()?.durationText?.let(TrackMatcher::secondsOf)
                },
            )
            // ponytail: no preview-size check here (Android's StreamLengthProbe is JVM-only); the runtime match covers most.
            val answer = runCatching { sourceRequest(patient) { SourceResolver.directStream(withLength) } }.getOrNull()
            if (answer != null && answer.stream == null && !answer.errored) {
                directMissed[song.videoId] = DirectMissEntry(sources, quality, com.music.laya.platform.currentTimeMillis(), outcome)
            }
            answer?.stream
        }
        val entry = DirectLookupEntry(sources, quality, patient, SharedPreparationLookup(deferred), outcome)
        directLookups[song.videoId] = entry
        entry to checkNotNull(entry.lookup.join())
    }

    /**
     * Swaps to the better copy a source lands on while [song] is playing, at the same position and without a break
     * in the audio ([AudioEngine.swapCurrent]). Only when it is the same recording (runtime within the resolver's drift).
     *
     * Rechecks in rank order if the first lookup fell back to a copy below the requested quality.
     */
    private fun watchUpgrade(song: Song, o: Opened) {
        upgradeJob?.cancel()
        val pending = o.pending
        if (pending == null && !wantsSecondLook(song, o)) {
            upgradeJob = null
            return
        }
        val holdForeground = !directActive()
        val job = scope.launch(start = CoroutineStart.UNDISPATCHED) {
            suspend fun runUpgrade() {
                // Hold the foreground deferral scope inline, then yield so callers like onAdvancedToNext
                // finish updating incoming track clock/duration before upgrade checks run.
                yield()
                var playing = o
                if (pending != null) {
                    NerdStats.onLosslessRaceStart(song.videoId) // the player's "Upgrading quality" label, as on Android
                    val answer = try {
                        pending.await()
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (failure: Throwable) {
                        TrackLog.w("Laya", "Lossless pending lookup failed (${failure::class.simpleName})", about = song.videoId)
                        null
                    } finally {
                        NerdStats.onLosslessRaceEnd(song.videoId)
                    }
                    val better = answer?.stream
                    answer?.exhaustedLookup?.let { playing = playing.withExhaustedLookup(it) }
                    val pendingStillValid = better != null && (
                        o.pendingSources == null || o.pendingQuality == null || (
                            o.pendingQuality == AppSettings.effectiveAudioQuality &&
                                preparedSourcesStillValid(
                                    oldSources = o.pendingSources,
                                    newSources = SourceRegistry.configs.value,
                                    servedConfigId = better.sourceConfigId,
                                    quality = AppSettings.effectiveAudioQuality,
                                    explicitConfigId = SourceRegistry.parseTrackKey(song.videoId)?.first,
                                )
                            )
                        )
                    if (better != null && pendingStillValid) swapIn(song, better, o.format, pending.direct)?.let { playing = it }
                }
                if (this@IosPlayer.song?.videoId != song.videoId || !wantsSecondLook(song, playing)) return
                val found = lookAgain(song, playing, byHand = false) ?: return
                swapIn(song, found, playing.format)
            }
            if (holdForeground) SourceResolver.withForegroundLookup { runUpgrade() } else runUpgrade()
        }
        if (pending != null) job.invokeOnCompletion { pending.job.cancel() }
        upgradeJob = job
    }

    /** Whether [playing] is still short of what the connection asks for, and the sources may be asked again. */
    private fun wantsSecondLook(song: Song, playing: Opened): Boolean {
        if (!canSubstitute(song)) return false
        if (SourceResolver.skipsLongTrackSubstitution(playbackMatchTarget(song))) return false
        if (playing.direct || playing.localFile || IosOriginalVersion.isPinned(song.videoId)) return false
        if (SourceRegistry.parseTrackKey(song.videoId) != null) return false
        if (SourceResolver.requestForNow() !is StreamRequest.Lossless) return false
        val f = playing.format
        return f?.isLossless != true && f?.isDolbyAtmos != true
    }

    /** The patient search, matched against the runtime the engine reports (Android's effectiveTargetDuration). */
    private suspend fun lookAgain(song: Song, playing: Opened, byHand: Boolean): SourceStream? {
        val playingSec = withTimeoutOrNull(10_000) {
            while (durationMs <= 0) delay(250)
            (durationMs / 1000).toInt()
        } ?: run {
            TrackLog.d("Laya", "Lossless second look skipped: duration wait timed out", about = song.videoId)
            return null
        }
        val target = playbackMatchTarget(song)
        val expected = target.durationSec
        val sec = if (expected != null && TrackMatcher.isSevereMismatch(expected, playingSec)) expected else playingSec
        if (!byHand && SourceResolver.skipsLongTrackSubstitution(target.copy(durationSec = sec))) {
            SourceResolver.beginLosslessOutcome(song.videoId, target.copy(durationSec = sec), retry = true)
            return null
        }
        if (playing.exhaustedLookup?.stillExhausted(
                nowSources = SourceRegistry.configs.value,
                nowQuality = AppSettings.effectiveAudioQuality,
                nowRuledOut = PlaybackFailures.ruledOut(target),
                measuredDurationSec = playingSec,
                sameRecording = SourceResolver::sameRecordingAs,
                byHand = byHand,
            ) == true
        ) {
            TrackLog.d("Laya", "Lossless second look skipped: lookup already exhausted", about = song.videoId)
            return null
        }
        NerdStats.onLosslessRaceStart(song.videoId)
        return try {
            val outcome = SourceResolver.beginLosslessOutcome(song.videoId, null, retry = true)
            withContext(ioDispatcher + outcome) {
                val timeoutMs = SUBSTITUTE_TIMEOUT_MS * 2
                var completed = false
                val upgraded = withTimeoutOrNull(timeoutMs) {
                    try {
                        SourceResolver.upgradeFor(
                            target.copy(durationSec = sec), playing = playing.format, servedBy = playing.sourceConfigId,
                            byHand = byHand, respectSourceOrder = true,
                            losslessSourcesOnly = usesRegularYouTube(song),
                        ).also { completed = true }
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (failure: Throwable) {
                        completed = true
                        TrackLog.w("Laya", "Lossless second look failed (${failure::class.simpleName})", about = song.videoId)
                        null
                    }
                }
                if (!completed) {
                    TrackLog.d("Laya", "Lossless second look timed out after ${timeoutMs}ms", about = song.videoId)
                    outcome.overall(LosslessMissReason.TIMEOUT)
                }
                upgraded
            }
        } finally { NerdStats.onLosslessRaceEnd(song.videoId) }
    }

    private fun reliableMetadataDurationSec(song: Song): Int? {
        val target = playbackMatchTarget(song)
        if (target.isVideo || target.title.isBlank()) return null
        return target.durationSec?.takeIf { it > 0 }
    }

    private fun qualitySwapDecision(song: Song, candidateDurationSec: Int?): QualitySwapDecision =
        evaluateQualitySwap(
            candidateDurationSec = candidateDurationSec,
            playingDurationMs = durationMs,
            positionMs = position.positionMs,
            minRemainingMs = UPGRADE_MIN_REMAINING_MS,
            hasSounded = currentTrackSounded,
            reliableMetadataDurationSec = reliableMetadataDurationSec(song),
            sameRecording = SourceResolver::sameRecordingAs,
        )

    private fun isSourceStillAllowed(configId: String?): Boolean {
        if (configId == null) return true
        return SourceRegistry.config(configId)?.isAllowedForPlayback(AppSettings.effectiveAudioQuality) == true
    }

    private fun canRecordQualitySwap(song: Song, better: SourceStream): Boolean {
        val decision = qualitySwapDecision(song, better.durationSec)
        if (decision == QualitySwapDecision.TOO_CLOSE_TO_END) {
            LosslessOutcomes.recordSwapWindowMissed(song.videoId, better.format)
        }
        return decision == QualitySwapDecision.ALLOW
    }

    /**
     * Swaps [better] in under [song] if it beats [current] and is the same recording; the copy handed, or null.
     * [direct] when it is Direct Source Stream's own answer, arrived late.
     */
    private suspend fun swapIn(song: Song, better: SourceStream, current: StreamFormat?, direct: Boolean = false): Opened? {
        if (handing || this.song?.videoId != song.videoId || playingOpened?.first != song.videoId) return null
        if (!isSourceStillAllowed(better.sourceConfigId)) return null
        if (!SourceResolver.worthSwapping(better.format, current)) return null
        if (!canRecordQualitySwap(song, better)) return null
        val opened = withContext(ioDispatcher) { fromSource(better, direct = direct) }
        if (handing || this.song?.videoId != song.videoId || playingOpened?.first != song.videoId) return null
        if (!isSourceStillAllowed(better.sourceConfigId)) return null
        if (!canRecordQualitySwap(song, better)) return null
        hand(song, opened, next = false, swap = true, minSwapRemainingMs = UPGRADE_MIN_REMAINING_MS)
        return opened
    }

    /** What the engine was last handed for the playing track — the copy a switch away keeps. */
    private var playingOpened: Pair<String, Opened>? = null
        set(value) {
            if (field?.second !== value?.second) field?.second?.pending?.job?.cancel()
            field = value
        }

    /**
     * The copy each version of the playing track was on when it was switched away from — the
     * FLAC or AAC a source found, not just YouTube's — so switching back opens it again rather
     * than looking it up anew. For the length of the track.
     */
    private val versionOpened = mutableMapOf<String, Opened>()

    /** A switch between the playing track's music video and its audio-only release is under way. */
    var versionSwitching by mutableStateOf(false); private set
    private var versionJob: Job? = null

    /**
     * The audio/video switch, as the phone's: the playing track becomes [target] — its music video
     * or its audio-only release — from the moment it has reached, the engine crossfading the new
     * copy in without a break ([AudioEngine.swapCurrent]). The same queue entry, so the queue and a
     * party still see one item, and the same listen in history ([PlaybackTracker.onVersionSwapped]).
     */
    fun swapVersion(target: Song, automatic: Boolean = false, onDone: (Boolean) -> Unit = {}) {
        val s = song ?: return onDone(false)
        if (usesRegularYouTube(s)) return onDone(false)
        if (versionSwitching || target.videoId == s.videoId) return onDone(false)
        val pendingVersion = pendingVersionRevert
            ?.takeIf { it.swapped.queueEntryId == s.queueEntryId && it.swapped.videoId == s.videoId }
        if (pendingVersion != null &&
            pendingVersion.previous.videoId == target.videoId &&
            playingOpened?.first == target.videoId
        ) {
            engine.cancelPendingSwap()
            return onDone(true)
        }
        val entryKey = versionEntryKey(s)
        if (automatic && entryKey in refusedAutoVersionEntries) return onDone(false)
        if (!automatic) refusedAutoVersionEntries.remove(entryKey)
        versionSwitching = true
        val generation = dismissalGeneration
        val at = index
        val swapped = target.copy(
            queueTier = s.queueTier,
            queueEntryId = s.queueEntryId,
            radioName = s.radioName,
            playbackSource = s.playbackSource,
            playbackSourceType = s.playbackSourceType,
            playbackSourceId = s.playbackSourceId,
        )
        versionJob = scope.launch {
            val ok = try {
                playingOpened?.takeIf { it.first == s.videoId }?.let { versionOpened[s.videoId] = it.second }
                val o = versionOpened[swapped.videoId] ?: withContext(ioDispatcher) { youtube(swapped.videoId) }
                if (dismissalGeneration != generation || song?.videoId != s.videoId || index != at ||
                    (pendingMs != null && playingOpened == null)
                ) return@launch onDone(false)
                val livePending = pendingVersionRevert
                    ?.takeIf { it.swapped.queueEntryId == s.queueEntryId && it.swapped.videoId == s.videoId }
                val baseSong = livePending?.previous ?: s
                val effectivePlayingId =
                    if (livePending != null && playingOpened?.first == livePending.previous.videoId) s.videoId
                    else playingOpened?.first
                val resumeAt = position.positionMs
                var handoffMode: VersionPlaybackMode? = null
                handoffPlayerVersion(s.videoId, effectivePlayingId, isLoading,
                    cancelPendingStart = { startJob?.cancel() },
                ) { mode ->
                    handoffMode = mode
                    TrackLog.d("Laya", "iOS version handoff $mode at $resumeAt ms", about = s.videoId)
                    if (mode == VersionPlaybackMode.START) PlaybackTracker.onVersionSwapped(baseSong, swapped)
                    queue = queue.toMutableList().also { it[at] = swapped }
                    if (mode == VersionPlaybackMode.START) currentTrackSounded = false
                    pendingVersionRevert = if (mode == VersionPlaybackMode.SWAP) PendingVersionSwap(baseSong, swapped, automatic) else null
                    hand(swapped, o, next = false, swap = mode == VersionPlaybackMode.SWAP)
                    if (mode == VersionPlaybackMode.START && resumeAt > 0) engine.seekTo(resumeAt)
                }
                announce()
                if (handoffMode == VersionPlaybackMode.START) preResolveNext()
                IosPlayerStore.saveQueue(queue, index)
                true
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                if (automatic) refusedAutoVersionEntries.add(entryKey)
                TrackLog.w("Laya", "iOS version switch failed for ${s.title}: ${e.message}", about = s.videoId)
                false
            } finally {
                if (dismissalGeneration == generation) versionSwitching = false
            }
            onDone(ok)
        }
    }

    /** Where the audio is now — the last reading run on by the time since while it plays — for the music video to follow. */
    fun audioClockMs(): Long {
        if (!isPlaying || isLoading) return position.positionMs
        return position.positionMs + (com.music.laya.platform.nanoTime() - position.sampledAtNanos) / 1_000_000
    }

    /** The player menu's "Revert to original": YouTube's own audio for this track from now on, swapped in without a break. */
    fun revertToOriginal() {
        val s = song ?: return
        if (!allowsAddons(s) || !playingFromSource || handing || playingOpened?.first != s.videoId) return
        val generation = dismissalGeneration
        IosOriginalVersion.pin(s.videoId)
        upgradeJob?.cancel()
        scope.launch {
            runCatching {
                val o = withContext(ioDispatcher) { youtubeFallback(s) }
                if (dismissalGeneration != generation || handing || song?.videoId != s.videoId || playingOpened?.first != s.videoId) {
                    IosOriginalVersion.unpin(s.videoId)
                    return@launch
                }
                hand(s, o, next = false, swap = true)
            }.onFailure {
                if (it is kotlinx.coroutines.CancellationException) return@onFailure
                IosOriginalVersion.unpin(s.videoId)
                IosPlayerHost.showMessage(Res.string.switch_to_youtube_failed, s.title)
            }
        }
    }

    /** The menu's "Upgrade quality": lifts a revert and asks the sources again now, swapping the copy in if one has the track. */
    fun upgradeQuality() {
        val s = song?.takeIf(::allowsAddons) ?: return
        if (upgrading || handing || playingOpened?.first != s.videoId) return
        IosOriginalVersion.unpin(s.videoId)
        SourceRegistry.clearCompletedAddonTrackCalls() // a manual retry wants the addon's answer now, not a cached miss
        upgradeJob?.cancel()
        upgrading = true
        NerdStats.onLosslessRaceStart(s.videoId) // the player's "Upgrading quality" label, as on Android
        upgradeJob = scope.launch(start = CoroutineStart.UNDISPATCHED) {
            try {
                val (quick, patient) = SourceResolver.withForegroundLookup {
                    val late = CompletableDeferred<SourceStream?>()
                    val outcome = SourceResolver.beginLosslessOutcome(s.videoId, null, retry = true)
                    val first = withContext(ioDispatcher + outcome) {
                        withTimeoutOrNull(SUBSTITUTE_TIMEOUT_MS) {
                            if (usesRegularYouTube(s)) tryDirectAddonMatch(s, patient = true)
                            else SourceResolver.substituteForYouTube(TrackMatcher.targetOf(s), late, respectSourceOrder = true) ?: late.await()
                        }
                    }
                    // Short of lossless: look again using the playing copy's measured runtime.
                    val current = playingOpened?.takeIf { it.first == s.videoId }?.second
                    val second = if (first == null || (SourceResolver.requestForNow() is StreamRequest.Lossless &&
                            first.format.isLossless != true && !first.format.isDolbyAtmos)) {
                        current?.let { lookAgain(s, it, byHand = true) }
                    } else null
                    first to second
                }
                val better = patient ?: quick
                NerdStats.onLosslessRaceEnd(s.videoId)
                if (song?.videoId != s.videoId) return@launch
                if (better == null) {
                    if (!currentTrackSounded || durationMs - position.positionMs >= UPGRADE_MIN_REMAINING_MS) {
                        IosPlayerHost.showMessage(Res.string.no_better_copy, s.title)
                    }
                    return@launch
                }
                when (qualitySwapDecision(s, better.durationSec)) {
                    QualitySwapDecision.TOO_CLOSE_TO_END -> {
                        LosslessOutcomes.recordSwapWindowMissed(s.videoId, better.format)
                        return@launch
                    }
                    QualitySwapDecision.NOT_SAME_RECORDING -> {
                        IosPlayerHost.showMessage(Res.string.no_better_copy, s.title)
                        return@launch
                    }
                    QualitySwapDecision.ALLOW -> Unit
                }
                if (!isSourceStillAllowed(better.sourceConfigId)) return@launch
                val o = withContext(ioDispatcher) { fromSource(better) }
                if (handing || song?.videoId != s.videoId || playingOpened?.first != s.videoId) return@launch
                if (!isSourceStillAllowed(better.sourceConfigId)) return@launch
                if (!canRecordQualitySwap(s, better)) return@launch
                hand(s, o, next = false, swap = true, minSwapRemainingMs = UPGRADE_MIN_REMAINING_MS)
            } finally { upgrading = false; NerdStats.onLosslessRaceEnd(s.videoId) }
        }
    }

    private fun promoteNext(preparation: Long, request: IosPlaybackRequest): Boolean {
        promoting = true
        return try {
            engine.promoteNext(preparation, request)
        } finally {
            promoting = false
        }
    }

    private fun start(i: Int, fromMs: Long = 0, request: IosPlaybackRequest = playbackRequest(), promote: Boolean = false,
                      recovering: Boolean = false, connectQueue: List<Song>? = null) {
        cancelAutoMixVisual()
        // The last pair's seek-bar marker and nerd stats' "analysed": automix() states this pair's once the track
        // reports a length.
        AppSettings.smartTransitionWindow.value = null
        AppSettings.smartAnalysis.value = SmartAnalysis()
        transitionAtMs = -1
        // A track starting: what the last one's versions were playing is no longer wanted.
        versionOpened.clear()
        if (i !in (connectQueue ?: queue).indices) return
        val hadPendingSwap = pendingSwap != null
        pendingSwap = null
        restorePendingVersion()
        val song = (connectQueue ?: queue)[i]
        val candidate = preparedNext
        clearSlowStarts()
        var promoteSkip: String? = null
        val prepared = if (!promote || candidate == null) null else {
            val policyNow = nextPolicy(song)
            when {
                IosCast.active -> { promoteSkip = "cast"; null }
                handing -> { promoteSkip = "handing"; null }
                AppSettings.repeatMode.value == RepeatModes.ONE -> { promoteSkip = "repeatOne"; null }
                candidate.generation != nextGeneration -> { promoteSkip = "generation"; null }
                i != preloaded || candidate.song != song -> { promoteSkip = "track"; null }
                !candidate.policy.allowsPreparation(policyNow, song, candidate.opened) -> { promoteSkip = "policy"; null }
                !promoteNext(candidate.generation, request) -> { promoteSkip = "engine"; null }
                else -> candidate
            }
        }
        nextGeneration++
        clearPreparations(prepared?.opened)
        cancelAutoplayWait()
        if (hadPendingSwap && !IosCast.active) engine.cancelPendingSwap()
        if (usesRegularYouTube(song) && (fromMs == 0L || song.queueEntryId != this.song?.queueEntryId)) {
            MusicVideoChoice.onTrackChanged(song.videoId)
        }
        beginEntry(song)
        ListeningRecorder.onStopped() // as PlaybackService on a transition: repeat-one's second pass must not continue the first
        // YouTube history: close the outgoing play. A retry of the same track mid-way (recover) is not a new play.
        if ((fromMs == 0L && !recovering) || song.videoId != this.song?.videoId) { PlaybackTracker.onTrackChanged(trackedSec); trackedSec = 0 }
        if (connectQueue != null) queue = connectQueue
        index = i
        NerdStats.onTrackTransition(song.videoId)
        TrackLog.onTrackStarted(song.videoId)
        TrackLog.d(
            "Laya",
            "iosPlayback id=${request.id} event=requested promoted=${prepared != null}" +
                (promoteSkip?.let { " promoteSkip=$it" } ?: ""),
            about = song.videoId,
        )
        playbackLog.start(song.videoId, fromMs, "play requested")
        pendingMs = null
        gaveUpEntry = null
        isLoading = true
        handing = true
        if (!recovering) {
            recoveryBudget.reset()
            currentTrackSounded = false
        }
        startupRequest = request
        durationMs = 0
        position.report(fromMs)
        IosPlayerStore.saveQueue(queue, i)
        IosPlayerStore.saveState(fromMs, 0)
        cancelNextJob()
        upgradeJob?.cancel()
        startJob?.cancel()
        if (IosCast.active) {
            if (mixContinuation != null && queue.lastIndex - index <= 1) loadMixPage()
            return castLoad(song, fromMs, play = true, connect = connectQueue != null)
        }
        queuedOpened = null
        if (prepared != null) {
            handing = false
            note(song, prepared.opened, next = false, why = "promoted next")
            watchUpgrade(song, prepared.opened)
            announce()
            preResolveNext()
            topUpAutoplay()
            return
        }
        engine.cancelPendingStart()
        engine.clearNext(cancelTransition = true)
        val resumeAt = lastSeek.resumePoint(versionEntryKey(song), fromMs)
        startJob = scope.launch {
            runCatching {
                try {
                    resolveInto(song, request = request)
                } catch (cancelled: kotlinx.coroutines.CancellationException) {
                    if (!isActive) throw cancelled
                    resolveInto(song, request = request)
                }
            }
                .onFailure {
                    // A resolver can fail on its own after the cancel: the track playing by then is not its to recover.
                    if (!isActive) return@onFailure
                    println("IosPlayer: ${it.message ?: it}")
                    if (it is StreamResolver.PermanentlyUnplayableException) {
                        val ko = com.music.laya.data.settings.IosCustomization.language.value == "ko"
                        val why = it.message?.takeIf { m -> m.isNotBlank() }
                        giveUp(
                            song, resumeAt(),
                            if (ko) "'${song.title}'은(는) 재생할 수 없어요" + (why?.let { w -> ": $w" } ?: "")
                            else "Can't play ${song.title}" + (why?.let { w -> ": $w" } ?: ""),
                        )
                    } else recover(song, it.message ?: "resolve failed", 0, resumeAt())
                }
                .onSuccess {
                    resumeAt().takeIf { at -> at > 0 }?.let { at -> engine.seekTo(at) }
                    announce(); preResolveNext(); topUpAutoplay()
                }
        }
    }

    private fun announce() {
        bindKaraoke()
        // Sized for the lock screen, which shows the cover up to its full width: the track's own
        // URL is a list row's thumbnail (often 60 or 120 px) and came out blurred there (#27).
        song?.let { engine.setNowPlaying(it.videoId, it.title, it.artist, it.albumName, it.artworkAt(LOCK_SCREEN_ART_PX) ?: it.thumbnailUrl) }
        nowPlayingArtworkSong.value = song
        engine.setQueueCapabilities(hasNext, hasPrevious)
    }

    /** Hands the tap the neural vocal of the track playing (Android's bindKaraoke), or nothing to stay on classic. */
    private fun bindKaraoke() {
        val id = audibleSong()?.videoId
        Karaoke.trackChanged(id)
        val source = id?.let { streams[it] }
        val native = IosKaraoke.native
        val renditionKey = source?.let { "$id#${it.rendition}" }
        val stems = if (source == null || renditionKey == null || native == null || !(Karaoke.enabled.value || Karaoke.warm.value)) {
            null
        } else {
            KaraokeStems.forTrack(renditionKey, id) {
                native.openPcm(source.url, source.headers, source.mime, source.length, chunkBytesFor(source.url))?.let(::IosPcmStream)
            }
        }
        IosDsp.bindStems(stems)
        if (id != null) KaraokeStems.retainRendition(id, renditionKey)
    }

    /** Resolves the following track now so the engine can start it gaplessly. */
    private fun preResolveNext(retried: Boolean = false) {
        if (IosCast.active) return castReconcile()
        cancelNextJob()
        val generation = ++nextGeneration
        val discarded = preparedNext?.takeIf { it !== queuedNext }
        preparedNext = null
        discarded?.opened?.let(::cancelDiscardedPreparation)
        preloaded = autoNext()
        val upcoming = queue.getOrNull(preloaded) ?: run {
            clearPreparations()
            queuedOpened = null
            return engine.clearNext()
        }
        val at = preloaded
        inFlightNext = InFlightNextPreparation(generation, at, upcoming, nextPolicy(upcoming), swapAheadWanted(upcoming))
        nextJob = scope.launch {
            try {
                runCatching {
                    // Direct Source Stream: nothing is fetched for the next track until it is within the window of playing.
                    if (directActive() && !upcoming.isLocalFile && !upcoming.isPersonalUpload() &&
                        !usesRegularYouTube(upcoming) && !IosDeviceAudio.isImported(upcoming.videoId) &&
                        SourceRegistry.parseTrackKey(upcoming.videoId) == null
                    ) {
                        // Android's automix_opus reads: Automix measures YouTube's copy now, while the play waits for the
                        // window, or the next track is analysed too late to blend. The play's copy replaces it in hand().
                        if (AppSettings.smartFadeEnabled.value && !upcoming.isVideo &&
                            !isActiveStreamId(upcoming.videoId) && streams[upcoming.videoId] == null
                        ) {
                            runCatching { youtube(upcoming.videoId, foreground = false) }.getOrNull()?.let { yt ->
                                if (!isActiveStreamId(upcoming.videoId) && streams[upcoming.videoId] == null) {
                                    streams[upcoming.videoId] = KaraokeSource(yt.url, yt.headers, yt.mime, yt.length, rendition = ++nextStreamRendition)
                                }
                            }
                        }
                        // Counted to the fade, as Android's gate. Under Automix only until this track has loaded: the
                        // lookup alone took most of the window (measured: a seek 14 s ahead of a blend, Tidal queued and
                        // ready 4.5 s after it began, "window missed"). The engine still fetches no audio for the next
                        // track until it is near (materializeNextIfDue), which a seek near the end triggers at once.
                        while (durationMs <= 0 || (!AppSettings.smartFadeEnabled.value &&
                                transitionAtMs.takeIf { it > 0 }.let { it ?: durationMs } - position.positionMs > DIRECT_WINDOW_MS)) delay(1_000)
                    }
                    // "Prefer music-only": the next video becomes its audio release now, before the
                    // transition, so AutoMix (which never mixes into a video) can blend into it.
                    val audio = if (swapAheadWanted(upcoming)) {
                        YtMusicRepository.resolveAudio(upcoming).takeIf { it.videoId != upcoming.videoId }
                    } else null
                    val next = if (audio != null && queue.getOrNull(at) === upcoming && swapAheadWanted(upcoming)) {
                        MusicVideoChoice.audioInPlaceOf(upcoming, audio).also { swapped ->
                            queue = queue.toMutableList().also { it[at] = swapped }
                            IosPlayerStore.saveQueue(queue, index)
                        }
                    } else upcoming
                    val policy = nextPolicy(next)
                    if (inFlightNext?.generation == generation) {
                        inFlightNext = InFlightNextPreparation(generation, at, next, policy, swapAheadWanted(next))
                    }
                    resolveInto(next, preparation = generation, policy = policy, retried = retried)
                }.onFailure { failure ->
                    if (failure !is CancellationException) {
                        TrackLog.w("Laya", "Next track preparation failed (${failure::class.simpleName})", about = upcoming.videoId)
                        if (!retried &&
                            retainedNextGeneration == generation &&
                            generation == nextGeneration &&
                            !IosCast.active &&
                            pendingMs == null &&
                            !handing &&
                            queue.getOrNull(autoNext()) != null
                        ) {
                            preResolveNext(retried = true)
                        }
                    }
                }
            } finally {
                if (inFlightNext?.generation == generation) inFlightNext = null
                if (retainedNextGeneration == generation) retainedNextGeneration = null
            }
        }
    }

    // ---- Cast (Android's CastPlayback): this queue stays, the receiver owns the clock ----

    private fun pauseOut() = if (IosCast.active) IosCast.native?.pause() else engine.pause()
    private fun resumeOut() = if (IosCast.active) IosCast.native?.play() else engine.resume()

    /** The track whose load the receiver has not answered yet; its status, not the old one's, is believed meanwhile. */
    private var castLoading by mutableStateOf<String?>(null)
    /** Whether the listener wants [castLoading] playing: asked of the receiver when its URL resolves, so a later tap counts. */
    private var castLoadPlay by mutableStateOf(false)
    private val castPlaybackIntent: Boolean?
        get() = castLoadPlay.takeIf { IosCast.active && castLoading != null }
    internal val transportPlaying: Boolean
        get() = castPlaybackIntent ?: (isPlaying || isLoading)
    /** False while [castLoad] is still resolving the URL so ticks from an earlier item with the same id cannot clear [castLoading]. */
    private var castLoadSubmitted = false
    private val connectCastPrefix = "laya-connect:"
    private var castPlaySentAtMs: Long? = null
    private var connectCastFailedEntry by mutableStateOf<String?>(null)
    private var castSeekAt = 0.0
    private var castReconcileJob: Job? = null

    private fun publishCastPlayback() =
        engine.setCastPlayback(IosCast.active, transportPlaying)

    private fun updateCastLoadPlay(play: Boolean) {
        castLoadPlay = play
        if (!play) castPlaySentAtMs = null
        publishCastPlayback()
    }

    /** What the receiver can open by itself, or null (with a notice) for a local file or a source that needs headers. */
    private suspend fun castItem(s: Song, patient: Boolean): CastItem? {
        val o = withContext(ioDispatcher) { runCatching { open(s, patient).also { it.pending?.job?.cancel() } }.getOrNull() }
        if (o == null || o.localFile || o.url.startsWith("file:") || (o.sourceName != "YouTube" && o.headers.isNotEmpty())) return null
        return CastItem(o.url, o.mime, s.videoId, s.title, s.artist, s.albumName, s.thumbnailUrl?.takeIf { it.startsWith("http") })
    }

    private fun castLoad(s: Song, at: Long, play: Boolean, reuseQueued: Boolean = true, connect: Boolean = false) {
        val native = IosCast.native ?: return
        if (!connect) castLoading?.takeIf { it.startsWith(connectCastPrefix) }?.let {
            connectCastFailedEntry = it.removePrefix(connectCastPrefix)
        }
        val mediaId = if (connect) connectCastPrefix + requireNotNull(s.queueEntryId) else s.videoId
        castLoading = mediaId
        castLoadPlay = play
        castLoadSubmitted = false
        castPlaySentAtMs = null
        if (connect) isPlaying = false
        isLoading = true
        publishCastPlayback()
        position.report(at)
        pendingMs = null
        if (!connect && reuseQueued && play && at == 0L && native.jumpTo(s.videoId)) {
            castLoadSubmitted = true
            announce()
            castReconcile()
            return
        } // already queued there: instant
        startJob = scope.launch {
            val item = castItem(s, patient = false)
            if (connect && castLoading != mediaId) return@launch
            if (item == null || !IosCast.active || song?.videoId != s.videoId) {
                if (item == null) {
                    if (connect) connectCastFailedEntry = s.queueEntryId
                    IosPlayerHost.showMessage(Res.string.cant_cast_track)
                    castLoading = null
                    castLoadSubmitted = false
                    isLoading = false
                    isPlaying = false
                    publishCastPlayback()
                }
                return@launch
            }
            castLoadSubmitted = true
            if (connect) {
                // A late receiver load must stay paused until this generation has been confirmed.
                native.load(CastItem(item.url, item.mimeType, mediaId, item.title, item.artist, item.album, item.artworkUrl), at, false)
            } else {
                native.load(item, at, castLoadPlay)
            }
            announce()
        }
    }

    internal fun castBegan(resumed: Boolean) {
        val s = song ?: return
        cancelAutoplayWait()
        gaveUpEntry = null
        val playing = isPlaying
        val at = pendingMs ?: position.positionMs
        engine.pause()
        syncTransition()
        IosVolume.setter = { IosCast.native?.setVolume(it) }
        // A session that outlived the app and is already on this track keeps going instead of restarting.
        if (resumed && castTrackId(IosCast.native?.currentMediaId()) == s.videoId) {
            pendingMs = null; castReconcile()
        } else castLoad(s, at, play = playing)
    }

    /** The receiver let go: its place comes back to the phone, paused unless the listener chose "Stop casting" while it played. */
    internal fun castEnded(resumeHere: Boolean) {
        castLoading?.takeIf { it.startsWith(connectCastPrefix) }?.let {
            connectCastFailedEntry = it.removePrefix(connectCastPrefix)
        }
        castLoading = null
        castLoadSubmitted = false
        IosVolume.setter = ::setLocalVolume
        IosVolume.level.value = localVolume()
        val at = position.positionMs
        val was = isPlaying
        isPlaying = false
        isLoading = false
        publishCastPlayback()
        if (song == null) return
        if (resumeHere && was) start(index, at) else pendingMs = at
    }

    private fun castTrackId(mediaId: String?): String? {
        if (mediaId == null || !mediaId.startsWith(connectCastPrefix)) return mediaId
        val entryId = mediaId.removePrefix(connectCastPrefix)
        return queue.firstOrNull { it.queueEntryId == entryId }?.videoId
    }

    internal fun castStatus(mediaId: String?, positionMs: Long, durationMs: Long, state: Int) {
        val loading = castLoading
        val trackId = castTrackId(mediaId)
        if (loading != null) {
            if (!castLoadSubmitted) return
            val connect = loading.startsWith(connectCastPrefix)
            if (state == 5) {
                if (connect) {
                    if (mediaId != null && mediaId != loading) return
                    connectCastFailedEntry = loading.removePrefix(connectCastPrefix)
                }
                castLoading = null; castLoadSubmitted = false; isLoading = false
                isPlaying = false
                publishCastPlayback()
                song?.let { directLookups.remove(it.videoId) }
                IosPlayerHost.showMessage(Res.string.cant_cast_track)
                return
            }
            if (mediaId != loading || state !in 1..2) return
            if (castLoadPlay && state == 2) {
                if (connect && ListenTogether.state.value.inParty) {
                    connectCastFailedEntry = loading.removePrefix(connectCastPrefix)
                    castLoading = null
                    castLoadSubmitted = false
                    isLoading = false
                    publishCastPlayback()
                    return
                }
                val now = MonotonicClock.nowMs()
                val sentAt = castPlaySentAtMs
                if (sentAt == null) {
                    castPlaySentAtMs = now
                    IosCast.native?.play()
                    return
                }
                // Cast republishes its last status while Play is in flight. Connect owns its handoff timeout.
                if (connect || now - sentAt < 3_000L) return
            }
            if (!castLoadPlay && state == 1) {
                IosCast.native?.pause()
                return
            }
            castLoading = null
            castLoadSubmitted = false
            castPlaySentAtMs = null
            castReconcile()
        } else if (mediaId != null && trackId == null) {
            return
        } else if (trackId != null && trackId != song?.videoId) { // the receiver moved on by itself, or its own remote did
            val to = queue.indices.filter { queue[it].videoId == trackId }.minByOrNull { kotlin.math.abs(it - index) } ?: return
            beginEntry(queue[to])
            index = to
            NerdStats.onTrackTransition(trackId)
            IosPlayerStore.saveQueue(queue, index)
            announce()
            castReconcile()
            topUpAutoplay()
            party.onLocalIntent()
        }
        isPlaying = state == 1
        isLoading = state == 3
        publishCastPlayback()
        if (durationMs > 0) this.durationMs = durationMs
        // A seek is asked now and answered a moment later; until then the receiver's clock still reads the old place.
        if (NSDate().timeIntervalSinceReferenceDate - castSeekAt > 1.5) position.report(positionMs)
        if (state == 4) {
            fun advance() = autoNext().let { if (it >= 0) start(it) else isPlaying = false }
            if (autoNext() >= 0 || !continueMix(::advance)) advance()
        }
        IosScrobbler.onTick(song, isPlaying, position.positionMs, this.durationMs)
        if (!isPlaying && song != null) saveState()
    }

    /** Makes the receiver's queue after the playing track match the next few of ours (Android's reconcileOnce). */
    private fun castReconcile() {
        castReconcileJob?.cancel()
        castReconcileJob = scope.launch {
            delay(300) // let the receiver's own status catch up with whatever just changed it
            val native = IosCast.native ?: return@launch
            if (castLoading != null || !IosCast.active) return@launch
            val want = if (AppSettings.repeatMode.value == RepeatModes.ONE) emptyList() else queue.drop(index + 1).take(CAST_AHEAD)
            val have = native.aheadIds()
            var keep = 0
            while (keep < have.size && keep < want.size && have[keep] == want[keep].videoId) keep++
            if (keep == have.size && keep == want.size) return@launch
            if (keep < have.size) native.trimAhead(keep)
            val playing = song?.videoId
            for (next in want.drop(keep)) {
                val item = castItem(next, patient = true) ?: break
                if (!IosCast.active || song?.videoId != playing) return@launch
                native.append(item)
            }
        }
    }

    override fun onProgress(positionMs: Long, durationMs: Long, isPlaying: Boolean, isBuffering: Boolean) {
        if (promoting) return
        if (IosCast.active) { // the receiver owns the clock; a lock-screen Play that woke this engine goes to it instead
            if (isPlaying) { engine.pause(); IosCast.native?.play() }
            return
        }
        if ((handing && isLoading) || autoplayEndJob?.isActive == true) return
        recoveryBudget.progress(positionMs.takeIf { isPlaying && pendingMs == null })
        if (isPlaying) {
            startupRequest = null
            currentTrackSounded = true
            clearSlowStarts()
        }
        song?.let { playbackLog.progress(it.videoId, positionMs, durationMs, isPlaying, isBuffering) }
        if (isPlaying) unproven?.let { (id, configs) ->
            val now = song
            if (now?.videoId != id) return@let
            val proven = IosPlaybackStartPolicy.provenFaults(
                configs, playingOpened?.takeIf { it.first == id }?.second?.servingConfig(),
            )
            if (proven.isEmpty()) return@let
            unproven = null
            val target = playbackMatchTarget(now)
            proven.forEach { config ->
                PlaybackFailures.keep(config, target)
                TrackLog.d("Laya", "${SourceRegistry.config(config)?.displayName ?: "source"} could not start this track and " +
                    "${playingOpened?.second?.sourceName ?: "another source"} could: skipping it for this track for two days", about = id)
            }
        }
        // With a pending start the position is [pendingMs]'s: whatever the engine still holds is not where Play starts.
        if (pendingMs == null) position.report(positionMs)
        // A blend starts the incoming track at its cue, well past 0: a jump the lyrics must take, not steer towards.
        if (advanced) { advanced = false; position.seeks++ }
        this.durationMs = durationMs
        this.isPlaying = isPlaying
        isLoading = isBuffering
        recordListening(isPlaying, durationMs)
        IosScrobbler.onTick(audibleSong(), isPlaying, positionMs, durationMs)
        if (isPlaying && AppSettings.smartFadeEnabled.value && pendingMs == null) syncTransition()
        // Position about every 5 s while playing, and straight away on pause.
        val now = NSDate().timeIntervalSinceReferenceDate.toLong()
        if (pendingMs == null && song != null && (!isPlaying || now - lastSavedAt >= 5)) { lastSavedAt = now; saveState() }
    }

    /** Set by [onAdvancedToNext] until the new track's first reading (see [onProgress]). */
    private var advanced = false

    private var lastListenTickAt = 0L
    /** Last position reported to PlaybackTracker, which closes a play out on it. */
    private var trackedSec = 0L

    /** PlaybackService's sampler: a tick every PROGRESS_SAMPLE_MS while audio plays, and a stop the moment it does not. */
    private fun recordListening(playing: Boolean, durationMs: Long) {
        val now = currentTimeMillis()
        if (!playing) {
            if (lastListenTickAt != 0L) { lastListenTickAt = 0L; ListeningRecorder.onStopped() }
            return
        }
        if (now - lastListenTickAt < LISTEN_SAMPLE_MS) return
        lastListenTickAt = now
        val audible = audibleSong()
        audible?.let { ListeningRecorder.onSample(it, durationMs) }
        // The account's history (PlaybackService's sampler): registers the play once audible, then reports watch time.
        // YouTube mode too: the tracking request goes by YouTube Music's (lists) route, so with the proxy on it is
        // answered even where the music itself is blocked; without one it is declined and nothing is recorded.
        audible?.let { s ->
            trackedSec = position.positionMs / 1000
            PlaybackTracker.onPlaying(s)
            PlaybackTracker.onProgress(s.videoId, trackedSec)
        }
    }

    override fun onAudioFormat(mimeType: String?, sampleRateHz: Int, channels: Int, bitDepth: Int, bitrateKbps: Int) {
        val id = audibleSong()?.videoId ?: return
        val sourceName = playingOpened?.takeIf { it.first == id }?.second?.sourceName
        val lossless = NerdStats.isLosslessMime(mimeType)
        // The resolver's figure first (as Android); AVFoundation's estimate off a half-loaded stream only as a fallback.
        // A lossless source states no bitrate worth trusting; the engine's figure (bytes over runtime) is the measured one.
        val (kbps, provenance) = NerdStats.sourceBitrate(id) { bitrateKbps.takeIf { it > 0 } }
            ?: bitrateKbps.takeIf { it > 0 && lossless }?.let { it to TelemetryProvenance.MEASURED }
            ?: (null to TelemetryProvenance.UNKNOWN)
        playbackLog.event(id, "decoded source=${playbackLog.label(sourceName ?: "unknown")} " +
            "format=${mimeType ?: "unknown"} rateHz=$sampleRateHz channels=$channels " +
            "bitDepth=${bitDepth.takeIf { it > 0 } ?: "unknown"} kbps=${kbps ?: "unknown"} (${provenance.name})")
        println("IosPlayer: decoder reports $mimeType ${sampleRateHz}Hz ${channels}ch ${bitDepth}-bit ${bitrateKbps}kbps; source said ${NerdStats.declaredFormat(id)?.summary ?: "nothing"}")
        NerdStats.publish(
            NerdStats.Snapshot(
                mimeType = mimeType,
                bitrateKbps = kbps,
                sampleRateHz = sampleRateHz.takeIf { it > 0 },
                channels = channels.takeIf { it > 0 },
                bitDepth = bitDepth.takeIf { lossless && it > 0 },
                sourceName = sourceName,
                bitrateProvenance = provenance,
                claimed = NerdStats.declaredFormat(id),
                mediaId = id,
            ),
            NerdStats.currentGeneration,
        )
        IosPlayerHost.outputFormat.value = com.music.laya.ui.player.OutputFormatUi(outputSummary(), (outputRateHz() ?: 0) > 48_000)
    }

    private fun finishAtQueueEnd() {
        isPlaying = false
        isLoading = false
        PlaybackTracker.onPlaybackFinished(trackedSec)
        IosScrobbler.onStopped()
        unloadEndedTrack()
    }

    /** The engine has let go of the track that ran out; it stays shown, and Play starts it again from the top. */
    private fun unloadEndedTrack() {
        if (song == null) return
        // A track ended by the engine's watchdog is only paused there; its late readings would put the bar back at the end.
        if (!IosCast.active) engine.stop()
        pendingMs = 0L
        position.seeks++
        position.report(0)
        saveState()
    }

    private fun advanceAfterTrackEnd() {
        val next = autoNext()
        if (next >= 0) start(next, promote = true) else finishAtQueueEnd()
    }

    override fun onEnded() {
        if (IosCast.active || handing) return
        upgradeJob?.cancel()
        if (pendingVersionRevert != null) {
            pendingSwap = null
            restorePendingVersion()
            engine.cancelPendingSwap()
        }
        song?.let { playbackLog.event(it.videoId, "track ended positionMs=${position.positionMs}") }
        if (sleepAfterTrack) { cancelSleep(); finishAtQueueEnd(); return }
        if (autoNext() >= 0 || (!continueMix(::advanceAfterTrackEnd) && !continueAutoplay(::advanceAfterTrackEnd))) {
            advanceAfterTrackEnd()
        }
        party.onLocalIntent()
    }

    override fun onAdvancedToNext(preparation: Long) {
        if (IosCast.active || handing || preloaded !in queue.indices) return
        upgradeJob?.cancel()
        startupRequest = null
        currentTrackSounded = false
        if (preloaded != index) {
            cancelAutoplayWait()
        }
        beginEntry(queue[preloaded])
        entryFailures.clear() // repeat-one advances to the entry it is on
        clearSlowStarts()
        unproven = null
        pendingSwap = null
        restorePendingVersion()
        refusedAutoVersionEntries.clear()
        ListeningRecorder.onStopped()
        PlaybackTracker.onTrackChanged(trackedSec)
        trackedSec = 0
        index = preloaded
        val currentSong = song
        val advancedPrep = queuedPreparations[preparation]
        val queuedCandidate = advancedPrep
            ?: queuedNext?.takeIf { it.song.videoId == currentSong?.videoId }
            ?: preparedNext?.takeIf { it.song.videoId == currentSong?.videoId }
        val queued = queuedCandidate?.opened ?: queuedOpened?.takeIf { it.first == currentSong?.videoId }?.second
        clearPreparations(queued)
        val wrongTrack = currentSong != null && advancedPrep != null && (
            advancedPrep.song.videoId != currentSong.videoId ||
                (currentSong.queueEntryId != null && advancedPrep.song.queueEntryId != currentSong.queueEntryId)
            )
        val policyInvalid = currentSong != null && queuedCandidate != null &&
            !queuedCandidate.policy.allowsPlaying(
                nextPolicy(currentSong), queuedCandidate.opened.sourceConfigId, queuedCandidate.opened.localFile,
                queuedCandidate.opened.format?.kbps,
            )
        if (wrongTrack || policyInvalid) {
            queued?.let(::cancelDiscardedPreparation)
            queuedOpened = null
            engine.pause()
            if (sleepAfterTrack) {
                cancelSleep()
                pendingMs = 0L
                position.seeks++
                position.report(0)
                IosPlayerStore.saveQueue(queue, index)
                announce()
                return
            }
            start(index)
            return
        }
        if (sleepAfterTrack) { cancelSleep(); engine.pause() }
        NerdStats.onTrackTransition(song?.videoId)
        // A gapless or blended start never went through hand(next = false): what it plays is noted here.
        playingOpened = if (currentSong != null && queued != null) currentSong.videoId to queued else null
        queuedOpened = null
        playingFromSource = queued != null && queued.sourceName != "YouTube" && !queued.url.startsWith("file:")
        val now = song
        now?.let { playbackLog.start(it.videoId, 0, "queue advanced") }
        if (now != null && queued != null) {
            val fromAddon = queued.sourceName != "YouTube" && !IosDeviceAudio.isImported(now.videoId) && !now.isLocalFile
            if (fromAddon) offSite += now.videoId else offSite -= now.videoId
            recordStream(now, queued)
            recordNerdStats(now, queued)
            recordAcceptedLossless(now, queued)
            watchUpgrade(now, queued) // a gapless start gets the second look a tapped one does
        }
        position.report(0)
        advanced = true
        transitionAtMs = -1 // the last track's fade; this one's is planned on its ticks
        IosPlayerStore.saveQueue(queue, index)
        announce()
        preResolveNext()
        topUpAutoplay()
        party.onLocalIntent()
    }

    private var loopbackRetryFor: String? = null
    private var loopbackRetryAtMs = 0L

    private fun clearSlowStarts() {
        slowStarts.clear()
        patientSlowStart = false
    }

    private fun Opened.servingConfig() = IosPlaybackStartPolicy.servingConfig(sourceConfigId, configId)

    override fun onSlowPlaybackStart(request: IosPlaybackRequest) {
        if (handing || startupRequest?.id != request.id || IosCast.active) return
        val failed = song ?: return
        val opened = playingOpened?.takeIf { it.first == failed.videoId }?.second ?: return
        val at = pendingMs ?: position.positionMs
        val servedBy = opened.servingConfig()
        if (slowStarts.any { it.servingConfig() == servedBy && (servedBy != null || it.sourceName == opened.sourceName) }) {
            retryWithPatientSource(failed, at, request)
            return
        }
        slowStarts += opened
        val resumeAt = lastSeek.resumePoint(versionEntryKey(failed), at)
        LosslessOutcomes.withdrawDelivery(failed.videoId)
        NerdStats.clearDeclared(failed.videoId)
        playbackLog.event(failed.videoId, "slow FLAC start; trying another source")
        isLoading = true
        upgradeJob?.cancel()
        startJob?.cancel()
        startJob = scope.launch {
            finishAddonFallback(failed, failed.queueEntryId, opened.sourceName, "slow FLAC start", 0, entryFailures.sources, resumeAt, request)
        }
    }

    override fun onPlaybackNeedsReload(positionMs: Long, resume: Boolean) {
        if (handing || song == null || IosCast.active) return
        pendingSwap = null
        restorePendingVersion()
        val failed = song ?: return
        val at = pendingMs ?: positionMs.takeIf { it >= 0 } ?: position.positionMs
        cancelNextJob()
        upgradeJob?.cancel()
        if (resume) {
            isPlaying = false
            recover(failed, "audio deck reload", httpStatus = 0, at = at)
        } else {
            startJob?.cancel()
            startJob = null
            startupRequest = null
            pendingMs = at
            isLoading = false
            isPlaying = false
            position.report(at)
            saveState()
            engine.seekTo(at) // nothing is loaded: only the lock screen reads it
            announce()
        }
    }

    override fun onError(message: String, httpStatus: Int) {
        if (handing || IosCast.active) return
        pendingSwap = null
        restorePendingVersion()
        println("IosPlayer: $message ($httpStatus)")
        val failed = song ?: run { isLoading = false; return }
        val opened = playingOpened?.takeIf { it.first == failed.videoId }?.second
        // The link may be what failed: the next attempt asks the source for a fresh one.
        directLookups.remove(failed.videoId)
        if (opened?.sourceTrackId != null) {
            opened.servingConfig()?.let { SourceRegistry.forgetStream(it, opened.sourceTrackId, opened.url) }
        }
        if (patientSlowStart) {
            clearSlowStarts()
            return giveUp(failed, position.positionMs)
        }
        if (failed.isLocalFile || IosDeviceAudio.isImported(failed.videoId)) return giveUp(failed, pendingMs ?: position.positionMs)
        LosslessOutcomes.withdrawDelivery(failed.videoId)
        // Our own loopback HLS server not answering (-1004 on 127.0.0.1) is not the source's fault: revive locally first.
        val loopbackDown = "-1004" in message && opened != null && IosLongStream.isLoopback(opened.url)
        val failedEntry = failed.queueEntryId
        val entryKey = failedEntry ?: failed.videoId
        val nowMs = com.music.laya.data.MonotonicClock.nowMs()
        val canRetryLoopback = loopbackDown &&
            IosLongStream.revive != null &&
            !(loopbackRetryFor == entryKey && nowMs - loopbackRetryAtMs < LOOPBACK_RETRY_COOLDOWN_MS)
        if (canRetryLoopback && opened != null) {
            loopbackRetryFor = entryKey
            loopbackRetryAtMs = nowMs
            val resumeAt = lastSeek.resumePoint(entryKey, pendingMs ?: position.positionMs)
            val request = startupRequest ?: playbackRequest()
            isLoading = true
            upgradeJob?.cancel()
            startJob?.cancel()
            startJob = scope.launch {
                val revivedUrl = try {
                    withContext(ioDispatcher) { IosLongStream.revive?.invoke(opened.url) }
                } catch (cancelled: kotlinx.coroutines.CancellationException) {
                    throw cancelled
                } catch (_: Exception) {
                    null
                }
                if (!isActive || IosCast.active || song?.queueEntryId != failedEntry || song?.videoId != failed.videoId) return@launch
                if (revivedUrl != null) {
                    playbackLog.event(failed.videoId, "loopback HLS revived; retrying ${playbackLog.label(opened.sourceName)}")
                    TrackLog.w("Laya", "loopback HLS listener dropped; retrying ${opened.sourceName} locally", about = failed.videoId)
                    hand(failed, opened.withUrl(revivedUrl), next = false, request = request)
                    bindKaraoke()
                    resumeAt().takeIf { it > 0 }?.let { engine.seekTo(it) }
                    preResolveNext()
                    return@launch
                }
                if (!allowsAddons(failed) || !offSite.remove(failed.videoId)) {
                    recover(failed, "$message ($httpStatus)", httpStatus, resumeAt())
                    return@launch
                }
                val via = NerdStats.exactSourceFor(failed.videoId) ?: opened.sourceName
                val excluded = entryFailures.sources + listOfNotNull(opened.servingConfig())
                NerdStats.clearDeclared(failed.videoId)
                finishAddonFallback(failed, failedEntry, via, message, httpStatus, excluded, resumeAt, request)
            }
            return
        }
        // A source that failed after being picked is not asked again (Android's PlaybackFallback). The next enabled
        // source that has the track is, in the user's order, before YouTube: a picked Qobuz row whose file would not
        // download went straight to YouTube even with the track on Tidal, and to silence when YouTube had none.
        if (!allowsAddons(failed) || !offSite.remove(failed.videoId)) {
            if (slowStarts.isNotEmpty() && opened?.sourceName == "YouTube") {
                retryWithPatientSource(failed, pendingMs ?: position.positionMs, startupRequest ?: playbackRequest())
                return
            }
            return recover(failed, "$message ($httpStatus)", httpStatus)
        }
        val via = NerdStats.exactSourceFor(failed.videoId) ?: "source"
        val servedBy = opened?.servingConfig()
        when (IosPlaybackStartPolicy.sourceFailure(loopbackDown, opened?.direct == true, servedBy, entryFailures.direct)) {
            SourceFailure.NOT_ITS_FAULT -> Unit
            SourceFailure.FRESH_ATTEMPT -> {
                servedBy?.let(entryFailures.direct::add)
                playbackLog.event(failed.videoId, "direct stream failed; asking for a fresh link httpStatus=$httpStatus")
                TrackLog.w("Laya", "$via's direct stream failed: $message ($httpStatus), asking for a fresh link", about = failed.videoId)
                return start(index, pendingMs ?: position.positionMs, startupRequest ?: playbackRequest(), recovering = true)
            }
            SourceFailure.RECORD -> servedBy?.let { config ->
                entryFailures.sources.add(config)
                PlaybackFailures.record(config, playbackMatchTarget(failed)) // and skipped for this track for an hour
                // Never started there, and not a rate limit: if another source now plays it, the fault was this source's
                // own and is kept across launches (onProgress). A dead network fails every source and proves nothing.
                if (httpStatus != 429 && position.positionMs < 1_000) {
                    unproven = failed.videoId to ((unproven?.takeIf { it.first == failed.videoId }?.second ?: emptySet()) + config)
                }
            }
        }
        val excluded = if (loopbackDown) entryFailures.sources + listOfNotNull(servedBy) else entryFailures.sources.toSet()
        NerdStats.clearDeclared(failed.videoId)
        val resumeAt = lastSeek.resumePoint(entryKey, position.positionMs)
        val request = startupRequest ?: playbackRequest()
        isLoading = true
        upgradeJob?.cancel()
        startJob?.cancel()
        startJob = scope.launch {
            finishAddonFallback(failed, failedEntry, via, message, httpStatus, excluded, resumeAt, request)
        }
    }

    private suspend fun finishAddonFallback(
        failed: Song,
        failedEntry: String?,
        via: String,
        message: String,
        httpStatus: Int,
        excluded: Set<String>,
        resumeAt: () -> Long,
        request: IosPlaybackRequest,
    ) {
        val outcome = SourceResolver.beginLosslessOutcome(failed.videoId, null, speculative = true)
        runCatching {
            val excludedForStart = excluded + slowStarts.mapNotNull { it.servingConfig() }
            var completed = false
            val other = if (!allowsAddons(failed)) null else withContext(ioDispatcher + outcome) {
                withTimeoutOrNull(OTHER_SOURCE_TIMEOUT_MS) {
                    SourceResolver.otherSourceFor(
                        playbackMatchTarget(failed), excludedForStart,
                        losslessSourcesOnly = usesRegularYouTube(failed), respectSourceOrder = true,
                    ).also { completed = true }
                }
            }
            if (!completed && allowsAddons(failed)) outcome.overall(LosslessMissReason.TIMEOUT)
            val o = if (other != null) {
                val (source, stream) = other
                playbackLog.event(failed.videoId, "source fallback from=${playbackLog.label(via)} to=${playbackLog.label(source.displayName)} httpStatus=$httpStatus")
                TrackLog.w("Laya", "$via failed to play: $message ($httpStatus), trying ${source.displayName}", about = failed.videoId)
                withContext(ioDispatcher) { fromSource(stream) }
            } else {
                if (slowStarts.any { it.sourceName == "YouTube" }) {
                    if (song?.queueEntryId == failedEntry && song?.videoId == failed.videoId) {
                        retryWithPatientSource(failed, resumeAt(), request)
                    }
                    return
                }
                playbackLog.event(failed.videoId, "source fallback from=${playbackLog.label(via)} to=YouTube httpStatus=$httpStatus")
                TrackLog.w("Laya", "$via failed to play: $message ($httpStatus), falling back to YouTube", about = failed.videoId)
                withContext(ioDispatcher) { youtubeFallback(failed) }
            }
            if (IosCast.active || song?.queueEntryId != failedEntry || song?.videoId != failed.videoId) return
            o.losslessLookup = outcome
            hand(failed, o, next = false, request = request)
            bindKaraoke()
            resumeAt().takeIf { it > 0 }?.let { engine.seekTo(it) }
            preResolveNext()
        }.onFailure {
            if (it is kotlinx.coroutines.CancellationException || !kotlinx.coroutines.currentCoroutineContext().isActive ||
                IosCast.active || song?.queueEntryId != failedEntry || song?.videoId != failed.videoId
            ) return@onFailure
            outcome.activate()
            isLoading = false
            TrackLog.w("Laya", "fallback after $via failed (${it::class.simpleName})", about = failed.videoId)
            if (slowStarts.isNotEmpty()) retryWithPatientSource(failed, resumeAt(), request)
            else if (usesRegularYouTube(failed)) recover(failed, "fallback after $via failed", httpStatus, resumeAt())
            else giveUp(failed, resumeAt())
        }
    }

    private fun retryWithPatientSource(failed: Song, at: Long, request: IosPlaybackRequest) {
        val opened = slowStarts.first()
        clearSlowStarts()
        patientSlowStart = true
        isLoading = true
        hand(failed, opened, next = false, request = request, allowSlowStart = true)
        bindKaraoke()
        if (at > 0L) engine.seekTo(at)
        preResolveNext()
    }

    /**
     * A track that broke (a dropped connection, a refused URL) starts again where it stopped, with a fresh
     * URL when the old one was refused. It is never skipped: after [MAX_RECOVERIES] it waits, paused, for Play.
     */
    private fun recover(failed: Song, reason: String, httpStatus: Int, at: Long = pendingMs ?: position.positionMs) {
        if (IosCast.active) return
        unproven = null // whatever was tried in its place failed as well, so no one source is at fault
        playingOpened?.takeIf { it.first == failed.videoId }?.second?.url?.let { url ->
            if (usesRegularYouTube(failed)) IosRegularYouTube.discardAudio(failed.videoId, url)
            if (httpStatus > 0) StreamResolver.onPlaybackRefused(url, httpStatus) else StreamResolver.onPlaybackStalled(url)
        }
        startJob?.cancel()
        // Only native playback can confirm the end. durationMs can be the seekbar's estimate.
        val attempt = recoveryBudget.nextAttempt()
        if (attempt == null) {
            TrackLog.w("Laya", "gave up after $MAX_RECOVERIES retries: $reason", about = failed.videoId)
            return giveUp(failed, at)
        }
        playbackLog.event(failed.videoId, "playback recovery positionMs=$at httpStatus=$httpStatus priorRetries=${attempt - 1}")
        TrackLog.w("Laya", "playback broke ($reason); retry $attempt at ${at} ms", about = failed.videoId)
        isLoading = true
        val failedEntry = song?.queueEntryId
        val generation = dismissalGeneration
        val request = startupRequest ?: playbackRequest()
        val resumeAt = lastSeek.resumePoint(versionEntryKey(failed), at)
        startJob = scope.launch {
            delay(attempt * 1000L)
            if (!IosCast.active && generation == dismissalGeneration && song?.queueEntryId == failedEntry && song?.videoId == failed.videoId) {
                start(index, resumeAt(), request, recovering = true)
            }
        }
    }

    /**
     * Nothing will play [failed] for now: silence under its own title at [at], one notice, and Play (or a relaunch)
     * tries it again there. After a failed [start] the track before it is still sounding until the stop here.
     */
    private fun giveUp(failed: Song, at: Long, notice: String? = null) {
        if (IosCast.active) return
        cancelNextJob()
        upgradeJob?.cancel()
        clearPreparations()
        queuedOpened = null
        pendingSwap = null
        engine.stop()
        noTransition()
        unproven = null
        recoveryBudget.reset()
        gaveUpEntry = versionEntryKey(failed)
        pendingMs = at
        playingOpened = null
        playingFromSource = false
        startupRequest = null
        handing = false
        isPlaying = false
        isLoading = false
        if (durationMs <= 0) durationMs = failed.durationMillis()
        position.report(at)
        // The stop swallows the engine's own paused reading, which closes the listening record and the scrobble.
        onProgress(at, durationMs, isPlaying = false, isBuffering = false)
        // Nothing will play it: no "upgrading quality" left on the screen while the other sources' lookup ends.
        NerdStats.onLosslessRaceEnd(failed.videoId)
        saveState()
        engine.seekTo(at) // nothing is loaded: only the lock screen reads it
        announce()
        if (notice != null) IosPlayerHost.showMessage(notice) else IosPlayerHost.showMessage(Res.string.couldnt_play_song, failed.title)
    }

    override fun onVolumeChanged(level: Float) {
        if (!IosCast.active && !AppSettings.independentVolume.value) IosVolume.level.value = level
    }

    /** The volume bar's level on this phone: the app's own with "In-app volume" on, the system's otherwise. */
    private fun localVolume(): Float =
        if (AppSettings.independentVolume.value) AppSettings.appVolume.value else engine.systemVolume()

    private fun setLocalVolume(level: Float) {
        if (AppSettings.independentVolume.value) AppSettings.setAppVolume(level) else engine.setSystemVolume(level)
    }
    // The lock screen, Control Center and headphones are the listener's own buttons: they go where the app's do, so
    // a party hears them. Straight to the engine, a pause was undone by the next reconcile within a second.
    override fun onRemotePlayPause(play: Boolean) = setPlaying(play)
    override fun onRemoteTogglePlayPause() = togglePlayPause()
    override fun onRemoteSeek(positionMs: Long) = seekTo(positionMs)
    override fun onSystemPause() {
        song?.let { playbackLog.event(it.videoId, "system pause positionMs=${position.positionMs}") }
        dropPendingStart()
        party.onSystemPause()
    }

    override fun onPlaybackDiagnostic(message: String) {
        song?.let { playbackLog.event(it.videoId, message) }
    }
    override fun onRemoteNext() = next()
    override fun onRemotePrevious() = previous()
    override fun onRemoteLike() { onRemoteLike?.invoke() }

    /** The app's own like toggle, for the lock screen's Like / Favorite. Set by the UI, which owns likes. */
    var onRemoteLike: (() -> Unit)? = null
    fun setLockScreenLike(available: Boolean, liked: Boolean) = engine.setLikeState(available, liked)
}

/** The member a party's AutoPlay queue comes from: the host, else the lowest id among those connected. */
/** The lock screen and Control Center cover: a Pro Max's lock screen is 1290 px across. */
private const val LOCK_SCREEN_ART_PX = 1200

/** PlaybackService.PROGRESS_SAMPLE_MS: the listening record is fed on this beat. */
private const val LISTEN_SAMPLE_MS = 5_000L

private fun partyAutoplaySupplier(party: ListenTogether.State): String? {
    val host = party.members.firstOrNull { it.isHost && it.connected }?.memberId
    if (party.hostOnlyControl) return host
    return host ?: party.members.asSequence().filter { it.connected }.minByOrNull { it.memberId }?.memberId
}
