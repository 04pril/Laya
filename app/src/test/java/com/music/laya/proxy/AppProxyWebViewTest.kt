package com.music.laya.proxy

import com.music.laya.data.AppProxyKind
import com.music.laya.data.AppProxyRoute
import com.music.laya.data.AppProxyScope
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class AppProxyWebViewTest {
    private val http = AppProxyRoute(AppProxyKind.HTTP, "Proxy.example.com", 8080, "me", "secret")
    private val tunnel = AppProxyRoute(AppProxyKind.WIREGUARD_LOCAL, "127.0.0.1", 40123)
    private val savedTunnel = AppProxyRoute(AppProxyKind.WIREGUARD_LOCAL, "127.0.0.1", 9)

    private fun login(route: AppProxyRoute, host: String?) = proxyLogin(route, host, "realm") { _, _ -> null }

    private fun refusal(
        scope: AppProxyScope,
        active: AppProxyRoute,
        savedScope: AppProxyScope = scope,
        saved: AppProxyRoute = active,
        ready: Boolean = false,
        blocked: Boolean = false,
    ) = spotifyRefusal(scope, active, savedScope, saved, ready, blocked)

    @Test
    fun onlyTheConfiguredProxyHostGetsTheLogin() {
        assertEquals("me" to "secret", login(http, "proxy.example.com"))
        assertEquals("me" to "secret", login(http.copy(kind = AppProxyKind.HTTPS), "proxy.example.com"))
        for (host in listOf("accounts.spotify.com", "example.com", "proxy.example.com.evil.com", "evilproxy.example.com", "", null)) {
            assertNull(host, login(http, host))
        }
    }

    @Test
    fun hostsAreComparedInTheFormChromiumReports() {
        assertEquals("me" to "secret", login(http.copy(host = "2001:DB8:0::1"), "[2001:db8::1]"))
        assertEquals("me" to "secret", login(http.copy(host = "프록시.example"), "xn--3o2b05qmuo.example"))
        assertNull(login(http.copy(host = "2001:db8::1"), "[2001:db8::2]"))
    }

    @Test
    fun noLoginWithoutOneConfiguredOrForSocksAndDirect() {
        assertNull(login(AppProxyRoute(AppProxyKind.HTTP, "proxy.example.com", 8080), "proxy.example.com"))
        assertNull(login(http.copy(kind = AppProxyKind.SOCKS5), "proxy.example.com"))
        assertNull(login(AppProxyRoute.DIRECT, "proxy.example.com"))
    }

    @Test
    fun tunnelChecksHostAndRealmItself() {
        val asked = proxyLogin(tunnel, "127.0.0.1", "App WireGuard") { host, realm -> "$host" to "$realm" }
        assertEquals("127.0.0.1" to "App WireGuard", asked)
        assertNull(proxyLogin(tunnel, "accounts.spotify.com", "App WireGuard") { _, _ -> null })
    }

    @Test
    fun spotifyIsProxiedOnlyWhenEverythingIs() {
        assertTrue(proxiesSpotify(AppProxyScope.ALL, http))
        assertFalse(proxiesSpotify(AppProxyScope.LISTS_ONLY, http))
        assertFalse(proxiesSpotify(AppProxyScope.OFF, http))
        assertFalse(proxiesSpotify(AppProxyScope.ALL, AppProxyRoute.DIRECT))
    }

    @Test
    fun directScopesNeverRefuse() {
        assertNull(refusal(AppProxyScope.OFF, AppProxyRoute.DIRECT, saved = http))
        assertNull(refusal(AppProxyScope.LISTS_ONLY, http.copy(kind = AppProxyKind.SOCKS5)))
        assertNull(refusal(AppProxyScope.LISTS_ONLY, AppProxyRoute.FAIL_CLOSED, saved = savedTunnel, blocked = true))
    }

    @Test
    fun settingsNotInUseYetAreRefused() {
        val expected = WebRouteRefusal.RESTART_NEEDED
        assertEquals(expected, refusal(AppProxyScope.LISTS_ONLY, http, savedScope = AppProxyScope.ALL))
        assertEquals(expected, refusal(AppProxyScope.ALL, http, savedScope = AppProxyScope.LISTS_ONLY))
        assertEquals(expected, refusal(AppProxyScope.ALL, http, saved = http.copy(port = 1)))
        assertEquals(expected, refusal(AppProxyScope.ALL, http, saved = savedTunnel))
    }

    @Test
    fun allScopeOpensOnlyWhatWebViewCanProxy() {
        assertNull(refusal(AppProxyScope.ALL, http))
        assertNull(refusal(AppProxyScope.ALL, tunnel, saved = savedTunnel, ready = true))
        assertNull(refusal(AppProxyScope.ALL, AppProxyRoute(AppProxyKind.SOCKS5, "proxy.example.com", 1080)))
        assertEquals(WebRouteRefusal.SOCKS_LOGIN, refusal(AppProxyScope.ALL, http.copy(kind = AppProxyKind.SOCKS5)))
        assertEquals(WebRouteRefusal.TUNNEL_DOWN, refusal(AppProxyScope.ALL, tunnel, saved = savedTunnel))
        // A tunnel that failed to start leaves a loopback listener that refuses everything as the active route.
        assertEquals(
            WebRouteRefusal.TUNNEL_DOWN,
            refusal(AppProxyScope.ALL, AppProxyRoute.FAIL_CLOSED, saved = savedTunnel, blocked = true),
        )
    }

    /** Records each override change; [confirm] is what WebView answers. */
    private class Override(var confirm: Boolean = true) {
        val changes = mutableListOf<Boolean>()
        suspend fun change(proxied: Boolean): Boolean { changes += proxied; return confirm }
    }

    @Test
    fun directPageWaitsOutNothingAndIsRefusedWhileAProxiedPageIsOpen() = runTest {
        val routes = WebRoutes()
        val override = Override()
        val google = routes.open(true, {}, override::change) as WebRoute.Open
        val harvest = routes.open(false, {}, override::change)
        assertEquals(WebRouteRefusal.BUSY, (harvest as WebRoute.Refused).reason)
        assertEquals(listOf(true), override.changes)

        google.close()
        assertFalse((routes.open(false, {}, override::change) as WebRoute.Open).proxied)
        assertEquals(listOf(true, false), override.changes)
    }

    @Test
    fun proxiedPageRevokesDirectOnesBeforeTheOverrideChanges() = runTest {
        val routes = WebRoutes()
        val events = mutableListOf<String>()
        routes.open(false, { events += "revoked" }) { events += "change $it"; true }
        routes.open(true, {}) { events += "change $it"; true }
        assertEquals(listOf("revoked", "change true"), events)
    }

    @Test
    fun proxiedPagesShareTheOverrideUntilTheLastCloses() = runTest {
        val routes = WebRoutes()
        val override = Override()
        val login = routes.open(true, {}, override::change) as WebRoute.Open
        val harvest = routes.open(true, {}, override::change) as WebRoute.Open
        harvest.close()
        harvest.close()
        assertTrue(routes.open(false, {}, override::change) is WebRoute.Refused)
        login.close()
        assertTrue(routes.open(false, {}, override::change) is WebRoute.Open)
        assertEquals(listOf(true, false), override.changes)
    }

    @Test
    fun unconfirmedChangeOpensNothingAndIsMadeAgain() = runTest {
        val routes = WebRoutes()
        val override = Override(confirm = false)
        assertEquals(WebRouteRefusal.NOT_APPLIED, (routes.open(true, {}, override::change) as WebRoute.Refused).reason)
        // The override may have been set after all, so a direct page has to clear it first.
        assertEquals(WebRouteRefusal.NOT_APPLIED, (routes.open(false, {}, override::change) as WebRoute.Refused).reason)
        override.confirm = true
        assertTrue(routes.open(false, {}, override::change) is WebRoute.Open)
        assertEquals(listOf(true, false, false), override.changes)
    }

    @Test
    @OptIn(ExperimentalCoroutinesApi::class)
    fun pageCancelledWhileTheOverrideChangesHoldsNothing() = runTest {
        val routes = WebRoutes()
        val never = CompletableDeferred<Boolean>()
        val login = async { routes.open(true, {}) { never.await() } }
        runCurrent()
        login.cancel()
        runCurrent()
        val override = Override()
        assertTrue(routes.open(false, {}, override::change) is WebRoute.Open)
        assertEquals(listOf(false), override.changes)
    }
}
