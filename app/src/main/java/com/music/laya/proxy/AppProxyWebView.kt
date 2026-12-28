package com.music.laya.proxy

import android.content.Context
import android.webkit.HttpAuthHandler
import android.webkit.WebView
import androidx.core.content.ContextCompat
import androidx.webkit.ProxyConfig
import androidx.webkit.ProxyController
import androidx.webkit.WebViewFeature
import com.music.laya.data.AppProxyKind
import com.music.laya.data.AppProxyRoute
import com.music.laya.data.AppProxyScope
import com.music.laya.data.Http
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.HttpUrl
import kotlin.coroutines.resume

/** Discord's gateway and API calls are direct, so its sign-in page, sharing the process-wide override, stays direct too. */
private val DISCORD_HOSTS = listOf("discord.com", "discord.gg", "discordapp.com", "discordapp.net")

/** Why a page was not opened. */
enum class WebRouteRefusal { RESTART_NEEDED, TUNNEL_DOWN, SOCKS_LOGIN, NOT_APPLIED, BUSY }

/** What a page may do: load until it closes this, or not load at all. */
sealed interface WebRoute {
    class Open internal constructor(
        val proxied: Boolean,
        internal val onRevoked: () -> Unit,
        private val onClose: (Open) -> Unit,
    ) : WebRoute {
        fun close() = onClose(this)
    }

    class Refused(val reason: WebRouteRefusal) : WebRoute
}

/**
 * The open pages sharing WebView's one process-wide proxy override. A proxied page keeps it until it closes: a direct
 * page is refused meanwhile, and one already open is revoked before the override changes. Main thread only.
 */
internal class WebRoutes {
    private val changing = Mutex()
    private val pages = mutableListOf<WebRoute.Open>()

    /** What the override was last confirmed to be; null after a change that was never confirmed. */
    private var overridden: Boolean? = false

    /** [change] sets (true) or clears (false) the override and returns whether that was confirmed. */
    suspend fun open(proxied: Boolean, onRevoked: () -> Unit, change: suspend (Boolean) -> Boolean): WebRoute =
        changing.withLock {
            if (proxied) {
                pages.filter { !it.proxied }.forEach {
                    pages -= it
                    it.onRevoked()
                }
            } else if (pages.any { it.proxied }) {
                return@withLock WebRoute.Refused(WebRouteRefusal.BUSY)
            }
            if (overridden != proxied) {
                overridden = null
                if (!change(proxied)) return@withLock WebRoute.Refused(WebRouteRefusal.NOT_APPLIED)
                overridden = proxied
            }
            WebRoute.Open(proxied, onRevoked) { pages -= it }.also { pages += it }
        }
}

/** Spotify's API calls use the default client, so its pages are proxied exactly when that client is. */
internal fun proxiesSpotify(scope: AppProxyScope, route: AppProxyRoute): Boolean =
    scope == AppProxyScope.ALL && route.kind != AppProxyKind.DIRECT

/** Why a Spotify page can't use the [active] (process-frozen) route, or null when it can. */
internal fun spotifyRefusal(
    activeScope: AppProxyScope,
    active: AppProxyRoute,
    savedScope: AppProxyScope,
    saved: AppProxyRoute,
    tunnelReady: Boolean,
    tunnelBlocked: Boolean,
): WebRouteRefusal? {
    val proxied = proxiesSpotify(activeScope, active)
    val tunnelSaved = saved.kind == AppProxyKind.WIREGUARD_LOCAL
    return when {
        proxied != proxiesSpotify(savedScope, saved) -> WebRouteRefusal.RESTART_NEEDED
        !proxied -> null
        tunnelSaved && tunnelBlocked -> WebRouteRefusal.TUNNEL_DOWN
        // The saved tunnel route carries no listener port, so only its kind can be compared.
        saved.kind != active.kind || (!tunnelSaved && saved != active) -> WebRouteRefusal.RESTART_NEEDED
        tunnelSaved && !tunnelReady -> WebRouteRefusal.TUNNEL_DOWN
        active.kind == AppProxyKind.SOCKS5 && active.hasCredentials -> WebRouteRefusal.SOCKS_LOGIN
        else -> null
    }
}

/** The configured proxy's login when [host] is that proxy, else null: a website's own challenge never gets it. */
internal fun proxyLogin(
    route: AppProxyRoute,
    host: String?,
    realm: String?,
    tunnelLogin: (host: String?, realm: String?) -> Pair<String, String>?,
): Pair<String, String>? = when (route.kind) {
    AppProxyKind.WIREGUARD_LOCAL -> tunnelLogin(host, realm)
    AppProxyKind.HTTP, AppProxyKind.HTTPS ->
        (route.username to route.password).takeIf {
            route.hasCredentials && host != null && canonicalHost(host).let { it != null && it == canonicalHost(route.host) }
        }
    AppProxyKind.SOCKS5, AppProxyKind.DIRECT -> null
}

/** Chromium names the challenger in canonical form (punycode, compressed and bracketed IPv6); the setting is as typed. */
private fun canonicalHost(host: String): String? =
    runCatching { HttpUrl.Builder().scheme("https").host(host).build().host }.getOrNull()

/** Stops the page at once, ahead of its view being destroyed. */
internal fun WebView.cutNetwork() {
    settings.blockNetworkLoads = true
    stopLoading()
}

/** Android WebView does not inherit OkHttp proxy settings. */
object AppProxyWebView {
    private val routes = WebRoutes()

    /**
     * For Google login and lossless verification, which use the proxy whenever it is on. Null: load nothing. The
     * caller closes the route once its page is gone.
     */
    suspend fun prepare(context: Context): WebRoute.Open? {
        val route = Http.configuredRoute // process-frozen route, not unsaved editor state
        if (AppProxyStore.scope(context) != Http.proxyScope) return null
        if (Http.proxyScope == AppProxyScope.OFF) return open(context, proxied = false)
        val saved = AppProxyStore.read(context)
        // Importing a .conf or switching modes during onboarding updates
        // preferences but DOES NOT reconfigure OkHttp/native/WebView until
        // the app process restarts. Prevent a Google login from using the old
        // direct route before the chosen WireGuard mode has taken effect.
        if (saved.kind != route.kind) return null
        if (saved.kind != AppProxyKind.WIREGUARD_LOCAL && saved != route) return null
        if (saved.kind == AppProxyKind.WIREGUARD_LOCAL && !AppWireGuard.isReady) return null
        if (route.kind == AppProxyKind.DIRECT) return open(context, proxied = false)
        // If a selected native tunnel could not start, never show the Google
        // login screen with a possibly direct or unprotected WebView route.
        if (AppWireGuard.isBlocked) return null
        return open(context, proxied = true)
    }

    private suspend fun open(context: Context, proxied: Boolean): WebRoute.Open? =
        routes.open(proxied, onRevoked = {}) { change(context, it) } as? WebRoute.Open

    /**
     * For Spotify's login page and token harvest: proxied when everything is, direct otherwise. [onRevoked] must stop
     * the page there and then; it runs when a page that needs the proxy opens over a direct one.
     */
    suspend fun prepareSpotify(context: Context, onRevoked: () -> Unit): WebRoute {
        val scope = Http.proxyScope
        val route = Http.configuredRoute
        val refusal = withContext(Dispatchers.IO) {
            spotifyRefusal(
                scope, route, AppProxyStore.scope(context), AppProxyStore.read(context),
                AppWireGuard.isReady, AppWireGuard.isBlocked,
            )
        }
        if (refusal != null) return WebRoute.Refused(refusal)
        return routes.open(proxiesSpotify(scope, route), onRevoked) { change(context, it) }
    }

    /** Logs [route]'s page in to the proxy, once per request; a login already refused, or anyone else asking, is cancelled. */
    fun answerLogin(route: WebRoute.Open, handler: HttpAuthHandler, host: String?, realm: String?) {
        val login = if (route.proxied && handler.useHttpAuthUsernamePassword()) {
            proxyLogin(Http.configuredRoute, host, realm, AppWireGuard::credentialForWebView)
        } else null
        if (login != null) handler.proceed(login.first, login.second) else handler.cancel()
    }

    private suspend fun change(context: Context, proxied: Boolean): Boolean =
        if (proxied) applyRoute(context, Http.configuredRoute) else clearRoute(context)

    /** Separate transport setup so device tests exercise the real Chromium override. */
    internal suspend fun applyRoute(context: Context, route: AppProxyRoute): Boolean {
        if (!WebViewFeature.isFeatureSupported(WebViewFeature.PROXY_OVERRIDE)) return false
        val scheme = when (route.kind) { AppProxyKind.SOCKS5 -> "socks"; AppProxyKind.HTTPS -> "https"; else -> "http" }
        val host = if (":" in route.host) "[${route.host}]" else route.host
        // Do not permit the standard localhost / link-local bypass to
        // silently escape an explicitly selected app-local tunnel.
        val config = ProxyConfig.Builder()
            .addProxyRule("$scheme://$host:${route.port}")
            .removeImplicitRules()
            .apply { DISCORD_HOSTS.forEach { addBypassRule(it); addBypassRule("*.$it") } }
            .build()
        return confirmed { done ->
            ProxyController.getInstance().setProxyOverride(config, ContextCompat.getMainExecutor(context), done)
        }
    }

    private suspend fun clearRoute(context: Context): Boolean {
        if (!WebViewFeature.isFeatureSupported(WebViewFeature.PROXY_OVERRIDE)) return false
        return confirmed { done ->
            ProxyController.getInstance().clearProxyOverride(ContextCompat.getMainExecutor(context), done)
        }
    }

    // A provider that never invokes the override callback cannot leave
    // the login screen waiting indefinitely; fail closed after 5 seconds.
    private suspend fun confirmed(change: (Runnable) -> Unit): Boolean = withTimeoutOrNull(5_000) {
        suspendCancellableCoroutine<Boolean> { continuation ->
            try {
                change(Runnable { if (continuation.isActive) continuation.resume(true) })
            } catch (_: Exception) {
                if (continuation.isActive) continuation.resume(false)
            }
        }
    } ?: false
}
