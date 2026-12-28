package com.music.laya.data.stats

import com.music.laya.data.model.PartyCatalogueStatus
import com.music.laya.data.model.Song
import java.nio.file.Files
import kotlinx.coroutines.runBlocking
import okio.Path.Companion.toPath
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class ListeningStatsResetTest {
    @Test
    fun replayRestoresCatalogueStatusAndKeepsPrivateEvidenceAcrossMonths() = runBlocking {
        val directory = Files.createTempDirectory("listening-replay")
        val currentMonth = CivilMonth.of(CivilDate.today())
        try {
            Files.writeString(directory.resolve("2020-01.json"), """
                {"month":"2020-01","tracks":[
                    {"id":"oldprivate1","ms":1000,"plays":1,"partyCatalogueStatus":"PRIVATE"},
                    {"id":"newprivate1","ms":1000,"plays":1,"partyCatalogueStatus":"PUBLIC"},
                    {"id":"oldpublic01","ms":1000,"plays":1}
                ]}
            """.trimIndent())
            Files.writeString(directory.resolve("$currentMonth.json"), """
                {"month":"$currentMonth","tracks":[
                    {"id":"oldprivate1","ms":2000,"plays":1,"partyCatalogueStatus":"PUBLIC"},
                    {"id":"newprivate1","ms":2000,"plays":1,"partyCatalogueStatus":"PRIVATE"},
                    {"id":"oldpublic01","ms":2000,"plays":1,"partyCatalogueStatus":"PUBLIC"},
                    {"id":"oldunknown1","ms":2000,"plays":1},
                    {"id":"src:catalogue::track","ms":2000,"plays":1}
                ]}
            """.trimIndent())
            ListeningStats.init(directory.toString().toPath())

            val expected = mapOf(
                "oldprivate1" to PartyCatalogueStatus.PRIVATE,
                "newprivate1" to PartyCatalogueStatus.PRIVATE,
                "oldpublic01" to PartyCatalogueStatus.PUBLIC,
                "oldunknown1" to PartyCatalogueStatus.UNVERIFIED,
                "src:catalogue::track" to null,
            )
            val allTime = ListeningStats.summary(ReplayPeriod.ALL_TIME).songs
            assertEquals(expected, allTime.associate { it.song.videoId to it.song.partyCatalogueStatus })
            val week = ListeningStats.summary(ReplayPeriod.THIS_WEEK).songs
            assertEquals(expected + ("oldprivate1" to PartyCatalogueStatus.PUBLIC),
                week.associate { it.song.videoId to it.song.partyCatalogueStatus })
        } finally {
            ListeningStats.reset()
            Files.deleteIfExists(directory)
        }
    }

    @Test
    fun clearsDiskAndPendingWritesThenRecordsNewListening() = runBlocking {
        val directory = Files.createTempDirectory("listening-reset")
        ListeningStats.init(directory.toString().toPath())
        try {
            val old = Song("before-reset", "Before", "Artist", null)
            ListeningStats.record(old, 60_000, countsAsPlay = true)
            assertEquals(listOf(old.videoId), ListeningStats.summary(ReplayPeriod.ALL_TIME).songs.map { it.song.videoId })
            ListeningStats.record(old, 30_000, countsAsPlay = true)
            ListeningStats.flush()

            ListeningStats.reset()

            assertTrue(ListeningStats.months().isEmpty())
            assertTrue(ListeningStats.summary(ReplayPeriod.ALL_TIME).isEmpty)
            val fresh = Song("after-reset", "After", "Artist", null)
            ListeningStats.record(fresh, 60_000, countsAsPlay = true)
            assertEquals(listOf(fresh.videoId), ListeningStats.summary(ReplayPeriod.ALL_TIME).songs.map { it.song.videoId })
            assertEquals(listOf(fresh.videoId), ListeningStats.exportAll().flatMap { it.tracks }.map { it.id })
        } finally {
            ListeningStats.reset()
            Files.deleteIfExists(directory)
        }
    }
}
