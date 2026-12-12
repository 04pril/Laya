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
    fun bilingualTitleMatchesRomanizedFilingWithSameScriptBracket() {
        val romanized = "Billyeoon Goyangi (Do the Dance)"
        val release = TrackMatcher.Target(romanized, "ILLIT", 189, album = "bomb")
        val audio = song(romanized, duration = "3:09").copy(albumName = "bomb")
        assertEquals(listOf("billyeoon goyangi illit", "billyeoon goyangi"), TrackMatcher.queries(release))
        for (bilingual in listOf("빌려온 고양이 (Do the Dance)", "Do the Dance (빌려온 고양이)")) {
            assertEquals(audio, TrackMatcher.best(listOf(audio), release.copy(title = bilingual)))
            val original = audio.copy(title = bilingual)
            assertEquals(original, TrackMatcher.best(listOf(original), release))
        }
    }

    @Test
    fun sharedBracketDoesNotIdentifyTwoOrdinaryTitles() {
        assertDifferentRecordings("Cherish (My Love)", "Something (My Love)")
    }

    @Test
    fun sameScriptPackagingBracketsCannotSupplyAnotherTitle() {
        for (label in listOf("Intro", "From \"Film\"", "Official Audio of Mars", "ILLIT")) {
            assertDifferentRecordings("$label (별)", "Something ($label)")
        }
    }

    @Test
    fun officialVideoUsesExactAlternateTitleDespiteVideoRuntimeDrift() {
        val target = TrackMatcher.Target("빌려온 고양이 (Do the Dance)", "ILLIT", 360, isVideo = true)
        val plain = song("Do the Dance")
        val romanized = song("Billyeoon Goyangi (Do the Dance)")
        for ((audio, nearTitle) in listOf(
            plain to "Do the Dance Again",
            romanized to "Billyeoon Goyangi (Do the Dance Again)",
        )) {
            val rejects = listOf(
                audio.copy(title = "${audio.title} (Live)"),
                audio.copy(title = nearTitle),
                audio.copy(artist = "Another Artist"),
                audio.copy(artist = ""),
            )
            assertNull(TrackMatcher.bestOfficialAudioForVideo(rejects, target), audio.title)
            assertEquals(audio, TrackMatcher.bestOfficialAudioForVideo(listOf(audio), target))
        }
    }

    @Test
    fun alternateDoesNotBypassRecordingChecks() {
        val target = TrackMatcher.Target("빌려온 고양이 (Do the Dance)", "ILLIT", 200, isExplicit = false)
        val plain = song("Do the Dance")
        val romanized = song("Billyeoon Goyangi (Do the Dance)")
        for (candidate in listOf(
            song("Do the Dance Again"),
            song("Dance"),
            song("Magnetic"),
            plain.copy(artist = "Another Artist"),
            plain.copy(durationText = "10:00"),
            plain.copy(albumName = "bomb (INSTRUMENTAL EDITION)"),
            plain.copy(isExplicit = true),
            romanized.copy(artist = "Another Artist"),
            romanized.copy(artist = ""),
            romanized.copy(title = "${romanized.title} (Snail's House Remix)"),
            romanized.copy(albumName = "bomb (INSTRUMENTAL EDITION)"),
            romanized.copy(isExplicit = true),
        )) {
            assertNull(TrackMatcher.score(candidate, target), candidate.toString())
        }
    }

    @Test
    fun alternateTitleUsesTheOrdinaryDurationWindowEvenForVideos() {
        val target = TrackMatcher.Target("빌려온 고양이 (Do the Dance)", "ILLIT", 200, isVideo = true)
        for (filing in listOf("Do the Dance", "Billyeoon Goyangi (Do the Dance)")) {
            assertNotNull(TrackMatcher.score(song(filing, duration = "3:50"), target), filing)
            assertNull(TrackMatcher.score(song(filing, duration = "3:51"), target), filing)
        }
        assertNotNull(TrackMatcher.score(song("빌려온 고양이", duration = "3:51"), target))
    }

    @Test
    fun spacedTildesSeparateSubtitlesButKeepVersionMarkers() {
        val album = "the Billage of perception: chapter three"
        val audio = song("enchanted night ~ white night", artist = "Billlie", duration = "2:59").copy(albumName = album)
        assertEquals("enchanted night", TrackMatcher.searchableTitle(audio.title, audio.artist))
        for (separator in listOf("~", "〜")) {
            val target = TrackMatcher.Target("enchanted night $separator 白夜", "Billlie", 180, album = album)
            assertEquals(listOf("enchanted night billlie", "enchanted night"), TrackMatcher.queries(target))
            assertEquals(audio, TrackMatcher.best(listOf(audio), target))
            val studio = target.copy(title = audio.title)
            for (marker in listOf("Remix", "Live")) {
                val version = "enchanted night $separator $marker"
                assertNull(TrackMatcher.score(audio, target.copy(title = version)), version)
                assertNull(TrackMatcher.score(audio.copy(title = version), studio), version)
            }
        }
    }

    @Test
    fun tvSizeTildeLabelsDoNotReplaceJapaneseTitles() {
        val target = TrackMatcher.Target("残酷な天使のテーゼ ～ TV size ～", "Yoko Takahashi", 90)
        assertEquals("残酷な天使のテーゼ", TrackMatcher.searchableTitle(target.title, target.artist))
        val other = song("魂のルフラン ～ TV size ～", artist = target.artist, duration = "1:31")
        val equivalent = song("残酷な天使のテーゼ (TV Size)", artist = target.artist, duration = "1:30")
        assertNull(TrackMatcher.score(other, target))
        assertNotNull(TrackMatcher.score(equivalent, target))
    }

    @Test
    fun acousticTildeLabelsDistinguishTakesWithoutReplacingJapaneseTitles() {
        val target = TrackMatcher.Target("マリーゴールド ~ Acoustic ver. ~", "Aimyon", 200)
        assertEquals("マリーゴールド acoustic", TrackMatcher.searchableTitle(target.title, target.artist))
        assertNull(TrackMatcher.score(song("ドライフラワー ~ Acoustic ver. ~", artist = target.artist), target))
        assertNull(TrackMatcher.score(song("マリーゴールド", artist = target.artist), target))
        assertNotNull(TrackMatcher.score(song("マリーゴールド (Acoustic)", artist = target.artist), target))
    }

    @Test
    fun spacedWaveDashKeepsHeadEvenIfItLooksLikeAnArtistCredit() {
        assertEquals("真夜中のドア", TrackMatcher.searchableTitle("真夜中のドア 〜 stay with me", "Miki Matsubara"))
        assertEquals("miki matsubara", TrackMatcher.searchableTitle("Miki Matsubara ~ Stay With Me", "Miki Matsubara"))
    }

    @Test
    fun unspacedJapaneseWaveDashKeepsTheJoinedTailSearchable() {
        val target = TrackMatcher.Target("真夜中のドア〜stay with me", "Miki Matsubara", 200)
        assertEquals(
            listOf("真夜中のドア stay with me miki matsubara", "真夜中のドア stay with me"),
            TrackMatcher.queries(target),
        )
        assertNotNull(TrackMatcher.score(song("真夜中のドア stay with me", artist = "Miki Matsubara"), target))
    }

    @Test
    fun ordinaryWithStaysInTrackTitles() {
        for (title in listOf("With or Without You", "Stay With Me")) {
            val target = TrackMatcher.Target(title, "The Artist", 200)
            assertContains(TrackMatcher.queries(target), title.lowercase())
            for (suffix in listOf(" feat. Guest", " ft. Guest", " featuring Guest", " (with Guest)", " [with Guest]")) {
                assertContains(TrackMatcher.queries(target.copy(title = title + suffix)), title.lowercase())
            }
        }
        val bilingual = TrackMatcher.Target("그대와 (Stay With Me)", "The Artist")
        assertNotNull(TrackMatcher.score(song("Stay With Me", artist = "The Artist"), bilingual))
    }

    @Test
    fun singleLetterArtistCreditRejectsCoversWithoutTreatingInitialsAsCredits() {
        val target = TrackMatcher.Target("Slow Dancing", "V")
        assertNotNull(TrackMatcher.score(song("Slow Dancing", artist = "V"), target))
        assertNull(TrackMatcher.score(song("Slow Dancing", artist = "Another Artist"), target))
        assertNull(TrackMatcher.score(song("Slow Dancing", artist = "V. Another"), target))
        assertTrue(TrackMatcher.hasArtist(target))
        assertTrue(TrackMatcher.sharesArtist(target, "V"))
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
