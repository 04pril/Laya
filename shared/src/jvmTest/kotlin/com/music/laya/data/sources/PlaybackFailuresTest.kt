package com.music.laya.data.sources

import com.russhwolf.settings.MapSettings
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class PlaybackFailuresTest {
    @Test
    fun `a failed source is ruled out for that track only`() {
        val loveAttack = TrackMatcher.Target(title = "LOVE ATTACK", artist = "RESCENE")
        PlaybackFailures.record("qobuz-config", loveAttack)
        assertEquals(setOf("qobuz-config"), PlaybackFailures.ruledOut(TrackMatcher.Target(title = "Love Attack", artist = "RESCENE")))
        assertTrue(PlaybackFailures.ruledOut(TrackMatcher.Target(title = "LOVE ATTACK", artist = "Fhin")).isEmpty())
        assertTrue(PlaybackFailures.ruledOut(TrackMatcher.Target(title = "Other", artist = "RESCENE")).isEmpty())
    }

    @Test
    fun `a soundtrack's source note does not split the track`() {
        PlaybackFailures.record("qobuz-config", TrackMatcher.Target(title = "Across the Stars (From \"Star Wars\"/Score)", artist = "John Williams"))
        assertEquals(setOf("qobuz-config"), PlaybackFailures.ruledOut(TrackMatcher.Target(title = "Across the Stars", artist = "John Williams")))
    }

    @Test
    fun `session and proven failures expire independently`() {
        val settings = MapSettings()
        val start = 1_000L
        var now = start
        val history = PlaybackFailureHistory { now }
        history.install(settings)
        val track = TrackMatcher.Target("Failure expiry", "Artist")
        history.record("session", track)
        history.record("proven", track)
        history.keep("proven", track)
        val hour = 3_600_000L
        now = start + hour - 1
        assertEquals(setOf("session", "proven"), history.ruledOut(track))
        now++
        assertEquals(setOf("proven"), history.ruledOut(track))

        val reloaded = PlaybackFailureHistory { now }
        reloaded.install(settings)
        now = start + 48 * hour - 1
        assertEquals(setOf("proven"), reloaded.ruledOut(track))
        now++
        assertTrue(reloaded.ruledOut(track).isEmpty())
        assertTrue(PlaybackFailureHistory { now }.also { it.install(settings) }.ruledOut(track).isEmpty())
    }
}
