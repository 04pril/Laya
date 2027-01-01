package com.music.laya.data

import com.music.laya.data.model.PRIVATELY_OWNED_TRACK
import com.music.laya.data.model.Song
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class SongInfoLocalTest {
    @Test
    fun findsTheUploadADownloaderTagged() {
        assertEquals("dQw4w9WgXcQ", youtubeIdIn(listOf("Album", "https://www.youtube.com/watch?v=dQw4w9WgXcQ")))
        assertEquals("dQw4w9WgXcQ", youtubeIdIn(listOf("src: https://music.youtube.com/watch?list=x&v=dQw4w9WgXcQ&si=1")))
        assertEquals("dQw4w9WgXcQ", youtubeIdIn(listOf("youtu.be/dQw4w9WgXcQ")))
        assertNull(youtubeIdIn(listOf("no link here", "https://example.com/watch?v=dQw4w9WgXcQ")))
        assertNull(youtubeIdIn(listOf("youtu.be/dQw4w9WgXcQextra")), "an id must end where the link does")
    }

    @Test
    fun fileLineListsWhatIsKnown() {
        val line = LocalFileInfo(codec = "FLAC", bitsPerSample = 24, sampleRateHz = 96_000, bitrateKbps = 2304, sizeBytes = 40_055_603).fileLine()!!
        assertTrue(line.startsWith("FLAC · 24-bit · 96 kHz · 2304 kbps · 38"), line)
        assertNull(LocalFileInfo().fileLine())
    }

    @Test
    fun aLocalFileWithoutAnUploadHidesTheCounts() {
        val song = Song("local:a", "A", "B", null)
        val fields = SongInfo(genre = "Pop", file = "MP3", online = false).rows(song).map { it.first }
        assertEquals(listOf(SongInfoField.ALBUM, SongInfoField.RELEASE_DATE, SongInfoField.GENRE, SongInfoField.FILE), fields)
        val streamed = SongInfo().rows(song).map { it.first }
        assertEquals(listOf(SongInfoField.ALBUM, SongInfoField.RELEASE_DATE, SongInfoField.VIEWS, SongInfoField.LIKES, SongInfoField.COMMENTS), streamed)
    }

    @Test
    fun personalUploadUsesOnlyLocalFileInformation() = runBlocking {
        val song = Song("Private1234", "A", "B", null, localUri = "file:///private.flac", videoType = PRIVATELY_OWNED_TRACK)
        assertFalse(SongInfoRepository.fetchable(song))
        val previous = SongInfoRepository.localFiles
        SongInfoRepository.localFiles = {
            val urls = listOf("https://www.youtube.com/watch?v=dQw4w9WgXcQ")
            val texts = object : List<String> by urls {
                override fun iterator(): Iterator<String> =
                    error("A private upload's tagged YouTube link must not be inspected")
            }
            LocalFileInfo(album = "Private album", genre = "Jazz", codec = "FLAC", texts = texts)
        }
        try {
            assertEquals(
                SongInfo(album = "Private album", genre = "Jazz", file = "FLAC", online = false),
                SongInfoRepository.load(song),
            )
        } finally {
            SongInfoRepository.localFiles = previous
        }
    }

    @Test
    fun pausingCancelsOnlyTheUnsharedWarmLookup() = runBlocking {
        withTimeout(5_000) {
            val song = Song("Example1234", "A", "B", null)
            val firstStarted = CompletableDeferred<Unit>()
            val firstStopped = CompletableDeferred<Unit>()
            val secondStarted = CompletableDeferred<Unit>()
            val finish = CompletableDeferred<SongInfo>()
            var calls = 0
            val lookups = SongInfoLookups(this, warmAfterMs = 0) {
                if (++calls == 1) {
                    firstStarted.complete(Unit)
                    try {
                        finish.await()
                    } finally {
                        firstStopped.complete(Unit)
                    }
                } else {
                    secondStarted.complete(Unit)
                    finish.await()
                }
            }

            lookups.playing(song)
            firstStarted.await()
            lookups.playing(null)
            firstStopped.await()

            lookups.playing(song)
            secondStarted.await()
            val dialog = async(start = CoroutineStart.UNDISPATCHED) { lookups.load(song) }
            dialog.cancelAndJoin()
            lookups.playing(null)
            val reopened = async(start = CoroutineStart.UNDISPATCHED) { lookups.load(song) }
            val concurrent = async(start = CoroutineStart.UNDISPATCHED) { lookups.load(song) }
            val result = SongInfo(views = "123")
            finish.complete(result)
            assertEquals(result, reopened.await())
            assertEquals(result, concurrent.await())
            assertEquals(result, lookups.load(song))
            assertEquals(2, calls)
        }
    }
}
