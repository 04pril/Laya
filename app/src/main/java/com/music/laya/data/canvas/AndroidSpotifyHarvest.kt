package com.music.laya.data.canvas

import android.annotation.SuppressLint
import android.app.Activity
import android.app.Application
import android.content.Context
import android.graphics.Bitmap
import android.net.Uri
import android.os.Bundle
import android.view.View
import android.view.ViewGroup
import android.webkit.CookieManager
import android.webkit.HttpAuthHandler
import android.webkit.JavascriptInterface
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebStorage
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.webkit.WebViewCompat
import androidx.webkit.WebViewFeature
import com.music.laya.data.DebugLog as Log
import com.music.laya.proxy.AppProxyWebView
import com.music.laya.proxy.WebRoute
import com.music.laya.proxy.cutNetwork
import java.lang.ref.WeakReference
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

/**
 * Android's half of [SpotifyToken]: loads the real web player in an offscreen
 * WebView with the listener's cookie applied and reads the token it mints for
 * itself by hooking fetch/XHR before its own bundle runs. Signing the request
 * ourselves isn't enough — see the note in [SpotifyToken].
 */
internal object AndroidSpotifyHarvest {

    private const val TAG = "SpotifyToken"
    private const val BRIDGE_NAME = "LayaSpotifyTokenBridge"
    private const val HARVEST_TIMEOUT_MS = 20_000L
    private const val SPOTIFY_ORIGIN = "https://open.spotify.com"

    private var onScreen: WeakReference<Activity>? = null

    /** Wires [SpotifyToken] to this harvester; called once from the Application. */
    fun install(context: Context) {
        val app = context.applicationContext
        (app as? Application)?.registerActivityLifecycleCallbacks(object : Application.ActivityLifecycleCallbacks {
            override fun onActivityResumed(activity: Activity) { onScreen = WeakReference(activity) }
            override fun onActivityPaused(activity: Activity) { if (onScreen?.get() === activity) onScreen = null }
            override fun onActivityCreated(activity: Activity, savedInstanceState: Bundle?) {}
            override fun onActivityStarted(activity: Activity) {}
            override fun onActivityStopped(activity: Activity) {}
            override fun onActivitySaveInstanceState(activity: Activity, outState: Bundle) {}
            override fun onActivityDestroyed(activity: Activity) {}
        })
        SpotifyToken.os = "android"
        SpotifyToken.osVersion = android.os.Build.VERSION.RELEASE.orEmpty()
        SpotifyToken.harvester = { cookie -> withContext(Dispatchers.Main) { harvestViaWebView(app, cookie) } }
    }

    @SuppressLint("SetJavaScriptEnabled")
    private suspend fun harvestViaWebView(context: Context, cookie: String): SpotifyToken.Harvested? {
        val deferred = CompletableDeferred<SpotifyToken.Harvested?>()
        var webView: WebView? = null
        val opened = AppProxyWebView.prepareSpotify(context) {
            webView?.cutNetwork()
            deferred.complete(null)
        }
        val route = when (opened) {
            is WebRoute.Open -> opened
            is WebRoute.Refused -> {
                Log.w(TAG, "Spotify token harvest refused: ${opened.reason}")
                return null
            }
        }

        return try {
            // The account may have changed while the route was prepared; its cookie must not reach the shared jar.
            currentCoroutineContext().ensureActive()
            val cookieManager = CookieManager.getInstance().apply {
                setAcceptCookie(true)
                setCookie("$SPOTIFY_ORIGIN/", "sp_dc=$cookie; Domain=.spotify.com; Path=/; Secure")
                setCookie("https://accounts.spotify.com/", "sp_dc=$cookie; Domain=.spotify.com; Path=/; Secure")
                flush()
            }
            // The player caches its token in web storage and skips a fresh
            // /api/token request if a live one is already sitting there, leaving
            // the hook with nothing to see — wipe storage so every harvest forces
            // a real mint.
            runCatching { WebStorage.getInstance().deleteAllData() }

            val hookScript = SpotifyToken.hookScript("$BRIDGE_NAME.onTokenPayload")
            val activity = onScreen?.get()?.takeUnless { it.isFinishing || it.isDestroyed }
            val view = WebView(activity ?: context)
            webView = view
            with(view) {
                settings.javaScriptEnabled = true
                settings.domStorageEnabled = true
                settings.userAgentString = CANVAS_UA
                cookieManager.setAcceptThirdPartyCookies(this, true)
                addJavascriptInterface(TokenBridge(deferred), BRIDGE_NAME)

                val documentStart = WebViewFeature.isFeatureSupported(WebViewFeature.DOCUMENT_START_SCRIPT)
                if (documentStart) {
                    WebViewCompat.addDocumentStartJavaScript(this, hookScript, setOf(SPOTIFY_ORIGIN))
                }
                // Always attach a WebViewClient: without one, loadUrl("https://open.spotify.com/")
                // dispatches ACTION_VIEW to the system and launches the installed Spotify app.
                webViewClient = object : WebViewClient() {
                    override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean =
                        !isAllowedHarvestUrl(request.url)

                    @Deprecated("Deprecated in Java")
                    override fun shouldOverrideUrlLoading(view: WebView, url: String?): Boolean =
                        !isAllowedHarvestUrl(url?.let(Uri::parse))

                    override fun onPageStarted(view: WebView, url: String?, favicon: Bitmap?) {
                        if (!documentStart) inject(view, url)
                    }

                    override fun onPageFinished(view: WebView, url: String?) {
                        if (!documentStart) inject(view, url)
                    }

                    override fun onReceivedHttpAuthRequest(
                        view: WebView,
                        handler: HttpAuthHandler,
                        host: String?,
                        realm: String?,
                    ) = AppProxyWebView.answerLogin(route, handler, host, realm)

                    override fun onReceivedError(view: WebView, request: WebResourceRequest, error: WebResourceError) {
                        if (request.isForMainFrame) giveUp(error.description)
                    }

                    override fun onReceivedHttpError(
                        view: WebView,
                        request: WebResourceRequest,
                        errorResponse: WebResourceResponse,
                    ) {
                        if (request.isForMainFrame) giveUp("HTTP ${errorResponse.statusCode}")
                    }

                    // No player, no token: waiting out the timeout would only hold SpotifyToken's lock.
                    private fun giveUp(why: CharSequence?) {
                        if (deferred.complete(null)) Log.w(TAG, "Spotify page failed to load: $why")
                    }

                    private fun inject(view: WebView, url: String?) {
                        if (url?.startsWith("$SPOTIFY_ORIGIN/") == true) {
                            view.evaluateJavascript(hookScript, null)
                        }
                    }
                }

                // A WebView with no window may throttle the player's start-up.
                alpha = 0.01f
                isFocusable = false
                importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS
                (activity?.window?.decorView as? ViewGroup)?.addView(this, ViewGroup.LayoutParams(1, 1))
                loadUrl("$SPOTIFY_ORIGIN/")
            }

            withTimeoutOrNull(HARVEST_TIMEOUT_MS) {
                // Immediate: a disconnect cuts the page off before it clears the cookies the page could set again.
                withContext(Dispatchers.Main.immediate) {
                    try {
                        deferred.await()
                    } catch (cancelled: CancellationException) {
                        view.cutNetwork()
                        throw cancelled
                    }
                }
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            Log.w(TAG, "Spotify token harvest failed")
            null
        } finally {
            runCatching {
                (webView?.parent as? ViewGroup)?.removeView(webView)
                webView?.removeJavascriptInterface(BRIDGE_NAME)
                webView?.stopLoading()
                webView?.destroy()
            }
            route.close()
        }
    }

    /** Keeps the hidden harvest WebView inside Spotify HTTPS pages and blocks app/intent redirects. */
    internal fun isAllowedHarvestUrl(uri: Uri?): Boolean {
        if (uri == null) return false
        if (!uri.scheme.equals("https", ignoreCase = true)) return false
        val host = uri.host?.lowercase() ?: return false
        return host == "spotify.com" || host.endsWith(".spotify.com")
    }

    /** Receives raw `/api/token` response bodies from the hooked page. */
    private class TokenBridge(private val deferred: CompletableDeferred<SpotifyToken.Harvested?>) {
        @JavascriptInterface
        fun onTokenPayload(payload: String?) {
            if (deferred.isCompleted) return
            SpotifyToken.parseHarvest(payload)?.let(deferred::complete)
        }
    }
}
