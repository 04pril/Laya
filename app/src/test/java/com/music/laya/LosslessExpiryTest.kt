package com.music.laya

import com.music.laya.data.settings.AppSettings
import com.music.laya.data.settings.AudioQuality
import com.music.laya.data.sources.LosslessSource
import com.music.laya.data.sources.SourceConfig
import com.music.laya.data.sources.SourceKind
import com.music.laya.data.sources.SourceRegistry
import com.music.laya.data.sources.lossless.LosslessProvider
import com.music.laya.data.sources.lossless.LosslessStore
import com.music.laya.data.sources.lossless.VerificationLoss
import com.music.laya.data.sources.lossless.VerificationRequired
import com.music.laya.data.sources.lossless.ZarzSession
import com.music.laya.platform.HttpResponse
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancelChildren
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.yield
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * A Tidal/Qobuz session that runs out or is refused switches its source off and is reported once, so an "on" switch
 * always has a session behind it. The fake broker requires a challenge to re-grant an expired session.
 */
class LosslessExpiryTest {

    private val store = mutableMapOf<String, String?>()
    private val configsBefore = SourceRegistry.configs.value
    private val wifiBefore = AppSettings.audioQualityWifi.value
    private val meteredBefore = AppSettings.meteredConnection.value
    private lateinit var qobuzSession: ZarzSession
    private lateinit var tidalSession: ZarzSession
    private lateinit var bootstrapStarted: CompletableDeferred<Unit>
    private lateinit var bootstrapReply: CompletableDeferred<Unit>

    @Before
    fun setUp() {
        useAndroidSourcesHost()
        LosslessStore.read = { store[it] }
        LosslessStore.write = { key, value -> store[key] = value }
        LosslessProvider.Qobuz.session.forget() // the singleton's state outlives a test
        store.clear()
        qobuzSession = session("qobuz-web@1")
        tidalSession = session("tidal-web@1")
        bootstrapStarted = CompletableDeferred()
        bootstrapReply = CompletableDeferred(Unit)
        AppSettings.meteredConnection.value = false
        quality(AudioQuality.LOSSLESS)
    }

    private fun quality(q: AudioQuality) { AppSettings.audioQualityWifi.value = q }

    /** Lets the watcher's chain (loss, then the owed notice, then the quality gate) run through. */
    private suspend fun settle() = repeat(10) { yield() }

    private fun session(version: String) = ZarzSession(version, { "test" }) { request ->
        check(request.url.substringBefore('?').endsWith("/bootstrap"))
        bootstrapStarted.complete(Unit)
        bootstrapReply.await()
        HttpResponse(200, emptyMap(), """{"challenge_id":"fixture"}""".encodeToByteArray(), request.url)
    }

    private fun CoroutineScope.watchExpiry(notify: suspend (LosslessProvider) -> Unit) =
        LosslessSource.watchExpiry(
            scope = this,
            sessionFor = { if (it == LosslessProvider.Qobuz) qobuzSession else tidalSession },
            notify = notify,
        )

    private suspend fun qobuzRunsOut() {
        store["zarz_session_qobuz-web"] = record(past)
        qobuzSession.reload()
        qobuzSession.check()
    }

    @After
    fun tearDown() {
        qobuzSession.forget()
        tidalSession.forget()
        bootstrapReply.complete(Unit)
        LosslessProvider.Qobuz.session.forget()
        SourceRegistry.configs.value = configsBefore
        AppSettings.audioQualityWifi.value = wifiBefore
        AppSettings.meteredConnection.value = meteredBefore
        LosslessStore.read = { null }
        LosslessStore.write = { _, _ -> }
    }

    private fun record(expiresAt: String) =
        """{"install_id":"i","session_id":"s","session_secret":"k","expires_at":"$expiresAt"}"""

    private val past = "2000-01-01T00:00:00Z"
    private val future = "2999-01-01T00:00:00Z"

    private fun qobuzOn(enabled: Boolean): SourceConfig {
        val qobuz = SourceConfig(kind = SourceKind.QOBUZ, enabled = enabled)
        SourceRegistry.configs.value = listOf(qobuz, SourceConfig(kind = SourceKind.YOUTUBE))
        return qobuz
    }

    private fun enabled(config: SourceConfig) = SourceRegistry.configs.value.first { it.id == config.id }.enabled

    /**
     * Qobuz verified, as a source switched on always is: with no session behind it the watcher turns the
     * switch off at once and silently (LosslessSource.watchExpiry), and there is no loss left to report.
     */
    private fun qobuzVerified() {
        store["zarz_session_qobuz-web"] = record(future)
        qobuzSession.reload()
    }

    // --- The session ---

    @Test
    fun `a session found expired at launch is lost once and cleared`() = runBlocking {
        store["zarz_session_launch-test"] = record(past)
        val session = session("launch-test@1")
        val losses = mutableListOf<Unit>()
        val watcher = launch(start = CoroutineStart.UNDISPATCHED) { session.lost.collect { losses += it } }

        session.reload()
        session.check()
        session.reload() // nothing left to lose the second time
        yield()

        assertEquals(1, losses.size)
        assertFalse(session.verified.value)
        assertTrue(session.expired.value)
        assertEquals(VerificationLoss.Expired, session.verificationLoss.value)
        assertTrue("stored secret cleared", store["zarz_session_launch-test"]!!.contains("\"session_id\":\"\""))
        watcher.cancel()
    }

    @Test
    fun `a session that ran out is lost on its next call if bootstrap challenges`() = runBlocking {
        store["zarz_session_call-test"] = record(past)
        val session = session("call-test@1")
        val losses = mutableListOf<Unit>()
        val watcher = launch(start = CoroutineStart.UNDISPATCHED) { session.lost.collect { losses += it } }

        val refused = runCatching { session.get("/qbz/track/search?query=x") }.exceptionOrNull()
        assertTrue("refused as unverified, got $refused", refused is VerificationRequired)
        yield()

        assertEquals(1, losses.size)
        assertTrue(session.expired.value)
        watcher.cancel()
    }

    @Test
    fun `switching off by hand is not a loss`() = runBlocking {
        store["zarz_session_hand-test"] = record(future)
        val session = ZarzSession("hand-test@1") { "test" }
        assertTrue(session.verified.value)
        val losses = mutableListOf<Unit>()
        val watcher = launch(start = CoroutineStart.UNDISPATCHED) { session.lost.collect { losses += it } }

        session.forget()
        yield()

        assertTrue(losses.isEmpty())
        assertFalse(session.verified.value)
        assertFalse(session.expired.value)
        watcher.cancel()
    }

    @Test
    fun `a held session states when it ends, and nothing once dropped`() {
        store["zarz_session_until-test"] = record(future)
        val session = ZarzSession("until-test@1") { "test" }
        assertEquals(kotlin.time.Instant.parse(future).toEpochMilliseconds(), session.expiresAtMs.value)
        assertTrue("shown as a local date", com.music.laya.platform.localDateTime(session.expiresAtMs.value!!).contains("2999"))

        session.forget()
        assertEquals(null, session.expiresAtMs.value)
    }

    @Test
    fun `an expired session states no end time`() = runBlocking {
        store["zarz_session_gone-test"] = record(past)
        val session = session("gone-test@1")
        session.reload()
        assertEquals(null, session.expiresAtMs.value)
        session.check()
    }

    @Test
    fun `a session still valid at launch is kept`() {
        store["zarz_session_valid-test"] = record(future)
        val session = ZarzSession("valid-test@1") { "test" }
        session.reload()
        assertTrue(session.verified.value)
        assertFalse(session.expired.value)
    }

    // --- The switch ---

    @Test
    fun `a lost session switches its source off and is reported once`() = runBlocking {
        qobuzVerified()
        val qobuz = qobuzOn(enabled = true)
        val notified = mutableListOf<LosslessProvider>()
        watchExpiry { notified += it }
        settle()

        qobuzRunsOut()
        settle()

        assertFalse(enabled(qobuz))
        assertEquals(listOf<LosslessProvider>(LosslessProvider.Qobuz), notified)
        coroutineContext.cancelChildren()
    }

    @Test
    fun `an expiry already standing when the app starts is handled`() = runBlocking {
        val qobuz = qobuzOn(enabled = true)
        store["zarz_session_qobuz-web"] = record(past)
        bootstrapReply = CompletableDeferred()
        qobuzSession.reload()
        withTimeout(5_000) { bootstrapStarted.await() }

        val notified = CompletableDeferred<LosslessProvider>()
        watchExpiry { notified.complete(it) }
        settle()
        assertTrue(enabled(qobuz))
        assertFalse(notified.isCompleted)

        bootstrapReply.complete(Unit)
        assertEquals(LosslessProvider.Qobuz, withTimeout(5_000) { notified.await() })
        assertFalse(enabled(qobuz))
        coroutineContext.cancelChildren()
    }

    @Test
    fun `a source already off is not announced when its session is lost`() = runBlocking {
        val qobuz = qobuzOn(enabled = false)
        val notified = mutableListOf<LosslessProvider>()
        watchExpiry { notified += it }
        settle()

        qobuzRunsOut()
        settle()

        assertFalse(enabled(qobuz))
        assertTrue(notified.isEmpty())
        coroutineContext.cancelChildren()
    }

    @Test
    fun `on a capped quality the source goes off at once but the notice waits for Lossless`() = runBlocking {
        quality(AudioQuality.HIGH)
        qobuzVerified()
        val qobuz = qobuzOn(enabled = true)
        val notified = mutableListOf<LosslessProvider>()
        watchExpiry { notified += it }
        settle()

        qobuzRunsOut()
        settle()
        assertFalse("switched off straight away", enabled(qobuz))
        assertTrue("no notice while not listening in lossless", notified.isEmpty())

        quality(AudioQuality.LOSSLESS)
        settle()
        assertEquals(listOf<LosslessProvider>(LosslessProvider.Qobuz), notified)

        quality(AudioQuality.HIGH)
        settle()
        quality(AudioQuality.LOSSLESS)
        settle()
        assertEquals("told once, not every time Lossless comes back", 1, notified.size)
        coroutineContext.cancelChildren()
    }

    @Test
    fun `a notice owed is dropped once the user verifies again`() = runBlocking {
        quality(AudioQuality.HIGH)
        qobuzOn(enabled = true)
        val notified = mutableListOf<LosslessProvider>()
        watchExpiry { notified += it }
        settle()
        qobuzRunsOut()
        settle()

        qobuzSession.forget() // turning on again starts verification with no session
        quality(AudioQuality.LOSSLESS)
        settle()

        assertTrue(notified.isEmpty())
        coroutineContext.cancelChildren()
    }

    @Test
    fun `a session that runs out with no request at all is found by the clock`() = runBlocking {
        quality(AudioQuality.HIGH) // capped: nothing asks the broker
        store["zarz_session_clock-test"] = record(past)
        val session = session("clock-test@1") // held, never reloaded or used
        val losses = mutableListOf<Unit>()
        val watcher = launch(start = CoroutineStart.UNDISPATCHED) { session.lost.collect { losses += it } }

        session.check()
        settle()

        assertEquals(1, losses.size)
        assertTrue(session.expired.value)
        watcher.cancel()
    }

    @Test
    fun `turning a source on drops the old session so it verifies again`() {
        store["zarz_session_qobuz-web"] = record(future)
        LosslessProvider.Qobuz.session.reload()
        assertTrue(LosslessProvider.Qobuz.session.verified.value)

        val toVerify = LosslessSource.toggled(on = true, LosslessProvider.Qobuz)

        assertEquals(LosslessProvider.Qobuz, toVerify)
        assertFalse(LosslessProvider.Qobuz.session.verified.value)
        assertFalse(LosslessProvider.Qobuz.session.expired.value)
    }

    @Test
    fun `turning a source off drops its session and asks for nothing`() {
        store["zarz_session_qobuz-web"] = record(future)
        LosslessProvider.Qobuz.session.reload()

        assertEquals(null, LosslessSource.toggled(on = false, LosslessProvider.Qobuz))
        assertFalse(LosslessProvider.Qobuz.session.verified.value)
    }

    @Test
    fun `verified drop during a loss already reports expired so watchExpiry never drops the notice`() = runBlocking {
        store["zarz_session_order-test"] = record(future)
        val session = session("order-test@1")
        assertTrue(session.verified.value)
        var expiredWhenUnverified: Boolean? = null
        var lossWhenUnverified: VerificationLoss? = null
        // Dispatchers.Unconfined runs synchronously on the _verified.value = false assignment itself.
        val observer = launch(Dispatchers.Unconfined) {
            session.verified.collect { verified ->
                if (!verified && expiredWhenUnverified == null) {
                    expiredWhenUnverified = session.expired.value
                    lossWhenUnverified = session.verificationLoss.value
                }
            }
        }

        store["zarz_session_order-test"] = record(past)
        session.reload()
        session.check()

        assertEquals(true, expiredWhenUnverified)
        assertEquals(VerificationLoss.Expired, lossWhenUnverified)
        observer.cancel()
    }
}
