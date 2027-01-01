package com.music.laya.auth

import android.annotation.SuppressLint
import android.net.Uri
import android.view.View
import android.view.ViewGroup
import android.webkit.CookieManager
import android.webkit.HttpAuthHandler
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.net.toUri
import com.music.laya.R
import com.music.laya.proxy.AppProxyWebView
import com.music.laya.proxy.WebRoute
import com.music.laya.proxy.WebRouteRefusal
import com.music.laya.proxy.cutNetwork
import com.music.laya.ui.androidText
import kotlinx.coroutines.awaitCancellation

private const val LOGIN_URL =
    "https://accounts.spotify.com/login?continue=https%3A%2F%2Fopen.spotify.com%2F"

private val SPOTIFY_COOKIE_URLS = listOf(
    "https://open.spotify.com",
    "https://accounts.spotify.com",
    "https://www.spotify.com",
    "https://spotify.com",
)

private val LOGIN_HOST_SUFFIXES = listOf(
    "spotify.com", "scdn.co", "google.com", "gstatic.com", "facebook.com", "apple.com",
)

/**
 * WebView arrow keys only scroll; they never move between a page's fields and buttons. This moves focus to the
 * nearest control in the pressed direction and rings it, so a TV remote can work the sign-in pages. Enter (the
 * remote's centre key) then presses the button or opens the keyboard on the field, as the browser already does.
 */
private const val DPAD_NAV_JS = """
(function(){
  if (window.__dpadNav) return; window.__dpadNav = true;
  var st = document.createElement('style');
  st.textContent = ':focus{outline:3px solid #1ed760 !important;outline-offset:2px !important}';
  (document.head || document.documentElement).appendChild(st);
  var SEL = 'a[href],button,input:not([type=hidden]),select,textarea,[role=button],[role=link],[role=checkbox],[tabindex]:not([tabindex="-1"])';
  function shown(e){ var r = e.getBoundingClientRect(); return r.width > 0 && r.height > 0 && !e.disabled && getComputedStyle(e).visibility != 'hidden'; }
  document.addEventListener('keydown', function(ev){
    var d = {ArrowUp:[0,-1], ArrowDown:[0,1], ArrowLeft:[-1,0], ArrowRight:[1,0]}[ev.key];
    if (!d) return;
    var cur = document.activeElement;
    var typing = cur && (cur.tagName == 'TEXTAREA' || (cur.tagName == 'INPUT' && !/^(button|submit|checkbox|radio)$/.test(cur.type)));
    if (typing && d[0] != 0 && cur.value) return;
    var all = Array.prototype.filter.call(document.querySelectorAll(SEL), shown);
    if (!all.length) return;
    var best = null, bestScore = 1e9;
    if (!cur || cur == document.body || all.indexOf(cur) < 0) { best = all[0]; }
    else {
      var a = cur.getBoundingClientRect(), ax = a.left + a.width/2, ay = a.top + a.height/2;
      all.forEach(function(e){
        if (e == cur) return;
        var b = e.getBoundingClientRect(), bx = b.left + b.width/2, by = b.top + b.height/2;
        var along = (bx-ax)*d[0] + (by-ay)*d[1];
        if (along <= 1) return;
        var across = Math.abs((bx-ax)*d[1]) + Math.abs((by-ay)*d[0]);
        var score = along + across*3;
        if (score < bestScore) { bestScore = score; best = e; }
      });
    }
    if (!best) return;
    ev.preventDefault();
    best.focus({preventScroll:true});
    best.scrollIntoView({block:'center', behavior:'smooth'});
  }, true);
})();
"""

private fun hostMatches(uri: Uri?, suffixes: List<String>): Boolean {
    if (uri?.scheme != "https") return false
    val host = uri.host?.lowercase() ?: return false
    return suffixes.any { host == it || host.endsWith(".$it") }
}

private fun isLoginHost(uri: Uri?) = hostMatches(uri, LOGIN_HOST_SUFFIXES)

/**
 * Signs the login WebView out of Spotify. Disconnecting only forgot the
 * stored cookie, and the WebView's own jar would have signed the next
 * "Sign in" straight back in. Only Spotify's cookies go — the same jar holds
 * the YouTube Music sign-in.
 */
fun clearSpotifyWebSession() {
    val cookies = CookieManager.getInstance()
    for (url in SPOTIFY_COOKIE_URLS) {
        val names = cookies.getCookie(url)?.split(";")
            ?.map { it.substringBefore("=").trim() }
            ?.filter { it.isNotEmpty() }
            .orEmpty()
        for (name in names) {
            val expired = "$name=; Max-Age=0; Expires=Thu, 01 Jan 1970 00:00:00 GMT; Path=/"
            cookies.setCookie(url, expired)
            cookies.setCookie(url, "$expired; Domain=.spotify.com")
        }
    }
    cookies.flush()
}

/**
 * In-app Spotify sign-in. Lets the real accounts.spotify.com page handle the
 * login, then hands the `sp_dc` cookie to [onConnected] once the page lands on
 * open.spotify.com.
 *
 * Must be hosted as a root overlay, like [DiscordLoginScreen], never inside the
 * page content: that subtree is the `hazeSource` and the glass backdrop, both of
 * which record it into a layer and draw it a second time. A WebView drawn twice
 * flickers, drops parts of the page, and on some devices takes the app down in
 * Chromium's draw functor.
 */
@Composable
fun SpotifyLoginScreen(
    onConnected: (String) -> Unit,
    modifier: Modifier = Modifier,
    // A TV remote has no touch: the page must take focus itself, or the D-pad never reaches it.
    focusPageOnLoad: Boolean = false,
) {
    var attempt by remember { mutableIntStateOf(0) }
    key(attempt) { SpotifyLoginAttempt(onConnected, onRetry = { attempt++ }, modifier, focusPageOnLoad) }
}

@Composable
private fun SpotifyLoginAttempt(
    onConnected: (String) -> Unit,
    onRetry: () -> Unit,
    modifier: Modifier,
    focusPageOnLoad: Boolean,
) {
    val context = LocalContext.current
    var webView by remember { mutableStateOf<WebView?>(null) }
    var route by remember { mutableStateOf<WebRoute?>(null) }
    var loadError by remember { mutableStateOf<String?>(null) }

    LaunchedEffect(Unit) {
        val opened = AppProxyWebView.prepareSpotify(context) {
            webView?.cutNetwork()
            route = WebRoute.Refused(WebRouteRefusal.BUSY)
        }
        if (route == null) route = opened
        if (opened is WebRoute.Open) {
            try {
                awaitCancellation()
            } finally {
                opened.close()
            }
        }
    }

    val error = loadError
    when (val current = route) {
        null -> Box(modifier.fillMaxSize(), contentAlignment = Alignment.Center) { CircularProgressIndicator() }
        is WebRoute.Refused -> LoginFailure(refusalText(current.reason), detail = null, onRetry, modifier)
        is WebRoute.Open -> if (error != null) {
            LoginFailure(
                if (current.proxied) {
                    androidText(
                        "프록시를 통해 Spotify 페이지를 열지 못했습니다. 프록시 주소와 로그인 정보를 확인한 뒤 다시 시도해 주세요.",
                        "Couldn't open Spotify through the proxy. Check the proxy's address and login, then try again.",
                    )
                } else {
                    androidText(
                        "Spotify 페이지를 열지 못했습니다. 인터넷 연결을 확인한 뒤 다시 시도해 주세요.",
                        "Couldn't open Spotify. Check your internet connection, then try again.",
                    )
                },
                detail = error,
                onRetry,
                modifier,
            )
        } else {
            SpotifyLoginPage(
                route = current,
                onConnected = onConnected,
                onLoadFailed = { loadError = it },
                webView = webView,
                onWebView = { webView = it },
                modifier = modifier,
                focusPageOnLoad = focusPageOnLoad,
            )
        }
    }
}

@Composable
private fun refusalText(reason: WebRouteRefusal): String = when (reason) {
    WebRouteRefusal.RESTART_NEEDED -> androidText(
        "바꾼 프록시 설정이 아직 적용되지 않았습니다. Laya를 다시 연 뒤 로그인해 주세요.",
        "Your new proxy settings aren't in use yet. Reopen Laya, then sign in.",
    )
    WebRouteRefusal.TUNNEL_DOWN -> androidText(
        "WireGuard를 시작하지 못해 Spotify 페이지를 열지 않았습니다. WireGuard 설정을 확인하고 Laya를 다시 열어 주세요.",
        "WireGuard didn't start, so the Spotify page wasn't opened. Check the WireGuard settings and reopen Laya.",
    )
    WebRouteRefusal.SOCKS_LOGIN -> androidText(
        "Android 브라우저는 사용자 이름과 비밀번호가 필요한 SOCKS5 프록시에 로그인할 수 없습니다. HTTP 또는 HTTPS 프록시를 사용해 주세요.",
        "Android's browser can't sign in to a SOCKS5 proxy with a user name and password. Use an HTTP or HTTPS proxy instead.",
    )
    WebRouteRefusal.NOT_APPLIED -> androidText(
        "브라우저 프록시 설정을 바꾸지 못했습니다. Android System WebView를 업데이트한 뒤 다시 시도해 주세요.",
        "Couldn't change the browser's proxy setting. Update Android System WebView, then try again.",
    )
    WebRouteRefusal.BUSY -> androidText(
        "다른 로그인 또는 인증 페이지가 프록시를 사용하고 있습니다. 그 페이지를 닫은 뒤 다시 시도해 주세요.",
        "Another sign-in or verification page is using the proxy. Close it, then try again.",
    )
}

@Composable
private fun LoginFailure(message: String, detail: String?, onRetry: () -> Unit, modifier: Modifier) {
    Column(
        modifier.fillMaxSize().padding(24.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp, Alignment.CenterVertically),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Text(message, textAlign = TextAlign.Center)
        if (!detail.isNullOrBlank()) {
            Text(
                detail,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                textAlign = TextAlign.Center,
            )
        }
        Button(onClick = onRetry) { Text(stringResource(R.string.retry)) }
    }
}

@SuppressLint("SetJavaScriptEnabled")
@Composable
private fun SpotifyLoginPage(
    route: WebRoute.Open,
    onConnected: (String) -> Unit,
    onLoadFailed: (String) -> Unit,
    webView: WebView?,
    onWebView: (WebView?) -> Unit,
    modifier: Modifier,
    focusPageOnLoad: Boolean,
) {
    var canGoBack by remember { mutableStateOf(false) }

    AndroidView(
        modifier = modifier.fillMaxSize(),
        factory = { context ->
            WebView(context).apply {
                // MATCH_PARENT, not the WRAP_CONTENT Compose hands a bare view:
                // see DiscordLoginScreen — a zero layout viewport collapses
                // any page sized off `height: 100%`, and Spotify's is.
                layoutParams = ViewGroup.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.MATCH_PARENT,
                )
                settings.javaScriptEnabled = true
                settings.domStorageEnabled = true
                // The device's own mobile Chrome, minus the WebView markers. A
                // desktop user agent served the desktop layout scaled into a
                // phone, where part of the page fell off screen.
                settings.userAgentString = browserUserAgent(settings.userAgentString)
                setBackgroundColor(0xFF121212.toInt())
                isFocusable = true
                isFocusableInTouchMode = true
                CookieManager.getInstance().setAcceptCookie(true)
                CookieManager.getInstance().setAcceptThirdPartyCookies(this, true)

                var sent = false
                webViewClient = object : WebViewClient() {
                    // Spotify's own pages and the identity providers its sign-in
                    // hands off to; anything else is not part of logging in.
                    override fun shouldOverrideUrlLoading(
                        view: WebView,
                        request: WebResourceRequest,
                    ): Boolean = !isLoginHost(request.url)

                    override fun onReceivedHttpAuthRequest(
                        view: WebView,
                        handler: HttpAuthHandler,
                        host: String?,
                        realm: String?,
                    ) = AppProxyWebView.answerLogin(route, handler, host, realm)

                    override fun onReceivedError(view: WebView, request: WebResourceRequest, error: WebResourceError) =
                        failed(view, request, error.description?.toString().orEmpty())

                    override fun onReceivedHttpError(
                        view: WebView,
                        request: WebResourceRequest,
                        errorResponse: WebResourceResponse,
                    ) {
                        // Spotify explains a 4xx on the page itself; a proxy's 407 and a server error leave it blank.
                        val status = errorResponse.statusCode
                        if (status == 407 || status >= 500) failed(view, request, "HTTP $status")
                    }

                    private fun failed(view: WebView, request: WebResourceRequest, why: String) {
                        // The player page itself isn't needed: its cookie is already there.
                        if (request.isForMainFrame && !finish(view, request.url.toString())) onLoadFailed(why)
                    }

                    override fun onPageFinished(view: WebView, url: String?) {
                        canGoBack = view.canGoBack()
                        if (focusPageOnLoad && !sent) {
                            view.requestFocus()
                            view.evaluateJavascript(DPAD_NAV_JS, null)
                        }
                        finish(view, url)
                    }

                    /** Hands the session over once the sign-in has landed on the player; true when it has. */
                    private fun finish(view: WebView, url: String?): Boolean {
                        if (sent) return true
                        if (url?.startsWith("https://open.spotify.com") != true) return false
                        val raw = CookieManager.getInstance().getCookie("https://open.spotify.com") ?: return false
                        val token = raw.split(";")
                            .map { it.trim() }
                            .firstOrNull { it.startsWith("sp_dc=") }
                            ?.substringAfter("=")
                            ?.takeIf { it.isNotBlank() }
                            ?: return false
                        sent = true
                        // Hide before handing over, so the web player this
                        // landed on doesn't flash up as the overlay tears down.
                        view.visibility = View.GONE
                        onConnected(token)
                        return true
                    }
                }
                onWebView(this)
                loadUrl(LOGIN_URL)
            }
        },
        onRelease = {
            onWebView(null)
            it.destroy()
        },
    )

    BackHandler(enabled = canGoBack) {
        webView?.goBack()
    }
}
