package com.music.laya.data.sources

import com.music.laya.data.TrackLog
import com.music.laya.data.model.Song
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

/** Direct Source Stream's two needs from [SourceResolver.bestAcross]: errors told apart from misses, and a rejected answer not ending the search. */
class DirectAnswerTest {
    private val target = TrackMatcher.Target(title = "Song", artist = "Artist", durationSec = 200)

    private class Fake(
        override val configId: String,
        val url: String?,
        val fails: Boolean = false,
        val delayMs: Long = 0,
        val format: StreamFormat = StreamFormat(),
        override val kind: SourceKind = SourceKind.ADDON,
        val hasMatch: Boolean = url != null,
        val unverified: Boolean = false,
        val songTitle: String = "Song",
        val durationText: String = "3:20",
        val beforeSearch: suspend () -> Unit = {},
        val cooldownRemaining: (Boolean) -> Duration? = { null },
        val onStream: suspend (String) -> SourceStream? = { url?.let { SourceStream(it, format = format) } },
        val songs: List<Song>? = null,
        val acceptsQuery: (String) -> Boolean = { true },
    ) : MusicSource, BrokerCooldownSource {
        override val displayName = configId
        override fun brokerCooldownRemaining(foreground: Boolean): Duration? = cooldownRemaining(foreground)
        override suspend fun health(): SourceHealth = SourceHealth.Ok()
        override suspend fun search(query: String, limit: Int, waitForAll: Boolean, request: StreamRequest?): List<Song> {
            beforeSearch()
            delay(delayMs)
            if (fails) error("server down")
            if (unverified) {
                currentCoroutineContext()[SourceResolver.SourceFailures]?.any = true
                return emptyList()
            }
            if (!acceptsQuery(query)) return emptyList()
            if (songs != null) return songs
            return if (hasMatch) listOf(Song("$configId-1", songTitle, "Artist", null, durationText = durationText)) else emptyList()
        }
        override suspend fun stream(trackId: String, request: StreamRequest) = onStream(trackId)
    }

    private fun run(vararg sources: MusicSource, accept: suspend (MusicSource, SourceStream) -> Boolean = { _, _ -> true }) = runBlocking {
        val failures = SourceResolver.SourceFailures()
        val found = withContext(failures) {
            SourceResolver.bestAcross(sources.toList(), target, StreamRequest.Best, strictLength = true, accept = accept)
        }
        found?.second to failures.any
    }

    @Test
    fun failedSourcesAreNotAskedByAutomaticSearches() = runBlocking {
        val track = target.copy(title = "Failed selection")
        val searched = java.util.concurrent.atomic.AtomicBoolean()
        val failed = Fake(
            "failed-selection", "https://failed.example/track.flac",
            kind = SourceKind.TIDAL, format = StreamFormat(codec = "flac"), songTitle = track.title,
            beforeSearch = { searched.set(true) },
        )
        val healthy = Fake(
            "healthy-selection", "https://healthy.example/track.flac",
            kind = SourceKind.QOBUZ, format = StreamFormat(codec = "flac"), songTitle = track.title,
        )
        val sources = listOf(failed, healthy)
        val request = StreamRequest.Lossless
        PlaybackFailures.record(failed.configId, track)

        val direct = SourceResolver.directStream(track, sources, request)
        assertEquals(healthy.configId, direct.stream?.sourceConfigId)
        assertFalse(direct.errored)
        val directMiss = SourceResolver.directStream(track, listOf(failed), request)
        assertNull(directMiss.stream)
        assertFalse(directMiss.errored)

        assertEquals(healthy.configId, SourceResolver.prefetchSubstituteAnswer(track, sources, request, patient = true).stream?.sourceConfigId)
        val patientMiss = SourceResolver.prefetchSubstituteAnswer(track, listOf(failed), request, patient = true)
        assertNull(patientMiss.stream)
        assertFalse(patientMiss.exhausted)
        val late = CompletableDeferred<SourceStream?>()
        val miss = SourceResolver.substituteForYouTubeAnswer(track, listOf(failed), request, late)
        assertNull(miss.stream)
        assertFalse(miss.exhausted)
        assertTrue(late.isCompleted)
        assertNull(late.await())
        assertEquals(healthy.configId, SourceResolver.substituteForYouTubeAnswer(track, sources, request).stream?.sourceConfigId)
        assertEquals(healthy.configId, SourceResolver.upgradeFor(track, sources, request)?.sourceConfigId)
        assertNull(SourceResolver.upgradeFor(track, listOf(failed), request))
        assertEquals(healthy.configId, SourceResolver.forDownload(track, request, sources)?.sourceConfigId)
        assertEquals(healthy.configId, SourceResolver.bestAcross(sources, track, request)?.first?.configId)
        assertFalse(searched.get())
    }

    @Test
    fun quickPrefetchDoesNotRetryAFailedQuickSource() = runBlocking {
        val track = target.copy(title = "Quick selection")
        val quick = Fake("quick-selection", "https://quick.example/track.aac", kind = SourceKind.JIOSAAVN, songTitle = track.title)
        assertEquals(quick.configId, SourceResolver.prefetchSubstituteAnswer(track, listOf(quick), StreamRequest.Best).stream?.sourceConfigId)
        PlaybackFailures.record(quick.configId, track)
        assertNull(SourceResolver.prefetchSubstituteAnswer(track, listOf(quick), StreamRequest.Best).stream)
    }

    @Test
    fun unaccentedQueriesRunOnlyAfterTheOriginalQueriesMiss() = runBlocking {
        val track = TrackMatcher.Target("Sabor a Mí", "Beyoncé", 200)
        val queries = mutableListOf<String>()
        val original = "sabor a mí beyoncé"
        val folded = "sabor a mi beyonce"
        for (accepted in listOf(original, folded)) {
            queries.clear()
            val source = Fake(
                "accent-query", "https://catalogue.example/track",
                songs = listOf(Song("track", "Sabor a Mi", "Beyonce", null, durationText = "3:20")),
                acceptsQuery = { query -> queries += query; query == accepted },
            )
            assertEquals("track", SourceResolver.directStream(track, listOf(source), StreamRequest.Best).stream?.matchedId)
            assertEquals(if (accepted == original) listOf(original) else listOf(original, "sabor a mí", folded), queries)
        }
    }

    @Test
    fun failedPinsAreSkippedUnlessTheListenerPickedTheAddonRow() = runBlocking {
        val track = target.copy(title = "Pinned selection")
        var pinnedOpens = 0
        val pin = Fake(
            "failed-pin", "https://pin.example/track.flac",
            onStream = { pinnedOpens++; SourceStream("https://pin.example/track.flac", format = StreamFormat(codec = "flac")) },
        )
        val fallback = Fake("pin-fallback", "https://fallback.example/track", songTitle = track.title)
        val request = StreamRequest.Best
        PlaybackFailures.record(pin.configId, track)
        assertEquals(
            fallback.configId,
            SourceResolver.resolve(pin.configId, "row", track, listOf(pin, fallback), request)?.sourceConfigId,
        )
        assertNull(SourceResolver.resolve(pin.configId, "row", track, listOf(pin), request))
        assertEquals(0, pinnedOpens)
        assertEquals(
            pin.configId,
            SourceResolver.resolve(pin.configId, "row", track, listOf(pin), request, pickedMix = SourceResolver.MIX_STEREO)?.sourceConfigId,
        )
        assertEquals(1, pinnedOpens)
    }

    @Test
    fun failedSourcesAreSkippedForRecoveryAndPinnedLateUpgrade() = runBlocking {
        val track = target.copy(title = "Recovery selection")
        val pin = Fake("lossy-pin", "https://pin.example/track.aac", kind = SourceKind.JIOSAAVN)
        val searched = java.util.concurrent.atomic.AtomicBoolean()
        val failed = Fake(
            "failed-upgrade", "https://failed.example/track.flac",
            kind = SourceKind.TIDAL, format = StreamFormat(codec = "flac"), songTitle = track.title,
            beforeSearch = { searched.set(true) },
        )
        val youtube = Fake(
            "failed-youtube", "https://youtube.example/track", kind = SourceKind.YOUTUBE,
            onStream = { error("failed YouTube id must not be opened") },
            beforeSearch = { error("failed YouTube source must not be searched") },
        )
        val request = StreamRequest.Lossless
        PlaybackFailures.record(failed.configId, track)
        PlaybackFailures.record(youtube.configId, track)
        assertNull(SourceResolver.otherSourceFor(track, emptySet(), listOf(failed, youtube), request))
        assertNull(SourceResolver.youtubeFallback(track, "known-id", youtube))
        val late = CompletableDeferred<SourceStream?>()
        assertEquals(
            pin.configId,
            SourceResolver.resolve(pin.configId, "row", track, listOf(failed, pin, youtube), request, late = late)?.sourceConfigId,
        )
        assertNull(withTimeout(5_000) { late.await() })
        assertFalse(searched.get())
    }

    @Test
    fun cleanMissIsNotAnError() {
        val (stream, errored) = run(Fake("a", url = null))
        assertNull(stream)
        assertFalse(errored)
    }

    @Test
    fun throwingSourceIsAnError() {
        val (stream, errored) = run(Fake("a", url = null, fails = true), Fake("b", url = null))
        assertNull(stream)
        assertTrue(errored)
    }

    @Test
    fun rejectedAnswerLeavesTheOthers() {
        val (stream, _) = run(Fake("preview", "https://p/x"), Fake("full", "https://f/x")) { _, s -> s.url != "https://p/x" }
        assertEquals("https://f/x", stream?.url)
    }

    @Test
    fun sourceRankBeatsBitrateForSuitableLosslessAnswers() = runBlocking {
        val external = Fake("external", "https://external/x", delayMs = 30, format = StreamFormat(codec = "flac", kbps = 800))
        val builtin = Fake("builtin", "https://builtin/x", format = StreamFormat(codec = "flac", kbps = 1600))
        val ranked = SourceResolver.bestAcross(listOf(external, builtin), target, StreamRequest.Best, respectSourceOrder = true)
        val reordered = SourceResolver.bestAcross(listOf(builtin, external), target, StreamRequest.Best, respectSourceOrder = true)
        assertEquals("external", ranked?.first?.configId)
        assertEquals("builtin", reordered?.first?.configId)
    }

    @Test
    fun aSlowOrRejectedHigherRankFallsBackToTheReadyStream() = runBlocking {
        val late = Fake("late", "https://late/x", delayMs = 3000)
        val rejected = Fake("rejected", "https://rejected/x")
        val ready = Fake("ready", "https://ready/x")
        val ranked = SourceResolver.bestAcross(
            listOf(late, rejected, ready), target, StreamRequest.Best,
            respectSourceOrder = true, sourceOrderGraceMs = 50,
        ) { source, _ -> source != rejected }
        assertEquals("ready", ranked?.first?.configId)
    }

    @Test
    fun aLosslessCopyStillOutranksLossyWhenBothAreReady() = runBlocking {
        val aac = Fake("aac", "https://aac/x", delayMs = 50, format = StreamFormat(codec = "aac", kbps = 320))
        val flac = Fake("flac", "https://flac/x", format = StreamFormat(codec = "flac"))
        val ranked = SourceResolver.bestAcross(listOf(aac, flac), target, StreamRequest.Best, respectSourceOrder = true)
        assertEquals("flac", ranked?.first?.configId)
    }

    @Test
    fun waitForAllWithSatisfiedGraceDoesNotBlockOnStuckHigherRank() = runBlocking {
        val stuckTidal = Fake("tidal", "https://tidal/x", delayMs = 10_000, format = StreamFormat(codec = "flac"))
        val readyQobuz = Fake("qobuz", "https://qobuz/x", format = StreamFormat(codec = "flac"))
        val ranked = SourceResolver.bestAcross(
            listOf(stuckTidal, readyQobuz),
            target,
            StreamRequest.Lossless,
            waitForAll = true,
            respectSourceOrder = true,
            satisfiedGraceMs = 50,
        )
        assertEquals("qobuz", ranked?.first?.configId)
    }

    @Test
    fun waitForAllWithSatisfiedGraceStillWaitsPastLossyForLossless() = runBlocking {
        val fastLossy = Fake("jiosaavn", "https://jiosaavn/x", delayMs = 0, format = StreamFormat(codec = "aac", kbps = 320))
        val slowerFlac = Fake("qobuz", "https://qobuz/x", delayMs = 120, format = StreamFormat(codec = "flac"))
        val ranked = SourceResolver.bestAcross(
            listOf(fastLossy, slowerFlac),
            target,
            StreamRequest.Lossless,
            waitForAll = true,
            respectSourceOrder = true,
            satisfiedGraceMs = 50,
        )
        assertEquals("qobuz", ranked?.first?.configId)
    }

    @Test
    fun waitForAllWithSatisfiedGraceDoesNotCancelConfirmedFlacForUnidentifiedStream() = runBlocking {
        val unidentifiedTop = Fake("addon", "https://addon/x", delayMs = 0, format = StreamFormat())
        val confirmedFlac = Fake("qobuz", "https://qobuz/x", delayMs = 100, format = StreamFormat(codec = "flac"))
        val ranked = SourceResolver.bestAcross(
            listOf(unidentifiedTop, confirmedFlac),
            target,
            StreamRequest.Lossless,
            waitForAll = true,
            respectSourceOrder = true,
            satisfiedGraceMs = 30,
        )
        assertEquals("qobuz", ranked?.first?.configId)
    }

    @Test
    fun matchedRowWithNullStreamIsNotACleanMiss() {
        val unplayable = object : MusicSource {
            override val configId = "unplayable"
            override val kind = SourceKind.ADDON
            override val displayName = "unplayable"
            override suspend fun health(): SourceHealth = SourceHealth.Ok()
            override suspend fun search(query: String, limit: Int, waitForAll: Boolean, request: StreamRequest?): List<Song> =
                listOf(Song("unplayable-1", "Song", "Artist", null, durationText = "3:20"))
            override suspend fun stream(trackId: String, request: StreamRequest): SourceStream? = null
        }
        val (stream, errored) = run(unplayable)
        assertNull(stream)
        assertTrue(errored)
    }

    @Test
    fun substituteCleanLosslessMissExhaustsRankedSources() = runBlocking {
        val tidalAsked = CompletableDeferred<Unit>()
        val qobuzAsked = CompletableDeferred<Unit>()
        val late = CompletableDeferred<SourceStream?>()
        val tidal = Fake("tidal", null, kind = SourceKind.TIDAL, beforeSearch = { tidalAsked.complete(Unit) })
        val qobuz = Fake("qobuz", null, kind = SourceKind.QOBUZ, beforeSearch = { qobuzAsked.complete(Unit) })
        val answer = SourceResolver.substituteForYouTubeAnswer(target, listOf(tidal, qobuz), StreamRequest.Lossless, late)

        assertTrue(tidalAsked.isCompleted && qobuzAsked.isCompleted)
        assertNull(answer.stream)
        assertTrue(answer.exhausted)
        assertTrue(late.isCompleted)
        assertNull(late.await())
    }

    @Test
    fun substituteFailuresLeaveTheSecondLookAvailable() = runBlocking {
        val miss = Fake("miss", null, kind = SourceKind.TIDAL)
        val failures = listOf(
            Fake("error", null, fails = true),
            Fake("unverified", null, kind = SourceKind.QOBUZ, unverified = true),
            Fake("unplayable", null, hasMatch = true),
        )
        for (failure in failures) {
            val answer = SourceResolver.substituteForYouTubeAnswer(target, listOf(miss, failure), StreamRequest.Lossless)
            assertNull(answer.stream, failure.configId)
            assertFalse(answer.exhausted, failure.configId)
        }
    }

    @Test
    fun substituteTimeoutIsNotAnExhaustedMiss() = runBlocking {
        val stalled = Fake("stalled", null, beforeSearch = { awaitCancellation() })
        val answer = withTimeoutOrNull(100) {
            SourceResolver.substituteForYouTubeAnswer(target, listOf(stalled), StreamRequest.Lossless)
        }

        assertNull(answer)
    }

    @Test
    fun substituteIneligibleSearchesAreNotExhausted() = runBlocking {
        val lossless = listOf(Fake("tidal", null, kind = SourceKind.TIDAL))
        for (ineligible in listOf(target.copy(title = " "), target.copy(isVideo = true), target.copy(durationSec = null))) {
            val answer = SourceResolver.substituteForYouTubeAnswer(ineligible, lossless, StreamRequest.Lossless)
            assertNull(answer.stream)
            assertFalse(answer.exhausted)
        }
        assertFalse(SourceResolver.substituteForYouTubeAnswer(target, lossless, StreamRequest.Best).exhausted)
        assertFalse(SourceResolver.substituteForYouTubeAnswer(target, emptyList(), StreamRequest.Lossless).exhausted)
        val lossy = listOf(Fake("jiosaavn", null, kind = SourceKind.JIOSAAVN))
        assertFalse(SourceResolver.substituteForYouTubeAnswer(target, lossy, StreamRequest.Lossless).exhausted)
        val module = Fake("module", null, kind = SourceKind.CUSTOM_MODULE)
        assertFalse(SourceResolver.substituteForYouTubeAnswer(target, lossless + module, StreamRequest.Lossless).exhausted)
    }

    @Test
    fun substituteFoundStreamIsNotAnExhaustedMiss() = runBlocking {
        val flac = Fake("tidal", "https://tidal.example/song.flac", format = StreamFormat(codec = "flac"), kind = SourceKind.TIDAL)
        val answer = SourceResolver.substituteForYouTubeAnswer(
            target, listOf(flac), StreamRequest.Lossless, late = CompletableDeferred(),
        )

        assertEquals("https://tidal.example/song.flac", answer.stream?.url)
        assertFalse(answer.exhausted)
    }

    @Test
    fun prefetchSubstituteAnswerDoesNotMarkBlankVideoOrDurationlessTargetExhausted() = runBlocking {
        val blank = SourceResolver.prefetchSubstituteAnswer(
            TrackMatcher.Target(title = "", artist = "Artist", durationSec = 200),
            patient = true,
            respectSourceOrder = true,
        )
        assertNull(blank.stream)
        assertFalse(blank.exhausted)

        val video = SourceResolver.prefetchSubstituteAnswer(
            TrackMatcher.Target(title = "Song", artist = "Artist", durationSec = 200, isVideo = true),
            patient = true,
            respectSourceOrder = true,
        )
        assertNull(video.stream)
        assertFalse(video.exhausted)
    }

    @Test
    fun zarzBrokerSourcesRunSequentiallyAndSkipSecondWhenFirstSatisfies() = runBlocking {
        var qobuzSearched = false
        val tidal = Fake("tidal", "https://tidal.example/song.flac", format = StreamFormat(codec = "flac"), kind = SourceKind.TIDAL)
        val qobuz = Fake(
            "qobuz",
            "https://qobuz.example/song.flac",
            format = StreamFormat(codec = "flac"),
            kind = SourceKind.QOBUZ,
            beforeSearch = { qobuzSearched = true },
        )

        val chosen = SourceResolver.bestAcross(
            listOf(tidal, qobuz),
            target,
            StreamRequest.Lossless,
            waitForAll = true,
            respectSourceOrder = true,
        )

        assertEquals("tidal", chosen?.first?.configId)
        assertFalse(qobuzSearched, "lower-ranked Zarz broker source must not be queried when higher-ranked broker already satisfied Lossless")
    }

    @Test
    fun zarzBrokerSourcesFallThroughToSecondOnMissOrRejectionWhileOtherSourcesRace() = runBlocking {
        val events = mutableListOf<String>()
        val addonStarted = CompletableDeferred<Unit>()
        val releaseTidal = CompletableDeferred<Unit>()
        val tidal = Fake(
            "tidal",
            null,
            kind = SourceKind.TIDAL,
            beforeSearch = {
                events += "tidal-start"
                releaseTidal.await()
                events += "tidal-end"
            },
        )
        val qobuz = Fake(
            "qobuz",
            "https://qobuz.example/song.flac",
            format = StreamFormat(codec = "flac"),
            kind = SourceKind.QOBUZ,
            beforeSearch = { events += "qobuz-start" },
        )
        val addon = Fake(
            "addon",
            null,
            kind = SourceKind.ADDON,
            beforeSearch = {
                addonStarted.complete(Unit)
                releaseTidal.complete(Unit)
            },
        )

        val chosen = SourceResolver.bestAcross(
            listOf(tidal, addon, qobuz),
            target,
            StreamRequest.Lossless,
            waitForAll = true,
            respectSourceOrder = true,
        )

        assertTrue(addonStarted.isCompleted)
        assertEquals("qobuz", chosen?.first?.configId)
        val lastTidalEnd = events.lastIndexOf("tidal-end")
        val firstQobuzStart = events.indexOf("qobuz-start")
        assertTrue(lastTidalEnd >= 0 && firstQobuzStart > lastTidalEnd, "expected Qobuz to start after Tidal finished, got $events")
    }

    @Test
    fun zarzBrokerResultIsVisibleImmediatelyWhileNextBrokerContinues() = runBlocking {
        // Rank 0 Qobuz returns lossy (belowRequest) while rank 1 Addon returns lossy and
        // rank 2 slow Tidal is started lazily; Qobuz's rank 0 result must stay visible immediately
        // so the lower-ranked Addon cannot beat it during the grace window.
        val qobuz = Fake("qobuz", "https://qobuz.example/lossy.aac", format = StreamFormat(codec = "aac", kbps = 256), kind = SourceKind.QOBUZ)
        val addon = Fake("addon", "https://addon.example/lossy.aac", delayMs = 20, format = StreamFormat(codec = "aac", kbps = 256), kind = SourceKind.ADDON)
        val slowTidal = Fake("tidal", "https://tidal.example/song.flac", delayMs = 2_000, format = StreamFormat(codec = "flac"), kind = SourceKind.TIDAL)

        val chosen = SourceResolver.bestAcross(
            listOf(qobuz, addon, slowTidal),
            target,
            StreamRequest.Lossless,
            waitForAll = false,
            respectSourceOrder = true,
            sourceOrderGraceMs = 50,
        )

        assertEquals("qobuz", chosen?.first?.configId)
    }

    @Test
    fun backgroundPrefetchWaitsForActiveForegroundSubstituteAndResumesOnCompletionOrCancel() = runBlocking {
        withTimeout(5_000) {
            val fgTidalStarted = CompletableDeferred<Unit>()
            val releaseFgTidal = CompletableDeferred<Unit>()
            val fgQobuzStarted = CompletableDeferred<Unit>()
            val releaseFgQobuz = CompletableDeferred<Unit>()
            val events = mutableListOf<String>()

            val fgTidal = Fake(
                "tidal",
                null,
                fails = true,
                kind = SourceKind.TIDAL,
                beforeSearch = {
                    events += "fg-tidal-start"
                    fgTidalStarted.complete(Unit)
                    releaseFgTidal.await()
                },
            )
            val fgQobuz = Fake(
                "qobuz",
                "https://qobuz.example/current.flac",
                format = StreamFormat(codec = "flac"),
                kind = SourceKind.QOBUZ,
                beforeSearch = {
                    events += "fg-qobuz-start"
                    fgQobuzStarted.complete(Unit)
                    releaseFgQobuz.await()
                    events += "fg-qobuz-end"
                },
            )
            val bgTidal = Fake(
                "tidal",
                "https://tidal.example/next.flac",
                format = StreamFormat(codec = "flac"),
                kind = SourceKind.TIDAL,
                beforeSearch = { events += "bg-prefetch-start" },
            )

            val foreground = async(start = CoroutineStart.UNDISPATCHED) {
                SourceResolver.substituteForYouTubeAnswer(
                    target,
                    listOf(fgTidal, fgQobuz),
                    StreamRequest.Lossless,
                    respectSourceOrder = true,
                )
            }
            fgTidalStarted.await()

            val background = async(start = CoroutineStart.UNDISPATCHED) {
                SourceResolver.prefetchSubstituteAnswer(
                    target,
                    listOf(bgTidal),
                    StreamRequest.Lossless,
                    patient = true,
                    respectSourceOrder = true,
                )
            }

            // Release Tidal failure so foreground falls through to Qobuz; background must stay deferred across the gap.
            releaseFgTidal.complete(Unit)
            fgQobuzStarted.await()
            assertFalse(events.contains("bg-prefetch-start"), "background prefetch must not run during foreground Tidal->Qobuz fallback: $events")

            releaseFgQobuz.complete(Unit)
            assertEquals("https://qobuz.example/current.flac", foreground.await().stream?.url)
            assertEquals("https://tidal.example/next.flac", background.await().stream?.url)
            assertTrue(
                events.indexOf("bg-prefetch-start") > events.indexOf("fg-qobuz-end"),
                "expected background prefetch after foreground finished, got $events",
            )

            // Cancelled foreground lookup must also release the deferral gate without leaking.
            val stalledStarted = CompletableDeferred<Unit>()
            val stalled = Fake(
                "tidal",
                null,
                kind = SourceKind.TIDAL,
                beforeSearch = {
                    stalledStarted.complete(Unit)
                    awaitCancellation()
                },
            )
            val cancelledFg = async(start = CoroutineStart.UNDISPATCHED) {
                SourceResolver.substituteForYouTubeAnswer(
                    target,
                    listOf(stalled),
                    StreamRequest.Lossless,
                    respectSourceOrder = true,
                )
            }
            stalledStarted.await()
            val waitingBg = async(start = CoroutineStart.UNDISPATCHED) {
                SourceResolver.prefetchSubstituteAnswer(
                    target,
                    listOf(bgTidal),
                    StreamRequest.Lossless,
                    patient = true,
                    respectSourceOrder = true,
                )
            }
            cancelledFg.cancelAndJoin()
            assertEquals("https://tidal.example/next.flac", waitingBg.await().stream?.url)
        }
    }

    @Test
    fun backgroundPrefetchStaysDeferredUntilLateBrokerHandoffCompletes() = runBlocking {
        withTimeout(5_000) {
            val lateTidalStarted = CompletableDeferred<Unit>()
            val releaseLateTidal = CompletableDeferred<Unit>()
            val lateQobuzStarted = CompletableDeferred<Unit>()
            val releaseLateQobuz = CompletableDeferred<Unit>()
            val events = mutableListOf<String>()

            val fastLossy = Fake(
                "addon",
                "https://addon.example/lossy.aac",
                format = StreamFormat(codec = "aac", kbps = 256),
                kind = SourceKind.ADDON,
            )
            val lateTidal = Fake(
                "tidal",
                null,
                fails = true,
                kind = SourceKind.TIDAL,
                beforeSearch = {
                    events += "late-tidal-start"
                    lateTidalStarted.complete(Unit)
                    releaseLateTidal.await()
                },
            )
            val lateQobuz = Fake(
                "qobuz",
                "https://qobuz.example/late.flac",
                format = StreamFormat(codec = "flac"),
                kind = SourceKind.QOBUZ,
                beforeSearch = {
                    events += "late-qobuz-start"
                    lateQobuzStarted.complete(Unit)
                    releaseLateQobuz.await()
                    events += "late-qobuz-end"
                },
            )
            val bgTidal = Fake(
                "tidal",
                "https://tidal.example/next.flac",
                format = StreamFormat(codec = "flac"),
                kind = SourceKind.TIDAL,
                beforeSearch = { events += "bg-prefetch-start" },
            )

            val late = CompletableDeferred<SourceStream?>()
            try {
                val quick = SourceResolver.substituteForYouTubeAnswer(
                    target,
                    listOf(lateTidal, lateQobuz, fastLossy),
                    StreamRequest.Lossless,
                    late = late,
                    respectSourceOrder = false,
                )
                assertEquals("https://addon.example/lossy.aac", quick.stream?.url)
                assertFalse(late.isCompleted)
                lateTidalStarted.await()

                val background = async(start = CoroutineStart.UNDISPATCHED) {
                    SourceResolver.prefetchSubstituteAnswer(
                        target,
                        listOf(bgTidal),
                        StreamRequest.Lossless,
                        patient = true,
                        respectSourceOrder = true,
                    )
                }

                // Even after substituteForYouTubeAnswer returned the lossy quick answer, background prefetch must stay
                // deferred across the handed-off Tidal->Qobuz chain until `late` completes.
                releaseLateTidal.complete(Unit)
                lateQobuzStarted.await()
                assertFalse(events.contains("bg-prefetch-start"), "background prefetch ran during handed-off late Tidal->Qobuz chain: $events")

                releaseLateQobuz.complete(Unit)
                assertEquals("https://qobuz.example/late.flac", late.await()?.url)
                assertEquals("https://tidal.example/next.flac", background.await().stream?.url)
                assertTrue(
                    events.indexOf("bg-prefetch-start") > events.indexOf("late-qobuz-end"),
                    "expected background prefetch after late handoff finished, got $events",
                )
            } finally {
                late.cancel()
            }
        }
    }

    @Test
    fun backgroundPrefetchWaitsForAutomaticSecondLookUpgradeAndUsesForegroundPriority() = runBlocking {
        withTimeout(5_000) {
            val fgTidalStarted = CompletableDeferred<Unit>()
            val releaseFgTidal = CompletableDeferred<Unit>()
            val fgQobuzStarted = CompletableDeferred<Unit>()
            val releaseFgQobuz = CompletableDeferred<Unit>()
            val observedForeground = mutableListOf<Boolean>()
            val events = mutableListOf<String>()

            val fgTidal = Fake(
                "tidal",
                null,
                fails = true,
                kind = SourceKind.TIDAL,
                beforeSearch = {
                    observedForeground += (kotlin.coroutines.coroutineContext[com.music.laya.data.innertube.ExtractionPriority]?.isForeground == true)
                    events += "upgrade-tidal-start"
                    fgTidalStarted.complete(Unit)
                    releaseFgTidal.await()
                },
            )
            val fgQobuz = Fake(
                "qobuz",
                "https://qobuz.example/upgraded.flac",
                format = StreamFormat(codec = "flac"),
                kind = SourceKind.QOBUZ,
                beforeSearch = {
                    observedForeground += (kotlin.coroutines.coroutineContext[com.music.laya.data.innertube.ExtractionPriority]?.isForeground == true)
                    events += "upgrade-qobuz-start"
                    fgQobuzStarted.complete(Unit)
                    releaseFgQobuz.await()
                    events += "upgrade-qobuz-end"
                },
            )
            val bgTidal = Fake(
                "tidal",
                "https://tidal.example/next.flac",
                format = StreamFormat(codec = "flac"),
                kind = SourceKind.TIDAL,
                beforeSearch = { events += "bg-prefetch-start" },
            )

            val upgrade = async(start = CoroutineStart.UNDISPATCHED) {
                SourceResolver.upgradeFor(
                    target = target,
                    ranked = listOf(fgTidal, fgQobuz),
                    request = StreamRequest.Lossless,
                    playing = StreamFormat(codec = "aac", kbps = 131),
                    byHand = false,
                    respectSourceOrder = true,
                )
            }
            fgTidalStarted.await()

            val background = async(start = CoroutineStart.UNDISPATCHED) {
                SourceResolver.prefetchSubstituteAnswer(
                    target,
                    listOf(bgTidal),
                    StreamRequest.Lossless,
                    patient = true,
                    respectSourceOrder = true,
                )
            }

            releaseFgTidal.complete(Unit)
            fgQobuzStarted.await()
            assertFalse(events.contains("bg-prefetch-start"), "background prefetch ran during second-look upgrade: $events")

            releaseFgQobuz.complete(Unit)
            assertEquals("https://qobuz.example/upgraded.flac", upgrade.await()?.url)
            assertEquals("https://tidal.example/next.flac", background.await().stream?.url)
            assertEquals(listOf(true, true), observedForeground)
            assertTrue(
                events.indexOf("bg-prefetch-start") > events.indexOf("upgrade-qobuz-end"),
                "expected background prefetch after second-look upgrade finished, got $events",
            )

            // Cancelled upgrade must release the deferral gate without leaking.
            val stalledStarted = CompletableDeferred<Unit>()
            val stalled = Fake(
                "tidal",
                null,
                kind = SourceKind.TIDAL,
                beforeSearch = {
                    stalledStarted.complete(Unit)
                    awaitCancellation()
                },
            )
            val cancelledUpgrade = async(start = CoroutineStart.UNDISPATCHED) {
                SourceResolver.upgradeFor(
                    target = target,
                    ranked = listOf(stalled),
                    request = StreamRequest.Lossless,
                    playing = StreamFormat(codec = "aac", kbps = 131),
                    byHand = false,
                    respectSourceOrder = true,
                )
            }
            stalledStarted.await()
            val waitingBg = async(start = CoroutineStart.UNDISPATCHED) {
                SourceResolver.prefetchSubstituteAnswer(
                    target,
                    listOf(bgTidal),
                    StreamRequest.Lossless,
                    patient = true,
                    respectSourceOrder = true,
                )
            }
            cancelledUpgrade.cancelAndJoin()
            assertEquals("https://tidal.example/next.flac", waitingBg.await().stream?.url)
        }
    }

    @Test
    fun withForegroundLookupBridgesAlreadyRunningFirstLookupToSecondLookWithoutReleasingPrefetch() = runBlocking {
        withTimeout(5_000) {
            val firstStarted = CompletableDeferred<Unit>()
            val releaseFirst = CompletableDeferred<Unit>()
            val firstReturned = CompletableDeferred<Unit>()
            val proceedToSecond = CompletableDeferred<Unit>()
            val secondStarted = CompletableDeferred<Unit>()
            val releaseSecond = CompletableDeferred<Unit>()
            val events = mutableListOf<String>()

            val firstMiss = Fake(
                "tidal",
                null,
                fails = true,
                kind = SourceKind.TIDAL,
                beforeSearch = {
                    events += "first-start"
                    firstStarted.complete(Unit)
                    releaseFirst.await()
                    events += "first-end"
                },
            )
            val secondHit = Fake(
                "tidal",
                "https://tidal.example/second.flac",
                format = StreamFormat(codec = "flac"),
                kind = SourceKind.TIDAL,
                beforeSearch = {
                    events += "second-start"
                    secondStarted.complete(Unit)
                    releaseSecond.await()
                    events += "second-end"
                },
            )
            val bgTidal = Fake(
                "tidal",
                "https://tidal.example/next.flac",
                format = StreamFormat(codec = "flac"),
                kind = SourceKind.TIDAL,
                beforeSearch = { events += "bg-prefetch-start" },
            )

            // First lookup starts before the watcher adopts it, matching IosPlayer.open -> watchUpgrade.
            val firstLookup = async(start = CoroutineStart.UNDISPATCHED) {
                SourceResolver.substituteForYouTubeAnswer(target, listOf(firstMiss), StreamRequest.Lossless, respectSourceOrder = true)
            }
            firstStarted.await()

            val watcher = async(start = CoroutineStart.UNDISPATCHED) {
                SourceResolver.withForegroundLookup {
                    firstLookup.await()
                    firstReturned.complete(Unit)
                    proceedToSecond.await()
                    SourceResolver.upgradeFor(
                        target = target,
                        ranked = listOf(secondHit),
                        request = StreamRequest.Lossless,
                        playing = StreamFormat(codec = "aac", kbps = 131),
                        byHand = false,
                        respectSourceOrder = true,
                    )
                }
            }

            val background = async(start = CoroutineStart.UNDISPATCHED) {
                SourceResolver.prefetchSubstituteAnswer(
                    target,
                    listOf(bgTidal),
                    StreamRequest.Lossless,
                    patient = true,
                    respectSourceOrder = true,
                )
            }

            // Finish first lookup and wait until the watcher has explicitly entered the handoff gap.
            releaseFirst.complete(Unit)
            firstReturned.await()
            kotlinx.coroutines.yield()
            assertFalse(events.contains("bg-prefetch-start"), "prefetch slipped through handoff gap: $events")

            proceedToSecond.complete(Unit)
            secondStarted.await()
            assertFalse(events.contains("bg-prefetch-start"), "prefetch ran during bridged second look: $events")

            releaseSecond.complete(Unit)
            assertEquals("https://tidal.example/second.flac", watcher.await()?.url)
            assertEquals("https://tidal.example/next.flac", background.await().stream?.url)
            assertTrue(
                events.indexOf("bg-prefetch-start") > events.indexOf("second-end"),
                "expected prefetch only after bridged second look finished, got $events",
            )
        }
    }

    @Test
    fun emptyRankedSubstituteCompletesLateDeferredImmediately() {
        runBlocking {
            val late = CompletableDeferred<SourceStream?>()
            val answer = SourceResolver.substituteForYouTubeAnswer(
                target = TrackMatcher.Target(title = "Song", artist = "Artist", durationSec = 200),
                ranked = emptyList(),
                request = StreamRequest.Lossless,
                late = late,
            )
            assertNull(answer.stream)
            assertTrue(late.isCompleted, "empty ranked list left late upgrade deferred uncompleted")
            assertNull(late.await())
        }
    }

    @Test
    fun tracksOverFifteenMinutesSkipAutomaticLosslessSubstitutionButAllowManualUpgrade() {
        runBlocking {
            var searches = 0
            val overLimitSource = Fake(
                "tidal",
                "https://tidal.example/long.flac",
                format = StreamFormat(codec = "flac"),
                kind = SourceKind.TIDAL,
                songTitle = "Long Mix",
                durationText = "15:01",
                beforeSearch = { searches++ },
            )
            val atLimitSource = Fake(
                "tidal",
                "https://tidal.example/at-limit.flac",
                format = StreamFormat(codec = "flac"),
                kind = SourceKind.TIDAL,
                songTitle = "Song",
                durationText = "15:00",
            )
            val atLimit = TrackMatcher.Target(title = "Song", artist = "Artist", durationSec = 900)
            val overLimit = TrackMatcher.Target(title = "Long Mix", artist = "Artist", durationSec = 901)
            val unknownDuration = TrackMatcher.Target(title = "Unknown", artist = "Artist", durationSec = null)

            assertFalse(SourceResolver.skipsLongTrackSubstitution(unknownDuration))
            assertFalse(SourceResolver.skipsLongTrackSubstitution(atLimit))
            assertTrue(SourceResolver.skipsLongTrackSubstitution(overLimit))

            val late = CompletableDeferred<SourceStream?>()
            val sub = SourceResolver.substituteForYouTubeAnswer(overLimit, listOf(overLimitSource), StreamRequest.Lossless, late = late)
            assertNull(sub.stream)
            assertTrue(sub.exhausted)
            assertTrue(late.isCompleted)
            assertNull(late.await())

            val direct = SourceResolver.directStream(overLimit, listOf(overLimitSource), StreamRequest.Lossless)
            assertNull(direct.stream)
            assertFalse(direct.errored)

            val prefetch = SourceResolver.prefetchSubstituteAnswer(overLimit, listOf(overLimitSource), StreamRequest.Lossless, patient = true)
            assertNull(prefetch.stream)
            assertTrue(prefetch.exhausted)

            val autoUpgrade = SourceResolver.upgradeFor(
                target = overLimit,
                ranked = listOf(overLimitSource),
                request = StreamRequest.Lossless,
                playing = StreamFormat(codec = "aac", kbps = 131),
                byHand = false,
            )
            assertNull(autoUpgrade)
            assertEquals(0, searches, "tracks over 15 minutes must not invoke lossless sources automatically")

            // Exact 15:00 boundary is still eligible for automatic lookup.
            val atLimitHit = SourceResolver.substituteForYouTubeAnswer(atLimit, listOf(atLimitSource), StreamRequest.Lossless)
            assertEquals("https://tidal.example/at-limit.flac", atLimitHit.stream?.url)

            // Explicit manual upgrade remains allowed above 15 minutes.
            val manual = SourceResolver.upgradeFor(
                target = overLimit,
                ranked = listOf(overLimitSource),
                request = StreamRequest.Lossless,
                playing = StreamFormat(codec = "aac", kbps = 131),
                byHand = true,
            )
            assertEquals("https://tidal.example/long.flac", manual?.url)
            assertEquals(1, searches)
        }
    }

    @Test
    fun skipsBrokerSearchDuringCooldownWithoutMarkingCleanMiss() {
        runBlocking {
            var tidalSearches = 0
            var qobuzSearches = 0
            val cooledTidal = Fake(
                "tidal",
                "https://tidal.example/a.flac",
                format = StreamFormat(codec = "flac"),
                kind = SourceKind.TIDAL,
                beforeSearch = { tidalSearches++ },
                cooldownRemaining = { 900.seconds },
            )
            val cooledQobuz = Fake(
                "qobuz",
                "https://qobuz.example/a.flac",
                format = StreamFormat(codec = "flac"),
                kind = SourceKind.QOBUZ,
                beforeSearch = { qobuzSearches++ },
                cooldownRemaining = { 900.seconds },
            )

            val sub = SourceResolver.substituteForYouTubeAnswer(target, listOf(cooledTidal, cooledQobuz), StreamRequest.Lossless)
            assertNull(sub.stream)
            assertFalse(sub.exhausted, "cooldown skip must not be cached as a clean catalogue miss")

            val direct = SourceResolver.directStream(target, listOf(cooledTidal, cooledQobuz), StreamRequest.Lossless)
            assertNull(direct.stream)
            assertTrue(direct.errored, "directStream must report cooldown skip as an error, not a clean miss")

            val prefetch = SourceResolver.prefetchSubstituteAnswer(target, listOf(cooledTidal, cooledQobuz), StreamRequest.Lossless, patient = true)
            assertNull(prefetch.stream)
            assertFalse(prefetch.exhausted, "patient prefetch must not treat cooldown skip as exhausted")
            assertEquals(0, tidalSearches)
            assertEquals(0, qobuzSearches)

            // Non-broker sources ranked alongside cooled-down brokers still resolve normally.
            val addon = Fake("addon", "https://addon.example/a.flac", format = StreamFormat(codec = "flac"), kind = SourceKind.ADDON)
            val withAddon = SourceResolver.substituteForYouTubeAnswer(target, listOf(cooledTidal, addon), StreamRequest.Lossless)
            assertEquals("https://addon.example/a.flac", withAddon.stream?.url)
            assertEquals(0, tidalSearches)

            // Background skips cooldown tail while foreground is allowed to run.
            var tailSearches = 0
            val tailTidal = Fake(
                "tidal-tail",
                "https://tidal.example/tail.flac",
                format = StreamFormat(codec = "flac"),
                kind = SourceKind.TIDAL,
                beforeSearch = { tailSearches++ },
                cooldownRemaining = { foreground -> if (foreground) null else 5.seconds },
            )
            val bgTail = SourceResolver.prefetchSubstituteAnswer(target, listOf(tailTidal), StreamRequest.Lossless, patient = true)
            assertNull(bgTail.stream)
            assertFalse(bgTail.exhausted)
            assertEquals(0, tailSearches)

            val fgTail = SourceResolver.substituteForYouTubeAnswer(target, listOf(tailTidal), StreamRequest.Lossless)
            assertEquals("https://tidal.example/tail.flac", fgTail.stream?.url)
            assertEquals(1, tailSearches)

            // If match #1 trips a broker cooldown inside streamBest, remaining matches are skipped immediately.
            var cooldownActive = false
            var streamAttempts = 0
            val midStreamTrip = Fake(
                "tidal-trip",
                url = null,
                format = StreamFormat(codec = "flac"),
                kind = SourceKind.TIDAL,
                songs = listOf(
                    Song("tidal-1", "Song", "Artist", null, durationText = "3:20"),
                    Song("tidal-2", "Song", "Artist", null, durationText = "3:20"),
                ),
                cooldownRemaining = { if (cooldownActive) 900.seconds else null },
                onStream = {
                    streamAttempts++
                    cooldownActive = true
                    null
                },
            )
            val tripped = SourceResolver.substituteForYouTubeAnswer(target, listOf(midStreamTrip), StreamRequest.Lossless)
            assertNull(tripped.stream)
            assertFalse(tripped.exhausted)
            assertEquals(1, streamAttempts, "remaining matches must not be tried once broker cooldown starts")
        }
    }

    @Test
    fun demotedLateBrokerSearchReEvaluatesCooldownPriorityBetweenQueries() = runBlocking {
        // Multi-query target (title with parenthetical) so the broker loops across queries.
        val multiQueryTarget = TrackMatcher.Target(
            title = "Song (Remastered)",
            artist = "Artist",
            durationSec = 200,
        )
        assertTrue(TrackMatcher.queries(multiQueryTarget).size >= 2)

        val firstQueryEntered = CompletableDeferred<Unit>()
        val releaseFirstQuery = CompletableDeferred<Unit>()
        var brokerSearches = 0

        val fastLossy = Fake(
            "addon-lossy",
            "https://addon.example/a.mp3",
            format = StreamFormat(codec = "mp3", kbps = 320),
            kind = SourceKind.ADDON,
            beforeSearch = { withTimeout(5_000) { firstQueryEntered.await() } },
        )
        val slowBroker = Fake(
            "tidal-demoted",
            url = null,
            hasMatch = false,
            format = StreamFormat(codec = "flac"),
            kind = SourceKind.TIDAL,
            cooldownRemaining = { foreground -> if (foreground) null else 5.seconds },
            beforeSearch = {
                brokerSearches++
                if (brokerSearches == 1) {
                    firstQueryEntered.complete(Unit)
                    withTimeout(5_000) { releaseFirstQuery.await() }
                }
            },
        )

        val late = CompletableDeferred<SourceStream?>()
        val chosen = SourceResolver.bestAcross(
            sources = listOf(slowBroker, fastLossy),
            target = multiQueryTarget,
            request = StreamRequest.Lossless,
            respectSourceOrder = false,
            late = late,
            enrichAliases = false,
        )
        // Addon answered with a lossy settle-for and handed slowBroker off to late (demoting it to background).
        assertEquals("https://addon.example/a.mp3", chosen?.second?.url)
        assertEquals(true, chosen?.second?.belowRequest)
        withTimeout(5_000) { firstQueryEntered.await() }
        assertFalse(late.isCompleted, "broker search must still be running in the handed-off late path")
        releaseFirstQuery.complete(Unit)

        val lateResult = withTimeout(5_000) { late.await() }
        assertNull(lateResult)
        assertEquals(
            1,
            brokerSearches,
            "once demoted to background during the cooldown tail, subsequent queries must be skipped",
        )
    }

    @Test
    fun finalQueryTrippingBrokerCooldownDoesNotLogCatalogueMiss() = runBlocking {
        val trackId = "final-query-cooldown-no-miss-log"
        val singleQueryTarget = TrackMatcher.Target(title = "Song", artist = "", durationSec = 200)
        assertEquals(1, TrackMatcher.queries(singleQueryTarget).size)
        var cooldownActive = false
        var searchCalls = 0
        val trippingBroker = Fake(
            "qobuz-final-trip",
            url = null,
            hasMatch = false,
            format = StreamFormat(codec = "flac"),
            kind = SourceKind.QOBUZ,
            cooldownRemaining = { if (cooldownActive) 900.seconds else null },
            beforeSearch = {
                searchCalls++
                cooldownActive = true
            },
        )

        val answer = withContext(TrackLog.about(trackId)) {
            SourceResolver.substituteForYouTubeAnswer(singleQueryTarget, listOf(trippingBroker), StreamRequest.Lossless)
        }
        assertNull(answer.stream)
        assertFalse(answer.exhausted)
        assertEquals(1, searchCalls)
        val log = TrackLog.forTrack(Song(trackId, "Song", "", null), null)
        assertFalse(
            log.contains("qobuz-final-trip has no match"),
            "cooldown triggered on the final query must not log a misleading catalogue miss:\n$log",
        )
    }
}
