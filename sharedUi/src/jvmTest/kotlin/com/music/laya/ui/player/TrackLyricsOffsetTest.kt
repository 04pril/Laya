package com.music.laya.ui.player

import com.music.laya.data.lyrics.EMBEDDED_LYRICS_OFFSET_SOURCE
import com.music.laya.data.lyrics.LyricLine
import com.music.laya.data.lyrics.LyricsSource
import com.music.laya.data.lyrics.trackLyricsOffsetKey
import com.music.laya.data.lyrics.trackLyricsOffsetKeyForTag
import com.music.laya.data.model.Song
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull

class TrackLyricsOffsetTest {
    private val song = Song(videoId = "abc123", title = "Title", artist = "Artist", thumbnailUrl = null)
    private val timed = listOf(LyricLine(0, "intro"), LyricLine(1_000, "first"), LyricLine(2_000, "second"))
    private val unsynced = listOf(LyricLine(0, "first"), LyricLine(0, "second"))
    private val gapsOnly = listOf(LyricLine(0, "first"), LyricLine(1_000, ""))

    @Test fun notInstalledHasNoKey() {
        assertNull(resolveTrackLyricsOffsetKey(song, LyricsSource.LRCLIB, timed, installed = false))
        assertNull(resolveTrackLyricsOffsetKey(song, LyricsSource.LRCLIB, timed, savedOffsetKey = "saved", installed = false))
        assertNull(resolveTrackLyricsOffsetKey(song, null, timed, embeddedFallback = true, installed = false))
    }

    @Test fun savedKeyWinsForTimedLines() {
        assertEquals("saved", resolveTrackLyricsOffsetKey(song, LyricsSource.LRCLIB, timed, savedOffsetKey = "saved", installed = true))
        assertEquals("saved", resolveTrackLyricsOffsetKey(song, null, timed, savedOffsetKey = "saved", embeddedFallback = true, installed = true))
    }

    @Test fun unsyncedLinesNeverGetAKey() {
        for (lines in listOf(unsynced, gapsOnly, emptyList(), null)) {
            assertNull(resolveTrackLyricsOffsetKey(song, LyricsSource.LRCLIB, lines, savedOffsetKey = "saved", installed = true))
            assertNull(resolveTrackLyricsOffsetKey(song, LyricsSource.LRCLIB, lines, installed = true))
            assertNull(resolveTrackLyricsOffsetKey(song, null, lines, embeddedFallback = true, installed = true))
        }
    }

    @Test fun blankSavedKeyFallsBackToSourceKey() {
        val expected = trackLyricsOffsetKey(song, LyricsSource.LRCLIB, timed)
        assertNotNull(expected)
        assertEquals(expected, resolveTrackLyricsOffsetKey(song, LyricsSource.LRCLIB, timed, installed = true))
        assertEquals(expected, resolveTrackLyricsOffsetKey(song, LyricsSource.LRCLIB, timed, savedOffsetKey = " ", installed = true))
        assertEquals(expected, resolveTrackLyricsOffsetKey(song, LyricsSource.LRCLIB, timed, embeddedFallback = true, installed = true))
    }

    @Test fun embeddedFallbackUsesEmbeddedTag() {
        val expected = trackLyricsOffsetKeyForTag(song, EMBEDDED_LYRICS_OFFSET_SOURCE, timed)
        assertNotNull(expected)
        assertEquals(expected, resolveTrackLyricsOffsetKey(song, null, timed, embeddedFallback = true, installed = true))
        assertNotEquals(trackLyricsOffsetKey(song, LyricsSource.LRCLIB, timed), expected)
    }

    @Test fun noSourceWithoutEmbeddedFallbackHasNoKey() {
        assertNull(resolveTrackLyricsOffsetKey(song, null, timed, installed = true))
    }
}
