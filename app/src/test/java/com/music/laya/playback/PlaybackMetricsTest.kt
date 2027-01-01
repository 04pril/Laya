package com.music.laya.playback

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class PlaybackMetricsTest {
    private var time = 100L
    private var nextId = 40L
    private val events = mutableListOf<PlaybackMetrics.Event>()
    private val metrics = PlaybackMetrics({ time }, { ++nextId }, events::add)

    @Test
    fun `tap timing includes preparation resolution first byte and actual audio`() {
        metrics.start("song", null, "HTTP/ALL", PlaybackTap(40, 90))
        metrics.prepared("song")
        val token = requireNotNull(metrics.open("song", "laya://watch?v=song"))
        time = 140
        metrics.resolved(token)
        time = 151
        metrics.firstByte(token, PlaybackMetrics.Input.COLD)
        time = 205
        metrics.audible("song", advancedAt = 200)

        val audible = events.last()
        assertEquals(PlaybackMetrics.Stage.AUDIBLE, audible.stage)
        assertEquals(40L, audible.tapId)
        assertEquals("HTTP/ALL", audible.route)
        assertEquals(10L, audible.queuePreparedMs)
        assertEquals(50L, audible.resolverDoneMs)
        assertEquals(61L, audible.firstByteMs)
        assertEquals(110L, audible.elapsedMs)
    }

    @Test
    fun `startup and seek buffering are excluded from per-track rebuffer totals`() {
        metrics.start("song", null, "DIRECT/ALL", PlaybackTap(40, 90))
        metrics.buffering("song", true)
        time = 160
        metrics.audible("song")
        time = 200
        metrics.buffering("song", true)
        time = 205
        metrics.buffering("song", true)
        time = 230
        metrics.buffering("song", false)
        time = 250
        metrics.seek("song", outOfBuffer = true)
        metrics.buffering("song", true)
        time = 280
        metrics.buffering("song", false)
        metrics.audible("song")
        time = 300
        metrics.buffering("song", true)
        time = 325
        metrics.finish()

        val end = events.last()
        assertEquals(PlaybackMetrics.Stage.TRACK_END, end.stage)
        assertEquals(PlaybackMetrics.Trigger.OUT_OF_BUFFER_SEEK, end.trigger)
        assertEquals(41L, end.seekId)
        assertEquals(2, end.rebufferCount)
        assertEquals(55L, end.rebufferMs)
    }

    @Test
    fun `rapid skip drops the outgoing read and reports a disk hit without a resolver`() {
        metrics.start("song", null, "DIRECT/ALL", PlaybackTap(40, 90))
        val oldRead = requireNotNull(metrics.open("song", "laya://watch?v=song"))
        metrics.start("next", null, "DIRECT/ALL", PlaybackTap(41, 100))
        metrics.resolved(oldRead)
        metrics.firstByte(oldRead, PlaybackMetrics.Input.COLD)
        val read = requireNotNull(metrics.open("next", "laya://watch?v=next"))
        metrics.firstByte(read, PlaybackMetrics.Input.DISK_HIT)

        assertEquals(2, events.size)
        assertEquals(PlaybackMetrics.Stage.RAPID_SKIP, events.first().stage)
        assertEquals(PlaybackMetrics.Input.DISK_HIT, events.last().input)
        assertNull(events.last().resolverDoneMs)
    }
}
