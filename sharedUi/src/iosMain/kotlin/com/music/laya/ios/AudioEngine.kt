package com.music.laya.ios

class IosPlaybackRequest(val id: String, val uptime: Double)

internal object IosPlaybackStartPolicy {
    fun allowSlowStart(hasSounded: Boolean, patient: Boolean) = hasSounded || patient
    fun servingConfig(sourceConfigId: String?, configId: String?) = sourceConfigId ?: configId
    fun retryRecordedPick(explicit: Boolean, pickedMix: String?, recorded: Boolean) =
        explicit && pickedMix == null && recorded

    /** Whether the current [entry] is the one playback gave up on: only the listener's own Play starts that again. */
    fun awaitsListener(gaveUpEntry: String?, entry: String?, pending: Boolean) =
        pending && gaveUpEntry != null && gaveUpEntry == entry

    /** Whether Play on a given-up [track] only catches up with a party that is still playing it. */
    fun rejoinsParty(awaitsListener: Boolean, partyPlaying: Boolean, partyTrack: String?, track: String?) =
        awaitsListener && partyPlaying && track != null && partyTrack == track

    /** Of the [unproven] sources, those shown at fault by the copy from [serving] playing; one of them playing shows nothing. */
    fun provenFaults(unproven: Set<String>, serving: String?): Set<String> =
        if (serving in unproven) emptySet() else unproven

    /** What a stream that failed in the player says about the source [config] that served it. */
    fun sourceFailure(loopbackDown: Boolean, direct: Boolean, config: String?, directFailed: Set<String>) = when {
        loopbackDown || config == null -> SourceFailure.NOT_ITS_FAULT
        direct && config !in directFailed -> SourceFailure.FRESH_ATTEMPT
        else -> SourceFailure.RECORD
    }
}

/** Which sources failed for one queue entry: kept while that entry restarts, dropped when another one starts. */
internal class EntryFailures {
    private var entry: String? = null
    /** Source configs that failed to play it. */
    val sources = mutableSetOf<String>()
    /** Direct Source Stream's sources that already had their fresh attempt at it (see IosPlayer.onError). */
    val direct = mutableSetOf<String>()

    /** [next] is the entry starting; true when it is not the one these are about, however the queue came to hold it. */
    fun begin(next: String): Boolean {
        if (next == entry) return false
        entry = next
        clear()
        return true
    }

    fun clear() {
        sources.clear()
        direct.clear()
    }
}

/** The last seek asked for, so one made while a start or retry is still looking up or waiting is not lost to it. */
internal class LastSeek {
    private var entry: String? = null
    private var ms = 0L
    private var count = 0

    fun record(entry: String, ms: Long) {
        this.entry = entry
        this.ms = ms
        count++
    }

    /** For an attempt at [entry] beginning now from [at]: read when it is ready, the last seek in that entry since, else [at]. */
    fun resumePoint(entry: String, at: Long): () -> Long {
        val before = count
        return { if (count != before && this.entry == entry) ms else at }
    }
}

internal class RecoveryBudget(private val limit: Int) {
    private var attempts = 0
    private var lastPlayingMs: Long? = null

    fun nextAttempt(): Int? {
        lastPlayingMs = null
        return if (attempts < limit) ++attempts else null
    }

    fun progress(playingMs: Long?) {
        val previous = lastPlayingMs
        if (playingMs != null && previous != null && playingMs > previous) attempts = 0
        lastPlayingMs = playingMs
    }

    fun reset() {
        attempts = 0
        lastPlayingMs = null
    }
}

internal enum class SourceFailure {
    /** Our own loopback server went, or no source served it. */
    NOT_ITS_FAULT,
    /** A direct stream's first failure: its link may only have expired. */
    FRESH_ATTEMPT,
    RECORD,
}

/**
 * The audio output, implemented in Swift on AVFoundation (iosApp/iosApp/AudioEngine.swift)
 * and handed to Kotlin through `MainViewController(engine)`. Kotlin decides what plays,
 * Swift plays URLs and owns the audio session, interruptions and the lock screen.
 */
interface AudioEngine {
    /** Start [url] from the beginning, dropping anything queued. Each HTTP request carries [headers] and asks for at most [chunkBytes]. */
    fun play(url: String, headers: Map<String, String>, mimeType: String, contentLength: Long, chunkBytes: Long, fileDurationMs: Long, request: IosPlaybackRequest, path: String, allowSlowStart: Boolean = false)

    /** Queue the track after the current one so it starts gaplessly, even with the screen locked. */
    fun setNext(url: String, headers: Map<String, String>, mimeType: String, contentLength: Long, chunkBytes: Long, fileDurationMs: Long, preparation: Long)
    /** Main thread only. Takes the prepared item without emitting an automatic queue-advance callback. */
    fun promoteNext(preparation: Long, request: IosPlaybackRequest): Boolean
    /** Clear the upcoming item, optionally aborting an in-progress handoff. */
    fun clearNext(cancelTransition: Boolean = false)

    /**
     * Replace the playing track with another copy of it at the same position, without stopping the audio: the copy loads in
     * the background and crossfades in when it lines up. The old copy plays on if that never happens (a seek, a pause, a failure).
     */
    fun swapCurrent(
        url: String,
        headers: Map<String, String>,
        mimeType: String,
        contentLength: Long,
        chunkBytes: Long,
        minRemainingMs: Long,
    )

    /** Cancels an in-flight source/version swap, keeping the current deck's play/pause state unchanged. */
    fun cancelPendingSwap()

    /**
     * How the queued next track follows the playing one: a crossfade of [fadeMs] (0 = plain gapless), starting when the
     * playing track reaches [startMs] (-1 = so that it ends with the track; [fadeMs] is then kept to a third of it),
     * with the next track cued to [cueMs] and played at [rate] times the chosen speed (the playing one at [outRate] times, from the fade's start).
     * Sticks until play() or stop().
     */
    fun setTransition(startMs: Long, fadeMs: Long, cueMs: Long, rate: Float, outRate: Float)

    fun pause()
    fun resume()
    fun seekTo(positionMs: Long, request: IosPlaybackRequest? = null)
    fun stop()
    fun cancelPendingStart()
    fun dismissNowPlaying()

    /** Playback rate with pitch preserved. */
    fun setSpeed(speed: Float)

    /** The equaliser curve, one entry per EqLayout slot (the slot shapes and centres are fixed on both sides). */
    fun setEqualizer(gainsDb: List<Float>, qs: List<Float>, preampDb: Float, balance: Float)

    /** Which effects need the audio tap: reverb / karaoke / spatial widening ([IosDsp]), and skip silence (Swift measures and speeds through the gap). */
    fun setEffects(dsp: Boolean, skipSilence: Boolean)

    fun setNowPlaying(trackId: String, title: String, artist: String, album: String?, artworkUrl: String?)
    fun setCastPlayback(active: Boolean, playing: Boolean)
    fun supportsNowPlayingCanvas(): Boolean
    fun setNowPlayingCanvas(trackId: String, clipUrl: String?)
    fun setQueueCapabilities(hasNext: Boolean, hasPrevious: Boolean)

    /** The lock screen's Like / Favorite: offered only when [available] (signed in, an online YouTube track), filled when [liked]. */
    fun setLikeState(available: Boolean, liked: Boolean)
    fun setListener(listener: AudioEngineListener?)

    /** The system output volume, 0..1. iOS only lets an app set it through a (hidden) MPVolumeView slider. */
    fun systemVolume(): Float
    fun setSystemVolume(level: Float)
    /** The app's own level, 0..1, on top of everything the engine plays ("In-app volume"); 1 leaves it to the system. */
    fun setAppVolume(level: Float)

    /** [portName, portType, sampleRateHz, outputChannels, ioBufferMs] of the audio session's current output route. */
    fun outputRoute(): List<String>

    /** Shareable diagnostics for the associated stream, including network observations where available. */
    fun playbackDiagnostics(streamUrl: String?): List<String>
    /** The Song cache limit (AppSettings.audioCacheLimitBytes); the folder is trimmed to it at once. */
    fun setCacheLimit(bytes: Long)
    /** Every cached stream and assembled track nothing is playing. */
    fun clearCache()
}

interface AudioEngineListener {
    /** Main thread, a few times a second while something is loaded. */
    fun onProgress(positionMs: Long, durationMs: Long, isPlaying: Boolean, isBuffering: Boolean)
    fun onEnded()
    fun onAdvancedToNext(preparation: Long)

    /**
     * Main thread. Checked immediately before native takeover; returning false refuses the swap so a source disabled
     * or disallowed mid-load never takes over.
     */
    fun canCommitSourceSwap(): Boolean = true

    /**
     * Main thread. A [AudioEngine.swapCurrent] ended: [applied] when the copy took over, false when the engine stayed
     * on the playing copy (refused, failed to load, could not line up). Not called when a stop or new track drops it.
     */
    fun onSourceSwap(applied: Boolean, windowMissed: Boolean)

    /** The current item's decoded format once it is ready (0 where unknown): [mimeType] in Media3's naming, e.g. audio/mp4a-latm. */
    fun onAudioFormat(mimeType: String?, sampleRateHz: Int, channels: Int, bitDepth: Int, bitrateKbps: Int)

    /** Main thread. Only shareable fields such as a seek position or native error code. */
    fun onPlaybackDiagnostic(message: String)

    /** [httpStatus] is the googlevideo status that caused it, or 0 when it was not an HTTP refusal. */
    fun onError(message: String, httpStatus: Int)
    fun onSlowPlaybackStart(request: IosPlaybackRequest)
    /** Playback must reload without blaming the source. A negative position means the native clock was lost. */
    fun onPlaybackNeedsReload(positionMs: Long, resume: Boolean)
    /** Hardware keys, Control Center or our own slider moved the system volume. */
    fun onVolumeChanged(level: Float)
    /** Lock screen, Control Center, headphones, or the system handing the audio back after a call. */
    fun onRemotePlayPause(play: Boolean)
    fun onRemoteTogglePlayPause()
    /** Main thread. Whether Play has something to start with no item loaded here: a stopped or restored track, a cast, a start in flight. */
    fun canResumePlayback(): Boolean
    fun onRemoteSeek(positionMs: Long)
    /** The system paused the audio without the listener asking: a call, Siri, the headphones coming out. */
    fun onSystemPause()
    fun onRemoteNext()
    fun onRemotePrevious()
    /** Like / Favorite tapped on the lock screen or Control Center: toggles the playing track's like. */
    fun onRemoteLike()
}
