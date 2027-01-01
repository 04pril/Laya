package com.music.laya.data.sources

import com.music.laya.data.TrackLog
import com.music.laya.data.model.Song
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class SourceStreamLoggingTest {
    @Test
    fun copyLogIncludesFormatWithoutSignedPathOrQueryAndPlaybackKeepsTheUrl() = runBlocking {
        val song = Song(videoId = "stream-log-redaction", title = "Stream log fixture", artist = "Fixture", thumbnailUrl = null)
        val url = "https://fixture.example/signed-path-fixture/audio?token=query-token-fixture"
        val stream = SourceStream(url, StreamFormat(codec = "flac"))
        withContext(TrackLog.about(song.videoId)) {
            assertEquals(url, logResolvedSourceStream("Tidal", stream).url)
        }
        val log = TrackLog.forTrack(song, stats = null)
        assertTrue(log.contains("Tidal flac", ignoreCase = true))
        assertFalse(log.contains("signed-path-fixture"))
        assertFalse(log.contains("query-token-fixture"))
    }
}
