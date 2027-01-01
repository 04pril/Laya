package com.music.laya

import com.music.laya.auth.GoogleAccountSession
import com.music.laya.auth.YouTubeProfile
import com.music.laya.data.model.AccountChannel
import com.music.laya.ui.withDetectedProfiles
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class DetectedProfilesTest {
    private val selected = YouTubeProfile("profile:personal", "Personal", authUser = "1")
    private val inactive = YouTubeProfile("profile:inactive", "Inactive")
    private val session = GoogleAccountSession(
        "account", "test-cookie", profiles = listOf(selected, inactive), activeProfileId = selected.profileId,
    )
    private val channel = AccountChannel("Personal", "@name", "avatar", null, "channel-sync", activeOnWeb = true)

    @Test
    fun `discovery keeps the selected provisional profile but removes inactive placeholders`() {
        val updated = session.withDetectedProfiles(listOf(channel))

        assertEquals(selected.profileId, updated.activeProfileId)
        assertEquals(listOf(selected, YouTubeProfile("channel-sync", "Personal", "@name", "avatar",
            dataSyncId = "channel-sync")), updated.profiles)
    }

    @Test
    fun `discovery refreshes selected profile metadata without changing its signing fields`() {
        val brand = YouTubeProfile("brand", "Old name", pageId = "brand", dataSyncId = "old-sync",
            authUser = "1", isBrandAccount = true)
        val active = session.copy(profiles = listOf(brand), activeProfileId = brand.profileId)
        val updated = active.withDetectedProfiles(listOf(channel.copy(pageId = "brand")))

        assertEquals(active.copy(profiles = listOf(brand.copy(name = "Personal", handle = "@name", avatar = "avatar"))),
            updated)
    }

    @Test
    fun `rediscovered inactive channel drops the auth slot from the previous cookie jar`() {
        val oldChannel = YouTubeProfile("brand", "Old channel", pageId = "brand", authUser = "1", isBrandAccount = true)
        val current = selected.copy(authUser = "0")
        val signedInAgain = session.copy(profiles = listOf(current, oldChannel))
        val updated = signedInAgain.withDetectedProfiles(listOf(channel.copy(pageId = "brand", activeOnWeb = false)))

        assertNull(updated.profiles.single { it.profileId == oldChannel.profileId }.authUser)
        assertEquals(current, updated.profiles.single { it.profileId == updated.activeProfileId })
    }

    @Test
    fun `empty discovery leaves placeholders and selection unchanged`() {
        assertEquals(session, session.withDetectedProfiles(emptyList()))
    }
}
