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
    private val repeatCases = listOf(
        Triple(Player.REPEAT_MODE_OFF, false, false),
        Triple(Player.REPEAT_MODE_OFF, true, false),
        Triple(Player.REPEAT_MODE_ONE, false, true),
        Triple(Player.REPEAT_MODE_ONE, true, false),
        Triple(Player.REPEAT_MODE_ALL, false, true),
        Triple(Player.REPEAT_MODE_ALL, true, true),
    )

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
    fun `disabled autoplay and a missing current track do not refresh`() {
        assertFalse(autoplayQueueNeedsRefresh(false, false, 0, 1, false))
        assertFalse(autoplayQueueNeedsRefresh(true, false, -1, 0, false))
    }

    @Test
    fun `an empty autoplay queue refreshes only when the repeat policy allows it`() {
        for ((mode, keepInRepeatOne, paused) in repeatCases) {
            assertEquals(
                "repeatMode=$mode, keepInRepeatOne=$keepInRepeatOne",
                !paused,
                autoplayQueueNeedsRefresh(
                    enabled = true,
                    repeatAll = isAutoplayPausedByRepeat(mode, keepInRepeatOne),
                    currentIndex = 0,
                    itemCount = 1,
                    loadInProgress = false,
                ),
            )
        }
    }

    @Test
    fun `repeat all always pauses autoplay and repeat one pauses unless opted in`() {
        for ((mode, keepInRepeatOne, paused) in repeatCases) {
            assertEquals(
                "repeatMode=$mode, keepInRepeatOne=$keepInRepeatOne",
                paused,
                isAutoplayPausedByRepeat(mode, keepInRepeatOne),
            )
        }
    }

    @Test
    fun `tapping autoplay clears repeat only when repeat pauses autoplay`() {
        for ((mode, keepInRepeatOne, paused) in repeatCases) {
            for (enabled in listOf(false, true)) {
                assertEquals(
                    "repeatMode=$mode, keepInRepeatOne=$keepInRepeatOne, enabled=$enabled",
                    AutoplayToggleDecision(autoplayEnabled = paused || !enabled, clearRepeat = paused),
                    resolveAutoplayToggle(enabled, mode, keepInRepeatOne),
                )
            }
        }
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
