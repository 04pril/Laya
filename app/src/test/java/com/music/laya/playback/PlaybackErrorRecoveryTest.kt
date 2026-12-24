package com.music.laya.playback

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertNotNull
import org.junit.Test

class PlaybackErrorRecoveryTest {
    @Test
    fun aFreshObserverStillSeesTheParkedErrorDuringRetryButNotOnAnotherTrack() {
        val parked = ParkedPlayback("track", "ERROR_CODE_IO_BAD_HTTP_STATUS")
        val retrying = checkNotNull(parked.requestRetry("track"))
        assertEquals("ERROR_CODE_IO_BAD_HTTP_STATUS", parked.errorFor("track"))
        assertEquals("ERROR_CODE_IO_BAD_HTTP_STATUS", retrying.errorFor("track"))
        assertNull(retrying.errorFor("next"))
    }

    @Test
    fun theControllerCanClaimARetryOnlyOnceRegardlessOfPrepareOrder() {
        val parked = ParkedPlayback("track", "ERROR_CODE_IO_BAD_HTTP_STATUS")
        assertNull(parked.requestRetry("next"))
        val requested = parked.requestRetry("track")
        assertNotNull(requested)
        assertNull(requested?.requestRetry("track"))
        assertNotNull(ParkedPlayback("track", "ERROR_CODE_IO_BAD_HTTP_STATUS").requestRetry("track"))
    }

    @Test
    fun aPermanentRefusalAfterPlaybackStartedUsesTheRemainingRecoveryBudgetThenStays() {
        assertEquals(
            PlaybackErrorAction.RETRY,
            playbackErrorAction(neverStarted = false, permanent = true, attempts = 2),
        )
        assertEquals(
            PlaybackErrorAction.STAY,
            playbackErrorAction(neverStarted = false, permanent = true, attempts = 3),
        )
    }

    @Test
    fun aTrackThatNeverStartedStillSkipsOnAVerdictOrAfterRecovery() {
        assertEquals(
            PlaybackErrorAction.SKIP,
            playbackErrorAction(neverStarted = true, permanent = true, attempts = 1),
        )
        assertEquals(
            PlaybackErrorAction.RETRY,
            playbackErrorAction(neverStarted = true, permanent = false, attempts = 2),
        )
        assertEquals(
            PlaybackErrorAction.SKIP,
            playbackErrorAction(neverStarted = true, permanent = false, attempts = 3),
        )
    }
}
