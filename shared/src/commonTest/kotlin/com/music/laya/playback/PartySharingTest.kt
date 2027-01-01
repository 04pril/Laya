package com.music.laya.playback

import com.music.laya.data.innertube.UploadedTracks
import com.music.laya.data.listentogether.ListenTogether
import com.music.laya.data.listentogether.PartyMember
import com.music.laya.data.listentogether.PartyPlayback
import com.music.laya.data.listentogether.PartyQueue
import com.music.laya.data.listentogether.PartyTrack
import com.music.laya.data.model.PRIVATELY_OWNED_TRACK
import com.music.laya.data.model.PartyCatalogueStatus
import com.music.laya.data.model.QueueTier
import com.music.laya.data.model.Song
import com.music.laya.data.model.isPersonalUpload
import com.music.laya.data.model.toSong
import com.music.laya.data.stats.TrackEntry
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** What a party is told of a listener's queue, and when a device keeps playing something of its own. */
class PartySharingTest {

    @AfterTest
    fun forgetUploads() {
        UploadedTracks.forget("upload00001")
        UploadedTracks.forget("upload00009")
    }

    private fun song(id: String, tier: QueueTier = QueueTier.USER_QUEUE) =
        Song(videoId = id, title = id, artist = "A", thumbnailUrl = "https://art/$id", queueTier = tier)

    private fun publish(queue: List<Song>, index: Int) =
        PartySyncLogic.queueForPartyPublish(queue, index, queue[index].videoId, 100_000)

    @Test
    fun `offline recents share only verified catalogue tracks and retain the upload marker`() {
        fun recent(id: String, status: PartyCatalogueStatus?) =
            checkNotNull(TrackEntry(id, "Title", "Artist", partyCatalogueStatus = status).toRecentShelfItem().toSong())
                .copy(queueTier = QueueTier.USER_QUEUE)
        val ordinary = recent("catalogue05", PartyCatalogueStatus.PUBLIC)
        val unknown = recent("oldhistory1", null)
        val upload = recent("oldhistory2", PartyCatalogueStatus.PRIVATE)
        try {
            val (shared, _) = publish(listOf(song("catalogue01"), unknown, upload, ordinary), 0)
            assertEquals(listOf("catalogue01", "catalogue05"), shared.map { it.videoId })
            assertFalse(unknown.isPersonalUpload())
            assertTrue(upload.isPersonalUpload())
        } finally {
            UploadedTracks.forget(upload.videoId)
        }
    }

    @Test
    fun `a legacy cache or history row is withheld without classifying it as private`() {
        val cached = song("unknown0001").let {
            it.copy(partyCatalogueStatus = PartySyncLogic.restoredCatalogueStatus(it.videoId, stored = null))
        }
        assertFalse(PartySyncLogic.isPrivateSource(cached))
        assertFalse(PartySyncLogic.isShareable(cached))
        val (tracks, _) = publish(listOf(song("catalogue01"), cached), 0)
        assertEquals(listOf("catalogue01"), tracks.map { it.videoId })
        assertTrue(PartySyncLogic.isShareable(cached.copy(partyCatalogueStatus = null)), "normal rows need no extra links")
    }

    @Test
    fun `stored public and non YouTube rows stay shareable while stored private proof outlives the registry`() {
        fun restored(id: String, stored: PartyCatalogueStatus?) =
            song(id).copy(partyCatalogueStatus = PartySyncLogic.restoredCatalogueStatus(id, stored))

        assertTrue(PartySyncLogic.isShareable(restored("public00001", PartyCatalogueStatus.PUBLIC)))
        assertTrue(PartySyncLogic.isShareable(restored("src:jiosaavn::song", null)))
        assertFalse(PartySyncLogic.isShareable(restored("upload00009", PartyCatalogueStatus.PRIVATE)))
    }

    // ---- what is shared ----

    @Test
    fun `files are refused by id alone`() {
        val files = listOf(
            "content://media/external/audio/media/42", "file:///music/a.flac", "/music/a.flac",
            "local:file:Mix.mp3", "local:folder:ab12:Mix.mp3", "device-audio:7F3A",
            "webdav:https://nas/a.mp3", "smb:nas/music/a.mp3",
        )
        files.forEach { assertFalse(PartySyncLogic.isShareable(song(it)), it) }
    }

    @Test
    fun `catalogue tracks of every source are shared, downloaded or not`() {
        listOf("catalogue01", "src:tidal::123", "jiosaavn:abc", "lossless:tidal:9").forEach {
            assertTrue(PartySyncLogic.isShareable(song(it)), it)
        }
        val saved = song("catalogue01").copy(localUri = "file:///downloads/a.m4a", localPath = "/downloads/a.m4a")
        assertTrue(PartySyncLogic.isShareable(saved))
    }

    @Test
    fun `private uploads are refused by marker and by what this session learned`() {
        assertFalse(PartySyncLogic.isShareable(song("upload00001").copy(videoType = PRIVATELY_OWNED_TRACK)))
        UploadedTracks.mark("upload00002")
        try {
            assertFalse(PartySyncLogic.isShareable(song("upload00002")))
        } finally {
            UploadedTracks.forget("upload00002")
        }
    }

    @Test
    fun `queued files and uploads are left out and the index follows the playing track`() {
        val (tracks, index) = publish(
            listOf(
                song("local:file:Before.mp3"),
                song("catalogue01"),
                song("catalogue02"),
                song("device-audio:1"),
                song("upload00001").copy(videoType = PRIVATELY_OWNED_TRACK),
                song("catalogue03", QueueTier.AUTOPLAY),
            ),
            index = 2,
        )
        assertEquals(listOf("catalogue01", "catalogue02", "catalogue03"), tracks.map { it.videoId })
        assertEquals(1, index)
        assertEquals(100_000L, tracks[1].durationMs)
    }

    @Test
    fun `a downloaded track syncs without the path of its cover`() {
        val saved = song("catalogue01").copy(thumbnailUrl = "file:///downloads/a.jpg", localUri = "file:///downloads/a.m4a")
        val (tracks, index) = publish(listOf(saved, song("catalogue02")), index = 0)
        assertEquals(listOf("catalogue01", "catalogue02"), tracks.map { it.videoId })
        assertEquals(0, index)
        assertNull(tracks[0].thumbnailUrl)
        assertEquals("https://art/catalogue02", tracks[1].thumbnailUrl)
    }

    @Test
    fun `the device can refuse an upload only its own records know`() {
        val (tracks, _) = PartySyncLogic.queueForPartyPublish(
            listOf(song("catalogue01"), song("upload00001")), 0, "catalogue01", 0,
        ) { it.videoId != "upload00001" }
        assertEquals(listOf("catalogue01"), tracks.map { it.videoId })
    }

    // ---- when a device is left alone ----

    private val file = "local:file:Mix.mp3"

    private fun party(track: String?, vararg queue: String, locked: Boolean = false, code: String? = "ABC123") =
        ListenTogether.State(
            code = code,
            you = PartyMember("me"),
            hostOnlyControl = locked,
            playback = PartyPlayback(track = track?.let { PartyTrack(it) }),
            queue = PartyQueue(items = queue.map { PartyTrack(it) }),
        )

    private fun PartyOwnTracks.alone(party: ListenTogether.State, id: String, entry: String?): Boolean =
        leftAlone(party, id, entry) { PartySyncLogic.isShareableId(id) }

    @Test
    fun `a file playing at join does not keep the party out`() {
        val own = PartyOwnTracks()
        val party = party("catalogue01")
        own.follow(party) { listOf("entry-1", "entry-2") }
        assertFalse(own.alone(party, file, "entry-1"))
        assertFalse(own.alone(party, file, "entry-2"), "the queue moved on by itself")
    }

    @Test
    fun `a file started after joining is left playing, the same one started again included`() {
        val own = PartyOwnTracks()
        val party = party("catalogue01")
        own.follow(party) { listOf("entry-1") }
        assertTrue(own.alone(party, file, "entry-9"))
        assertFalse(own.alone(party, "catalogue02", "entry-10"), "a catalogue track is published, not left alone")
    }

    @Test
    fun `a restored song left playing is not taken back when its proof arrives mid-song`() {
        val own = PartyOwnTracks()
        val party = party("catalogue01")
        own.follow(party) { emptyList() }
        val restored = song("restored001").copy(partyCatalogueStatus = PartyCatalogueStatus.UNVERIFIED)
        fun alone(entry: String) =
            own.leftAlone(party, restored.videoId, entry) { PartySyncLogic.isShareable(restored) }

        assertTrue(alone("entry-9"))
        UploadedTracks.noteCatalogueEvidence(restored.videoId)
        try {
            assertTrue(alone("entry-9"), "the same entry stays the listener's")
            assertFalse(alone("entry-10"), "started again with proof, it is the party's to hear")
        } finally {
            UploadedTracks.forget(restored.videoId)
        }
    }

    @Test
    fun `an entry kept from the party stays out of its queue once proven, the song put on again does not`() {
        val own = PartyOwnTracks()
        val first = party("catalogue01")
        own.follow(first) { emptyList() }
        fun row(id: String, entry: String) =
            song(id).copy(queueEntryId = entry, partyCatalogueStatus = PartyCatalogueStatus.UNVERIFIED.takeIf { id != "catalogue02" })
        val played = row("restored001", "entry-played")
        val queued = row("restored002", "entry-queued")
        val next = row("catalogue02", "entry-next")
        fun published(vararg queue: Song) = PartySyncLogic.queueForPartyPublish(
            queue.toList(), queue.indexOf(next), next.videoId, 0,
        ) { own.mayShare(it, PartySyncLogic::isShareable) }.first.map { it.videoId }

        assertTrue(own.leftAlone(first, played.videoId, played.queueEntryId, unproven = true) { PartySyncLogic.isShareable(played) })
        assertEquals(listOf("catalogue02"), published(next, queued))
        UploadedTracks.noteCatalogueEvidence(played.videoId)
        UploadedTracks.noteCatalogueEvidence(queued.videoId)
        try {
            assertEquals(listOf("catalogue02"), published(played, next, queued))
            assertEquals(listOf(queued), own.withheld(listOf(queued), emptyList(), PartySyncLogic::isShareable), "it still comes back")
            val again = row("restored001", "entry-again")
            assertEquals(listOf("catalogue02", "restored001"), published(played, next, again))
            own.follow(party(null, code = "XYZ789")) { emptyList() }
            assertEquals(listOf("restored001", "catalogue02"), published(played, next), "another party was refused nothing")
        } finally {
            UploadedTracks.forget(played.videoId)
            UploadedTracks.forget(queued.videoId)
        }
    }

    @Test
    fun `a restored song put on here stays, though the party has carried it, until the party plays that entry`() {
        val own = PartyOwnTracks()
        val earlier = party("catalogue01", "restored001", "catalogue01")
        own.follow(earlier) { emptyList() }
        fun alone(party: ListenTogether.State, entry: String) =
            own.leftAlone(party, "restored001", entry, unproven = true) { false }

        assertTrue(alone(earlier, "entry-9"))
        assertFalse(alone(party("catalogue01", locked = true), "entry-9"), "the host's lock still wins")
        assertFalse(alone(party("restored001"), "entry-10"))
        assertFalse(alone(earlier, "entry-10"), "the party moved on from it, and so does this device")
    }

    @Test
    fun `rows queued here that the party is never told of are the ones kept when its order replaces them`() {
        val own = PartyOwnTracks()
        own.follow(party("catalogue01", "catalogue01", "local:file:Older.mp3")) { listOf("entry-join") }
        fun row(id: String, entry: String) = song(id).copy(queueEntryId = entry)
        val upload = row("upload00001", "entry-upload").copy(videoType = PRIVATELY_OWNED_TRACK)
        val restored = row("restored001", "entry-restored").copy(partyCatalogueStatus = PartyCatalogueStatus.UNVERIFIED)
        val queued = listOf(
            row(file, "entry-file"), upload, restored,
            row("catalogue02", "entry-public"),
            row("local:file:Before.mp3", "entry-join"),
            row("local:file:Older.mp3", "entry-party"),
        )

        assertEquals(
            listOf(file, "upload00001", "restored001"),
            own.withheld(queued, listOf("catalogue02"), PartySyncLogic::isShareable).map { it.videoId },
        )
        assertEquals(
            listOf(file, "upload00001"),
            own.withheld(queued, listOf("restored001"), PartySyncLogic::isShareable).map { it.videoId },
            "a row the party has too is in the queue already",
        )
    }

    @Test
    fun `a host-locked party takes its guest back from their own file`() {
        val own = PartyOwnTracks()
        own.follow(party("catalogue01")) { emptyList() }
        assertTrue(own.alone(party("catalogue01"), file, "entry-9"))
        assertFalse(own.alone(party("catalogue01", locked = true), file, "entry-9"))
    }

    @Test
    fun `a file an older host shared never detaches its guest, even once the party has moved on`() {
        val own = PartyOwnTracks()
        own.follow(party(file, file, "local:file:Next.mp3")) { emptyList() }
        val moved = party("catalogue01", "catalogue01")
        own.follow(moved) { error("read once per party") }
        assertFalse(own.alone(moved, file, "entry-5"))
        assertFalse(own.alone(moved, "local:file:Next.mp3", null))
    }

    @Test
    fun `what was on at join is read as soon as the player can be read`() {
        val own = PartyOwnTracks()
        val party = party("catalogue01")
        own.follow(party) { null }
        assertFalse(own.alone(party, file, "entry-1"), "nothing is known yet, so the party is followed")
        own.follow(party) { listOf("entry-1") }
        assertFalse(own.alone(party, file, "entry-1"))
        assertTrue(own.alone(party, file, "entry-2"))
    }

    @Test
    fun `the next party starts over`() {
        val own = PartyOwnTracks()
        own.follow(party(null)) { emptyList() }
        assertTrue(own.alone(party(null), file, "entry-9"))
        val second = party(null, code = "XYZ789")
        own.follow(second) { listOf("entry-9") }
        assertFalse(own.alone(second, file, "entry-9"))
        own.follow(party(null, code = null)) { error("no party to join") }
        assertFalse(own.startedHere(file, "entry-1"))
    }

    @Test
    fun `the listener is told once each time they go off on their own`() {
        val own = PartyOwnTracks()
        assertFalse(own.shouldTell(leftAlone = false))
        assertTrue(own.shouldTell(leftAlone = true))
        assertFalse(own.shouldTell(leftAlone = true))
        assertFalse(own.shouldTell(leftAlone = false))
        assertTrue(own.shouldTell(leftAlone = true))
    }
}
