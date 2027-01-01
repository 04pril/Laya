package com.music.laya.connect

import com.music.laya.data.model.QueueEntryIdentity

class ConnectHandoff(
    private val newId: () -> String,
    private val timeoutMs: Long = DEFAULT_TIMEOUT_MS,
) {
    sealed interface Phase {
        data object Idle : Phase
        data class Pushing(
            val id: String,
            val peer: String,
            val startedAtMs: Long,
            val localEntry: QueueEntryIdentity?,
        ) : Phase
        data class Pulling(val id: String, val peer: String, val startedAtMs: Long) : Phase
    }

    sealed interface Outcome {
        data class MovedTo(val peer: String) : Outcome
        data class MovedHere(val peer: String) : Outcome
        data class Failed(val peer: String, val reason: String) : Outcome
    }

    sealed interface Effect {
        data class Send(val peer: String, val message: ConnectMessage) : Effect
        data class Apply(val peer: String, val id: String, val playback: ConnectPlayback) : Effect
        data class PauseHere(val localEntry: QueueEntryIdentity? = null) : Effect
        data class Notify(val outcome: Outcome) : Effect
    }

    var phase: Phase = Phase.Idle
        private set

    val busy: Boolean get() = phase != Phase.Idle || applying != null

    private var applying: Effect.Apply? = null
    private var applyDisconnected = false

    fun push(peer: String, playback: ConnectPlayback?, nowMs: Long): List<Effect> {
        if (busy) return listOf(Effect.Notify(Outcome.Failed(peer, ConnectReason.BUSY)))
        if (playback?.track == null) return listOf(Effect.Notify(Outcome.Failed(peer, ConnectReason.NOTHING_PLAYING)))
        val id = newId()
        phase = Phase.Pushing(id, peer, nowMs, playback.localEntry)
        return listOf(Effect.Send(peer, ConnectMessage.Handoff(id, playback)))
    }

    fun pull(peer: String, nowMs: Long): List<Effect> {
        if (busy) return listOf(Effect.Notify(Outcome.Failed(peer, ConnectReason.BUSY)))
        val id = newId()
        phase = Phase.Pulling(id, peer, nowMs)
        return listOf(Effect.Send(peer, ConnectMessage.HandoffRequest(id)))
    }

    fun onMessage(
        peer: String,
        message: ConnectMessage,
        nowMs: Long,
        localPlayback: () -> ConnectPlayback?,
        canReceive: () -> String? = { null },
    ): List<Effect> = when (message) {
        is ConnectMessage.Handoff -> onHandoff(peer, message, canReceive)
        is ConnectMessage.HandoffRequest -> onRequest(peer, message, nowMs, localPlayback)
        is ConnectMessage.HandoffResult -> onResult(peer, message)
        else -> emptyList()
    }

    private fun onHandoff(peer: String, message: ConnectMessage.Handoff, canReceive: () -> String?): List<Effect> {
        val current = phase
        val solicited = current is Phase.Pulling && current.id == message.id && current.peer == peer
        if (applying != null || (!solicited && busy)) {
            return listOf(Effect.Send(peer, ConnectMessage.HandoffResult(message.id, ok = false, reason = ConnectReason.BUSY)))
        }
        val refusal = canReceive() ?: if (message.playback.track == null) ConnectReason.NOTHING_PLAYING else null
        if (refusal != null) {
            if (solicited) phase = Phase.Idle
            return buildList {
                add(Effect.Send(peer, ConnectMessage.HandoffResult(message.id, ok = false, reason = refusal)))
                if (solicited) add(Effect.Notify(Outcome.Failed(peer, refusal)))
            }
        }
        val apply = Effect.Apply(peer, message.id, message.playback)
        applying = apply
        applyDisconnected = false
        return listOf(apply)
    }

    private fun onRequest(
        peer: String,
        message: ConnectMessage.HandoffRequest,
        nowMs: Long,
        localPlayback: () -> ConnectPlayback?,
    ): List<Effect> {
        if (busy) {
            return listOf(Effect.Send(peer, ConnectMessage.HandoffResult(message.id, ok = false, reason = ConnectReason.BUSY)))
        }
        val playback = localPlayback()
        if (playback?.track == null) {
            return listOf(
                Effect.Send(peer, ConnectMessage.HandoffResult(message.id, ok = false, reason = ConnectReason.NOTHING_PLAYING)),
            )
        }
        phase = Phase.Pushing(message.id, peer, nowMs, playback.localEntry)
        return listOf(Effect.Send(peer, ConnectMessage.Handoff(message.id, playback)))
    }

    private fun onResult(peer: String, message: ConnectMessage.HandoffResult): List<Effect> {
        val current = phase
        val matches = when (current) {
            is Phase.Pushing -> current.id == message.id && current.peer == peer
            is Phase.Pulling -> current.id == message.id && current.peer == peer
            Phase.Idle -> false
        }
        if (!matches) return emptyList()
        phase = Phase.Idle
        val reason = message.reason ?: ConnectReason.FAILED
        return when {
            current is Phase.Pushing && message.ok ->
                listOf(Effect.PauseHere(current.localEntry), Effect.Notify(Outcome.MovedTo(peer)))
            else -> listOf(Effect.Notify(Outcome.Failed(peer, reason)))
        }
    }

    fun applied(id: String, ok: Boolean, reason: String? = null): List<Effect> {
        val incoming = applying?.takeIf { it.id == id } ?: return emptyList()
        applying = null
        if (applyDisconnected) return if (ok) listOf(Effect.PauseHere()) else emptyList()
        val peer = incoming.peer
        val current = phase
        val solicited = current is Phase.Pulling && current.id == id
        if (solicited) phase = Phase.Idle
        val result = ConnectMessage.HandoffResult(id, ok, if (ok) null else reason ?: ConnectReason.FAILED)
        return buildList {
            add(Effect.Send(peer, result))
            add(Effect.Notify(if (ok) Outcome.MovedHere(peer) else Outcome.Failed(peer, reason ?: ConnectReason.FAILED)))
        }
    }

    fun tick(nowMs: Long): List<Effect> {
        val (peer, started) = when (val current = phase) {
            is Phase.Pushing -> current.peer to current.startedAtMs
            is Phase.Pulling -> current.peer to current.startedAtMs
            Phase.Idle -> return emptyList()
        }
        if (nowMs - started < timeoutMs) return emptyList()
        phase = Phase.Idle
        return listOf(Effect.Notify(Outcome.Failed(peer, ConnectReason.TIMEOUT)))
    }

    fun disconnected(peer: String): List<Effect> {
        if (applying?.peer == peer) applyDisconnected = true
        val pendingPeer = when (val current = phase) {
            is Phase.Pushing -> current.peer
            is Phase.Pulling -> current.peer
            Phase.Idle -> null
        }
        if (pendingPeer != peer) return emptyList()
        phase = Phase.Idle
        return listOf(Effect.Notify(Outcome.Failed(peer, ConnectReason.DISCONNECTED)))
    }

    companion object {
        const val DEFAULT_TIMEOUT_MS = 20_000L
    }
}
