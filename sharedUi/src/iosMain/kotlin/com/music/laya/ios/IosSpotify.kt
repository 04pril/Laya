package com.music.laya.ios

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.statusBars
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material3.Button
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.UIKitView
import com.music.laya.data.settings.AppSettings
import com.music.laya.data.canvas.SpotifyToken
import com.music.laya.data.spotify.SpotifyAccount
import com.music.laya.data.spotify.SpotifyLibrary
import com.music.laya.sharedui.resources.Res
import com.music.laya.sharedui.resources.close
import com.music.laya.sharedui.resources.retry
import com.music.laya.sharedui.resources.spotify_sign_in
import kotlinx.cinterop.ObjCSignatureOverride
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.jetbrains.compose.resources.stringResource
import platform.CoreGraphics.CGRectMake
import platform.Foundation.NSDate
import platform.Foundation.NSError
import platform.Foundation.NSHTTPCookie
import platform.Foundation.NSHTTPCookieDomain
import platform.Foundation.NSHTTPCookieExpires
import platform.Foundation.NSHTTPCookieName
import platform.Foundation.NSHTTPCookiePath
import platform.Foundation.NSHTTPCookieSecure
import platform.Foundation.NSHTTPCookieValue
import platform.Foundation.NSHTTPURLResponse
import platform.Foundation.NSURL
import platform.Foundation.NSURLErrorCancelled
import platform.Foundation.NSURLRequest
import platform.Foundation.dateWithTimeIntervalSinceNow
import platform.Foundation.distantPast
import platform.UIKit.UIApplication
import platform.WebKit.WKNavigation
import platform.WebKit.WKNavigationAction
import platform.WebKit.WKNavigationActionPolicy
import platform.WebKit.WKNavigationDelegateProtocol
import platform.WebKit.WKNavigationResponse
import platform.WebKit.WKNavigationResponsePolicy
import platform.WebKit.WKScriptMessage
import platform.WebKit.WKScriptMessageHandlerProtocol
import platform.WebKit.WKUserContentController
import platform.WebKit.WKUserScript
import platform.WebKit.WKUserScriptInjectionTime
import platform.WebKit.WKWebView
import platform.WebKit.WKWebViewConfiguration
import platform.WebKit.WKWebsiteDataStore
import platform.WebKit.WKWebsiteDataTypeIndexedDBDatabases
import platform.WebKit.WKWebsiteDataTypeLocalStorage
import platform.WebKit.WKWebsiteDataTypeSessionStorage
import platform.darwin.NSObject
import kotlin.coroutines.resume
import kotlin.coroutines.suspendCoroutine

// Same as Android's SpotifyLoginScreen.
private const val LOGIN_URL = "https://accounts.spotify.com/login?continue=https%3A%2F%2Fopen.spotify.com%2F"
private val LOGIN_HOST_SUFFIXES = listOf("spotify.com", "scdn.co", "google.com", "gstatic.com", "facebook.com", "apple.com")

/** The browser UA the web player is loaded with; the same as the shared canvas code's. */
private const val SPOTIFY_UA =
    "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/122.0.0.0 Safari/537.36"

private const val BRIDGE = "layaSpotifyToken"

/** Why a page didn't load; null when the load was only replaced by another, or stopped by a policy (WebKit's 102). */
private fun loadFailure(error: NSError): String? =
    if (error.code == NSURLErrorCancelled || (error.domain == "WebKitErrorDomain" && error.code == 102L)) null
    else error.localizedDescription

/** The page's own HTTP status, null for a frame inside it. */
private fun pageStatus(response: WKNavigationResponse): Long? =
    (response.response as? NSHTTPURLResponse)?.statusCode?.takeIf { response.forMainFrame }

/** WebKit's own choice when a delegate does not make one. */
private fun defaultPolicy(response: WKNavigationResponse): WKNavigationResponsePolicy =
    if (response.canShowMIMEType) WKNavigationResponsePolicy.WKNavigationResponsePolicyAllow
    else WKNavigationResponsePolicy.WKNavigationResponsePolicyCancel

private class NavDelegate(
    val onFailed: (String) -> Unit,
    val onFinished: (String?) -> Unit,
) : NSObject(), WKNavigationDelegateProtocol {
    @ObjCSignatureOverride
    override fun webView(webView: WKWebView, didFinishNavigation: WKNavigation?) = onFinished(webView.URL?.absoluteString)

    @ObjCSignatureOverride
    override fun webView(webView: WKWebView, didFailProvisionalNavigation: WKNavigation?, withError: NSError) {
        loadFailure(withError)?.let(onFailed)
    }

    @ObjCSignatureOverride
    override fun webView(webView: WKWebView, didFailNavigation: WKNavigation?, withError: NSError) {
        loadFailure(withError)?.let(onFailed)
    }

    // Spotify explains a 4xx on the page itself; a server error leaves it blank.
    @ObjCSignatureOverride
    override fun webView(webView: WKWebView, decidePolicyForNavigationResponse: WKNavigationResponse, decisionHandler: (WKNavigationResponsePolicy) -> Unit) {
        decisionHandler(defaultPolicy(decidePolicyForNavigationResponse))
        pageStatus(decidePolicyForNavigationResponse)?.let { if (it >= 500) onFailed("HTTP $it") }
    }

    // Spotify's own pages and the identity providers its sign-in hands off to; anything else is not part of logging in.
    @ObjCSignatureOverride
    override fun webView(webView: WKWebView, decidePolicyForNavigationAction: WKNavigationAction, decisionHandler: (WKNavigationActionPolicy) -> Unit) {
        val url = decidePolicyForNavigationAction.request.URL
        val host = url?.host?.lowercase()
        val ok = decidePolicyForNavigationAction.targetFrame?.mainFrame != true ||
            (url?.scheme == "https" && host != null && LOGIN_HOST_SUFFIXES.any { host == it || host.endsWith(".$it") })
        decisionHandler(if (ok) WKNavigationActionPolicy.WKNavigationActionPolicyAllow else WKNavigationActionPolicy.WKNavigationActionPolicyCancel)
    }
}

/**
 * Completes [done] with the token the harvest page reports, or null at once when the page doesn't load: no player, no
 * token. One object for both because the web view holds its navigation delegate weakly, its message handler strongly.
 */
private class HarvestHandler(val done: CompletableDeferred<SpotifyToken.Harvested?>) :
    NSObject(), WKScriptMessageHandlerProtocol, WKNavigationDelegateProtocol {
    override fun userContentController(userContentController: WKUserContentController, didReceiveScriptMessage: WKScriptMessage) {
        SpotifyToken.parseHarvest(didReceiveScriptMessage.body as? String)?.let { done.complete(it) }
    }

    @ObjCSignatureOverride
    override fun webView(webView: WKWebView, didFailProvisionalNavigation: WKNavigation?, withError: NSError) {
        if (loadFailure(withError) != null) done.complete(null)
    }

    @ObjCSignatureOverride
    override fun webView(webView: WKWebView, didFailNavigation: WKNavigation?, withError: NSError) {
        if (loadFailure(withError) != null) done.complete(null)
    }

    @ObjCSignatureOverride
    override fun webView(webView: WKWebView, decidePolicyForNavigationResponse: WKNavigationResponse, decisionHandler: (WKNavigationResponsePolicy) -> Unit) {
        decisionHandler(defaultPolicy(decidePolicyForNavigationResponse))
        pageStatus(decidePolicyForNavigationResponse)?.let { if (it >= 400) done.complete(null) }
    }
}

/**
 * Spotify session on iOS: the `sp_dc` cookie lives in the Keychain only, and the bearer / client tokens the web
 * player mints from it are held in memory. Mirrors Android's SpotifyToken (offscreen web-player harvest).
 */
@OptIn(kotlinx.cinterop.ExperimentalForeignApi::class)
internal object IosSpotify {
    private const val KEY = "spotify_sp_dc"
    private const val HARVEST_TIMEOUT_MS = 20_000L

    /** Bumped whenever Spotify may have become reachable: the network changed, the app came back, a token was minted. Main thread only. */
    private val chances = MutableStateFlow(0)
    private var loadingAccount = false

    /** The proxy scope this launch runs with; a newly saved one waits for the app to be reopened. */
    private var launchMode = IosAppProxyMode.AllTraffic

    /** Before the first Spotify call: Keychain -> the shared setting flow (not its prefs), and the shared token's harvester. */
    fun restore() {
        IosNative.host?.let { launchMode = it.savedProxyMode() }
        Keychain.get(KEY)?.let { AppSettings.spotifySpdcToken.value = it }
        SpotifyToken.os = "ios"
        SpotifyToken.osVersion = "18.0"
        SpotifyToken.harvester = { cookie -> withTimeoutOrNull(HARVEST_TIMEOUT_MS) { harvest(cookie) } }
        SpotifyLibrary.auth = SpotifyLibrary.Auth {
            SpotifyToken.accessToken()?.let { SpotifyLibrary.Tokens(it, SpotifyToken.clientToken()) }
        }
    }

    fun adopt(spDc: String) {
        SpotifyToken.invalidate()
        Keychain.set(KEY, spDc)
        AppSettings.spotifySpdcToken.value = spDc
    }

    /** The app came back on screen: a playlist load that failed is worth another try. */
    fun retryAccount() { chances.value++ }

    /** The account's profile and playlists. While the playlists haven't loaded, every new chance tries them again. */
    suspend fun loadAccount(connected: Boolean) = coroutineScope {
        val network = launch { AppSettings.meteredConnection.drop(1).collect { if (it != null) retryAccount() } }
        while (true) {
            val seen = chances.value
            loadingAccount = true
            try { SpotifyAccount.refresh(connected) } finally { loadingAccount = false }
            // A loaded library always holds Liked Songs.
            if (!connected || SpotifyAccount.playlists.value.isNotEmpty()) break
            chances.first { it != seen }
        }
        network.cancel()
    }

    /**
     * Puts [store]'s Spotify pages on the app proxy when everything uses it; false: load nothing. The app's URLSession
     * proxy hooks do not configure WebKit. The native side also refuses while a newly saved scope waits for a
     * restart, which is no reason to stop when Spotify is direct under both the old scope and the new.
     */
    fun routeBrowser(store: WKWebsiteDataStore): Boolean {
        val host = IosNative.host ?: return false
        return host.configureBrowser(store) ||
            (launchMode != IosAppProxyMode.AllTraffic && host.savedProxyMode() != IosAppProxyMode.AllTraffic)
    }

    /** Forgets the cookie and signs the web view out of Spotify, or its jar would sign the next "Sign in" straight back in. */
    suspend fun signOut() {
        SpotifyToken.invalidate()
        Keychain.set(KEY, null)
        AppSettings.spotifySpdcToken.value = ""
        IosAuth.deleteCookies { it.trimStart('.').endsWith("spotify.com") }
    }

    /**
     * Loads the real web player offscreen with the cookie applied and reads the token it mints for itself by
     * hooking fetch/XHR before its own bundle runs (see Android's SpotifyToken for why signing it ourselves fails).
     */
    private suspend fun harvest(cookie: String): SpotifyToken.Harvested? = withContext(Dispatchers.Main) {
        val store = WKWebsiteDataStore.defaultDataStore()
        if (!routeBrowser(store)) return@withContext null
        val done = CompletableDeferred<SpotifyToken.Harvested?>()
        val sp = NSHTTPCookie.cookieWithProperties(
            mapOf(
                NSHTTPCookieName to "sp_dc", NSHTTPCookieValue to cookie, NSHTTPCookieDomain to ".spotify.com",
                NSHTTPCookiePath to "/", NSHTTPCookieSecure to "TRUE", NSHTTPCookieExpires to NSDate.dateWithTimeIntervalSinceNow(31_536_000.0),
            ),
        )
        if (sp != null) suspendCoroutine { c -> store.httpCookieStore.setCookie(sp) { c.resume(Unit) } }
        // The player skips minting when a live token is in web storage, leaving the hook nothing to see.
        suspendCoroutine { c ->
            store.removeDataOfTypes(
                setOf(WKWebsiteDataTypeLocalStorage, WKWebsiteDataTypeSessionStorage, WKWebsiteDataTypeIndexedDBDatabases),
                NSDate.distantPast,
            ) { c.resume(Unit) }
        }
        val handler = HarvestHandler(done)
        val controller = WKUserContentController().apply {
            addUserScript(WKUserScript(SpotifyToken.hookScript("window.webkit.messageHandlers.$BRIDGE.postMessage"), WKUserScriptInjectionTime.WKUserScriptInjectionTimeAtDocumentStart, false))
            addScriptMessageHandler(handler, BRIDGE)
        }
        val view = WKWebView(
            CGRectMake(0.0, 0.0, 1.0, 1.0),
            WKWebViewConfiguration().apply { websiteDataStore = store; userContentController = controller },
        ).apply { customUserAgent = SPOTIFY_UA; alpha = 0.01; userInteractionEnabled = false; navigationDelegate = handler }
        // Attached so WebKit does not suspend it; 1pt and near-transparent.
        UIApplication.sharedApplication.keyWindow?.addSubview(view)
        try {
            view.loadRequest(NSURLRequest.requestWithURL(NSURL.URLWithString("https://open.spotify.com/")!!))
            // loadAccount's own token is no news to it.
            done.await()?.also { if (!loadingAccount) chances.value++ }
        } finally {
            view.navigationDelegate = null
            controller.removeScriptMessageHandlerForName(BRIDGE)
            view.stopLoading()
            view.removeFromSuperview()
        }
    }
}

/** Full-screen Spotify sign-in: the real accounts page, closing itself once it lands on open.spotify.com with an `sp_dc` cookie. */
@Composable
internal fun IosSpotifyLoginScreen(onClose: () -> Unit) {
    var attempt by remember { mutableIntStateOf(0) }
    key(attempt) { IosSpotifyLoginAttempt(onClose, onRetry = { attempt++ }) }
}

@Composable
@OptIn(kotlinx.cinterop.ExperimentalForeignApi::class)
private fun IosSpotifyLoginAttempt(onClose: () -> Unit, onRetry: () -> Unit) {
    val scope = rememberCoroutineScope()
    var proxyUnavailable by remember { mutableStateOf(false) }
    var loadError by remember { mutableStateOf<String?>(null) }
    var sent = false
    val delegate = remember {
        NavDelegate(onFailed = { if (!sent) loadError = it }) { url ->
            if (!sent && url?.startsWith("https://open.spotify.com") == true) scope.launch {
                val token = IosAuth.cookieHeader("open.spotify.com")?.split(";")?.map { it.trim() }
                    ?.firstOrNull { it.startsWith("sp_dc=") }?.substringAfter("=")?.takeIf { it.isNotBlank() }
                if (token != null && !sent) { sent = true; IosSpotify.adopt(token); onClose() }
            }
        }
    }
    val webView = remember {
        WKWebView(
            frame = CGRectMake(0.0, 0.0, 0.0, 0.0),
            configuration = WKWebViewConfiguration().apply { websiteDataStore = WKWebsiteDataStore.defaultDataStore() },
        ).also { it.customUserAgent = SAFARI_AGENT; it.navigationDelegate = delegate }
    }
    DisposableEffect(webView) {
        onDispose {
            webView.navigationDelegate = null
            webView.stopLoading()
        }
    }
    LaunchedEffect(Unit) {
        if (!IosSpotify.routeBrowser(webView.configuration.websiteDataStore)) {
            proxyUnavailable = true
            return@LaunchedEffect
        }
        webView.loadRequest(NSURLRequest.requestWithURL(NSURL.URLWithString(LOGIN_URL)!!))
    }
    Surface(Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) {
        Column(Modifier.fillMaxSize().windowInsetsPadding(WindowInsets.statusBars)) {
            Row(Modifier.fillMaxWidth().padding(horizontal = 8.dp, vertical = 4.dp), verticalAlignment = Alignment.CenterVertically) {
                IconButton(onClick = onClose) { Icon(Icons.Rounded.Close, stringResource(Res.string.close)) }
                Text(stringResource(Res.string.spotify_sign_in), style = MaterialTheme.typography.titleMedium)
            }
            val error = loadError
            if (proxyUnavailable || error != null) {
                Column(
                    Modifier.fillMaxSize().padding(24.dp),
                    verticalArrangement = Arrangement.spacedBy(12.dp, Alignment.CenterVertically),
                    horizontalAlignment = Alignment.CenterHorizontally,
                ) {
                    Text(
                        if (proxyUnavailable) iosText(
                            "프록시를 적용하지 못해 Spotify 페이지를 열지 않았습니다. 프록시 설정을 확인하고 Laya를 다시 열어 주세요.",
                            "The proxy couldn't be applied, so the Spotify page wasn't opened. Check the proxy settings and reopen Laya.",
                        ) else iosText(
                            "Spotify 페이지를 열지 못했습니다. 인터넷 또는 프록시 연결을 확인한 뒤 다시 시도해 주세요.",
                            "Couldn't open Spotify. Check your internet or proxy connection, then try again.",
                        ),
                        textAlign = TextAlign.Center,
                    )
                    if (error != null) Text(
                        error,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        textAlign = TextAlign.Center,
                    )
                    Button(onClick = onRetry) { Text(stringResource(Res.string.retry)) }
                }
            } else {
                UIKitView(factory = { webView }, modifier = Modifier.fillMaxSize())
            }
        }
    }
}
