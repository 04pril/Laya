package com.music.laya.data.sources.lossless

import com.music.laya.data.TrackLog
import com.music.laya.data.model.Song
import com.music.laya.platform.HttpResponse
import io.ktor.http.Url
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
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
import kotlin.time.Clock
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlin.time.Instant
import kotlin.time.TestTimeSource

class ZarzVerificationRecoveryTest {
    @Test
    fun refresh403RecoversWithFreshCredentialsWithoutReportingLoss() = runBlocking {
        var bootstraps = 0
        val session = ZarzSession("verification-refresh-recovered@1", { "test" }) { request ->
            val (status, body) = when (Url(request.url).encodedPath) {
                "/v2/bootstrap" -> when (++bootstraps) {
                    1 -> 200 to """{"session_id":"old","session_secret":"old-secret","expires_at":"2999-01-01T00:00:00Z"}"""
                    2 -> 200 to """{"session_id":"new","session_secret":"new-secret","expires_at":"2999-01-02T00:00:00Z"}"""
                    else -> error("Unexpected bootstrap")
                }
                "/v2/session/refresh" -> 403 to """{"origin":"gateway","code":"REQUEST_AUTH_INVALID"}"""
                "/v2/stream" -> {
                    assertEquals("new", request.headers["X-Zarz-Session"])
                    200 to """{"result":"recovered"}"""
                }
                else -> error("Unexpected broker request")
            }
            HttpResponse(status, emptyMap(), body.encodeToByteArray(), request.url)
        }
        session.verificationUrl()
        val lost = async(Dispatchers.Unconfined) { session.lost.first() }
        try {
            assertEquals(Instant.parse("2999-01-02T00:00:00Z").toEpochMilliseconds(), withTimeout(5_000) { session.renewNow() })
            assertTrue(session.verified.value)
            assertNull(session.verificationLoss.value)
            assertFalse(lost.isCompleted)
            assertEquals(JsonPrimitive("recovered"), session.get("/stream")["result"])
        } finally {
            lost.cancel()
        }
    }

    @Test
    fun refresh403FollowedByBootstrapChallengeReportsVerificationLoss() = runBlocking {
        val expiry = Clock.System.now() + 30.minutes
        var bootstraps = 0
        val session = ZarzSession("verification-refresh-challenge@1", { "test" }) { request ->
            val (status, body) = when (Url(request.url).encodedPath) {
                "/v2/bootstrap" -> when (++bootstraps) {
                    1 -> 200 to """{"session_id":"old","session_secret":"old-secret","expires_at":"$expiry"}"""
                    2 -> 200 to """{"challenge_id":"refresh-challenge"}"""
                    else -> error("Unexpected bootstrap")
                }
                "/v2/session/refresh" -> 403 to """{"code":"REQUEST_AUTH_INVALID"}"""
                else -> error("The stream must not be requested after a challenge")
            }
            HttpResponse(status, emptyMap(), body.encodeToByteArray(), request.url)
        }
        session.verificationUrl()
        withTimeout(5_000) {
            val lost = async(Dispatchers.Unconfined) { session.lost.first() }
            val failure = assertFailsWith<VerificationRequired> { session.get("/stream") }
            assertEquals("refresh-challenge", Url(failure.url).parameters["id"])
            assertFalse(session.verified.value)
            assertEquals(VerificationLoss.Rejected, session.verificationLoss.value)
            lost.await()
        }
    }

    @Test
    fun gateway403RejectsSessionWhenBootstrapReturnsTheSameCredentials() = runBlocking {
        val session = ZarzSession("verification-auth-invalid@1", { "test" }) { request ->
            val (status, body) = if (Url(request.url).encodedPath == "/v2/bootstrap") {
                200 to """{"session_id":"old","session_secret":"old-secret"}"""
            } else {
                403 to """{"origin":"gateway","code":"REQUEST_AUTH_INVALID"}"""
            }
            HttpResponse(status, emptyMap(), body.encodeToByteArray(), request.url)
        }
        session.verificationUrl()
        assertFailsWith<VerificationRequired> { session.get("/stream") }
        assertFalse(session.verified.value)
        assertEquals(VerificationLoss.Rejected, session.verificationLoss.value)
    }

    @Test
    fun challengeInSigned403IsNotReplacedBySilentBootstrap() = runBlocking {
        var bootstraps = 0
        val session = ZarzSession("verification-explicit-challenge@1", { "test" }) { request ->
            val (status, body) = when (Url(request.url).encodedPath) {
                "/v2/bootstrap" -> 200 to """{"session_id":"s-${++bootstraps}","session_secret":"test-secret"}"""
                else -> 403 to """{"origin":"gateway","code":"REQUEST_AUTH_INVALID","action":"verify","challenge_id":"ch-403"}"""
            }
            HttpResponse(status, emptyMap(), body.encodeToByteArray(), request.url)
        }
        session.verificationUrl()
        val failure = assertFailsWith<VerificationRequired> { session.get("/stream") }
        assertEquals("ch-403", Url(failure.url).parameters["id"])
        assertFalse(session.verified.value)
        assertEquals(1, bootstraps)
    }

    @Test
    fun silentBootstrap429StartsTheSharedCooldown() = runBlocking {
        val clock = TestTimeSource()
        val sleeps = mutableListOf<Long>()
        var bootstraps = 0
        val session = ZarzSession(
            appVersion = "verification-bootstrap-429@1",
            userAgent = { "test" },
            retryClock = clock,
            sleep = { ms ->
                sleeps += ms
                clock += ms.milliseconds
            },
            execute = { request ->
                val (status, body) = when (Url(request.url).encodedPath) {
                    "/v2/bootstrap" -> when (++bootstraps) {
                        1 -> 200 to """{"session_id":"old","session_secret":"old-secret"}"""
                        2 -> 429 to """{"retry_after":7}"""
                        else -> 200 to """{"session_id":"new","session_secret":"new-secret"}"""
                    }
                    else -> if (request.headers["X-Zarz-Session"] == "old") {
                        403 to """{"origin":"gateway","code":"REQUEST_AUTH_INVALID"}"""
                    } else {
                        200 to """{"result":"recovered"}"""
                    }
                }
                HttpResponse(status, emptyMap(), body.encodeToByteArray(), request.url)
            },
        )
        session.verificationUrl()
        assertFailsWith<ZarzException> { session.get("/stream") }
        assertTrue(session.verified.value)
        assertEquals(JsonPrimitive("recovered"), session.get("/stream")["result"])
        assertEquals(listOf(7_000L), sleeps)
    }

    @Test
    fun forgetDiscardsBothManualVerificationResponses() = runBlocking {
        lateinit var session: ZarzSession
        session = ZarzSession("verification-forget-manual@1", { "test" }) { request ->
            session.forget()
            HttpResponse(200, emptyMap(), """{"session_id":"late","session_secret":"late-secret"}""".encodeToByteArray(), request.url)
        }
        assertFailsWith<ZarzException> { session.verificationUrl() }
        assertFalse(session.verified.value)
        assertFailsWith<ZarzException> { session.completeGrant("test-grant") }
        assertFalse(session.verified.value)
        assertNull(session.verificationLoss.value)
    }

    @Test
    fun forgetDiscardsAnInFlightSilentBootstrap() = runBlocking {
        var bootstraps = 0
        lateinit var session: ZarzSession
        session = ZarzSession("verification-forget-silent@1", { "test" }) { request ->
            val (status, body) = if (Url(request.url).encodedPath == "/v2/bootstrap") {
                if (++bootstraps == 2) session.forget()
                200 to """{"session_id":"s-$bootstraps","session_secret":"test-secret"}"""
            } else {
                401 to """{"origin":"gateway","code":"SESSION_INVALID"}"""
            }
            HttpResponse(status, emptyMap(), body.encodeToByteArray(), request.url)
        }
        session.verificationUrl()
        assertFailsWith<VerificationRequired> { session.get("/stream") }
        assertFalse(session.verified.value)
        assertNull(session.verificationLoss.value)
    }

    @Test
    fun lateSignedRejectionCannotRejectIdenticalCredentialsVerifiedAfterForget() = runBlocking {
        var requests = 0
        lateinit var session: ZarzSession
        session = ZarzSession("verification-forget-signed@1", { "test" }) { request ->
            val (status, body) = when (Url(request.url).encodedPath) {
                "/v2/session/exchange" -> 200 to """{"session_id":"same","session_secret":"test-secret"}"""
                "/v2/stream" -> {
                    requests++
                    session.forget()
                    session.completeGrant("fresh-grant")
                    403 to """{"origin":"gateway","code":"REQUEST_AUTH_INVALID"}"""
                }
                else -> error("Stale rejection must not start bootstrap")
            }
            HttpResponse(status, emptyMap(), body.encodeToByteArray(), request.url)
        }
        session.completeGrant("old-grant")
        assertFailsWith<VerificationRequired> { session.get("/stream") }
        assertEquals(1, requests)
        assertTrue(session.verified.value)
        assertNull(session.verificationLoss.value)
    }

    @Test
    fun brokerLoggingExportsOnlyRecognizedErrorFields() = runBlocking {
        val track = Song(videoId = "broker-log-redaction", title = "Broker log fixture", artist = "Fixture", thumbnailUrl = null)
        val session = ZarzSession("broker-redaction@1", { "test" }) { request ->
            val (status, body) = when (Url(request.url).encodedPath) {
                "/v2/bootstrap" -> 200 to """{"session_id":"same","session_secret":"test-secret"}"""
                "/v2/rejected" -> 403 to """{"origin":"gateway","code":"REQUEST_AUTH_INVALID","action":"action-leak-fixture","error":"body-leak-fixture"}"""
                else -> 500 to """{"origin":"origin-leak-fixture","code":"CODE-LEAK-FIXTURE","error":"body-leak-fixture"}"""
            }
            HttpResponse(status, emptyMap(), body.encodeToByteArray(), request.url)
        }
        withContext(TrackLog.about(track.videoId)) {
            session.verificationUrl()
            val failure = assertFailsWith<ZarzException> { session.get("/failed?token=query-leak-fixture") }
            TrackLog.w("test", checkNotNull(failure.message))
            assertFailsWith<VerificationRequired> { session.get("/rejected") }
        }
        val log = TrackLog.forTrack(track, stats = null)
        assertTrue("HTTP 500" in log)
        assertTrue("HTTP 403, code=REQUEST_AUTH_INVALID, origin=gateway" in log)
        assertFalse(log.contains("-leak-fixture", ignoreCase = true))
    }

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
