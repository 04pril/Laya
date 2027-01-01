package com.music.laya.connect

import com.music.laya.data.model.QueueEntryIdentity
import kotlinx.coroutines.flow.Flow

data class ConnectIdentity(
    val id: String,
    val name: String,
    val platform: ConnectPlatform,
)

data class ConnectService(
    val id: String,
    val instanceName: String,
    val name: String,
    val platform: ConnectPlatform,
    val version: Int,
    val host: String,
    val port: Int,
)

interface ConnectDiscovery {
    fun start(
        self: ConnectIdentity,
        port: Int,
        onFound: (ConnectService) -> Unit,
        onLost: (instanceName: String) -> Unit,
        onError: (String) -> Unit = {},
    )

    fun stop()
}

class ConnectStorageException : IllegalStateException("Connect storage unavailable")

interface ConnectStore {
    fun get(key: String): String?
    fun put(key: String, value: String?)
}

interface ConnectPlayer {
    /** Sets [ConnectPlayback.localEntry] from the whole local queue, not the window sent to a peer. */
    suspend fun snapshot(): ConnectPlayback?
    suspend fun apply(playback: ConnectPlayback): String?
    /** With [localEntry], pauses only while that entry is still current. */
    suspend fun pause(localEntry: QueueEntryIdentity? = null)
    suspend fun control(action: ConnectAction, positionMs: Long?)
    fun refusal(): String? = null
    suspend fun sendBlocker(): String? = null
    val changes: Flow<Unit>
}

data class ConnectDevice(
    val id: String,
    val name: String,
    val platform: ConnectPlatform,
    val paired: Boolean,
    val online: Boolean,
    val connected: Boolean,
    val connecting: Boolean = false,
    val playback: ConnectPlayback? = null,
    val playbackAtMs: Long = 0,
) {
    val isPlaying: Boolean get() = connected && playback?.isPlaying == true
}

data class ConnectPairingPrompt(
    val peerId: String,
    val peerName: String,
    val code: String,
    val incoming: Boolean,
)

data class ConnectNotice(
    val seq: Long,
    val outcome: ConnectHandoff.Outcome,
    val peerName: String,
)

data class ConnectState(
    val running: Boolean = false,
    val self: ConnectIdentity? = null,
    val port: Int = 0,
    val devices: List<ConnectDevice> = emptyList(),
    val pairing: ConnectPairingPrompt? = null,
    val handoffPeer: String? = null,
    val notice: ConnectNotice? = null,
    val error: String? = null,
) {
    val remotePlaying: ConnectDevice? get() = devices.filter { it.isPlaying }.maxByOrNull { it.playbackAtMs }
}
