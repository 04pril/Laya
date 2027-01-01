package com.music.laya.connect

import android.content.ComponentName
import android.content.Context
import androidx.media3.common.Player
import androidx.media3.session.MediaController
import androidx.media3.session.SessionToken
import com.music.laya.data.listentogether.ListenTogether
import com.music.laya.data.model.QueueEntryIdentity
import com.music.laya.data.model.queueEntryIdentityAt
import com.music.laya.playback.PlaybackService
import com.music.laya.playback.QueueCoordinator.asQueueEntry
import com.music.laya.playback.QueueShuffle
import com.music.laya.playback.beginRadioQueue
import com.music.laya.playback.currentQueueEntryIdentity
import com.music.laya.playback.queueEntryId
import com.music.laya.playback.toMediaItem
import com.music.laya.playback.toQueueSong
import com.music.laya.playback.toSong
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.guava.await
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

internal class AndroidConnectPlayer(private val context: Context) : ConnectPlayer {
    private val connection = Mutex()
    private var released = false
    private var controller: MediaController? = null
    private val ticks = MutableSharedFlow<Unit>(extraBufferCapacity = 1)
    override val changes: Flow<Unit> = ticks

    private val listener = object : Player.Listener {
        override fun onEvents(player: Player, events: Player.Events) {
            if (events.containsAny(
                    Player.EVENT_IS_PLAYING_CHANGED,
                    // Pausing while buffering leaves isPlaying false throughout.
                    Player.EVENT_PLAY_WHEN_READY_CHANGED,
                    Player.EVENT_PLAYBACK_STATE_CHANGED,
                    Player.EVENT_MEDIA_ITEM_TRANSITION,
                    Player.EVENT_POSITION_DISCONTINUITY,
                    Player.EVENT_TIMELINE_CHANGED,
                )
            ) {
                ticks.tryEmit(Unit)
            }
        }
    }

    private suspend fun controller(): MediaController? = connection.withLock {
        if (released) return@withLock null
        controller?.takeIf { it.isConnected }?.let { return@withLock it }
        controller?.release()
        controller = null
        val token = SessionToken(context, ComponentName(context, PlaybackService::class.java))
        val future = MediaController.Builder(context, token).buildAsync()
        try {
            val built = withTimeoutOrNull(CONNECT_TIMEOUT_MS) { future.await() } ?: return@withLock null
            if (released) return@withLock null
            built.addListener(listener)
            controller = built
            built
        } catch (failure: CancellationException) {
            throw failure
        } catch (_: Exception) {
            null
        } finally {
            if (controller == null) MediaController.releaseFuture(future)
        }
    }

    suspend fun release() = withContext(Dispatchers.Main) {
        released = true
        connection.withLock {
            controller?.removeListener(listener)
            controller?.release()
            controller = null
        }
    }

    override suspend fun snapshot(): ConnectPlayback? = withContext(Dispatchers.Main) {
        val player = controller() ?: return@withContext null
        val count = player.mediaItemCount
        if (count == 0) return@withContext null
        val index = player.currentMediaItemIndex.coerceIn(0, count - 1)
        val from = (index - ConnectPlayback.MAX_QUEUE).coerceAtLeast(0)
        val to = (index + ConnectPlayback.MAX_AHEAD + 1).coerceAtMost(count)
        ConnectTracks.snapshot(
            queue = (from until to).map { player.getMediaItemAt(it).toSong() },
            index = index - from,
            isPlaying = player.isPlaying || (player.playWhenReady && player.playbackState == Player.STATE_BUFFERING),
            positionMs = player.currentPosition.coerceAtLeast(0),
            currentDurationMs = player.duration.takeIf { it > 0 } ?: 0L,
            shuffle = QueueShuffle.enabled.value,
        )?.copy(localEntry = player.currentQueueEntryIdentity())
    }

    override suspend fun sendBlocker(): String? = withContext(Dispatchers.Main) {
        refusal()?.let { return@withContext it }
        val player = controller() ?: return@withContext ConnectReason.UNAVAILABLE
        refusal()?.let { return@withContext it }
        val item = player.currentMediaItem ?: return@withContext ConnectReason.NOTHING_PLAYING
        if (ConnectTracks.isShareable(item.toSong())) null else ConnectReason.LOCAL_TRACK
    }

    override fun refusal(): String? = if (ListenTogether.state.value.inParty) ConnectReason.IN_PARTY else null

    override suspend fun apply(playback: ConnectPlayback): String? {
        val safe = ConnectTracks.sanitizeIncoming(playback) ?: return ConnectReason.LOCAL_TRACK
        val items = withContext(Dispatchers.Default) {
            safe.queue.map { it.toQueueSong().let { song -> song.asQueueEntry(song.queueTier).toMediaItem() } }
        }
        val target = queueEntryIdentityAt(items, safe.index, { it.mediaId }, { it.queueEntryId })
            ?: return ConnectReason.LOCAL_TRACK
        var appliedOnMain = false
        return try {
            withContext(Dispatchers.Main) {
                val player = controller() ?: return@withContext ConnectReason.UNAVAILABLE
                refusal()?.let { return@withContext it }
                // This fork clears its service-owned bounded queue through the existing radio reset.
                try {
                    player.beginRadioQueue()
                } catch (failure: CancellationException) {
                    throw failure
                } catch (_: Exception) {
                    return@withContext ConnectReason.UNAVAILABLE
                }
                refusal()?.let { return@withContext it }
                var started = false
                try {
                    player.setMediaItems(items, safe.index, safe.positionMs)
                    player.prepare()
                    // An explicit handoff starts the receiver even when the sender was paused.
                    player.play()
                    var sawTarget = player.currentQueueEntryIdentity() == target
                    val failure = withTimeoutOrNull(APPLY_TIMEOUT_MS) {
                        while (player.isConnected && player.playerError == null) {
                            refusal()?.let { return@withTimeoutOrNull it }
                            if (player.currentQueueEntryIdentity() == target) {
                                sawTarget = true
                                if (player.isPlaying) return@withTimeoutOrNull ""
                            } else if (sawTarget) {
                                return@withTimeoutOrNull ConnectReason.FAILED
                            }
                            delay(100)
                        }
                        ConnectReason.FAILED
                    } ?: ConnectReason.TIMEOUT
                    if (failure.isEmpty()) {
                        started = true
                        appliedOnMain = true
                        null
                    } else {
                        failure
                    }
                } catch (failure: CancellationException) {
                    throw failure
                } catch (_: Exception) {
                    ConnectReason.FAILED
                } finally {
                    if (!started && refusal() == null && player.isConnected && player.currentQueueEntryIdentity() == target) {
                        player.pause()
                        if (player.playbackState == Player.STATE_BUFFERING || player.playbackState == Player.STATE_IDLE) {
                            player.stop()
                        }
                    }
                }
            }
        } catch (failure: CancellationException) {
            if (appliedOnMain) {
                withContext(NonCancellable + Dispatchers.Main) {
                    val player = controller()
                    if (player != null && refusal() == null && player.isConnected && player.currentQueueEntryIdentity() == target) {
                        player.pause()
                    }
                }
            }
            throw failure
        }
    }

    override suspend fun pause(localEntry: QueueEntryIdentity?) = withContext(Dispatchers.Main) {
        if (refusal() != null) return@withContext
        val player = controller() ?: return@withContext
        if (refusal() != null) return@withContext
        if (localEntry != null && player.currentQueueEntryIdentity() != localEntry) return@withContext
        player.pause()
    }

    override suspend fun control(action: ConnectAction, positionMs: Long?) = withContext(Dispatchers.Main) {
        if (refusal() != null) return@withContext
        val player = controller() ?: return@withContext
        if (refusal() != null) return@withContext
        when (action) {
            ConnectAction.PLAY -> player.play()
            ConnectAction.PAUSE -> player.pause()
            ConnectAction.NEXT -> player.seekToNext()
            ConnectAction.PREVIOUS -> player.seekToPrevious()
            ConnectAction.SEEK -> positionMs?.let { player.seekTo(it.coerceAtLeast(0)) }
        }
    }

    private companion object {
        const val CONNECT_TIMEOUT_MS = 5_000L
        const val APPLY_TIMEOUT_MS = 15_000L
    }
}
