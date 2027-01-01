package com.music.laya.data.settings

import com.music.laya.data.model.BrowseType
import com.music.laya.data.model.DetailPage
import com.music.laya.data.model.HomeShelf
import com.music.laya.data.model.UiState
import com.russhwolf.settings.MapSettings
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class HomeLayoutTest {
    private val playlist = HomePlaylist("VLPLfav", "Favorites", null, "Playlist")
    private val feed = listOf("Quick picks", "Recents", "나를 위한 추천", "Artists on the rise")
        .map { HomeShelf(it, emptyList()) }

    @Test
    fun putsMyPlaylistFirstBelowRecentsByDefaultAndHidesItWhenEmpty() {
        val id = HomeSection.MY_PLAYLIST.id
        val layout = HomeLayout(order = listOf("QUICK_PICKS"))
        assertEquals(id, layout.editorOrder(feed).first())
        assertFalse(layout.isVisible(id, "account:main"))
        assertEquals(listOf("Recents", "Quick picks", "나를 위한 추천", "Artists on the rise"),
            layout.applyTo(feed, "account:main").map { it.title })
        val filled = layout.copy(playlistsByProfile = mapOf("account:main" to listOf(playlist)))
        assertTrue(filled.isVisible(id, "account:main"))
        assertEquals(listOf("Recents", "My Playlist", "Quick picks", "나를 위한 추천", "Artists on the rise"),
            filled.applyTo(feed, "account:main").map { it.title })
        assertEquals("My Playlist", filled.applyTo(feed.filterNot { it.title == "Recents" }, "account:main").first().title)
    }

    @Test
    fun keepsRecentsFixedAndMovesTheCustomShelfWithRecommendations() {
        val layout = HomeLayout(
            order = listOf("FOR_YOU", "MY_PLAYLIST", "QUICK_PICKS"),
            hidden = setOf("QUICK_PICKS"),
            playlistsByProfile = mapOf("account:main" to listOf(playlist)),
        )
        val visible = layout.applyTo(feed, "account:main")
        assertEquals(listOf("Recents", "나를 위한 추천", "My Playlist", "Artists on the rise"), visible.map { it.title })
        assertEquals("VLPLfav", visible[2].items.single().browseId)
        assertFalse("RECENTS" in layout.editorOrder(feed))
        assertEquals(listOf("Recents", "나를 위한 추천", "Artists on the rise"),
            layout.applyTo(feed, "account:other").map { it.title })
        assertEquals(listOf("Recents", "나를 위한 추천", "Artists on the rise"),
            layout.copy(hidden = layout.hidden + "MY_PLAYLIST").applyTo(feed, "account:main").map { it.title })
    }

    @Test
    fun hidesRecentsOnRequestAndRestoresItAtTheTop() {
        val layout = HomeLayout(order = listOf("FOR_YOU", "QUICK_PICKS"))
        assertEquals(listOf("Recents", "나를 위한 추천", "Quick picks", "Artists on the rise"),
            layout.applyTo(feed, null).map { it.title })

        val hidden = layout.copy(hidden = setOf("RECENTS"))
        assertFalse(hidden.isVisible("RECENTS", null))
        assertEquals(listOf("나를 위한 추천", "Quick picks", "Artists on the rise"),
            hidden.applyTo(feed, null).map { it.title })
        assertFalse("RECENTS" in hidden.editorOrder(feed))

        val shown = hidden.copy(hidden = emptySet())
        assertEquals("Recents", shown.applyTo(feed, null).first().title)
    }

    @Test
    fun recentsHiddenFlagPersistsAndOlderLayoutsKeepRecentsVisible() {
        val settings = MapSettings()
        try {
            settings.putString("home_layout_v1", """{"order":["QUICK_PICKS"],"hidden":["FOR_YOU"]}""")
            HomeLayoutPreferences.install(settings)
            HomeLayoutPreferences.reload()
            val legacy = HomeLayoutPreferences.layout.value
            assertTrue(legacy.isVisible("RECENTS", null))
            assertEquals(listOf("Recents", "Quick picks", "Artists on the rise"), legacy.applyTo(feed, null).map { it.title })

            HomeLayoutPreferences.setVisible("RECENTS", false)
            HomeLayoutPreferences.install(MapSettings())
            HomeLayoutPreferences.reload()
            HomeLayoutPreferences.install(settings)
            HomeLayoutPreferences.reload()
            assertEquals(listOf("Quick picks", "Artists on the rise"),
                HomeLayoutPreferences.layout.value.applyTo(feed, null).map { it.title })
        } finally {
            HomeLayoutPreferences.install(MapSettings())
            HomeLayoutPreferences.reload()
        }
    }

    @Test
    fun usesTheSameKeysAcrossEnglishAndKorean() {
        val pairs = listOf(
            "RecentLY played" to "최근 재생",
            "Albums & singles" to "앨범 및 싱글",
            "Trending" to "인기",
            "Trending songs for you" to "나만을 위한 인기 급상승 곡",
            "Today's discoveries" to "오늘의 발견",
            "Mixed for you" to "맞춤 믹스",
        )
        for ((english, korean) in pairs) {
            val englishKey = HomeSection.idFor(HomeShelf(english, emptyList()))
            val koreanKey = HomeSection.idFor(HomeShelf(korean, emptyList()))
            assertFalse(englishKey.startsWith("feed:"))
            assertEquals(englishKey, koreanKey)
        }
    }

    @Test
    fun restoresLayoutAndResetsSectionEditsWithoutDeletingPlaylists() {
        val settings = MapSettings()
        try {
            HomeLayoutPreferences.install(settings)
            HomeLayoutPreferences.reload()
            HomeLayoutPreferences.setPlaylists("account:main", listOf(playlist))
            HomeLayoutPreferences.setOrder(listOf("MY_PLAYLIST", "FOR_YOU"))
            HomeLayoutPreferences.setVisible("QUICK_PICKS", false)
            val saved = HomeLayoutPreferences.layout.value

            HomeLayoutPreferences.install(MapSettings())
            HomeLayoutPreferences.reload()
            assertEquals(HomeLayout(), HomeLayoutPreferences.layout.value)
            HomeLayoutPreferences.install(settings)
            HomeLayoutPreferences.reload()
            assertEquals(saved, HomeLayoutPreferences.layout.value)
            HomeLayoutPreferences.resetSections()
            assertEquals(HomeLayout(playlistsByProfile = saved.playlistsByProfile), HomeLayoutPreferences.layout.value)
        } finally {
            HomeLayoutPreferences.install(MapSettings())
            HomeLayoutPreferences.reload()
        }
    }

    @Test
    fun acceptsYouTubePlaylistLinksAndRejectsLookalikesAndRadioMixes() {
        assertEquals("VLPLabc_123", HomePlaylist.youtubeBrowseId("https://music.youtube.com/playlist?list=PLabc_123&si=share"))
        assertEquals("VLPLabc_123", HomePlaylist.youtubeBrowseId("https://youtu.be/aVideoId?list=PLabc_123"))
        assertNull(HomePlaylist.youtubeBrowseId("https://youtube.com.example.net/playlist?list=PLabc_123"))
        assertNull(HomePlaylist.youtubeBrowseId("https://music.youtube.com/watch?v=aVideoId&list=RDabc"))
        assertNull(HomePlaylist.youtubeBrowseId("https://www.youtube.com/playlist?list=OLAK5uy_example"))
        assertNull(HomePlaylist.youtubeBrowseId("https://www.youtube.com/playlist?list=WL"))
        assertNull(HomePlaylist.youtubeBrowseId("https://music.youtube.com/watch?v=aVideoId"))
    }

    @Test
    fun detailPinsKeepTheOriginalRouteAndCardMetadata() {
        for (id in listOf("VLPLfav", "youtube:playlist:PLfav", "spotify:playlist:37i9dQZF1DXcBWIGoYBM5M")) {
            val page = detail(id)
            val pin = HomePlaylist.fromDetail(page)
            assertEquals(HomePlaylist(id, "Favorites", "cover.jpg", "Collection"), pin)
            assertEquals(id, pin?.asCard()?.browseId)
        }
    }

    @Test
    fun excludesNonPlaylistPagesAndUnsupportedOrSyntheticPlaylistIds() {
        for (type in listOf(BrowseType.ALBUM, BrowseType.ARTIST, BrowseType.OTHER)) {
            assertNull(HomePlaylist.fromDetail(detail("VLPLfav").copy(type = type)), type.name)
        }
        for (id in listOf(
            "", "PLfav", "VL", "VLx", "VLPL/abc", "youtube:playlist:", "youtube:playlist:PL fav",
            "MPREb_example", "ytalbum:OLAK5uy_example", "VLOLAK5uy_example", "VLMPREb_example",
            "VLRDAMVMexample", "youtube:playlist:RDexample",
            "VLLM", "VLLL", "VLWL", "VLSEexample", "youtube:likes", "youtube:playlists", "youtube:playlist:LL",
            "spotify:playlist:liked", "spotify:playlist:", "spotify:playlist:short",
            "spotify:playlist:37i9dQZF1DXcBWIGoYBM5M?si=share", "spotify:folder:37i9dQZF1DXcBWIGoYBM5M",
            "local:playlist:one", "local:folder:one",
        )) {
            assertNull(HomePlaylist.fromDetail(detail(id)), id)
        }
    }

    @Test
    fun pickerAndDetailIdentifyTheSameYouTubePlaylistWithoutChangingRoutes() {
        val picker = requireNotNull(HomePlaylist.fromCard(playlist.asCard()))
        val detail = requireNotNull(HomePlaylist.fromDetail(detail("youtube:playlist:PLfav")))
        assertTrue(picker.matches(detail.id))
        assertTrue(detail.matches(picker.id))
        assertTrue(detail.matches(detail.id))
        assertFalse(detail.matches("VLPLother"))
        assertFalse(detail.matches("VLPLFAV"))
        assertFalse(detail.matches("spotify:playlist:PLfav"))
        assertNull(HomePlaylist.fromCard(playlist.copy(id = "VLRDexample").asCard()))
    }

    @Test
    fun togglePersistsOneProfileWithoutRevealingTheHiddenShelf() {
        val settings = MapSettings()
        try {
            HomeLayoutPreferences.install(settings)
            HomeLayoutPreferences.reload()
            val shelf = HomeSection.MY_PLAYLIST.id
            val profile = "account:main"
            val otherProfile = "account:brand"
            val regular = requireNotNull(HomePlaylist.fromDetail(detail("youtube:playlist:PLfav")))
            HomeLayoutPreferences.setOrder(listOf("FOR_YOU", shelf))
            HomeLayoutPreferences.setVisible(shelf, false)
            HomeLayoutPreferences.setPlaylists(otherProfile, listOf(playlist))
            HomeLayoutPreferences.setPlaylists(null, listOf(playlist))

            assertTrue(HomeLayoutPreferences.togglePlaylist(profile, regular))
            HomeLayoutPreferences.reload()
            val added = HomeLayoutPreferences.layout.value
            assertEquals(listOf("FOR_YOU", shelf), added.order)
            assertEquals(listOf(regular), added.playlists(profile))
            assertFalse(added.isVisible(shelf, profile))

            HomeLayoutPreferences.setPlaylists(profile, listOf(regular, playlist))
            assertEquals(added, HomeLayoutPreferences.layout.value)

            assertFalse(HomeLayoutPreferences.togglePlaylist(profile, playlist))
            HomeLayoutPreferences.reload()
            assertEquals(added.copy(playlistsByProfile = mapOf(otherProfile to listOf(playlist), "guest" to listOf(playlist))),
                HomeLayoutPreferences.layout.value)

            assertFalse(HomeLayoutPreferences.togglePlaylist(null, regular))
            assertEquals(listOf(playlist), HomeLayoutPreferences.layout.value.playlists(otherProfile))
            assertTrue(HomeLayoutPreferences.layout.value.playlists(null).isEmpty())
        } finally {
            HomeLayoutPreferences.install(MapSettings())
            HomeLayoutPreferences.reload()
        }
    }

    private fun detail(id: String) = DetailPage(
        browseId = id,
        title = "Favorites",
        subtitle = "Collection",
        thumbnailUrl = "cover.jpg",
        songs = UiState.Loading,
        type = BrowseType.PLAYLIST,
    )
}
