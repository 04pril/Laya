package com.music.laya.data.sources.lossless

import com.music.laya.data.LosslessMissReason
import com.music.laya.platform.HttpRequest
import com.music.laya.platform.HttpResponse
import io.ktor.http.Url
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.JsonPrimitive
import java.io.IOException
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlin.time.Instant
import kotlin.time.TestTimeSource

class ZarzExpiredSessionTest {
    private val start = Instant.parse("2030-01-01T00:00:00Z")
    private val end = start + 2.hours
    private val newEnd = end + 24.hours
    private var now = start
    private val retryClock = TestTimeSource()

    private fun grant(expiry: Instant, id: String = "fixture") =
        """{"session_id":"$id","session_secret":"fixture-secret","expires_at":"$expiry"}"""

    private fun session(
        id: String,
        throttle: BrokerThrottle = BrokerThrottle(retryClock),
        execute: suspend (HttpRequest) -> Pair<Int, String>,
    ) = ZarzSession(
        appVersion = "past-end-$id@1",
        userAgent = { "test" },
        execute = { request ->
            val (code, body) = execute(request)
            HttpResponse(code, emptyMap(), body.encodeToByteArray(), request.url)
        },
        wallClock = { now },
        retryClock = retryClock,
        throttle = throttle,
        sleep = { ms -> retryClock += ms.milliseconds },
    )

    @Test
    fun reloadStartsSilentRegrantAndAcceptsAnExtendedGrantWithTheSameCredentials() = runBlocking {
        now = end
        val bootstrapStarted = CompletableDeferred<Unit>()
        val reply = CompletableDeferred<Unit>()
        val session = session("launch") { request ->
            assertEquals("/v2/bootstrap", Url(request.url).encodedPath)
            assertTrue(bootstrapStarted.complete(Unit))
            reply.await()
            200 to grant(newEnd)
        }
        val read = LosslessStore.read
        try {
            LosslessStore.read = { key -> if (key == "zarz_session_past-end-launch") grant(end) else read(key) }
            session.reload()
        } finally {
            LosslessStore.read = read
        }
        withTimeout(5_000) {
            try {
                bootstrapStarted.await()
                assertTrue(session.verified.value)
                assertFalse(session.expired.value)
                assertNull(session.expiresAtMs.value)
            } finally {
                reply.complete(Unit)
            }
            session.expiresAtMs.first { it == newEnd.toEpochMilliseconds() }
        }
        assertNull(session.verificationLoss.value)
    }

    @Test
    fun requestRetriesWithNewCredentialsWhenTheSessionExpiresMidRequest() = runBlocking {
        val calls = mutableListOf<String>()
        var bootstraps = 0
        val session = session("mid-request") { request ->
            when (Url(request.url).encodedPath) {
                "/v2/bootstrap" -> {
                    calls += "bootstrap"
                    200 to if (++bootstraps == 1) grant(end) else grant(newEnd, "regranted")
                }
                "/v2/stream" -> {
                    val id = checkNotNull(request.headers["X-Zarz-Session"])
                    calls += id
                    if (id == "fixture") {
                        now = end
                        503 to """{"origin":"provider","code":"PROVIDER_UNAVAILABLE","retryable":true,"retry_mode":"same_operation"}"""
                    } else {
                        200 to """{"ok":true}"""
                    }
                }
                else -> error("Unexpected broker request")
            }
        }
        session.verificationUrl()
        assertEquals(JsonPrimitive(true), session.get("/stream")["ok"])
        assertEquals(listOf("bootstrap", "fixture", "bootstrap", "regranted"), calls)
        assertFalse(session.expired.value)
    }

    @Test
    fun challengeReportsExpiredAndDoesNotSendTheSignedRequest() = runBlocking {
        val session = sessionWithRefusedRegrant("challenge", 200, """{"challenge_id":"past-end"}""")
        val required = assertFailsWith<VerificationRequired> { session.get("/stream") }
        assertEquals("past-end", Url(required.url).parameters["id"])
        assertEquals(VerificationLoss.Expired, session.verificationLoss.value)
        assertFalse(session.verified.value)
    }

    @Test
    fun refusalReportsExpiredWithoutTryingAgain() = runBlocking {
        val session = sessionWithRefusedRegrant("refusal", 403, """{"code":"VERIFY_REQUIRED"}""")
        repeat(2) {
            assertEquals("", assertFailsWith<VerificationRequired> { session.get("/stream") }.url)
        }
        assertEquals(VerificationLoss.Expired, session.verificationLoss.value)
        assertFalse(session.verified.value)
    }

    @Test
    fun rejectionAfterRegrantDoesNotStartAnotherBootstrap() = runBlocking {
        var bootstraps = 0
        val session = session("rejected-grant") { request ->
            when (Url(request.url).encodedPath) {
                "/v2/bootstrap" -> when (++bootstraps) {
                    1 -> 200 to grant(end)
                    2 -> 200 to grant(newEnd, "regranted")
                    else -> error("Recovery already used its bootstrap")
                }
                "/v2/stream" -> {
                    assertEquals("regranted", request.headers["X-Zarz-Session"])
                    401 to """{"origin":"gateway","code":"SESSION_INVALID"}"""
                }
                else -> error("Unexpected broker request")
            }
        }
        session.verificationUrl()
        now = end
        assertFailsWith<VerificationRequired> { session.get("/stream") }
        assertEquals(VerificationLoss.Rejected, session.verificationLoss.value)
        assertEquals(2, bootstraps)
    }

    private suspend fun sessionWithRefusedRegrant(id: String, status: Int, payload: String): ZarzSession {
        var bootstraps = 0
        return session(id) { request ->
            assertEquals("/v2/bootstrap", Url(request.url).encodedPath)
            when (++bootstraps) {
                1 -> 200 to grant(end)
                2 -> status to payload
                else -> error("Re-grant should not repeat")
            }
        }.also {
            it.verificationUrl()
            now = end
        }
    }

    @Test
    fun concurrentRequestsShareTheNetworkFailureAndCanRegrantLater() = runBlocking {
        var bootstraps = 0
        val started = CompletableDeferred<Unit>()
        val reply = CompletableDeferred<Unit>()
        val session = session("network") { request ->
            when (Url(request.url).encodedPath) {
                "/v2/bootstrap" -> when (++bootstraps) {
                    1 -> 200 to grant(end)
                    2 -> {
                        started.complete(Unit)
                        reply.await()
                        throw IOException("fixture transport failure")
                    }
                    3 -> 200 to grant(newEnd)
                    else -> error("Unexpected bootstrap")
                }
                "/v2/stream" -> 200 to """{"ok":true}"""
                else -> error("Unexpected broker request")
            }
        }
        session.verificationUrl()
        now = end
        withTimeout(5_000) {
            val first = async { assertFailsWith<ZarzException> { session.get("/stream") } }
            started.await()
            val second = async(start = CoroutineStart.UNDISPATCHED) {
                assertFailsWith<ZarzException> { session.get("/stream") }
            }
            assertFalse(second.isCompleted)
            reply.complete(Unit)
            first.await()
            second.await()
        }
        assertEquals(2, bootstraps)
        assertTrue(session.verified.value)
        assertNull(session.verificationLoss.value)
        retryClock += 3.seconds
        assertEquals(JsonPrimitive(true), session.get("/stream")["ok"])
        assertEquals(3, bootstraps)
    }

    @Test
    fun temporaryBootstrapResponsesKeepTheSessionForALaterAttempt() = runBlocking {
        for ((status, payload) in listOf(408 to "{}", 425 to "{}", 409 to """{"action":"retry_later"}""")) {
            now = start
            var bootstraps = 0
            val session = session("temporary-$status") { request ->
                when (Url(request.url).encodedPath) {
                    "/v2/bootstrap" -> when (++bootstraps) {
                        1 -> 200 to grant(end)
                        2 -> status to payload
                        3 -> 200 to grant(newEnd)
                        else -> error("Unexpected bootstrap")
                    }
                    "/v2/stream" -> {
                        assertEquals(3, bootstraps)
                        200 to """{"ok":true}"""
                    }
                    else -> error("Unexpected broker request")
                }
            }
            session.verificationUrl()
            now = end
            repeat(2) { assertFailsWith<ZarzException>("HTTP $status") { session.get("/stream") } }
            assertEquals(2, bootstraps, "HTTP $status")
            assertTrue(session.verified.value)
            assertFalse(session.expired.value)
            assertNull(session.verificationLoss.value)
            retryClock += 3.seconds
            assertEquals(JsonPrimitive(true), session.get("/stream")["ok"])
        }
    }

    @Test
    fun forgetDuringRegrantDiscardsTheGrant() = runBlocking {
        var bootstraps = 0
        lateinit var session: ZarzSession
        session = session("forget") { request ->
            assertEquals("/v2/bootstrap", Url(request.url).encodedPath)
            when (++bootstraps) {
                1 -> 200 to grant(end)
                2 -> {
                    session.forget()
                    200 to grant(newEnd)
                }
                else -> error("Forgotten sessions cannot re-grant")
            }
        }
        session.verificationUrl()
        now = end
        repeat(2) { assertFailsWith<VerificationRequired> { session.get("/stream") } }
        assertFalse(session.verified.value)
        assertNull(session.verificationLoss.value)
    }

    @Test
    fun bootstrap429RetainsTheSessionAndThrottlesTheOtherProvider() = runBlocking {
        val throttle = BrokerThrottle(retryClock)
        var bootstraps = 0
        val session = session("rate-limit", throttle) { request ->
            when (Url(request.url).encodedPath) {
                "/v2/bootstrap" -> when (++bootstraps) {
                    1 -> 200 to grant(end)
                    2 -> 429 to """{"retry_after":30}"""
                    3 -> 200 to grant(newEnd)
                    else -> error("Unexpected bootstrap")
                }
                "/v2/stream" -> 200 to """{"ok":true}"""
                else -> error("Unexpected broker request")
            }
        }
        val other = session("other-provider", throttle) { request ->
            assertEquals("/v2/bootstrap", Url(request.url).encodedPath)
            200 to grant(newEnd)
        }
        session.verificationUrl()
        other.verificationUrl()
        now = end
        repeat(2) {
            assertEquals(LosslessMissReason.RATE_LIMITED, assertFailsWith<ZarzException> { session.get("/stream") }.reason)
        }
        assertEquals(LosslessMissReason.RATE_LIMITED, assertFailsWith<ZarzException> { other.get("/stream") }.reason)
        assertEquals(2, bootstraps)
        assertTrue(session.verified.value)
        assertFalse(session.expired.value)
        retryClock += 30.seconds
        assertEquals(JsonPrimitive(true), session.get("/stream")["ok"])
        assertEquals(3, bootstraps)
    }
}
