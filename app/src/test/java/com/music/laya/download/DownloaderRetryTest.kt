package com.music.laya.download

import com.music.laya.data.innertube.StreamResolver
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.currentTime
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeout
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.SocketPolicy
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.util.concurrent.TimeUnit

@OptIn(ExperimentalCoroutinesApi::class)
class DownloaderRetryTest {
    @Test
    fun retriesTheSameRangeAndDoesNotWriteThe503Body() = runBlocking {
        MockWebServer().use { server ->
            server.enqueue(partial("bytes 0-1/4", "ab"))
            server.enqueue(busy().setBody("not audio"))
            server.enqueue(partial("bytes 2-3/4", "cd"))
            server.start()
            val stream = StreamResolver.Stream(server.url("/track?clen=4").toString(), 128, "audio/mp4")
            val sink = ByteArrayOutputStream()

            assertEquals(4L, Downloader.fetch("track", stream, 128, true, sink) { _, _ -> })

            val ranges = List(3) { server.takeRequest(1, TimeUnit.SECONDS)?.getHeader("Range") }
            assertEquals(listOf("bytes=0-3", "bytes=2-3", "bytes=2-3"), ranges)
            assertEquals("abcd", sink.toString("UTF-8"))
        }
    }

    @Test
    fun three503ResponsesExhaustTheBudgetEvenWithRetryAfterZero() = runBlocking {
        MockWebServer().use { server ->
            repeat(4) { server.enqueue(busy()) }
            server.start()

            assertEquals(503, directFailure(server).status)
            assertEquals(3, server.requestCount)
        }
    }

    @Test
    fun direct404IsNotRetried() = runBlocking {
        MockWebServer().use { server ->
            repeat(3) { server.enqueue(MockResponse().setResponseCode(404)) }
            server.start()

            assertEquals(404, directFailure(server).status)
            assertEquals(1, server.requestCount)
        }
    }

    @Test
    fun shortRetryAfterSetsTheWait() = runTest {
        val requestTimes = mutableListOf<Long>()
        val result = retryDownloadRequest {
            requestTimes += currentTime
            if (requestTimes.size == 1) throw DownloadHttpFailure(429, "1")
            "audio"
        }

        assertEquals("audio", result)
        assertEquals(listOf(0L, 1_000L), requestTimes)
    }

    @Test
    fun longRetryAfterGivesUpWithoutSleepingOrSendingAnotherRequest() = runTest {
        for (hint in listOf("60", "Fri, 01 Jan 9999 00:00:00 GMT")) {
            val refused = DownloadHttpFailure(503, hint)
            var requests = 0
            val failure = runCatching {
                retryDownloadRequest {
                    if (++requests == 1) throw refused
                }
            }.exceptionOrNull()

            assertEquals(DownloadHttpFailure::class, failure!!::class)
            assertEquals(refused.message, failure.message)
            assertEquals(1, requests)
            assertEquals(0L, currentTime)
        }
    }

    @Test
    fun retryCannotAppendAWholeFileToANonzeroRange() = assertInvalidResume(MockResponse().setBody("abcd"))

    @Test
    fun retryCannotAppendAPartialResponseStartingAtTheWrongOffset() =
        assertInvalidResume(partial("bytes 1-2/4", "bc"))

    private fun assertInvalidResume(retryResponse: MockResponse) = runBlocking {
        MockWebServer().use { server ->
            server.enqueue(partial("bytes 0-1/4", "ab"))
            server.enqueue(busy())
            server.enqueue(retryResponse)
            server.start()
            val stream = StreamResolver.Stream(server.url("/track?clen=4").toString(), 128, "audio/mp4")
            val sink = ByteArrayOutputStream()

            val failure = runCatching { Downloader.fetch("track", stream, 128, true, sink) { _, _ -> } }.exceptionOrNull()

            assertEquals(IllegalStateException::class, failure!!::class)
            assertEquals("Download response did not match the requested byte range", failure.message)
            assertEquals("ab", sink.toString("UTF-8"))
            assertEquals(3, server.requestCount)
        }
    }

    @Test
    fun cancelsWhileAwaitingResponseHeaders() = runBlocking {
        MockWebServer().use { server ->
            server.enqueue(MockResponse().setSocketPolicy(SocketPolicy.NO_RESPONSE))
            server.start()
            val sink = ByteArrayOutputStream()
            val download = launch(start = CoroutineStart.UNDISPATCHED) {
                Downloader.fetchDirect(server.url("/track").toString(), emptyMap(), sink) { _, _ -> }
            }
            assertNotNull(server.takeRequest(2, TimeUnit.SECONDS))

            download.cancel()
            withTimeout(2_000) { download.join() }

            assertEquals(0, sink.size())
        }
    }

    @Test
    fun cancelsWhileAwaitingMoreBodyBytes() = runBlocking {
        MockWebServer().use { server ->
            server.enqueue(MockResponse().setBody("ab").throttleBody(1, 5, TimeUnit.SECONDS))
            server.start()
            val firstByte = CompletableDeferred<Unit>()
            val sink = ByteArrayOutputStream()
            val download = launch {
                Downloader.fetchDirect(server.url("/track").toString(), emptyMap(), sink) { _, _ ->
                    firstByte.complete(Unit)
                }
            }
            withTimeout(2_000) { firstByte.await() }

            download.cancel()
            withTimeout(2_000) { download.join() }

            assertEquals("a", sink.toString("UTF-8"))
        }
    }

    private fun partial(range: String, body: String) =
        MockResponse().setResponseCode(206).setHeader("Content-Range", range).setBody(body)

    @Test
    fun cancellationDuringWaitStopsBeforeAnotherRequest() = runTest {
        var requests = 0
        val download = launch {
            retryDownloadRequest {
                if (++requests == 1) throw DownloadHttpFailure(503, null)
            }
        }
        runCurrent()
        advanceTimeBy(100)

        download.cancelAndJoin()

        assertEquals(1, requests)
        assertEquals(100L, currentTime)
    }

    @Test
    fun storageFailureAfterWritingBytesDoesNotReplayTheResponse() = runBlocking {
        MockWebServer().use { server ->
            repeat(3) { server.enqueue(MockResponse().setBody("audio")) }
            server.start()
            val storageError = IOException("disk full")
            val sink = object : ByteArrayOutputStream() {
                override fun write(bytes: ByteArray, offset: Int, length: Int) {
                    super.write(bytes, offset, 1)
                    throw storageError
                }
            }

            val failure = runCatching {
                Downloader.fetchDirect(server.url("/track").toString(), emptyMap(), sink) { _, _ -> }
            }.exceptionOrNull()

            // Coroutines may rethrow a copy to recover the stack trace.
            assertEquals(IOException::class, failure!!::class)
            assertEquals(storageError.message, failure.message)
            assertEquals("a", sink.toString("UTF-8"))
            assertEquals(1, server.requestCount)
        }
    }

    private fun busy() = MockResponse().setResponseCode(503).setHeader("Retry-After", "0")

    private suspend fun directFailure(server: MockWebServer): DownloadHttpFailure =
        runCatching {
            Downloader.fetchDirect(server.url("/track").toString(), emptyMap(), ByteArrayOutputStream()) { _, _ -> }
        }.exceptionOrNull() as DownloadHttpFailure
}
