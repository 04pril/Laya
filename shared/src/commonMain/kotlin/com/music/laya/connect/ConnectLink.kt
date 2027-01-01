package com.music.laya.connect

import kotlinx.atomicfu.locks.SynchronizedObject
import kotlinx.atomicfu.locks.synchronized
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.Serializable
import kotlinx.serialization.builtins.ListSerializer
import okio.ByteString

internal class ConnectLink(private val socket: ConnectSocket) {
    private val sendLock = Mutex()
    private var cipher: ConnectCipher? = null

    val closed: Boolean get() = socket.isClosed

    fun setReadTimeout(ms: Int) = socket.setReadTimeout(ms)

    fun establish(cipher: ConnectCipher) {
        this.cipher = cipher
    }

    suspend fun send(message: ConnectMessage) = sendLock.withLock {
        if (closed) throw ConnectIoException("closed")
        val plain = ConnectCodec.encode(message).encodeToByteArray()
        val frame = cipher?.seal(plain) ?: plain
        if (frame.size > MAX_FRAME) {
            close()
            throw ConnectIoException("frame of ${frame.size} bytes")
        }
        socket.writeFrame(frame)
    }

    suspend fun receive(): ConnectMessage? {
        val frame = socket.readFrame()
        val plain = cipher?.let {
            try {
                it.open(frame)
            } catch (e: Exception) {
                close()
                throw ConnectIoException("bad frame", e)
            }
        } ?: frame
        return ConnectCodec.decode(plain.decodeToString())
    }

    suspend fun close(reason: String) {
        try {
            send(ConnectMessage.Bye(reason))
        } finally {
            close()
        }
    }

    fun close() {
        runCatching { socket.close() }
    }
}

@Serializable
internal data class PairedPeer(
    val id: String,
    val name: String,
    val platform: ConnectPlatform = ConnectPlatform.OTHER,
    val key: String,
)

internal class ConnectPeers(private val store: ConnectStore) {
    private val lock = SynchronizedObject()
    private val listSerializer = ListSerializer(PairedPeer.serializer())

    fun deviceId(): String = synchronized(lock) {
        store.get(KEY_DEVICE_ID)?.takeIf { it.isNotBlank() }
            ?: ConnectCrypto.randomUuid().also { store.put(KEY_DEVICE_ID, it) }
    }

    fun all(): List<PairedPeer> = synchronized(lock) { read() }

    fun find(id: String): PairedPeer? = all().firstOrNull { it.id == id }

    fun key(id: String): ByteString? = find(id)?.let { ConnectPairing.unb64(it.key) }
        ?.takeIf { it.size == ConnectPairing.KEY_BYTES }

    fun put(peer: ConnectIdentity, key: ByteString) = synchronized(lock) {
        write(read().filterNot { it.id == peer.id } + PairedPeer(peer.id, peer.name, peer.platform, key.base64()))
    }

    fun rename(id: String, name: String, platform: ConnectPlatform) = synchronized(lock) {
        val peers = read()
        val existing = peers.firstOrNull { it.id == id } ?: return@synchronized
        if (existing.name != name || existing.platform != platform) {
            write(peers.map { if (it.id == id) it.copy(name = name, platform = platform) else it })
        }
    }

    fun remove(id: String) = synchronized(lock) { write(read().filterNot { it.id == id }) }

    private fun read(): List<PairedPeer> = store.get(KEY_PEERS)
        ?.let { runCatching { ConnectCodec.json.decodeFromString(listSerializer, it) }.getOrNull() }
        .orEmpty()

    private fun write(peers: List<PairedPeer>) =
        store.put(KEY_PEERS, ConnectCodec.json.encodeToString(listSerializer, peers))

    companion object {
        const val KEY_DEVICE_ID = "connect_device_id"
        const val KEY_PEERS = "connect_paired_peers"
    }
}
