package com.music.laya.ui.player

import com.music.laya.data.sources.SourceResolver
import kotlin.test.Test
import kotlin.test.assertEquals

class QualitySwapGateTest {

    @Test
    fun allowsPreStartSwapBeforeEngineDurationWhenMetadataMatches() {
        val decision = evaluateQualitySwap(
            candidateDurationSec = 200,
            playingDurationMs = 0L,
            positionMs = 0L,
            minRemainingMs = 20_000L,
            hasSounded = false,
            reliableMetadataDurationSec = 201,
            sameRecording = SourceResolver::sameRecordingAs,
        )
        assertEquals(QualitySwapDecision.ALLOW, decision)
    }

    @Test
    fun rejectsPreStartSwapWhenMetadataDurationMismatchesOrIsMissing() {
        val mismatched = evaluateQualitySwap(
            candidateDurationSec = 260,
            playingDurationMs = 0L,
            positionMs = 0L,
            minRemainingMs = 20_000L,
            hasSounded = false,
            reliableMetadataDurationSec = 200,
            sameRecording = SourceResolver::sameRecordingAs,
        )
        assertEquals(QualitySwapDecision.NOT_SAME_RECORDING, mismatched)

        val missing = evaluateQualitySwap(
            candidateDurationSec = 200,
            playingDurationMs = 0L,
            positionMs = 0L,
            minRemainingMs = 20_000L,
            hasSounded = false,
            reliableMetadataDurationSec = null,
            sameRecording = SourceResolver::sameRecordingAs,
        )
        assertEquals(QualitySwapDecision.NOT_SAME_RECORDING, missing)
    }

    @Test
    fun rejectsPreStartResumeTooCloseToEnd() {
        val decision = evaluateQualitySwap(
            candidateDurationSec = 200,
            playingDurationMs = 0L,
            positionMs = 190_000L,
            minRemainingMs = 20_000L,
            hasSounded = false,
            reliableMetadataDurationSec = 200,
            sameRecording = SourceResolver::sameRecordingAs,
        )
        assertEquals(QualitySwapDecision.TOO_CLOSE_TO_END, decision)
    }

    @Test
    fun keepsTwentySecondGuardOncePlaying() {
        val tooClose = evaluateQualitySwap(
            candidateDurationSec = 200,
            playingDurationMs = 200_000L,
            positionMs = 185_000L,
            minRemainingMs = 20_000L,
            hasSounded = true,
            reliableMetadataDurationSec = 200,
            sameRecording = SourceResolver::sameRecordingAs,
        )
        assertEquals(QualitySwapDecision.TOO_CLOSE_TO_END, tooClose)

        val enoughLeft = evaluateQualitySwap(
            candidateDurationSec = 200,
            playingDurationMs = 200_000L,
            positionMs = 30_000L,
            minRemainingMs = 20_000L,
            hasSounded = true,
            reliableMetadataDurationSec = 200,
            sameRecording = SourceResolver::sameRecordingAs,
        )
        assertEquals(QualitySwapDecision.ALLOW, enoughLeft)
    }

    @Test
    fun doesNotUseMetadataFallbackAfterAudioHasSounded() {
        val decision = evaluateQualitySwap(
            candidateDurationSec = 200,
            playingDurationMs = 0L,
            positionMs = 5_000L,
            minRemainingMs = 20_000L,
            hasSounded = true,
            reliableMetadataDurationSec = 200,
            sameRecording = SourceResolver::sameRecordingAs,
        )
        assertEquals(QualitySwapDecision.NOT_SAME_RECORDING, decision)
    }
}
