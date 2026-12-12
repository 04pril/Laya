package com.music.laya.data.sources

import com.music.laya.data.innertube.InnertubeParser
import com.music.laya.data.model.Song
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class EnglishTrackAliasesTest {

    @BeforeTest
    fun setUp() {
        EnglishTrackAliases.resetForTests()
    }

    @AfterTest
    fun tearDown() {
        EnglishTrackAliases.resetForTests()
    }

    @Test
    fun needsEnglishAliasTriggersOnlyForYouTubeNonLatinGaps() {
        assertTrue(
            TrackMatcher.needsEnglishAlias(
                TrackMatcher.Target("Hard to Love", "세이마이네임", videoId = "0ETtAnBB52A"),
            ),
        )
        assertTrue(
            TrackMatcher.needsEnglishAlias(
                TrackMatcher.Target("eight", "아이유, SUGA", videoId = "TgOu00Mf3kI"),
            ),
        )
        assertTrue(
            TrackMatcher.needsEnglishAlias(
                TrackMatcher.Target("再上映", "Yorushika", videoId = "abcdefghijk"),
            ),
        )
        assertFalse(
            TrackMatcher.needsEnglishAlias(
                TrackMatcher.Target("SO BAD", "STAYC(스테이씨)", videoId = "1Tq1TkK8aFc"),
            ),
        )
        assertFalse(
            TrackMatcher.needsEnglishAlias(
                TrackMatcher.Target("빌려온 고양이 (Do the Dance)", "ILLIT", videoId = "RwrZPCKLs2E"),
            ),
        )
        assertFalse(
            TrackMatcher.needsEnglishAlias(
                TrackMatcher.Target("Déjà Vu", "Beyoncé", videoId = "abcdefghijk"),
            ),
        )
        assertFalse(
            TrackMatcher.needsEnglishAlias(
                TrackMatcher.Target("Hard to Love", "세이마이네임", videoId = "src:cfg::123"),
            ),
        )
        assertFalse(
            TrackMatcher.needsEnglishAlias(
                TrackMatcher.Target("Hard to Love", "세이마이네임", videoId = "0ETtAnBB52A", altArtist = "SAY MY NAME"),
            ),
        )
    }

    @Test
    fun englishArtistAliasMatchesBothEnglishAndOriginalCreditWhileRejectingCovers() {
        val base = TrackMatcher.Target("Hard to Love", "세이마이네임", durationSec = 180, videoId = "0ETtAnBB52A")
        val enriched = TrackMatcher.withEnglishAlias(base, altTitle = "Hard to Love", altArtist = "SAY MY NAME")
        assertNull(enriched.altTitle)
        assertEquals("SAY MY NAME", enriched.altArtist)

        val queries = TrackMatcher.queries(enriched)
        assertEquals("hard to love say my name", queries.first())
        assertTrue(queries.size <= 3)

        val englishRow = song("Hard to Love", artist = "SAY MY NAME", duration = "3:00")
        val koreanRow = song("Hard to Love", artist = "세이마이네임", duration = "3:00")
        val coverRow = song("Hard to Love", artist = "Random Cover Band", duration = "3:00")

        assertTrue(TrackMatcher.sharesArtist(enriched, englishRow.artist))
        assertTrue(TrackMatcher.sharesArtist(enriched, koreanRow.artist))
        assertFalse(TrackMatcher.sharesArtist(enriched, coverRow.artist))
        assertNotNull(TrackMatcher.score(englishRow, enriched))
        assertNotNull(TrackMatcher.score(koreanRow, enriched))
    }

    @Test
    fun englishTitleAliasPreservesVersionAndSharedArtistSafeguards() {
        val base = TrackMatcher.Target("밤소풍", "비", durationSec = 197, videoId = "abcdefghijk")
        val enriched = TrackMatcher.withEnglishAlias(base, altTitle = "Night Picnic", altArtist = "Rain")
        assertEquals("Night Picnic", enriched.altTitle)
        assertEquals("Rain", enriched.altArtist)

        val queries = TrackMatcher.queries(enriched)
        assertContains(queries, "night picnic rain")
        assertTrue(queries.size <= 3)

        assertNotNull(TrackMatcher.score(song("Night Picnic", artist = "Rain", duration = "3:17"), enriched))
        assertNotNull(TrackMatcher.score(song("밤소풍", artist = "비", duration = "3:17"), enriched))
        // Alternate title match still requires a shared artist (no duration-only cover match).
        assertNull(TrackMatcher.score(song("Night Picnic", artist = "Other Singer", duration = "3:17"), enriched))
        // Version tags must still match.
        assertNull(TrackMatcher.score(song("Night Picnic (Live)", artist = "Rain", duration = "3:17"), enriched))

        // An alias that drops a requested version tag is ignored.
        val liveTarget = TrackMatcher.Target("밤소풍 (Live)", "비", durationSec = 197, videoId = "abcdefghijk")
        val liveEnriched = TrackMatcher.withEnglishAlias(liveTarget, altTitle = "Night Picnic", altArtist = "Rain")
        assertNull(liveEnriched.altTitle)
        assertEquals("Rain", liveEnriched.altArtist)
    }

    @Test
    fun parseTrackTextExtractsMatchingVideoIdWithoutPickingOtherRows() {
        val payload = Json.parseToJsonElement(
            """
            {
              "contents": {
                "singleColumnMusicWatchNextResultsRenderer": {
                  "tabbedRenderer": {
                    "watchNextTabbedResultsRenderer": {
                      "tabs": [{
                        "tabRenderer": {
                          "content": {
                            "musicQueueRenderer": {
                              "content": {
                                "playlistPanelRenderer": {
                                  "contents": [
                                    {
                                      "playlistPanelVideoRenderer": {
                                        "videoId": "otherVideo1",
                                        "title": { "runs": [{ "text": "Wrong Track" }] },
                                        "longBylineText": { "runs": [{ "text": "Wrong Artist" }, { "text": " • " }, { "text": "Album" }] }
                                      }
                                    },
                                    {
                                      "playlistPanelVideoRenderer": {
                                        "videoId": "0ETtAnBB52A",
                                        "title": { "runs": [{ "text": "Hard to Love" }] },
                                        "longBylineText": {
                                          "runs": [
                                            { "text": "SAY MY NAME" },
                                            { "text": " • " },
                                            {
                                              "text": "&Our Vibe",
                                              "navigationEndpoint": {
                                                "browseEndpoint": {
                                                  "browseId": "MPREb_123",
                                                  "browseEndpointContextSupportedConfigs": {
                                                    "browseEndpointContextMusicConfig": {
                                                      "pageType": "MUSIC_PAGE_TYPE_ALBUM"
                                                    }
                                                  }
                                                }
                                              }
                                            },
                                            { "text": " • " },
                                            { "text": "2025" }
                                          ]
                                        }
                                      }
                                    }
                                  ]
                                }
                              }
                            }
                          }
                        }
                      }]
                    }
                  }
                }
              }
            }
            """.trimIndent(),
        ).jsonObject

        val parsed = InnertubeParser.parseTrackText(payload, "0ETtAnBB52A")
        assertNotNull(parsed)
        assertEquals("Hard to Love", parsed.title)
        assertEquals("SAY MY NAME", parsed.artist)
        assertEquals("&Our Vibe", parsed.album)
    }

    @Test
    fun sourceResolverEnrichesPureKoreanArtistCachesAndDeduplicates() = runBlocking {
        val lookups = AtomicInteger(0)
        val gate = CompletableDeferred<Unit>()
        EnglishTrackAliases.lookup = { videoId ->
            lookups.incrementAndGet()
            gate.await()
            assertEquals("0ETtAnBB52A", videoId)
            InnertubeParser.TrackText("Hard to Love", "SAY MY NAME", "&Our Vibe")
        }

        val target = TrackMatcher.targetOf(
            Song(
                videoId = "0ETtAnBB52A",
                title = "Hard to Love",
                artist = "세이마이네임",
                thumbnailUrl = null,
                durationText = "3:00",
                albumName = "&Our Vibe",
            ),
        )

        val first = async { EnglishTrackAliases.enrich(target) }
        val second = async { EnglishTrackAliases.enrich(target) }
        delay(20)
        gate.complete(Unit)
        val results = awaitAll(first, second)
        assertEquals(1, lookups.get())
        assertEquals("SAY MY NAME", results[0].altArtist)
        assertEquals("SAY MY NAME", results[1].altArtist)

        val source = FakeLosslessSource(
            configId = "tidal",
            rowsByQuery = mapOf(
                "hard to love say my name" to listOf(song("Hard to Love", artist = "SAY MY NAME", duration = "3:00")),
            ),
        )
        val answer = SourceResolver.substituteForYouTubeAnswer(
            target = target,
            ranked = listOf(source),
            request = StreamRequest.Lossless,
            respectSourceOrder = true,
        )
        assertNotNull(answer.stream)
        assertFalse(answer.exhausted)
        // Cached from earlier enrichment: no second YouTube lookup.
        assertEquals(1, lookups.get())
    }

    @Test
    fun failedAliasLookupFailsOpenWithoutCachingOrClaimingCleanMiss() = runBlocking {
        val lookups = AtomicInteger(0)
        EnglishTrackAliases.lookup = {
            if (lookups.incrementAndGet() == 1) error("network down")
            InnertubeParser.TrackText("Hard to Love", "SAY MY NAME")
        }

        val target = TrackMatcher.Target("Hard to Love", "세이마이네임", durationSec = 180, videoId = "0ETtAnBB52A")
        val source = FakeLosslessSource(
            configId = "tidal",
            rowsByQuery = mapOf(
                "hard to love say my name" to listOf(song("Hard to Love", artist = "SAY MY NAME", duration = "3:00")),
            ),
        )

        // First attempt: lookup fails -> fails open to Korean target, misses, and is NOT a clean miss.
        val first = SourceResolver.substituteForYouTubeAnswer(
            target = target,
            ranked = listOf(source),
            request = StreamRequest.Lossless,
        )
        assertNull(first.stream)
        assertFalse(first.exhausted)

        // Second attempt: failure was not cached, so lookup retries and succeeds.
        val second = SourceResolver.substituteForYouTubeAnswer(
            target = target,
            ranked = listOf(source),
            request = StreamRequest.Lossless,
        )
        assertNotNull(second.stream)
        assertEquals(2, lookups.get())
    }

    @Test
    fun negativeAliasLookupCachesAndStillAllowsCleanMiss() = runBlocking {
        val lookups = AtomicInteger(0)
        EnglishTrackAliases.lookup = {
            lookups.incrementAndGet()
            InnertubeParser.TrackText("밤소풍", "비")
        }

        val target = TrackMatcher.Target("밤소풍", "비", durationSec = 197, videoId = "abcdefghijk")
        val emptySource = FakeLosslessSource(configId = "tidal", rowsByQuery = emptyMap())

        val first = SourceResolver.substituteForYouTubeAnswer(
            target = target,
            ranked = listOf(emptySource),
            request = StreamRequest.Lossless,
        )
        assertNull(first.stream)
        assertTrue(first.exhausted)

        val second = SourceResolver.substituteForYouTubeAnswer(
            target = target,
            ranked = listOf(emptySource),
            request = StreamRequest.Lossless,
        )
        assertNull(second.stream)
        assertTrue(second.exhausted)
        assertEquals(1, lookups.get())
    }

    @Test
    fun timeoutFailsOpenAndMarksSourceFailure() = runBlocking {
        EnglishTrackAliases.timeoutMs = 50L
        EnglishTrackAliases.lookup = {
            delay(500L)
            InnertubeParser.TrackText("Hard to Love", "SAY MY NAME")
        }

        val target = TrackMatcher.Target("Hard to Love", "세이마이네임", durationSec = 180, videoId = "0ETtAnBB52A")
        val failures = SourceResolver.SourceFailures()
        val result = withContext(failures) {
            EnglishTrackAliases.enrich(target)
        }
        assertEquals(target, result)
        assertTrue(failures.any)

        // Timed-out result must not be cached: a subsequent fast lookup succeeds.
        EnglishTrackAliases.timeoutMs = 2_000L
        EnglishTrackAliases.lookup = {
            InnertubeParser.TrackText("Hard to Love", "SAY MY NAME")
        }
        val retried = EnglishTrackAliases.enrich(target)
        assertEquals("SAY MY NAME", retried.altArtist)
    }

    @Test
    fun multiplicationSignIsNotTreatedAsLatinLetter() {
        val target = TrackMatcher.Target("君×僕 (Kimi x Boku)", "Artist", durationSec = 200, videoId = "abcdefghijk")
        // Bracketed Latin alternate is still recognized as cross-script, so no English lookup is needed.
        assertFalse(TrackMatcher.needsEnglishAlias(target))
        assertContains(TrackMatcher.queries(target), "kimi x boku artist")
        assertNotNull(TrackMatcher.score(song("Kimi x Boku", artist = "Artist", duration = "3:20"), target))
        // Pure accented Latin letters without a-z still count as Latin.
        assertFalse(
            TrackMatcher.needsEnglishAlias(
                TrackMatcher.Target("ÉÖ", "ÜÑ", videoId = "abcdefghijk"),
            ),
        )
    }

    @Test
    fun singleAsciiLetterArtistStillRequiresSharedArtistWhenEnforced() = runBlocking {
        val target = TrackMatcher.Target("Christmas Tree", "V", durationSec = 200, videoId = "abcdefghijk")
        assertFalse(TrackMatcher.hasArtist(target))
        assertTrue(target.artist.isNotBlank())
        val unrelated = FakeLosslessSource(
            configId = "tidal",
            rowsByQuery = mapOf(
                "christmas tree v" to listOf(song("Christmas Tree", artist = "Other Singer", duration = "3:20")),
                "christmas tree" to listOf(song("Christmas Tree", artist = "Other Singer", duration = "3:20")),
            ),
        )
        val answer = SourceResolver.directStream(
            target = target,
            sources = listOf(unrelated),
            request = StreamRequest.Lossless,
        )
        assertNull(answer.stream)
        assertFalse(answer.errored)
    }

    @Test
    fun cancelledWaiterDoesNotCancelSharedLookupAndNullParseCachesNegatively() = runBlocking {
        val lookups = AtomicInteger(0)
        val started = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        EnglishTrackAliases.lookup = {
            lookups.incrementAndGet()
            started.complete(Unit)
            release.await()
            null
        }

        val target = TrackMatcher.Target("밤소풍", "비", durationSec = 197, videoId = "abcdefghijk")
        val first = async { EnglishTrackAliases.enrich(target) }
        val second = async { EnglishTrackAliases.enrich(target) }
        started.await()
        first.cancel()
        release.complete(Unit)

        assertEquals(target, second.await())
        // Null parse cached negatively: second call does not hit lookup again.
        assertEquals(target, EnglishTrackAliases.enrich(target))
        assertEquals(1, lookups.get())
    }

    @Test
    fun cancelledEnrichmentStillCompletesLateDeferred() = runBlocking<Unit> {
        val started = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        EnglishTrackAliases.lookup = {
            started.complete(Unit)
            release.await()
            null
        }
        val target = TrackMatcher.Target("Hard to Love", "세이마이네임", durationSec = 180, videoId = "0ETtAnBB52A")
        val late = CompletableDeferred<SourceStream?>()
        val job = async {
            SourceResolver.bestAcross(
                sources = listOf(FakeLosslessSource("tidal", emptyMap())),
                target = target,
                request = StreamRequest.Lossless,
                late = late,
            )
        }
        started.await()
        job.cancel()
        job.join()
        assertTrue(late.isCompleted)
        assertNull(late.await())
        release.complete(Unit)
    }

    private fun song(title: String, artist: String, duration: String = "3:00") = Song(
        videoId = "cand-1",
        title = title,
        artist = artist,
        thumbnailUrl = null,
        durationText = duration,
    )

    private class FakeLosslessSource(
        override val configId: String,
        private val rowsByQuery: Map<String, List<Song>>,
    ) : MusicSource {
        override val kind: SourceKind = SourceKind.TIDAL
        override val displayName: String = "Tidal"
        override suspend fun health(): SourceHealth = SourceHealth.Ok()
        override suspend fun search(
            query: String,
            limit: Int,
            waitForAll: Boolean,
            request: StreamRequest?,
        ): List<Song> = rowsByQuery[query].orEmpty()

        override suspend fun stream(trackId: String, request: StreamRequest): SourceStream =
            SourceStream("https://example.test/flac", format = StreamFormat(codec = "flac"))
    }
}
