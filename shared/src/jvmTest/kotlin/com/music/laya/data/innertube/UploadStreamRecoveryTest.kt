package com.music.laya.data.innertube

import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class UploadStreamRecoveryTest {
    private val videoId = "privateUpload"
    private val rejected = "https://rr4---sn-test.c.youtube.com/videoplayback?clen=1048576"
    private val fresh = "https://rr4---sn-test.c.youtube.com/videoplayback?clen=2097152"

    @AfterTest
    fun clear() = StreamResolver.forgetResolved()

    @Test
    fun cdnRefusalEvictsTheCachedUploadStream() {
        StreamResolver.remember(videoId, rejected)
        StreamResolver.onPlaybackRefused(rejected, 403)
        assertNull(StreamResolver.cachedContentLength(videoId))
    }

    @Test
    fun failureOfAnOldAddressKeepsTheFreshOne() {
        StreamResolver.remember(videoId, rejected)
        StreamResolver.remember(videoId, fresh)
        StreamResolver.onPlaybackRefused(rejected, 403)
        assertEquals(2_097_152L, StreamResolver.cachedContentLength(videoId))
    }

    @Test
    fun aTransientResponseKeepsTheCachedUploadStream() {
        StreamResolver.remember(videoId, fresh)
        StreamResolver.onPlaybackRefused(fresh, 503)
        assertEquals(2_097_152L, StreamResolver.cachedContentLength(videoId))
    }
}
