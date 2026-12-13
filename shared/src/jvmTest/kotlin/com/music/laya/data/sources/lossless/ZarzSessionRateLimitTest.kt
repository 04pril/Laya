package com.music.laya.data.sources.lossless

import com.music.laya.data.TrackLog
import com.music.laya.data.innertube.ExtractionPriority
import com.music.laya.data.model.Song
import com.music.laya.data.sources.SourceResolver
import com.music.laya.platform.HttpRequest
import com.music.laya.platform.HttpResponse
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.selects.select
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Clock
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlin.time.Instant
import kotlin.time.TestTimeSource

class ZarzSessionRateLimitTest {
    private suspend fun withSession(
        appName: String,
        sleeps: MutableList<Long> = mutableListOf(),
        clock: TestTimeSource = TestTimeSource(),
        sleep: suspend (Long) -> Unit = { ms ->
            sleeps += ms
            clock += ms.milliseconds
        },
        wallClock: () -> Instant = { Clock.System.now() },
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
                sleep = sleep,
                retryClock = clock,
                wallClock = wallClock,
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
            assertEquals(3, attempts)
            assertEquals(listOf(1_200L, 2_400L), sleeps)
            assertNull(session.renewNow())
            assertEquals(3, attempts, "Proactive renewal must not bypass the signed call's cooldown")
            assertTrue(session.verified.value)
        }
    }

    @Test
    fun refresh429ThrottlesSignedCallsAndOtherRenewals() = runBlocking {
        val paths = mutableListOf<String>()
        val sleeps = mutableListOf<Long>()
        withSession("rl-refresh", sleeps, execute = { req ->
            val path = req.url.substringAfterLast('/')
            paths += path
            if (path == "refresh") {
                HttpResponse(429, mapOf("Retry-After" to listOf("7")), "{}".encodeToByteArray(), req.url)
            } else {
                HttpResponse(200, emptyMap(), """{"ok":"after cooldown"}""".encodeToByteArray(), req.url)
            }
        }) { session ->
            assertNull(session.renewNow())
            assertNull(session.renewNow())
            assertEquals(listOf("refresh"), paths)
            assertTrue(session.verified.value)
            assertEquals("after cooldown", session.get("/stream")["ok"]?.jsonPrimitive?.content)
            assertEquals(listOf(7_000L), sleeps)
            assertEquals(listOf("refresh", "stream"), paths)
        }
    }

    @Test
    fun signedRejectionCannotBootstrapDuringAConcurrentRefreshCooldown() = runBlocking {
        withTimeout(5_000) {
            val signedStarted = CompletableDeferred<Unit>()
            val refreshed = CompletableDeferred<Unit>()
            var bootstraps = 0
            withSession("rl-skip-silent", execute = { req ->
                when (req.url.substringAfterLast('/')) {
                    "stream" -> {
                        signedStarted.complete(Unit)
                        refreshed.await()
                        HttpResponse(401, emptyMap(), """{"origin":"gateway","code":"SESSION_INVALID"}""".encodeToByteArray(), req.url)
                    }
                    "refresh" -> HttpResponse(429, mapOf("Retry-After" to listOf("7")), "{}".encodeToByteArray(), req.url)
                    else -> {
                        bootstraps++
                        HttpResponse(503, emptyMap(), "{}".encodeToByteArray(), req.url)
                    }
                }
            }) { session ->
                val pending = async { assertFailsWith<ZarzException> { session.get("/stream") } }
                signedStarted.await()
                assertNull(session.renewNow())
                refreshed.complete(Unit)
                pending.await()
                assertEquals(0, bootstraps, "Bootstrap must not run during the shared cooldown")
                assertTrue(session.verified.value)
            }
        }
    }

    @Test
    fun foregroundArrivingDuring429CooldownRunsBeforeThePrefetchRetry() = runBlocking {
        withTimeout(5_000) {
            val paths = mutableListOf<String>()
            val clock = TestTimeSource()
            val sleeping = CompletableDeferred<Long>()
            val expire = CompletableDeferred<Unit>()
            withSession("rl-foreground", clock = clock, sleep = { ms ->
                sleeping.complete(ms)
                expire.await()
            }, execute = { req ->
                paths += req.url.substringAfterLast('/')
                if (paths.size == 1) {
                    HttpResponse(429, mapOf("Retry-After" to listOf("2")), "{}".encodeToByteArray(), req.url)
                } else {
                    HttpResponse(200, emptyMap(), "{}".encodeToByteArray(), req.url)
                }
            }) { session ->
                val prefetch = launch { SourceResolver.withBackgroundPriority { session.get("/prefetch") } }
                assertEquals(2_000L, sleeping.await())
                val current = launch(start = CoroutineStart.UNDISPATCHED) { session.get("/current") }
                assertEquals(listOf("prefetch"), paths)
                clock += 2_000.milliseconds
                expire.complete(Unit)
                current.join()
                prefetch.join()
                assertEquals(listOf("prefetch", "current", "prefetch"), paths)
            }
        }
    }

    @Test
    fun retryAfterStillAppliesToAnotherCallWhenTheRateLimitedCallerCancels() = runBlocking {
        withTimeout(5_000) {
            val paths = mutableListOf<String>()
            val clock = TestTimeSource()
            val originalSleep = CompletableDeferred<Long>()
            val followingSleep = CompletableDeferred<Long>()
            val resume = CompletableDeferred<Unit>()
            withSession("rl-cooldown", clock = clock, sleep = { ms ->
                if (!originalSleep.complete(ms)) followingSleep.complete(ms)
                resume.await()
            }, execute = { req ->
                val path = req.url.substringAfterLast('/')
                paths += path
                if (path == "prefetch") {
                    HttpResponse(429, mapOf("Retry-After" to listOf("7")), "{}".encodeToByteArray(), req.url)
                } else {
                    HttpResponse(200, emptyMap(), """{"ok":"current"}""".encodeToByteArray(), req.url)
                }
            }) { session ->
                val prefetch = launch(ExtractionPriority(false)) { session.get("/prefetch") }
                assertEquals(7_000L, originalSleep.await())
                clock += 2_000.milliseconds
                val current = async(start = CoroutineStart.UNDISPATCHED) { session.get("/current") }
                prefetch.cancelAndJoin()
                val remaining = select {
                    followingSleep.onAwait { it }
                    current.onAwait { error("Request sent during the shared Retry-After window") }
                }
                assertEquals(5_000L, remaining)
                assertEquals(listOf("prefetch"), paths)

                clock += 5_000.milliseconds
                resume.complete(Unit)
                assertEquals("current", current.await()["ok"]?.jsonPrimitive?.content)
                assertEquals(listOf("prefetch", "current"), paths)
            }
        }
    }

    @Test
    fun foregroundGoesBeforeQueuedBackgroundWhileA503RetrySleeps() = runBlocking {
        withTimeout(5_000) {
            val paths = mutableListOf<String>()
            val prefetchEntered = CompletableDeferred<Unit>()
            val returnUnavailable = CompletableDeferred<Unit>()
            val retrySleeping = CompletableDeferred<Unit>()
            val resumeRetry = CompletableDeferred<Unit>()
            withSession("rl-provider-backoff", sleep = {
                retrySleeping.complete(Unit)
                resumeRetry.await()
            }, execute = { req ->
                val path = req.url.substringAfterLast('/')
                paths += path
                if (path == "prefetch" && prefetchEntered.complete(Unit)) {
                    returnUnavailable.await()
                    HttpResponse(
                        503,
                        emptyMap(),
                        """{"origin":"provider","code":"PROVIDER_UNAVAILABLE","retryable":true,"retry_mode":"same_operation"}""".encodeToByteArray(),
                        req.url,
                    )
                } else {
                    HttpResponse(200, emptyMap(), """{"ok":"$path"}""".encodeToByteArray(), req.url)
                }
            }) { session ->
                val prefetch = async(ExtractionPriority(false)) { session.get("/prefetch") }
                prefetchEntered.await()
                val background = async(ExtractionPriority(false), start = CoroutineStart.UNDISPATCHED) {
                    session.get("/background")
                }
                val current = async(start = CoroutineStart.UNDISPATCHED) { session.get("/current") }

                returnUnavailable.complete(Unit)
                retrySleeping.await()
                assertEquals("current", current.await()["ok"]?.jsonPrimitive?.content)
                assertEquals("background", background.await()["ok"]?.jsonPrimitive?.content)
                assertEquals(listOf("prefetch", "current", "background"), paths)

                resumeRetry.complete(Unit)
                assertEquals("prefetch", prefetch.await()["ok"]?.jsonPrimitive?.content)
            }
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

    @Test
    fun sharedBrokerThrottleSerializesAndShares429CooldownAcrossProviders() = runBlocking {
        val beforeRead = LosslessStore.read
        val beforeWrite = LosslessStore.write
        val expires = Clock.System.now() + 6.hours
        val store = mutableMapOf<String, String?>(
            "zarz_session_tidal-web" to
                """{"install_id":"t","session_id":"ts","session_secret":"tsec","expires_at":"$expires"}""",
            "zarz_session_qobuz-web" to
                """{"install_id":"q","session_id":"qs","session_secret":"qsec","expires_at":"$expires"}""",
        )
        try {
            LosslessStore.read = { store[it] }
            LosslessStore.write = { key, value -> store[key] = value }

            val clock = TestTimeSource()
            val shared = BrokerThrottle(clock)
            val qobuzSleeps = mutableListOf<Long>()
            val active = AtomicInteger(0)
            val maxConcurrent = AtomicInteger(0)
            val tidalEntered = CountDownLatch(1)
            val releaseTidal = CountDownLatch(1)
            val qobuzEntered = CountDownLatch(1)

            val tidal = ZarzSession(
                appVersion = "tidal-web@1.2.5",
                userAgent = { "Mornye/5.5.1" },
                execute = { req ->
                    val n = active.incrementAndGet()
                    maxConcurrent.accumulateAndGet(n, ::maxOf)
                    try {
                        if (req.url.endsWith("/session/refresh")) {
                            HttpResponse(429, mapOf("Retry-After" to listOf("3")), """{"error":"slow"}""".encodeToByteArray(), req.url)
                        } else {
                            tidalEntered.countDown()
                            assertTrue(releaseTidal.await(5, TimeUnit.SECONDS))
                            HttpResponse(200, emptyMap(), """{"ok":"tidal"}""".encodeToByteArray(), req.url)
                        }
                    } finally {
                        active.decrementAndGet()
                    }
                },
                sleep = { ms -> clock += ms.milliseconds },
                retryClock = clock,
                throttle = shared,
            )
            val qobuz = ZarzSession(
                appVersion = "qobuz-web@1.2.21",
                userAgent = { "Mornye/5.5.1" },
                execute = { req ->
                    val n = active.incrementAndGet()
                    maxConcurrent.accumulateAndGet(n, ::maxOf)
                    qobuzEntered.countDown()
                    try {
                        HttpResponse(200, emptyMap(), """{"ok":"qobuz"}""".encodeToByteArray(), req.url)
                    } finally {
                        active.decrementAndGet()
                    }
                },
                sleep = { ms ->
                    qobuzSleeps += ms
                    clock += ms.milliseconds
                },
                retryClock = clock,
                throttle = shared,
            )

            // 1. Shared 429 cooldown: Tidal refresh receives 429 Retry-After: 3 without sleeping;
            //    Qobuz's subsequent call must await the full 3000ms cooldown recorded by Tidal.
            assertNull(tidal.renewNow())
            assertEquals("qobuz", qobuz.get("/qbz/track/search?query=cooldown")["ok"]?.jsonPrimitive?.content)
            assertEquals(listOf(3000L), qobuzSleeps)

            // 2. Shared request gate: while Tidal holds the permit, Qobuz must stay queued until release.
            val qobuzSecondEntered = CountDownLatch(1)
            val qobuzGated = ZarzSession(
                appVersion = "qobuz-web@1.2.21",
                userAgent = { "Mornye/5.5.1" },
                execute = { req ->
                    val n = active.incrementAndGet()
                    maxConcurrent.accumulateAndGet(n, ::maxOf)
                    qobuzSecondEntered.countDown()
                    try {
                        HttpResponse(200, emptyMap(), """{"ok":"qobuz-gated"}""".encodeToByteArray(), req.url)
                    } finally {
                        active.decrementAndGet()
                    }
                },
                sleep = { ms -> clock += ms.milliseconds },
                retryClock = clock,
                throttle = shared,
            )
            val tidalCall = async(Dispatchers.Default) {
                tidal.post("/tickets", buildJsonObject { put("provider", "tid") })
            }
            assertTrue(tidalEntered.await(5, TimeUnit.SECONDS))
            val qobuzCall = async(Dispatchers.Default, start = CoroutineStart.UNDISPATCHED) {
                qobuzGated.get("/qbz/track/search?query=gated")
            }
            // Wait long enough that an unshared gate would enter qobuzGated.execute immediately.
            assertTrue(!qobuzSecondEntered.await(150, TimeUnit.MILLISECONDS))
            releaseTidal.countDown()

            assertEquals("tidal", tidalCall.await()["ok"]?.jsonPrimitive?.content)
            assertEquals("qobuz-gated", qobuzCall.await()["ok"]?.jsonPrimitive?.content)
            assertEquals(1, maxConcurrent.get())
        } finally {
            LosslessStore.read = beforeRead
            LosslessStore.write = beforeWrite
        }
    }

    @Test
    fun honorsRetryAfterSecondsAndCaps429DelayAtFifteenMinutes() = runBlocking {
        val sleeps = mutableListOf<Long>()
        val clock = TestTimeSource()
        var attempts = 0
        withSession("rl-cap", sleeps, clock, execute = { req ->
            attempts++
            when (attempts) {
                1 -> HttpResponse(429, emptyMap(), """{"retry_after_seconds":4}""".encodeToByteArray(), req.url)
                2 -> HttpResponse(429, mapOf("Retry-After" to listOf("3600")), """{"retry_after_seconds":7200}""".encodeToByteArray(), req.url)
                else -> HttpResponse(200, emptyMap(), """{"ok":"capped"}""".encodeToByteArray(), req.url)
            }
        }) { session ->
            assertFailsWith<ZarzException> { session.post("/dl/tid", buildJsonObject { put("id", "123") }) }
            assertEquals(2, attempts)
            assertEquals(listOf(4_000L), sleeps)

            // Past the old 120s cap, the 15-minute cooldown must still fail fast without hitting the broker.
            clock += 120_000.milliseconds
            assertFailsWith<ZarzException> { session.post("/dl/tid", buildJsonObject { put("id", "123") }) }
            assertEquals(2, attempts)
            assertEquals(listOf(4_000L), sleeps)

            clock += 770_000.milliseconds
            val result = session.post("/dl/tid", buildJsonObject { put("id", "123") })
            assertEquals("capped", result["ok"]?.jsonPrimitive?.content)
            assertEquals(3, attempts)
            assertEquals(listOf(4_000L, 10_000L), sleeps)
        }
    }

    @Test
    fun logsRawRetryAfterAndSafeGatewayCodeOn429WhileMaskingUnsafeValues() = runBlocking {
        val trackId = "rl-log-isolation-test"
        val clock = TestTimeSource()
        withContext(TrackLog.about(trackId)) {
            withSession("rl-log-safe", clock = clock, execute = { req ->
                HttpResponse(
                    429,
                    emptyMap(),
                    """{"code":"TICKET_RATE_LIMITED","origin":"gateway","action":"retry_later","retry_after":75151}""".encodeToByteArray(),
                    req.url,
                )
            }) { session ->
                val failure = assertFailsWith<ZarzException> { session.post("/tickets", buildJsonObject { put("id", "1") }) }
                val message = failure.message.orEmpty()
                assertTrue(message.contains("code=TICKET_RATE_LIMITED"), "unexpected exception: $message")
                assertTrue(message.contains("origin=gateway"), "unexpected exception: $message")
                assertTrue(message.contains("action=retry_later"), "unexpected exception: $message")
            }

            withSession("rl-log-mask", clock = clock, execute = { req ->
                HttpResponse(
                    429,
                    mapOf("Retry-After" to listOf("60")),
                    """{"code":"DEADBEEF12345678","origin":"gateway","action":"opaque_example_123456"}""".encodeToByteArray(),
                    req.url,
                )
            }) { session ->
                val failure = assertFailsWith<ZarzException> { session.post("/tickets", buildJsonObject { put("id", "2") }) }
                val message = failure.message.orEmpty()
                assertTrue(message.contains("code=<unrecognized>"), "unexpected exception: $message")
                assertTrue(message.contains("action=<unrecognized>"), "unexpected exception: $message")
                assertTrue(!message.contains("DEADBEEF12345678"))
                assertTrue(!message.contains("opaque_example_123456"))
            }

            withSession("rl-log-url", clock = clock, execute = { req ->
                HttpResponse(
                    429,
                    mapOf("Retry-After" to listOf("60")),
                    """{"code":"UNKNOWN_CODE_99","origin":"gateway","action":"https://evil.example/secret"}""".encodeToByteArray(),
                    req.url,
                )
            }) { session ->
                val failure = assertFailsWith<ZarzException> { session.post("/tickets", buildJsonObject { put("id", "3") }) }
                val message = failure.message.orEmpty()
                assertTrue(message.contains("code=<unrecognized>"), "unexpected exception: $message")
                assertTrue(message.contains("action=<unrecognized>"), "unexpected exception: $message")
                assertTrue(!message.contains("UNKNOWN_CODE_99"))
                assertTrue(!message.contains("evil.example"))
            }
        }

        val log = TrackLog.forTrack(Song(trackId, "Test", "Artist", null), null)
        assertTrue(
            log.contains("cooldown 900000ms, retryAfter=75151s(retry_after), HTTP 429, code=TICKET_RATE_LIMITED, origin=gateway, action=retry_later"),
            "expected raw retry_after and allowlisted gateway code in track log:\n$log",
        )
        assertTrue(
            log.contains("cooldown 60000ms, retryAfter=60s(header), HTTP 429, code=<unrecognized>, origin=gateway, action=<unrecognized>"),
            "expected masked unsafe values in track log:\n$log",
        )
        assertTrue(!log.contains("DEADBEEF12345678"))
        assertTrue(!log.contains("opaque_example_123456"))
        assertTrue(!log.contains("UNKNOWN_CODE_99"))
        assertTrue(!log.contains("evil.example"))
    }

    @Test
    fun parsesHttpDateAndZeroRetryAfterHeaders() = runBlocking {
        val trackId = "rl-http-date-zero-test"
        val fixedNow = Instant.parse("2026-12-13T02:00:00Z")
        val clock = TestTimeSource()
        val sleeps = mutableListOf<Long>()
        var dateAttempts = 0
        var zeroAttempts = 0

        withContext(TrackLog.about(trackId)) {
            withSession(
                appName = "rl-http-date",
                sleeps = sleeps,
                clock = clock,
                wallClock = { fixedNow },
                execute = { req ->
                    dateAttempts++
                    if (dateAttempts == 1) {
                        HttpResponse(
                            429,
                            mapOf("Retry-After" to listOf("Sun, 13 Dec 2026 02:30:00 GMT")),
                            """{"code":"RATE_LIMITED","origin":"gateway"}""".encodeToByteArray(),
                            req.url,
                        )
                    } else {
                        HttpResponse(200, emptyMap(), """{"ok":"recovered"}""".encodeToByteArray(), req.url)
                    }
                },
            ) { session ->
                assertFailsWith<ZarzException> { session.post("/tickets", buildJsonObject { put("id", "date-1") }) }
                assertEquals(1, dateAttempts)

                clock += 120_000.milliseconds
                assertFailsWith<ZarzException> { session.post("/tickets", buildJsonObject { put("id", "date-2") }) }
                assertEquals(1, dateAttempts)

                clock += 770_000.milliseconds
                val recovered = session.post("/tickets", buildJsonObject { put("id", "date-3") })
                assertEquals("recovered", recovered["ok"]?.jsonPrimitive?.content)
                assertEquals(2, dateAttempts)
                assertEquals(listOf(10_000L), sleeps)
            }

            val zeroSleeps = mutableListOf<Long>()
            withSession(
                appName = "rl-zero",
                sleeps = zeroSleeps,
                clock = TestTimeSource(),
                wallClock = { fixedNow },
                execute = { req ->
                    zeroAttempts++
                    if (zeroAttempts == 1) {
                        HttpResponse(429, mapOf("Retry-After" to listOf("0")), """{}""".encodeToByteArray(), req.url)
                    } else {
                        HttpResponse(200, emptyMap(), """{"ok":"after-zero"}""".encodeToByteArray(), req.url)
                    }
                },
            ) { session ->
                val result = session.post("/tickets", buildJsonObject { put("id", "zero-1") })
                assertEquals("after-zero", result["ok"]?.jsonPrimitive?.content)
                assertEquals(2, zeroAttempts)
                assertEquals(listOf(1_200L), zeroSleeps)
            }
        }

        val log = TrackLog.forTrack(Song(trackId, "Test", "Artist", null), null)
        assertTrue(
            log.contains("cooldown 900000ms, retryAfter=1800s(header-date), HTTP 429, code=RATE_LIMITED, origin=gateway"),
            "expected HTTP-date Retry-After to log raw seconds and cap at 900s:\n$log",
        )
        assertTrue(
            log.contains("cooldown 1200ms, retryAfter=0s(header), HTTP 429"),
            "expected literal Retry-After: 0 to preserve value and source in log:\n$log",
        )

        // RFC 850 50-year timestamp cutoff and pre-1970 dates must both parse as expired (0s), never as future cooldowns.
        val rfc850Expired = ZarzSession.parseHttpDate("Friday, 31-Dec-76 12:00:00 GMT", fixedNow)
        assertEquals(Instant.parse("1976-12-31T12:00:00Z"), rfc850Expired)
        val preEpoch = ZarzSession.parseHttpDate("Wed, 31 Dec 1969 23:59:59 GMT", fixedNow)
        assertEquals(Instant.parse("1969-12-31T23:59:59Z"), preEpoch)

        val expiredDateTrack = "rl-expired-http-date-test"
        val expiredSleeps = mutableListOf<Long>()
        var expiredAttempts = 0
        withContext(TrackLog.about(expiredDateTrack)) {
            withSession(
                appName = "rl-rfc850-expired",
                sleeps = expiredSleeps,
                clock = TestTimeSource(),
                wallClock = { fixedNow },
                execute = { req ->
                    expiredAttempts++
                    when (expiredAttempts) {
                        1 -> HttpResponse(429, mapOf("Retry-After" to listOf("Friday, 31-Dec-76 12:00:00 GMT")), """{}""".encodeToByteArray(), req.url)
                        2 -> HttpResponse(429, mapOf("Retry-After" to listOf("Wed, 31 Dec 1969 23:59:59 GMT")), """{}""".encodeToByteArray(), req.url)
                        else -> HttpResponse(200, emptyMap(), """{"ok":"expired-dates"}""".encodeToByteArray(), req.url)
                    }
                },
            ) { session ->
                val result = session.post("/tickets", buildJsonObject { put("id", "expired-1") })
                assertEquals("expired-dates", result["ok"]?.jsonPrimitive?.content)
                assertEquals(3, expiredAttempts)
                assertEquals(listOf(1_200L, 2_400L), expiredSleeps)
            }
        }
        val expiredLog = TrackLog.forTrack(Song(expiredDateTrack, "Test", "Artist", null), null)
        assertTrue(
            expiredLog.contains("cooldown 1200ms, retryAfter=0s(header-date), HTTP 429"),
            "expected expired RFC 850 date to log 0s(header-date):\n$expiredLog",
        )
        assertTrue(
            expiredLog.contains("cooldown 2400ms, retryAfter=0s(header-date), HTTP 429"),
            "expected pre-1970 date to log 0s(header-date):\n$expiredLog",
        )
    }

    @Test
    fun qobuzResolutionSkipsPublicFallbackWhenSignedSearchTriggersCooldown() = runBlocking {
        var publicCalls = 0
        val failures = SourceResolver.SourceFailures()
        withContext(failures) {
            assertFailsWith<ZarzException> {
                LosslessProvider.Qobuz.searchTracks(
                    query = "Song Artist",
                    limit = 5,
                    skipPublicFallbackOnCooldown = true,
                    signedSearch = { throw ZarzException("HTTP 429, code=RATE_LIMITED, origin=gateway, action=-") },
                    publicSearch = {
                        publicCalls++
                        buildJsonObject { put("tracks", buildJsonObject {}) }
                    },
                    cooldownRemaining = { 900.seconds },
                )
            }
        }
        assertEquals(0, publicCalls, "resolution search must not hit Qobuz public fallback during broker cooldown")
        assertTrue(failures.any)

        // Explicit catalogue search keeps the public fallback path available.
        var explicitPublicCalls = 0
        val emptyTracks = LosslessProvider.Qobuz.searchTracks(
            query = "Song Artist",
            limit = 5,
            skipPublicFallbackOnCooldown = false,
            signedSearch = { throw ZarzException("HTTP 429") },
            publicSearch = {
                explicitPublicCalls++
                kotlinx.serialization.json.Json.parseToJsonElement("""{"tracks":{"items":[]}}""") as kotlinx.serialization.json.JsonObject
            },
            cooldownRemaining = { 900.seconds },
        )
        assertEquals(1, explicitPublicCalls)
        assertTrue(emptyTracks.isEmpty())
    }

    @Test
    fun long429CooldownFailsFastInsteadOfSleeping() = runBlocking {
        val sleeps = mutableListOf<Long>()
        val clock = TestTimeSource()
        var attempts = 0
        withSession("rl-long", sleeps, clock, execute = { req ->
            attempts++
            HttpResponse(429, mapOf("Retry-After" to listOf("120")), "{}".encodeToByteArray(), req.url)
        }) { session ->
            val failure = assertFailsWith<ZarzException> { session.post("/tickets", buildJsonObject { put("id", "1") }) }
            assertTrue(failure.message.orEmpty().contains("429"))
            assertEquals(1, attempts)
            assertEquals(emptyList(), sleeps)

            clock += 100_000.milliseconds
            assertFailsWith<ZarzException> { session.post("/tickets", buildJsonObject { put("id", "2") }) }
            assertEquals(1, attempts, "No request may be sent while more than 10s of the cooldown remain")
            assertEquals(emptyList(), sleeps)
        }
    }

    @Test
    fun backgroundSkipsTheTailOfALong429CooldownWhileForegroundWaitsItOut() = runBlocking {
        val sleeps = mutableListOf<Long>()
        val clock = TestTimeSource()
        val paths = mutableListOf<String>()
        withSession("rl-long-tail", sleeps, clock, execute = { req ->
            paths += req.url.substringAfterLast('/')
            if (paths.size == 1) {
                HttpResponse(429, mapOf("Retry-After" to listOf("120")), "{}".encodeToByteArray(), req.url)
            } else {
                HttpResponse(200, emptyMap(), """{"ok":"yes"}""".encodeToByteArray(), req.url)
            }
        }) { session ->
            assertFailsWith<ZarzException> { session.post("/tickets", buildJsonObject { put("id", "1") }) }
            clock += 115_000.milliseconds

            assertFailsWith<ZarzException> {
                withContext(ExtractionPriority(false)) { session.get("/prefetch") }
            }
            assertEquals(listOf("tickets"), paths)
            assertEquals(emptyList(), sleeps)

            assertEquals("yes", session.get("/current")["ok"]?.jsonPrimitive?.content)
            assertEquals(listOf(5_000L), sleeps)
            assertEquals(listOf("tickets", "current"), paths)

            assertEquals("yes", withContext(ExtractionPriority(false)) { session.get("/prefetch") }["ok"]?.jsonPrimitive?.content)
            assertEquals(listOf(5_000L), sleeps)
            assertEquals(listOf("tickets", "current", "prefetch"), paths)
        }
    }

    @Test
    fun backgroundFailsFastImmediatelyWhileForegroundWaitsOutLongCooldownTail() = runBlocking {
        val clock = TestTimeSource()
        val paths = mutableListOf<String>()
        val foregroundEnteredSleep = CompletableDeferred<Unit>()
        val releaseForegroundSleep = CompletableDeferred<Unit>()
        val throttle = BrokerThrottle(clock)
        val session = ZarzSession(
            appVersion = "rl-bg-during-fg-tail",
            userAgent = { "Laya/test" },
            execute = { req ->
                paths += req.url.substringAfterLast('/')
                if (paths.size == 1) {
                    HttpResponse(429, mapOf("Retry-After" to listOf("120")), "{}".encodeToByteArray(), req.url)
                } else {
                    HttpResponse(200, emptyMap(), """{"ok":"yes"}""".encodeToByteArray(), req.url)
                }
            },
            sleep = { ms ->
                foregroundEnteredSleep.complete(Unit)
                releaseForegroundSleep.await()
                clock += ms.milliseconds
            },
            retryClock = clock,
            throttle = throttle,
        )
        val prevRead = LosslessStore.read
        val prevWrite = LosslessStore.write
        val store = mutableMapOf<String, String>()
        LosslessStore.read = { store[it] }
        LosslessStore.write = { k, v -> if (v == null) store.remove(k) else store[k] = v }
        try {
            val future = (Clock.System.now() + 24.hours).toString()
            store["zarz_session_rl-bg-during-fg-tail"] =
                """{"install_id":"inst","session_id":"sid","session_secret":"sec","expires_at":"$future"}"""
            session.reload()

            assertFailsWith<ZarzException> { session.post("/tickets", buildJsonObject { put("id", "1") }) }
            clock += 115_000.milliseconds

            val foreground = async { session.get("/current") }
            foregroundEnteredSleep.await()

            // Background prefetch arrives while foreground holds the permit sleeping through the tail:
            // must fail fast immediately instead of queueing until expiry and firing afterward.
            try {
                withTimeout(1_000) {
                    assertFailsWith<ZarzException> {
                        withContext(ExtractionPriority(false)) { session.get("/prefetch") }
                    }
                }
            } finally {
                releaseForegroundSleep.complete(Unit)
            }
            assertEquals(listOf("tickets"), paths)

            assertEquals("yes", foreground.await()["ok"]?.jsonPrimitive?.content)
            assertEquals(listOf("tickets", "current"), paths)
        } finally {
            LosslessStore.read = prevRead
            LosslessStore.write = prevWrite
        }
    }

    @Test
    fun retries503OnlyWhenRetryableSameOperationAndWithinDelayCap() = runBlocking {
        // Missing retryable/retry_mode: fail fast without sleeping.
        val missingFlagsSleeps = mutableListOf<Long>()
        var missingFlagsAttempts = 0
        withSession("rl-503-no-flags", missingFlagsSleeps, execute = { req ->
            missingFlagsAttempts++
            HttpResponse(503, emptyMap(), """{"origin":"provider","code":"PROVIDER_UNAVAILABLE"}""".encodeToByteArray(), req.url)
        }) { session ->
            assertFailsWith<ZarzException> { session.get("/dl/tid") }
            assertEquals(1, missingFlagsAttempts)
            assertEquals(emptyList(), missingFlagsSleeps)
        }

        // Wrong retry_mode: fail fast without sleeping.
        val wrongModeSleeps = mutableListOf<Long>()
        var wrongModeAttempts = 0
        withSession("rl-503-wrong-mode", wrongModeSleeps, execute = { req ->
            wrongModeAttempts++
            HttpResponse(
                503,
                emptyMap(),
                """{"origin":"provider","code":"PROVIDER_UNAVAILABLE","retryable":true,"retry_mode":"new_ticket"}""".encodeToByteArray(),
                req.url,
            )
        }) { session ->
            assertFailsWith<ZarzException> { session.get("/dl/tid") }
            assertEquals(1, wrongModeAttempts)
            assertEquals(emptyList(), wrongModeSleeps)
        }

        // Server asks for > 3s retry delay: fail fast so Qobuz fallback is not starved.
        val longDelaySleeps = mutableListOf<Long>()
        var longDelayAttempts = 0
        withSession("rl-503-long-delay", longDelaySleeps, execute = { req ->
            longDelayAttempts++
            HttpResponse(
                503,
                emptyMap(),
                """{"origin":"provider","code":"PROVIDER_UNAVAILABLE","retryable":true,"retry_mode":"same_operation","retry_after_seconds":10}""".encodeToByteArray(),
                req.url,
            )
        }) { session ->
            assertFailsWith<ZarzException> { session.get("/dl/tid") }
            assertEquals(1, longDelayAttempts)
            assertEquals(emptyList(), longDelaySleeps)
        }

        // Valid retryable same_operation with <= 3s hint: honors hint and succeeds on retry.
        val shortDelaySleeps = mutableListOf<Long>()
        var shortDelayAttempts = 0
        withSession("rl-503-short-delay", shortDelaySleeps, execute = { req ->
            shortDelayAttempts++
            if (shortDelayAttempts == 1) {
                HttpResponse(
                    503,
                    emptyMap(),
                    """{"origin":"provider","code":"PROVIDER_UNAVAILABLE","retryable":true,"retry_mode":"same_operation","retry_after_seconds":2}""".encodeToByteArray(),
                    req.url,
                )
            } else {
                HttpResponse(200, emptyMap(), """{"ok":"recovered"}""".encodeToByteArray(), req.url)
            }
        }) { session ->
            val result = session.get("/dl/tid")
            assertEquals("recovered", result["ok"]?.jsonPrimitive?.content)
            assertEquals(2, shortDelayAttempts)
            assertEquals(listOf(2_000L), shortDelaySleeps)
        }
    }
}
