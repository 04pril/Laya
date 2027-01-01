package com.music.laya.data.sources.lossless

import com.music.laya.data.LosslessMissReason
import com.music.laya.data.innertube.ExtractionPriority
import com.music.laya.platform.HttpResponse
import io.ktor.http.Url
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.TestTimeSource

class LosslessTicketRetryTest {
    @Test
    fun tidalProviderRetryLetsWaitingForegroundRequestGoBeforeBackgroundDownload() = runBlocking {
        val retryMintStarted = CompletableDeferred<Unit>()
        val reply = CompletableDeferred<Unit>()
        val calls = mutableListOf<String>()
        var minted = 0
        val session = ZarzSession(
            appVersion = "tidal-ticket-retry-test@1",
            userAgent = { "test" },
            sleep = {},
            execute = { request ->
                val (status, body) = when (Url(request.url).encodedPath) {
                    "/v2/bootstrap" -> 200 to GRANT
                    "/v2/tickets" -> {
                        val payload = Json.parseToJsonElement(checkNotNull(request.body).decodeToString()).jsonObject
                        assertEquals(JsonPrimitive("tid"), payload["provider"])
                        calls += "mint-${++minted}"
                        if (minted == 2) {
                            retryMintStarted.complete(Unit)
                            reply.await()
                        }
                        200 to """{"ticket_id":"ticket-$minted"}"""
                    }
                    "/v2/dl/tid" -> {
                        calls += checkNotNull(request.headers["X-Zarz-Ticket"])
                        if (minted == 1) 503 to RETRY else 200 to "{}"
                    }
                    "/v2/second-caller" -> {
                        calls += "second-caller"
                        200 to """{"ok":true}"""
                    }
                    else -> error("Unexpected broker request")
                }
                HttpResponse(status, emptyMap(), body.encodeToByteArray(), request.url)
            },
        )
        session.verificationUrl()
        withTimeout(5_000) {
            val first = async(ExtractionPriority(false)) { LosslessProvider.Tidal.stream("123", session) }
            retryMintStarted.await()
            val second = async(ExtractionPriority(true), start = CoroutineStart.UNDISPATCHED) {
                session.get("/second-caller")
            }
            assertFalse(second.isCompleted)
            reply.complete(Unit)
            first.await()
            assertEquals(JsonPrimitive(true), second.await()["ok"])
        }
        assertEquals(listOf("mint-1", "ticket-1", "mint-2", "second-caller", "ticket-2"), calls)
    }

    @Test
    fun qobuzRateLimitRetryMintsAgainButLongCooldownDoesNotMint() = runBlocking {
        val clock = TestTimeSource()
        val sent = mutableListOf<String>()
        val waits = mutableListOf<Long>()
        var minted = 0
        val session = ZarzSession(
            appVersion = "qobuz-ticket-retry-test@1",
            userAgent = { "test" },
            retryClock = clock,
            sleep = { ms -> waits += ms; clock += ms.milliseconds },
            execute = { request ->
                val (status, body) = when (Url(request.url).encodedPath) {
                    "/v2/bootstrap" -> 200 to GRANT
                    "/v2/tickets" -> {
                        val payload = Json.parseToJsonElement(checkNotNull(request.body).decodeToString()).jsonObject
                        assertEquals(JsonPrimitive("qbz"), payload["provider"])
                        200 to """{"ticket":"ticket-${++minted}"}"""
                    }
                    "/v2/dl/qbz" -> {
                        sent += checkNotNull(request.headers["X-Zarz-Ticket"])
                        when (sent.size) {
                            1 -> 429 to """{"retry_after":2}"""
                            2 -> 200 to """{"url":"https://example.invalid/link"}"""
                            3 -> 429 to """{"retry_after":30}"""
                            else -> error("Unexpected download")
                        }
                    }
                    else -> error("Unexpected broker request")
                }
                HttpResponse(status, emptyMap(), body.encodeToByteArray(), request.url)
            },
        )
        session.verificationUrl()
        assertEquals("https://example.invalid/link", LosslessProvider.Qobuz.stream("123", session)?.url)
        repeat(2) {
            val error = assertFailsWith<ZarzException> { LosslessProvider.Qobuz.stream("123", session) }
            assertEquals(LosslessMissReason.RATE_LIMITED, error.reason)
        }
        assertEquals(listOf(2_000L), waits)
        assertEquals(listOf("ticket-1", "ticket-2", "ticket-3"), sent)
        assertEquals(sent.size, minted)
    }

    private companion object {
        const val GRANT = """{"session_id":"fixture","session_secret":"fixture-secret"}"""
        const val RETRY =
            """{"code":"PROVIDER_UNAVAILABLE","origin":"provider","retryable":true,"retry_mode":"same_operation"}"""
    }
}
