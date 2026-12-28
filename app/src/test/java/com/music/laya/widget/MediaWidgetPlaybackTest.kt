package com.music.laya.widget

import androidx.media3.common.MediaItem
import androidx.media3.common.Player
import com.music.laya.playback.ParkedPlayback
import com.music.laya.playback.ParkedReason
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.lang.reflect.Proxy

class MediaWidgetPlaybackTest {
    @Test
    fun emptyQueueDoesNotPrepareOrStartPlayback() {
        val player = Transport(count = 0, state = Player.STATE_IDLE)
        player.toggle()
        assertEquals(emptyList<String>(), player.commands)
    }

    @Test
    fun restoredIdleQueuePreparesBeforePlaying() {
        val player = Transport(count = 2, state = Player.STATE_IDLE)
        player.toggle()
        assertEquals(listOf("prepare", "play"), player.commands)
    }

    @Test
    fun bufferingPlayRequestCanBePaused() {
        val player = Transport(count = 2, state = Player.STATE_BUFFERING, playWhenReady = true)
        player.toggle()
        assertEquals(listOf("pause"), player.commands)
    }

    @Test
    fun endedQueueSeeksBeforePlaying() {
        val player = Transport(count = 2, state = Player.STATE_ENDED)
        player.toggle()
        assertEquals(listOf("seekTo:0", "play"), player.commands)
    }

    @Test
    fun endedQueueReplaysOnFirstTapEvenWithPlayWhenReady() {
        val player = Transport(count = 1, state = Player.STATE_ENDED, playWhenReady = true)
        player.toggle()
        assertEquals(listOf("seekTo:0", "play"), player.commands)
    }

    @Test
    fun endedQueueDoesNotShowPauseEvenWithPlayWhenReady() {
        val player = Transport(count = 1, state = Player.STATE_ENDED, playWhenReady = true)
        assertFalse(player.showsPause())
        assertFalse(player.showsPause(playing = true))
    }

    @Test
    fun parkedTrackShowsPlayAndRetriesOnFirstTap() {
        ParkedReason.entries.forEach { reason ->
            val player = Transport(
                count = 1,
                state = Player.STATE_IDLE,
                playWhenReady = true,
                parked = ParkedPlayback("track", "ERROR_CODE_IO_UNSPECIFIED", reason),
            )
            assertFalse(player.showsPause())
            assertFalse(player.showsPause(playing = true))
            player.toggle()
            assertEquals(listOf("prepare", "play"), player.commands)
        }
    }

    @Test
    fun automaticRetryKeepsShowingPause() {
        val retrying = ParkedPlayback("track", "ERROR_CODE_IO_UNSPECIFIED", retryRequested = true)
        listOf(null, retrying).forEach { parked ->
            val player = Transport(count = 1, state = Player.STATE_IDLE, playWhenReady = true, parked = parked)
            assertTrue(player.showsPause())
            player.toggle()
            assertEquals(listOf("pause"), player.commands)
        }
    }

    @Test
    fun parkedTrackDoesNotHideWhatAReceiverOrANewAttemptReports() {
        val parked = ParkedPlayback("track", "ERROR_CODE_IO_UNSPECIFIED")
        listOf(Player.STATE_BUFFERING, Player.STATE_READY).forEach { state ->
            assertTrue(Transport(count = 1, state = state, playWhenReady = true, parked = parked).showsPause())
        }
    }

    @Test
    fun anotherTracksParkedErrorIsIgnored() {
        val parked = ParkedPlayback("previous", "ERROR_CODE_IO_UNSPECIFIED")
        assertTrue(Transport(count = 1, state = Player.STATE_IDLE, playWhenReady = true, parked = parked).showsPause())
    }

    private class Transport(
        count: Int,
        state: Int,
        playWhenReady: Boolean = false,
        private val parked: ParkedPlayback? = null,
    ) {
        val commands = mutableListOf<String>()
        private val player = Proxy.newProxyInstance(
            Player::class.java.classLoader,
            arrayOf(Player::class.java),
        ) { _, method, args ->
            when (method.name) {
                "getMediaItemCount" -> count
                "getPlaybackState" -> state
                "getPlayWhenReady" -> playWhenReady
                "getCurrentMediaItem" -> MediaItem.Builder().setMediaId("track").build()
                "seekTo" -> {
                    commands += "seekTo:${args!!.single()}"
                    null
                }
                "prepare", "play", "pause" -> {
                    commands += method.name
                    null
                }
                else -> error("Unexpected Player call: ${method.name}")
            }
        } as Player

        fun toggle() = player.toggleWidgetPlayback(parked)
        fun showsPause(playing: Boolean? = null) = player.widgetPlaybackRequested(playing, parked)
    }
}
