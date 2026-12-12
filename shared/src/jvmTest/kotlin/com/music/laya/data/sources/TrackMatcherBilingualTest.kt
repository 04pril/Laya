package com.music.laya.data.sources

import com.music.laya.data.model.Song
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class TrackMatcherBilingualTest {
    @Test
    fun parentheticalArtistAliasesAreSearchableAndMatchEitherCredit() {
        val cases = listOf(
            Triple("STAYC(스테이씨)", "STAYC", "스테이씨") to "BEAUTIFUL MONSTER",
            Triple("STAYC (스테이씨)", "STAYC", "스테이씨") to "Beauty Bomb",
            Triple("STAYC(스테이씨)", "STAYC", "스테이씨") to "LOVE",
            Triple("방탄소년단 (BTS)", "BTS", "방탄소년단") to "Dynamite",
            Triple("아이유(IU)", "IU", "아이유") to "Palette",
        )
        for ((credits, title) in cases) {
            val (bilingual, latin, korean) = credits
            val target = TrackMatcher.Target(title, bilingual, durationSec = 200)
            assertEquals(latin.lowercase(), TrackMatcher.primaryArtist(bilingual))
            assertEquals(setOf(listOf(latin.lowercase()), listOf(korean)), TrackMatcher.artistNames(bilingual))
            assertEquals("${title.lowercase()} ${latin.lowercase()}", TrackMatcher.queries(target).first())
            for (alias in listOf(latin, korean)) {
                assertTrue(TrackMatcher.sharesArtist(bilingual, alias), "$bilingual vs $alias")
                val candidate = song(title, artist = alias)
                assertNotNull(TrackMatcher.score(candidate, target), "$bilingual vs $alias")
                assertEquals(candidate, TrackMatcher.best(listOf(candidate), target))
            }
        }
    }

    @Test
    fun aliasesDoNotReplaceTheOuterSameScriptNameOrOtherCredits() {
        val artist = "Atif Aslam (Aslam), Tulsi Kumar"
        assertEquals("atif aslam", TrackMatcher.primaryArtist(artist))
        assertEquals(
            setOf(listOf("atif", "aslam"), listOf("aslam"), listOf("tulsi", "kumar")),
            TrackMatcher.artistNames(artist),
        )
        assertTrue(TrackMatcher.sharesArtist(artist, "Tulsi Kumar"))
        assertNull(
            TrackMatcher.uniquelyMostCreditedCloseMatch(
                listOf(song("Song", artist = "STAYC(스테이씨)"), song("Song", artist = "STAYC")),
                TrackMatcher.Target("Song", "STAYC", durationSec = 200),
            ),
        )
    }

    @Test
    fun aliasIsRecognizedInArtistDashTitle() {
        val target = TrackMatcher.Target("STAYC - LOVE", "스테이씨 (STAYC)")
        assertEquals("love stayc", TrackMatcher.queries(target).first())
        assertNotNull(TrackMatcher.score(song("LOVE", artist = "STAYC"), target))
    }

    @Test
    fun joinedArtistCreditsAreRecognizedInArtistDashTitles() {
        val cases = listOf(
            Triple("Simon & Garfunkel - The Sound of Silence (Audio)", "Simon & Garfunkel", "The Sound of Silence"),
            Triple("Coldplay X BTS - My Universe", "Coldplay X BTS", "My Universe"),
            Triple("IU feat. SUGA - eight", "IU feat. SUGA", "eight"),
        )
        for ((upload, credit, title) in cases) {
            val target = TrackMatcher.Target(upload, credit)
            assertContains(TrackMatcher.queries(target), title.lowercase())
            assertNotNull(TrackMatcher.score(song(title, artist = credit), target), upload)
        }
    }

    @Test
    fun bilingualTitleIsSearchableAndMatchesEitherFiling() {
        for (title in listOf("빌려온 고양이 (Do the Dance)", "Do the Dance (빌려온 고양이)")) {
            val target = TrackMatcher.Target(title, "ILLIT", durationSec = 200)
            val alternate = if (title.startsWith("Do")) "빌려온 고양이 illit" else "do the dance illit"
            assertContains(TrackMatcher.queries(target), alternate)
            assertTrue(TrackMatcher.queries(target).size <= 3)
            for (filing in listOf("Do the Dance", "빌려온 고양이", title)) {
                val candidate = song(filing)
                assertEquals(candidate, TrackMatcher.best(listOf(candidate), target))
                assertNotNull(TrackMatcher.score(song(title), target.copy(title = filing)))
            }
        }
    }

    @Test
    fun officialVideoUsesExactAlternateTitleDespiteVideoRuntimeDrift() {
        val target = TrackMatcher.Target("빌려온 고양이 (Do the Dance)", "ILLIT", 360, isVideo = true)
        val audio = song("Do the Dance")
        assertEquals(
            audio,
            TrackMatcher.bestOfficialAudioForVideo(
                listOf(
                    song("Do the Dance (Live)"),
                    song("Do the Dance Again"),
                    song("Do the Dance", artist = "Another Artist"),
                    audio,
                ),
                target,
            ),
        )
    }

    @Test
    fun alternateDoesNotBypassRecordingChecks() {
        val target = TrackMatcher.Target("빌려온 고양이 (Do the Dance)", "ILLIT", 200, isExplicit = false)
        for (candidate in listOf(
            song("Do the Dance Again"),
            song("Dance"),
            song("Magnetic"),
            song("Do the Dance", artist = "Another Artist"),
            song("Do the Dance", duration = "10:00"),
            song("Do the Dance").copy(albumName = "bomb (INSTRUMENTAL EDITION)"),
            song("Do the Dance").copy(isExplicit = true),
        )) {
            assertNull(TrackMatcher.score(candidate, target), candidate.toString())
        }
    }

    @Test
    fun alternateTitleUsesTheOrdinaryDurationWindowEvenForVideos() {
        val target = TrackMatcher.Target("빌려온 고양이 (Do the Dance)", "ILLIT", 200, isVideo = true)
        assertNotNull(TrackMatcher.score(song("Do the Dance", duration = "3:50"), target))
        assertNull(TrackMatcher.score(song("Do the Dance", duration = "3:51"), target))
        assertNotNull(TrackMatcher.score(song("빌려온 고양이", duration = "3:51"), target))
    }

    @Test
    fun versionBracketsRejectStudioOriginalInEitherDirection() {
        for (marker in listOf("Live", "Acoustic", "Remix", "Instrumental", "Slowed + Reverb", "Cover")) {
            assertDifferentRecordings("Song ($marker)", "Song")
            assertDifferentRecordings("빌려온 고양이 ($marker)", "빌려온 고양이")
            assertDifferentRecordings("빌려온 고양이 (Do the Dance) ($marker)", "Do the Dance")
            assertDifferentRecordings("빌려온 고양이 (Do the Dance $marker)", "Do the Dance $marker")
        }
        val remix = TrackMatcher.Target("빌려온 고양이 (Do the Dance) (Remix)", "ILLIT")
        assertContains(TrackMatcher.queries(remix), "do the dance remix illit")
        assertNotNull(TrackMatcher.score(song("Do the Dance (Remix)"), remix))
    }

    @Test
    fun packagingBracketsCannotSupplyAnotherTitle() {
        assertDifferentRecordings("""Paniyon Sa (From "Satyamev Jayate")""", "Satyamev Jayate")
        for (label in listOf(
            """From "Satyamev Jayate"""",
            """From "Film (Satyamev Jayate)"""",
            "Official Audio",
            "Official Video",
            "feat. Artist",
            "2024 Remaster",
            "The Film OST",
            "Radio Edit",
            "M/V",
        )) {
            val title = "고양이 ($label)"
            assertDifferentRecordings(title, label)
            val target = TrackMatcher.Target(title, "ILLIT")
            assertEquals(listOf("고양이 illit", "고양이"), TrackMatcher.queries(target), label)
            assertNotNull(TrackMatcher.score(song("고양이"), target), label)
        }
        assertDifferentRecordings("""고양이 (From "Film (Satyamev Jayate)")""", "Satyamev Jayate")
        assertDifferentRecordings("Do the Dance (뮤직비디오)", "뮤직비디오")
        assertDifferentRecordings("별 (희망)", "희망")
        assertDifferentRecordings("별 (Love)", "별빛")
    }

    @Test
    fun trackRoleBracketsDoNotMatchSeparateTracks() {
        for ((title, role) in listOf("시작 (Intro)" to "Intro", "새벽 (Interlude)" to "Interlude")) {
            val target = TrackMatcher.Target(title, "BTS", 200)
            assertNull(TrackMatcher.score(song(role, artist = "BTS"), target), title)
            assertNull(TrackMatcher.score(song(title, artist = "BTS"), target.copy(title = role)), title)
        }
    }

    @Test
    fun editAndProducerLabelsDoNotDisplaceTheRomajiQuery() {
        for (label in listOf("TV Size", "Prod. GroovyRoom")) {
            val target = TrackMatcher.Target("コイコガレ ($label)", "milet")
            assertEquals(listOf("コイコガレ milet", "コイコガレ", "koikogare"), TrackMatcher.queries(target), label)
        }
    }

    private fun assertDifferentRecordings(first: String, second: String) {
        assertNull(TrackMatcher.score(song(first), TrackMatcher.Target(second, "ILLIT", 200)), "$first vs $second")
        assertNull(TrackMatcher.score(song(second), TrackMatcher.Target(first, "ILLIT", 200)), "$second vs $first")
    }

    private fun song(title: String, artist: String = "ILLIT", duration: String = "3:20") =
        Song(title, title, artist, null, durationText = duration)
}
