package com.music.laya.data

import com.music.laya.data.model.Song
import kotlinx.coroutines.runBlocking
import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class TrackLogRedactionTest {
    private val secret = "sk-live-0123456789abcdef"

    @Test
    fun translationApiKeyHeadersAreRedactedInExportedText() {
        listOf("x-api-key", "x-goog-api-key", "Ocp-Apim-Subscription-Key").forEach { name ->
            listOf(
                "$name: $secret",
                "headers={$name=$secret, User-Agent=Laya}",
                """{"$name":"$secret"}""",
            ).forEach { line ->
                val exported = TrackLog.sanitizeForExport(line)
                assertFalse(exported.contains(secret), "leaked from: $line -> $exported")
                assertTrue(exported.contains("<redacted>"), "no marker for: $line -> $exported")
            }
        }
    }

    @Test
    fun forTrackRedactsTranslationApiKeysInBuffer() = runBlocking {
        val song = Song(
            videoId = "redact-test-track",
            title = "Test",
            artist = "Artist",
            thumbnailUrl = null,
            fromAutoplay = false,
        )
        TrackLog.d("Test", "[${song.videoId}] x-api-key: $secret")
        TrackLog.d("Test", "[${song.videoId}] x-goog-api-key: $secret")
        TrackLog.d("Test", "[${song.videoId}] Ocp-Apim-Subscription-Key: $secret")
        val exported = TrackLog.forTrack(song, null)
        assertFalse(exported.contains(secret), "forTrack leaked secret: $exported")
        assertTrue(exported.contains("<redacted>"), "forTrack missing redaction marker: $exported")
    }
}
