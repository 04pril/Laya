package com.music.laya.data.spotify

import com.music.laya.data.innertube.UploadedTracks
import com.music.laya.data.model.Song
import com.music.laya.data.model.isPersonalUpload
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class LocalPlaylistStoreTest {
    private var raw: String? = null

    private fun open() = DevicePlaylistStorage().apply { load(raw) { raw = it } }

    private val local = Song(
        videoId = "content://media/external/audio/media/42",
        title = "Local track",
        artist = "Artist",
        thumbnailUrl = null,
        localUri = "content://media/external/audio/media/42",
        localPath = "/storage/emulated/0/Music/Track.flac",
        trackNumber = 7,
    )
    private val online = Song("dQw4w9WgXcQ", "Online track", "Artist", null, isRegularYouTube = true)
    private val downloaded = online.copy(localUri = "content://media/external/audio/media/43", localPath = "/Music/Download.mp3")

    @Test
    fun deviceFilesKeepTheirLocationButDownloadedCatalogueTracksDoNot() {
        val created = open().savePlaylist("Mixed", listOf(local, downloaded))
        assertEquals(listOf(local, online), created.songs)
        assertEquals(listOf(local, online), open().getPlaylist(created.browseId)?.songs)
    }

    @Test
    fun addingDownloadedCatalogueTracksDropsTheirPathsInMemoryAndOnDisk() {
        val store = open()
        val id = store.savePlaylist("Mixed", listOf(local)).browseId
        assertEquals(1, store.addSongs(id, listOf(downloaded)))
        assertEquals(listOf(local, online), store.getPlaylist(id)?.songs)
        assertFalse(raw.orEmpty().contains("Download.mp3"))
        assertFalse(raw.orEmpty().contains("audio/media/43"))
        assertEquals(listOf(local, online), open().getPlaylist(id)?.songs)
    }

    @Test
    fun restoresUploadPrivacyAfterTheInMemoryRegistryForgetsTheTrack() {
        val upload = online.copy(videoId = "uplTest0001")
        assertFalse(upload.isPersonalUpload())
        UploadedTracks.mark(upload.videoId)
        val id = try {
            assertTrue(upload.isPersonalUpload())
            open().savePlaylist("Uploads", listOf(upload)).browseId
        } finally {
            UploadedTracks.forget(upload.videoId)
        }
        assertFalse(upload.isPersonalUpload())
        assertTrue(open().getPlaylist(id)?.songs?.single()?.isPersonalUpload() == true)
    }

    @Test
    fun loadsExistingPlaylistsWithoutChangingTheirRows() {
        raw = """
            [{"id":"sp_local_123","title":"Imported","songs":[
                {"videoId":"dQw4w9WgXcQ","title":"Track","artist":"Artist","thumbnailUrl":"https://example.test/art.jpg",
                "durationText":"3:14","artistId":"artist-id","albumId":"album-id","albumName":"Album","isVideo":true},
                {"videoId":"abcdefghijk","title":"Other","artist":"Artist","thumbnailUrl":null,"albumName":"null","isVideo":false}
            ]}]
        """.trimIndent()
        assertEquals(
            LocalPlaylist(
                "sp_local_123",
                "Imported",
                listOf(
                    Song("dQw4w9WgXcQ", "Track", "Artist", "https://example.test/art.jpg", "3:14",
                        artistId = "artist-id", albumId = "album-id", albumName = "Album", isVideo = true),
                    Song("abcdefghijk", "Other", "Artist", null),
                ),
            ),
            open().getPlaylist("local:playlist:sp_local_123"),
        )
    }

    @Test
    fun addsOnlyMissingSongsInOrder() {
        val store = open()
        val list = store.savePlaylist("Playlist", listOf(local))
        assertEquals(1, store.addSongs(list.browseId, listOf(local, online, online)))
        assertEquals(0, store.addSongs(list.id, listOf(online)))
        assertNull(store.addSongs("missing", listOf(online)))
        assertEquals(listOf(local, online), open().getPlaylist(list.id)?.songs)
    }

    @Test
    fun removesOnlyTheRequestedPlaylistSong() {
        val store = open()
        val first = store.savePlaylist("First", listOf(local, online))
        val second = store.savePlaylist("Second", listOf(local))
        store.removeSong(first.browseId, local.videoId)
        val reloaded = open()
        assertEquals(listOf(online), reloaded.getPlaylist(first.id)?.songs)
        assertEquals(listOf(local), reloaded.getPlaylist(second.id)?.songs)
    }

    @Test
    fun renamesWithoutChangingPlaylistIdentityOrContents() {
        val store = open()
        val old = store.savePlaylist("Old", listOf(local))
        store.renamePlaylist(old.browseId, " New ")
        assertEquals(old.copy(title = "New"), open().getPlaylist(old.browseId))
    }

    @Test
    fun deletesOnlyTheRequestedPlaylist() {
        val store = open()
        val first = store.savePlaylist("First", emptyList())
        val second = store.savePlaylist("Second", emptyList())
        store.deletePlaylist(first.browseId)
        assertEquals(listOf(second), open().playlists.value)
    }
}
