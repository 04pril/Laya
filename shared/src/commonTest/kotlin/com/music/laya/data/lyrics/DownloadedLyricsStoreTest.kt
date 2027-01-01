package com.music.laya.data.lyrics

import okio.ByteString.Companion.encodeUtf8
import okio.FileSystem
import okio.Path
import kotlin.random.Random
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class DownloadedLyricsStoreTest {
    private val fs = FileSystem.SYSTEM
    private lateinit var dir: Path

    private val rich = listOf(
        LyricLine(
            timeMs = 1_000,
            text = "Golden hour",
            words = listOf(
                LyricWord(1_000, 1_600, "Golden", listOf(LyricSyllable(1_000, 1_300, 0, 3), LyricSyllable(1_300, 1_600, 3, 6))),
                LyricWord(1_700, 2_400, "hour"),
            ),
            sungUntilMs = 2_500,
            background = LyricLine(2_000, "(ooh)", words = listOf(LyricWord(2_000, 2_800, "(ooh)")), sungUntilMs = 2_800),
            alignment = LyricAlignment.End,
            annotations = listOf("골든 아워", "황금빛 시간"),
        ),
        LyricLine(3_000, ""),
        LyricLine(4_000, "Next line"),
    )

    @BeforeTest
    fun setUp() {
        dir = FileSystem.SYSTEM_TEMPORARY_DIRECTORY / "downloaded-lyrics-${Random.nextLong().toULong()}"
        DownloadedLyricsStore.init(dir, fs)
    }

    @AfterTest
    fun tearDown() {
        fs.deleteRecursively(dir, mustExist = false)
    }

    private fun fileFor(videoId: String) = dir / "${videoId.encodeUtf8().sha256().hex()}.json"

    @Test
    fun richLyricsRoundTripLosslessly() {
        val snapshot = DownloadedLyricsStore.snapshotFor("song", false, LyricsSource.LRC_RED, rich, alsongId = "12345")
        assertNotNull(snapshot.offsetKey)
        assertTrue(DownloadedLyricsStore.save(snapshot))
        assertEquals(snapshot, DownloadedLyricsStore.load("song"))
    }

    @Test
    fun replacingWithAnotherProviderUpdatesTheSnapshot() {
        val first = DownloadedLyricsStore.snapshotFor("song", false, LyricsSource.LRC_RED, rich)
        assertTrue(DownloadedLyricsStore.save(first))
        val before = DownloadedLyricsStore.version.value
        val second = DownloadedLyricsStore.snapshotFor("song", false, LyricsSource.BINI_LYRICS, rich)
        assertTrue(DownloadedLyricsStore.save(second))

        val loaded = assertNotNull(DownloadedLyricsStore.load("song"))
        assertEquals(LyricsSource.BINI_LYRICS, loaded.source)
        assertEquals(second.offsetKey, loaded.offsetKey)
        assertTrue(first.offsetKey != loaded.offsetKey)
        assertEquals(before + 1, DownloadedLyricsStore.version.value)
    }

    @Test
    fun blankLyricsAreRejectedWithoutOverwriting() {
        val valid = DownloadedLyricsStore.snapshotFor("song", false, LyricsSource.LRC_RED, rich)
        assertTrue(DownloadedLyricsStore.save(valid))
        val before = DownloadedLyricsStore.version.value

        assertFalse(DownloadedLyricsStore.save(valid.copy(lines = emptyList())))
        assertFalse(DownloadedLyricsStore.save(valid.copy(lines = listOf(LyricLine(1_000, "  "), LyricLine(2_000, "")))))
        assertFalse(DownloadedLyricsStore.save(valid.copy(videoId = " ")))

        assertEquals(valid, DownloadedLyricsStore.load("song"))
        assertEquals(before, DownloadedLyricsStore.version.value)
    }

    @Test
    fun corruptFileLoadsAsNothing() {
        fs.write(fileFor("song")) { writeUtf8("{nope") }
        assertNull(DownloadedLyricsStore.load("song"))
    }

    @Test
    fun unknownSourceStillLoadsLinesAndOffsetKey() {
        fs.write(fileFor("song")) {
            writeUtf8(
                """{"schemaVersion":1,"videoId":"song","isVideo":false,"sourceName":"GONE_PROVIDER",""" +
                    """"offsetKey":"abc","lines":[{"timeMs":1000,"text":"Hello"}],"future":true}""",
            )
        }
        val loaded = assertNotNull(DownloadedLyricsStore.load("song"))
        assertNull(loaded.source)
        assertEquals("abc", loaded.offsetKey)
        assertEquals(listOf(LyricLine(1_000, "Hello")), loaded.lines)
    }

    @Test
    fun deleteRemovesTheSnapshot() {
        assertTrue(DownloadedLyricsStore.save(DownloadedLyricsStore.snapshotFor("song", false, LyricsSource.LRC_RED, rich)))
        val before = DownloadedLyricsStore.version.value
        DownloadedLyricsStore.delete("song")
        assertFalse(fs.exists(fileFor("song")))
        assertNull(DownloadedLyricsStore.load("song"))
        assertEquals(before + 1, DownloadedLyricsStore.version.value)
    }

    @Test
    fun unusualVideoIdsStayInsideTheDirectory() {
        for (videoId in listOf("content://media/external/audio/42", "/../../escape", "..")) {
            val snapshot = DownloadedLyricsStore.snapshotFor(videoId, false, LyricsSource.LRC_RED, rich)
            assertTrue(DownloadedLyricsStore.save(snapshot))
            assertEquals(snapshot, DownloadedLyricsStore.load(videoId))
        }
        val files = fs.list(dir)
        assertEquals(3, files.size)
        assertTrue(files.all { it.parent == dir && it.name.matches(Regex("[0-9a-f]{64}\\.json")) })
    }

    @Test
    fun allowWriteGuardPreventsRecreatingDeletedSnapshot() {
        val snapshot = DownloadedLyricsStore.snapshotFor("song", false, LyricsSource.LRC_RED, rich)
        val before = DownloadedLyricsStore.version.value
        assertFalse(DownloadedLyricsStore.save(snapshot, allowWrite = { false }))
        assertFalse(fs.exists(fileFor("song")))
        assertNull(DownloadedLyricsStore.load("song"))
        assertEquals(before, DownloadedLyricsStore.version.value)
    }

    @Test
    fun contentHashDistinguishesEditsFromSameProvider() {
        val edited = rich.mapIndexed { index, line -> if (index == 0) line.copy(timeMs = line.timeMs + 250) else line }
        assertEquals(lyricsContentHash(rich), lyricsContentHash(rich.map { it.copy(timingSource = it) }))
        assertTrue(lyricsContentHash(rich) != lyricsContentHash(edited))
    }

    @Test
    fun saveWithoutOverwritePreservesExistingUserChoice() {
        val explicit = DownloadedLyricsStore.snapshotFor("song", false, LyricsSource.LRC_RED, rich)
        val automatic = DownloadedLyricsStore.snapshotFor("song", false, LyricsSource.LRCLIB, rich)
        assertTrue(DownloadedLyricsStore.save(explicit))
        val before = DownloadedLyricsStore.version.value

        assertFalse(DownloadedLyricsStore.save(automatic, overwrite = false))
        assertEquals(explicit, DownloadedLyricsStore.load("song"))
        assertEquals(before, DownloadedLyricsStore.version.value)
    }
}
