package com.music.laya.connect

import okio.Buffer
import okio.ByteString
import okio.ByteString.Companion.decodeBase64
import okio.ByteString.Companion.encodeUtf8

object ConnectPairing {
    const val NONCE_BYTES = 16
    const val KEY_BYTES = 32

    fun framed(label: String, vararg parts: ByteString): ByteString {
        val buffer = Buffer()
        val labelBytes = label.encodeToByteArray()
        buffer.writeInt(labelBytes.size).write(labelBytes)
        parts.forEach { buffer.writeInt(it.size).write(it) }
        return buffer.readByteString()
    }

    fun mac(key: ByteString, label: String, vararg parts: ByteString): ByteString =
        framed(label, *parts).hmacSha256(key)

    fun commitment(serverPub: ByteString, clientPub: ByteString, serverNonce: ByteString): ByteString =
        framed("laya-connect/commit", serverPub, clientPub, serverNonce).sha256()

    fun transcript(
        clientId: String,
        serverId: String,
        clientPub: ByteString,
        serverPub: ByteString,
        clientNonce: ByteString,
        serverNonce: ByteString,
    ): ByteString = framed(
        "laya-connect/transcript/v$PROTOCOL_VERSION",
        clientId.encodeUtf8(),
        serverId.encodeUtf8(),
        clientPub,
        serverPub,
        clientNonce,
        serverNonce,
    ).sha256()

    fun comparisonCode(transcript: ByteString): String {
        val digest = framed("laya-connect/sas", transcript).sha256()
        val value = ((digest[0].toLong() and 0xff) shl 24) or
            ((digest[1].toLong() and 0xff) shl 16) or
            ((digest[2].toLong() and 0xff) shl 8) or
            (digest[3].toLong() and 0xff)
        return (value % 1_000_000).toString().padStart(6, '0')
    }

    fun pairKey(sharedSecret: ByteString, transcript: ByteString): ByteString =
        mac(sharedSecret, "laya-connect/pair-key", transcript)

    fun acceptMac(pairKey: ByteString, transcript: ByteString): ByteString =
        mac(pairKey, "laya-connect/accept", transcript)

    fun doneMac(pairKey: ByteString, transcript: ByteString): ByteString =
        mac(pairKey, "laya-connect/done", transcript)

    fun authMac(
        pairKey: ByteString,
        fromClient: Boolean,
        clientNonce: ByteString,
        serverNonce: ByteString,
        clientId: String,
        serverId: String,
    ): ByteString = mac(
        pairKey,
        if (fromClient) "laya-connect/auth-c" else "laya-connect/auth-s",
        clientNonce,
        serverNonce,
        clientId.encodeUtf8(),
        serverId.encodeUtf8(),
    )

    fun sessionKeys(pairKey: ByteString, clientNonce: ByteString, serverNonce: ByteString): Pair<ByteString, ByteString> =
        mac(pairKey, "laya-connect/c2s", clientNonce, serverNonce) to
            mac(pairKey, "laya-connect/s2c", clientNonce, serverNonce)

    fun constantTimeEquals(a: ByteString, b: ByteString): Boolean {
        if (a.size != b.size) return false
        var diff = 0
        for (i in 0 until a.size) diff = diff or (a[i].toInt() xor b[i].toInt())
        return diff == 0
    }

    fun b64(bytes: ByteString): String = bytes.base64()

    fun unb64(text: String?): ByteString? = text?.decodeBase64()
}
