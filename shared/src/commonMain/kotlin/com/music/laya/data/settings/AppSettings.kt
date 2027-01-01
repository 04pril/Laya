package com.music.laya.data.settings

import com.music.laya.data.TrackLog
import com.music.laya.data.lyrics.LyricsSource
import com.music.laya.playback.AutoMixArtworkPreferences
import com.music.laya.playback.EqLayout
import com.music.laya.playback.EqualizerPreset
import com.music.laya.playback.ReverbSettings
import com.my.kizzy.rpc.UserInfo
import com.russhwolf.settings.Settings
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import okio.ByteString.Companion.encodeUtf8


/**
 * PCM format requested from Media3's AudioTrack sink.
 *
 * FLOAT_32 is not a cosmetic "hi-res" switch: it makes Media3 convert
 * high-resolution integer PCM to IEEE-754 float and configure AudioTrack for
 * PCM_FLOAT. Android may still route/resample it according to the selected
 * output device, which is why the player exposes the negotiated format.
 */
enum class OutputPcmMode(val label: String) {
    PCM_16("16-bit PCM"),
    FLOAT_32("32-bit float"),
}

/**
 * Which exclusive output, if any, a track is sent to unchanged. Declared in
 * the order the settings picker lists them; persisted by name, so the order
 * can change freely.
 *
 * Bit-perfect output bypasses the equalizer, loudness normalization,
 * crossfade, Automix, playback speed and software volume: any of them would
 * change the samples. Volume belongs to the DAC.
 *
 * Android only; see com.music.laya.playback.audio.bitperfect.BitPerfectOutput.
 */
enum class BitPerfectMode {
    OFF,

    /**
     * Laya's own USB Audio Class driver on libusb: any Android version,
     * volume set on the DAC itself. Requires USB permission.
     */
    USB_DIRECT,

    /** An AAudio exclusive stream to a built-in DAC, for digital audio players. */
    DAP_EXCLUSIVE,

    /** Android 14's bit-perfect mixer for a USB DAC. */
    USB_ANDROID,
}

/**
 * What to keep when a track is saved to the device.
 *
 * Deliberately not [AudioQuality]. That enum budgets a *stream*, and is priced
 * per hour because the same bytes are spent again on every replay. A download is
 * the opposite trade — paid for once, kept, played from disk forever after — so
 * the figure that decides it is what one track costs, and the rung worth
 * defaulting to is the top one rather than the cheap one.
 *
 * The rungs themselves differ too. On the YouTube fallback path a download is
 * Opus-in-WebM (see
 * [StreamResolver.resolveForDownload][com.music.laya.data.innertube.StreamResolver.resolveForDownload]),
 * while configured sources can supply their own AAC or lossless copy. And
 * [LOSSLESS] has no streaming counterpart at all: it is the only rung that lets
 * a configured source's bit-exact file end up as a file on disk.
 */
enum class DownloadQuality(
    /** Ceiling for the YouTube Opus ladder. [Int.MAX_VALUE] means "whichever rung is best". */
    val maxKbps: Int,
    val label: String,
    val detail: String,
    /** Roughly what one four-minute track costs at this rung, sans unit context. */
    val perTrack: String,
    /** Whether a source's bit-exact file is worth keeping, or a transcode will do. */
    val keepsLossless: Boolean,
) {
    STANDARD(128, "Standard", "~128 kbps Opus · fits more on the device", "~4 MB", false),
    HIGH(Int.MAX_VALUE, "High", "Best audio on offer; source quality first", "~8 MB", false),
    LOSSLESS(
        Int.MAX_VALUE,
        "Lossless",
        "Bit-exact if a source has it, best Opus if not",
        "~35 MB",
        true,
    ),
}

enum class ThemeMode(val label: String) {
    SYSTEM("System"), LIGHT("Light"), DARK("Dark")
}

/**
 * Which of the equaliser's two tabs is driving the sound.
 *
 * One at a time rather than both at once: they are two ways of describing the
 * same curve, and summing them would mean a tone pad sitting at dead centre
 * still quietly altering whatever the sliders said.
 */
enum class EqualizerMode {
    /** The tone pad: tilt, contour, and how wide each is. */
    DYNAMIC,

    /** Seven sliders and a preset list. */
    MANUAL,
}

enum class LyricsDisplayMode { Original, Romanized, Translated }

/** Stable persisted ordering for each on-device music library. */
enum class LocalMusicSort {
    TITLE_ASC,
    TITLE_DESC,
    DATE_ADDED,
    DATE_MODIFIED,
}

/**
 * Ordering for the track list on an album or playlist page — the same idea as
 * the Downloads folder's sort, with a date option for the one thing a
 * catalogue row can still be dated by: the position it sits at. A playlist's
 * running order is the order songs were added in — YouTube Music appends each
 * addition at the foot — so read backwards it *is* a date order, newest first.
 * DetailScreen.kt holds the sort itself. Persisted app-wide rather than per
 * page: one choice, kept until the user makes another.
 */
enum class SongSort {
    DEFAULT,
    TITLE_ASC,
    TITLE_DESC,
    DATE_ADDED_ASC,
    DATE_ADDED_DESC,
}

/**
 * App settings, backed by SharedPreferences and exposed as flows.
 *
 * PlaybackService runs in the same process as the UI, so it observes these
 * same flows and applies changes to the live ExoPlayer instance immediately —
 * no restart, no rebinding.
 */
/**
 * The few things [AppSettings] needs from the platform: the encrypted secrets, the
 * build-time defaults, and side effects that live in app code. Open with no-op
 * defaults so a platform without those features (iOS, for now) passes `AppSettingsHost()`.
 */
open class AppSettingsHost {
    open var webdavPassword: String? = null
    open var smbPassword: String? = null
    open var discordToken: String? = null
    open fun saveDiscordToken(value: String?): Boolean {
        discordToken = value
        return true
    }
    open val managesTranslationSecrets: Boolean = false
    open var microsoftTranslatorKey: String? = null
    open var geminiApiKey: String? = null
    open var claudeApiKey: String? = null
    open fun saveTranslationSecret(key: String, value: String?): Boolean = when (key) {
        "microsoft_translator_key" -> { microsoftTranslatorKey = value; microsoftTranslatorKey == value }
        "gemini_api_key" -> { geminiApiKey = value; geminiApiKey == value }
        "claude_api_key" -> { claudeApiKey = value; claudeApiKey == value }
        else -> false
    }
    /**
     * The stored translation key. A failure means the store could not be read right
     * now (a locked Keychain), not that it holds no key: success(null) is "none saved".
     */
    open fun readTranslationSecret(key: String): Result<String?> = Result.success(
        when (key) {
            "microsoft_translator_key" -> microsoftTranslatorKey
            "gemini_api_key" -> geminiApiKey
            "claude_api_key" -> claudeApiKey
            else -> null
        },
    )
    /** Removes a plain preference, returning only once the removal is on disk. */
    open fun removePreferenceDurably(settings: Settings, key: String): Boolean {
        settings.remove(key)
        return true
    }
    /**
     * True where the platform keeps the account tokens in [ACCOUNT_SECRETS]
     * (Last.fm, ListenBrainz, Spotify, PaxSenix) in its own encrypted store,
     * out of the backed-up settings file. Read and written by preference key.
     */
    open val managesAccountSecrets: Boolean = false
    open fun accountSecret(key: String): String? = null
    open fun setAccountSecret(key: String, value: String): Boolean = false
    open val lastfmApiKey: String = ""
    open val lastfmSecret: String = ""
    open val signatureApiUrl: String = ""
    open fun smbAuthChanged(host: String, share: String, basePath: String, username: String, password: String) {}
    open fun webdavAuthChanged(url: String, username: String, password: String) {}
    open fun spotifyTokenChanged() {}
    /** Every stored pair with its native type; only used by backup export. */
    open fun dumpPrefs(): Map<String, Any?> = emptyMap()
    /** Replaces the whole store; only used by backup import. */
    open fun replacePrefs(values: Map<String, Any?>) {}
}

/** Keeps the `prefs.getX` / `prefs.edit().putX().apply()` call shape the Android code always had. */
private class Prefs(val s: Settings) {
    fun getBoolean(k: String, d: Boolean) = s.getBoolean(k, d)
    fun getInt(k: String, d: Int) = s.getInt(k, d)
    fun getLong(k: String, d: Long) = s.getLong(k, d)
    fun getFloat(k: String, d: Float) = s.getFloat(k, d)
    fun getString(k: String, d: String?): String? = if (d == null) s.getStringOrNull(k) else s.getString(k, d)
    fun contains(k: String) = s.hasKey(k)
    fun edit() = Editor()

    // Writes land immediately, so apply() has nothing left to do.
    inner class Editor {
        fun putBoolean(k: String, v: Boolean) = apply { s.putBoolean(k, v) }
        fun putInt(k: String, v: Int) = apply { s.putInt(k, v) }
        fun putLong(k: String, v: Long) = apply { s.putLong(k, v) }
        fun putFloat(k: String, v: Float) = apply { s.putFloat(k, v) }
        fun putString(k: String, v: String) = apply { s.putString(k, v) }
        fun remove(k: String) = apply { s.remove(k) }
        fun apply() {}
    }
}

object AppSettings {

    private lateinit var prefs: Prefs

    /** Only for the Discord, WebDAV and SMB secrets — everything else on here is plain prefs. */
    private lateinit var host: AppSettingsHost

    /**
     * Quality ceilings, one per kind of connection — the point of the split is
     * that Wi-Fi can stay on Lossless while mobile data is capped. Both
     * default to Lossless; the mobile plan is the user's to budget, not ours
     * to assume.
     */
    val audioQualityWifi = MutableStateFlow(AudioQuality.LOSSLESS)
    val audioQualityCellular = MutableStateFlow(AudioQuality.LOSSLESS)

    /** Allowed duration difference when replacing a playing stream with one from a source. */
    val upgradeLengthSlackSeconds = MutableStateFlow(DEFAULT_UPGRADE_LENGTH_SLACK_SECONDS)

    /**
     * What a saved file should be, answered on its own terms.
     *
     * Kept apart from the two ceilings above on purpose. Those are about what
     * this minute's connection costs, and a download outlives the minute it was
     * started in — capping a permanent file at whichever network happened to be
     * in hand bakes a temporary decision into a lasting artefact, and the
     * reverse (a High ceiling on Wi-Fi implying 35MB FLACs of everything) is
     * just as wrong in the other direction.
     *
     * Data spend on a download is [wifiOnlyDownloads]' problem, not this
     * setting's, which is what lets this one be purely about the file.
     *
     * Defaults to [DownloadQuality.LOSSLESS] because that is what the download
     * path already did on an uncapped connection, and [migrateDownloadQuality]
     * keeps it that way for the people it didn't.
     */
    val downloadQuality = MutableStateFlow(DownloadQuality.LOSSLESS)

    /**
     * Refuse to start a download while the connection charges for data.
     *
     * Metered rather than literally-Wi-Fi, the same test [effectiveAudioQuality]
     * makes, because the thing worth protecting is the bill and not the radio: a
     * tethered hotspot is Wi-Fi that costs money, and an unmetered home
     * connection is worth using whether or not it arrives over Wi-Fi.
     *
     * On by default, and that is a deliberate change of behaviour for anyone
     * updating. [downloadQuality] defaulting to Lossless means a tap that used
     * to spend four megabytes of mobile data can now spend thirty-five, and of
     * the two ways to get that wrong — silently overspending a data plan, or
     * refusing with a sentence naming the switch that would allow it — only the
     * second is recoverable by the person it happens to.
     */
    val wifiOnlyDownloads = MutableStateFlow(true)

    /**
     * The listener's word that their YouTube account has Premium, and that YouTube playback should take the
     * signed-in route to Premium's ~256kbps Opus (itag 774) instead of the anonymous 160kbps (251) (#22). Off by
     * default and asked rather than detected: nothing InnerTubeX exposes confirms the entitlement, and claiming it
     * without Premium only costs that account the faster anonymous route. Android only; iOS plays M4A.
     */
    val youtubePremiumAudio = MutableStateFlow(false)

    /**
     * Keep ordinary downloads in Music/Laya where other music apps can see
     * them. Off (the default) keeps downloads in this app's private storage.
     * HLS downloads always stay private because they are a playlist package,
     * not one portable audio file.
     */
    val exportDownloads = MutableStateFlow(false)

    /** Whether the active network charges for data. `null` while offline. */
    val meteredConnection = MutableStateFlow<Boolean?>(null)

    // `losslessAudio` used to live here, behind a "Prefer lossless" switch on
    // the Sources screen. It is gone: sources are asked for their best and each
    // degrades on its own terms, so the switch's only real effect was to ask a
    // module for a worse file than it was holding. See
    // [SourceResolver.requestForNow][com.music.laya.data.sources.SourceResolver.requestForNow],
    // which now reads [effectiveAudioQuality] and nothing else.

    val crossfadeSeconds = MutableStateFlow(0)

    /**
     * Lets Automix's analyzer decide the transition's timing and length
     * from each track's tempo, energy and structure, replacing the fixed
     * [crossfadeSeconds] window rather than needing it set to anything first
     * — [crossfadeSeconds] only matters here as a fallback while a pair is
     * still being analysed. Off by default: analysis costs a background
     * decode per track.
     *
     * See [com.music.laya.playback.smart.TransitionPlanner].
     */
    val smartFadeEnabled = MutableStateFlow(false)

    /** AutoMix's artwork transitions (full player, mini players), both opt-in, nested under it. */
    val autoMixArtwork = MutableStateFlow(AutoMixArtworkPreferences())

    /** The CPU budget used by Beat This! and vocal analysis for Automix. */
    val automixPerformanceMode = MutableStateFlow(AutomixPerformanceMode.BALANCED)
    val skipSilence = MutableStateFlow(false)

    /** Requested PCM representation at the Android AudioTrack boundary. */
    val outputPcmMode = MutableStateFlow(OutputPcmMode.PCM_16)

    /** Prefer an attached USB audio output over the system's normal route. */
    val preferUsbDac = MutableStateFlow(false)

    /** Unprocessed output to a DAC; see [BitPerfectMode]. */
    val bitPerfectMode = MutableStateFlow(BitPerfectMode.OFF)

    /**
     * Lets direct USB play to a DAC with no volume control Laya can set:
     * full scale, with the DAC's own knob (if any) the only volume. Off unless
     * the listener accepts a second warning.
     */
    val usbAllowFixedVolume = MutableStateFlow(false)
    val usbSoftwareVolume = MutableStateFlow(false)

    /**
     * Lets the exclusive output convert a track its DAC can't take as it is, to
     * the DAC's highest format. Off, such a track goes to normal output and no
     * sample on the exclusive path is ever changed.
     */
    val convertForLimitedDac = MutableStateFlow(false)

    /**
     * Level every track to the same loudness, using YouTube's own
     * normalization figure for it — see
     * [com.music.laya.playback.PlaybackService.setupLoudnessEnhancer].
     *
     * On by default, which is the one genuinely contentious thing about it.
     * The case for it: a queue drawn from several sources is a queue of
     * several mastering eras, and the gap between a 1980s CD transfer and a
     * modern master is routinely fifteen decibels — loud enough that the
     * listener's own volume control is the wrong tool, because the setting
     * that suits one track hurts at the next. Every streaming service
     * normalizes by default for the same reason.
     *
     * The case against it is that a constant gain is still a multiplication,
     * so this is the first thing in Laya that is *on* out of the box and
     * alters samples. Rather than hide that, the Audio Pipeline readout names
     * it: its Bit-exact row reports the first stage in the chain that is
     * altering samples, and switching this off is the first thing a listener
     * chasing an untouched signal would do.
     */
    val loudnessNormalization = MutableStateFlow(true)

    /** Skip loudness normalization while the active output is the phone's own speaker. */
    val loudnessOffOnSpeaker = MutableStateFlow(true)

    /**
     * Whether a source offering a Dolby Atmos rendition is allowed to serve it.
     *
     * On by default: where the device can decode it, Atmos is the premium
     * rendition the catalogue holds and the one most people are paying a
     * subscription for.
     *
     * Off is a real preference and not just a safety valve. Atmos is E-AC-3,
     * which is *lossy* — a track with an Atmos master is frequently also held
     * as a FLAC, and someone listening on wired headphones may well prefer the
     * bit-exact stereo copy to a spatial mix their output can't render. Turning
     * this off is how they say so; see
     * [ModuleSource.unplayable][com.music.laya.data.sources.ModuleSource],
     * which is where the refusal is applied.
     *
     * Independent of whether the device *can* decode it — that question is
     * [DeviceCodecs.playsDolbyAtmos][com.music.laya.data.sources.DeviceCodecs],
     * and the two are deliberately not folded together: this one is the
     * listener's answer, is persisted, and must survive being read on a phone
     * that cannot honour it (a restored backup, a swapped device) without
     * quietly rewriting itself.
     */
    val dolbyAtmos = MutableStateFlow(true)

    /**
     * Widens stereo output via [com.music.laya.playback.SpatialAudioProcessor],
     * a stereo widening + cross-feed effect running inside ExoPlayer's own
     * pipeline. Not true object-based spatial audio — YouTube only ever hands
     * us a stereo stream, so there's no Atmos-style source to render.
     */
    val spatialAudio = MutableStateFlow(false)

    /**
     * The app's own equaliser, master switch.
     *
     * Separate from the system equaliser row beside it, which is still there and
     * still opens the device's panel. The two stack rather than compete — this
     * one runs inside ExoPlayer before the sink, that one hangs off the audio
     * session after it — so someone who prefers their OEM's can leave this off
     * and lose nothing.
     */
    val equalizerEnabled = MutableStateFlow(false)

    /** Which tab is driving it. */
    val equalizerMode = MutableStateFlow(EqualizerMode.DYNAMIC)

    /** Tone pad, horizontal: warm at -5, bright at +5. */
    val equalizerToneX = MutableStateFlow(0)

    /** Tone pad, vertical: scooped at -5, mid-forward at +5. */
    val equalizerToneY = MutableStateFlow(0)

    /** Tone pad bandwidth: Broad when false, Focused when true. */
    val equalizerFocused = MutableStateFlow(false)

    /** Left/right trim, -1 hard left to +1 hard right. Applies to both tabs. */
    val equalizerBalance = MutableStateFlow(0f)

    /** The manual tab's seven gains, in decibels, low to high. */
    val equalizerBands = MutableStateFlow(EqualizerPreset.FLAT.bands)

    /**
     * Which preset the bands currently are, or [EqualizerPreset.CUSTOM].
     *
     * Derived from [equalizerBands] rather than independent of it — see
     * [setEqualizerBands] — so a slider dragged back to where a preset left it
     * makes the row say that preset's name again instead of "Custom" forever.
     */
    val equalizerPreset = MutableStateFlow(EqualizerPreset.FLAT)

    /**
     * The app's own reverb, master switch — see
     * [com.music.laya.playback.ReverbProcessor]. Kept apart from
     * [reverb] so the player's toggle flips it without touching the room the
     * Settings page dialled in.
     */
    val reverbEnabled = MutableStateFlow(false)

    /** The reverb's room and level. */
    val reverb = MutableStateFlow(ReverbSettings.DEFAULT)

    val playbackSpeed = MutableStateFlow(1.0f)
    val themeMode = MutableStateFlow(ThemeMode.DARK)

    /** Keep playing similar music once the queue runs out. */
    val autoplay = MutableStateFlow(true)

    /** Whether the queue is held in shuffled order (Mix button). */
    val shuffleEnabled = MutableStateFlow(false)

    /** Repeat mode for the player — Off, All, or One. */
    val repeatMode = MutableStateFlow(REPEAT_MODE_OFF)

    /** Put the playing track's codec, bitrate and sample rate on the player. */
    val showNerdStats = MutableStateFlow(false)

    /** Name the source serving the track beside the player's quality badge. */
    val showAudioSource = MutableStateFlow(false)

    /** Let that name open why the track is or isn't lossless; only in force with [showAudioSource]. */
    val showLosslessReason = MutableStateFlow(false)

    /** The player's right-hand timestamp shows the track's length instead of the time left. */
    val showTotalDuration = MutableStateFlow(false)

    /** Keep recording playback and auth logs across tracks for the whole app session. Off by default. */
    val continuousSessionLog = MutableStateFlow(false)

    /**
     * The "Best Part" button on the player's artwork, which skips to the part of
     * the song listeners replay most. Off until turned on.
     */
    val showBestPart = MutableStateFlow(false)

    /**
     * Android: a full-screen player (artwork, clock, synced lyrics, controls)
     * over the lock screen when the screen is turned on while music plays.
     * iOS: the playing lyric line as a Live Activity on the lock screen and in
     * the Dynamic Island, beside the system's Now Playing card.
     */
    val lockScreenPlayer = MutableStateFlow(false)

    /** The lock-screen player's lyrics take taps (seek to the line) and scrolling. */
    val lockScreenLyricsInteractive = MutableStateFlow(false)

    /** A seek bar with elapsed and total time on the lock-screen player. */
    val lockScreenProgress = MutableStateFlow(false)

    /** Freezes the main player's mesh gradient instead of letting it drift/crossfade. */
    val reduceAnimation = MutableStateFlow(false)

    /** Sets the UI in the device's font (Samsung/OEM custom fonts included) instead of SF Pro. */
    val systemFont = MutableStateFlow(false)

    /**
     * Whether the welcome pages (party name, then YouTube sign-in) have been
     * through. Absent rather than true for anyone updating from a build that
     * had no onboarding, so they get it once too — they have no party name yet.
     */
    val onboardingComplete = MutableStateFlow(false)

    /** Requests a sustained high-refresh UI. Off keeps Android's automatic policy. */
    val highPerformanceMode = MutableStateFlow(false)

    /** Preferred UI refresh rate while [highPerformanceMode] is enabled. */
    val performanceRefreshRate = MutableStateFlow(DEFAULT_PERFORMANCE_REFRESH_RATE)

    /** Stop playback when the app is swiped away from the recent apps screen. */
    val stopOnTaskRemoved = MutableStateFlow(false)

    /** Hides the volume slider on the main player, leaving the rest of the layout to reflow. */
    val hideVolumeBar = MutableStateFlow(false)

    /** Hides the device status bar (clock, battery, notifications) while the main player is open. */
    val hideStatusBarInPlayer = MutableStateFlow(false)

    /** Hides the "Playing from" / "Played by" caption at the top of the main player. */
    val hideSongStatus = MutableStateFlow(false)

    /** Draws the Laya mark on a shared lyrics card. */
    val lyricsCardLogo = MutableStateFlow(true)

    val showQueueHistory = MutableStateFlow(false)

    /** Swiping a song row plays it next instead of adding it to the end of the queue. */
    val swipeToPlayNext = MutableStateFlow(false)

    /** Offers an "Add to end of current list" menu action alongside "Add to queue". */
    val showAddToEndOfQueue = MutableStateFlow(false)

    /** Shortens cover changes outside Automix blends to 300ms and cuts immediately on app resume. */
    val fastCoverTransition = MutableStateFlow(false)

    /** Keeps AI-generated songs out of feeds, search and radio; on unless turned off. See [com.music.laya.data.aifilter.AiSongs]. */
    val hideAiSongs = com.music.laya.data.aifilter.AiSongs.hide

    /** Once a song has been suggested or played this session, AutoPlay won't offer it again. */
    val dontRepeatSuggestions = MutableStateFlow(false)
    val keepAutoplayInRepeatOne = MutableStateFlow(false)

    const val DEFAULT_AUTOPLAY_QUEUE_SIZE = 10
    val autoplayQueueSizes = listOf(DEFAULT_AUTOPLAY_QUEUE_SIZE, 15, 20, 25, 30)
    val autoplayQueueSize = MutableStateFlow(DEFAULT_AUTOPLAY_QUEUE_SIZE)

    /**
     * A music video plays as a song: its catalogue audio release when there is
     * one, and otherwise the video's own sound under a square cover, with no
     * picture — until the listener switches to the video ([MusicVideoChoice]).
     * The video itself is still handed to the player first so its metadata
     * appears immediately while the catalogue match is resolved. On by default.
     */
    val preferMusicOnly = MutableStateFlow(true)

    /** Plays a music video's picture, at its lowest height, in the mini player's cover slot. */
    val miniPlayerVideo = MutableStateFlow(false)

    /**
     * Which engine the translate button asks — see [TranslationEngines][com.music.laya.data.lyrics.TranslationEngines].
     * Google needs nothing; the rest use the listener's own key below, and
     * fall back to Google whenever they can't answer.
     */
    val translationProvider = MutableStateFlow(com.music.laya.data.lyrics.TranslationProvider.GOOGLE)
    val microsoftTranslatorKey = MutableStateFlow("")
    val microsoftTranslatorRegion = MutableStateFlow("")
    val geminiApiKey = MutableStateFlow("")
    val geminiModel = MutableStateFlow(com.music.laya.data.lyrics.TranslationEngines.DEFAULT_GEMINI_MODEL)
    val claudeApiKey = MutableStateFlow("")
    val claudeModel = MutableStateFlow(com.music.laya.data.lyrics.TranslationEngines.DEFAULT_CLAUDE_MODEL)
    /** Extra instructions the AI translation engines (Gemini, Claude) follow; blank for none. */
    val translationPrompt = MutableStateFlow("")

    /**
     * The volume bar sets the app's own level instead of the device's media volume, which the
     * hardware keys and system panel keep for themselves. Off by default.
     */
    val independentVolume = MutableStateFlow(false)

    /** The app's own level, 0..1, while [independentVolume] is on. */
    val appVolume = MutableStateFlow(1f)

    /** The gain the player applies on top of everything else: [appVolume] while [independentVolume] is on, else none. */
    fun appGain(): Float = if (independentVolume.value) appVolume.value else 1f

    /** How a music video fills a full screen — the aspect button on the video, remembered. */
    val videoScale = MutableStateFlow(VideoScale.BEST_FIT)

    /** Analyzes audio waveform/envelope to align matching playback moment between versions. */
    val smartVersionAlignment = MutableStateFlow(true)

    /** Drops haze blur (status bar, mini player, bottom fade, lyrics focus) for a solid-fill look. */
    val reduceDynamicBlur = MutableStateFlow(false)

    /** Real backdrop-sampled glass (blur, lens refraction) on the floating nav bar, Android 12+ only. */
    val liquidGlass = MutableStateFlow(true)

    /** Blurs unfocused lyric lines, keeping the active line sharp. */
    val lyricsBlur = MutableStateFlow(true)

    /** Positive values delay synced lyrics; negative values bring them forward. */
    val lyricsOffsetMs = MutableStateFlow(0)
    val trackLyricsOffsetRevision = MutableStateFlow(0)

    /**
     * Which language the lyrics translate button translates *into*.
     *
     * Blank — the default — means "whatever the app is set to", and is stored
     * as blank rather than resolved once: someone who has never touched this
     * has expressed no preference, and switching the app to Spanish should
     * carry their lyrics with it rather than leaving them on the English they
     * happened to be reading the day the setting was written.
     */
    val translationLanguage = MutableStateFlow("")

    /** Null disables carryover. The switch is saved, and the selected mode lasts for the session. */
    private val _retainedLyricsMode = MutableStateFlow<LyricsDisplayMode?>(null)
    val retainedLyricsMode = _retainedLyricsMode.asStateFlow()

    /**
     * Plays a looping video behind the cover art on the player when one is
     * published for the track — Spotify's Canvas, Apple's motion artwork.
     *
     * Costs a video stream on top of the audio one and reaches three
     * services that have nothing to do with playback, so it stays a switch —
     * but it is the better default, and most tracks resolve to no canvas at
     * all. See [CanvasRepository][com.music.laya.data.canvas.CanvasRepository].
     */
    val animatedCanvas = MutableStateFlow(true)

    /**
     * Whether [animatedCanvas] is allowed to actually stream on a metered
     * connection, as distinct from the switch that turns the feature off
     * altogether.
     *
     * Off by default. A canvas clip loops for as long as its track plays,
     * and every loop past the first re-fetches the same few seconds of video
     * — see [CanvasCache][com.music.laya.data.canvas.CanvasCache] for why
     * that costs network at all rather than being answered from a buffer —
     * so a few-second clip behind a four-minute track on cellular is not a
     * flat video cost, it is that cost repeated dozens of times per song.
     * That is the shape of the reported 8GB day: still art costs nothing
     * here and stays up regardless of this setting.
     */
    val canvasOverCellular = MutableStateFlow(false)

    /** Automatically collapses the lower controls after Spotify Canvas settles. */
    val spotifyCanvasAutoHide = MutableStateFlow(true)

    /** Tries Spotify before Apple Music and the other animated-art providers. */
    val prioritizeSpotifyCanvas = MutableStateFlow(false)

    /**
     * Secondary artist art: an artist-signature API used only when Apple Music
     * has no title logo.
     */
    val signatureApiEnabled = MutableStateFlow(false)

    /**
     * The address lookups go to: the saved server, or this build's built-in one
     * when none is saved or the saved one is down (see
     * [ArtistSignatureRepository.refreshServer][com.music.laya.data.canvas.ArtistSignatureRepository.refreshServer]).
     * Blank means unconfigured and lookups are skipped.
     *
     * **Never show this on screen**: it may be the built-in address, which is
     * kept out of the UI. Show [customSignatureApiUrl] instead.
     */
    val signatureApiUrl = MutableStateFlow(defaultSignatureApiUrl)

    /** The server the listener saved; "" when they use the built-in one. The only address the UI shows. */
    val customSignatureApiUrl = MutableStateFlow("")

    /**
     * Blows the player's cover art out to a full-bleed banner running off the
     * top of the screen, rather than sitting it in a square card.
     *
     * The treatment motion artwork has always had, applied to still sleeves too.
     * Off restores the card: the sleeve keeps its corners, its shadow and its
     * shrink-while-paused, and only a clip goes full-bleed. Phones only either
     * way — see the hero notes in
     * [NowPlayingScreen][com.music.laya.ui.player.NowPlayingScreen].
     */
    val fullBleedArtwork = MutableStateFlow(true)

    /**
     * Puts v1.5's backdrop back on the player: four quantised blobs drifting
     * behind the whole screen, rather than the artwork's own colours hung off
     * the sleeve's bottom edge.
     *
     * Off by default, because the current backdrop replaced it for two reasons
     * that have not gone away — see [ArtworkMesh][com.music.laya.ui.player.ArtworkMesh]
     * for the colour one (a cover that is nine-tenths black with a red stripe
     * comes back from the quantiser as a red screen) and
     * [ArtworkMeshBackdrop][com.music.laya.ui.player.ArtworkMeshBackdrop]
     * for the cost one (blobs that drift are a full-screen blur redrawn while
     * they move, where a mesh is drawn once per track and then composited).
     * Kept as a switch because people asked for the old look back, and neither
     * reason is one a listener has to agree with.
     */
    val legacyMeshGradient = MutableStateFlow(false)

    /** Restores the expanded player to the surface the listener left open. */
    val lastPlayerScreen = MutableStateFlow(LastPlayerScreen.MAIN)

    /**
     * Time-synced lyrics on the player, lit up as they are sung.
     *
     * On by default — it is most of the point of the player screen — but it
     * reaches third-party lyric databases for every track played, so it stays
     * a switch, and [lyricsSources] narrows which of them get asked.
     */
    val syncedLyrics = MutableStateFlow(true)

    /** The databases [syncedLyrics] may ask. Empty is the same as off. */
    val lyricsSources = MutableStateFlow(LyricsSource.offered.toSet())

    /**
     * The order [lyricsSources] are asked in — see [LyricsRepository][com.music.laya.data.lyrics.LyricsRepository]:
     * every enabled source is asked at once, but a higher-priority one still
     * pending is never preempted by a lower one that happened to answer first.
     * Reordered from Settings, so this is a full permutation of
     * [LyricsSource.offered] rather than a subset — enabling and ordering are
     * independent choices.
     */
    val lyricsSourceOrder = MutableStateFlow<List<LyricsSource>>(LyricsSource.offered)

    /**
     * Off, the highest-priority source to answer at all is taken as the
     * lyrics, word-synced or not. On, a merely line-synced answer is held as
     * a fallback while the rest of [lyricsSourceOrder] is still checked for a
     * word-synced one — worth the extra network calls to some, not to others,
     * which is why it defaults off rather than being how [LyricsRepository]
     * always behaved.
     */
    val prioritizeSyllableSync = MutableStateFlow(false)

    /** User-issued credential required by api.paxsenix.org. */
    val paxSenixApiKey = MutableStateFlow("")

    /**
     * Disk budget for cached audio. [AudioCache][com.music.laya.playback.AudioCache] evicts past it.
     * [UNLIMITED_CACHE_LIMIT_BYTES] means no ceiling of the app's own.
     */
    val audioCacheLimitBytes = MutableStateFlow(DEFAULT_CACHE_LIMIT_BYTES)

    /**
     * Whether Library's "On device" shelf carries the Cached songs folder —
     * the YouTube and JioSaavn tracks the song cache is holding. Off by
     * default: the cache is an implementation detail most people never need
     * to look inside.
     */
    val showCacheFolder = MutableStateFlow(false)

    // ── Replay ──────────────────────────────────────────────────────────────

    /**
     * Whether Replay may work out a genre chart.
     *
     * Its own switch because it is the one part of Replay that isn't purely
     * local: everything else on that page is counted on this device and never
     * leaves it, while a genre has to be looked up by artist name — see
     * [ArtistFacts][com.music.laya.data.stats.ArtistFacts]. On by default,
     * since it sends a name and nothing else and the answer is what makes a
     * quarter of the page exist; off, the genre chart simply isn't drawn.
     */
    val replayGenres = MutableStateFlow(true)

    // ── Library ─────────────────────────────────────────────────────────────

    /** Hides short clips, recorder output and non-music formats from Local Music. */
    val filterNonMusicAudio = MutableStateFlow(true)

    val localMusicSort = MutableStateFlow(LocalMusicSort.TITLE_ASC)
    val downloadedMusicSort = MutableStateFlow(LocalMusicSort.TITLE_ASC)
    val localMusicViewType = MutableStateFlow(LibraryViewType.LIST)
    val downloadedMusicViewType = MutableStateFlow(LibraryViewType.LIST)
    /** Layout used by the Recents shelf on Play; compact tracks are the default. */
    val homeRecentsViewType = MutableStateFlow(LibraryViewType.LIST)
    val librarySort = MutableStateFlow(LibrarySort.DEFAULT)

    /**
     * Each album/playlist page's track-list order, keyed by browse id —
     * Spotify-style, every page keeps its own. A page never touched reads as
     * [SongSort.DEFAULT].
     */
    val detailSongSorts = MutableStateFlow<Map<String, SongSort>>(emptyMap())

    /** Empty means every MediaStore folder; otherwise this is a persisted SAF tree URI. */
    val localMusicFolderUri = MutableStateFlow("")

    // ── WebDAV ────────────────────────────────────────────────────────────

    /**
     * Remote music library over WebDAV (e.g. Nextcloud's Music folder).
     *
     * The URL and username live in plain prefs like every other setting; the
     * password is mirrored out of [AuthStore] so it stays encrypted at rest
     * and out of backup exports — see [exportPrefs]. Empty URL means
     * unconfigured, and the library simply reads as empty.
     */
    val webdavUrl = MutableStateFlow("")
    val webdavUsername = MutableStateFlow("")
    val webdavPassword = MutableStateFlow("")

    // ── SMB ───────────────────────────────────────────────────────────────

    /**
     * Remote music library on an SMB file share (a NAS, a Windows box).
     *
     * Stored like the WebDAV settings: host, share, base folder and username
     * in plain prefs, the password mirrored out of [AuthStore] so it stays
     * encrypted at rest and out of backup exports. Empty host or share means
     * unconfigured, and the library simply reads as empty.
     */
    val smbHost = MutableStateFlow("")
    val smbShare = MutableStateFlow("")
    val smbBasePath = MutableStateFlow("")
    val smbUsername = MutableStateFlow("")
    val smbPassword = MutableStateFlow("")

    /**
     * Browse ids of the playlists pinned to the top of the Library tab, in the
     * order they were pinned.
     *
     * A [List] rather than a [Set]: pin order is part of what a pin means here —
     * the whole point is a small, hand-picked front row, and a set would leave
     * that order to hash iteration. Capped at [MAX_PINNED_PLAYLISTS] by
     * [togglePinnedPlaylist], the only way this is ever written.
     */
    val pinnedPlaylists = MutableStateFlow<List<String>>(emptyList())

    // ---- Home dials (Speed Dial, Mixes, Artists) — ported from Melo (GPL-3.0) ----
    /** Whether Home leads with the Speed Dial. */
    val homeSpeedDial = MutableStateFlow(true)
    /** Melo's colour background: a soft colour from the playing song's artwork behind every page. */
    val colorBackground = MutableStateFlow(true)

    /**
     * Direct Source Stream: a YouTube-queued track plays straight from a source ranked
     * above YouTube (an addon, Tidal, Qobuz…) from its first note, rather than starting
     * on YouTube and swapping up mid-song; and nothing is fetched for the next track
     * until the playing one nears its end. Android only — see DirectSourceGate.
     */
    val directSourceStream = MutableStateFlow(false)
    /** The animated logo on a cold start. */
    val splashScreen = MutableStateFlow(true)
    /** Whether the Artists page sits below the Speed Dial. */
    val homeArtistDial = MutableStateFlow(true)
    /** Whether a lossless source a lost session switched off is offered its check again when the app starts (#72). */
    val losslessAutoReverify = MutableStateFlow(true)
    /** Whether Home's first feed shelf draws its cards large (the full-bleed hero row) rather than as ordinary cards. */
    val homeLeadHero = MutableStateFlow(true)
    /** Whether the Speed Dial carries the dice tile that plays something at random. */
    val homeLuckyTile = MutableStateFlow(true)
    /** What fills the Speed Dial after the pins. */
    val homeDialSource = MutableStateFlow(HomeDialSource.YOUTUBE)
    /** Tile rows per Speed Dial page (3 columns each). */
    val homeDialRows = MutableStateFlow(4)
    /** Whether tiles carry their title. */
    val homeDialLabels = MutableStateFlow(true)
    /** Whether pinned tiles show a pin badge. */
    val homeDialPinIcon = MutableStateFlow(true)
    /** Whether new releases are tagged "New". */
    val homeDialNewReleaseTags = MutableStateFlow(true)
    /** The tiles' rim. */
    val homeDialTileStyle = MutableStateFlow(HomeDialTileStyle.GLASS)
    /** The listener's own order for the Artists page, as artist browse ids; unlisted ones follow. */
    val homeArtistDialOrder = MutableStateFlow<List<String>>(emptyList())
    /** Taken off the dials with "Remove from dial" (ids), kept off until pinned again. */
    val hiddenFromDial = MutableStateFlow<Set<String>>(emptySet())

    /** How many playlists [pinnedPlaylists] can hold at once. */
    const val MAX_PINNED_PLAYLISTS = 5

    // ── Scrobbling ──────────────────────────────────────────────────────

    /** One release gate shared by the settings UI and the playback service. */
    val scrobblingAvailable = true

    val lastfmEnabled = MutableStateFlow(false)
    val lastfmUsername = MutableStateFlow("")
    val lastfmSessionKey = MutableStateFlow("")
    val lastfmApiKey = MutableStateFlow("")
    val lastfmSecret = MutableStateFlow("")
    val lastfmEndpoint = MutableStateFlow("")
    val lastfmScrobbleEnabled = MutableStateFlow(false)
    val lastfmNowPlaying = MutableStateFlow(false)
    val lastfmPrimaryArtistOnly = MutableStateFlow(false)
    val scrobbleMinDuration = MutableStateFlow(30)
    val scrobbleDelayPercent = MutableStateFlow(0.5f)
    val scrobbleDelaySeconds = MutableStateFlow(180)
    val listenBrainzEnabled = MutableStateFlow(false)
    val listenBrainzToken = MutableStateFlow("")
    val listenBrainzPrimaryArtistOnly = MutableStateFlow(false)
    val spotifySpdcToken = MutableStateFlow("")

    /**
     * Keep the heart in step with Spotify: a playing song shows liked if Spotify's Liked Songs has it, and liking
     * or un-liking it in Laya does the same on Spotify as on YouTube Music. New likes only; nothing is bulk-copied.
     */
    val spotifyLikeSync = MutableStateFlow(false)

    // ── Discord Rich Presence ───────────────────────────────────────────

    /**
     * The connected Discord account's token, mirrored out of [AuthStore] so
     * [PlaybackService][com.music.laya.playback.PlaybackService] can pick
     * up a login without polling for one. Empty means not connected.
     *
     * Only the mirror is here — the persisted copy is encrypted, because unlike
     * a scrobbler key this one is the account itself.
     */
    val discordToken = MutableStateFlow("")

    class DiscordSignIn internal constructor(val token: String, val refused: Boolean = false)
    class DiscordProfile internal constructor(
        val signIn: DiscordSignIn,
        val username: String,
        val name: String,
        val avatar: String?,
    )

    private val discordSignInLock = kotlinx.atomicfu.locks.SynchronizedObject()
    private val _discordSignIn = MutableStateFlow(DiscordSignIn(""))
    val discordSignIn = _discordSignIn.asStateFlow()
    private val _discordProfile = MutableStateFlow<DiscordProfile?>(null)
    val discordProfile = _discordProfile.asStateFlow()

    /**
     * Who the token belongs to, cached at login. Kept so the settings screen
     * can show the account without a round trip every time it opens, and can
     * still show it offline.
     */
    val discordUsername = MutableStateFlow("")
    val discordName = MutableStateFlow("")
    val discordAvatar = MutableStateFlow("")

    val discordRpcEnabled = MutableStateFlow(true)

    /** Put the track title on the bold profile line, in place of the artist. */
    val discordUseDetails = MutableStateFlow(false)

    /** Show measured Hi-Res, Lossless, or Dolby specs on the presence card. */
    val discordShowAudioQuality = MutableStateFlow(true)

    /** Reveals the presence-shape controls: status, activity type/name, buttons. */
    val discordAdvancedMode = MutableStateFlow(false)

    val discordStatus = MutableStateFlow("online")
    val discordActivityType = MutableStateFlow("listening")

    /** Overrides the "Listening to ___" line; empty means the app's own name. */
    val discordActivityName = MutableStateFlow("")

    val discordButton1Text = MutableStateFlow("")
    val discordButton1Visible = MutableStateFlow(true)
    val discordButton2Text = MutableStateFlow("")
    val discordButton2Visible = MutableStateFlow(true)

    /** The notice about what connecting an account actually does has been read. */
    val discordInfoDismissed = MutableStateFlow(false)

    /** Published by PlaybackService so the UI can open the system equalizer. */
    val audioSessionId = MutableStateFlow(0)

    /**
     * True only while a Automix transition that is actually *mixing* is
     * audible — one that beat-matched, cued the incoming track into its
     * arrangement, or rode a filter.
     *
     * Deliberately not "a crossfade is running". The fallback case, where
     * neither track was analysed in time and the incoming one starts from 0:00
     * under a plain equal-power fade, is exactly what this must stay dark for:
     * the whole point is that seeing it means the analysis landed and did
     * something a plain crossfade could not.
     */
    val smartMixInProgress = MutableStateFlow(false)

    /**
     * The Automix blend in flight — its progress and the beat it runs on — or
     * null between blends. Published by the crossfade controller every fade
     * tick; read it in draw, not in composition.
     */
    val smartMixBlend = MutableStateFlow<MixBlend?>(null)

    /**
     * True while a version switch is fetching and analysing the other cut
     * before playback actually moves. Drains into the loading bar drawn along
     * the scrubber itself — `ThinSlider.loading` — so the wait reads as work
     * in progress rather than as a player frozen on a version that is about to
     * change, and lights the toggle button's spinner through the half of the
     * switch that has nothing else showing.
     */
    val versionAlignmentInProgress = MutableStateFlow(false)

    /**
     * How much of the *upcoming* transition has been analysed, for stats for
     * nerds. Published by the crossfade controller, which is the only thing
     * that knows which two tracks the next transition is between.
     */
    val smartAnalysis = MutableStateFlow(SmartAnalysis())

    /**
     * Where on the *playing* track the next transition is planned to happen, as
     * fractions of its duration, or null when there is nothing worth drawing.
     *
     * Only published once both tracks are measured. Before that the planner is
     * still working from a fallback window that moves as evidence arrives, and
     * a marker that slides around the bar would be worse than no marker.
     */
    val smartTransitionWindow = MutableStateFlow<TransitionWindow?>(null)

    /**
     * A temporary cap on [effectiveAudioQuality], for as long as something other
     * than this phone's own speaker is playing — the Laya watch app, whose
     * audio goes over a Bluetooth link that cannot keep up with lossless. Never
     * persisted, never shown: the listener's own settings are untouched, and
     * apply again the moment the phone takes the music back.
     */
    val streamCeilingOverride = MutableStateFlow<AudioQuality?>(null)

    /** The ceiling that applies to a stream started right now. */
    val effectiveAudioQuality: AudioQuality
        get() {
            val chosen = if (meteredConnection.value == true) {
                audioQualityCellular.value
            } else {
                audioQualityWifi.value
            }
            val cap = streamCeilingOverride.value ?: return chosen
            return if (chosen.ordinal > cap.ordinal) cap else chosen
        }

    /**
     * Whether a download may start on the connection in hand.
     *
     * A null [meteredConnection] means there is no active network, and that is
     * deliberately allowed through: a download with nothing to download over
     * fails on the network and says so, which is true, where refusing it here
     * would blame a Wi-Fi setting for an outage.
     */
    val downloadsAllowedNow: Boolean
        get() = !wifiOnlyDownloads.value || meteredConnection.value != true

    /**
     * [host] carries the application's own, passed in rather than opened again:
     * each open of the encrypted store is a keystore round trip, and a second
     * one here was a measurable slice of cold start.
     */
    fun init(settings: Settings, host: AppSettingsHost) {
        prefs = Prefs(settings)
        HomeLayoutPreferences.install(settings)
        DockPreferences.install(settings)
        com.music.laya.data.sources.PlaybackFailures.install(settings)
        this.host = host
        readAll()
    }

    /**
     * Re-reads every setting off disk.
     *
     * The one caller is an import ([Backup][com.music.laya.data.stats.Backup]),
     * which writes the whole preference file underneath these flows. Nothing
     * else in the app changes a preference without going through the setter
     * beside it, so nothing else has a reason to ask.
     *
     * Deliberately not re-registering the network callback: that watches the
     * device, not the preferences, and a second one would have both firing.
     */
    fun reload() {
        if (!this::prefs.isInitialized) return
        readAll()
    }

    private fun readAll() {
        HomeLayoutPreferences.reload()
        DockPreferences.reload()
        migrateSingleQuality()
        audioQualityWifi.value = readQuality(KEY_QUALITY_WIFI)
        audioQualityCellular.value = readQuality(KEY_QUALITY_CELLULAR)
        upgradeLengthSlackSeconds.value = prefs.getInt(
            KEY_UPGRADE_LENGTH_SLACK_SECONDS,
            DEFAULT_UPGRADE_LENGTH_SLACK_SECONDS,
        ).coerceIn(MIN_UPGRADE_LENGTH_SLACK_SECONDS, MAX_UPGRADE_LENGTH_SLACK_SECONDS)
        migrateDownloadQuality()
        downloadQuality.value = readDownloadQuality()
        wifiOnlyDownloads.value = prefs.getBoolean(KEY_WIFI_ONLY_DOWNLOADS, true)
        youtubePremiumAudio.value = prefs.getBoolean(KEY_YOUTUBE_PREMIUM_AUDIO, false)
        exportDownloads.value = prefs.getBoolean(KEY_EXPORT_DOWNLOADS, false)
        crossfadeSeconds.value = prefs.getInt(KEY_CROSSFADE, 0)
        smartFadeEnabled.value = prefs.getBoolean(KEY_SMART_FADE, false)
        // The artwork transitions have no switch any more: always on.
        autoMixArtwork.value = AutoMixArtworkPreferences(artTransition = true, miniPlayerTransition = true)
        automixPerformanceMode.value = runCatching {
            AutomixPerformanceMode.valueOf(
                prefs.getString(KEY_AUTOMIX_PERFORMANCE_MODE, null) ?: AutomixPerformanceMode.BALANCED.name,
            )
        }.getOrDefault(AutomixPerformanceMode.BALANCED)
        skipSilence.value = prefs.getBoolean(KEY_SKIP_SILENCE, false)
        outputPcmMode.value = runCatching {
            OutputPcmMode.valueOf(
                prefs.getString(KEY_OUTPUT_PCM_MODE, OutputPcmMode.PCM_16.name)
                    ?: OutputPcmMode.PCM_16.name,
            )
        }.getOrDefault(OutputPcmMode.PCM_16)
        preferUsbDac.value = prefs.getBoolean(KEY_PREFER_USB_DAC, false)
        bitPerfectMode.value = runCatching {
            BitPerfectMode.valueOf(prefs.getString(KEY_BIT_PERFECT_MODE, null) ?: BitPerfectMode.OFF.name)
        }.getOrDefault(BitPerfectMode.OFF)
        usbAllowFixedVolume.value = prefs.getBoolean(KEY_USB_ALLOW_FIXED_VOLUME, false)
        usbSoftwareVolume.value = prefs.getBoolean(KEY_USB_SOFTWARE_VOLUME, false)
        convertForLimitedDac.value = prefs.getBoolean(KEY_CONVERT_FOR_LIMITED_DAC, false)
        loudnessNormalization.value = prefs.getBoolean(KEY_LOUDNESS_NORMALIZATION, true)
        loudnessOffOnSpeaker.value = prefs.getBoolean(KEY_LOUDNESS_OFF_ON_SPEAKER, true)
        dolbyAtmos.value = prefs.getBoolean(KEY_DOLBY_ATMOS, true)
        spatialAudio.value = prefs.getBoolean(KEY_SPATIAL_AUDIO, false)
        equalizerEnabled.value = prefs.getBoolean(KEY_EQ_ENABLED, false)
        equalizerMode.value = runCatching {
            EqualizerMode.valueOf(prefs.getString(KEY_EQ_MODE, null) ?: EqualizerMode.DYNAMIC.name)
        }.getOrDefault(EqualizerMode.DYNAMIC)
        equalizerToneX.value = prefs.getInt(KEY_EQ_TONE_X, 0).coerceIn(-EqLayout.TONE_STEPS, EqLayout.TONE_STEPS)
        equalizerToneY.value = prefs.getInt(KEY_EQ_TONE_Y, 0).coerceIn(-EqLayout.TONE_STEPS, EqLayout.TONE_STEPS)
        equalizerFocused.value = prefs.getBoolean(KEY_EQ_FOCUSED, false)
        equalizerBalance.value = prefs.getFloat(KEY_EQ_BALANCE, 0f).coerceIn(-1f, 1f)
        equalizerBands.value = readEqualizerBands()
        equalizerPreset.value = EqualizerPreset.matching(equalizerBands.value)
        reverbEnabled.value = prefs.getBoolean(KEY_REVERB_ENABLED, false)
        reverb.value = ReverbSettings.decode(prefs.getString(KEY_REVERB, null))
        playbackSpeed.value = prefs.getFloat(KEY_SPEED, 1.0f)
        themeMode.value = runCatching {
            ThemeMode.valueOf(prefs.getString(KEY_THEME, null) ?: "DARK")
        }.getOrDefault(ThemeMode.DARK)
        autoplay.value = prefs.getBoolean(KEY_AUTOPLAY, true)
        shuffleEnabled.value = prefs.getBoolean(KEY_SHUFFLE_ENABLED, false)
        repeatMode.value = prefs.getInt(KEY_REPEAT_MODE, REPEAT_MODE_OFF)
        showNerdStats.value = prefs.getBoolean(KEY_NERD_STATS, false)
        showAudioSource.value = prefs.getBoolean(KEY_SHOW_AUDIO_SOURCE, false)
        showLosslessReason.value = prefs.getBoolean(KEY_SHOW_LOSSLESS_REASON, false)
        showTotalDuration.value = prefs.getBoolean(KEY_SHOW_TOTAL_DURATION, false)
        continuousSessionLog.value = prefs.getBoolean(KEY_CONTINUOUS_SESSION_LOG, false)
        TrackLog.setSessionRecording(continuousSessionLog.value)
        showBestPart.value = prefs.getBoolean(KEY_BEST_PART, false)
        lockScreenPlayer.value = prefs.getBoolean(KEY_LOCK_SCREEN_PLAYER, false)
        lockScreenLyricsInteractive.value = prefs.getBoolean(KEY_LOCK_SCREEN_LYRICS_INTERACTIVE, false)
        lockScreenProgress.value = prefs.getBoolean(KEY_LOCK_SCREEN_PROGRESS, false)
        reduceAnimation.value = prefs.getBoolean(KEY_REDUCE_ANIMATION, false)
        systemFont.value = prefs.getBoolean(KEY_SYSTEM_FONT, false)
        onboardingComplete.value = prefs.getBoolean(KEY_ONBOARDING_COMPLETE, false)
        highPerformanceMode.value = prefs.getBoolean(KEY_HIGH_PERFORMANCE_MODE, false)
        performanceRefreshRate.value = normalizePerformanceRefreshRate(
            prefs.getInt(KEY_PERFORMANCE_REFRESH_RATE, DEFAULT_PERFORMANCE_REFRESH_RATE),
        )
        stopOnTaskRemoved.value = prefs.getBoolean(KEY_STOP_ON_TASK_REMOVED, false)
        hideVolumeBar.value = prefs.getBoolean(KEY_HIDE_VOLUME_BAR, false)
        hideStatusBarInPlayer.value = prefs.getBoolean(KEY_HIDE_STATUS_BAR_IN_PLAYER, false)
        hideSongStatus.value = prefs.getBoolean(KEY_HIDE_SONG_STATUS, false)
        lyricsCardLogo.value = prefs.getBoolean(KEY_LYRICS_CARD_LOGO, true)
        showQueueHistory.value = prefs.getBoolean(KEY_SHOW_QUEUE_HISTORY, false)
        swipeToPlayNext.value = prefs.getBoolean(KEY_SWIPE_TO_PLAY_NEXT, false)
        showAddToEndOfQueue.value = prefs.getBoolean(KEY_SHOW_ADD_TO_END_OF_QUEUE, false)
        fastCoverTransition.value = prefs.getBoolean(KEY_FAST_COVER_TRANSITION, false)
        hideAiSongs.value = prefs.getBoolean(KEY_HIDE_AI_SONGS, true)
        dontRepeatSuggestions.value = prefs.getBoolean(KEY_DONT_REPEAT_SUGGESTIONS, false)
        keepAutoplayInRepeatOne.value = prefs.getBoolean(KEY_KEEP_AUTOPLAY_IN_REPEAT_ONE, false)
        autoplayQueueSize.value = prefs.getInt(KEY_AUTOPLAY_QUEUE_SIZE, DEFAULT_AUTOPLAY_QUEUE_SIZE)
            .takeIf { it in autoplayQueueSizes } ?: DEFAULT_AUTOPLAY_QUEUE_SIZE
        preferMusicOnly.value = prefs.getBoolean(KEY_PREFER_MUSIC_ONLY, true)
        miniPlayerVideo.value = prefs.getBoolean(KEY_MINI_PLAYER_VIDEO, false)
        videoScale.value = VideoScale.named(prefs.getString(KEY_VIDEO_SCALE, null))
        independentVolume.value = prefs.getBoolean(KEY_INDEPENDENT_VOLUME, false)
        appVolume.value = prefs.getFloat(KEY_APP_VOLUME, 1f).coerceIn(0f, 1f)
        smartVersionAlignment.value = prefs.getBoolean(KEY_SMART_VERSION_ALIGNMENT, true)
        reduceDynamicBlur.value = prefs.getBoolean(KEY_REDUCE_BLUR, false)
        liquidGlass.value = prefs.getBoolean(KEY_LIQUID_GLASS, true)
        lyricsBlur.value = prefs.getBoolean(KEY_LYRICS_BLUR, true)
        lyricsOffsetMs.value = prefs.getInt(KEY_LYRICS_OFFSET_MS, 0)
            .coerceIn(MIN_LYRICS_OFFSET_MS, MAX_LYRICS_OFFSET_MS)
        trackLyricsOffsetRevision.value++
        translationLanguage.value = prefs.getString(KEY_TRANSLATION_LANGUAGE, "").orEmpty()
        translationProvider.value = com.music.laya.data.lyrics.TranslationProvider.named(prefs.getString(KEY_TRANSLATION_PROVIDER, null))
        unreadableTranslationSecrets.clear()
        if (host.managesTranslationSecrets) {
            microsoftTranslatorKey.value = migrateTranslationSecret(KEY_MICROSOFT_TRANSLATOR_KEY)
            geminiApiKey.value = migrateTranslationSecret(KEY_GEMINI_API_KEY)
            claudeApiKey.value = migrateTranslationSecret(KEY_CLAUDE_API_KEY)
        } else {
            microsoftTranslatorKey.value = prefs.getString(KEY_MICROSOFT_TRANSLATOR_KEY, "").orEmpty()
            geminiApiKey.value = prefs.getString(KEY_GEMINI_API_KEY, "").orEmpty()
            claudeApiKey.value = prefs.getString(KEY_CLAUDE_API_KEY, "").orEmpty()
        }
        microsoftTranslatorRegion.value = prefs.getString(KEY_MICROSOFT_TRANSLATOR_REGION, "").orEmpty()
        geminiModel.value = prefs.getString(KEY_GEMINI_MODEL, "").orEmpty().ifBlank { com.music.laya.data.lyrics.TranslationEngines.DEFAULT_GEMINI_MODEL }
        claudeModel.value = prefs.getString(KEY_CLAUDE_MODEL, "").orEmpty().ifBlank { com.music.laya.data.lyrics.TranslationEngines.DEFAULT_CLAUDE_MODEL }
        translationPrompt.value = prefs.getString(KEY_TRANSLATION_PROMPT, "").orEmpty()
        applyTranslationEngines()
        kotlinx.atomicfu.locks.synchronized(alsongPinsLock) {
            alsongPins.clear()
            alsongPinsLoaded = false
        }
        _retainedLyricsMode.value = if (prefs.getBoolean(KEY_RETAIN_LYRICS_MODE, false)) {
            _retainedLyricsMode.value ?: LyricsDisplayMode.Original
        } else null
        if (highPerformanceMode.value) {
            reduceAnimation.value = false
            reduceDynamicBlur.value = false
        }
        animatedCanvas.value = prefs.getBoolean(KEY_ANIMATED_CANVAS, true)
        canvasOverCellular.value = prefs.getBoolean(KEY_CANVAS_OVER_CELLULAR, false)
        spotifyCanvasAutoHide.value = prefs.getBoolean(KEY_SPOTIFY_CANVAS_AUTO_HIDE, true)
        prioritizeSpotifyCanvas.value = prefs.getBoolean(KEY_PRIORITIZE_SPOTIFY_CANVAS, false)
        signatureApiEnabled.value = prefs.getBoolean(KEY_SIGNATURE_API_ENABLED, false)
        // Older builds seeded the editor with the built-in address, so a save could store it; that
        // copy is not the listener's own server and must not be shown as one.
        customSignatureApiUrl.value = normalizeSignatureApiUrl(prefs.getString(KEY_SIGNATURE_API_URL, "").orEmpty())
            .takeUnless { it == defaultSignatureApiUrl }.orEmpty()
        signatureApiUrl.value = customSignatureApiUrl.value.ifBlank { defaultSignatureApiUrl }
        fullBleedArtwork.value = prefs.getBoolean(KEY_FULL_BLEED_ARTWORK, true)
        legacyMeshGradient.value = prefs.getBoolean(KEY_LEGACY_MESH_GRADIENT, false)
        lastPlayerScreen.value = runCatching {
            LastPlayerScreen.valueOf(
                prefs.getString(KEY_LAST_PLAYER_SCREEN, null) ?: LastPlayerScreen.MAIN.name,
            )
        }.getOrDefault(LastPlayerScreen.MAIN)
        syncedLyrics.value = prefs.getBoolean(KEY_SYNCED_LYRICS, true)
        lyricsSources.value = readLyricsSources()
        lyricsSourceOrder.value = readLyricsSourceOrder()
        prioritizeSyllableSync.value = prefs.getBoolean(KEY_PRIORITIZE_SYLLABLE_SYNC, false)
        migrateAccountSecrets()
        paxSenixApiKey.value = readAccountSecret(KEY_PAXSENIX_API_KEY)
        com.music.laya.data.lyrics.PaxSenix.setApiKey(paxSenixApiKey.value)
        audioCacheLimitBytes.value = clampCacheLimit(prefs.getLong(KEY_CACHE_LIMIT, DEFAULT_CACHE_LIMIT_BYTES))
        showCacheFolder.value = prefs.getBoolean(KEY_SHOW_CACHE_FOLDER, false)
        lastfmEnabled.value = prefs.getBoolean(KEY_LASTFM_ENABLED, false)
        lastfmUsername.value = prefs.getString(KEY_LASTFM_USERNAME, "").orEmpty()
        lastfmSessionKey.value = readAccountSecret(KEY_LASTFM_SESSION_KEY)
        lastfmApiKey.value = readAccountSecret(KEY_LASTFM_API_KEY).ifBlank { host.lastfmApiKey }
        lastfmSecret.value = readAccountSecret(KEY_LASTFM_SECRET).ifBlank { host.lastfmSecret }
        lastfmEndpoint.value = prefs.getString(KEY_LASTFM_ENDPOINT, "").orEmpty()
        lastfmScrobbleEnabled.value = prefs.getBoolean(KEY_LASTFM_SCROBBLE_ENABLED, false)
        lastfmNowPlaying.value = prefs.getBoolean(KEY_LASTFM_NOW_PLAYING, false) && lastfmScrobbleEnabled.value
        lastfmPrimaryArtistOnly.value = prefs.getBoolean(KEY_LASTFM_PRIMARY_ARTIST_ONLY, false)
        scrobbleMinDuration.value = prefs.getInt(KEY_SCROBBLE_MIN_DURATION, 30)
        scrobbleDelayPercent.value = prefs.getFloat(KEY_SCROBBLE_DELAY_PERCENT, 0.5f)
        scrobbleDelaySeconds.value = prefs.getInt(KEY_SCROBBLE_DELAY_SECONDS, 180)
        listenBrainzEnabled.value = prefs.getBoolean(KEY_LISTENBRAINZ_ENABLED, false)
        listenBrainzToken.value = readAccountSecret(KEY_LISTENBRAINZ_TOKEN)
        listenBrainzPrimaryArtistOnly.value = prefs.getBoolean(KEY_LISTENBRAINZ_PRIMARY_ARTIST_ONLY, false)
        spotifySpdcToken.value = readAccountSecret(KEY_SPOTIFY_SPDC_TOKEN)
        spotifyLikeSync.value = prefs.getBoolean(KEY_SPOTIFY_LIKE_SYNC, false)
        replayGenres.value = prefs.getBoolean(KEY_REPLAY_GENRES, true)
        filterNonMusicAudio.value = prefs.getBoolean(KEY_FILTER_NON_MUSIC_AUDIO, true)
        localMusicSort.value = readLocalMusicSort(KEY_LOCAL_MUSIC_SORT)
        downloadedMusicSort.value = readLocalMusicSort(KEY_DOWNLOADED_MUSIC_SORT)
        localMusicViewType.value = readLibraryViewType(KEY_LOCAL_MUSIC_VIEW_TYPE)
        downloadedMusicViewType.value = readLibraryViewType(KEY_DOWNLOADED_MUSIC_VIEW_TYPE)
        homeRecentsViewType.value = readLibraryViewType(KEY_HOME_RECENTS_VIEW_TYPE)
        librarySort.value = prefs.getString(KEY_LIBRARY_SORT, null)
            ?.let { saved -> LibrarySort.entries.firstOrNull { it.name == saved } }
            ?: LibrarySort.DEFAULT
        detailSongSorts.value = readDetailSongSorts()
        localMusicFolderUri.value = prefs.getString(KEY_LOCAL_MUSIC_FOLDER_URI, "").orEmpty()
        webdavUrl.value = prefs.getString(KEY_WEBDAV_URL, "").orEmpty()
        webdavUsername.value = prefs.getString(KEY_WEBDAV_USERNAME, "").orEmpty()
        webdavPassword.value = host.webdavPassword.orEmpty()
        smbHost.value = prefs.getString(KEY_SMB_HOST, "").orEmpty()
        smbShare.value = prefs.getString(KEY_SMB_SHARE, "").orEmpty()
        smbBasePath.value = prefs.getString(KEY_SMB_BASE_PATH, "").orEmpty()
        smbUsername.value = prefs.getString(KEY_SMB_USERNAME, "").orEmpty()
        smbPassword.value = host.smbPassword.orEmpty()
        host.smbAuthChanged(
            smbHost.value,
            smbShare.value,
            smbBasePath.value,
            smbUsername.value,
            smbPassword.value,
        )
        host.webdavAuthChanged(
            webdavUrl.value,
            webdavUsername.value,
            webdavPassword.value,
        )
        pinnedPlaylists.value = readPinnedPlaylists()
        homeSpeedDial.value = prefs.getBoolean(KEY_HOME_SPEED_DIAL, true)
        colorBackground.value = prefs.getBoolean(KEY_COLOR_BACKGROUND, true)
        directSourceStream.value = prefs.getBoolean(KEY_DIRECT_SOURCE_STREAM, false)
        splashScreen.value = prefs.getBoolean(KEY_SPLASH_SCREEN, true)
        homeArtistDial.value = prefs.getBoolean(KEY_HOME_ARTIST_DIAL, true)
        homeLeadHero.value = prefs.getBoolean(KEY_HOME_LEAD_HERO, true)
        losslessAutoReverify.value = prefs.getBoolean(KEY_LOSSLESS_AUTO_REVERIFY, true)
        homeLuckyTile.value = prefs.getBoolean(KEY_HOME_LUCKY_TILE, true)
        homeDialSource.value = HomeDialSource.entries.firstOrNull { it.name == prefs.getString(KEY_HOME_DIAL_SOURCE, null) }
            ?: HomeDialSource.YOUTUBE
        homeDialRows.value = prefs.getInt(KEY_HOME_DIAL_ROWS, 4).coerceIn(HOME_DIAL_ROWS)
        homeDialLabels.value = prefs.getBoolean(KEY_HOME_DIAL_LABELS, true)
        homeDialPinIcon.value = prefs.getBoolean(KEY_HOME_DIAL_PIN_ICON, true)
        homeDialNewReleaseTags.value = prefs.getBoolean(KEY_HOME_DIAL_NEW_TAGS, true)
        homeDialTileStyle.value = HomeDialTileStyle.entries.firstOrNull { it.name == prefs.getString(KEY_HOME_DIAL_TILE_STYLE, null) }
            ?: HomeDialTileStyle.GLASS
        homeArtistDialOrder.value = readIdList(KEY_HOME_ARTIST_DIAL_ORDER)
        hiddenFromDial.value = readIdList(KEY_HIDDEN_FROM_DIAL).toSet()
        loadDiscordSignIn()
        discordRpcEnabled.value = prefs.getBoolean(KEY_DISCORD_RPC_ENABLED, true)
        discordUseDetails.value = prefs.getBoolean(KEY_DISCORD_USE_DETAILS, false)
        discordShowAudioQuality.value = prefs.getBoolean(KEY_DISCORD_SHOW_AUDIO_QUALITY, true)
        discordAdvancedMode.value = prefs.getBoolean(KEY_DISCORD_ADVANCED_MODE, false)
        discordStatus.value = prefs.getString(KEY_DISCORD_STATUS, "online").orEmpty()
        discordActivityType.value = prefs.getString(KEY_DISCORD_ACTIVITY_TYPE, "listening").orEmpty()
        discordActivityName.value = prefs.getString(KEY_DISCORD_ACTIVITY_NAME, "").orEmpty()
        discordButton1Text.value = prefs.getString(KEY_DISCORD_BUTTON_1_TEXT, "").orEmpty()
        discordButton1Visible.value = prefs.getBoolean(KEY_DISCORD_BUTTON_1_VISIBLE, true)
        discordButton2Text.value = prefs.getString(KEY_DISCORD_BUTTON_2_TEXT, "").orEmpty()
        discordButton2Visible.value = prefs.getBoolean(KEY_DISCORD_BUTTON_2_VISIBLE, true)
        discordInfoDismissed.value = prefs.getBoolean(KEY_DISCORD_INFO_DISMISSED, false)
    }

    /**
     * True the first time this is called after [currentVersionCode] rises above
     * whatever was last recorded — i.e. once per update, on the first launch
     * after it installs. A fresh install has nothing to compare against, so
     * the very first call seeds the stored value from [currentVersionCode]
     * rather than reporting an update.
     *
     * Laya ships sideloaded (see [com.music.laya.data.AppUpdateChecker]),
     * so installing a new APK over the old one is the only "update" there is —
     * app data, this pref included, survives it exactly like a Play Store
     * update. Call once per process start, before anything reads a cache that
     * an update should invalidate.
     */
    fun consumeVersionUpdate(currentVersionCode: Int): Boolean {
        val last = prefs.getInt(KEY_LAST_VERSION_CODE, currentVersionCode)
        if (last != currentVersionCode) {
            prefs.edit().putInt(KEY_LAST_VERSION_CODE, currentVersionCode).apply()
        }
        return currentVersionCode > last
    }

    /**
     * A ceiling saved when there was only one applies to both connections.
     * Someone who picked Low to protect a data plan would not thank us for
     * quietly putting Wi-Fi *and* mobile back on High.
     */
    private fun migrateSingleQuality() {
        val legacy = prefs.getString(KEY_QUALITY_LEGACY, null) ?: return
        prefs.edit()
            .putString(KEY_QUALITY_WIFI, legacy)
            .putString(KEY_QUALITY_CELLULAR, legacy)
            .remove(KEY_QUALITY_LEGACY)
            .apply()
    }

    private fun readQuality(key: String): AudioQuality {
        val stored = prefs.getString(key, null) ?: return AudioQuality.LOSSLESS
        return runCatching { AudioQuality.valueOf(stored) }.getOrDefault(AudioQuality.LOSSLESS)
    }

    /**
     * Write down what the download path was already doing, before it starts
     * being asked instead.
     *
     * Download quality used to be derived rather than chosen: a lossless copy
     * was kept when `SourceResolver.requestForNow()` said Lossless, which meant
     * a download quietly turned on the lossless preference and off again with
     * it. Someone who switched that off on the Sources screen was getting AAC
     * downloads on purpose, and defaulting them to Lossless now would answer a
     * question they had already answered — with thirty-five megabytes a track.
     *
     * The ceilings are deliberately *not* consulted. They were only in that
     * derivation because there was nowhere else to say "not on mobile data",
     * and [wifiOnlyDownloads] is now where that is said.
     */
    private fun migrateDownloadQuality() {
        if (prefs.contains(KEY_QUALITY_DOWNLOAD)) return
        // Was derived from the old `losslessAudio` switch, which defaulted to
        // on; LOSSLESS is what that produced for all but the few installs that
        // had turned it off, and is the default a fresh install gets anyway.
        prefs.edit().putString(KEY_QUALITY_DOWNLOAD, DownloadQuality.LOSSLESS.name).apply()
    }

    private fun readDownloadQuality(): DownloadQuality {
        val stored = prefs.getString(KEY_QUALITY_DOWNLOAD, null) ?: return DownloadQuality.LOSSLESS
        return runCatching { DownloadQuality.valueOf(stored) }.getOrDefault(DownloadQuality.LOSSLESS)
    }

    fun setAutoplay(value: Boolean) {
        autoplay.value = value
        prefs.edit().putBoolean(KEY_AUTOPLAY, value).apply()
    }

    fun setShuffleEnabled(value: Boolean) {
        shuffleEnabled.value = value
        prefs.edit().putBoolean(KEY_SHUFFLE_ENABLED, value).apply()
    }

    fun setRepeatMode(value: Int) {
        repeatMode.value = value
        prefs.edit().putInt(KEY_REPEAT_MODE, value).apply()
    }

    fun setAudioQualityWifi(value: AudioQuality) {
        audioQualityWifi.value = value
        prefs.edit().putString(KEY_QUALITY_WIFI, value.name).apply()
    }

    fun setAudioQualityCellular(value: AudioQuality) {
        audioQualityCellular.value = value
        prefs.edit().putString(KEY_QUALITY_CELLULAR, value.name).apply()
    }

    fun setUpgradeLengthSlackSeconds(value: Int) {
        val normalized = value.coerceIn(
            MIN_UPGRADE_LENGTH_SLACK_SECONDS,
            MAX_UPGRADE_LENGTH_SLACK_SECONDS,
        )
        upgradeLengthSlackSeconds.value = normalized
        prefs.edit().putInt(KEY_UPGRADE_LENGTH_SLACK_SECONDS, normalized).apply()
    }

    fun setDownloadQuality(value: DownloadQuality) {
        downloadQuality.value = value
        prefs.edit().putString(KEY_QUALITY_DOWNLOAD, value.name).apply()
    }

    fun setYoutubePremiumAudio(value: Boolean) {
        youtubePremiumAudio.value = value
        prefs.edit().putBoolean(KEY_YOUTUBE_PREMIUM_AUDIO, value).apply()
        // Remembered URLs were picked under the old route; the next play asks again.
        com.music.laya.data.innertube.StreamResolver.forgetResolved()
    }

    fun setWifiOnlyDownloads(value: Boolean) {
        wifiOnlyDownloads.value = value
        prefs.edit().putBoolean(KEY_WIFI_ONLY_DOWNLOADS, value).apply()
    }

    fun setCrossfadeSeconds(value: Int) {
        crossfadeSeconds.value = value
        prefs.edit().putInt(KEY_CROSSFADE, value).apply()
    }

    fun setSmartFadeEnabled(value: Boolean) {
        smartFadeEnabled.value = value
        prefs.edit().putBoolean(KEY_SMART_FADE, value).apply()
    }

    fun setAutomixPerformanceMode(value: AutomixPerformanceMode) {
        automixPerformanceMode.value = value
        prefs.edit().putString(KEY_AUTOMIX_PERFORMANCE_MODE, value.name).apply()
    }

    fun setSkipSilence(value: Boolean) {
        skipSilence.value = value
        prefs.edit().putBoolean(KEY_SKIP_SILENCE, value).apply()
    }

    fun setDolbyAtmos(value: Boolean) {
        dolbyAtmos.value = value
        prefs.edit().putBoolean(KEY_DOLBY_ATMOS, value).apply()
    }

    fun setSpatialAudio(value: Boolean) {
        spatialAudio.value = value
        prefs.edit().putBoolean(KEY_SPATIAL_AUDIO, value).apply()
    }

    fun setEqualizerEnabled(value: Boolean) {
        equalizerEnabled.value = value
        prefs.edit().putBoolean(KEY_EQ_ENABLED, value).apply()
    }

    fun setReverbEnabled(value: Boolean) {
        reverbEnabled.value = value
        prefs.edit().putBoolean(KEY_REVERB_ENABLED, value).apply()
    }

    /**
     * Stored as one string, like the equaliser's bands, so a backup carries
     * the whole room as one value.
     */
    fun setReverb(value: ReverbSettings) {
        val clamped = value.clamped()
        reverb.value = clamped
        prefs.edit().putString(KEY_REVERB, clamped.encode()).apply()
    }

    fun setEqualizerMode(value: EqualizerMode) {
        equalizerMode.value = value
        prefs.edit().putString(KEY_EQ_MODE, value.name).apply()
    }

    fun setEqualizerTone(x: Int, y: Int) {
        val steps = EqLayout.TONE_STEPS
        val clampedX = x.coerceIn(-steps, steps)
        val clampedY = y.coerceIn(-steps, steps)
        equalizerToneX.value = clampedX
        equalizerToneY.value = clampedY
        prefs.edit().putInt(KEY_EQ_TONE_X, clampedX).putInt(KEY_EQ_TONE_Y, clampedY).apply()
    }

    fun setEqualizerFocused(value: Boolean) {
        equalizerFocused.value = value
        prefs.edit().putBoolean(KEY_EQ_FOCUSED, value).apply()
    }

    fun setEqualizerBalance(value: Float) {
        val clamped = value.coerceIn(-1f, 1f)
        equalizerBalance.value = clamped
        prefs.edit().putFloat(KEY_EQ_BALANCE, clamped).apply()
    }

    /**
     * Writes the manual tab's seven gains, and renames the preset row to suit.
     *
     * Stored as text rather than seven keys of their own so that a backup
     * carries them: [exportPrefs] copies the preference file as it stands, and
     * one string is one thing to keep in step rather than seven.
     */
    fun setEqualizerBands(values: List<Float>) {
        val clamped = List(EqLayout.MANUAL_COUNT) {
            values.getOrElse(it) { 0f }.coerceIn(-EqLayout.MANUAL_RANGE_DB, EqLayout.MANUAL_RANGE_DB)
        }
        equalizerBands.value = clamped
        equalizerPreset.value = EqualizerPreset.matching(clamped)
        prefs.edit().putString(KEY_EQ_BANDS, clamped.joinToString(",")).apply()
    }

    /** Applies a preset's curve. [EqualizerPreset.CUSTOM] carries none, so it does nothing. */
    fun setEqualizerPreset(preset: EqualizerPreset) {
        if (preset == EqualizerPreset.CUSTOM) return
        setEqualizerBands(preset.bands)
    }

    private fun readEqualizerBands(): List<Float> {
        val stored = prefs.getString(KEY_EQ_BANDS, null)
            ?.split(",")
            ?.mapNotNull { it.trim().toFloatOrNull() }
            .orEmpty()
        // Padded rather than rejected: a backup written by a build with a
        // different number of bands should restore the ones it does have.
        return List(EqLayout.MANUAL_COUNT) {
            stored.getOrElse(it) { 0f }.coerceIn(-EqLayout.MANUAL_RANGE_DB, EqLayout.MANUAL_RANGE_DB)
        }
    }

    fun setPlaybackSpeed(value: Float) {
        playbackSpeed.value = value
        prefs.edit().putFloat(KEY_SPEED, value).apply()
    }

    fun setShowNerdStats(value: Boolean) {
        showNerdStats.value = value
        prefs.edit().putBoolean(KEY_NERD_STATS, value).apply()
    }

    fun setShowAudioSource(value: Boolean) {
        showAudioSource.value = value
        prefs.edit().putBoolean(KEY_SHOW_AUDIO_SOURCE, value).apply()
    }

    fun setShowLosslessReason(value: Boolean) {
        showLosslessReason.value = value
        prefs.edit().putBoolean(KEY_SHOW_LOSSLESS_REASON, value).apply()
    }

    fun setShowTotalDuration(value: Boolean) {
        showTotalDuration.value = value
        prefs.edit().putBoolean(KEY_SHOW_TOTAL_DURATION, value).apply()
    }

    fun setContinuousSessionLog(value: Boolean) {
        continuousSessionLog.value = value
        prefs.edit().putBoolean(KEY_CONTINUOUS_SESSION_LOG, value).apply()
        TrackLog.setSessionRecording(value)
    }

    fun setShowBestPart(value: Boolean) {
        showBestPart.value = value
        prefs.edit().putBoolean(KEY_BEST_PART, value).apply()
    }

    fun setLockScreenPlayer(value: Boolean) {
        lockScreenPlayer.value = value
        prefs.edit().putBoolean(KEY_LOCK_SCREEN_PLAYER, value).apply()
    }

    fun setLockScreenLyricsInteractive(value: Boolean) {
        lockScreenLyricsInteractive.value = value
        prefs.edit().putBoolean(KEY_LOCK_SCREEN_LYRICS_INTERACTIVE, value).apply()
    }

    fun setLockScreenProgress(value: Boolean) {
        lockScreenProgress.value = value
        prefs.edit().putBoolean(KEY_LOCK_SCREEN_PROGRESS, value).apply()
    }

    fun setThemeMode(value: ThemeMode) {
        themeMode.value = value
        prefs.edit().putString(KEY_THEME, value.name).apply()
    }

    fun setSystemFont(value: Boolean) {
        systemFont.value = value
        prefs.edit().putBoolean(KEY_SYSTEM_FONT, value).apply()
    }

    fun setReduceAnimation(value: Boolean) {
        reduceAnimation.value = value
        if (value) highPerformanceMode.value = false
        val editor = prefs.edit().putBoolean(KEY_REDUCE_ANIMATION, value)
        if (value) editor.putBoolean(KEY_HIGH_PERFORMANCE_MODE, false)
        editor.apply()
    }

    fun setOnboardingComplete() {
        onboardingComplete.value = true
        prefs.edit().putBoolean(KEY_ONBOARDING_COMPLETE, true).apply()
    }

    fun setStopOnTaskRemoved(value: Boolean) {
        stopOnTaskRemoved.value = value
        prefs.edit().putBoolean(KEY_STOP_ON_TASK_REMOVED, value).apply()
    }

    fun setHideVolumeBar(value: Boolean) {
        hideVolumeBar.value = value
        prefs.edit().putBoolean(KEY_HIDE_VOLUME_BAR, value).apply()
    }

    fun setHideStatusBarInPlayer(value: Boolean) {
        hideStatusBarInPlayer.value = value
        prefs.edit().putBoolean(KEY_HIDE_STATUS_BAR_IN_PLAYER, value).apply()
    }

    fun setHideSongStatus(value: Boolean) {
        hideSongStatus.value = value
        prefs.edit().putBoolean(KEY_HIDE_SONG_STATUS, value).apply()
    }

    fun setShowQueueHistory(value: Boolean) {
        showQueueHistory.value = value
        prefs.edit().putBoolean(KEY_SHOW_QUEUE_HISTORY, value).apply()
    }

    fun setLyricsCardLogo(value: Boolean) {
        lyricsCardLogo.value = value
        prefs.edit().putBoolean(KEY_LYRICS_CARD_LOGO, value).apply()
    }

    fun setHideAiSongs(value: Boolean) {
        hideAiSongs.value = value
        prefs.edit().putBoolean(KEY_HIDE_AI_SONGS, value).apply()
    }

    fun setSwipeToPlayNext(value: Boolean) {
        swipeToPlayNext.value = value
        prefs.edit().putBoolean(KEY_SWIPE_TO_PLAY_NEXT, value).apply()
    }

    fun setShowAddToEndOfQueue(value: Boolean) {
        showAddToEndOfQueue.value = value
        prefs.edit().putBoolean(KEY_SHOW_ADD_TO_END_OF_QUEUE, value).apply()
    }

    fun setFastCoverTransition(value: Boolean) {
        fastCoverTransition.value = value
        prefs.edit().putBoolean(KEY_FAST_COVER_TRANSITION, value).apply()
    }

    fun setAutoplayQueueSize(value: Int) {
        if (value !in autoplayQueueSizes) return
        autoplayQueueSize.value = value
        prefs.edit().putInt(KEY_AUTOPLAY_QUEUE_SIZE, value).apply()
    }

    fun setDontRepeatSuggestions(value: Boolean) {
        dontRepeatSuggestions.value = value
        prefs.edit().putBoolean(KEY_DONT_REPEAT_SUGGESTIONS, value).apply()
    }

    fun setKeepAutoplayInRepeatOne(value: Boolean) {
        keepAutoplayInRepeatOne.value = value
        prefs.edit().putBoolean(KEY_KEEP_AUTOPLAY_IN_REPEAT_ONE, value).apply()
    }

    fun setPreferMusicOnly(value: Boolean) {
        preferMusicOnly.value = value
        prefs.edit().putBoolean(KEY_PREFER_MUSIC_ONLY, value).apply()
    }

    fun setIndependentVolume(value: Boolean) {
        independentVolume.value = value
        prefs.edit().putBoolean(KEY_INDEPENDENT_VOLUME, value).apply()
    }

    fun setAppVolume(value: Float) {
        appVolume.value = value.coerceIn(0f, 1f)
        prefs.edit().putFloat(KEY_APP_VOLUME, appVolume.value).apply()
    }

    fun setVideoScale(value: VideoScale) {
        videoScale.value = value
        prefs.edit().putString(KEY_VIDEO_SCALE, value.name).apply()
    }

    fun setMiniPlayerVideo(value: Boolean) {
        miniPlayerVideo.value = value
        prefs.edit().putBoolean(KEY_MINI_PLAYER_VIDEO, value).apply()
    }

    fun setSmartVersionAlignment(value: Boolean) {
        smartVersionAlignment.value = value
        prefs.edit().putBoolean(KEY_SMART_VERSION_ALIGNMENT, value).apply()
    }

    fun setReduceDynamicBlur(value: Boolean) {
        reduceDynamicBlur.value = value
        if (value) highPerformanceMode.value = false
        val editor = prefs.edit().putBoolean(KEY_REDUCE_BLUR, value)
        if (value) editor.putBoolean(KEY_HIGH_PERFORMANCE_MODE, false)
        editor.apply()
    }

    fun setLiquidGlass(value: Boolean) {
        liquidGlass.value = value
        prefs.edit().putBoolean(KEY_LIQUID_GLASS, value).apply()
    }

    fun setHighPerformanceMode(value: Boolean) {
        highPerformanceMode.value = value
        if (value) {
            reduceAnimation.value = false
            reduceDynamicBlur.value = false
        }
        val editor = prefs.edit().putBoolean(KEY_HIGH_PERFORMANCE_MODE, value)
        if (value) {
            editor.putBoolean(KEY_REDUCE_ANIMATION, false)
            editor.putBoolean(KEY_REDUCE_BLUR, false)
        }
        editor.apply()
    }

    fun setPerformanceRefreshRate(value: Int) {
        val normalized = normalizePerformanceRefreshRate(value)
        performanceRefreshRate.value = normalized
        prefs.edit().putInt(KEY_PERFORMANCE_REFRESH_RATE, normalized).apply()
    }

    fun setLyricsBlur(value: Boolean) {
        lyricsBlur.value = value
        prefs.edit().putBoolean(KEY_LYRICS_BLUR, value).apply()
    }

    fun setLyricsOffsetMs(value: Int) {
        val normalized = value.coerceIn(MIN_LYRICS_OFFSET_MS, MAX_LYRICS_OFFSET_MS)
        if (lyricsOffsetMs.value == normalized) return
        lyricsOffsetMs.value = normalized
        prefs.edit().putInt(KEY_LYRICS_OFFSET_MS, normalized).apply()
    }

    fun trackLyricsOffsetMs(key: String): Int? =
        prefs.getInt(KEY_TRACK_LYRICS_OFFSET_PREFIX + key, Int.MIN_VALUE)
            .takeIf { it in MIN_LYRICS_OFFSET_MS..MAX_LYRICS_OFFSET_MS }

    fun setTrackLyricsOffsetMs(key: String, value: Int?) {
        val normalized = value?.coerceIn(MIN_LYRICS_OFFSET_MS, MAX_LYRICS_OFFSET_MS)
        if (trackLyricsOffsetMs(key) == normalized) return
        val preference = KEY_TRACK_LYRICS_OFFSET_PREFIX + key
        if (normalized == null) prefs.edit().remove(preference).apply()
        else prefs.edit().putInt(preference, normalized).apply()
        trackLyricsOffsetRevision.value++
    }

    /** A string a feature keeps under its own key (e.g. recognition history JSON); still part of backups. */
    fun rawString(key: String): String? = prefs.getString(key, null)

    fun putRawString(key: String, value: String) {
        prefs.edit().putString(key, value).apply()
    }

    /** Blank restores "follow the app language"; see [translationLanguage]. */
    fun setTranslationLanguage(value: String) {
        translationLanguage.value = value
        prefs.edit().putString(KEY_TRANSLATION_LANGUAGE, value).apply()
    }

    fun setRetainLyricsMode(enabled: Boolean) {
        _retainedLyricsMode.update { if (enabled) it ?: LyricsDisplayMode.Original else null }
        prefs.edit().putBoolean(KEY_RETAIN_LYRICS_MODE, enabled).apply()
    }

    fun retainLyricsMode(mode: LyricsDisplayMode) {
        _retainedLyricsMode.update { if (it != null) mode else null }
    }

    fun setTranslationProvider(value: com.music.laya.data.lyrics.TranslationProvider) {
        translationProvider.value = value
        prefs.edit().putString(KEY_TRANSLATION_PROVIDER, value.name).apply()
        applyTranslationEngines()
    }

    /**
     * False, with nothing changed, when the key could not be stored. Without [keyEdited]
     * the stored key is left alone and only the region is saved.
     */
    fun setMicrosoftTranslator(key: String, region: String, keyEdited: Boolean = true): Boolean {
        if (keyEdited && !saveTranslationKey(KEY_MICROSOFT_TRANSLATOR_KEY, microsoftTranslatorKey, key)) return false
        microsoftTranslatorRegion.value = region.trim()
        prefs.edit().putString(KEY_MICROSOFT_TRANSLATOR_REGION, microsoftTranslatorRegion.value).apply()
        applyTranslationEngines()
        return true
    }

    /** As [setMicrosoftTranslator], with the model in place of the region. */
    fun setGemini(key: String, model: String, keyEdited: Boolean = true): Boolean {
        if (keyEdited && !saveTranslationKey(KEY_GEMINI_API_KEY, geminiApiKey, key)) return false
        geminiModel.value = model.trim().ifBlank { com.music.laya.data.lyrics.TranslationEngines.DEFAULT_GEMINI_MODEL }
        prefs.edit().putString(KEY_GEMINI_MODEL, geminiModel.value).apply()
        applyTranslationEngines()
        return true
    }

    /** As [setMicrosoftTranslator], with the model in place of the region. */
    fun setClaude(key: String, model: String, keyEdited: Boolean = true): Boolean {
        if (keyEdited && !saveTranslationKey(KEY_CLAUDE_API_KEY, claudeApiKey, key)) return false
        claudeModel.value = model.trim().ifBlank { com.music.laya.data.lyrics.TranslationEngines.DEFAULT_CLAUDE_MODEL }
        prefs.edit().putString(KEY_CLAUDE_MODEL, claudeModel.value).apply()
        applyTranslationEngines()
        return true
    }

    /** Translation keys the host's store held but could not read at load, so [flow] values for them are not the stored key. */
    private val unreadableTranslationSecrets = mutableSetOf<String>()

    /** Stores [input] under [key] and publishes it to [flow] only once the store reads it back. */
    private fun saveTranslationKey(key: String, flow: MutableStateFlow<String>, input: String): Boolean {
        val next = input.trim()
        if (!host.managesTranslationSecrets) {
            prefs.edit().putString(key, next).apply()
            flow.value = next
            return true
        }
        // Clear any leftover legacy plain copy durably before clearing the secure store so a crash cannot resurrect it.
        if (next.isEmpty() && !host.removePreferenceDurably(prefs.s, key)) {
            return false
        }
        val priorRead = host.readTranslationSecret(key)
        val hasKnownPrior = priorRead.isSuccess || key !in unreadableTranslationSecrets
        val priorValue = if (priorRead.isSuccess) priorRead.getOrNull()?.ifEmpty { null } else flow.value.ifEmpty { null }
        val saved = host.saveTranslationSecret(key, next.ifEmpty { null })
        val verified = saved && host.readTranslationSecret(key).map { it.orEmpty() }.getOrNull() == next
        if (!verified) {
            // A failed or unverified write may still have reached the store or its cache; restore the prior key when known.
            if (hasKnownPrior) {
                host.saveTranslationSecret(key, priorValue)
            }
            val actual = host.readTranslationSecret(key)
            if (actual.isSuccess) {
                unreadableTranslationSecrets -= key
                flow.value = actual.getOrNull().orEmpty()
            } else {
                unreadableTranslationSecrets += key
            }
            return false
        }
        unreadableTranslationSecrets -= key
        if (next.isNotEmpty() && prefs.contains(key)) prefs.edit().remove(key).apply()
        flow.value = next
        return true
    }

    /**
     * The ALSong lyric picked by hand for a track, by its video id, so the track
     * opens on it again next time. Newest last; at most [MAX_ALSONG_PINS].
     */
    private val alsongPins = LinkedHashMap<String, String>()
    private var alsongPinsLoaded = false
    private val alsongPinsLock = kotlinx.atomicfu.locks.SynchronizedObject()

    private fun ensureAlsongPinsLoadedLocked() {
        if (alsongPinsLoaded) return
        alsongPinsLoaded = true
        alsongPins.clear()
        prefs.getString(KEY_ALSONG_PINS, "").orEmpty().lineSequence().forEach { line ->
            val at = line.indexOf('=')
            if (at > 0 && at < line.length - 1) alsongPins[line.substring(0, at)] = line.substring(at + 1)
        }
    }

    fun alsongPin(videoId: String): String? = kotlinx.atomicfu.locks.synchronized(alsongPinsLock) {
        ensureAlsongPinsLoadedLocked()
        alsongPins[videoId]
    }

    /** Null forgets the track's pick, so its lyrics are looked up automatically again. */
    fun setAlsongPin(videoId: String, lyricId: String?) {
        val saved = kotlinx.atomicfu.locks.synchronized(alsongPinsLock) {
            ensureAlsongPinsLoadedLocked()
            if (lyricId == null) {
                if (alsongPins.remove(videoId) == null) return
            } else {
                alsongPins.remove(videoId)
                alsongPins[videoId] = lyricId
                while (alsongPins.size > MAX_ALSONG_PINS) alsongPins.remove(alsongPins.keys.first())
            }
            alsongPins.entries.joinToString("\n") { "${it.key}=${it.value}" }
        }
        prefs.edit().putString(KEY_ALSONG_PINS, saved).apply()
        com.music.laya.data.lyrics.LyricsPicks.notifyChanged()
    }

    fun setTranslationPrompt(prompt: String) {
        translationPrompt.value = prompt.trim()
        prefs.edit().putString(KEY_TRANSLATION_PROMPT, translationPrompt.value).apply()
        applyTranslationEngines()
    }

    /** Hands the saved choice to the shared translation code, which keeps no settings of its own. */
    private fun applyTranslationEngines() {
        val engines = com.music.laya.data.lyrics.TranslationEngines
        engines.provider = translationProvider.value
        engines.microsoftKey = microsoftTranslatorKey.value
        engines.microsoftRegion = microsoftTranslatorRegion.value
        engines.geminiApiKey = geminiApiKey.value
        engines.geminiModel = geminiModel.value
        engines.claudeApiKey = claudeApiKey.value
        engines.claudeModel = claudeModel.value
        engines.customPrompt = translationPrompt.value
    }

    fun setSyncedLyrics(value: Boolean) {
        syncedLyrics.value = value
        prefs.edit().putBoolean(KEY_SYNCED_LYRICS, value).apply()
    }

    fun setLyricsSources(value: Set<LyricsSource>) {
        lyricsSources.value = value
        prefs.edit()
            .putString(KEY_LYRICS_SOURCES, value.joinToString(",") { it.name })
            // Everything that was on the list this choice was made from, so a
            // later build can tell a source the user turned off from one they
            // have never been shown. See [readLyricsSources].
            .putString(KEY_LYRICS_SOURCES_SEEN, LyricsSource.offered.joinToString(",") { it.name })
            .apply()
    }

    /**
     * Stored as a joined list of names rather than a string set: a name that
     * no longer exists — a source dropped in a later build — has to fall out
     * quietly, and the default when nothing has been saved is "all of them",
     * which a missing key and an empty set would otherwise be unable to tell
     * apart.
     *
     * A source *added* by an upgrade is enabled rather than left out. Absence
     * from a saved list is a decision only about the sources that list was
     * chosen from; a new one was never on it, so its absence says nothing, and
     * treating it as "off" would ship a source nobody could discover without
     * first going and looking for it. [KEY_LYRICS_SOURCES_SEEN] is what makes
     * the two cases distinguishable — before it existed, [LEGACY_SOURCES]
     * stands in as the list of everything there was to have an opinion about.
     */
    private fun readLyricsSources(): Set<LyricsSource> {
        val stored = prefs.getString(KEY_LYRICS_SOURCES, null)
            ?: return LyricsSource.offered.toSet()
        val chosen = stored.split(",").toSources()
        val seen = prefs.getString(KEY_LYRICS_SOURCES_SEEN, null)
            ?.split(",")?.toSources()
            ?: LEGACY_SOURCES
        return (chosen + LyricsSource.entries.filter { it !in seen }).filterNot { it.hidden }.toSet()
    }

    private fun List<String>.toSources(): Set<LyricsSource> =
        mapNotNull { name -> LyricsSource.entries.firstOrNull { it.name == name } }.toSet()

    /**
     * The sources that existed before [KEY_LYRICS_SOURCES_SEEN] was written.
     * Fixed forever: it describes what an old build could have saved, so it
     * does not grow when [LyricsSource] does.
     */
    private val LEGACY_SOURCES = setOf(
        LyricsSource.LYRICS_PLUS,
        LyricsSource.PAXSENIX,
        LyricsSource.BETTER_LYRICS,
        LyricsSource.SIMP_MUSIC,
        LyricsSource.KUGOU,
        LyricsSource.LRCLIB,
        LyricsSource.MUSIXMATCH,
        LyricsSource.GENIUS,
    )

    fun setLyricsSourceOrder(value: List<LyricsSource>) {
        lyricsSourceOrder.value = value
        prefs.edit().putString(KEY_LYRICS_SOURCE_ORDER, value.joinToString(",") { it.name }).apply()
    }

    /**
     * A named source dropped from the stored order — an upgrade removed or
     * hid it since it was saved — falls out on read; one added since slots in
     * after its declared neighbour (see [LyricsSource.ordered]), so a fresh
     * install and an upgraded one agree on where a new source lands until the
     * user says otherwise.
     */
    private fun readLyricsSourceOrder(): List<LyricsSource> {
        val stored = prefs.getString(KEY_LYRICS_SOURCE_ORDER, null)
            ?: return LyricsSource.offered
        val saved = stored.split(",")
            .mapNotNull { name -> LyricsSource.entries.firstOrNull { it.name == name } }
        return LyricsSource.ordered(saved)
    }

    fun setPrioritizeSyllableSync(value: Boolean) {
        prioritizeSyllableSync.value = value
        prefs.edit().putBoolean(KEY_PRIORITIZE_SYLLABLE_SYNC, value).apply()
    }

    fun setPaxSenixApiKey(value: String) {
        val normalized = com.music.laya.data.lyrics.normalizePaxSenixApiKey(value)
        writeAccountSecret(KEY_PAXSENIX_API_KEY, normalized, paxSenixApiKey)
        com.music.laya.data.lyrics.PaxSenix.setApiKey(paxSenixApiKey.value)
    }

    /**
     * Puts the source list, its order and [prioritizeSyllableSync] back the
     * way a fresh install finds them. [syncedLyrics] itself is left alone —
     * this is "start over on *which* lyrics", not "turn lyrics off".
     */
    fun resetLyricsSourceSettings() {
        setLyricsSources(LyricsSource.offered.toSet())
        setLyricsSourceOrder(LyricsSource.offered)
        setPrioritizeSyllableSync(false)
    }

    fun setAnimatedCanvas(value: Boolean) {
        animatedCanvas.value = value
        prefs.edit().putBoolean(KEY_ANIMATED_CANVAS, value).apply()
    }

    fun setCanvasOverCellular(value: Boolean) {
        canvasOverCellular.value = value
        prefs.edit().putBoolean(KEY_CANVAS_OVER_CELLULAR, value).apply()
    }

    fun setSpotifyCanvasAutoHide(value: Boolean) {
        spotifyCanvasAutoHide.value = value
        prefs.edit().putBoolean(KEY_SPOTIFY_CANVAS_AUTO_HIDE, value).apply()
    }

    fun setPrioritizeSpotifyCanvas(value: Boolean) {
        prioritizeSpotifyCanvas.value = value
        prefs.edit().putBoolean(KEY_PRIORITIZE_SPOTIFY_CANVAS, value).apply()
    }

    fun setSignatureApiEnabled(value: Boolean) {
        signatureApiEnabled.value = value
        prefs.edit().putBoolean(KEY_SIGNATURE_API_ENABLED, value).apply()
    }

    /** Normalizes (trim + strip trailing slash); blank goes back to the built-in server. */
    fun setSignatureApiUrl(value: String) {
        // The built-in address is never kept as a saved one.
        val normalized = normalizeSignatureApiUrl(value).takeUnless { it == defaultSignatureApiUrl }.orEmpty()
        customSignatureApiUrl.value = normalized
        signatureApiUrl.value = normalized.ifBlank { defaultSignatureApiUrl }
        prefs.edit().putString(KEY_SIGNATURE_API_URL, normalized).apply()
    }

    fun setFullBleedArtwork(value: Boolean) {
        fullBleedArtwork.value = value
        prefs.edit().putBoolean(KEY_FULL_BLEED_ARTWORK, value).apply()
    }

    fun setLegacyMeshGradient(value: Boolean) {
        legacyMeshGradient.value = value
        prefs.edit().putBoolean(KEY_LEGACY_MESH_GRADIENT, value).apply()
    }

    fun setLastPlayerScreen(value: LastPlayerScreen) {
        if (lastPlayerScreen.value == value) return
        lastPlayerScreen.value = value
        prefs.edit().putString(KEY_LAST_PLAYER_SCREEN, value.name).apply()
    }

    /**
     * Clamped to [DEFAULT_CACHE_LIMIT_BYTES]..[MAX_CACHE_LIMIT_BYTES] — the floor is the default, not zero.
     * Anything past [MAX_CACHE_LIMIT_BYTES] is [UNLIMITED_CACHE_LIMIT_BYTES].
     */
    fun setAudioCacheLimitBytes(value: Long) {
        val clamped = clampCacheLimit(value)
        audioCacheLimitBytes.value = clamped
        prefs.edit().putLong(KEY_CACHE_LIMIT, clamped).apply()
    }

    private fun clampCacheLimit(value: Long): Long =
        if (value > MAX_CACHE_LIMIT_BYTES) UNLIMITED_CACHE_LIMIT_BYTES
        else value.coerceAtLeast(DEFAULT_CACHE_LIMIT_BYTES)

    fun setShowCacheFolder(value: Boolean) {
        showCacheFolder.value = value
        prefs.edit().putBoolean(KEY_SHOW_CACHE_FOLDER, value).apply()
    }

    fun setLastfmEnabled(value: Boolean) {
        lastfmEnabled.value = value
        prefs.edit().putBoolean(KEY_LASTFM_ENABLED, value).apply()
    }

    fun setLastfmUsername(value: String) {
        lastfmUsername.value = value
        prefs.edit().putString(KEY_LASTFM_USERNAME, value).apply()
    }

    fun setLastfmSessionKey(value: String) {
        writeAccountSecret(KEY_LASTFM_SESSION_KEY, value, lastfmSessionKey)
    }

    fun setLastfmApiKey(value: String) {
        writeAccountSecret(KEY_LASTFM_API_KEY, value, lastfmApiKey)
    }

    fun setLastfmSecret(value: String) {
        writeAccountSecret(KEY_LASTFM_SECRET, value, lastfmSecret)
    }

    fun setLastfmEndpoint(value: String) {
        lastfmEndpoint.value = value
        prefs.edit().putString(KEY_LASTFM_ENDPOINT, value).apply()
    }

    var spotifyProfileCache: String
        get() = if (this::prefs.isInitialized) prefs.getString(KEY_SPOTIFY_PROFILE_CACHE, "").orEmpty() else ""
        set(value) {
            if (this::prefs.isInitialized) prefs.edit().putString(KEY_SPOTIFY_PROFILE_CACHE, value).apply()
        }

    fun setSpotifySpdcToken(value: String) {
        writeAccountSecret(KEY_SPOTIFY_SPDC_TOKEN, value, spotifySpdcToken)
        host.spotifyTokenChanged()
    }

    fun setSpotifyLikeSync(value: Boolean) {
        spotifyLikeSync.value = value
        prefs.edit().putBoolean(KEY_SPOTIFY_LIKE_SYNC, value).apply()
    }

    fun setLastfmScrobbleEnabled(value: Boolean) {
        lastfmScrobbleEnabled.value = value
        if (!value) lastfmNowPlaying.value = false
        prefs.edit()
            .putBoolean(KEY_LASTFM_SCROBBLE_ENABLED, value)
            .putBoolean(KEY_LASTFM_NOW_PLAYING, if (value) lastfmNowPlaying.value else false)
            .apply()
    }

    fun setLastfmNowPlaying(value: Boolean) {
        if (!lastfmScrobbleEnabled.value && value) return
        lastfmNowPlaying.value = value
        prefs.edit().putBoolean(KEY_LASTFM_NOW_PLAYING, value).apply()
    }

    fun setOutputPcmMode(value: OutputPcmMode) {
        outputPcmMode.value = value
        prefs.edit().putString(KEY_OUTPUT_PCM_MODE, value.name).apply()
    }

    fun setBitPerfectMode(value: BitPerfectMode) {
        bitPerfectMode.value = value
        prefs.edit().putString(KEY_BIT_PERFECT_MODE, value.name).apply()
    }

    fun setUsbAllowFixedVolume(value: Boolean) {
        usbAllowFixedVolume.value = value
        prefs.edit().putBoolean(KEY_USB_ALLOW_FIXED_VOLUME, value).apply()
    }

    fun setUsbSoftwareVolume(value: Boolean) {
        usbSoftwareVolume.value = value
        prefs.edit().putBoolean(KEY_USB_SOFTWARE_VOLUME, value).apply()
    }

    fun setConvertForLimitedDac(value: Boolean) {
        convertForLimitedDac.value = value
        prefs.edit().putBoolean(KEY_CONVERT_FOR_LIMITED_DAC, value).apply()
    }

    fun setPreferUsbDac(value: Boolean) {
        preferUsbDac.value = value
        prefs.edit().putBoolean(KEY_PREFER_USB_DAC, value).apply()
    }

    fun setLoudnessOffOnSpeaker(value: Boolean) {
        loudnessOffOnSpeaker.value = value
        prefs.edit().putBoolean(KEY_LOUDNESS_OFF_ON_SPEAKER, value).apply()
    }

    fun setLoudnessNormalization(value: Boolean) {
        loudnessNormalization.value = value
        prefs.edit().putBoolean(KEY_LOUDNESS_NORMALIZATION, value).apply()
    }

    fun setExportDownloads(value: Boolean) {
        exportDownloads.value = value
        prefs.edit().putBoolean(KEY_EXPORT_DOWNLOADS, value).apply()
    }

    fun setLastfmPrimaryArtistOnly(value: Boolean) {
        lastfmPrimaryArtistOnly.value = value
        prefs.edit().putBoolean(KEY_LASTFM_PRIMARY_ARTIST_ONLY, value).apply()
    }

    fun setScrobbleMinDuration(value: Int) {
        scrobbleMinDuration.value = value
        prefs.edit().putInt(KEY_SCROBBLE_MIN_DURATION, value).apply()
    }

    fun setScrobbleDelayPercent(value: Float) {
        scrobbleDelayPercent.value = value
        prefs.edit().putFloat(KEY_SCROBBLE_DELAY_PERCENT, value).apply()
    }

    fun setScrobbleDelaySeconds(value: Int) {
        scrobbleDelaySeconds.value = value
        prefs.edit().putInt(KEY_SCROBBLE_DELAY_SECONDS, value).apply()
    }

    fun setListenBrainzEnabled(value: Boolean) {
        listenBrainzEnabled.value = value
        prefs.edit().putBoolean(KEY_LISTENBRAINZ_ENABLED, value).apply()
    }

    fun setListenBrainzToken(value: String) {
        writeAccountSecret(KEY_LISTENBRAINZ_TOKEN, value, listenBrainzToken)
    }

    fun setListenBrainzPrimaryArtistOnly(value: Boolean) {
        listenBrainzPrimaryArtistOnly.value = value
        prefs.edit().putBoolean(KEY_LISTENBRAINZ_PRIMARY_ARTIST_ONLY, value).apply()
    }

    private fun loadDiscordSignIn() {
        val storedDiscordToken = host.discordToken.orEmpty()
        val refused = storedDiscordToken.isNotEmpty() && prefs.getBoolean(KEY_DISCORD_SIGN_IN_REFUSED, false)
        val signIn = _discordSignIn.value.takeIf { it.token == storedDiscordToken && it.refused == refused }
            ?: DiscordSignIn(storedDiscordToken, refused)
        val profile = if (!refused && storedDiscordToken.isNotEmpty() &&
            prefs.getString(KEY_DISCORD_PROFILE_OWNER, null) == discordProfileOwner(storedDiscordToken)
        ) {
            DiscordProfile(
                signIn,
                prefs.getString(KEY_DISCORD_USERNAME, "").orEmpty(),
                prefs.getString(KEY_DISCORD_NAME, "").orEmpty(),
                prefs.getString(KEY_DISCORD_AVATAR, null),
            )
        } else null
        publishDiscordProfile(profile)
        discordToken.value = storedDiscordToken
        _discordSignIn.value = signIn
    }

    /** Writes through to the encrypted store; pass "" to disconnect. */
    fun setDiscordToken(value: String, verifiedProfile: UserInfo? = null) {
        kotlinx.atomicfu.locks.synchronized(discordSignInLock) {
            val current = _discordSignIn.value
            if (verifiedProfile == null && current.token == value && !current.refused) return
            if (!host.saveDiscordToken(value.ifEmpty { null })) {
                loadDiscordSignIn()
                return
            }
            val signIn = DiscordSignIn(value)
            val profile = verifiedProfile?.let { DiscordProfile(signIn, it.username, it.name, it.avatar) }
            persistDiscordProfile(prefs.edit().remove(KEY_DISCORD_SIGN_IN_REFUSED), profile)
            publishDiscordProfile(profile)
            discordToken.value = value
            _discordSignIn.value = signIn
        }
    }

    fun refuseDiscordSignIn(signIn: DiscordSignIn): Boolean =
        kotlinx.atomicfu.locks.synchronized(discordSignInLock) {
            if (_discordSignIn.value !== signIn || signIn.refused || signIn.token.isEmpty()) {
                return@synchronized false
            }
            prefs.edit().putBoolean(KEY_DISCORD_SIGN_IN_REFUSED, true).apply()
            publishDiscordProfile(null)
            _discordSignIn.value = DiscordSignIn(signIn.token, refused = true)
            true
        }

    fun updateDiscordProfile(signIn: DiscordSignIn, info: UserInfo) {
        kotlinx.atomicfu.locks.synchronized(discordSignInLock) {
            if (_discordSignIn.value !== signIn || signIn.refused || signIn.token.isEmpty()) return
            val profile = DiscordProfile(signIn, info.username, info.name, info.avatar)
            persistDiscordProfile(prefs.edit(), profile)
            publishDiscordProfile(profile)
        }
    }

    private fun publishDiscordProfile(profile: DiscordProfile?) {
        _discordProfile.value = profile
        discordUsername.value = profile?.username.orEmpty()
        discordName.value = profile?.name.orEmpty()
        discordAvatar.value = profile?.avatar.orEmpty()
    }

    private fun discordProfileOwner(token: String) = token.encodeUtf8().sha256().hex()

    private fun persistDiscordProfile(editor: Prefs.Editor, profile: DiscordProfile?) {
        editor.remove(KEY_DISCORD_PROFILE_OWNER)
        if (profile == null) {
            editor.remove(KEY_DISCORD_USERNAME).remove(KEY_DISCORD_NAME).remove(KEY_DISCORD_AVATAR)
        } else {
            editor.putString(KEY_DISCORD_USERNAME, profile.username)
                .putString(KEY_DISCORD_NAME, profile.name)
                .putString(KEY_DISCORD_AVATAR, profile.avatar.orEmpty())
                .putString(KEY_DISCORD_PROFILE_OWNER, discordProfileOwner(profile.signIn.token))
        }
        editor.apply()
    }

    fun setDiscordRpcEnabled(value: Boolean) {
        discordRpcEnabled.value = value
        prefs.edit().putBoolean(KEY_DISCORD_RPC_ENABLED, value).apply()
    }

    fun setDiscordUseDetails(value: Boolean) {
        discordUseDetails.value = value
        prefs.edit().putBoolean(KEY_DISCORD_USE_DETAILS, value).apply()
    }

    fun setDiscordShowAudioQuality(value: Boolean) {
        discordShowAudioQuality.value = value
        prefs.edit().putBoolean(KEY_DISCORD_SHOW_AUDIO_QUALITY, value).apply()
    }

    fun setDiscordAdvancedMode(value: Boolean) {
        discordAdvancedMode.value = value
        prefs.edit().putBoolean(KEY_DISCORD_ADVANCED_MODE, value).apply()
    }

    fun setDiscordStatus(value: String) {
        discordStatus.value = value
        prefs.edit().putString(KEY_DISCORD_STATUS, value).apply()
    }

    fun setDiscordActivityType(value: String) {
        discordActivityType.value = value
        prefs.edit().putString(KEY_DISCORD_ACTIVITY_TYPE, value).apply()
    }

    fun setDiscordActivityName(value: String) {
        discordActivityName.value = value
        prefs.edit().putString(KEY_DISCORD_ACTIVITY_NAME, value).apply()
    }

    fun setDiscordButton1Text(value: String) {
        discordButton1Text.value = value
        prefs.edit().putString(KEY_DISCORD_BUTTON_1_TEXT, value).apply()
    }

    fun setDiscordButton1Visible(value: Boolean) {
        discordButton1Visible.value = value
        prefs.edit().putBoolean(KEY_DISCORD_BUTTON_1_VISIBLE, value).apply()
    }

    fun setDiscordButton2Text(value: String) {
        discordButton2Text.value = value
        prefs.edit().putString(KEY_DISCORD_BUTTON_2_TEXT, value).apply()
    }

    fun setDiscordButton2Visible(value: Boolean) {
        discordButton2Visible.value = value
        prefs.edit().putBoolean(KEY_DISCORD_BUTTON_2_VISIBLE, value).apply()
    }

    fun setDiscordInfoDismissed(value: Boolean) {
        discordInfoDismissed.value = value
        prefs.edit().putBoolean(KEY_DISCORD_INFO_DISMISSED, value).apply()
    }

    fun setReplayGenres(value: Boolean) {
        replayGenres.value = value
        prefs.edit().putBoolean(KEY_REPLAY_GENRES, value).apply()
    }

    fun setFilterNonMusicAudio(value: Boolean) {
        filterNonMusicAudio.value = value
        prefs.edit().putBoolean(KEY_FILTER_NON_MUSIC_AUDIO, value).apply()
    }

    fun setLocalMusicSort(value: LocalMusicSort) {
        localMusicSort.value = value
        prefs.edit().putString(KEY_LOCAL_MUSIC_SORT, value.name).apply()
    }

    fun setDownloadedMusicSort(value: LocalMusicSort) {
        downloadedMusicSort.value = value
        prefs.edit().putString(KEY_DOWNLOADED_MUSIC_SORT, value.name).apply()
    }

    fun setLibrarySort(value: LibrarySort) {
        librarySort.value = value
        prefs.edit().putString(KEY_LIBRARY_SORT, value.name).apply()
    }


    fun setDetailSongSort(browseId: String, value: SongSort) {
        detailSongSorts.value = detailSongSorts.value + (browseId to value)
        prefs.edit().putString(
            KEY_DETAIL_SONG_SORTS,
            detailSongSorts.value.entries.joinToString(",") { (id, sort) -> "$id=${sort.name}" },
        ).apply()
    }

    fun setLocalMusicViewType(value: LibraryViewType) {
        localMusicViewType.value = value
        prefs.edit().putString(KEY_LOCAL_MUSIC_VIEW_TYPE, value.name).apply()
    }

    fun setDownloadedMusicViewType(value: LibraryViewType) {
        downloadedMusicViewType.value = value
        prefs.edit().putString(KEY_DOWNLOADED_MUSIC_VIEW_TYPE, value.name).apply()
    }

    fun setHomeRecentsViewType(value: LibraryViewType) {
        homeRecentsViewType.value = value
        prefs.edit().putString(KEY_HOME_RECENTS_VIEW_TYPE, value.name).apply()
    }

    fun setLocalMusicFolderUri(value: String) {
        localMusicFolderUri.value = value
        prefs.edit().putString(KEY_LOCAL_MUSIC_FOLDER_URI, value).apply()
    }

    fun setWebDavUrl(value: String) {
        val normalized = value.trim().trimEnd('/')
        webdavUrl.value = normalized
        prefs.edit().putString(KEY_WEBDAV_URL, normalized).apply()
        publishWebDavAuth()
    }

    fun setWebDavUsername(value: String) {
        val normalized = value.trim()
        webdavUsername.value = normalized
        prefs.edit().putString(KEY_WEBDAV_USERNAME, normalized).apply()
        publishWebDavAuth()
    }

    /** Writes through to the encrypted store; pass "" to forget. */
    fun setWebDavPassword(value: String) {
        webdavPassword.value = value
        host.webdavPassword = value.ifEmpty { null }
        publishWebDavAuth()
    }

    fun clearWebDav() {
        setWebDavUrl("")
        setWebDavUsername("")
        setWebDavPassword("")
    }

    fun setSmbHost(value: String) {
        val normalized = value.trim()
        smbHost.value = normalized
        prefs.edit().putString(KEY_SMB_HOST, normalized).apply()
        publishSmbAuth()
    }

    fun setSmbShare(value: String) {
        val normalized = value.trim().trim('/')
        smbShare.value = normalized
        prefs.edit().putString(KEY_SMB_SHARE, normalized).apply()
        publishSmbAuth()
    }

    fun setSmbBasePath(value: String) {
        val normalized = value.trim().trim('/')
        smbBasePath.value = normalized
        prefs.edit().putString(KEY_SMB_BASE_PATH, normalized).apply()
        publishSmbAuth()
    }

    fun setSmbUsername(value: String) {
        val normalized = value.trim()
        smbUsername.value = normalized
        prefs.edit().putString(KEY_SMB_USERNAME, normalized).apply()
        publishSmbAuth()
    }

    /** Writes through to the encrypted store; pass "" to forget. */
    fun setSmbPassword(value: String) {
        smbPassword.value = value
        host.smbPassword = value.ifEmpty { null }
        publishSmbAuth()
    }

    fun clearSmb() {
        setSmbHost("")
        setSmbShare("")
        setSmbBasePath("")
        setSmbUsername("")
        setSmbPassword("")
    }

    private fun publishSmbAuth() {
        if (!this::prefs.isInitialized || !this::host.isInitialized) return
        host.smbAuthChanged(
            smbHost.value,
            smbShare.value,
            smbBasePath.value,
            smbUsername.value,
            smbPassword.value,
        )
    }

    private fun publishWebDavAuth() {
        if (!this::prefs.isInitialized || !this::host.isInitialized) return
        host.webdavAuthChanged(
            webdavUrl.value,
            webdavUsername.value,
            webdavPassword.value,
        )
    }

    private fun readLocalMusicSort(key: String): LocalMusicSort =
        prefs.getString(key, null)
            ?.let { saved -> LocalMusicSort.entries.firstOrNull { it.name == saved } }
            ?: LocalMusicSort.TITLE_ASC

    private fun readLibraryViewType(key: String): LibraryViewType =
        prefs.getString(key, null)
            ?.let { saved -> LibraryViewType.entries.firstOrNull { it.name == saved } }
            ?: LibraryViewType.LIST

    /**
     * Pins or unpins [browseId], returning whether it is pinned afterwards.
     *
     * Pinning past [MAX_PINNED_PLAYLISTS] is refused rather than evicting the
     * oldest pin: a silent swap would mean a playlist someone pinned on purpose
     * disappears from the row without them ever having touched it, the moment
     * they pin a sixth. Unpinning always succeeds.
     */
    fun togglePinnedPlaylist(browseId: String): Boolean {
        val current = pinnedPlaylists.value
        val updated = when {
            browseId in current -> current - browseId
            current.size >= MAX_PINNED_PLAYLISTS -> return false
            else -> current + browseId
        }
        pinnedPlaylists.value = updated
        prefs.edit().putString(KEY_PINNED_PLAYLISTS, updated.joinToString(",")).apply()
        return browseId in updated
    }

    private fun readDetailSongSorts(): Map<String, SongSort> =
        prefs.getString(KEY_DETAIL_SONG_SORTS, null)
            ?.split(",")
            ?.mapNotNull { entry ->
                val id = entry.substringBefore('=', "")
                val sort = SongSort.entries.firstOrNull { it.name == entry.substringAfter('=', "") }
                if (id.isBlank() || sort == null) null else id to sort
            }
            ?.toMap()
            ?: emptyMap()

    fun setSplashScreen(value: Boolean) { splashScreen.value = value; prefs.edit().putBoolean(KEY_SPLASH_SCREEN, value).apply() }
    fun setColorBackground(value: Boolean) { colorBackground.value = value; prefs.edit().putBoolean(KEY_COLOR_BACKGROUND, value).apply() }
    fun setDirectSourceStream(value: Boolean) { directSourceStream.value = value; prefs.edit().putBoolean(KEY_DIRECT_SOURCE_STREAM, value).apply() }
    fun setHomeSpeedDial(value: Boolean) { homeSpeedDial.value = value; prefs.edit().putBoolean(KEY_HOME_SPEED_DIAL, value).apply() }
    fun setHomeArtistDial(value: Boolean) { homeArtistDial.value = value; prefs.edit().putBoolean(KEY_HOME_ARTIST_DIAL, value).apply() }
    fun setLosslessAutoReverify(value: Boolean) { losslessAutoReverify.value = value; prefs.edit().putBoolean(KEY_LOSSLESS_AUTO_REVERIFY, value).apply() }
    fun setHomeLeadHero(value: Boolean) { homeLeadHero.value = value; prefs.edit().putBoolean(KEY_HOME_LEAD_HERO, value).apply() }
    fun setHomeLuckyTile(value: Boolean) { homeLuckyTile.value = value; prefs.edit().putBoolean(KEY_HOME_LUCKY_TILE, value).apply() }
    fun setHomeDialSource(value: HomeDialSource) { homeDialSource.value = value; prefs.edit().putString(KEY_HOME_DIAL_SOURCE, value.name).apply() }
    fun setHomeDialRows(value: Int) {
        val rows = value.coerceIn(HOME_DIAL_ROWS)
        homeDialRows.value = rows
        prefs.edit().putInt(KEY_HOME_DIAL_ROWS, rows).apply()
    }
    fun setHomeDialLabels(value: Boolean) { homeDialLabels.value = value; prefs.edit().putBoolean(KEY_HOME_DIAL_LABELS, value).apply() }
    fun setHomeDialPinIcon(value: Boolean) { homeDialPinIcon.value = value; prefs.edit().putBoolean(KEY_HOME_DIAL_PIN_ICON, value).apply() }
    fun setHomeDialNewReleaseTags(value: Boolean) { homeDialNewReleaseTags.value = value; prefs.edit().putBoolean(KEY_HOME_DIAL_NEW_TAGS, value).apply() }
    fun setHomeDialTileStyle(value: HomeDialTileStyle) { homeDialTileStyle.value = value; prefs.edit().putString(KEY_HOME_DIAL_TILE_STYLE, value.name).apply() }
    fun setHomeArtistDialOrder(ids: List<String>) {
        homeArtistDialOrder.value = ids
        prefs.edit().putString(KEY_HOME_ARTIST_DIAL_ORDER, ids.joinToString(",")).apply()
    }
    /** Takes [id] off the dials (true) or puts it back (false). */
    fun setHiddenFromDial(id: String, hidden: Boolean) {
        val next = if (hidden) hiddenFromDial.value + id else hiddenFromDial.value - id
        hiddenFromDial.value = next
        prefs.edit().putString(KEY_HIDDEN_FROM_DIAL, next.joinToString(",")).apply()
    }
    /** The last deal of a dial ([key]), as the dial's own encoding, so the next launch starts with it. */
    fun savedHomeDial(key: String): String? = prefs.getString(KEY_SAVED_DIAL_PREFIX + key, null)
    fun saveHomeDial(key: String, encoded: String) { prefs.edit().putString(KEY_SAVED_DIAL_PREFIX + key, encoded).apply() }

    private fun readIdList(key: String): List<String> =
        prefs.getString(key, null)?.split(",")?.filter { it.isNotBlank() }.orEmpty()

    private fun readPinnedPlaylists(): List<String> {
        val stored = prefs.getString(KEY_PINNED_PLAYLISTS, null) ?: return emptyList()
        return stored.split(",").filter { it.isNotBlank() }
    }

    /** Forgets the account: token and cached profile. */
    fun clearDiscordAccount() {
        setDiscordToken("")
    }

    // ── Backup ──────────────────────────────────────────────────────────────

    /**
     * Every stored preference, for an export.
     *
     * Read off the preference file wholesale rather than assembled from the
     * flows above, so a setting added in a later build is in the backup the day
     * it is added instead of the day somebody remembers to list it here. What is
     * *left out* is therefore the part worth stating explicitly, and it is
     * [SECRETS]: an export is a file the user is about to put in Drive or a
     * chat, and a scrobbler session key or an API secret in it is a credential
     * that has left the device in plain text. Signing back in after a restore is
     * a minute; a leaked session key is not recoverable at all.
     *
     * The Discord token is not here for the same reason and one more: it never
     * reaches this file. It lives in the encrypted store — see [AuthStore] — and
     * so does the YouTube cookie, which means neither can be exported by
     * accident.
     */
    fun exportPrefs(): Map<String, Any?> {
        if (!this::prefs.isInitialized) return emptyMap()
        return host.dumpPrefs().filterKeys { it !in SECRETS && it !in DEVICE_LOCAL }
    }

    /**
     * Replaces the preference file with [values] and re-reads it.
     *
     * A replace, not a merge: a partial restore leaves a device holding half of
     * one configuration and half of another, which is the one outcome nobody
     * asked for. Keys in [SECRETS] survive untouched — they were never in the
     * file being restored from, and clearing them would sign the user out of
     * services the backup has nothing to say about.
     */
    fun importPrefs(values: Map<String, Any?>) {
        if (!this::prefs.isInitialized) return
        kotlinx.atomicfu.locks.synchronized(discordSignInLock) {
            val kept = host.dumpPrefs().filterKeys { it in SECRETS || it in DEVICE_LOCAL }
            host.replacePrefs(kept + values.filterKeys { it !in SECRETS && it !in DEVICE_LOCAL })
            reload()
        }
    }

    /**
     * Account tokens that [AppSettingsHost.managesAccountSecrets] moves out of
     * the plain settings file. That file is in Android's cloud backup and
     * device-to-device transfer, and these grant access to the user's
     * accounts, so they live in the encrypted store, which is excluded.
     */
    private val ACCOUNT_SECRETS = setOf(
        KEY_LASTFM_SESSION_KEY,
        KEY_LASTFM_API_KEY,
        KEY_LASTFM_SECRET,
        KEY_LISTENBRAINZ_TOKEN,
        KEY_SPOTIFY_SPDC_TOKEN,
        KEY_PAXSENIX_API_KEY,
    )

    private fun migrateTranslationSecret(key: String): String {
        val legacy = prefs.getString(key, "").orEmpty()
        val existing = host.readTranslationSecret(key).getOrElse {
            unreadableTranslationSecrets += key
            return legacy
        }
        if (legacy.isEmpty()) {
            if (prefs.contains(key)) prefs.edit().remove(key).apply()
            return existing.orEmpty()
        }
        val target = existing?.takeIf { it.isNotEmpty() } ?: legacy
        val persisted = host.saveTranslationSecret(key, target) &&
            host.readTranslationSecret(key).getOrNull() == target
        if (persisted) prefs.edit().remove(key).apply()
        return target
    }

    /** Moves any value an older version left in plain prefs into the host's store. */
    private fun migrateAccountSecrets() {
        if (!host.managesAccountSecrets) return
        for (key in ACCOUNT_SECRETS) {
            val legacy = prefs.getString(key, "").orEmpty()
            if (legacy.isNotEmpty()) {
                // A downgraded version can change the plain token without seeing the encrypted one.
                if (saveLegacyAccountSecret(key, legacy)) host.removePreferenceDurably(prefs.s, key)
            } else if (prefs.contains(key)) {
                host.removePreferenceDurably(prefs.s, key)
            }
        }
    }

    private fun saveLegacyAccountSecret(key: String, legacy: String): Boolean =
        host.setAccountSecret(key, legacy) && host.accountSecret(key) == legacy

    private fun readAccountSecret(key: String): String =
        if (host.managesAccountSecrets) {
            prefs.getString(key, "").orEmpty().ifEmpty { host.accountSecret(key).orEmpty() }
        } else {
            prefs.getString(key, "").orEmpty()
        }

    /** Publishes [value] to [flow] only after durable persistence succeeds. */
    private fun writeAccountSecret(key: String, value: String, flow: MutableStateFlow<String>) {
        if (host.managesAccountSecrets) {
            if (value.isEmpty()) {
                // Unconditional: an earlier async removal can hide a plain copy still on disk, which the next launch would migrate back.
                if (!host.removePreferenceDurably(prefs.s, key)) {
                    flow.value = readAccountSecret(key)
                    return
                }
                val persisted = host.setAccountSecret(key, value)
                if (!persisted) {
                    flow.value = readAccountSecret(key)
                    return
                }
                flow.value = value
            } else {
                // Write the new encrypted token first so an unwritable secure store never destroys a newer legacy token.
                val persisted = host.setAccountSecret(key, value) && host.accountSecret(key) == value
                if (!persisted) {
                    flow.value = readAccountSecret(key)
                    return
                }
                if (!host.removePreferenceDurably(prefs.s, key)) {
                    flow.value = readAccountSecret(key)
                    return
                }
                flow.value = value
            }
        } else {
            prefs.edit().putString(key, value).apply()
            flow.value = value
        }
    }

    /**
     * Preferences an export must not carry — credentials, not configuration.
     * See [exportPrefs].
     */
    private val SECRETS = setOf(
        KEY_LASTFM_SESSION_KEY,
        KEY_LASTFM_API_KEY,
        KEY_LASTFM_SECRET,
        KEY_LISTENBRAINZ_TOKEN,
        KEY_SPOTIFY_SPDC_TOKEN,
        KEY_PAXSENIX_API_KEY,
        KEY_MICROSOFT_TRANSLATOR_KEY,
        KEY_GEMINI_API_KEY,
        KEY_CLAUDE_API_KEY,
    )

    /**
     * Preferences that describe *this device* rather than this configuration,
     * and so are neither exported nor overwritten by an import.
     *
     * [Downloads][com.music.laya.download.Downloads] keeps its record of
     * what is saved in this same preference file, and that record is a list of
     * files on this phone's storage. Carrying it into a backup would restore a
     * folder full of tracks that are not here; clearing it on import would leave
     * the files on disk with nothing pointing at them, which is worse — the
     * Downloads page would read as empty while the space stayed used.
     */
    private val DEVICE_LOCAL = setOf(
        "downloaded_tracks",
        "downloaded_tracks_metadata",
        "downloaded_collections",
        KEY_LOCAL_MUSIC_FOLDER_URI,
        KEY_LAST_VERSION_CODE,
        KEY_ONBOARDING_COMPLETE,
        KEY_SPOTIFY_PROFILE_CACHE,
        KEY_DISCORD_SIGN_IN_REFUSED,
        KEY_DISCORD_PROFILE_OWNER,
        KEY_DISCORD_USERNAME,
        KEY_DISCORD_NAME,
        KEY_DISCORD_AVATAR,
    )

    const val DEFAULT_CACHE_LIMIT_BYTES = 512L * 1024 * 1024
    const val MAX_CACHE_LIMIT_BYTES = 10L * 1024 * 1024 * 1024

    /** The cache limit with no ceiling: only free storage bounds it. */
    const val UNLIMITED_CACHE_LIMIT_BYTES = Long.MAX_VALUE

    const val MIN_LYRICS_OFFSET_MS = -5_000
    const val MAX_LYRICS_OFFSET_MS = 5_000

    const val DEFAULT_UPGRADE_LENGTH_SLACK_SECONDS = 3
    const val MIN_UPGRADE_LENGTH_SLACK_SECONDS = 0
    const val MAX_UPGRADE_LENGTH_SLACK_SECONDS = 10

    /** Media3's `Player.REPEAT_MODE_OFF`, which is what gets persisted. */
    private const val REPEAT_MODE_OFF = 0

    private const val DEFAULT_PERFORMANCE_REFRESH_RATE = 120

    private fun normalizePerformanceRefreshRate(value: Int): Int =
        value.takeIf { it in 50..240 } ?: DEFAULT_PERFORMANCE_REFRESH_RATE

    /**
     * The address this build shipped pointed at (`SIGNATURE_API_URL` in `local.properties`), which
     * stands in until one is saved. Empty for a build that was given none.
     */
    val defaultSignatureApiUrl: String get() = normalizeSignatureApiUrl(if (this::host.isInitialized) host.signatureApiUrl else "") // "" until init(); readAll() republishes

    fun normalizeSignatureApiUrl(raw: String): String =
        raw.trim().trimEnd('/').take(500)

    private const val KEY_QUALITY_LEGACY = "audio_quality"
    private const val KEY_QUALITY_WIFI = "audio_quality_wifi"
    private const val KEY_QUALITY_CELLULAR = "audio_quality_cellular"
    private const val KEY_UPGRADE_LENGTH_SLACK_SECONDS = "upgrade_length_slack_seconds"
    private const val KEY_QUALITY_DOWNLOAD = "audio_quality_download"
    private const val KEY_WIFI_ONLY_DOWNLOADS = "wifi_only_downloads"
    private const val KEY_YOUTUBE_PREMIUM_AUDIO = "youtube_premium_audio"
    private const val KEY_EXPORT_DOWNLOADS = "export_downloads"
    private const val KEY_LOSSLESS = "lossless_audio"
    private const val KEY_CROSSFADE = "crossfade_seconds"
    private const val KEY_SMART_FADE = "smart_fade_enabled"
    private const val KEY_AUTOMIX_PERFORMANCE_MODE = "automix_performance_mode"
    private const val KEY_SKIP_SILENCE = "skip_silence"
    private const val KEY_OUTPUT_PCM_MODE = "output_pcm_mode"
    private const val KEY_PREFER_USB_DAC = "prefer_usb_dac"
    private const val KEY_BIT_PERFECT_MODE = "bit_perfect_mode"
    private const val KEY_USB_ALLOW_FIXED_VOLUME = "usb_allow_fixed_volume"
    private const val KEY_USB_SOFTWARE_VOLUME = "usb_software_volume"
    private const val KEY_CONVERT_FOR_LIMITED_DAC = "convert_for_limited_dac"
    private const val KEY_LOUDNESS_NORMALIZATION = "loudness_normalization"
    private const val KEY_LOUDNESS_OFF_ON_SPEAKER = "loudness_off_on_speaker"
    private const val KEY_DOLBY_ATMOS = "dolby_atmos"
    private const val KEY_SPATIAL_AUDIO = "spatial_audio"
    private const val KEY_EQ_ENABLED = "equalizer_enabled"
    private const val KEY_EQ_MODE = "equalizer_mode"
    private const val KEY_EQ_TONE_X = "equalizer_tone_x"
    private const val KEY_EQ_TONE_Y = "equalizer_tone_y"
    private const val KEY_EQ_FOCUSED = "equalizer_focused"
    private const val KEY_EQ_BALANCE = "equalizer_balance"
    private const val KEY_EQ_BANDS = "equalizer_bands"
    private const val KEY_REVERB_ENABLED = "reverb_enabled"
    private const val KEY_REVERB = "reverb"
    private const val KEY_SPEED = "playback_speed"
    private const val KEY_THEME = "theme_mode"
    private const val KEY_AUTOPLAY = "autoplay"
    private const val KEY_SHUFFLE_ENABLED = "shuffle_enabled"
    private const val KEY_REPEAT_MODE = "repeat_mode"
    private const val KEY_NERD_STATS = "show_nerd_stats"
    private const val KEY_SHOW_AUDIO_SOURCE = "show_audio_source"
    private const val KEY_SHOW_LOSSLESS_REASON = "show_lossless_reason"
    private const val KEY_SHOW_TOTAL_DURATION = "show_total_duration"
    private const val KEY_CONTINUOUS_SESSION_LOG = "continuous_session_log"
    private const val KEY_BEST_PART = "show_best_part"
    private const val KEY_LOCK_SCREEN_PLAYER = "lock_screen_player"
    private const val KEY_LOCK_SCREEN_LYRICS_INTERACTIVE = "lock_screen_lyrics_interactive"
    private const val KEY_LOCK_SCREEN_PROGRESS = "lock_screen_progress"
    private const val KEY_CACHE_LIMIT = "audio_cache_limit_bytes"
    private const val KEY_REDUCE_ANIMATION = "reduce_animation"
    private const val KEY_SYSTEM_FONT = "system_font"
    private const val KEY_ONBOARDING_COMPLETE = "onboarding_complete"
    private const val KEY_HIGH_PERFORMANCE_MODE = "high_performance_mode"
    private const val KEY_PERFORMANCE_REFRESH_RATE = "performance_refresh_rate"
    private const val KEY_STOP_ON_TASK_REMOVED = "stop_on_task_removed"
    private const val KEY_HIDE_VOLUME_BAR = "hide_volume_bar"
    private const val KEY_HIDE_STATUS_BAR_IN_PLAYER = "hide_status_bar_in_player"
    private const val KEY_HIDE_SONG_STATUS = "hide_song_status"
    private const val KEY_SHOW_QUEUE_HISTORY = "show_queue_history"
    private const val KEY_SWIPE_TO_PLAY_NEXT = "swipe_to_play_next"
    private const val KEY_SHOW_ADD_TO_END_OF_QUEUE = "show_add_to_end_of_queue"
    private const val KEY_FAST_COVER_TRANSITION = "fast_cover_transition"
    private const val KEY_HIDE_AI_SONGS = "hide_ai_songs"
    private const val KEY_LYRICS_CARD_LOGO = "lyrics_card_logo"
    private const val KEY_DONT_REPEAT_SUGGESTIONS = "dont_repeat_suggestions"
    private const val KEY_KEEP_AUTOPLAY_IN_REPEAT_ONE = "keep_autoplay_in_repeat_one"
    private const val KEY_AUTOPLAY_QUEUE_SIZE = "autoplay_queue_size"
    private const val KEY_PREFER_MUSIC_ONLY = "prefer_music_only"
    private const val KEY_MINI_PLAYER_VIDEO = "mini_player_video"
    private const val KEY_VIDEO_SCALE = "video_scale"
    private const val KEY_INDEPENDENT_VOLUME = "independent_volume"
    private const val KEY_APP_VOLUME = "app_volume"
    private const val KEY_SMART_VERSION_ALIGNMENT = "smart_version_alignment"
    private const val KEY_REDUCE_BLUR = "reduce_dynamic_blur"
    private const val KEY_LIQUID_GLASS = "liquid_glass"
    private const val KEY_LYRICS_BLUR = "lyrics_blur"
    private const val KEY_LYRICS_OFFSET_MS = "lyrics_offset_ms"
    private const val KEY_TRACK_LYRICS_OFFSET_PREFIX = "track_lyrics_offset_"
    private const val KEY_TRANSLATION_LANGUAGE = "translation_language"
    private const val KEY_TRANSLATION_PROVIDER = "translation_provider"
    private const val KEY_MICROSOFT_TRANSLATOR_KEY = "microsoft_translator_key"
    private const val KEY_MICROSOFT_TRANSLATOR_REGION = "microsoft_translator_region"
    private const val KEY_GEMINI_API_KEY = "gemini_api_key"
    private const val KEY_GEMINI_MODEL = "gemini_model"
    private const val KEY_CLAUDE_API_KEY = "claude_api_key"
    private const val KEY_CLAUDE_MODEL = "claude_model"
    private const val KEY_TRANSLATION_PROMPT = "translation_prompt"
    private const val KEY_ALSONG_PINS = "alsong_pins"
    private const val MAX_ALSONG_PINS = 1000
    private const val KEY_RETAIN_LYRICS_MODE = "retain_lyrics_mode"
    private const val KEY_ANIMATED_CANVAS = "animated_canvas"
    private const val KEY_CANVAS_OVER_CELLULAR = "canvas_over_cellular"
    private const val KEY_SPOTIFY_CANVAS_AUTO_HIDE = "spotify_canvas_auto_hide"
    private const val KEY_PRIORITIZE_SPOTIFY_CANVAS = "prioritize_spotify_canvas"
    private const val KEY_SIGNATURE_API_ENABLED = "signature_api_enabled"
    private const val KEY_SIGNATURE_API_URL = "signature_api_url"
    private const val KEY_FULL_BLEED_ARTWORK = "full_bleed_artwork"
    private const val KEY_LEGACY_MESH_GRADIENT = "legacy_mesh_gradient"
    private const val KEY_LAST_PLAYER_SCREEN = "last_player_screen"
    private const val KEY_SYNCED_LYRICS = "synced_lyrics"
    private const val KEY_LYRICS_SOURCES = "lyrics_sources"
    private const val KEY_LYRICS_SOURCES_SEEN = "lyrics_sources_seen"
    private const val KEY_LYRICS_SOURCE_ORDER = "lyrics_source_order"
    private const val KEY_PRIORITIZE_SYLLABLE_SYNC = "prioritize_syllable_sync"
    private const val KEY_PAXSENIX_API_KEY = "paxsenix_api_key"
    private const val KEY_REPLAY_GENRES = "replay_genres"
    private const val KEY_FILTER_NON_MUSIC_AUDIO = "filter_non_music_audio"
    private const val KEY_SHOW_CACHE_FOLDER = "show_cache_folder"
    private const val KEY_LOCAL_MUSIC_SORT = "local_music_sort"
    private const val KEY_DOWNLOADED_MUSIC_SORT = "downloaded_music_sort"
    private const val KEY_LIBRARY_SORT = "library_sort"
    private const val KEY_DETAIL_SONG_SORTS = "detail_song_sorts"
    private const val KEY_LOCAL_MUSIC_VIEW_TYPE = "local_music_view_type"
    private const val KEY_DOWNLOADED_MUSIC_VIEW_TYPE = "downloaded_music_view_type"
    private const val KEY_HOME_RECENTS_VIEW_TYPE = "home_recents_view_type"
    private const val KEY_LOCAL_MUSIC_FOLDER_URI = "local_music_folder_uri"
    private const val KEY_WEBDAV_URL = "webdav_url"
    private const val KEY_WEBDAV_USERNAME = "webdav_username"
    private const val KEY_SMB_HOST = "smb_host"
    private const val KEY_SMB_SHARE = "smb_share"
    private const val KEY_SMB_BASE_PATH = "smb_base_path"
    private const val KEY_SMB_USERNAME = "smb_username"
    private const val KEY_PINNED_PLAYLISTS = "pinned_playlists"
    private const val KEY_HOME_SPEED_DIAL = "home_speed_dial"
    private const val KEY_COLOR_BACKGROUND = "color_background"
    private const val KEY_DIRECT_SOURCE_STREAM = "direct_source_stream"
    private const val KEY_SPLASH_SCREEN = "splash_screen"
    private const val KEY_HOME_ARTIST_DIAL = "home_artist_dial"
    private const val KEY_HOME_LEAD_HERO = "home_lead_hero"
    private const val KEY_LOSSLESS_AUTO_REVERIFY = "lossless_auto_reverify"
    private const val KEY_HOME_LUCKY_TILE = "home_lucky_tile"
    private const val KEY_HOME_DIAL_SOURCE = "home_dial_source"
    private const val KEY_HOME_DIAL_ROWS = "home_dial_rows"
    private const val KEY_HOME_DIAL_LABELS = "home_dial_labels"
    private const val KEY_HOME_DIAL_PIN_ICON = "home_dial_pin_icon"
    private const val KEY_HOME_DIAL_NEW_TAGS = "home_dial_new_tags"
    private const val KEY_HOME_DIAL_TILE_STYLE = "home_dial_tile_style"
    private const val KEY_HOME_ARTIST_DIAL_ORDER = "home_artist_dial_order"
    private const val KEY_HIDDEN_FROM_DIAL = "hidden_from_dial"
    private const val KEY_SAVED_DIAL_PREFIX = "saved_dial_"
    /** Rows a Speed Dial page may have. */
    val HOME_DIAL_ROWS = 3..4

    private const val KEY_LASTFM_ENABLED = "lastfm_enabled"
    private const val KEY_LASTFM_USERNAME = "lastfm_username"
    private const val KEY_LASTFM_SESSION_KEY = "lastfm_session_key"
    private const val KEY_LASTFM_API_KEY = "lastfm_api_key"
    private const val KEY_LASTFM_SECRET = "lastfm_secret"
    private const val KEY_LASTFM_ENDPOINT = "lastfm_endpoint"
    private const val KEY_LASTFM_SCROBBLE_ENABLED = "lastfm_scrobble_enabled"
    private const val KEY_LASTFM_NOW_PLAYING = "lastfm_now_playing"
    private const val KEY_LASTFM_PRIMARY_ARTIST_ONLY = "lastfm_primary_artist_only"
    private const val KEY_SCROBBLE_MIN_DURATION = "scrobble_min_duration"
    private const val KEY_SCROBBLE_DELAY_PERCENT = "scrobble_delay_percent"
    private const val KEY_SCROBBLE_DELAY_SECONDS = "scrobble_delay_seconds"
    private const val KEY_LISTENBRAINZ_ENABLED = "listenbrainz_enabled"
    private const val KEY_LISTENBRAINZ_TOKEN = "listenbrainz_token"
    private const val KEY_LISTENBRAINZ_PRIMARY_ARTIST_ONLY = "listenbrainz_primary_artist_only"
    private const val KEY_SPOTIFY_SPDC_TOKEN = "spotify_spdc_token"
    private const val KEY_SPOTIFY_PROFILE_CACHE = "spotify_profile_cache"
    private const val KEY_SPOTIFY_LIKE_SYNC = "spotify_like_sync"

    private const val KEY_DISCORD_USERNAME = "discord_username"
    private const val KEY_DISCORD_NAME = "discord_name"
    private const val KEY_DISCORD_AVATAR = "discord_avatar"
    private const val KEY_DISCORD_RPC_ENABLED = "discord_rpc_enabled"
    private const val KEY_DISCORD_SIGN_IN_REFUSED = "discord_sign_in_refused"
    private const val KEY_DISCORD_PROFILE_OWNER = "discord_profile_owner"
    private const val KEY_DISCORD_USE_DETAILS = "discord_use_details"
    private const val KEY_DISCORD_SHOW_AUDIO_QUALITY = "discord_show_audio_quality"
    private const val KEY_DISCORD_ADVANCED_MODE = "discord_advanced_mode"
    private const val KEY_DISCORD_STATUS = "discord_status"
    private const val KEY_DISCORD_ACTIVITY_TYPE = "discord_activity_type"
    private const val KEY_DISCORD_ACTIVITY_NAME = "discord_activity_name"
    private const val KEY_DISCORD_BUTTON_1_TEXT = "discord_button_1_text"
    private const val KEY_DISCORD_BUTTON_1_VISIBLE = "discord_button_1_visible"
    private const val KEY_DISCORD_BUTTON_2_TEXT = "discord_button_2_text"
    private const val KEY_DISCORD_BUTTON_2_VISIBLE = "discord_button_2_visible"
    private const val KEY_DISCORD_INFO_DISMISSED = "discord_info_dismissed"
    private const val KEY_LAST_VERSION_CODE = "last_version_code"
}

/** What fills the Home Speed Dial after the pins. */
enum class HomeDialSource {
    /** YouTube Music's own Speed dial shelf, Listen again, Quick picks, then the rest of Home. */
    YOUTUBE,
    /** What was played lately: the account's history, then this device's most played. */
    HISTORY,
}

/** A Speed Dial tile's rim. */
enum class HomeDialTileStyle { PLAIN, EDGE, GLASS }
