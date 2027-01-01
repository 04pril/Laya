package com.music.laya.data.innertube

import com.music.laya.data.MonotonicClock
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

class StreamResolverCacheTest {
    @AfterTest
    fun clear() = StreamResolver.forgetResolved()

    @Test
    fun addingTheThirtyThirdUrlEvictsOnlyTheLeastRecentlyUsed() {
        for (id in 1..32) remember(id)
        assertEquals(4_000_000_001L, StreamResolver.cachedContentLength("1"))

        remember(33)

        assertNull(StreamResolver.cachedContentLength("2"))
        for (id in listOf(1) + (3..33)) {
            assertEquals(4_000_000_000L + id, StreamResolver.cachedContentLength(id.toString()))
        }
    }

    @Test
    fun capacityIsReclaimedFromExpiredUrlsBeforeEvictingLiveUrls() {
        remember(1)
        val expiredAt = MonotonicClock.nowMs() - 21 * 60_000L
        StreamResolver.remember("2", "$base?clen=4000000002", at = expiredAt)
        for (id in 3..33) remember(id)

        assertNull(StreamResolver.cachedContentLength("2"))
        for (id in listOf(1) + (3..33)) {
            assertEquals(4_000_000_000L + id, StreamResolver.cachedContentLength(id.toString()))
        }
    }

    @Test
    fun parsesContentLengthFromHttpUrlsOnly() {
        assertEquals(4_200_123_456L, StreamResolver.parseContentLength("$base?itag=140&clen=4200123456"))
        assertNull(StreamResolver.parseContentLength("$base?itag=140"))
        assertNull(StreamResolver.parseContentLength("$base?clen=invalid"))
        assertNull(StreamResolver.parseContentLength("file:///videoplayback?clen=4200123456"))
    }

    @Test
    fun cachedContentLengthMissesAbsentAndExpiredUrls() {
        assertNull(StreamResolver.cachedContentLength("absent"))
        StreamResolver.remember("expired", "$base?clen=4200123456", at = MonotonicClock.nowMs() - 21 * 60_000L)
        assertNull(StreamResolver.cachedContentLength("expired"))
    }

    @Test
    fun sessionChangeAdvancesEpochAndClearsCachedUrls() {
        remember(1)
        val before = StreamResolver.sessionEpoch

        StreamResolver.onSessionChanged()

        assertTrue(StreamResolver.sessionEpoch > before)
        assertNull(StreamResolver.cachedContentLength("1"))
    }

    private fun remember(id: Int) =
        StreamResolver.remember(id.toString(), "$base?clen=${4_000_000_000L + id}")

    private val base = "https://audio.googlevideo.com/videoplayback"
}
