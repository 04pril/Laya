package com.my.kizzy.gateway

import io.ktor.client.plugins.HttpRequestTimeoutException
import io.ktor.client.plugins.ResponseException
import kotlinx.atomicfu.atomic
import kotlinx.atomicfu.locks.SynchronizedObject
import kotlinx.atomicfu.locks.synchronized
import kotlinx.coroutines.CancellationException
import kotlinx.io.IOException
import kotlinx.serialization.SerializationException
import kotlin.concurrent.Volatile

internal enum class DiscordSession { NONE, READY, RESUMED }

internal data class DiscordDisconnect(val at: Long, val description: String)

internal fun discordGatewaySnapshot(
    now: Long,
    socketUp: Boolean,
    session: DiscordSession,
    lastAckAt: Long?,
    disconnect: DiscordDisconnect?,
    drop: DiscordDisconnect?,
): String {
    fun age(at: Long?) = at?.let { "${(now - it).coerceAtLeast(0)}ms" } ?: "none"
    return "socketUp=$socketUp session=$session ackAge=${age(lastAckAt)} " +
        "lastDisconnect=${disconnect?.description ?: "none"} disconnectAge=${age(disconnect?.at)} " +
        "lastDrop=${drop?.description ?: "none"} dropAge=${age(drop?.at)}"
}

internal fun discordFailure(error: Throwable): String {
    val classification = when (error) {
        is HttpRequestTimeoutException -> "timeout"
        is ResponseException -> "http_${error.response.status.value}"
        is SerializationException -> "invalid_response"
        is IOException -> "io"
        is CancellationException -> "cancelled"
        else -> "unexpected"
    }
    return "${error::class.simpleName ?: "Throwable"}/$classification"
}

internal fun discordClose(code: Short?, reason: String?): String {
    // Close reasons are peer-provided; unknown text can include secrets.
    val safeReason = when (val text = reason?.removeSuffix(".")) {
        null, "" -> "none"
        "Client closed", "Normal closure", "Unknown error", "Unknown opcode", "Decode error",
        "Not authenticated", "Authentication failed", "Already authenticated", "Invalid seq",
        "Rate limited", "Session timed out", "Invalid shard", "Sharding required",
        "Invalid API version", "Invalid intent(s)", "Disallowed intent(s)" -> text
        else -> "redacted"
    }
    return "closed code=${code ?: "none"} reason=$safeReason"
}

/**
 * Frequent reconnects would push everything else out of the track log if written out in full.
 */
internal class DiscordGatewayLog(
    private val clock: () -> Long,
    private val streakGapMs: Long,
    private val log: (String) -> Unit,
) {
    private val lock = SynchronizedObject()
    private val seen = mutableSetOf<String>()
    private var attempt = 0
    private var lastAttemptAt: Long? = null
    private var previousReachedSession = false
    private var reachedSession = false
    private var written = true

    fun connecting() {
        val number = synchronized(lock) {
            val now = clock()
            attempt = if (lastAttemptAt?.let { now - it <= streakGapMs } == true) attempt + 1 else 1
            lastAttemptAt = now
            previousReachedSession = reachedSession
            reachedSession = false
            written = attempt <= FULL_ATTEMPTS || attempt.countOneBits() == 1
            seen.clear()
            attempt
        }
        event("connecting attempt=$number")
    }

    fun session(session: DiscordSession) {
        synchronized(lock) {
            reachedSession = true
            if (!previousReachedSession) written = true
        }
        event(session.name)
    }

    fun event(event: String) {
        if (synchronized(lock) { written && seen.add(event) }) log("Discord gateway $event")
    }

    fun clientClosed() = log("Discord gateway client_closed")

    fun authenticationRefused() = log("Discord gateway retries_stopped reason=authentication_refused")

    private companion object {
        const val FULL_ATTEMPTS = 8
    }
}

internal enum class DiscordPushOutcome(val text: String) {
    SENT("frame_sent"),
    DUPLICATE("already_delivered"),
    TIMEOUT("session_wait_timeout"),
    RPC_CLOSED("failed stage=waiting_for_session error=rpc_closed"),
    AUTHENTICATION_REFUSED("failed stage=waiting_for_session error=authentication_refused"),
    SOCKET_DOWN("failed stage=socket_send error=socket_down"),
}

internal enum class DiscordPushStage(val text: String) {
    PREPARE("prepare"),
    ASSET_UPLOAD("asset_upload"),
    WAITING_FOR_SESSION("waiting_for_session"),
    SOCKET_SEND("socket_send"),
}

class DiscordPresencePush internal constructor(
    private val id: Long,
    private val log: (String) -> Unit,
) {
    @Volatile
    private var superseded = false
    private val finished = atomic(false)
    internal var stage = DiscordPushStage.PREPARE
    internal var outcome: DiscordPushOutcome? = null

    internal fun started(snapshot: String) = log("Discord push #$id $snapshot")

    internal fun assetFallback(error: Throwable?, status: Int?) {
        if (error !is CancellationException) {
            val http = status?.let { " http=$it" }.orEmpty()
            log("Discord push #$id asset_fallback error=${error?.let(::discordFailure) ?: "no_asset"}$http")
        }
    }

    fun markSuperseded() {
        superseded = true
    }

    fun finish(error: Throwable?, cancelled: Boolean) {
        if (!finished.compareAndSet(false, true)) return
        val result = outcome?.text ?: when {
            cancelled -> if (superseded) "superseded" else "cancelled"
            error != null -> "failed stage=${stage.text} error=${discordFailure(error)}"
            else -> "failed stage=${stage.text} error=no_outcome"
        }
        log("Discord push #$id $result")
    }
}
