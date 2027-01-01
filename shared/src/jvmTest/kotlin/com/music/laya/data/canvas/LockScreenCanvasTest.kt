package com.music.laya.data.canvas

import com.music.laya.data.innertube.UploadedTracks
import com.music.laya.data.model.ArtistRef
import com.music.laya.data.model.Song
import com.music.laya.data.model.personalUploadVideoType
import com.music.laya.data.settings.AppSettings
import kotlinx.coroutines.runBlocking
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class LockScreenCanvasTest {
    private var serial = 0

    private fun song(
        videoId: String = "lockcanvas-${System.nanoTime()}-${serial++}",
        localUri: String? = null,
        videoType: String? = null,
    ) = Song(
        videoId = videoId,
        title = "Blinding Lights",
        artist = "The Weeknd",
        thumbnailUrl = null,
        albumName = "After Hours",
        localUri = localUri,
        videoType = videoType,
    )

    private fun clip(source: CanvasSource = CanvasSource.OTHER) = CanvasArtwork(
        url = "https://example.invalid/motion.mp4",
        title = "Blinding Lights",
        artist = "The Weeknd",
        album = "After Hours",
        source = source,
    )

    private class CountingLookUp(private val answer: CanvasArtwork?) {
        var calls = 0
        val lookUp: suspend (String, String, String?) -> CanvasArtwork? = { _, _, _ ->
            calls++
            answer
        }
    }

    @Test
    fun settingOffNeverAllows() {
        assertFalse(LockScreenCanvas.allowed(enabled = false, overCellular = true, metered = false))
        assertFalse(LockScreenCanvas.allowed(enabled = false, overCellular = true, metered = null))
    }

    @Test
    fun mobileDataNeedsItsOwnPermission() {
        assertFalse(LockScreenCanvas.allowed(enabled = true, overCellular = false, metered = true))
        assertTrue(LockScreenCanvas.allowed(enabled = true, overCellular = true, metered = true))
        assertTrue(LockScreenCanvas.allowed(enabled = true, overCellular = false, metered = false))
        assertTrue(LockScreenCanvas.allowed(enabled = true, overCellular = false, metered = null))
    }

    @Test
    fun personalUploadIsNeverLookedUp() = runBlocking {
        val upload = song()
        UploadedTracks.mark(upload.videoId)
        try {
            val counting = CountingLookUp(clip())
            assertNull(CanvasRepository.lockScreenCanvasFor(upload, counting.lookUp))
            assertEquals(0, counting.calls)
        } finally {
            UploadedTracks.forget(upload.videoId)
        }
    }

    @Test
    fun privatelyOwnedRowIsNeverLookedUp() = runBlocking {
        val counting = CountingLookUp(clip())
        val upload = song(videoType = "MUSIC_VIDEO_TYPE_PRIVATELY_OWNED_TRACK")
        assertNull(CanvasRepository.lockScreenCanvasFor(upload, counting.lookUp))
        assertEquals(0, counting.calls)
    }

    @Test
    fun uploadPagesAndTheStoredMarkerOutliveTheSession() = runBlocking {
        val fromUploadRelease = song().copy(albumId = "FEmusic_library_privately_owned_release_detailabc")
        val fromUploadArtist = song().copy(artists = listOf(ArtistRef("Me", "FEmusic_library_privately_owned_artist_detailxyz")))
        val restoredMarker = song(videoType = personalUploadVideoType(true))
        for (track in listOf(fromUploadRelease, fromUploadArtist, restoredMarker)) {
            val counting = CountingLookUp(clip())
            assertNull(CanvasRepository.lockScreenCanvasFor(track, counting.lookUp))
            assertEquals(0, counting.calls)
        }
        assertNull(personalUploadVideoType(false))
        assertTrue(LockScreenCanvas.searchable(song().copy(albumId = "MPREb_catalogue")))
    }

    @Test
    fun deviceFilesAndImportedSongsAreNeverLookedUp() = runBlocking {
        val local = listOf(
            song(videoId = "content://media/external/audio/media/42", localUri = "content://media/external/audio/media/42"),
            song(videoId = "file:///sdcard/Music/track.flac", localUri = "file:///sdcard/Music/track.flac"),
            song(videoId = "/storage/emulated/0/Music/track.mp3"),
            song(videoId = "device-audio:7F3A"),
            song(videoId = "", localUri = "content://media/external/audio/media/43"),
        )
        for (track in local) {
            val counting = CountingLookUp(clip())
            assertNull(CanvasRepository.lockScreenCanvasFor(track, counting.lookUp), track.videoId)
            assertEquals(0, counting.calls, track.videoId)
        }
    }

    @Test
    fun downloadedCatalogueTrackIsStillLookedUp() = runBlocking {
        val counting = CountingLookUp(clip())
        val downloaded = song(localUri = "file:///data/downloads/track.m4a")
        assertEquals(clip(), CanvasRepository.lockScreenCanvasFor(downloaded, counting.lookUp))
        assertEquals(1, counting.calls)
    }

    @Test
    fun spotifyCanvasIsNeverShown() = runBlocking {
        val before = AppSettings.prioritizeSpotifyCanvas.value
        AppSettings.prioritizeSpotifyCanvas.value = true
        try {
            val counting = CountingLookUp(clip(CanvasSource.SPOTIFY))
            assertNull(CanvasRepository.lockScreenCanvasFor(song(), counting.lookUp))
            assertFalse(LockScreenCanvas.shows(clip(CanvasSource.SPOTIFY)))
            assertTrue(LockScreenCanvas.shows(clip()))
        } finally {
            AppSettings.prioritizeSpotifyCanvas.value = before
        }
    }

    @Test
    fun anotherSongsClipIsRejected() = runBlocking {
        val counting = CountingLookUp(clip().copy(title = "Save Your Tears"))
        assertNull(CanvasRepository.lockScreenCanvasFor(song(), counting.lookUp))
    }
}
