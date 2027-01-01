package com.music.laya.ui.player

import com.music.laya.data.model.Song
import com.music.laya.data.settings.AudioQuality
import com.music.laya.data.settings.IosPlaybackMode
import com.music.laya.data.sources.SourceConfig
import com.music.laya.data.sources.SourceKind
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.runBlocking
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class PreparedTrackPolicyTest {

    private val tidal = SourceConfig(id = "tidal", kind = SourceKind.TIDAL, enabled = true)
    private val qobuz = SourceConfig(id = "qobuz", kind = SourceKind.QOBUZ, enabled = true)
    private val jiosaavn = SourceConfig(id = "jiosaavn", kind = SourceKind.JIOSAAVN, enabled = true)
    private val youtube = SourceConfig(id = "yt", kind = SourceKind.YOUTUBE, enabled = true)
    private val addon = SourceConfig(id = "addon", kind = SourceKind.ADDON, baseUrl = "https://a.example", enabled = true)

    private fun nextPolicy(sources: List<SourceConfig> = listOf(qobuz, youtube)) = NextPolicy(
        mode = IosPlaybackMode.YOUTUBE_MUSIC,
        quality = AudioQuality.LOSSLESS,
        premium = false,
        sources = sources,
        direct = false,
        uploaded = false,
        pinned = false,
        download = null,
        ruledOut = emptySet(),
        sessionVersion = 0,
        sessionEpoch = 0L,
    )

    @Test
    fun pendingSwapCanFinishWithoutASourceConfigId() {
        assertTrue(pendingSwapStillAllowed(null, null, AudioQuality.HIGH, false, false))
    }

    @Test
    fun pendingSwapCanFinishForAnEnabledSource() {
        assertTrue(pendingSwapStillAllowed(qobuz.id, qobuz, AudioQuality.LOSSLESS, false, false))
    }

    @Test
    fun pendingSwapCannotFinishAfterSourceDeletion() {
        assertFalse(pendingSwapStillAllowed(qobuz.id, null, AudioQuality.LOSSLESS, true, true))
    }

    @Test
    fun pendingSwapCannotFinishForADisabledSourceWithoutBothBrokerLossMarkers() {
        val disabled = qobuz.copy(enabled = false)
        assertFalse(pendingSwapStillAllowed(disabled.id, disabled, AudioQuality.LOSSLESS, false, true))
        assertFalse(pendingSwapStillAllowed(disabled.id, disabled, AudioQuality.LOSSLESS, true, false))
    }

    @Test
    fun pendingSwapCannotFinishForADisabledNonLosslessSource() {
        val disabled = jiosaavn.copy(enabled = false)
        assertFalse(pendingSwapStillAllowed(disabled.id, disabled, AudioQuality.LOSSLESS, true, true))
    }

    @Test
    fun pendingLosslessSwapCanFinishAfterBrokerExpiry() {
        val disabled = qobuz.copy(enabled = false)
        assertTrue(pendingSwapStillAllowed(disabled.id, disabled, AudioQuality.LOSSLESS, true, true))
    }

    @Test
    fun pendingLosslessSwapCannotFinishAfterQualityDropsEvenWhenBrokerExpired() {
        val disabled = qobuz.copy(enabled = false)
        for (quality in listOf(AudioQuality.HIGH, AudioQuality.MEDIUM, AudioQuality.LOW)) {
            assertFalse(pendingSwapStillAllowed(disabled.id, disabled, quality, true, true), quality.name)
        }
    }

    @Test
    fun completedDownloadReplacesPreparedStreamButDoesNotInterruptPlayingCopy() {
        val saved = nextPolicy()
        val now = saved.copy(download = "file:///track.flac")

        assertFalse(saved.allowsPreparation(now, qobuz.id, null, isLocal = false, hasPending = false))
        assertTrue(saved.allowsPlaying(now, qobuz.id, isLocal = false, kbps = null))
    }

    @Test
    fun expiredSourceFailureReopensPreparationButDoesNotInterruptPlayingFallback() {
        val saved = nextPolicy(listOf(tidal, qobuz, youtube)).copy(ruledOut = setOf(tidal.id))
        val now = saved.copy(ruledOut = emptySet())

        assertFalse(saved.allowsPreparation(now, qobuz.id, tidal.id, isLocal = false, hasPending = false))
        assertTrue(saved.allowsPlaying(now, qobuz.id, isLocal = false, kbps = null))
    }

    @Test
    fun higherRankedSourceReplacesPreparationButDoesNotInterruptPlayingCopy() {
        val saved = nextPolicy(listOf(tidal.copy(enabled = false), qobuz, youtube))
        val now = saved.copy(sources = listOf(tidal, qobuz, youtube))

        assertFalse(saved.allowsPreparation(now, qobuz.id, null, isLocal = false, hasPending = false))
        assertTrue(saved.allowsPlaying(now, qobuz.id, isLocal = false, kbps = null))
    }

    @Test
    fun rejectsPlayingCopyWhenServingSourceIsDisabled() {
        val saved = nextPolicy()
        val qobuzOff = saved.copy(sources = listOf(qobuz.copy(enabled = false), youtube))
        val youtubeOff = saved.copy(sources = listOf(youtube.copy(enabled = false)))

        assertFalse(saved.allowsPlaying(qobuzOff, qobuz.id, isLocal = false, kbps = null))
        assertFalse(saved.allowsPlaying(youtubeOff, servedConfigId = null, isLocal = false, kbps = null))
    }

    @Test
    fun rejectsPlayingCopyOnlyWhenNewQualityCeilingDisallowsIt() {
        val saved = nextPolicy()
        val high = saved.copy(quality = AudioQuality.HIGH)
        val low = saved.copy(quality = AudioQuality.LOW)

        assertFalse(saved.allowsPlaying(high, qobuz.id, isLocal = false, kbps = null))
        assertTrue(saved.allowsPlaying(high, servedConfigId = null, isLocal = false, kbps = 128))
        assertFalse(saved.allowsPlaying(low, servedConfigId = null, isLocal = false, kbps = 128))
        assertTrue(saved.allowsPlaying(low, servedConfigId = null, isLocal = false, kbps = 48))
        assertFalse(saved.allowsPlaying(low, servedConfigId = null, isLocal = false, kbps = null))
        assertTrue(low.allowsPlaying(low, servedConfigId = null, isLocal = false, kbps = null))
        assertTrue(low.allowsPlaying(high, servedConfigId = null, isLocal = false, kbps = null))
        assertTrue(saved.allowsPlaying(low, servedConfigId = null, isLocal = true, kbps = 1000))
    }

    @Test
    fun discardingStalePreparationPreservesLookupForReplacement() = runBlocking {
        val result = CompletableDeferred<String>()
        val lookup = SharedPreparationLookup(result)
        val stale = checkNotNull(lookup.join())
        val replacement = checkNotNull(lookup.join())

        stale.cancel()
        assertTrue(result.complete("stream"))
        assertTrue(replacement.isCompleted)
        assertEquals("stream", replacement.await())
    }

    @Test
    fun discardingLastPreparationCancelsUnfinishedLookup() {
        val result = CompletableDeferred<String>()
        val lookup = SharedPreparationLookup(result)
        val first = checkNotNull(lookup.join())
        val last = checkNotNull(lookup.join())

        first.cancel()
        last.cancel()
        assertTrue(result.isCancelled)
    }

    @Test
    fun swapReusesAnUnchangedSuccessorWithAUsableUrlAndPendingLookup() {
        val track = Song("next", "Next", "Artist", null, queueEntryId = "entry")
        val url = "https://media.example/track?expire=200"
        val pending = CompletableDeferred<Unit>()
        fun canReuse(upcoming: Song = track, openedUrl: String = url, isLoopback: Boolean = false) =
            canReattachPreparedTrack(track, upcoming, openedUrl, isLoopback, pending, nowEpochSeconds = 100)

        assertTrue(canReuse())
        assertTrue(pending.complete(Unit))
        assertTrue(canReuse())
        assertFalse(canReuse(upcoming = track.copy(queueEntryId = "different-entry")))
        assertFalse(canReuse(openedUrl = "https://media.example/track?expire=99"))
        assertFalse(canReuse(openedUrl = ""))
        assertFalse(canReuse(openedUrl = "http://127.0.0.1:8080/tidal/old/playlist.m3u8", isLoopback = true))

        val cancelled = CompletableDeferred<Unit>().also { it.cancel() }
        assertFalse(canReattachPreparedTrack(track, track, url, false, cancelled, nowEpochSeconds = 100))
    }

    @Test
    fun keepsPreparedQobuzWhenHigherRankedTidalIsDisabled() {
        val old = listOf(tidal, qobuz, youtube)
        val now = listOf(tidal.copy(enabled = false), qobuz, youtube)
        assertTrue(preparedSourcesStillValid(old, now, servedConfigId = qobuz.id))
    }

    @Test
    fun keepsPreparedQobuzWhenPromotedAboveTidal() {
        val old = listOf(tidal, qobuz, youtube)
        val now = listOf(qobuz, tidal, youtube)
        assertTrue(preparedSourcesStillValid(old, now, servedConfigId = qobuz.id))
    }

    @Test
    fun rejectsPreparedQobuzWhenHigherRankedSourceIsEnabledOrMovedAbove() {
        val enabled = preparedSourcesStillValid(
            oldSources = listOf(tidal.copy(enabled = false), qobuz, youtube),
            newSources = listOf(tidal, qobuz, youtube),
            servedConfigId = qobuz.id,
        )
        assertFalse(enabled)

        val movedAbove = preparedSourcesStillValid(
            oldSources = listOf(qobuz, addon, youtube),
            newSources = listOf(addon, qobuz, youtube),
            servedConfigId = qobuz.id,
        )
        assertFalse(movedAbove)

        val addonStoredAfterJioSaavn = preparedSourcesStillValid(
            oldSources = listOf(jiosaavn, youtube, addon.copy(enabled = false)),
            newSources = listOf(jiosaavn, youtube, addon),
            servedConfigId = jiosaavn.id,
            quality = AudioQuality.LOSSLESS,
        )
        assertFalse(addonStoredAfterJioSaavn)

        val addonDisallowedByHighQuality = preparedSourcesStillValid(
            oldSources = listOf(jiosaavn, youtube, addon.copy(enabled = false)),
            newSources = listOf(jiosaavn, youtube, addon),
            servedConfigId = jiosaavn.id,
            quality = AudioQuality.HIGH,
        )
        assertTrue(addonDisallowedByHighQuality)
    }

    @Test
    fun rejectsPreparedSourceWhenDisabledOrTransportChanged() {
        val disabled = preparedSourcesStillValid(
            oldSources = listOf(tidal, qobuz, youtube),
            newSources = listOf(tidal, qobuz.copy(enabled = false), youtube),
            servedConfigId = qobuz.id,
        )
        assertFalse(disabled)

        val changedUrl = preparedSourcesStillValid(
            oldSources = listOf(addon, youtube),
            newSources = listOf(addon.copy(baseUrl = "https://b.example"), youtube),
            servedConfigId = addon.id,
        )
        assertFalse(changedUrl)
    }

    @Test
    fun handlesPreparedYouTubeWhenSourcesToggle() {
        assertTrue(
            preparedSourcesStillValid(
                oldSources = listOf(tidal, qobuz, youtube),
                newSources = listOf(tidal.copy(enabled = false), qobuz, youtube),
                servedConfigId = null,
            ),
        )
        assertFalse(
            preparedSourcesStillValid(
                oldSources = listOf(tidal.copy(enabled = false), qobuz, youtube),
                newSources = listOf(tidal, qobuz, youtube),
                servedConfigId = null,
            ),
        )
        assertFalse(
            preparedSourcesStillValid(
                oldSources = listOf(qobuz, youtube),
                newSources = listOf(qobuz, youtube.copy(enabled = false)),
                servedConfigId = null,
            ),
        )
    }

    @Test
    fun rejectsFallbackWhenExplicitSourceIsReEnabledBelowFallbackRank() {
        val reEnabled = preparedSourcesStillValid(
            oldSources = listOf(tidal, addon.copy(enabled = false), youtube),
            newSources = listOf(tidal, addon, youtube),
            servedConfigId = tidal.id,
            quality = AudioQuality.LOSSLESS,
            explicitConfigId = addon.id,
        )
        assertFalse(reEnabled)

        val stillDisabled = preparedSourcesStillValid(
            oldSources = listOf(qobuz, tidal, addon.copy(enabled = false), youtube),
            newSources = listOf(qobuz.copy(enabled = false), tidal, addon.copy(enabled = false), youtube),
            servedConfigId = tidal.id,
            quality = AudioQuality.LOSSLESS,
            explicitConfigId = addon.id,
        )
        assertTrue(stillDisabled)
    }

    @Test
    fun keepsLocalCopyRegardlessOfSourceChanges() {
        assertTrue(
            preparedSourcesStillValid(
                oldSources = listOf(qobuz, youtube),
                newSources = listOf(tidal, qobuz.copy(enabled = false), youtube),
                servedConfigId = null,
                isLocal = true,
            ),
        )
    }

    @Test
    fun rejectsPreparedYouTubeOrUploadAfterAccountSessionChange() {
        val prepared = NextPolicy(
            mode = com.music.laya.data.settings.IosPlaybackMode.YOUTUBE_MUSIC,
            quality = AudioQuality.HIGH,
            premium = true,
            sources = listOf(youtube),
            direct = false,
            uploaded = true,
            pinned = false,
            download = null,
            ruledOut = emptySet(),
            sessionVersion = 1,
            sessionEpoch = 10L,
        )
        assertFalse(
            prepared.allowsPlaying(
                now = prepared.copy(sessionVersion = 2),
                servedConfigId = null,
                isLocal = false,
                kbps = 128,
            ),
        )
        assertFalse(
            prepared.allowsPlaying(
                now = prepared.copy(sessionEpoch = 11L),
                servedConfigId = null,
                isLocal = false,
                kbps = null,
            ),
        )
        assertTrue(
            prepared.allowsPlaying(
                now = prepared.copy(sessionVersion = 2),
                servedConfigId = null,
                isLocal = true,
                kbps = null,
            ),
        )
    }

    @Test
    fun exhaustedLookupSkipsSecondLookUntilSourcesQualityFailuresOrRuntimeChange() {
        val sources = listOf(tidal, qobuz, youtube)
        val exhausted = ExhaustedLookup(sources, AudioQuality.LOSSLESS, setOf(addon.id), durationSec = 174)
        val same = { a: Int, b: Int -> kotlin.math.abs(a - b) <= 2 }

        assertTrue(exhausted.stillExhausted(sources, AudioQuality.LOSSLESS, setOf(addon.id), 173, same))
        assertFalse(exhausted.stillExhausted(sources, AudioQuality.LOSSLESS, setOf(addon.id, qobuz.id), 174, same))
        assertFalse(exhausted.stillExhausted(sources, AudioQuality.LOSSLESS, setOf(addon.id), 185, same))
        assertFalse(exhausted.stillExhausted(listOf(tidal, qobuz, addon, youtube), AudioQuality.LOSSLESS, setOf(addon.id), 174, same))
        assertFalse(exhausted.stillExhausted(sources, AudioQuality.HIGH, setOf(addon.id), 174, same))
        assertFalse(exhausted.stillExhausted(sources, AudioQuality.LOSSLESS, emptySet(), 174, same))
        assertFalse(exhausted.stillExhausted(sources, AudioQuality.LOSSLESS, setOf(addon.id), 174, same, byHand = true))
    }

    @Test
    fun keepsInFlightNextPreparationOnlyWhenJobGenerationTrackAndPolicyMatch() {
        val upcoming = Song("next-1", "Almond Chocolate", "ILLIT", null, queueEntryId = "entry-2")
        val differentTrack = Song("next-2", "Almond Chocolate", "ILLIT", null, queueEntryId = "entry-2")
        val policy = nextPolicy(listOf(tidal, qobuz, youtube))
        val inFlight = InFlightNextPreparation(
            generation = 7L, queueIndex = 2, song = upcoming, policy = policy, swapAheadWanted = false,
        )

        assertTrue(canKeepInFlightNextPreparation(inFlight, true, 7L, 2, upcoming.copy(), policy.copy(), false))
        assertFalse(canKeepInFlightNextPreparation(inFlight, false, 7L, 2, upcoming, policy.copy(), false))
        assertFalse(canKeepInFlightNextPreparation(null, true, 7L, 2, upcoming, policy.copy(), false))
        assertFalse(canKeepInFlightNextPreparation(inFlight, true, 8L, 2, upcoming, policy.copy(), false))
        assertFalse(canKeepInFlightNextPreparation(inFlight, true, 7L, 1, upcoming, policy.copy(), false))
        assertFalse(canKeepInFlightNextPreparation(inFlight, true, 7L, 2, null, policy.copy(), false))
        assertFalse(canKeepInFlightNextPreparation(inFlight, true, 7L, 2, upcoming.copy(queueEntryId = "entry-3"), policy.copy(), false))
        assertFalse(canKeepInFlightNextPreparation(inFlight, true, 7L, 2, differentTrack, policy.copy(), false))
        assertFalse(canKeepInFlightNextPreparation(inFlight, true, 7L, 2, upcoming, policy.copy(pinned = true), false))
        assertFalse(canKeepInFlightNextPreparation(inFlight, true, 7L, 2, upcoming, policy.copy(download = "file:///a.flac"), false))
        assertFalse(canKeepInFlightNextPreparation(inFlight, true, 7L, 2, upcoming, policy.copy(ruledOut = setOf(tidal.id)), false))
        assertFalse(canKeepInFlightNextPreparation(inFlight, true, 7L, 2, upcoming, policy.copy(sources = listOf(qobuz, youtube)), false))
        assertFalse(canKeepInFlightNextPreparation(inFlight, true, 7L, 2, upcoming, policy.copy(), true))
        assertFalse(
            canKeepInFlightNextPreparation(
                inFlight.copy(swapAheadWanted = true), true, 7L, 2, upcoming, policy.copy(), false,
            ),
        )
    }
}
