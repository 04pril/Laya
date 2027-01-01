package com.music.laya.connect

import com.music.laya.connect.ConnectHandoff.Effect
import com.music.laya.connect.ConnectHandoff.Outcome
import com.music.laya.connect.ConnectHandoff.Phase
import com.music.laya.data.listentogether.PartyTrack
import com.music.laya.data.model.QueueEntryIdentity
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue

class ConnectHandoffTest {
    private var ids = 0
    private fun machine() = ConnectHandoff(newId = { "h${++ids}" }, timeoutMs = 1_000)
    private val entry = QueueEntryIdentity("v1", "id", 1)
    private val playback =
        ConnectPlayback(listOf(PartyTrack("v1", "One")), 0, isPlaying = true, positionMs = 30_000, localEntry = entry)

    @Test
    fun pushPausesOnlyAfterReceiverReportsSuccess() {
        val m = machine()
        assertEquals(listOf<Effect>(Effect.Send("pc", ConnectMessage.Handoff("h1", playback))), m.push("pc", playback, 0))
        assertEquals(Phase.Pushing("h1", "pc", 0, entry), m.phase)
        val done = m.onMessage("pc", ConnectMessage.HandoffResult("h1", ok = true), 10, { null })
        assertEquals(listOf(Effect.PauseHere(entry), Effect.Notify(Outcome.MovedTo("pc"))), done)
        assertEquals(Phase.Idle, m.phase)
    }

    @Test
    fun refusedPushKeepsPlayingHere() {
        val m = machine()
        m.push("pc", playback, 0)
        val done = m.onMessage("pc", ConnectMessage.HandoffResult("h1", ok = false, reason = ConnectReason.IN_PARTY), 5, { null })
        assertEquals(listOf<Effect>(Effect.Notify(Outcome.Failed("pc", ConnectReason.IN_PARTY))), done)
        assertEquals(Phase.Idle, m.phase)
    }

    @Test
    fun nothingToPushIsReportedWithoutSending() {
        val m = machine()
        val failure = listOf<Effect>(Effect.Notify(Outcome.Failed("pc", ConnectReason.NOTHING_PLAYING)))
        assertEquals(failure, m.push("pc", null, 0))
        assertEquals(Phase.Idle, m.phase)
        assertEquals(failure, m.push("pc", ConnectPlayback(), 0))
    }

    @Test
    fun resultsForAnotherHandoffOrPeerAreIgnored() {
        val m = machine()
        m.push("pc", playback, 0)
        assertTrue(m.onMessage("pc", ConnectMessage.HandoffResult("other", ok = true), 1, { null }).isEmpty())
        assertTrue(m.onMessage("phone", ConnectMessage.HandoffResult("h1", ok = true), 1, { null }).isEmpty())
        assertIs<Phase.Pushing>(m.phase)
    }

    @Test
    fun unansweredHandoffTimesOut() {
        val m = machine()
        m.push("pc", playback, 100)
        assertTrue(m.tick(1_099).isEmpty())
        assertEquals(listOf<Effect>(Effect.Notify(Outcome.Failed("pc", ConnectReason.TIMEOUT))), m.tick(1_100))
        assertEquals(Phase.Idle, m.phase)
        assertTrue(m.onMessage("pc", ConnectMessage.HandoffResult("h1", ok = true), 2_000, { null }).isEmpty())
    }

    @Test
    fun losingPeerFailsHandoff() {
        val m = machine()
        m.pull("pc", 0)
        assertTrue(m.disconnected("phone").isEmpty())
        assertEquals(listOf<Effect>(Effect.Notify(Outcome.Failed("pc", ConnectReason.DISCONNECTED))), m.disconnected("pc"))
        assertEquals(Phase.Idle, m.phase)
    }

    @Test
    fun receivingPushAppliesAndAnswersOncePlaybackStarts() {
        val m = machine()
        val apply = m.onMessage("phone", ConnectMessage.Handoff("x", playback), 0, { null })
        assertEquals(listOf<Effect>(Effect.Apply("phone", "x", playback)), apply)
        assertEquals(
            listOf(
                Effect.Send("phone", ConnectMessage.HandoffResult("x", ok = true)),
                Effect.Notify(Outcome.MovedHere("phone")),
            ),
            m.applied("x", ok = true),
        )
        assertTrue(m.applied("x", ok = true).isEmpty())
    }

    @Test
    fun anotherIncomingHandoffIsBusyUntilTheFirstApplyFinishes() {
        val m = machine()
        val first = ConnectMessage.Handoff("x", playback)
        val second = ConnectMessage.Handoff("y", playback)
        assertEquals(listOf(Effect.Apply("phone", "x", playback)), m.onMessage("phone", first, 0, { null }))
        val busy = Effect.Send("pc", ConnectMessage.HandoffResult("y", ok = false, reason = ConnectReason.BUSY))
        assertEquals(listOf(busy), m.onMessage("pc", second, 1, { null }))
        m.disconnected("phone")
        assertEquals(listOf(busy), m.onMessage("pc", second, 2, { null }))
        assertEquals(listOf<Effect>(Effect.PauseHere()), m.applied("x", ok = true))
        assertEquals(listOf(Effect.Apply("pc", "y", playback)), m.onMessage("pc", second, 3, { null }))
        m.disconnected("pc")
        assertTrue(m.applied("y", ok = false, reason = ConnectReason.DISCONNECTED).isEmpty())
    }

    @Test
    fun failedApplyIsReportedToSender() {
        val m = machine()
        m.onMessage("phone", ConnectMessage.Handoff("x", playback), 0, { null })
        val effects = m.applied("x", ok = false, reason = ConnectReason.UNAVAILABLE)
        assertEquals(Effect.Send("phone", ConnectMessage.HandoffResult("x", ok = false, reason = ConnectReason.UNAVAILABLE)), effects[0])
    }

    @Test
    fun deviceThatMayNotReceiveRefusesWithItsReason() {
        val m = machine()
        val effects = m.onMessage("phone", ConnectMessage.Handoff("x", playback), 0, { null }, canReceive = { ConnectReason.IN_PARTY })
        assertEquals(listOf<Effect>(Effect.Send("phone", ConnectMessage.HandoffResult("x", ok = false, reason = ConnectReason.IN_PARTY))), effects)
    }

    @Test
    fun pushArrivingMidHandoffIsRefusedAsBusy() {
        val m = machine()
        m.push("pc", playback, 0)
        val effects = m.onMessage("phone", ConnectMessage.Handoff("x", playback), 1, { null })
        assertEquals(listOf<Effect>(Effect.Send("phone", ConnectMessage.HandoffResult("x", ok = false, reason = ConnectReason.BUSY))), effects)
        assertIs<Phase.Pushing>(m.phase)
        assertEquals(listOf<Effect>(Effect.Notify(Outcome.Failed("tv", ConnectReason.BUSY))), m.pull("tv", 2))
    }

    @Test
    fun pullAsksReceivesAppliesAndAnswers() {
        val m = machine()
        assertEquals(listOf<Effect>(Effect.Send("pc", ConnectMessage.HandoffRequest("h1"))), m.pull("pc", 0))
        val apply = m.onMessage("pc", ConnectMessage.Handoff("h1", playback), 5, { null })
        assertEquals(listOf<Effect>(Effect.Apply("pc", "h1", playback)), apply)
        val answered = m.applied("h1", ok = true)
        assertEquals(Effect.Send("pc", ConnectMessage.HandoffResult("h1", ok = true)), answered[0])
        assertEquals(Phase.Idle, m.phase)
    }

    @Test
    fun pullFromDeviceWithNothingPlayingFails() {
        val m = machine()
        m.pull("pc", 0)
        val effects = m.onMessage("pc", ConnectMessage.HandoffResult("h1", ok = false, reason = ConnectReason.NOTHING_PLAYING), 3, { null })
        assertEquals(listOf<Effect>(Effect.Notify(Outcome.Failed("pc", ConnectReason.NOTHING_PLAYING))), effects)
        assertEquals(Phase.Idle, m.phase)
    }

    @Test
    fun answeringRequestSendsPlaybackAndWaitsForResult() {
        val m = machine()
        val effects = m.onMessage("phone", ConnectMessage.HandoffRequest("r"), 7, { playback })
        assertEquals(listOf<Effect>(Effect.Send("phone", ConnectMessage.Handoff("r", playback))), effects)
        assertEquals(Phase.Pushing("r", "phone", 7, entry), m.phase)
        val done = m.onMessage("phone", ConnectMessage.HandoffResult("r", ok = true), 9, { null })
        assertEquals(Effect.PauseHere(entry), done[0])
    }

    @Test
    fun requestWithNothingPlayingIsRefused() {
        val m = machine()
        val effects = m.onMessage("phone", ConnectMessage.HandoffRequest("r"), 0, { null })
        assertEquals(
            listOf<Effect>(Effect.Send("phone", ConnectMessage.HandoffResult("r", ok = false, reason = ConnectReason.NOTHING_PLAYING))),
            effects,
        )
        assertEquals(Phase.Idle, m.phase)
    }
}
