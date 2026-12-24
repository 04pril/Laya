package com.music.laya.widget

import androidx.media3.common.Player
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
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

    private class Transport(count: Int, state: Int, playWhenReady: Boolean = false) {
        val commands = mutableListOf<String>()
        private val player = Proxy.newProxyInstance(
            Player::class.java.classLoader,
            arrayOf(Player::class.java),
        ) { _, method, args ->
            when (method.name) {
                "getMediaItemCount" -> count
                "getPlaybackState" -> state
                "getPlayWhenReady" -> playWhenReady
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

        fun toggle() = player.toggleWidgetPlayback()
        fun showsPause(playing: Boolean? = null) = player.widgetPlaybackRequested(playing)
    }
}
