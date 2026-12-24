package com.music.laya.ios

fun main() {
    check(!IosPlaybackStartPolicy.allowSlowStart(hasSounded = false, patient = false))
    check(IosPlaybackStartPolicy.allowSlowStart(hasSounded = true, patient = false))
    check(IosPlaybackStartPolicy.allowSlowStart(hasSounded = false, patient = true))

    check(IosPlaybackStartPolicy.servingConfig("direct-source", null) == "direct-source")
    check(IosPlaybackStartPolicy.servingConfig("actual-source", "original-source") == "actual-source")
    check(IosPlaybackStartPolicy.servingConfig(null, "legacy-source") == "legacy-source")

    check(IosPlaybackStartPolicy.retryRecordedPick(explicit = true, pickedMix = null, recorded = true))
    check(!IosPlaybackStartPolicy.retryRecordedPick(explicit = false, pickedMix = null, recorded = true))
    check(!IosPlaybackStartPolicy.retryRecordedPick(explicit = true, pickedMix = "any", recorded = true))
    check(!IosPlaybackStartPolicy.retryRecordedPick(explicit = true, pickedMix = null, recorded = false))
    println("PASS: iOS start deadline, serving source, and recorded catalogue pick")
}
