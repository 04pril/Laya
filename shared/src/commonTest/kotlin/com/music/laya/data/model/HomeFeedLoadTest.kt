package com.music.laya.data.model

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class HomeFeedLoadTest {
    private val first = shelf("First page", "first")
    private val second = shelf("Listen again", "second")
    private val releases = shelf("New releases", "releases")
    private val overlap = shelf("New albums", "second")

    @Test
    fun homeFeedWinsOverSupplementRegardlessOfArrivalOrder() {
        for (supplementFirst in listOf(false, true)) {
            val load = HomeFeedLoad()
            if (supplementFirst) load.addSupplement(listOf(overlap, releases))
            load.firstPage(HomeFeed(listOf(first), "two"))
            val token = requireNotNull(load.claimContinuation())
            load.finishContinuation(token, HomeFeed(listOf(second), null))
            if (!supplementFirst) load.addSupplement(listOf(overlap, releases))
            assertEquals(listOf(first, second, releases), load.shelves)
        }
    }

    @Test
    fun updatedRecentsReplaceTheOlderShelfAndLeadEitherContinuationArrivalOrder() {
        val outdated = shelf("Recents", "outdated")
        val recents = shelf("Recents", "recent")
        for (updateFirst in listOf(false, true)) {
            val load = HomeFeedLoad()
            load.firstPage(HomeFeed(listOf(first, outdated), "two"))
            val token = requireNotNull(load.claimContinuation())
            if (updateFirst) load.replaceRecents(recents)
            load.finishContinuation(token, HomeFeed(listOf(second), null))
            if (!updateFirst) load.replaceRecents(recents)
            assertEquals(listOf(recents, first, second), load.shelves)
        }
    }

    @Test
    fun scrollingCannotClaimInFlightOrPreviouslyConsumedTokens() {
        val load = HomeFeedLoad()
        load.firstPage(HomeFeed(listOf(first), "two"))
        assertEquals("two", load.claimContinuation())
        assertNull(load.claimContinuation())
        load.finishContinuation("two", HomeFeed(listOf(second), "three"))
        assertEquals("three", load.claimContinuation())
        load.finishContinuation("three", HomeFeed(listOf(releases), "two"))
        assertNull(load.claimContinuation())
    }

    @Test
    fun failedPrefetchLeavesShelvesVisibleAndAllowsScrollRetry() {
        val load = HomeFeedLoad()
        load.firstPage(HomeFeed(listOf(first), "two"))
        assertEquals("two", load.claimContinuation())
        load.finishContinuation("two", null)
        assertEquals(listOf(first), load.shelves)
        assertTrue(load.retryingContinuation)
        assertEquals("two", load.claimContinuation())
        load.finishContinuation("two", HomeFeed(listOf(second), null))
        assertFalse(load.retryingContinuation)
        assertEquals(listOf(first, second), load.shelves)
    }

    @Test
    fun failedRefreshPreservesTheVisibleShelvesAndFailedPrefetchToken() {
        val load = HomeFeedLoad()
        load.firstPage(HomeFeed(listOf(first), "two"))
        load.addSupplement(listOf(releases))
        load.finishContinuation(requireNotNull(load.claimContinuation()), null)

        val afterRefresh = load.refreshedWith(null)
        assertEquals(listOf(first, releases), afterRefresh.shelves)
        assertTrue(afterRefresh.retryingContinuation)
        assertEquals("two", afterRefresh.claimContinuation())
        afterRefresh.finishContinuation("two", HomeFeed(listOf(second), null))
        assertEquals(listOf(first, second, releases), afterRefresh.shelves)
    }

    @Test
    fun titleDuplicatesDoNotKeepAnEmptyContinuationAlive() {
        val load = HomeFeedLoad()
        load.firstPage(HomeFeed(listOf(first), "two"))
        assertEquals("two", load.claimContinuation())
        load.finishContinuation("two", HomeFeed(listOf(shelf("FIRST PAGE", "other")), "three"))
        assertEquals(listOf(first), load.shelves)
        assertNull(load.claimContinuation())
    }

    @Test
    fun completingAnOldLoadDoesNotConsumeTheRefreshedLoadsToken() {
        val old = HomeFeedLoad()
        old.firstPage(HomeFeed(listOf(first), "two"))
        assertEquals("two", old.claimContinuation())
        val refreshed = old.refreshedWith(HomeFeed(listOf(releases), "two"))
        assertEquals("two", refreshed.claimContinuation())
        old.finishContinuation("two", HomeFeed(listOf(second), null))
        assertEquals(listOf(releases), refreshed.shelves)
        refreshed.finishContinuation("two", HomeFeed(listOf(first), null))
        assertEquals(listOf(releases, first), refreshed.shelves)
    }

    private fun shelf(title: String, id: String) =
        HomeShelf(title, listOf(ShelfItem(id, "", null, videoId = null, browseId = id)))
}
