package com.music.laya.playback

import com.music.laya.data.canvas.LockScreenCanvas
import com.music.laya.data.innertube.UploadedTracks
import com.music.laya.data.model.PartyCatalogueStatus
import com.music.laya.data.model.Song
import com.music.laya.data.model.isPersonalUpload
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class LastPlayedTest {

    private fun song(id: String, localUri: String? = null) =
        Song(videoId = id, title = "Title $id", artist = "Artist", thumbnailUrl = null, localUri = localUri)

    @Test
    fun `streamed and downloaded uploads are still uploads after a restart restores the queue`() {
        val streamed = song("lp-upload-streamed")
        val downloaded = song("lp-upload-downloaded", localUri = "file:///data/downloads/demo.webm")
        val catalogue = song("lp-catalogue")
        UploadedTracks.mark(streamed.videoId)
        UploadedTracks.mark(downloaded.videoId)
        val raw = try {
            requireNotNull(LastPlayed.encodeTracks(listOf(streamed, downloaded, catalogue)))
        } finally {
            // A restart: the in-memory upload list starts empty.
            UploadedTracks.forget(streamed.videoId)
            UploadedTracks.forget(downloaded.videoId)
        }

        val restored = requireNotNull(LastPlayed.decodeTracks(raw))

        assertTrue(restored[0].isPersonalUpload())
        assertTrue(restored[1].isPersonalUpload())
        assertEquals("file:///data/downloads/demo.webm", restored[1].localUri)
        assertFalse(LockScreenCanvas.searchable(restored[0]))
        assertFalse(LockScreenCanvas.searchable(restored[1]))
        assertFalse(restored[2].isPersonalUpload())
        assertTrue(LockScreenCanvas.searchable(restored[2]))
    }

    @Test
    fun `rebuilt rows retain catalogue status without changing ordinary rows`() {
        val songs = listOf(
            song("lp-unknown1").copy(partyCatalogueStatus = PartyCatalogueStatus.UNVERIFIED),
            song("lp-private1").copy(partyCatalogueStatus = PartyCatalogueStatus.PRIVATE),
            song("lp-public01").copy(partyCatalogueStatus = PartyCatalogueStatus.PUBLIC),
            song("src:lp-ordinary"),
        )
        val raw = try {
            requireNotNull(LastPlayed.encodeTracks(songs))
        } finally {
            UploadedTracks.forget(songs[1].videoId)
        }
        val restored = requireNotNull(LastPlayed.decodeTracks(raw))

        assertEquals(
            listOf(PartyCatalogueStatus.UNVERIFIED, PartyCatalogueStatus.PRIVATE, PartyCatalogueStatus.PUBLIC, null),
            restored.map(Song::partyCatalogueStatus),
        )
        assertTrue(PartySyncLogic.isShareable(restored[2]))
    }

    @Test
    fun `legacy cached YouTube row is unverified without changing its stored form`() {
        val legacy = """{"tracks":[{"id":"lp-legacy01","title":"Title lp-legacy01","artist":"Artist","tier":"CONTEXT"}]}"""
        assertEquals(legacy, LastPlayed.encodeTracks(listOf(song("lp-legacy01"))))
        val restored = requireNotNull(LastPlayed.decodeTracks(legacy)).single()
        assertEquals(PartyCatalogueStatus.UNVERIFIED, restored.partyCatalogueStatus)
        assertNull(restored.videoType)
        assertFalse(PartySyncLogic.isShareable(restored))
    }
}
