package com.music.laya.playback

import androidx.media3.common.Player
import androidx.media3.common.FlagSet
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.lang.reflect.Proxy

class PlaybackErrorRecoveryTest {
    @Test
    fun delayedParkingAndRetryNotifyTheSessionOnceWithoutChangingThePlayersIntent() {
        var parked: ParkedPlayback? = null
        var playRequested = true
        var cast: Boolean? = null
        val session = Proxy.newProxyInstance(Player::class.java.classLoader, arrayOf(Player::class.java)) { _, method, _ ->
            when (method.name) {
                "getPlayWhenReady" -> cast ?: (playRequested && parked?.awaitsRetry("track") != true)
                else -> error("Unexpected Player call: ${method.name}")
            }
        } as Player
        val calls = mutableListOf<String>()
        val listener = object : Player.Listener {
            override fun onPlayWhenReadyChanged(playWhenReady: Boolean, reason: Int) {
                calls += "ready:$playWhenReady"
            }

            override fun onEvents(player: Player, events: Player.Events) {
                assertTrue(player === session)
                calls += "events"
            }
        }
        val intent = SessionPlayIntent(session, setOf(listener))
        parked = ParkedPlayback("track", "ERROR_CODE_IO_NETWORK_CONNECTION_FAILED")
        intent.announce()
        intent.announce()
        assertEquals(listOf("ready:false", "events"), calls)
        parked = parked.requestRetry("track")
        intent.announce()
        parked = null
        intent.announce()
        assertEquals(listOf("ready:false", "events", "ready:true", "events"), calls)

        calls.clear()
        playRequested = false
        intent.forwarded(false)
        parked = ParkedPlayback("track", "ERROR_CODE_IO_NETWORK_CONNECTION_FAILED")
        intent.announce()
        assertTrue(calls.isEmpty())
        cast = true
        intent.announce(FlagSet.Builder())
        parked = null
        intent.announce()
        assertEquals(listOf("ready:true"), calls)
    }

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

    @Test
    fun anUnplayableTrackWithNothingAfterItIsParked() {
        assertEquals(ParkedReason.NOTHING_NEXT, skipParkReason(withinSkipLimit = true, hasNext = false))
        assertEquals(ParkedReason.NOTHING_NEXT, skipParkReason(withinSkipLimit = false, hasNext = false))
    }

    @Test
    fun reachingTheSkipLimitParksWithMoreTracksQueued() {
        assertEquals(ParkedReason.SKIP_LIMIT, skipParkReason(withinSkipLimit = false, hasNext = true))
    }

    @Test
    fun aSkipThatMovesOnParksNothing() {
        assertNull(skipParkReason(withinSkipLimit = true, hasNext = true))
    }

    @Test
    fun aSilentEndingWaitsForOnePressAndKeepsItsReasonWhileRetrying() {
        listOf(ParkedReason.NOTHING_NEXT, ParkedReason.SKIP_LIMIT).forEach { reason ->
            val parked = ParkedPlayback("track", "ERROR_CODE_IO_NETWORK_CONNECTION_FAILED", reason)
            assertTrue(parked.awaitsRetry("track"))
            assertFalse(parked.awaitsRetry("next"))
            val retrying = checkNotNull(parked.requestRetry("track"))
            assertFalse(retrying.awaitsRetry("track"))
            assertNull(retrying.requestRetry("track"))
            assertEquals(reason, retrying.reason)
        }
    }
}
