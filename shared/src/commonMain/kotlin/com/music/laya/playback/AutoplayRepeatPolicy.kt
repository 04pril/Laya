package com.music.laya.playback

data class AutoplayToggleDecision(val autoplayEnabled: Boolean, val clearRepeat: Boolean)

object AutoplayRepeatPolicy {
    const val REPEAT_OFF = 0
    const val REPEAT_ONE = 1
    const val REPEAT_ALL = 2

    fun isPausedByRepeat(repeatMode: Int, keepInRepeatOne: Boolean = false): Boolean =
        when (repeatMode) {
            REPEAT_ALL -> true
            REPEAT_ONE -> !keepInRepeatOne
            else -> false
        }

    fun resolveToggle(
        currentlyEnabled: Boolean,
        repeatMode: Int,
        keepInRepeatOne: Boolean = false,
    ): AutoplayToggleDecision =
        if (isPausedByRepeat(repeatMode, keepInRepeatOne)) {
            AutoplayToggleDecision(autoplayEnabled = true, clearRepeat = true)
        } else {
            AutoplayToggleDecision(autoplayEnabled = !currentlyEnabled, clearRepeat = false)
        }
}
