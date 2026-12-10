package com.music.laya.data.sources.lossless

import com.music.laya.platform.HttpRequest
import com.music.laya.platform.HttpResponse
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue
import kotlin.time.Clock
import kotlin.time.Duration.Companion.hours

class ZarzSessionRateLimitTest {
    private suspend fun withSession(
        appName: String,
        sleeps: MutableList<Long> = mutableListOf(),
        execute: suspend (HttpRequest) -> HttpResponse,
        block: suspend (ZarzSession) -> Unit,
    ) {
        val beforeRead = LosslessStore.read
        val beforeWrite = LosslessStore.write
        val expires = Clock.System.now() + 6.hours
        val store = mutableMapOf<String, String?>(
            "zarz_session_$appName" to
                """{"install_id":"fixture","session_id":"session","session_secret":"secret","expires_at":"$expires"}""",
        )
        try {
            LosslessStore.read = { store[it] }
            LosslessStore.write = { key, value -> store[key] = value }
            val session = ZarzSession(
                appVersion = "$appName@1",
                userAgent = { "test" },
                execute = execute,
                sleep = { ms -> sleeps += ms },
            )
            block(session)
        } finally {
            LosslessStore.read = beforeRead
            LosslessStore.write = beforeWrite
        }
    }

    @Test
    fun retriesHttp429RespectingRetryAfterAndBackoff() = runBlocking {
        val sleeps = mutableListOf<Long>()
        var attempts = 0
        withSession("rl-retry", sleeps, execute = { req ->
            attempts++
            when (attempts) {
                1 -> HttpResponse(429, mapOf("Retry-After" to listOf("2")), """{"error":"Server busy"}""".encodeToByteArray(), req.url)
                2 -> HttpResponse(429, emptyMap(), """{"error":"Server busy"}""".encodeToByteArray(), req.url)
                else -> HttpResponse(200, emptyMap(), """{"ok":"yes"}""".encodeToByteArray(), req.url)
            }
        }) { session ->
            val result = session.post("/dl/tid", buildJsonObject { put("id", "123") })
            assertEquals("yes", result["ok"]?.jsonPrimitive?.content)
            assertEquals(3, attempts)
            assertEquals(listOf(2_000L, 2_400L), sleeps)
        }
    }

    @Test
    fun failsAfterExhaustingHttp429Retries() = runBlocking {
        val sleeps = mutableListOf<Long>()
        var attempts = 0
        withSession("rl-exhaust", sleeps, execute = { req ->
            attempts++
            HttpResponse(429, emptyMap(), """{"error":"Server busy, retry shortly"}""".encodeToByteArray(), req.url)
        }) { session ->
            val failure = assertFailsWith<ZarzException> {
                session.post("/dl/tid", buildJsonObject { put("id", "123") })
            }
            assertTrue(failure.message.orEmpty().contains("HTTP 429"))
            assertTrue(failure.message.orEmpty().contains("Server busy, retry shortly"))
            assertEquals(3, attempts)
            assertEquals(listOf(1_200L, 2_400L), sleeps)
        }
    }

    @Test
    fun serializesConcurrentCallsAndDropsCancelledQueuedWaiter() = runBlocking {
        val active = AtomicInteger(0)
        val maxConcurrent = AtomicInteger(0)
        val executedIds = mutableListOf<String>()
        val firstEntered = CountDownLatch(1)
        val releaseFirst = CountDownLatch(1)
        withSession("rl-serial", execute = { req ->
            val nowActive = active.incrementAndGet()
            maxConcurrent.accumulateAndGet(nowActive, ::maxOf)
            val id = req.body?.decodeToString().orEmpty()
            synchronized(executedIds) { executedIds += id }
            try {
                if (id.contains("first")) {
                    firstEntered.countDown()
                    assertTrue(releaseFirst.await(5, TimeUnit.SECONDS))
                }
                HttpResponse(200, emptyMap(), """{"id":"ok"}""".encodeToByteArray(), req.url)
            } finally {
                active.decrementAndGet()
            }
        }) { session ->
            val first = async(Dispatchers.Default) {
                session.post("/dl/tid", buildJsonObject { put("id", "first") })
            }
            assertTrue(firstEntered.await(5, TimeUnit.SECONDS))

            val cancelledReached = CompletableDeferred<Unit>()
            val skipped = launch(Dispatchers.Default) {
                cancelledReached.complete(Unit)
                session.post("/dl/tid", buildJsonObject { put("id", "skipped") })
            }
            cancelledReached.await()
            val third = async(Dispatchers.Default) {
                session.post("/dl/tid", buildJsonObject { put("id", "third") })
            }
            skipped.cancel(CancellationException("skipped track"))
            skipped.join()

            releaseFirst.countDown()
            first.await()
            third.await()

            assertEquals(1, maxConcurrent.get())
            assertTrue(executedIds.any { it.contains("first") })
            assertTrue(executedIds.any { it.contains("third") })
            assertTrue(executedIds.none { it.contains("skipped") })
        }
    }

    @Test
    fun cancellingInFlightSuspendRequestReleasesGateImmediately() = runBlocking {
        val entered = CompletableDeferred<Unit>()
        withSession("rl-cancel-inflight", execute = { req ->
            val body = req.body?.decodeToString().orEmpty()
            if (body.contains("hung")) {
                entered.complete(Unit)
                awaitCancellation()
            }
            HttpResponse(200, emptyMap(), """{"ok":"next"}""".encodeToByteArray(), req.url)
        }) { session ->
            val hung = launch(Dispatchers.Default) {
                session.post("/dl/tid", buildJsonObject { put("id", "hung") })
            }
            entered.await()
            val next = async(Dispatchers.Default) {
                session.post("/dl/tid", buildJsonObject { put("id", "next") })
            }
            hung.cancel(CancellationException("skipped"))
            hung.join()
            val result = next.await()
            assertEquals("next", result["ok"]?.jsonPrimitive?.content)
        }
    }
}
