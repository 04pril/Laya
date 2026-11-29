package com.music.laya.ios

import com.music.laya.data.TrackLog
import com.music.laya.data.innertube.potoken.BadWebViewException
import com.music.laya.data.innertube.potoken.PO_TOKEN_HTML
import com.music.laya.data.innertube.potoken.PoTokenException
import com.music.laya.data.innertube.potoken.PoTokenGenerator
import com.music.laya.data.innertube.potoken.PoTokenMinter
import com.music.laya.data.innertube.potoken.buildExceptionForJsError
import com.music.laya.data.innertube.potoken.parseChallengeData
import com.music.laya.data.innertube.potoken.parseIntegrityTokenData
import com.music.laya.data.innertube.potoken.stringToU8
import com.music.laya.data.innertube.potoken.u8ToBase64
import com.music.laya.platform.HttpRequest
import com.music.laya.platform.NetHttp
import com.music.laya.platform.currentTimeMillis
import kotlinx.coroutines.CancellableContinuation
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.IO
import kotlinx.coroutines.MainScope
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

/**
 * The hidden web page BotGuard runs in, supplied by the app (Swift, a WKWebView). Main thread only.
 *
 * [load] shows [html] as if served from https://www.youtube.com; every call the page makes on `PoTokenWebView` comes
 * back through `onMessage` as [method, args...].
 */
interface IosBotGuardPage {
    fun load(html: String, onMessage: (List<String>) -> Unit)
    fun evaluate(script: String)
    fun close()
}

/** Set at launch by the app; null leaves iOS without web PoTokens. */
object IosBotGuard {
    var makePage: (() -> IosBotGuardPage)? = null

    /**
     * Web PoTokens for a track every tokenless ask failed on (#45): InnerTubeXResolver's fallback provider. The page
     * is built on first use, not at launch, so a listener who never meets such a track never pays for it.
     */
    fun generator(): PoTokenGenerator = PoTokenGenerator(
        createMinter = { IosPoTokenMinter.create() },
        available = { makePage != null },
    )
}

/**
 * Android's PoTokenWebView on iOS: the same page ([PO_TOKEN_HTML]), the same BotGuard service calls and the same
 * minting, with the page's calls reaching here through WKWebView's message handler instead of a JavaScript interface.
 */
internal class IosPoTokenMinter private constructor(
    private val page: IosBotGuardPage,
    private val ready: CancellableContinuation<IosPoTokenMinter>,
) : PoTokenMinter {
    private val scope = MainScope()
    private var initResumed = false
    private var closed = false
    private var expiresAtMs = Long.MAX_VALUE
    private var counter = 0L
    private val pending = HashMap<String, CancellableContinuation<String>>()

    override var isDead: Boolean = false
        private set

    override val isExpired: Boolean get() = currentTimeMillis() > expiresAtMs

    private fun start() {
        // The page calls PoTokenWebView.x(...) as on Android; here each forwards to the app's message handler.
        val html = PO_TOKEN_HTML
            .replaceFirst("<script>", "<script>\n$BRIDGE\n")
            .replaceFirst("</script>", "\n$JS_INTERFACE.downloadAndRunBotguard()</script>")
        page.load(html, ::onMessage)
    }

    private fun onMessage(message: List<String>) {
        val args = message.drop(1)
        when (message.firstOrNull()) {
            "downloadAndRunBotguard" -> downloadAndRunBotguard()
            "onJsInitializationError" -> fail(buildExceptionForJsError(args.firstOrNull().orEmpty()))
            "onRunBotguardResult" -> onRunBotguardResult(args.firstOrNull().orEmpty())
            "onMinterCreated" -> if (!initResumed) { initResumed = true; ready.resume(this) }
            "onObtainPoTokenResult" -> {
                val cont = pending.remove(args.getOrNull(0)) ?: return
                runCatching { u8ToBase64(args.getOrNull(1).orEmpty()) }
                    .onSuccess { cont.resume(it) }
                    .onFailure { cont.resumeWithException(it) }
            }
            "onObtainPoTokenError" -> pending.remove(args.getOrNull(0))?.resumeWithException(PoTokenException(args.getOrNull(1).orEmpty()))
            // window.onerror: before start-up the page is unusable here, after it this one is.
            "uncaught" -> {
                val error = args.firstOrNull().orEmpty()
                TrackLog.w(TAG, "JS: $error")
                if (initResumed) {
                    isDead = true
                    val e = PoTokenException(error)
                    close()
                    pending.values.toList().also { pending.clear() }.forEach { runCatching { it.resumeWithException(e) } }
                } else {
                    fail(BadWebViewException(error))
                }
            }
            "log" -> TrackLog.d(TAG, "JS: ${args.firstOrNull().orEmpty()}")
        }
    }

    private fun downloadAndRunBotguard() {
        botguardRequest("https://www.youtube.com/api/jnn/v1/Create", "[ \"$REQUEST_KEY\" ]") { body ->
            val challenge = parseChallengeData(body)
            page.evaluate(
                """try {
                    data = $challenge
                    runBotGuard(data).then(function (result) {
                        this.webPoSignalOutput = result.webPoSignalOutput
                        $JS_INTERFACE.onRunBotguardResult(result.botguardResponse)
                    }, function (error) {
                        $JS_INTERFACE.onJsInitializationError(error + "\n" + error.stack)
                    })
                } catch (error) {
                    $JS_INTERFACE.onJsInitializationError(error + "\n" + error.stack)
                }""",
            )
        }
    }

    private fun onRunBotguardResult(botguardResponse: String) {
        botguardRequest("https://www.youtube.com/api/jnn/v1/GenerateIT", "[ \"$REQUEST_KEY\", \"$botguardResponse\" ]") { body ->
            val (integrityToken, lifetimeSec) = try {
                parseIntegrityTokenData(body)
            } catch (e: Exception) {
                return@botguardRequest fail(PoTokenException("parseIntegrityTokenData failed: ${e.message}"))
            }
            // Ten minutes short of the token's own lifetime, as on Android.
            expiresAtMs = currentTimeMillis() + (lifetimeSec - 600).coerceAtLeast(60) * 1000
            page.evaluate(
                """try {
                    this.integrityToken = $integrityToken
                    createPoTokenMinter(webPoSignalOutput, integrityToken).then(function() {
                        $JS_INTERFACE.onMinterCreated()
                    }).catch(function(error) {
                        $JS_INTERFACE.onJsInitializationError(error + "\n" + (error.stack || ''))
                    })
                } catch (error) {
                    $JS_INTERFACE.onJsInitializationError(error + "\n" + error.stack)
                }""",
            )
        }
    }

    override suspend fun generatePoToken(identifier: String): String {
        if (isDead || closed) throw PoTokenException("PoToken page is dead/closed; it must be recreated")
        return try {
            withTimeout(GENERATE_TIMEOUT_MS) {
                withContext(Dispatchers.Main) {
                    suspendCancellableCoroutine { cont ->
                        val key = "$identifier#${++counter}"
                        pending[key] = cont
                        cont.invokeOnCancellation { pending.remove(key) }
                        page.evaluate(
                            """(function() {
                                var requestKey = "$key"
                                try {
                                    var u8Identifier = ${stringToU8(identifier)}
                                    obtainPoToken(u8Identifier).then(function(poTokenU8) {
                                        $JS_INTERFACE.onObtainPoTokenResult(requestKey, poTokenU8.join(","))
                                    }).catch(function(error) {
                                        $JS_INTERFACE.onObtainPoTokenError(requestKey, error + "\n" + (error.stack || ''))
                                    })
                                } catch (error) {
                                    $JS_INTERFACE.onObtainPoTokenError(requestKey, error + "\n" + error.stack)
                                }
                            })()""",
                        )
                    }
                }
            }
        } catch (e: TimeoutCancellationException) {
            isDead = true
            throw PoTokenException("poToken generation timed out after ${GENERATE_TIMEOUT_MS}ms")
        }
    }

    /** One BotGuard service call, through the app's own transport (and its proxy), answered back on main. */
    private fun botguardRequest(url: String, data: String, handle: (String) -> Unit) {
        scope.launch {
            val response = withContext(Dispatchers.IO) {
                runCatching {
                    NetHttp.execute(
                        HttpRequest(
                            url = url,
                            method = "POST",
                            headers = mapOf(
                                "User-Agent" to USER_AGENT,
                                "Accept" to "application/json",
                                "x-goog-api-key" to GOOGLE_API_KEY,
                                "x-user-agent" to "grpc-web-javascript/0.1",
                            ),
                            body = data.encodeToByteArray(),
                            contentType = "application/json+protobuf",
                            callTimeoutMs = 20_000,
                        ),
                    )
                }
            }
            val body = response.getOrNull()?.takeIf { it.code == 200 }?.text()
            if (closed) return@launch
            if (body.isNullOrEmpty()) {
                fail(PoTokenException("Invalid botguard response (code=${response.getOrNull()?.code}, ${response.exceptionOrNull()?.message ?: "empty body"})"))
            } else {
                runCatching { handle(body) }.onFailure { fail(it) }
            }
        }
    }

    private fun fail(error: Throwable) {
        TrackLog.w(TAG, "PoToken page failed: ${error::class.simpleName}: ${error.message?.take(200)}")
        close()
        if (!initResumed) {
            initResumed = true
            runCatching { ready.resumeWithException(error) }
        }
    }

    override fun close() {
        if (closed) return
        closed = true
        scope.cancel()
        page.close()
    }

    companion object {
        private const val TAG = "IosPoToken"
        // The same key, request key and user agent the Android page uses.
        private const val GOOGLE_API_KEY = "AIzaSyDyT5W0Jh49F30Pqqtyfdf7pDLFKLJoAnw"
        private const val REQUEST_KEY = "O43z0dpjhgX20SCx4KAo"
        private const val USER_AGENT = "Mozilla/5.0 (Windows NT 10.0; Win64; x64) " +
            "AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.3"
        private const val JS_INTERFACE = "PoTokenWebView"
        private const val INIT_TIMEOUT_MS = 45_000L
        private const val GENERATE_TIMEOUT_MS = 15_000L

        /** The page's `PoTokenWebView` calls, each posted to the app's WKWebView message handler. */
        private val BRIDGE = """
            (function() {
              function post(args) { window.webkit.messageHandlers.layaBotGuard.postMessage(args.map(function (a) { return String(a) })) }
              window.$JS_INTERFACE = {
                downloadAndRunBotguard: function () { post(['downloadAndRunBotguard']) },
                onJsInitializationError: function (e) { post(['onJsInitializationError', e]) },
                onRunBotguardResult: function (r) { post(['onRunBotguardResult', r]) },
                onMinterCreated: function () { post(['onMinterCreated']) },
                onObtainPoTokenResult: function (k, v) { post(['onObtainPoTokenResult', k, v]) },
                onObtainPoTokenError: function (k, e) { post(['onObtainPoTokenError', k, e]) }
              };
              window.addEventListener('error', function (ev) { post(['uncaught', 'Uncaught ' + ev.message]) });
            })();
        """.trimIndent()

        /** A page that has run BotGuard and holds a minter, or the reason it could not. */
        suspend fun create(): IosPoTokenMinter {
            val makePage = IosBotGuard.makePage ?: throw BadWebViewException("No web page host on this build")
            var created: IosPoTokenMinter? = null
            try {
                return withTimeout(INIT_TIMEOUT_MS) {
                    withContext(Dispatchers.Main) {
                        suspendCancellableCoroutine { cont ->
                            val minter = IosPoTokenMinter(makePage(), cont)
                            created = minter
                            minter.start()
                        }
                    }
                }
            } catch (e: TimeoutCancellationException) {
                withContext(NonCancellable + Dispatchers.Main) { created?.let { it.initResumed = true; it.close() } }
                throw PoTokenException("PoToken page start-up timed out after ${INIT_TIMEOUT_MS}ms")
            } catch (e: CancellationException) {
                withContext(NonCancellable + Dispatchers.Main) { created?.let { it.initResumed = true; it.close() } }
                throw e
            }
        }
    }
}
