package com.music.laya.download

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import okio.Buffer
import okio.IOException
import okio.Sink
import okio.Timeout
import okio.buffer
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.test.assertTrue

class DownloadResumeTest {

    private class Answer(
        val status: Int = 200,
        val headers: Map<String, String> = emptyMap(),
        val body: String = "",
        val drops: Boolean = false,
    )

    private val file = "abcdefghij"
    private val asked = mutableListOf<Map<String, String>>()
    private val waits = mutableListOf<Long>()
    private val shown = mutableListOf<Pair<Long, Long>>()
    private val saved = Buffer()

    private fun whole(body: String, drops: Boolean = false, vararg headers: Pair<String, String>) =
        Answer(200, mapOf("Content-Length" to "10", *headers), body, drops)

    private fun part(range: String, body: String, drops: Boolean = false, vararg headers: Pair<String, String>) =
        Answer(206, mapOf("Content-Range" to "bytes $range", *headers), body, drops)

    private fun retries(networkAllows: () -> Boolean = { true }) = DownloadRetries({ waits += it }, networkAllows)

    /** Answers in order, three bytes a read; one request too many fails the test. */
    private suspend fun download(
        vararg answers: Answer,
        headers: Map<String, String> = emptyMap(),
        sink: okio.BufferedSink = saved,
        retries: DownloadRetries = retries(),
    ) = downloadResuming(headers, sink, retries, { done, total -> shown += done to total }) { sent, consume ->
        asked += sent
        val answer = answers.getOrNull(asked.size - 1) ?: throw AssertionError("unexpected request ${asked.size}")
        if (answer.status !in 200..299) throw DownloadHttpFailure(answer.status, answer.headers["Retry-After"])
        val body = Buffer().writeUtf8(answer.body)
        consume(
            DownloadResponse(answer.status, { answer.headers[it] }) { into ->
                val count = body.read(into, 0, 3)
                if (count < 0 && answer.drops) throw IOException("connection lost")
                count
            },
        )
    }

    @Test
    fun resumesFromTheBytesAlreadyWritten() = runBlocking<Unit> {
        download(whole("abcd", drops = true), part("4-9/10", "efghij"))

        assertEquals(file, saved.readUtf8())
        assertEquals(listOf(emptyMap(), mapOf("Range" to "bytes=4-")), asked)
        assertEquals(10L to 10L, shown.last())
        assertTrue(shown.all { (done, total) -> done <= total && total == 10L })
    }

    @Test
    fun resumesAfterAShortBody() = runBlocking<Unit> {
        download(whole("abcd"), part("4-6/10", "efg"), part("7-9/10", "hij"))

        assertEquals(file, saved.readUtf8())
        assertEquals("bytes=7-", asked.last()["Range"])
    }

    @Test
    fun startsAgainWhenNothingWasWritten() = runBlocking<Unit> {
        download(whole("", drops = true), whole(file))

        assertEquals(file, saved.readUtf8())
        assertEquals(listOf(emptyMap(), emptyMap()), asked)
    }

    @Test
    fun aDropAfterTheLastByteIsComplete() = runBlocking<Unit> {
        download(whole(file, drops = true))

        assertEquals(file, saved.readUtf8())
        assertEquals(1, asked.size)
    }

    @Test
    fun sendsAStrongEtagAndRefusesAnother() = runBlocking<Unit> {
        assertFailsWith<DownloadMismatch> {
            download(whole("abcd", true, "ETag" to "\"one\""), part("4-9/10", "efghij", false, "ETag" to "\"two\""))
        }

        assertEquals("\"one\"", asked.last()["If-Range"])
        assertEquals("abcd", saved.readUtf8())
    }

    @Test
    fun aWeakEtagIsNotSent() = runBlocking<Unit> {
        download(whole("abcd", true, "ETag" to "W/\"one\""), part("4-9/10", "efghij"))

        assertNull(asked.last()["If-Range"])
    }

    @Test
    fun aChangedWeakEtagIsRefused() = runBlocking<Unit> {
        assertFailsWith<DownloadMismatch> {
            download(whole("abcd", true, "ETag" to "W/\"one\""), part("4-9/10", "EFGHIJ", false, "ETag" to "W/\"two\""))
        }

        assertEquals("abcd", saved.readUtf8())
    }

    @Test
    fun lastModifiedMustMatchWhenResumingWithoutAStrongEtag() = runBlocking<Unit> {
        val date = "Wed, 21 Oct 2015 07:28:00 GMT"
        val original = whole("abcd", true, "Last-Modified" to date)
        download(original, part("4-9/10", "efghij", false, "Last-Modified" to date))
        assertEquals(file, saved.readUtf8())

        for (answer in listOf(
            part("4-9/10", "EFGHIJ", false, "Last-Modified" to "Thu, 22 Oct 2015 07:28:00 GMT"),
            part("4-9/10", "EFGHIJ"),
        )) {
            asked.clear()
            assertFailsWith<DownloadMismatch> { download(original, answer) }
            assertEquals("abcd", saved.readUtf8())
        }
    }

    @Test
    fun theSourcesOwnRangeIsLeftOut() = runBlocking<Unit> {
        download(
            whole("abcd", drops = true), part("4-9/10", "efghij"),
            headers = mapOf("range" to "bytes=0-", "IF-RANGE" to "\"x\"", "User-Agent" to "Laya"),
        )

        assertEquals(listOf(mapOf("User-Agent" to "Laya"), mapOf("User-Agent" to "Laya", "Range" to "bytes=4-")), asked)
    }

    @Test
    fun neverJoinsWhatIsNotTheRestOfTheSameFile() = runBlocking<Unit> {
        val refused = mapOf(
            "another total" to part("4-9/11", "efghij"),
            "unknown total" to part("4-9/*", "efghij"),
            "another start" to part("3-9/10", "defghij"),
            "no range" to Answer(206, body = "efghij"),
            "the whole file" to whole(file),
        )
        for ((case, answer) in refused) {
            asked.clear()
            saved.clear()
            assertFailsWith<DownloadMismatch>(case) { download(whole("abcd", drops = true), answer) }
            assertEquals("abcd", saved.readUtf8(), case)
            assertEquals(2, asked.size, case)
        }
    }

    @Test
    fun withoutAStatedLengthNothingIsResumed() = runBlocking<Unit> {
        val unstated = listOf(emptyMap(), mapOf("Content-Length" to "10", "Content-Encoding" to "gzip"))
        for (headers in unstated) {
            asked.clear()
            assertEquals("connection lost", assertFailsWith<IOException> { download(Answer(200, headers, "abcd", drops = true)) }.message)
            assertEquals(1, asked.size)
        }
    }

    @Test
    fun anUnaskedPartIsKeptOnlyWhenItIsTheWholeFile() = runBlocking<Unit> {
        val length = "Content-Length" to "10"
        download(part("0-9/10", file, false, length))
        assertEquals(file, saved.readUtf8())

        asked.clear()
        assertFailsWith<DownloadMismatch> { download(part("0-9/20", file, false, length)) }
    }

    @Test
    fun bytesPastTheStatedEndAreNotSaved() = runBlocking<Unit> {
        assertFailsWith<DownloadMismatch> { download(whole("abcdefghijkl")) }

        assertTrue(shown.all { (done, total) -> done <= total })
        assertEquals(1, asked.size)
    }

    @Test
    fun threeRetriesAreTheMostAFileGets() = runBlocking<Unit> {
        assertFailsWith<IOException> {
            download(whole("a", true), part("1-9/10", "b", true), part("2-9/10", "c", true), part("3-9/10", "d", true))
        }

        assertEquals(4, asked.size)
        assertEquals(listOf(500L, 1_000L, 2_000L), waits)
    }

    @Test
    fun refusalsAndDropsShareOneBudget() = runBlocking<Unit> {
        val busy = Answer(503)
        assertFailsWith<IOException> {
            download(busy, whole("abcd", true), busy, part("4-9/10", "ef", true))
        }
        assertEquals(4, asked.size)

        asked.clear()
        assertEquals(503, assertFailsWith<DownloadHttpFailure> { download(busy, busy, busy) }.status)
        assertEquals(3, asked.size)

        asked.clear()
        assertEquals(404, assertFailsWith<DownloadHttpFailure> { download(Answer(404)) }.status)
        assertEquals(1, asked.size)
    }

    @Test
    fun aSinkErrorIsNotRetried() = runBlocking<Unit> {
        val full = object : Sink {
            override fun write(source: Buffer, byteCount: Long): Unit = throw IOException("disk full")
            override fun flush() = Unit
            override fun timeout() = Timeout.NONE
            override fun close() = Unit
        }
        val large = "x".repeat(20_000)
        val answer = Answer(200, mapOf("Content-Length" to "20000"), large)

        assertEquals("disk full", assertFailsWith<IOException> { download(answer, sink = full.buffer()) }.message)
        assertEquals(1, asked.size)
        assertTrue(waits.isEmpty())
    }

    @Test
    fun aRetryNeedsANetworkThatAllowsDownloads() = runBlocking<Unit> {
        var allowed = true
        val retries = DownloadRetries({ allowed = false }) { allowed }

        assertFailsWith<DownloadNetworkRefused> { download(whole("abcd", drops = true), retries = retries) }
        assertEquals(1, asked.size)
    }

    @Test
    fun cancellationReportedAsATransportErrorIsNotRetried() = runBlocking<Unit> {
        val started = CompletableDeferred<Unit>()
        var ended: Throwable? = null
        val job = launch {
            try {
                downloadResuming(emptyMap(), saved, retries(), { _, _ -> }) { sent, _ ->
                    asked += sent
                    started.complete(Unit)
                    try {
                        awaitCancellation()
                    } catch (_: CancellationException) {
                        throw IOException("socket closed")
                    }
                }
            } catch (e: Throwable) {
                ended = e
                throw e
            }
        }
        started.await()
        job.cancelAndJoin()

        assertTrue(ended is CancellationException)
        assertEquals(1, asked.size)
        assertTrue(waits.isEmpty())
    }

    @Test
    fun cancellationEndsTheWaitForARetry() = runBlocking<Unit> {
        val waiting = CompletableDeferred<Unit>()
        val retries = DownloadRetries({ waiting.complete(Unit); awaitCancellation() }) { true }
        val job = launch { download(whole("abcd", drops = true), retries = retries) }
        waiting.await()
        job.cancelAndJoin()

        assertTrue(job.isCancelled)
        assertEquals(1, asked.size)
    }

    @Test
    fun aSegmentIsAskedForAgainWithinTheSameBudget() = runBlocking<Unit> {
        var requests = 0
        val bytes = retries().attempt {
            when (++requests) {
                1, 3 -> throw IOException("connection lost")
                2 -> throw DownloadHttpFailure(429, "1")
                else -> "segment"
            }
        }
        assertEquals("segment", bytes)
        assertEquals(listOf(500L, 1_000L, 1_000L), waits)

        requests = 0
        assertFailsWith<IOException> { retries().attempt { requests++; throw IOException("connection lost") } }
        assertEquals(4, requests)
    }

    @Test
    fun rangesOfOneFileShareItsDropsButNotTheirRefusals() = runBlocking<Unit> {
        val retries = retries()
        suspend fun range(vararg failures: Exception) {
            val left = failures.toMutableList()
            retries.attempt { left.removeFirstOrNull()?.let { throw it } }
            retries.rangeArrived()
        }
        val busy = DownloadHttpFailure(503, "0")
        range(busy, busy)
        range(busy, busy)
        repeat(3) { range(IOException("connection lost")) }

        assertFailsWith<IOException> { range(IOException("connection lost")) }
    }
}
