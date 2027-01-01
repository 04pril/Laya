package com.music.laya.connect

import kotlinx.atomicfu.atomic
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.suspendCancellableCoroutine
import okio.ByteString
import okio.ByteString.Companion.decodeBase64
import okio.ByteString.Companion.toByteString
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

object IosConnectNative {
    private val nativeHost = atomic<IosConnectNativeHost?>(null)

    var host: IosConnectNativeHost?
        get() = nativeHost.value
        set(value) { nativeHost.value = value }
}

interface IosConnectNativeHost {
    fun randomBytesBase64(count: Int): String
    fun randomUuid(): String
    fun newKeyPair(): IosConnectKeyPair
    fun agreeBase64(pair: IosConnectKeyPair, peerPublicBase64: String): String?
    fun createCipher(sendKeyBase64: String, receiveKeyBase64: String, isClient: Boolean): IosConnectCipher?
    fun isLanHost(host: String): Boolean
    fun listen(preferredPort: Int, listener: IosConnectAcceptListener): IosConnectServer?
    fun connect(host: String, port: Int, timeoutMs: Int, callback: IosConnectConnectCallback)
    fun startDiscovery(
        serviceName: String,
        port: Int,
        txtId: String,
        txtVersion: String,
        txtPlatform: String,
        listener: IosConnectDiscoveryListener,
    ): IosConnectDiscoveryHandle?
}

interface IosConnectKeyPair {
    val publicSpkiBase64: String
}

interface IosConnectCipher {
    fun sealBase64(plainBase64: String): String?
    fun openBase64(sealedBase64: String): String?
}

interface IosConnectSocket {
    val remoteHost: String
    val isClosed: Boolean
    fun setReadTimeout(ms: Int)
    fun readFrameBase64(callback: IosConnectReadCallback)
    fun writeFrameBase64(frameBase64: String, callback: IosConnectWriteCallback)
    fun close()
}

interface IosConnectServer {
    val localPort: Int
    fun close()
}

interface IosConnectDiscoveryHandle {
    fun stop()
}

interface IosConnectAcceptListener {
    fun onAccept(socket: IosConnectSocket)
}

interface IosConnectConnectCallback {
    fun onConnected(socket: IosConnectSocket)
    fun onError(message: String)
}

interface IosConnectReadCallback {
    fun onFrame(frameBase64: String)
    fun onError(message: String)
}

interface IosConnectWriteCallback {
    fun onSuccess()
    fun onError(message: String)
}

interface IosConnectDiscoveryListener {
    fun onFound(peerId: String, name: String, host: String, port: Int, platformWire: String, version: Int)
    fun onLost(peerId: String)
    fun onError(message: String)
}

class IosConnectDiscovery : ConnectDiscovery {
    private var handle: IosConnectDiscoveryHandle? = null
    private val active = atomic<IosConnectDiscoveryListener?>(null)

    override fun start(
        self: ConnectIdentity,
        port: Int,
        onFound: (ConnectService) -> Unit,
        onLost: (String) -> Unit,
        onError: (String) -> Unit,
    ) {
        stop()
        val reportLost = onLost
        val reportError = onError
        val listener = object : IosConnectDiscoveryListener {
            override fun onFound(peerId: String, name: String, host: String, port: Int, platformWire: String, version: Int) {
                if (active.value !== this || peerId.isBlank() || peerId == self.id || version != PROTOCOL_VERSION) return
                onFound(ConnectService(peerId, peerId, name, ConnectPlatform.fromWire(platformWire), version, host, port))
            }

            override fun onLost(peerId: String) {
                if (active.value === this && peerId != self.id) reportLost(peerId)
            }

            override fun onError(message: String) {
                if (active.value === this) reportError(message)
            }
        }
        active.value = listener
        try {
            handle = nativeHost().startDiscovery(self.name, port, self.id, PROTOCOL_VERSION.toString(), self.platform.wire, listener)
                ?: throw ConnectIoException("could not start discovery")
        } catch (e: Exception) {
            active.compareAndSet(listener, null)
            throw e
        }
    }

    override fun stop() {
        active.value = null
        val old = handle
        handle = null
        old?.stop()
    }
}

internal actual object ConnectCrypto {
    actual fun randomBytes(count: Int): ByteString =
        nativeHost().randomBytesBase64(count).requiredBytes("random bytes", count)

    actual fun randomUuid(): String =
        nativeHost().randomUuid().takeIf { it.isNotBlank() } ?: throw ConnectIoException("missing device id")

    actual fun newKeyPair(): ConnectKeyPair = IosKeyPair(nativeHost().newKeyPair())

    actual fun agree(pair: ConnectKeyPair, peerPublic: ByteString): ByteString =
        nativeHost().agreeBase64((pair as IosKeyPair).native, peerPublic.base64())
            .requiredBytes("ECDH secret", ConnectPairing.KEY_BYTES)

    actual fun createCipher(sendKey: ByteString, receiveKey: ByteString, isClient: Boolean): ConnectCipher {
        val cipher = nativeHost().createCipher(sendKey.base64(), receiveKey.base64(), isClient)
            ?: throw ConnectIoException("could not create session cipher")
        return object : ConnectCipher {
            override fun seal(plain: ByteArray): ByteArray =
                cipher.sealBase64(plain.toByteString().base64()).requiredBytes("sealed frame", plain.size + 16).toByteArray()

            override fun open(sealed: ByteArray): ByteArray =
                cipher.openBase64(sealed.toByteString().base64()).requiredBytes("opened frame", sealed.size - 16).toByteArray()
        }
    }

    private class IosKeyPair(val native: IosConnectKeyPair) : ConnectKeyPair {
        override val publicSpki: ByteString = native.publicSpkiBase64.requiredBytes("P-256 public key", 91)
    }
}

internal actual object ConnectTransport {
    actual fun listen(preferredPort: Int): ConnectServer {
        val host = nativeHost()
        val clients = Channel<IosConnectSocket>(16, onUndeliveredElement = { it.close() })
        val server = try {
            host.listen(preferredPort, object : IosConnectAcceptListener {
                override fun onAccept(socket: IosConnectSocket) {
                    if (!host.isLanHost(socket.remoteHost) || clients.trySend(socket).isFailure) socket.close()
                }
            }) ?: throw ConnectIoException("could not open server")
        } catch (e: Exception) {
            clients.cancel()
            throw e
        }
        return object : ConnectServer {
            override val localPort: Int get() = server.localPort

            override suspend fun accept(): ConnectSocket = NativeSocket(clients.receive())

            override fun close() {
                clients.cancel()
                server.close()
            }
        }
    }

    actual suspend fun connect(host: String, port: Int, timeoutMs: Int): ConnectSocket {
        val native = nativeHost()
        if (!native.isLanHost(host)) throw ConnectIoException("not a LAN address")
        return suspendCancellableCoroutine { continuation ->
            native.connect(host, port, timeoutMs, object : IosConnectConnectCallback {
                override fun onConnected(socket: IosConnectSocket) {
                    continuation.resume(NativeSocket(socket)) { _, undelivered, _ -> undelivered.close() }
                }

                override fun onError(message: String) {
                    continuation.resumeWithException(ConnectIoException(message))
                }
            })
        }
    }

    actual fun isLanHost(host: String): Boolean = IosConnectNative.host?.isLanHost(host) == true
}

private class NativeSocket(private val socket: IosConnectSocket) : ConnectSocket {
    override val remoteHost: String get() = socket.remoteHost
    override val isClosed: Boolean get() = socket.isClosed
    override fun setReadTimeout(ms: Int) = socket.setReadTimeout(ms)
    override fun close() = socket.close()

    override suspend fun readFrame(): ByteArray = suspendCancellableCoroutine { continuation ->
        continuation.invokeOnCancellation { socket.close() }
        socket.readFrameBase64(object : IosConnectReadCallback {
            override fun onFrame(frameBase64: String) {
                val frame = frameBase64.decodeBase64()
                if (frame == null || frame.size > MAX_FRAME) {
                    continuation.resumeWithException(ConnectIoException("invalid frame"))
                } else {
                    continuation.resume(frame.toByteArray())
                }
            }

            override fun onError(message: String) {
                continuation.resumeWithException(ConnectIoException(message))
            }
        })
    }

    override suspend fun writeFrame(frame: ByteArray) {
        if (frame.size > MAX_FRAME) throw ConnectIoException("frame of ${frame.size} bytes")
        suspendCancellableCoroutine { continuation ->
            socket.writeFrameBase64(frame.toByteString().base64(), object : IosConnectWriteCallback {
                override fun onSuccess() {
                    continuation.resume(Unit)
                }

                override fun onError(message: String) {
                    continuation.resumeWithException(ConnectIoException(message))
                }
            })
        }
    }
}

private fun nativeHost(): IosConnectNativeHost =
    IosConnectNative.host ?: throw ConnectIoException("iOS Connect host is not installed")

private fun String?.requiredBytes(label: String, count: Int): ByteString =
    this?.decodeBase64()?.takeIf { it.size == count } ?: throw ConnectIoException("invalid $label")
