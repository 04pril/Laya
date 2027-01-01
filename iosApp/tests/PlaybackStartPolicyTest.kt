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

    // A party's tick may resume anything but the entry playback gave up on.
    check(IosPlaybackStartPolicy.awaitsListener(gaveUpEntry = "a", entry = "a", pending = true))
    check(!IosPlaybackStartPolicy.awaitsListener(gaveUpEntry = null, entry = "a", pending = true))
    check(!IosPlaybackStartPolicy.awaitsListener(gaveUpEntry = null, entry = null, pending = true))
    check(!IosPlaybackStartPolicy.awaitsListener(gaveUpEntry = "a", entry = "b", pending = true))
    check(!IosPlaybackStartPolicy.awaitsListener(gaveUpEntry = "a", entry = "a", pending = false))

    check(IosPlaybackStartPolicy.rejoinsParty(awaitsListener = true, partyPlaying = true, partyTrack = "x", track = "x"))
    check(!IosPlaybackStartPolicy.rejoinsParty(awaitsListener = false, partyPlaying = true, partyTrack = "x", track = "x"))
    check(!IosPlaybackStartPolicy.rejoinsParty(awaitsListener = true, partyPlaying = false, partyTrack = "x", track = "x"))
    check(!IosPlaybackStartPolicy.rejoinsParty(awaitsListener = true, partyPlaying = true, partyTrack = "y", track = "x"))
    check(!IosPlaybackStartPolicy.rejoinsParty(awaitsListener = true, partyPlaying = true, partyTrack = null, track = null))

    val failed = setOf("qobuz", "tidal")
    check(IosPlaybackStartPolicy.provenFaults(failed, serving = null) == failed) // YouTube played it
    check(IosPlaybackStartPolicy.provenFaults(failed, serving = "addon") == failed)
    check(IosPlaybackStartPolicy.provenFaults(failed, serving = "tidal").isEmpty())
    check(IosPlaybackStartPolicy.provenFaults(failed, IosPlaybackStartPolicy.servingConfig("qobuz", null)).isEmpty())

    fun failure(loopbackDown: Boolean = false, direct: Boolean = true, config: String? = "qobuz", directFailed: Set<String> = emptySet()) =
        IosPlaybackStartPolicy.sourceFailure(loopbackDown, direct, config, directFailed)
    check(failure() == SourceFailure.FRESH_ATTEMPT)
    check(failure(directFailed = setOf("tidal")) == SourceFailure.FRESH_ATTEMPT)
    check(failure(directFailed = setOf("qobuz")) == SourceFailure.RECORD)
    check(failure(direct = false) == SourceFailure.RECORD)
    check(failure(loopbackDown = true) == SourceFailure.NOT_ITS_FAULT)
    check(failure(loopbackDown = true, directFailed = setOf("qobuz")) == SourceFailure.NOT_ITS_FAULT)
    check(failure(config = null) == SourceFailure.NOT_ITS_FAULT) // never retried without end

    val failures = EntryFailures()
    check(failures.begin("first"))
    failures.sources += "tidal"
    failures.direct += "qobuz"
    check(!failures.begin("first")) // a recovery or a fresh attempt
    check(failures.sources == setOf("tidal"))
    check(failure(directFailed = failures.direct) == SourceFailure.RECORD)
    check(failures.begin("second")) // another selection, at the same index or not
    check(failures.sources.isEmpty())
    check(failure(directFailed = failures.direct) == SourceFailure.FRESH_ATTEMPT)
    failures.direct += "qobuz"
    failures.clear() // the same entry over again under repeat-one
    check(!failures.begin("second") && failures.direct.isEmpty())

    // A seek made while a start or retry is under way wins over the place it began from, 0 included.
    val seek = LastSeek()
    seek.record("first", 90_000)
    val retry = seek.resumePoint("first", at = 30_000)
    check(retry() == 30_000L) // the earlier seek is not this attempt's
    seek.record("first", 60_000)
    check(retry() == 60_000L)
    seek.record("first", 0)
    check(retry() == 0L)
    val elsewhere = seek.resumePoint("first", at = 30_000)
    seek.record("second", 45_000)
    check(elsewhere() == 30_000L)

    val recovery = RecoveryBudget(3)
    check(recovery.nextAttempt() == 1)
    recovery.progress(30_000)
    recovery.progress(30_000)
    check(recovery.nextAttempt() == 2) // reporting the resume point is not progress
    recovery.progress(null)
    check(recovery.nextAttempt() == 3)
    check(recovery.nextAttempt() == null)
    recovery.progress(30_000)
    recovery.progress(30_250)
    check(recovery.nextAttempt() == 1)
    println("PASS: iOS start deadline, serving source, recorded catalogue pick, giving up, source blame, per-entry failures, seeks, and bounded recovery")
}
