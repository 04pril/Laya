package com.music.laya.playback

import android.os.Bundle
import android.os.SystemClock
import java.util.concurrent.atomic.AtomicLong

internal const val EXTRA_PLAY_TAP_ID = "laya.playTap.id"
internal const val EXTRA_PLAY_TAP_AT = "laya.playTap.elapsedMs"

data class PlaybackTap(val id: Long, val startedAt: Long) {
    companion object {
        private val sequence = AtomicLong()
        fun now() = PlaybackTap(nextId(), SystemClock.elapsedRealtime())
        internal fun nextId(): Long = sequence.incrementAndGet()
        internal fun from(args: Bundle): PlaybackTap? = args.getLong(EXTRA_PLAY_TAP_ID)
            .takeIf { it > 0 }
            ?.let { PlaybackTap(it, args.getLong(EXTRA_PLAY_TAP_AT)) }
    }
}

internal class PlaybackMetrics(
    private val now: () -> Long,
    private val nextId: () -> Long,
    private val report: (Event) -> Unit,
) {
    enum class Trigger { TAP, TRANSITION, SEEK, OUT_OF_BUFFER_SEEK }
    enum class Input { COLD, DISK_HIT, DOWNLOADED, LOCAL, BUFFERED }
    enum class Stage { PREPARED, RESOLVED, FIRST_BYTE, AUDIBLE, RAPID_SKIP, REBUFFER, TRACK_END }

    data class Event(
        val stage: Stage,
        val mediaId: String,
        val tapId: Long,
        val seekId: Long?,
        val trigger: Trigger,
        val input: Input?,
        val route: String,
        val elapsedMs: Long,
        val queuePreparedMs: Long?,
        val resolverDoneMs: Long?,
        val firstByteMs: Long?,
        val rebufferCount: Int,
        val rebufferMs: Long,
    )

    private data class Attempt(
        val id: Long,
        val startedAt: Long,
        val trigger: Trigger,
        var input: Input? = null,
        var prepared: Long? = null,
        var resolved: Long? = null,
        var firstByte: Long? = null,
        var audible: Boolean = false,
    )

    private data class Track(
        val mediaId: String,
        val uri: String?,
        val tapId: Long,
        val route: String,
        val downloaded: Boolean,
        var attempt: Attempt,
        var heard: Boolean = false,
        var bufferingSince: Long? = null,
        var rebufferCount: Int = 0,
        var rebufferMs: Long = 0,
    )

    private var track: Track? = null

    @Synchronized
    fun start(mediaId: String, uri: String?, route: String, tap: PlaybackTap?, downloaded: Boolean = false) {
        finish()
        val id = tap?.id ?: nextId()
        track = Track(mediaId, uri, id, route, downloaded, Attempt(id, tap?.startedAt ?: now(),
            if (tap == null) Trigger.TRANSITION else Trigger.TAP))
    }

    @Synchronized
    fun hasTrack(mediaId: String): Boolean = track?.mediaId == mediaId

    @Synchronized
    fun seek(mediaId: String, outOfBuffer: Boolean) {
        val current = track?.takeIf { it.mediaId == mediaId } ?: return
        endBuffering(current)
        current.attempt = Attempt(nextId(), now(),
            if (outOfBuffer) Trigger.OUT_OF_BUFFER_SEEK else Trigger.SEEK)
        prepared(mediaId)
    }

    @Synchronized
    fun open(mediaId: String?, uri: String): Long? {
        val current = track?.takeIf { if (mediaId != null) it.mediaId == mediaId else it.uri == uri } ?: return null
        return current.attempt.takeUnless { it.firstByte != null || it.audible }?.id
    }

    @Synchronized
    fun prepared(mediaId: String) {
        val current = track?.takeIf { it.mediaId == mediaId && it.attempt.prepared == null } ?: return
        current.attempt.prepared = elapsed(current)
        emit(current, Stage.PREPARED)
    }

    @Synchronized
    fun resolved(id: Long) {
        val current = track?.takeIf { it.attempt.id == id && it.attempt.resolved == null } ?: return
        current.attempt.resolved = elapsed(current)
        emit(current, Stage.RESOLVED)
    }

    @Synchronized
    fun firstByte(id: Long, input: Input) {
        val current = track?.takeIf { it.attempt.id == id && it.attempt.firstByte == null } ?: return
        current.attempt.input = if (input == Input.LOCAL && current.downloaded) Input.DOWNLOADED else input
        current.attempt.firstByte = elapsed(current)
        emit(current, Stage.FIRST_BYTE)
    }

    @Synchronized
    fun audible(mediaId: String, advancedAt: Long = now()) {
        val current = track?.takeIf { it.mediaId == mediaId && !it.attempt.audible } ?: return
        if (advancedAt < current.attempt.startedAt) return
        current.heard = true
        current.attempt.audible = true
        if (current.attempt.input == null) current.attempt.input = Input.BUFFERED
        emit(current, Stage.AUDIBLE, advancedAt - current.attempt.startedAt)
    }

    @Synchronized
    fun buffering(mediaId: String, buffering: Boolean) {
        val current = track?.takeIf { it.mediaId == mediaId } ?: return
        if (!buffering) {
            endBuffering(current)
        } else if (current.heard && current.attempt.audible && current.bufferingSince == null) {
            current.bufferingSince = now()
            current.rebufferCount++
        }
    }

    @Synchronized
    fun finish() {
        val current = track ?: return
        endBuffering(current)
        emit(current, if (current.heard) Stage.TRACK_END else Stage.RAPID_SKIP)
        track = null
    }

    private fun endBuffering(current: Track) {
        val started = current.bufferingSince ?: return
        current.rebufferMs += (now() - started).coerceAtLeast(0)
        current.bufferingSince = null
        emit(current, Stage.REBUFFER)
    }

    private fun elapsed(current: Track): Long = (now() - current.attempt.startedAt).coerceAtLeast(0)

    private fun emit(current: Track, stage: Stage, elapsedMs: Long = elapsed(current)) {
        val attempt = current.attempt
        report(Event(stage, current.mediaId, current.tapId, attempt.id.takeIf { it != current.tapId },
            attempt.trigger, attempt.input, current.route, elapsedMs, attempt.prepared, attempt.resolved,
            attempt.firstByte, current.rebufferCount, current.rebufferMs))
    }
}
