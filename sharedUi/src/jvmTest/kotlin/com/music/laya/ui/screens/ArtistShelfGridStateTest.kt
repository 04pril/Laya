package com.music.laya.ui.screens

import com.music.laya.data.model.BrowseType
import com.music.laya.data.model.DetailPage
import com.music.laya.data.model.HomeShelf
import com.music.laya.data.model.ShelfItem
import com.music.laya.data.model.UiState
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotSame
import kotlin.test.assertNull
import kotlin.test.assertSame

class ArtistShelfGridStateTest {
    @Test
    fun backToAnOpenGridKeepsItsLoadedCardsPositionAndNextToken() {
        val opening = ArtistShelfGridState(artist, shelf)
        opening.acceptPage(listOf(first, later), "two")
        opening.acceptPage(listOf(last), "two")
        opening.position.requestScrollToItem(2, 19)

        val returned = requireNotNull(opening.forPage(artist.copy(title = "Updated name")))
        assertSame(opening, returned)
        assertEquals(listOf(first, later, last), returned.cards)
        assertEquals(2, returned.position.firstVisibleItemIndex)
        assertEquals(19, returned.position.firstVisibleItemScrollOffset)
        assertFalse(returned.needsFirstPage)
        assertNull(returned.next)
    }

    @Test
    fun refreshedOrReopenedGridsStartWithLandingCards() {
        val old = ArtistShelfGridState(artist, shelf)
        old.acceptPage(listOf(first, later, last), "two")
        old.position.requestScrollToItem(2, 19)
        val refreshed = artist.copy(sections = listOf(shelf.copy()))
        assertNull(old.forPage(refreshed))

        for (page in listOf(artist, refreshed)) {
            val opened = ArtistShelfGridState(page, page.sections.single())
            assertNotSame(old.position, opened.position)
            assertEquals(listOf(first), opened.cards)
            assertEquals(0, opened.position.firstVisibleItemIndex)
            assertEquals(true, opened.needsFirstPage)
        }
    }

    private val first = card("first")
    private val later = card("later")
    private val last = card("last")
    private val shelf = HomeShelf("Albums", listOf(first), moreBrowseId = "albums")
    private val artist = DetailPage("artist", "Artist", "", null, UiState.Success(emptyList()), BrowseType.ARTIST, sections = listOf(shelf))

    private fun card(id: String) = ShelfItem(id, "", null, videoId = null, browseId = id)
}
