package com.music.laya.data.innertube

import com.russhwolf.settings.MapSettings
import com.russhwolf.settings.Settings
import com.music.laya.data.model.PartyCatalogueStatus
import com.music.laya.data.model.Song
import com.music.laya.playback.PartySyncLogic
import kotlinx.coroutines.job
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class UploadedTracksTest {

    @AfterTest
    fun reset() {
        UploadedTracks.clear()
        UploadedTracks.forget("up1")
        UploadedTracks.forget("up2")
        UploadedTracks.forget("pub2")
        UploadedTracks.forget("publicProof")
    }

    /** One library-style track row; [extra] is spliced in as the row's own extra JSON members. */
    private fun row(videoId: String, extra: String = "", musicVideoType: String? = null): String {
        val config = musicVideoType?.let {
            """,
            "watchEndpointMusicSupportedConfigs": {
                "watchEndpointMusicConfig": { "musicVideoType": "$it" }
            }"""
        }.orEmpty()
        return """
        {
          "musicResponsiveListItemRenderer": {
            "playlistItemData": { "videoId": "$videoId" },
            "overlay": {
              "musicItemThumbnailOverlayRenderer": {
                "content": {
                  "musicPlayButtonRenderer": {
                    "playNavigationEndpoint": {
                      "watchEndpoint": { "videoId": "$videoId"$config }
                    }
                  }
                }
              }
            },
            "flexColumns": [
              { "musicResponsiveListItemFlexColumnRenderer": { "text": { "runs": [ { "text": "A title" } ] } } },
              { "musicResponsiveListItemFlexColumnRenderer": { "text": { "runs": [ { "text": "An artist" } ] } } }
            ]$extra
          }
        }"""
    }

    private fun parse(vararg rows: String) =
        InnertubeParser.collectSongsDeep(Json.parseToJsonElement("""{ "contents": [ ${rows.joinToString(",")} ] }"""))

    @Test
    fun registry_remembersAndForgets() {
        assertFalse(UploadedTracks.contains("abc"))
        UploadedTracks.mark("abc")
        assertTrue(UploadedTracks.contains("abc"))
        UploadedTracks.clear()
        assertFalse(UploadedTracks.contains("abc"))
    }

    @Test
    fun registry_ignoresBlankIds() {
        UploadedTracks.mark("")
        assertFalse(UploadedTracks.contains(""))
    }

    @Test
    fun confirmedIdsSurviveBothAnAccountSwitchAndRestartWithoutBecomingResolverHints() = runBlocking {
        val store = MapSettings()
        val registry = UploadRegistry(this).also { it.install(store) }
        registry.mark("confirmed")
        registry.confirm("confirmed")
        registry.mark("guess")
        registry.clear()
        assertTrue(registry.isKnown("confirmed"))
        assertFalse(registry.contains("confirmed"))
        assertFalse(registry.isKnown("guess"))
        coroutineContext.job.children.toList().joinAll()
        val reopened = UploadRegistry(this).also { it.install(store) }
        assertTrue(reopened.isKnown("confirmed"))
        assertFalse(reopened.contains("confirmed"))
        assertFalse(reopened.isKnown("guess"))
    }

    @Test
    fun undoingAHintPreservesEvidenceLearnedWhileItWasActive() = runBlocking {
        val store = MapSettings()
        val registry = UploadRegistry(this).also { it.install(store) }
        registry.mark("guess")
        registry.mark("confirmed")
        registry.mark("public")
        registry.confirm("confirmed")
        registry.noteCatalogueEvidence("public")

        registry.forgetHint("guess")
        registry.forgetHint("confirmed")
        registry.forgetHint("public")

        assertFalse(registry.isKnown("guess"))
        assertFalse(registry.contains("confirmed"))
        assertTrue(registry.isConfirmed("confirmed"))
        assertFalse(registry.isKnown("public"))
        assertTrue(registry.hasCatalogueEvidence("public"))

        coroutineContext.job.children.toList().joinAll()
        val reopened = UploadRegistry(this).also { it.install(store) }
        assertTrue(reopened.isConfirmed("confirmed"))
        assertFalse(reopened.isKnown("guess"))
    }

    @Test
    fun writesAreBatchedAndOnlyTheNewestIdsFit() = runBlocking {
        val disk = MapSettings()
        var writes = 0
        val store = object : Settings by disk {
            override fun putString(key: String, value: String) {
                writes++
                disk.putString(key, value)
            }
        }
        val registry = UploadRegistry(this, limit = 2).also { it.install(store) }
        listOf("first", "second", "third").forEach(registry::confirm)
        coroutineContext.job.children.toList().joinAll()
        assertEquals(1, writes)
        val reopened = UploadRegistry(this, limit = 2).also { it.install(store) }
        assertFalse(reopened.isKnown("first"))
        assertTrue(reopened.isKnown("second"))
        assertTrue(reopened.isKnown("third"))
    }

    @Test
    fun forgetRemovesAStoredIdEvenWithAnotherWritePending() = runBlocking {
        val store = MapSettings()
        val registry = UploadRegistry(this).also { it.install(store) }
        registry.confirm("refuted")
        coroutineContext.job.children.toList().joinAll()
        registry.confirm("other")
        registry.forget("refuted")
        coroutineContext.job.children.toList().joinAll()
        val reopened = UploadRegistry(this).also { it.install(store) }
        assertFalse(reopened.isKnown("refuted"))
        assertTrue(reopened.isKnown("other"))
    }

    @Test
    fun deleteMenuMarksRowAsUpload() {
        val menu = """,
            "menu": { "menuRenderer": { "items": [ { "menuNavigationItemRenderer": {
              "navigationEndpoint": { "confirmDialogEndpoint": { "content": { "confirmDialogRenderer": {
                "confirmButton": { "buttonRenderer": { "command": {
                  "musicDeletePrivatelyOwnedEntityCommand": { "entityId": "e1" } } } } } } } } } } ] } }"""
        val songs = parse(row("up1", menu), row("pub1"))

        assertEquals(2, songs.size)
        assertTrue(UploadedTracks.contains("up1"))
        assertFalse(UploadedTracks.contains("pub1"))
    }

    @Test
    fun privatelyOwnedVideoTypeMarksRowAsUpload() {
        parse(
            row("up2", musicVideoType = "MUSIC_VIDEO_TYPE_PRIVATELY_OWNED_TRACK"),
            row("pub2", musicVideoType = "MUSIC_VIDEO_TYPE_ATV"),
        )

        assertTrue(UploadedTracks.contains("up2"))
        assertFalse(UploadedTracks.contains("pub2"))
    }

    @Test
    fun ordinaryRowIsNotMarked() {
        val songs = parse(row("plain"))

        assertEquals(listOf("plain"), songs.map { it.videoId })
        assertFalse(UploadedTracks.contains("plain"))
    }

    @Test
    fun publicEndpointReleasesAnExistingUnverifiedRowOnlyForItsOwnVideo() {
        val id = "publicProof"
        val cached = Song(id, "Cached title", "Artist", null, partyCatalogueStatus = PartyCatalogueStatus.UNVERIFIED)
        assertFalse(PartySyncLogic.isShareable(cached))
        parse(row(id, musicVideoType = "MUSIC_VIDEO_TYPE_ATV").replace("\"watchEndpoint\": { \"videoId\": \"$id\"", "\"watchEndpoint\": { \"videoId\": \"otherProof1\""))
        assertFalse(PartySyncLogic.isShareable(cached))
        parse(row(id, musicVideoType = "MUSIC_VIDEO_TYPE_ATV"))
        assertTrue(PartySyncLogic.isShareable(cached))
        assertFalse(UploadedTracks.contains(id))
    }
}
