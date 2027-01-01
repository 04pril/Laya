package com.music.laya.data.innertube

import kotlinx.serialization.json.Json
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class LocalizedTrackBylineTest {
    @Test
    fun koreanViewCountsFlagVideosWithoutBecomingArtistCredits() {
        val root = Json.parseToJsonElement(
            """
            [
              {"playlistPanelVideoRenderer":{
                "videoId":"video","title":{"runs":[{"text":"영상"}]},
                "longBylineText":{"runs":[{"text":"가수"},{"text":" • "},{"text":"조회수 123만회"}]}
              }},
              {"playlistPanelVideoRenderer":{
                "videoId":"count","title":{"runs":[{"text":"제목"}]},
                "longBylineText":{"runs":[{"text":"조회수 1.2만회"}]}
              }}
            ]
            """.trimIndent(),
        )
        val (video, countOnly) = InnertubeParser.parseWatchQueue(root)
        assertTrue(video.isVideo)
        assertEquals("가수", video.artist)
        assertTrue(countOnly.isVideo)
        assertEquals("", countOnly.artist)
        assertEquals("", InnertubeParser.parseTrackText(root, "count")?.artist)
    }

    @Test
    fun koreanAlbumLabelIsNotAnArtistAndPreservesTheLinkedRelease() {
        val root = Json.parseToJsonElement(
            """
            {"playlistPanelVideoRenderer":{
              "videoId":"song","title":{"runs":[{"text":"곡"}]},
              "longBylineText":{"runs":[
                {"text":"앨범"},{"text":" • "},{"text":"가수"},{"text":" • "},
                {"text":"음반","navigationEndpoint":{"browseEndpoint":{"browseId":"MPRE-release",
                  "browseEndpointContextSupportedConfigs":{"browseEndpointContextMusicConfig":{"pageType":"MUSIC_PAGE_TYPE_ALBUM"}}
                }}}
              ]}
            }}
            """.trimIndent(),
        )
        val song = InnertubeParser.parseWatchQueue(root).single()
        assertFalse(song.isVideo)
        assertEquals("가수", song.artist)
        assertEquals("음반", song.albumName)
        assertEquals(InnertubeParser.TrackText("곡", "가수", "음반"), InnertubeParser.parseTrackText(root, "song"))
        assertEquals("가수", InnertubeParser.artistFromSubtitle("앨범 • 조회수 123만회 • 가수"))
    }
}
