package com.music.laya.data

import com.music.laya.data.model.Song
import kotlin.test.Test
import kotlin.test.assertEquals

class SongOrderingTest {
    private fun song(id: String, added: Long? = null) = Song(id, id, "Artist", null, localDateAddedSeconds = added)

    private fun oldestFirst(vararg rows: Song) = rows.toList().byDateAdded().map { it.videoId }

    @Test
    fun datedRowsSortByDateNotPosition() {
        assertEquals(listOf("a", "b", "c"), oldestFirst(song("b", 200), song("a", 100), song("c", 300)))
    }

    @Test
    fun aRowWithoutADateCountsAsTheNewestAboveIt() {
        assertEquals(listOf("old", "mid", "new"), oldestFirst(song("old", 100), song("mid", 200), song("new")))
        assertEquals(listOf("old", "new", "later"), oldestFirst(song("old", 100), song("new"), song("later", 300)))
    }

    @Test
    fun rowsWithoutDatesOrWithTheSameDateKeepTheirOrder() {
        assertEquals(listOf("1", "2", "3"), oldestFirst(song("1"), song("2"), song("3")))
        assertEquals(listOf("1", "2", "3"), oldestFirst(song("1", 50), song("2", 50), song("3", 50)))
    }
}
