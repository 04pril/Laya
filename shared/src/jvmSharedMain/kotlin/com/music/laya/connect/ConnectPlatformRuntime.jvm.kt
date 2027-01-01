package com.music.laya.connect

import kotlinx.coroutines.suspendCancellableCoroutine
import okio.ByteString
import okio.ByteString.Companion.toByteString
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.IOException
import java.net.BindException
import java.net.Inet4Address
import java.net.Inet6Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.NetworkInterface
import java.net.Proxy
import java.net.ServerSocket
import java.net.Socket
import java.nio.ByteBuffer
import java.security.KeyFactory
import java.security.KeyPair
import java.security.KeyPairGenerator
import java.security.SecureRandom
import java.security.spec.ECGenParameterSpec
import java.security.spec.X509EncodedKeySpec
import java.util.UUID
import javax.crypto.Cipher
import javax.crypto.KeyAgreement
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec
import kotlin.coroutines.resumeWithException

internal actual object ConnectCrypto {
    private val random = SecureRandom()

    actual fun randomBytes(count: Int): ByteString = ByteArray(count).also(random::nextBytes).toByteString()
    actual fun randomUuid(): String = UUID.randomUUID().toString()

    actual fun newKeyPair(): ConnectKeyPair = JvmKeyPair(KeyPairGenerator.getInstance("EC").apply {
        initialize(ECGenParameterSpec("secp256r1"), random)
    }.generateKeyPair())

    actual fun agree(pair: ConnectKeyPair, peerPublic: ByteString): ByteString {
        val peer = KeyFactory.getInstance("EC").generatePublic(X509EncodedKeySpec(peerPublic.toByteArray()))
        return KeyAgreement.getInstance("ECDH").run {
            init((pair as JvmKeyPair).key.private)
            doPhase(peer, true)
            generateSecret().also {
                if (it.size != ConnectPairing.KEY_BYTES) throw ConnectIoException("invalid ECDH secret size")
            }.toByteString()
        }
    }

    actual fun createCipher(sendKey: ByteString, receiveKey: ByteString, isClient: Boolean): ConnectCipher =
        FrameCipher(sendKey, receiveKey, isClient)

    private class JvmKeyPair(val key: KeyPair) : ConnectKeyPair {
        override val publicSpki: ByteString = key.public.encoded.toByteString()
    }
}

private class FrameCipher(sendKey: ByteString, receiveKey: ByteString, isClient: Boolean) : ConnectCipher {
    private val sendKeySpec = SecretKeySpec(sendKey.toByteArray(), "AES")
    private val receiveKeySpec = SecretKeySpec(receiveKey.toByteArray(), "AES")
    private val sendTag = if (isClient) CLIENT_TAG else SERVER_TAG
    private val receiveTag = if (isClient) SERVER_TAG else CLIENT_TAG
    private var sent = 0L
    private var received = 0L

    override fun seal(plain: ByteArray): ByteArray = Cipher.getInstance(TRANSFORM).run {
        init(Cipher.ENCRYPT_MODE, sendKeySpec, GCMParameterSpec(128, nonce(sendTag, sent++)))
        doFinal(plain)
    }

    override fun open(sealed: ByteArray): ByteArray = Cipher.getInstance(TRANSFORM).run {
        init(Cipher.DECRYPT_MODE, receiveKeySpec, GCMParameterSpec(128, nonce(receiveTag, received++)))
        doFinal(sealed)
    }

    private fun nonce(tag: Int, counter: Long): ByteArray =
        ByteBuffer.allocate(12).putInt(tag).putLong(counter).array()

    private companion object {
        const val TRANSFORM = "AES/GCM/NoPadding"
        const val CLIENT_TAG = 0x4c43_0001
        const val SERVER_TAG = 0x4c43_0002
    }
}

internal actual object ConnectTransport {
    actual fun listen(preferredPort: Int): ConnectServer = io {
        if (preferredPort > 0) {
            try {
                return@io JvmServer(bind(preferredPort))
            } catch (_: BindException) {
            }
        }
        JvmServer(bind(0))
    }

    private fun bind(port: Int): ServerSocket {
        val socket = ServerSocket()
        try {
            socket.reuseAddress = true
            socket.bind(InetSocketAddress(port), 16)
            return socket
        } catch (e: Exception) {
            runCatching { socket.close() }
            throw e
        }
    }

    actual suspend fun connect(host: String, port: Int, timeoutMs: Int): ConnectSocket {
        val address = literalAddress(host)?.takeIf(ConnectLan::isLanAddress)
            ?: throw ConnectIoException("not a LAN address")
        return suspendCancellableCoroutine { continuation ->
            val socket = Socket(Proxy.NO_PROXY)
            continuation.invokeOnCancellation { runCatching { socket.close() } }
            val result = try {
                io {
                    socket.connect(InetSocketAddress(address, port), timeoutMs)
                    JvmSocket(socket)
                }
            } catch (e: Exception) {
                runCatching { socket.close() }
                continuation.resumeWithException(e)
                return@suspendCancellableCoroutine
            }
            continuation.resume(result) { _, undelivered, _ -> runCatching { undelivered.close() } }
        }
    }

    actual fun isLanHost(host: String): Boolean = literalAddress(host)?.let(ConnectLan::isLanAddress) == true
}

private class JvmServer(private val socket: ServerSocket) : ConnectServer {
    override val localPort: Int get() = socket.localPort

    override suspend fun accept(): ConnectSocket = io {
        var client = socket.accept()
        while (!ConnectLan.isLanAddress(client.inetAddress)) {
            client.close()
            client = socket.accept()
        }
        try {
            JvmSocket(client)
        } catch (e: Exception) {
            runCatching { client.close() }
            throw e
        }
    }

    override fun close() = socket.close()
}

private class JvmSocket(private val socket: Socket) : ConnectSocket {
    init {
        socket.tcpNoDelay = true
        socket.keepAlive = true
    }

    private val input = DataInputStream(BufferedInputStream(socket.getInputStream()))
    private val output = DataOutputStream(BufferedOutputStream(socket.getOutputStream()))

    override val remoteHost: String get() = socket.inetAddress.hostAddress.orEmpty()
    override val isClosed: Boolean get() = socket.isClosed

    override fun setReadTimeout(ms: Int) = io { socket.soTimeout = ms }

    override suspend fun readFrame(): ByteArray = io {
        val size = input.readInt()
        if (size !in 0..MAX_FRAME) throw ConnectIoException("frame of $size bytes")
        ByteArray(size).also { input.readFully(it) }
    }

    override suspend fun writeFrame(frame: ByteArray) = io {
        if (frame.size > MAX_FRAME) throw ConnectIoException("frame of ${frame.size} bytes")
        output.writeInt(frame.size)
        output.write(frame)
        output.flush()
    }

    override fun close() = socket.close()
}

private inline fun <T> io(block: () -> T): T = try {
    block()
} catch (e: IOException) {
    throw ConnectIoException(e.message ?: "Connect I/O failed", e)
}

object ConnectLan {
    fun isLanAddress(address: InetAddress): Boolean {
        if (address.isLoopbackAddress || address.isLinkLocalAddress) return true
        val bytes = address.address
        return when (address) {
            is Inet4Address -> address.isSiteLocalAddress ||
                (bytes[0].toInt() and 0xff) == 100 && (bytes[1].toInt() and 0xc0) == 64
            is Inet6Address -> (bytes[0].toInt() and 0xfe) == 0xfc
            else -> false
        }
    }

    fun firstLanIpv4(): InetAddress? = runCatching {
        NetworkInterface.getNetworkInterfaces().toList()
            .filter { it.isUp && !it.isLoopback && !it.isVirtual && !it.isPointToPoint }
            .sortedBy { if (it.name.startsWith("wl") || it.name.startsWith("eth") || it.name.startsWith("en")) 0 else 1 }
            .flatMap { it.inetAddresses.toList() }
            .firstOrNull { it is Inet4Address && it.isSiteLocalAddress }
    }.getOrNull()
}

private fun ipv4Literal(host: String): ByteArray? {
    val parts = host.split('.')
    if (parts.size != 4) return null
    return ByteArray(4) { index ->
        val part = parts[index]
        if (part.length !in 1..3 || part.any { it !in '0'..'9' }) return null
        part.toInt().takeIf { it <= 255 }?.toByte() ?: return null
    }
}

private fun literalAddress(host: String): InetAddress? {
    val literal = host.trim()
    ipv4Literal(literal)?.let { return InetAddress.getByAddress(it) }
    val text = if (literal.startsWith('[') && literal.endsWith(']')) literal.substring(1, literal.lastIndex) else literal
    val bare = text.substringBefore('%')
    if (':' !in bare) return null
    val zone = text.substringAfter('%', "")
    if ('%' in text && (zone.isEmpty() || '%' in zone)) return null

    val halves = bare.split("::")
    if (halves.size > 2) return null
    fun groups(half: String, allowIpv4: Boolean): List<Int>? {
        if (half.isEmpty()) return emptyList()
        val parts = half.split(':')
        return buildList {
            parts.forEachIndexed { index, part ->
                if ('.' in part && allowIpv4 && index == parts.lastIndex) {
                    val v4 = ipv4Literal(part) ?: return null
                    add(((v4[0].toInt() and 255) shl 8) or (v4[1].toInt() and 255))
                    add(((v4[2].toInt() and 255) shl 8) or (v4[3].toInt() and 255))
                } else {
                    if (part.length !in 1..4 || part.any { it !in '0'..'9' && it !in 'a'..'f' && it !in 'A'..'F' }) return null
                    add(part.toInt(16))
                }
            }
        }
    }
    val head = groups(halves[0], halves.size == 1) ?: return null
    val tail = if (halves.size == 2) groups(halves[1], true) ?: return null else emptyList()
    val missing = 8 - head.size - tail.size
    if (if (halves.size == 2) missing <= 0 else missing != 0) return null
    val bytes = ByteBuffer.allocate(16).apply {
        head.forEach { putShort(it.toShort()) }
        repeat(missing) { putShort(0) }
        tail.forEach { putShort(it.toShort()) }
    }.array()
    if (zone.isEmpty()) return InetAddress.getByAddress(bytes)
    return runCatching {
        val scope = zone.toIntOrNull()
        if (scope != null) {
            if (scope < 0) return null
            Inet6Address.getByAddress(null, bytes, scope)
        } else {
            val iface = NetworkInterface.getByName(zone) ?: return null
            Inet6Address.getByAddress(null, bytes, iface)
        }
    }.getOrNull()
}
