package com.music.laya.data.settings

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull

class ProxyServerAddressTest {
    @Test
    fun acceptsHttpHttpsAndSocksUrls() {
        val http = assertNotNull(ProxyServerAddress.parse(" http://192.0.2.1:8080 "))
        assertEquals("http", http.scheme)
        assertEquals("192.0.2.1", http.host)
        assertEquals(8080, http.port)
        assertEquals("https", ProxyServerAddress.parse("HTTPS://proxy.example:443/")?.scheme)
        val socks = assertNotNull(ProxyServerAddress.parse("socks5h://[2001:db8::1]:1080"))
        assertEquals("socks5", socks.scheme)
        assertEquals("2001:db8::1", socks.host)
        assertEquals("socks5h://[2001:db8::1]:1080", socks.toString())
        assertEquals("socks5", ProxyServerAddress.parse("socks5://proxy.example:1080")?.scheme)
    }

    @Test
    fun rejectsOtherUrlsAndInvalidPorts() {
        listOf(
            "ftp://proxy.example:21", "http://proxy.example", "http://proxy.example:0",
            "http://proxy.example:65536", "http://proxy.example:80/path",
            "http://proxy.example:80?key=value", "socks5h://:pass@proxy.example:1080",
            "socks5h://user:p%zz@proxy.example:1080", "http://user@a.example:1/x@proxy.example:80",
            "http://proxy.example:80?x@other.example:8080", "http://proxy.example:80#x@other.example:8080",
            "socks5h://user:p%FF@proxy.example:1080", "socks5h://user:p%0A@proxy.example:1080",
            "socks5h://[127.0.0.1]:1080", "socks5h://2001:db8::1:1080",
        ).forEach { assertNull(ProxyServerAddress.parse(it), it) }
    }

    @Test
    fun readsCredentialsFromTheLinkButNeverPrintsThem() {
        val socks = assertNotNull(ProxyServerAddress.parse("socks5h://user:secret@proxy.example:1080"))
        assertEquals("socks5", socks.scheme)
        assertEquals("proxy.example", socks.host)
        assertEquals(1080, socks.port)
        assertEquals("user", socks.username)
        assertEquals("secret", socks.password)
        assertEquals("socks5h://proxy.example:1080", socks.toString())

        val https = assertNotNull(ProxyServerAddress.parse("https://me%40mail.example:p@ss%3Aw%C3%B6rd@proxy.example:89"))
        assertEquals("me@mail.example", https.username)
        assertEquals("p@ss:wörd", https.password)

        val userOnly = assertNotNull(ProxyServerAddress.parse("http://user@proxy.example:8080"))
        assertEquals("user", userOnly.username)
        assertEquals("", userOnly.password)
        assertEquals("", assertNotNull(ProxyServerAddress.parse("http://proxy.example:8080")).username)
    }
}
