package com.music.laya.data.spotify

import com.music.laya.data.innertube.UploadedTracks
import com.music.laya.data.model.isPersonalUpload
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class SpotifyAccountParseTest {
    private fun parse(text: String) = Json.parseToJsonElement(text).jsonObject

    @Test fun profileTakesIdFromUriAndLargestAvatar() {
        val p = parseProfile(parse("""{"data":{"me":{"profile":{"uri":"spotify:user:abc","name":"Rex","username":"abc",
            "avatar":{"sources":[{"url":"s","width":64},{"url":"L","width":300}]}}}}}"""))!!
        assertEquals("abc", p.id); assertEquals("Rex", p.displayName); assertEquals("L", p.imageUrl)
        assertEquals(null, parseProfile(parse("""{"data":{"me":{"profile":{"uri":"spotify:user:x","name":"","avatar":null}}}}"""))!!.imageUrl)
    }

    @Test fun cachedProfileRoundTripsAllFields() {
        val profile = SpotifyProfile("abc", "Rex", "https://example.com/avatar.jpg", "KR")
        val serializer = SpotifyProfile.serializer()
        val cached = Json.encodeToString(serializer, profile)
        assertEquals(profile, Json.decodeFromString(serializer, cached))
        assertEquals(
            SpotifyProfile("abc", "Rex", null),
            Json.decodeFromString(serializer, """{"id":"abc","displayName":"Rex","imageUrl":null}"""),
        )
    }

    @Test fun countryAndSaved() {
        assertEquals("IN", parseCountry(parse("""{"data":{"me":{"account":{"country":"in"}}}}""")))
        assertEquals(true, parseSaved(parse("""{"data":{"lookup":[{"__typename":"Track","data":{"saved":true}}]}}""")))
        assertEquals(null, parseSaved(parse("""{"data":{}}""")))
    }

    @Test fun searchReadsTracks() {
        val songs = parseSearchTracks(parse("""{"data":{"searchV2":{"tracksV2":{"items":[{"item":{"data":{
            "uri":"spotify:track:t1","name":"Song","artists":{"items":[{"profile":{"name":"A"}},{"profile":{"name":"B"}}]},
            "albumOfTrack":{"name":"Al","coverArt":{"sources":[{"url":"https://example.com/cover.jpg"}]}},
            "duration":{"totalMilliseconds":185000}}}}]}}}}"""))
        assertEquals("t1", songs!!.single().videoId); assertEquals("A, B", songs.single().artist); assertEquals("3:05", songs.single().durationText)
        assertEquals("https://example.com/cover.jpg", songs.single().thumbnailUrl)
    }

    @Test fun searchTellsNoResultsFromNoAnswer() {
        assertEquals(emptyList<com.music.laya.data.model.Song>(), parseSearchTracks(parse("""{"data":{"searchV2":{"tracksV2":{"items":[]}}}}""")))
        assertNull(parseSearchTracks(parse("""{"data":null,"errors":[{"message":"x"}]}""")))
        assertNull(parseSearchTracks(parse("""{"data":{"searchV2":{"tracksV2":{"items":null}}}}""")))
    }

    @Test fun webApiSearchReadsTrackCover() {
        val songs = parseWebApiSearchTracks(parse("""{"tracks":{"items":[{"id":"t1","name":"Song","duration_ms":185000,
            "artists":[{"name":"A"},{"name":"B"}],"album":{"name":"Al","images":[{"url":"https://example.com/cover.jpg"}]}}]}}"""))
        val song = songs!!.single()
        assertEquals("t1", song.videoId)
        assertEquals("A, B", song.artist)
        assertEquals("3:05", song.durationText)
        assertEquals("https://example.com/cover.jpg", song.thumbnailUrl)
    }

    @Test fun webApiSearchTellsNoResultsFromNoAnswer() {
        assertEquals(emptyList<com.music.laya.data.model.Song>(), parseWebApiSearchTracks(parse("""{"tracks":{"items":[]}}""")))
        assertNull(parseWebApiSearchTracks(parse("""{"error":{"status":429,"message":"Too many requests"}}""")))
    }

    @Test fun publicPlaylistKeysAreNotTrackUris() {
        val playlistId = "37i9dQZF1DXcBWIGoYBM5M"
        assertNull(SpotifyTrack("$playlistId-3", "Song", "A", null, 0, null).rowId)
        assertNull(spotifyTrackIdOfRow("spotify:track:$playlistId-3"))
        assertNull(spotifyRowId("t1"))
        val real = "4cOdK2wGLETKBW3PvgPWqT"
        assertEquals("spotify:track:$real#u2", SpotifyTrack(real, "Song", "A", null, 0, null, uid = "u2").rowId)
        assertEquals(real, spotifyTrackIdOfRow("spotify:track:$real#u2"))
        assertEquals(real, spotifyTrackIdOfRow("spotify:track:$real"))
    }

    @Test fun playlistEntryUidIsRead() {
        val (tracks, _, _) = parseTrackPage(parse("""{"data":{"playlistV2":{"content":{"totalCount":2,"items":[
            {"uid":"a1","itemV2":{"data":{"uri":"spotify:track:4cOdK2wGLETKBW3PvgPWqT","name":"Song"}}},
            {"uid":"b2","itemV2":{"data":{"uri":"spotify:track:4cOdK2wGLETKBW3PvgPWqT","name":"Song"}}}]}}}}"""))
        assertEquals(listOf("a1", "b2"), tracks.map { it.uid })
    }

    @Test fun removalPicksOnlyTheNamedCopy() {
        val uri = "spotify:track:4cOdK2wGLETKBW3PvgPWqT"
        // itemId 0x0102 as proto3 JSON's base64.
        val items = listOf(
            parse("""{"uri":"spotify:track:other00000000000000000"}"""),
            parse("""{"uri":"$uri","attributes":{"itemId":"AAA="}}"""),
            parse("""{"uri":"$uri","attributes":{"itemId":"AQI="}}"""),
        )
        assertEquals(2, spotifyEntryIndex(items, uri, "0102"))
        assertNull(spotifyEntryIndex(items, uri, null))
        assertNull(spotifyEntryIndex(items, uri, "ffff"))
        assertEquals(1, spotifyEntryIndex(items.take(2), uri, null))
        assertNull(spotifyEntryIndex(listOf(items[0], items[2]), uri, "ffff"))
    }

    @Test fun watchEntryTellsAnUploadFromAPublicTrack() {
        fun row(id: String, type: String, menu: String = "") = """{"playlistPanelVideoRenderer":{"videoId":"$id",
            "title":{"runs":[{"text":"Demo"}]},"longBylineText":{"runs":[{"text":"Me"}]},
            "navigationEndpoint":{"watchEndpoint":{"watchEndpointMusicSupportedConfigs":{"watchEndpointMusicConfig":{
            "musicVideoType":"MUSIC_VIDEO_TYPE_$type"}}}},"menu":{"menuRenderer":{"items":[$menu]}}}}"""
        val delete = """{"menuServiceItemRenderer":{"serviceEndpoint":{"musicDeletePrivatelyOwnedEntityCommand":{"entityId":"e"}}}}"""
        val page = watchPage(row("public00001", "ATV"), row("upload00001", "PRIVATELY_OWNED_TRACK"), row("upload00002", "ATV", delete))

        try {
            assertTrue(watchEntry(page, "upload00001")!!.isPersonalUpload())
            assertTrue(watchEntry(page, "upload00002")!!.isPersonalUpload())
            val public = watchEntry(page, "public00001")!!
            assertFalse(public.isPersonalUpload())
            assertEquals("Demo", public.title)
        } finally {
            UploadedTracks.forget("upload00001")
            UploadedTracks.forget("upload00002")
            UploadedTracks.forget("public00001")
        }
    }

    @Test fun watchEntryTellsNoEntryFromNoAnswer() {
        assertNull(watchEntry(watchPage(), "upload00001"))
        for (answer in listOf("{}", """{"contents":{}}""", """{"contents":{"someNewRenderer":{}}}""")) {
            assertTrue(runCatching { watchEntry(parse(answer), "public00001") }.isFailure, answer)
        }
    }

    private fun watchPage(vararg rows: String) = parse(
        """{"contents":{"singleColumnMusicWatchNextResultsRenderer":{"tabs":[{"playlistPanelRenderer":{"contents":[${rows.joinToString()}]}}]}}}""",
    )

    @Test fun hashesReadQueriesAndMutations() {
        val h = "a".repeat(64); val m = "b".repeat(64)
        assertEquals(mapOf("home" to h, "addToLibrary" to m),
            WebPlayerHashes.parse("""x=new P.l("home","query","$h",null),y=new P.l("addToLibrary","mutation","$m",null)"""))
    }
}
