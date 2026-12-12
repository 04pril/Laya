package com.music.laya.data.sources.lossless

import com.music.laya.platform.HttpResponse
import io.ktor.http.Url
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds
import kotlin.time.Instant
import kotlin.time.TestTimeSource

class ZarzVerificationRecoveryTest {
    @Test
    fun allBrokerRequestsFollowTheWebViewProxyRoute() = runBlocking {
        val requestRoutes = mutableListOf<Pair<String, Boolean>>()
        val session = ZarzSession("verification-proxy-test@1", { "test" }) { request ->
            val path = Url(request.url).encodedPath
            requestRoutes += path to request.useAppProxyWhenEnabled
            val payload = when (path) {
                "/v2/bootstrap" -> """{"challenge_id":"challenge"}"""
                "/v2/session/exchange" ->
                    """{"session_id":"session","session_secret":"secret","expires_at":"2999-01-01T00:00:00Z"}"""
                "/v2/session/refresh" ->
                    """{"session_id":"session","session_secret":"secret","expires_at":"2999-01-02T00:00:00Z"}"""
                "/v2/qbz/track/search" -> "{}"
                else -> error("Unexpected broker request: $path")
            }
            HttpResponse(200, emptyMap(), payload.encodeToByteArray(), request.url)
        }

        session.verificationUrl()
        session.completeGrant("gr_test")
        session.renewNow()
        session.get("/qbz/track/search")

        assertEquals(
            listOf(
                "/v2/bootstrap" to true,
                "/v2/session/exchange" to true,
                "/v2/session/refresh" to true,
                "/v2/qbz/track/search" to true,
            ),
            requestRoutes,
        )
    }

    @Test
    fun aNewVerificationStartsAFreshChallenge() = runBlocking {
        var challenge = 0
        val session = ZarzSession("verification-restart-test@1", { "test" }) { request ->
            check(request.url.contains("/bootstrap?"))
            HttpResponse(200, emptyMap(), """{"challenge_id":"challenge-${++challenge}"}""".encodeToByteArray(), request.url)
        }

        assertEquals("challenge-1", Url(session.verificationUrl()).parameters["id"])
        assertEquals("challenge-2", Url(session.verificationUrl()).parameters["id"])
    }

    @Test
    fun providerFailureKeepsTheSessionButBrokerRejectionRequiresVerification() = runBlocking {
        var rejectSession = false
        val session = ZarzSession("verification-loss-test@1", { "test" }) { request ->
            val (status, payload) = when {
                request.url.contains("/bootstrap?") ->
                    200 to """{"session_id":"session","session_secret":"secret","expires_at":"2999-01-01T00:00:00Z"}"""
                rejectSession -> 428 to """{"origin":"gateway","code":"VERIFY_REQUIRED","action":"verify"}"""
                else -> 428 to """{"origin":"provider","code":"VERIFY_REQUIRED"}"""
            }
            HttpResponse(status, emptyMap(), payload.encodeToByteArray(), request.url)
        }
        assertEquals("", session.verificationUrl())

        assertFailsWith<ZarzException> { session.get("/qbz/track/search") }
        assertTrue(session.verified.value)
        assertNull(session.verificationLoss.value)

        rejectSession = true
        assertFailsWith<VerificationRequired> { session.get("/qbz/track/search") }
        assertFalse(session.verified.value)
        assertEquals(VerificationLoss.Rejected, session.verificationLoss.value)

        assertEquals("", session.verificationUrl())
        assertTrue(session.verified.value)
        assertNull(session.verificationLoss.value)
    }

    @Test
    fun sessionInvalidRecoversSilentlyViaBootstrap() = runBlocking {
        var bootstraps = 0
        val session = ZarzSession("verification-silent-test@1", { "test" }) { request ->
            val (status, payload) = when (Url(request.url).encodedPath) {
                "/v2/bootstrap" -> when (++bootstraps) {
                    1 -> 200 to """{"session_id":"old","session_secret":"old-secret"}"""
                    2 -> 200 to """{"session_id":"new","session_secret":"new-secret"}"""
                    else -> error("Unexpected bootstrap")
                }
                "/v2/qbz/track/search" -> when (request.headers["X-Zarz-Session"]) {
                    "old" -> 401 to """{"origin":"gateway","code":"SESSION_INVALID","action":"bootstrap_session"}"""
                    "new" -> 200 to """{"result":"recovered"}"""
                    else -> error("Unexpected signing session")
                }
                else -> error("Unexpected broker request")
            }
            HttpResponse(status, emptyMap(), payload.encodeToByteArray(), request.url)
        }
        assertEquals("", session.verificationUrl())
        val lost = async(Dispatchers.Unconfined) { session.lost.first() }
        try {
            assertEquals(JsonPrimitive("recovered"), session.get("/qbz/track/search")["result"])
            assertTrue(session.verified.value)
            assertNull(session.verificationLoss.value)
            assertFalse(lost.isCompleted, "Silent recovery must not report verification loss")
        } finally {
            lost.cancel()
        }
    }

    @Test
    fun verifyRequiredWithChallengeLosesSessionAndRequiresVerification() = runBlocking {
        var bootstraps = 0
        val session = ZarzSession("verification-challenge-test@1", { "test" }) { request ->
            val (status, payload) = when (Url(request.url).encodedPath) {
                "/v2/bootstrap" -> when (++bootstraps) {
                    1 -> 200 to """{"session_id":"old","session_secret":"old-secret"}"""
                    2 -> 200 to """{"challenge_id":"ch-1"}"""
                    else -> error("Unexpected bootstrap")
                }
                "/v2/qbz/track/search" -> 428 to """{"origin":"gateway","code":"VERIFY_REQUIRED","action":"verify"}"""
                else -> error("Unexpected broker request")
            }
            HttpResponse(status, emptyMap(), payload.encodeToByteArray(), request.url)
        }
        assertEquals("", session.verificationUrl())

        val required = assertFailsWith<VerificationRequired> { session.get("/qbz/track/search") }

        assertEquals("ch-1", Url(required.url).parameters["id"])
        assertFalse(session.verified.value)
        assertEquals(VerificationLoss.Rejected, session.verificationLoss.value)
    }

    @Test
    fun staleRejectionRetriesWithNewerSessionInsteadOfFailing() = runBlocking {
        val requestStarted = CompletableDeferred<Unit>()
        val exchanged = CompletableDeferred<Unit>()
        val session = ZarzSession("verification-stale-test@1", { "test" }) { request ->
            val (status, payload) = when (Url(request.url).encodedPath) {
                "/v2/session/exchange" -> when (
                    Json.parseToJsonElement(checkNotNull(request.body).decodeToString()).jsonObject["grant"]
                ) {
                    JsonPrimitive("gr_old") -> 200 to """{"session_id":"old","session_secret":"old-secret"}"""
                    JsonPrimitive("gr_new") -> 200 to """{"session_id":"new","session_secret":"new-secret"}"""
                    else -> error("Unexpected grant")
                }
                "/v2/qbz/track/search" -> when (request.headers["X-Zarz-Session"]) {
                    "old" -> {
                        requestStarted.complete(Unit)
                        exchanged.await()
                        401 to """{"origin":"gateway","code":"SESSION_INVALID","action":"bootstrap_session"}"""
                    }
                    "new" -> 200 to """{"result":"retried"}"""
                    else -> error("Unexpected signing session")
                }
                else -> error("Unexpected broker request")
            }
            HttpResponse(status, emptyMap(), payload.encodeToByteArray(), request.url)
        }
        session.completeGrant("gr_old")

        val response = withTimeout(10_000) {
            val pending = async { session.get("/qbz/track/search") }
            requestStarted.await()
            session.completeGrant("gr_new")
            exchanged.complete(Unit)
            pending.await()
        }

        assertEquals(JsonPrimitive("retried"), response["result"])
        assertTrue(session.verified.value)
        assertNull(session.verificationLoss.value)
    }

    @Test
    fun transientBootstrapFailureKeepsTheSessionAndBrieflySkipsBootstrap() = runBlocking {
        val clock = TestTimeSource()
        var bootstraps = 0
        val session = ZarzSession(
            appVersion = "verification-transient-test@1",
            userAgent = { "test" },
            retryClock = clock,
            sleep = { error("Unexpected delay") },
            execute = { request ->
                val (status, payload) = when (Url(request.url).encodedPath) {
                    "/v2/bootstrap" -> when (++bootstraps) {
                        1 -> 200 to """{"session_id":"old","session_secret":"old-secret"}"""
                        2 -> 503 to """{"error":"Service unavailable"}"""
                        3 -> 200 to """{"session_id":"new","session_secret":"new-secret"}"""
                        else -> error("Unexpected bootstrap")
                    }
                    "/v2/qbz/track/search" -> when (request.headers["X-Zarz-Session"]) {
                        "old" -> 401 to """{"origin":"gateway","code":"SESSION_INVALID"}"""
                        "new" -> 200 to """{"result":"recovered"}"""
                        else -> error("Unexpected signing session")
                    }
                    else -> error("Unexpected broker request")
                }
                HttpResponse(status, emptyMap(), payload.encodeToByteArray(), request.url)
            },
        )
        assertEquals("", session.verificationUrl())
        val lost = async(Dispatchers.Unconfined) { session.lost.first() }
        try {
            repeat(2) {
                assertFailsWith<ZarzException> { session.get("/qbz/track/search") }
                assertTrue(session.verified.value)
                assertNull(session.verificationLoss.value)
                assertFalse(lost.isCompleted)
            }

            clock += 3.seconds
            assertEquals(JsonPrimitive("recovered"), session.get("/qbz/track/search")["result"])
        } finally {
            lost.cancel()
        }
    }

    @Test
    fun expiryOnlyRefreshDoesNotSkipSilentBootstrap() = runBlocking {
        val requestStarted = CompletableDeferred<Unit>()
        val refreshed = CompletableDeferred<Unit>()
        var bootstraps = 0
        val session = ZarzSession("verification-expiry-refresh-test@1", { "test" }) { request ->
            val (status, payload) = when (Url(request.url).encodedPath) {
                "/v2/bootstrap" -> when (++bootstraps) {
                    1 -> 200 to """{"session_id":"old","session_secret":"old-secret","expires_at":"2999-01-01T00:00:00Z"}"""
                    2 -> 200 to """{"session_id":"new","session_secret":"new-secret"}"""
                    else -> error("Unexpected bootstrap")
                }
                "/v2/session/refresh" -> 200 to """{"expires_at":"2999-01-02T00:00:00Z"}"""
                "/v2/qbz/track/search" -> when (request.headers["X-Zarz-Session"]) {
                    "old" -> {
                        requestStarted.complete(Unit)
                        refreshed.await()
                        401 to """{"origin":"gateway","code":"SESSION_INVALID"}"""
                    }
                    "new" -> 200 to """{"result":"recovered"}"""
                    else -> error("Unexpected signing session")
                }
                else -> error("Unexpected broker request")
            }
            HttpResponse(status, emptyMap(), payload.encodeToByteArray(), request.url)
        }
        assertEquals("", session.verificationUrl())

        val response = withTimeout(10_000) {
            val pending = async { session.get("/qbz/track/search") }
            requestStarted.await()
            assertEquals(Instant.parse("2999-01-02T00:00:00Z").toEpochMilliseconds(), session.renewNow())
            refreshed.complete(Unit)
            pending.await()
        }

        assertEquals(JsonPrimitive("recovered"), response["result"])
        assertTrue(session.verified.value)
        assertNull(session.verificationLoss.value)
    }
}
