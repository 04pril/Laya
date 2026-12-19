package com.music.laya

import androidx.media3.common.Player
import com.music.laya.playback.AutoplayToggleDecision
import com.music.laya.playback.autoplayQueueNeedsRefresh
import com.music.laya.playback.isAutoplayPausedByRepeat
import com.music.laya.playback.resolveAutoplayToggle
import com.music.laya.playback.shouldRearmAutoplayAfterSwap
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AutoplayFallbackTest {
    @Test
    fun `enabled autoplay refreshes when current track has no queue after it`() {
        assertTrue(
            autoplayQueueNeedsRefresh(
                enabled = true,
                repeatAll = false,
                currentIndex = 2,
                itemCount = 3,
                loadInProgress = false,
            ),
        )
    }

    @Test
    fun `an existing queue or active load does not start a duplicate refresh`() {
        assertFalse(autoplayQueueNeedsRefresh(true, false, 1, 3, false))
        assertFalse(autoplayQueueNeedsRefresh(true, false, 2, 3, true))
    }

    @Test
    fun `disabled autoplay repeat modes and a missing current track do not refresh`() {
        assertFalse(autoplayQueueNeedsRefresh(false, false, 0, 1, false))
        assertFalse(autoplayQueueNeedsRefresh(true, isAutoplayPausedByRepeat(Player.REPEAT_MODE_ALL), 0, 1, false))
        assertFalse(autoplayQueueNeedsRefresh(true, isAutoplayPausedByRepeat(Player.REPEAT_MODE_ONE), 0, 1, false))
        assertFalse(autoplayQueueNeedsRefresh(true, false, -1, 0, false))
    }

    @Test
    fun `both repeat all and repeat one pause autoplay`() {
        assertFalse(isAutoplayPausedByRepeat(Player.REPEAT_MODE_OFF))
        assertTrue(isAutoplayPausedByRepeat(Player.REPEAT_MODE_ALL))
        assertTrue(isAutoplayPausedByRepeat(Player.REPEAT_MODE_ONE))
    }

    @Test
    fun `tapping autoplay while repeat is active clears repeat and enables autoplay`() {
        assertEquals(
            AutoplayToggleDecision(autoplayEnabled = true, clearRepeat = true),
            resolveAutoplayToggle(currentlyEnabled = true, repeatMode = Player.REPEAT_MODE_ALL),
        )
        assertEquals(
            AutoplayToggleDecision(autoplayEnabled = true, clearRepeat = true),
            resolveAutoplayToggle(currentlyEnabled = false, repeatMode = Player.REPEAT_MODE_ALL),
        )
        assertEquals(
            AutoplayToggleDecision(autoplayEnabled = true, clearRepeat = true),
            resolveAutoplayToggle(currentlyEnabled = true, repeatMode = Player.REPEAT_MODE_ONE),
        )
        assertEquals(
            AutoplayToggleDecision(autoplayEnabled = false, clearRepeat = false),
            resolveAutoplayToggle(currentlyEnabled = true, repeatMode = Player.REPEAT_MODE_OFF),
        )
        assertEquals(
            AutoplayToggleDecision(autoplayEnabled = true, clearRepeat = false),
            resolveAutoplayToggle(currentlyEnabled = false, repeatMode = Player.REPEAT_MODE_OFF),
        )
    }

    @Test
    fun `version swap to another media id rearms autoplay while same id upgrade keeps existing load`() {
        // Music video -> audio-only swap changes the videoId while the old seed's job is still running.
        assertTrue(
            shouldRearmAutoplayAfterSwap(
                currentMediaId = "audio-version-id",
                lastSeed = "music-video-id",
            ),
        )
        assertTrue(
            shouldRearmAutoplayAfterSwap(
                currentMediaId = "audio-version-id",
                lastSeed = null,
            ),
        )
        // Same-id lossless upgrade keeps the current seed and in-flight load.
        assertFalse(
            shouldRearmAutoplayAfterSwap(
                currentMediaId = "same-id",
                lastSeed = "same-id",
            ),
        )
        assertFalse(
            shouldRearmAutoplayAfterSwap(
                currentMediaId = null,
                lastSeed = "music-video-id",
            ),
        )
    }
}
