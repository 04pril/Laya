package com.music.laya

import com.music.laya.ui.MainViewModel
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class RegularPlaylistRouteTest {
    @Test
    fun `guest public links keep the Music browse route`() {
        assertNull(MainViewModel.regularPlaylistRoute("VLPL1234567890", signedIn = false, preferRegular = true))
    }

    @Test
    fun `signed in public links use the regular route only when preferred`() {
        val browseId = "VLPL1234567890"
        assertEquals("youtube:playlist:PL1234567890",
            MainViewModel.regularPlaylistRoute(browseId, signedIn = true, preferRegular = true))
        assertNull(MainViewModel.regularPlaylistRoute(browseId, signedIn = true, preferRegular = false))
    }

    @Test
    fun `explicit regular playlist routes are unchanged for guests`() {
        val browseId = "youtube:playlist:PL1234567890"
        assertEquals(browseId, MainViewModel.regularPlaylistRoute(browseId, signedIn = false, preferRegular = false))
    }
}
