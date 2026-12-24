package com.music.laya.playback

import com.music.laya.data.canvas.LockScreenCanvas
import com.music.laya.data.innertube.UploadedTracks
import com.music.laya.data.model.Song
import com.music.laya.data.model.isPersonalUpload
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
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
    fun `an ordinary song's stored form is unchanged`() {
        assertEquals(
            """{"tracks":[{"id":"lp-plain","title":"Title lp-plain","artist":"Artist","tier":"CONTEXT"}]}""",
            LastPlayed.encodeTracks(listOf(song("lp-plain"))),
        )
    }
}
