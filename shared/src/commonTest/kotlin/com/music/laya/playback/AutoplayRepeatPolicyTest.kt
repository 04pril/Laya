package com.music.laya.playback

import com.music.laya.playback.AutoplayRepeatPolicy.REPEAT_ALL
import com.music.laya.playback.AutoplayRepeatPolicy.REPEAT_OFF
import com.music.laya.playback.AutoplayRepeatPolicy.REPEAT_ONE
import kotlin.test.Test
import kotlin.test.assertEquals

class AutoplayRepeatPolicyTest {
    private val repeatCases = listOf(
        Triple(REPEAT_OFF, false, false),
        Triple(REPEAT_OFF, true, false),
        Triple(REPEAT_ONE, false, true),
        Triple(REPEAT_ONE, true, false),
        Triple(REPEAT_ALL, false, true),
        Triple(REPEAT_ALL, true, true),
    )

    @Test
    fun onlyRepeatAllAndNonOptedInRepeatOnePauseAutoplay() {
        for ((mode, keep, paused) in repeatCases) {
            assertEquals(paused, AutoplayRepeatPolicy.isPausedByRepeat(mode, keep), "mode=$mode, keep=$keep")
        }
    }

    @Test
    fun toggleResumesAndClearsRepeatOnlyWhenRepeatPausedAutoplay() {
        for ((mode, keep, paused) in repeatCases) {
            for (enabled in listOf(false, true)) {
                assertEquals(
                    AutoplayToggleDecision(autoplayEnabled = paused || !enabled, clearRepeat = paused),
                    AutoplayRepeatPolicy.resolveToggle(enabled, mode, keep),
                    "mode=$mode, keep=$keep, enabled=$enabled",
                )
            }
        }
    }
}
