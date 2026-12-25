package com.music.laya.connect

import okio.ByteString.Companion.decodeHex
import okio.ByteString.Companion.toByteString
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class ConnectCryptoVectorTest {
    @Test
    fun clientFramesMatchSwiftAes256GcmVector() {
        val key = "000102030405060708090a0b0c0d0e0f101112131415161718191a1b1c1d1e1f".decodeHex()
        val plain = """{"t":"ping"}""".encodeToByteArray()
        val client = ConnectCrypto.createCipher(key, key, isClient = true)
        val server = ConnectCrypto.createCipher(key, key, isClient = false)

        // No AAD. Nonces 4c4300010000000000000000 and 4c4300010000000000000001; output is ciphertext || tag.
        val vectors = listOf(
            "41dda96b8fe496e926a6e5319c865211d0f3070a50e789296576d537" to "Qd2pa4/klukmpuUxnIZSEdDzBwpQ54kpZXbVNw==",
            "34c0e8a11947a43f7b58efa0855890056d7394839cba28a499cca495" to "NMDooRlHpD97WO+ghViQBW1zlIOcuiikmcyklQ==",
        )
        for ((hex, base64) in vectors) {
            val sealed = client.seal(plain).toByteString()
            assertEquals(hex, sealed.hex())
            assertEquals(base64, sealed.base64())
            assertContentEquals(plain, server.open(hex.decodeHex().toByteArray()))
        }
    }

    @Test
    fun p256UsesSpkiDerAndAgreesOn32RawBytes() {
        val a = ConnectCrypto.newKeyPair()
        val b = ConnectCrypto.newKeyPair()
        val header = "3059301306072a8648ce3d020106082a8648ce3d03010703420004".decodeHex()
        for (key in listOf(a, b)) {
            assertEquals(91, key.publicSpki.size)
            assertEquals(header, key.publicSpki.substring(0, header.size))
        }
        val secret = ConnectCrypto.agree(a, b.publicSpki)
        assertEquals(32, secret.size)
        assertTrue(ConnectPairing.constantTimeEquals(secret, ConnectCrypto.agree(b, a.publicSpki)))
    }

    @Test
    fun onlyLanIpLiteralsAreAllowed() {
        listOf(
            "127.0.0.1", "10.1.2.3", "172.16.0.9", "192.168.1.20", "100.64.0.1",
            "100.127.255.255", "169.254.3.4", "fe80::1", "fd12::1", "::1", "[fc00::1]", "::ffff:192.168.1.20",
        ).forEach { assertTrue(ConnectTransport.isLanHost(it), it) }
        listOf(
            "localhost", "300.1.2.3", "127.1", "0x7f000001", "8.8.8.8", "100.63.255.255",
            "100.128.0.1", "172.32.0.1", "2001:4860::8888", "fec0::1", "fd00:::1", "::ffff:8.8.8.8",
        ).forEach { assertFalse(ConnectTransport.isLanHost(it), it) }
    }
}
