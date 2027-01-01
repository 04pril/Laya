package com.music.laya.connect

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.async
import kotlinx.coroutines.supervisorScope
import okio.ByteString

internal class ConnectHandshakeException(val reason: String) : ConnectIoException(reason)

internal class Authenticated(
    val peer: ConnectIdentity,
    val link: ConnectLink,
    val initiatorId: String,
    val newlyPairedKey: ByteString? = null,
)

internal class ConnectHandshake(
    private val self: ConnectIdentity,
    private val peers: ConnectPeers,
) {
    suspend fun asClient(
        link: ConnectLink,
        allowPairing: Boolean,
        expectedPeerId: String?,
        showCode: (peerId: String, peerName: String, code: String) -> Unit,
        clearCode: () -> Unit,
        commitPairing: (peerId: String) -> Boolean = { true },
    ): Authenticated {
        link.setReadTimeout(HANDSHAKE_READ_TIMEOUT_MS)
        val clientNonce = ConnectCrypto.randomBytes(ConnectPairing.NONCE_BYTES)
        link.send(ConnectMessage.Hello(PROTOCOL_VERSION, self.id, self.name, self.platform, clientNonce.base64()))
        val welcome = expect<ConnectMessage.Welcome>(link)
        if (expectedPeerId != null && welcome.id != expectedPeerId) refuse(link, ConnectReason.AUTH)
        if (welcome.v != PROTOCOL_VERSION) throw ConnectHandshakeException(ConnectReason.VERSION)
        if (welcome.id == self.id || welcome.id.isBlank()) throw ConnectHandshakeException(ConnectReason.AUTH)
        val serverNonce = nonce(welcome.nonce)
        val peer = ConnectIdentity(welcome.id, welcome.name, welcome.platform)

        val stored = peers.key(peer.id)
        if (stored != null && welcome.known) {
            link.send(ConnectMessage.Auth(ConnectPairing.authMac(stored, true, clientNonce, serverNonce, self.id, peer.id).base64()))
            val ok = expect<ConnectMessage.AuthOk>(link)
            val expected = ConnectPairing.authMac(stored, false, clientNonce, serverNonce, self.id, peer.id)
            if (!macMatches(ok.mac, expected)) throw ConnectHandshakeException(ConnectReason.AUTH)
            establish(link, stored, clientNonce, serverNonce, isClient = true)
            return Authenticated(peer, link, self.id)
        }
        if (!allowPairing) throw ConnectHandshakeException("unpaired")

        val keys = ConnectCrypto.newKeyPair()
        val clientPub = keys.publicSpki
        link.send(ConnectMessage.PairStart(clientPub.base64()))
        val commit = expect<ConnectMessage.PairCommit>(link)
        val serverPub = ConnectPairing.unb64(commit.pub) ?: throw ConnectHandshakeException(ConnectReason.AUTH)
        val commitment = ConnectPairing.unb64(commit.commit) ?: throw ConnectHandshakeException(ConnectReason.AUTH)
        val pairClientNonce = ConnectCrypto.randomBytes(ConnectPairing.NONCE_BYTES)
        link.send(ConnectMessage.PairNonce(pairClientNonce.base64()))
        val pairServerNonce = nonce(expect<ConnectMessage.PairReveal>(link).nonce)
        if (!ConnectPairing.constantTimeEquals(ConnectPairing.commitment(serverPub, clientPub, pairServerNonce), commitment)) {
            throw ConnectHandshakeException(ConnectReason.AUTH)
        }
        val transcript = ConnectPairing.transcript(self.id, peer.id, clientPub, serverPub, pairClientNonce, pairServerNonce)
        val pairKey = ConnectPairing.pairKey(agree(keys, serverPub), transcript)

        link.setReadTimeout((PAIR_TIMEOUT_MS + 5_000).toInt())
        showCode(peer.id, peer.name, ConnectPairing.comparisonCode(transcript))
        try {
            val accepted = expect<ConnectMessage.PairAccepted>(link)
            if (!macMatches(accepted.mac, ConnectPairing.acceptMac(pairKey, transcript))) {
                throw ConnectHandshakeException(ConnectReason.AUTH)
            }
            if (!commitPairing(peer.id)) refuse(link, ConnectReason.REPLACED)
            link.send(ConnectMessage.PairDone(ConnectPairing.doneMac(pairKey, transcript).base64()))
        } finally {
            clearCode()
        }
        establish(link, pairKey, clientNonce, serverNonce, isClient = true)
        return Authenticated(peer, link, self.id, newlyPairedKey = pairKey)
    }

    suspend fun asServer(
        link: ConnectLink,
        askAccept: suspend (peerId: String, peerName: String, code: String, nextFrame: Deferred<ConnectMessage>) -> String?,
        commitPairing: (peerId: String) -> Boolean = { true },
    ): Authenticated {
        link.setReadTimeout(HANDSHAKE_READ_TIMEOUT_MS)
        val hello = expect<ConnectMessage.Hello>(link)
        if (hello.v != PROTOCOL_VERSION) refuse(link, ConnectReason.VERSION)
        if (hello.id == self.id || hello.id.isBlank()) refuse(link, ConnectReason.AUTH)
        val clientNonce = nonce(hello.nonce)
        val serverNonce = ConnectCrypto.randomBytes(ConnectPairing.NONCE_BYTES)
        val peer = ConnectIdentity(hello.id, hello.name, hello.platform)
        val stored = peers.key(peer.id)
        link.send(ConnectMessage.Welcome(PROTOCOL_VERSION, self.id, self.name, self.platform, serverNonce.base64(), stored != null))

        when (val next = read(link)) {
            is ConnectMessage.Auth -> {
                if (stored == null) refuse(link, ConnectReason.AUTH)
                val expected = ConnectPairing.authMac(stored, true, clientNonce, serverNonce, peer.id, self.id)
                if (!macMatches(next.mac, expected)) refuse(link, ConnectReason.AUTH)
                link.send(ConnectMessage.AuthOk(ConnectPairing.authMac(stored, false, clientNonce, serverNonce, peer.id, self.id).base64()))
                establish(link, stored, clientNonce, serverNonce, isClient = false)
                return Authenticated(peer, link, peer.id)
            }
            is ConnectMessage.PairStart -> {
                val clientPub = ConnectPairing.unb64(next.pub) ?: refuse(link, ConnectReason.AUTH)
                val keys = ConnectCrypto.newKeyPair()
                val serverPub = keys.publicSpki
                val pairServerNonce = ConnectCrypto.randomBytes(ConnectPairing.NONCE_BYTES)
                link.send(
                    ConnectMessage.PairCommit(
                        serverPub.base64(),
                        ConnectPairing.commitment(serverPub, clientPub, pairServerNonce).base64(),
                    ),
                )
                val pairClientNonce = nonce(expect<ConnectMessage.PairNonce>(link).nonce)
                link.send(ConnectMessage.PairReveal(pairServerNonce.base64()))
                val transcript = ConnectPairing.transcript(peer.id, self.id, clientPub, serverPub, pairClientNonce, pairServerNonce)
                val pairKey = ConnectPairing.pairKey(agree(keys, clientPub), transcript)

                link.setReadTimeout((PAIR_TIMEOUT_MS + HANDSHAKE_READ_TIMEOUT_MS).toInt())
                supervisorScope {
                    // Keep this read after approval: cancelling a pending read can close the socket.
                    val nextFrame = async { read(link) }
                    try {
                        val refusal = askAccept(peer.id, peer.name, ConnectPairing.comparisonCode(transcript), nextFrame)
                        if (refusal != null) refuse(link, refusal)
                        if (!commitPairing(peer.id)) refuse(link, ConnectReason.REPLACED)
                        link.send(ConnectMessage.PairAccepted(ConnectPairing.acceptMac(pairKey, transcript).base64()))
                        val done = nextFrame.await() as? ConnectMessage.PairDone ?: refuse(link, ConnectReason.AUTH)
                        if (!macMatches(done.mac, ConnectPairing.doneMac(pairKey, transcript))) refuse(link, ConnectReason.AUTH)
                    } catch (e: Exception) {
                        link.close()
                        throw e
                    }
                }
                establish(link, pairKey, clientNonce, serverNonce, isClient = false)
                return Authenticated(peer, link, peer.id, newlyPairedKey = pairKey)
            }
            else -> refuse(link, ConnectReason.AUTH)
        }
    }

    private fun establish(link: ConnectLink, pairKey: ByteString, clientNonce: ByteString, serverNonce: ByteString, isClient: Boolean) {
        val (c2s, s2c) = ConnectPairing.sessionKeys(pairKey, clientNonce, serverNonce)
        link.establish(if (isClient) ConnectCrypto.createCipher(c2s, s2c, true) else ConnectCrypto.createCipher(s2c, c2s, false))
        link.setReadTimeout(SESSION_READ_TIMEOUT_MS)
    }

    private fun agree(keys: ConnectKeyPair, peerPublic: ByteString): ByteString =
        runCatching { ConnectCrypto.agree(keys, peerPublic) }.getOrElse { throw ConnectHandshakeException(ConnectReason.AUTH) }

    private fun nonce(text: String): ByteString =
        ConnectPairing.unb64(text)?.takeIf { it.size == ConnectPairing.NONCE_BYTES }
            ?: throw ConnectHandshakeException(ConnectReason.AUTH)

    private fun macMatches(text: String, expected: ByteString): Boolean =
        ConnectPairing.unb64(text)?.let { ConnectPairing.constantTimeEquals(it, expected) } == true

    private suspend fun refuse(link: ConnectLink, reason: String): Nothing {
        try {
            link.close(reason)
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
        }
        throw ConnectHandshakeException(reason)
    }

    private suspend fun read(link: ConnectLink): ConnectMessage {
        val message = link.receive() ?: throw ConnectHandshakeException(ConnectReason.AUTH)
        if (message is ConnectMessage.Bye) throw ConnectHandshakeException(message.reason.ifBlank { ConnectReason.DISCONNECTED })
        return message
    }

    private suspend inline fun <reified T : ConnectMessage> expect(link: ConnectLink): T =
        read(link) as? T ?: throw ConnectHandshakeException(ConnectReason.AUTH)

    companion object {
        const val PAIR_TIMEOUT_MS = 60_000L
        const val HANDSHAKE_READ_TIMEOUT_MS = 15_000
        const val SESSION_READ_TIMEOUT_MS = 45_000
    }
}
