package com.music.laya.playback

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class PrefetchRenditionTest {
    @Test
    fun `pinned substitute writes to alternate key and uses the length of its own URL`() {
        val url = "https://source.invalid/stream?clen=1234567"
        val headers = mapOf("Referer" to "https://source.invalid")
        val rendition = PrefetchRendition.select(
            "song", "-noatmos", url, headers, true,
            parseLength = { input -> if (input == url) 1_234_567L else null },
            cachedYouTubeLength = { error("a substitute must not consult YouTube length") },
        )
        assertEquals(PrefetchRendition("song#alt-noatmos", url, headers, 1_234_567L), rendition)
    }

    @Test
    fun `missing substitute length does not borrow the YouTube length`() {
        val rendition = PrefetchRendition.select(
            "song", "", "https://source.invalid/stream", emptyMap(), true, { null },
            { error("a substitute must not consult YouTube length") },
        )
        assertNull(rendition.contentLength)
    }

    @Test
    fun `plain YouTube rendition can use the cached YouTube length`() {
        val rendition = PrefetchRendition.select(
            "song", "", "https://youtube.invalid/stream", emptyMap(), false, { null },
            { id -> if (id == "song") 789_012L else null },
        )
        assertEquals("song", rendition.cacheKey)
        assertEquals(789_012L, rendition.contentLength)
    }
}
