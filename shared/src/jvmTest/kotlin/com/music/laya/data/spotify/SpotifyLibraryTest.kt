package com.music.laya.data.spotify

import com.music.laya.data.LikeState
import com.music.laya.data.canvas.SpotifyToken
import com.music.laya.data.model.LikeStatus
import com.music.laya.data.model.Song
import com.music.laya.data.settings.AppSettings
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class SpotifyLibraryTest {
    private val json = Json { ignoreUnknownKeys = true }

    @Test
    fun coldStartRefreshKeepsWidgetSnapshotFallbackUntilAccountChangesOrDisconnects() = runBlocking {
        val previousAuth = SpotifyLibrary.auth
        val previousCookie = AppSettings.spotifySpdcToken.value
        val previousProfileCache = AppSettings.spotifyProfileCache
        try {
            SpotifyAccount.clear()
            LikeState.resetForTest()
            SpotifyLibrary.auth = null
            AppSettings.spotifySpdcToken.value = "cold-start-account-a"

            SpotifyAccount.refresh(connected = true)
            assertTrue(LikeState.allowsSnapshotFallback("track-1"))

            SpotifyAccount.clear()
            assertFalse(LikeState.allowsSnapshotFallback("track-1"))

            LikeState.resetForTest()
            AppSettings.spotifySpdcToken.value = "cold-start-account-a"
            SpotifyAccount.refresh(connected = true)
            assertTrue(LikeState.allowsSnapshotFallback("track-1"))

            AppSettings.spotifySpdcToken.value = "cold-start-account-b"
            SpotifyAccount.refresh(connected = true)
            assertFalse(LikeState.allowsSnapshotFallback("track-1"))
        } finally {
            SpotifyAccount.clear()
            LikeState.resetForTest()
            SpotifyLibrary.auth = previousAuth
            AppSettings.spotifySpdcToken.value = previousCookie
            AppSettings.spotifyProfileCache = previousProfileCache
            SpotifyToken.invalidate()
        }
    }

    @Test
    fun refreshingAfterADirectAccountSwitchDropsOnlyTheDepartedSpotifyLikes() = runBlocking {
        val previousAuth = SpotifyLibrary.auth
        val previousCookie = AppSettings.spotifySpdcToken.value
        val previousProfileCache = AppSettings.spotifyProfileCache
        try {
            SpotifyLibrary.auth = null
            AppSettings.spotifySpdcToken.value = "like-account-a"
            SpotifyAccount.refresh(connected = true)
            LikeState.updateSpotifyLike(LikeState.beginSpotifyLookup("spotify-only"), true)
            LikeState.seedLiked(setOf("youtube-only"))

            AppSettings.spotifySpdcToken.value = "like-account-b"
            SpotifyAccount.refresh(connected = true)

            assertNull(LikeState.overrides.value["spotify-only"])
            assertEquals(LikeStatus.LIKE, LikeState.overrides.value["youtube-only"])
        } finally {
            SpotifyAccount.clear()
            LikeState.clear()
            SpotifyLibrary.auth = previousAuth
            AppSettings.spotifySpdcToken.value = previousCookie
            AppSettings.spotifyProfileCache = previousProfileCache
            SpotifyToken.invalidate()
        }
    }

    @Test
    fun delayedBulkWritesDoNotRequestCredentialsForTheNewAccount() = runBlocking {
        val previousAuth = SpotifyLibrary.auth
        val previousCookie = AppSettings.spotifySpdcToken.value
        val row = "spotify:track:1234567890123456789012"
        val songs = listOf(Song("catalogue01", "Title", "Artist", null, setVideoId = row))
        try {
            AppSettings.spotifySpdcToken.value = "bulk-write-account-a"
            val account = SpotifyToken.accountIdentity()
            AppSettings.spotifySpdcToken.value = "bulk-write-account-b"
            SpotifyLibrary.auth = SpotifyLibrary.Auth { error("Credentials were requested for the new account") }

            for (playlist in listOf(SpotifyLibrary.LIKED_ID, "playlist")) {
                val add = assertFailsWith<IllegalStateException> { SpotifyAccount.add(playlist, songs, account) }
                val remove = assertFailsWith<IllegalStateException> { SpotifyAccount.remove(playlist, listOf(row), account) }
                assertEquals("The Spotify account changed", add.message)
                assertEquals("The Spotify account changed", remove.message)
            }
        } finally {
            SpotifyLibrary.auth = previousAuth
            AppSettings.spotifySpdcToken.value = previousCookie
            SpotifyToken.invalidate()
        }
    }

    @Test
    fun playlistsIncludeFolderLeaves() {
        val root = json.parseToJsonElement(
            """
            {"data":{"me":{"libraryV3":{"totalCount":1,"items":[
              {"item":{"__typename":"PlaylistResponseWrapper","_uri":"spotify:playlist:abc","data":{
                "__typename":"Playlist","name":"Road","ownerV2":{"data":{"name":"Amit"}},
                "images":{"items":[{"sources":[{"url":"https://i.scdn.co/x"}]}]}
              }}}
            ]}}}}
            """.trimIndent(),
        ).jsonObject
        val (items, total) = parsePlaylistPage(root)
        assertEquals(1, total)
        assertEquals("abc", items.single().id)
        assertEquals("Road", items.single().name)
        assertEquals("Amit", items.single().owner)
        assertEquals("https://i.scdn.co/x", items.single().imageUrl)
    }

    @Test
    fun tracksReadTitleArtistAndDuration() {
        val root = json.parseToJsonElement(
            """
            {"data":{"playlistV2":{"content":{"totalCount":1,"items":[
              {"itemV2":{"data":{
                "name":"Song","uri":"spotify:track:t1",
                "artists":{"items":[{"uri":"spotify:artist:a","profile":{"name":"Artist"}}]},
                "albumOfTrack":{"name":"Album","coverArt":{"sources":[{"url":"https://img"}]}},
                "duration":{"totalMilliseconds":180000}
              }}}
            ]}}}}
            """.trimIndent(),
        ).jsonObject
        val track = parseTrackPage(root).first.single()
        assertEquals("t1", track.id)
        assertEquals("Song", track.title)
        assertEquals("Artist", track.artist)
        assertEquals("Album", track.album)
        assertEquals(180000, track.durationMs)
        assertEquals("https://img", track.imageUrl)
    }

    @Test
    fun playlistIdsComeFromLinksAndUris() {
        val id = "37i9dQZF1DXcBWIGoYBM5M"
        assertEquals(id, SpotifyImporter.extractPlaylistId("https://open.spotify.com/playlist/$id"))
        assertEquals(id, SpotifyImporter.extractPlaylistId("  https://open.spotify.com/playlist/$id?si=abc123  "))
        assertEquals(id, SpotifyImporter.extractPlaylistId("https://open.spotify.com/intl-id/playlist/$id"))
        assertEquals(id, SpotifyImporter.extractPlaylistId("spotify:playlist:$id"))
        assertNull(SpotifyImporter.extractPlaylistId("https://open.spotify.com/album/$id"))
        assertNull(SpotifyImporter.extractPlaylistId("https://notspotify.com/playlist/$id"))
        assertNull(SpotifyImporter.extractPlaylistId("ftp://open.spotify.com/playlist/$id"))
        assertNull(SpotifyImporter.extractPlaylistId("https://open.spotify.com/playlist/short"))
        assertNull(SpotifyImporter.extractPlaylistId(""))
    }
}
