package com.music.laya.data.model

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertSame
import kotlin.test.fail

class SpotifyPlaylistShuffleTest {
    @Test
    fun partialPlaylistSendsOnlyPreparedRowsInOrderIncludingDuplicates() {
        val first = song("youtube-a")
        val second = song("youtube-b")
        val rows = listOf(song("sp:pending"), first, song("sp-miss:missing"), second, first)
        val calls = mutableListOf<List<Song>>()

        val prepared = rows.shufflePreparedSongs { calls.add(it) }

        assertEquals(3, prepared)
        assertEquals(listOf(listOf(first, second, first)), calls)
    }

    @Test
    fun unresolvedPlaylistDoesNotInvokeShuffle() {
        val rows = listOf(song("sp:pending"), song("sp-miss:missing"))

        assertEquals(0, rows.shufflePreparedSongs { fail("No song is ready to shuffle") })
    }

    @Test
    fun emptyPlaylistDoesNotInvokeShuffle() {
        assertEquals(0, emptyList<Song>().shufflePreparedSongs { fail("No songs to shuffle") })
    }

    @Test
    fun fullyPreparedPlaylistPassesThroughUnchanged() {
        val rows = listOf(song("youtube-a"), song("local-track").copy(localUri = "file:///track"))
        val calls = mutableListOf<List<Song>>()

        val prepared = rows.shufflePreparedSongs { calls.add(it) }

        assertEquals(2, prepared)
        assertSame(rows, calls.single())
    }

    private fun song(id: String) = Song(videoId = id, title = id, artist = "Artist", thumbnailUrl = null)
}
