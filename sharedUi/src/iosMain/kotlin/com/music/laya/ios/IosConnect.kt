package com.music.laya.ios

import androidx.compose.runtime.snapshotFlow
import com.music.laya.connect.ConnectAction
import com.music.laya.connect.ConnectDevice
import com.music.laya.connect.ConnectHandoff
import com.music.laya.connect.ConnectNode
import com.music.laya.connect.ConnectNotice
import com.music.laya.connect.ConnectPlatform
import com.music.laya.connect.ConnectPlayback
import com.music.laya.connect.ConnectPlayer
import com.music.laya.connect.ConnectReason
import com.music.laya.connect.ConnectState
import com.music.laya.connect.ConnectStorageException
import com.music.laya.connect.ConnectTracks
import com.music.laya.connect.IosConnectDiscovery
import com.music.laya.data.listentogether.ListenTogether
import com.music.laya.data.model.QueueEntryIdentity
import com.music.laya.data.model.entryIdentityAt
import com.music.laya.data.settings.AppSettings
import com.music.laya.sharedui.resources.Res
import com.music.laya.sharedui.resources.connect_failed
import com.music.laya.sharedui.resources.connect_moved_here
import com.music.laya.sharedui.resources.connect_moved_to
import com.music.laya.sharedui.resources.connect_reason_busy
import com.music.laya.sharedui.resources.connect_reason_declined
import com.music.laya.sharedui.resources.connect_reason_local
import com.music.laya.sharedui.resources.connect_reason_nothing
import com.music.laya.sharedui.resources.connect_reason_party
import com.music.laya.sharedui.resources.connect_reason_timeout
import com.music.laya.sharedui.resources.connect_reason_unavailable
import com.music.laya.sharedui.resources.connect_reason_version
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.MainScope
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.channelFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.jetbrains.compose.resources.getString
import platform.Foundation.NSUserDefaults
import platform.UIKit.UIDevice

internal object IosConnect {
    private const val PREFIX = "laya_connect_"
    private const val KEY_ENABLED = "${PREFIX}enabled"
    private val prefs = NSUserDefaults.standardUserDefaults
    private val scope = MainScope()
    private val lifecycle = Mutex()
    private val attachedPlayers = MutableStateFlow<IosPlayer?>(null)

    private val _enabled = MutableStateFlow(prefs.boolForKey(KEY_ENABLED))
    val enabled: StateFlow<Boolean> = _enabled.asStateFlow()
    private val _state = MutableStateFlow(ConnectState())
    val state: StateFlow<ConnectState> = _state.asStateFlow()
    val pickerOpen = MutableStateFlow(false)

    private var wanted = false
    private var node: ConnectNode? = null
    private var mirror: Job? = null

    fun attach(player: IosPlayer) {
        attachedPlayers.value = player
        reconcile()
    }

    fun setEnabled(on: Boolean) {
        prefs.setBool(on, forKey = KEY_ENABLED)
        _enabled.value = on
        reconcile()
    }

    fun retryStart() = reconcile()

    private fun reconcile() {
        wanted = enabled.value && attachedPlayers.value != null
        scope.launch {
            lifecycle.withLock {
                if (wanted) {
                    node?.let { existing ->
                        val current = existing.state.value
                        if (current.running || current.error != ConnectReason.UNAVAILABLE) {
                            existing.retryStart()
                            return@withLock
                        }
                        stopNode()
                    }
                    try {
                        IosConnectStore.preflight()
                        val created = ConnectNode(
                            store = IosConnectStore,
                            discovery = IosConnectDiscovery(),
                            player = IosConnectPlayer(attachedPlayers),
                            deviceName = UIDevice.currentDevice.name.takeIf { it.isNotBlank() } ?: "iPhone",
                            platform = ConnectPlatform.OTHER,
                        )
                        node = created
                        created.start()
                        mirror = scope.launch {
                            var lastNotice: Long? = null
                            created.state.collect { state ->
                                _state.value = state
                                val notice = state.notice
                                if (notice != null && notice.seq != lastNotice) {
                                    lastNotice = notice.seq
                                    IosPlayerHost.showMessage(noticeText(notice))
                                }
                            }
                        }
                    } catch (e: CancellationException) {
                        throw e
                    } catch (_: Exception) {
                        stopNode()
                        _state.value = ConnectState(error = ConnectReason.UNAVAILABLE)
                    }
                } else {
                    stopNode()
                    _state.value = ConnectState()
                }
            }
        }
    }

    private fun stopNode() {
        mirror?.cancel()
        mirror = null
        val previous = node
        node = null
        previous?.stop()
    }

    fun sendTo(id: String) = node?.sendTo(id)
    fun takeFrom(id: String) = node?.takeFrom(id)
    fun forget(id: String) {
        try {
            node?.forget(id)
        } catch (_: ConnectStorageException) {
            stopNode()
            _state.value = ConnectState(error = ConnectReason.UNAVAILABLE)
        }
    }
    fun control(id: String, action: ConnectAction, positionMs: Long? = null) = node?.control(id, action, positionMs)
    fun answerPairing(accept: Boolean) = node?.answerPairing(accept)
    fun cancelPairing() = node?.cancelPairing()
    fun positionOf(device: ConnectDevice): Long = node?.positionOf(device) ?: 0L

    private suspend fun noticeText(notice: ConnectNotice): String = when (val outcome = notice.outcome) {
        is ConnectHandoff.Outcome.MovedTo -> getString(Res.string.connect_moved_to, notice.peerName)
        is ConnectHandoff.Outcome.MovedHere -> getString(Res.string.connect_moved_here, notice.peerName)
        is ConnectHandoff.Outcome.Failed -> getString(Res.string.connect_failed, notice.peerName, reasonText(outcome.reason))
    }

    private suspend fun reasonText(reason: String): String = getString(
        when (reason) {
            ConnectReason.BUSY -> Res.string.connect_reason_busy
            ConnectReason.DECLINED -> Res.string.connect_reason_declined
            ConnectReason.TIMEOUT -> Res.string.connect_reason_timeout
            ConnectReason.NOTHING_PLAYING -> Res.string.connect_reason_nothing
            ConnectReason.LOCAL_TRACK -> Res.string.connect_reason_local
            ConnectReason.IN_PARTY -> Res.string.connect_reason_party
            ConnectReason.VERSION -> Res.string.connect_reason_version
            else -> Res.string.connect_reason_unavailable
        },
    )
}

private class IosConnectPlayer(private val attachedPlayers: StateFlow<IosPlayer?>) : ConnectPlayer {
    override suspend fun snapshot(): ConnectPlayback? = withContext(Dispatchers.Main.immediate) {
        val player = attachedPlayers.value ?: return@withContext null
        ConnectTracks.snapshot(
            queue = player.queue,
            index = player.index,
            isPlaying = player.connectIsPlaying,
            positionMs = player.position.positionMs,
            currentDurationMs = player.durationMs,
            shuffle = AppSettings.shuffleEnabled.value,
        )?.copy(localEntry = player.queue.entryIdentityAt(player.index))
    }

    override fun refusal(): String? = when {
        ListenTogether.state.value.inParty -> ConnectReason.IN_PARTY
        attachedPlayers.value == null -> ConnectReason.UNAVAILABLE
        else -> null
    }

    override suspend fun sendBlocker(): String? = withContext(Dispatchers.Main.immediate) {
        refusal()?.let { return@withContext it }
        val song = attachedPlayers.value?.song ?: return@withContext ConnectReason.NOTHING_PLAYING
        if (ConnectTracks.isShareable(song)) null else ConnectReason.LOCAL_TRACK
    }

    override suspend fun apply(playback: ConnectPlayback): String? {
        var entryId: String? = null
        var applied = false
        return try {
            withContext(Dispatchers.Main.immediate) {
                refusal()?.let { return@withContext it }
                val player = attachedPlayers.value ?: return@withContext ConnectReason.UNAVAILABLE
                val clean = ConnectTracks.sanitizeIncoming(playback) ?: return@withContext ConnectReason.LOCAL_TRACK
                val targetId = clean.track!!.videoId
                try {
                    val load = player.connectLoad(clean.queue, clean.index, clean.positionMs, clean.isPlaying)
                    entryId = load
                    val ready = withTimeoutOrNull(12_000) {
                        snapshotFlow {
                            when {
                                player.song?.queueEntryId != load || player.song?.videoId != targetId -> false
                                player.connectLoadFailed(load, clean.isPlaying) -> false
                                player.isLoading -> null
                                !clean.isPlaying -> true
                                player.isPlaying -> true
                                else -> null
                            }
                        }.first { it != null }
                    }
                    applied = ready == true
                    when (ready) {
                        true -> null
                        false -> ConnectReason.FAILED
                        null -> ConnectReason.TIMEOUT
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Exception) {
                    ConnectReason.FAILED
                } finally {
                    if (!applied && entryId != null && refusal() == null) {
                        player.connectPause(entryId!!)
                    }
                }
            }
        } catch (e: CancellationException) {
            if (applied && entryId != null) {
                withContext(NonCancellable + Dispatchers.Main.immediate) {
                    if (refusal() == null) attachedPlayers.value?.connectPause(entryId!!)
                }
            }
            throw e
        }
    }

    override suspend fun pause(localEntry: QueueEntryIdentity?) = withContext(Dispatchers.Main.immediate) {
        val current = attachedPlayers.value?.let { it.queue.entryIdentityAt(it.index) }
        if (localEntry != null && current != localEntry) return@withContext
        control(ConnectAction.PAUSE, null)
    }

    override suspend fun control(action: ConnectAction, positionMs: Long?) = withContext(Dispatchers.Main.immediate) {
        if (refusal() != null) return@withContext
        val player = attachedPlayers.value ?: return@withContext
        when (action) {
            ConnectAction.PLAY -> player.setPlaying(true)
            ConnectAction.PAUSE -> player.setPlaying(false)
            ConnectAction.NEXT -> player.next()
            ConnectAction.PREVIOUS -> player.previous()
            ConnectAction.SEEK -> if (positionMs != null) player.seekTo(positionMs.coerceAtLeast(0))
        }
        Unit
    }

    override val changes: Flow<Unit> = channelFlow {
        attachedPlayers.collectLatest { player ->
            if (player != null) {
                snapshotFlow {
                    PlaybackChange(
                        player.song?.videoId,
                        player.connectIsPlaying,
                        player.isLoading,
                        player.index,
                        player.queue.map { it.videoId },
                        if (player.connectIsPlaying) 0L else player.position.positionMs,
                        player.position.seeks,
                    )
                }.collect { send(Unit) }
            }
        }
    }

    private data class PlaybackChange(
        val trackId: String?,
        val playing: Boolean,
        val loading: Boolean,
        val index: Int,
        val queueIds: List<String>,
        val pausedPositionMs: Long,
        val seeks: Int,
    )
}
