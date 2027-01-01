package com.music.laya

import com.music.laya.data.model.EntityType
import com.music.laya.data.model.PartyCatalogueStatus
import com.music.laya.data.model.PRIVATELY_OWNED_TRACK
import com.music.laya.data.model.SearchHistoryEntity
import com.music.laya.data.model.Song
import com.music.laya.data.model.toSearchHistoryEntity
import com.music.laya.data.model.toSong
import com.music.laya.playback.PartySyncLogic
import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SearchHistoryTrackMappingTest {

    @Test
    fun `legacy YouTube history without catalogue proof is not shareable`() {
        val entity = Json.decodeFromString<SearchHistoryEntity>(
            """{"id":"histLegacy1","title":"Legacy Song","subtitle":"Artist","artworkUrl":null,"entityType":"TRACK"}""",
        )

        assertFalse(PartySyncLogic.isShareable(requireNotNull(entity.toSong())))
    }

    @Test
    fun `public catalogue proof survives history serialization`() {
        val song = Song(
            videoId = "histPublic1",
            title = "Public Song",
            artist = "Artist",
            thumbnailUrl = null,
            partyCatalogueStatus = PartyCatalogueStatus.PUBLIC,
        )

        val stored = Json.encodeToString(song.toSearchHistoryEntity())
        val restored = requireNotNull(Json.decodeFromString<SearchHistoryEntity>(stored).toSong())

        assertTrue(PartySyncLogic.isShareable(restored))
    }

    @Test
    fun `upload marker survives history serialization as private proof`() {
        val song = Song(
            videoId = "histUpload1",
            title = "Upload",
            artist = "Artist",
            thumbnailUrl = null,
            videoType = PRIVATELY_OWNED_TRACK,
        )

        val stored = Json.encodeToString(song.toSearchHistoryEntity())
        val restored = requireNotNull(Json.decodeFromString<SearchHistoryEntity>(stored).toSong())

        assertEquals(PartyCatalogueStatus.PRIVATE, restored.partyCatalogueStatus)
    }

    @Test
    fun `track entity converts to Song with matching fields`() {
        val entity = SearchHistoryEntity(
            id = "vid_123",
            title = "Test Song",
            subtitle = "Test Artist",
            artworkUrl = "https://example.com/art.jpg",
            entityType = EntityType.TRACK,
        )

        val song = entity.toSong()

        assertNotNull(song)
        assertEquals("vid_123", song!!.videoId)
        assertEquals("Test Song", song.title)
        assertEquals("Test Artist", song.artist)
        assertEquals("https://example.com/art.jpg", song.thumbnailUrl)
    }

    @Test
    fun `non-track entities return null song`() {
        val album = SearchHistoryEntity(
            id = "album_123",
            title = "Test Album",
            subtitle = "Test Artist",
            artworkUrl = "https://example.com/album.jpg",
            entityType = EntityType.ALBUM,
        )
        val artist = album.copy(entityType = EntityType.ARTIST)
        val playlist = album.copy(entityType = EntityType.PLAYLIST)

        assertNull(album.toSong())
        assertNull(artist.toSong())
        assertNull(playlist.toSong())
    }

    @Test
    fun `raw query entries return null song`() {
        val query = SearchHistoryEntity(
            id = "q:some search",
            title = "some search",
            subtitle = "",
            artworkUrl = null,
            entityType = EntityType.TRACK,
        )

        assertNull(query.toSong())
    }
}
