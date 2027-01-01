package com.music.laya.connect

import com.music.laya.data.innertube.UploadedTracks
import com.music.laya.data.listentogether.PartyTrack
import com.music.laya.data.model.PartyCatalogueStatus
import com.music.laya.data.model.PRIVATELY_OWNED_TRACK
import com.music.laya.data.model.Song
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class ConnectTracksTest {
    private fun song(id: String) = Song(videoId = id, title = id, artist = "A", thumbnailUrl = null, durationText = "3:00")

    @Test
    fun localUriAndPathEachRefuseEvenWithCatalogueId() {
        val catalogue = song("catalogue01")
        assertTrue(ConnectTracks.isShareable(catalogue))
        val local = listOf(
            catalogue.copy(localUri = "content://media/1"),
            catalogue.copy(localPath = "/music/track.flac"),
            song("file:///x.flac"),
        )
        local.forEach {
            assertFalse(ConnectTracks.isShareable(it))
            assertNull(ConnectTracks.snapshot(listOf(it), 0, true, 0, 0))
        }
        assertNull(ConnectTracks.snapshot(emptyList(), 0, true, 0, 0))
    }

    @Test
    fun personalUploadCannotBeSharedEvenWithoutLocalFile() {
        val upload = song("upload00001").copy(videoType = PRIVATELY_OWNED_TRACK)
        assertFalse(ConnectTracks.isShareable(upload))
        assertNull(ConnectTracks.snapshot(listOf(upload), 0, true, 0, 0))
    }

    @Test
    fun legacyUnverifiedTrackIsNeitherPublishedNorQueuedForHandoff() {
        val restored = song("legacyUp001").copy(partyCatalogueStatus = PartyCatalogueStatus.UNVERIFIED)
        val catalogue = song("catalogue01")
        val queue = listOf(restored, catalogue)

        assertNull(ConnectTracks.snapshot(queue, 0, true, 0, 0))
        val snapshot = ConnectTracks.snapshot(queue, 1, true, 0, 0)!!
        assertEquals(listOf(catalogue.videoId), snapshot.queue.map { it.videoId })
        assertEquals(0, snapshot.index)
    }

    @Test
    fun restoredDeviceAudioCannotBeSharedWithoutLocalMetadata() {
        val restored = song("device-audio:42")
        assertFalse(ConnectTracks.isShareable(restored))
        assertNull(ConnectTracks.snapshot(listOf(restored), 0, true, 0, 0))
    }

    @Test
    fun incomingLocalIdentifiersCannotBeCurrentTrack() {
        UploadedTracks.mark("knownUp0001")
        for (id in listOf("file:///x.flac", "content://media/1", "local_music", "quick_picks", "knownUp0001")) {
            assertFalse(ConnectTracks.isShareable(song(id)), id)
            assertNull(ConnectTracks.sanitizeIncoming(ConnectPlayback(listOf(PartyTrack(id, "Local")), 0)), id)
        }
    }

    @Test
    fun incomingQueueIsFilteredAndBoundedAroundSameTrack() {
        val valid = (0..300).map { PartyTrack(it.toString().padStart(11, '0'), "Track") }
        val queue = listOf(PartyTrack("file:///x.flac", "Local")) + valid
        val sanitized = ConnectTracks.sanitizeIncoming(ConnectPlayback(queue, 151, positionMs = 42))
        assertEquals(ConnectPlayback.MAX_QUEUE, sanitized?.queue?.size)
        assertEquals(valid[150], sanitized?.track)
        assertEquals(42L, sanitized?.positionMs)
        assertTrue(sanitized!!.queue.all { it in valid })
    }

    @Test
    fun privateTracksAreOmittedAndIndexFollows() {
        val queue = listOf(
            song("catalogue01"),
            song("local:xyz"),
            song("content://media/1"),
            song("upload00001").copy(videoType = PRIVATELY_OWNED_TRACK),
            song("catalogue02"),
            song("catalogue03"),
        )
        val snap = ConnectTracks.snapshot(queue, 4, isPlaying = true, positionMs = 1_000, currentDurationMs = 241_000)!!
        assertEquals(listOf("catalogue01", "catalogue02", "catalogue03"), snap.queue.map { it.videoId })
        assertEquals(1, snap.index)
        assertEquals(241_000L, snap.track?.durationMs)
        assertEquals(180_000L, snap.queue[0].durationMs)
    }

    @Test
    fun durationsAreReadFromRowText() {
        assertEquals(205_000L, ConnectTracks.durationMs("3:25"))
        assertEquals(3_723_000L, ConnectTracks.durationMs("1:02:03"))
        assertEquals(0L, ConnectTracks.durationMs("live"))
        assertEquals(0L, ConnectTracks.durationMs(null))
    }
}
