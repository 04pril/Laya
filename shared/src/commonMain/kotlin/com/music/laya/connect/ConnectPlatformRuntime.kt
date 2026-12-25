package com.music.laya.connect

import okio.ByteString

open class ConnectIoException(message: String, cause: Throwable? = null) : Exception(message, cause)

internal const val MAX_FRAME = 1 shl 20

internal interface ConnectKeyPair {
    val publicSpki: ByteString
}

internal interface ConnectCipher {
    fun seal(plain: ByteArray): ByteArray
    fun open(sealed: ByteArray): ByteArray
}

internal expect object ConnectCrypto {
    fun randomBytes(count: Int): ByteString
    fun randomUuid(): String
    fun newKeyPair(): ConnectKeyPair
    fun agree(pair: ConnectKeyPair, peerPublic: ByteString): ByteString
    fun createCipher(sendKey: ByteString, receiveKey: ByteString, isClient: Boolean): ConnectCipher
}

internal interface ConnectSocket {
    val remoteHost: String
    val isClosed: Boolean
    fun setReadTimeout(ms: Int)
    suspend fun readFrame(): ByteArray
    suspend fun writeFrame(frame: ByteArray)
    fun close()
}

internal interface ConnectServer {
    val localPort: Int
    suspend fun accept(): ConnectSocket
    fun close()
}

internal expect object ConnectTransport {
    fun listen(preferredPort: Int): ConnectServer
    suspend fun connect(host: String, port: Int, timeoutMs: Int): ConnectSocket
    fun isLanHost(host: String): Boolean
}
