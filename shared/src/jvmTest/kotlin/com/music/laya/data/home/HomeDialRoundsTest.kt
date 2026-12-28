package com.music.laya.data.home

import com.music.laya.data.model.PartyCatalogueStatus
import com.music.laya.data.model.ShelfItem
import com.music.laya.data.model.Song
import com.music.laya.data.settings.AppSettings
import com.music.laya.data.settings.AppSettingsHost
import com.russhwolf.settings.MapSettings
import kotlin.test.Test
import kotlin.test.assertEquals

class HomeDialRoundsTest {
    @Test
    fun songCardsCarryTheirCatalogueStatus() {
        val song = Song("oldprivate1", "Track", "Artist", "art")
        for (status in PartyCatalogueStatus.entries + listOf(null)) {
            assertEquals(
                ShelfItem("Track", "Artist", "art", song.videoId, null, partyCatalogueStatus = status),
                song.copy(partyCatalogueStatus = status).toShelfItem(),
            )
        }
    }

    @Test
    fun savedCardsKeepStoredStatusAndTreatUnprovenLegacyYouTubeRowsAsUnverified() {
        val store = MapSettings()
        AppSettings.init(store, AppSettingsHost())
        try {
            val ordinary = ShelfItem("Chart track", "Artist", null, "charttrack1", null)
            val album = ShelfItem("Album", "Artist", "art", null, "MPREalbum")
            val source = ShelfItem("Source track", "Artist", null, "src:catalogue::track", null)
            val cards = PartyCatalogueStatus.entries.map { status ->
                ShelfItem(status.name, "Artist", "art", "oldtrack001", null, partyCatalogueStatus = status)
            } + listOf(album, source)
            HomeDialRounds.save("history", "test", cards)
            AppSettings.init(store, AppSettingsHost())
            assertEquals(cards, HomeDialRounds.saved("history", "test"))

            AppSettings.saveHomeDial("legacy", """{"key":"test","items":[
                {"title":"Chart track","subtitle":"Artist","thumb":null,"video":"charttrack1","browse":null},
                {"title":"Album","subtitle":"Artist","thumb":"art","video":null,"browse":"MPREalbum"},
                {"title":"Source track","subtitle":"Artist","thumb":null,"video":"src:catalogue::track","browse":null}
            ]}""".trimIndent())
            assertEquals(
                listOf(ordinary.copy(partyCatalogueStatus = PartyCatalogueStatus.UNVERIFIED), album, source),
                HomeDialRounds.saved("legacy", "test"),
            )
        } finally {
            AppSettings.init(MapSettings(), AppSettingsHost())
        }
    }
}
