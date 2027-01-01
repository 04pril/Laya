package com.music.laya.download

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.currentTime
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

@OptIn(ExperimentalCoroutinesApi::class)
class OfflineHlsRetryTest {
    @get:Rule val tmp = TemporaryFolder()

    @Test
    fun persistentBusySegmentLeavesNoPackage() = runTest {
        MockWebServer().use { server ->
            enqueueFirstSegment(server)
            repeat(3) { server.enqueue(busy()) }
            server.enqueue(MockResponse().setBody("unexpected retry"))
            server.start()
            val root = File(tmp.root, "package")
            val progress = mutableListOf<Long>()

            val failure = runCatching {
                OfflineHls.savePackage(root, server.url("/track.m3u8").toString(), emptyMap(), { done, _ -> progress += done }, null, null)
            }.exceptionOrNull()

            assertEquals("HLS fragment failed (HTTP 503)", failure?.message)
            assertEquals(5, server.requestCount)
            assertEquals(2_000L, currentTime)
            assertEquals(listOf(1L), progress)
            assertFalse(root.exists())
        }
    }

    @Test
    fun cancellingDuringSegmentWaitStopsAndRemovesPartialPackage() = runTest {
        MockWebServer().use { server ->
            enqueueFirstSegment(server)
            server.enqueue(busy())
            server.enqueue(MockResponse().setBody("unexpected retry"))
            server.start()
            val root = File(tmp.root, "package")
            val download = launch {
                OfflineHls.savePackage(root, server.url("/track.m3u8").toString(), emptyMap(), { _, _ -> }, null, null)
            }
            runCurrent()
            assertTrue(File(root, "segment-00000.m4s").isFile)
            assertFalse(File(root, "playlist.m3u8").exists())
            advanceTimeBy(100)

            download.cancelAndJoin()

            assertEquals(3, server.requestCount)
            assertEquals(100L, currentTime)
            assertFalse(root.exists())
        }
    }

    @Test
    fun byteRangePlaylistKeepsItsRangesAndStoresTheMediaFileOnce() = runTest {
        MockWebServer().use { server ->
            server.enqueue(MockResponse().setBody(
                "#EXTM3U\n#EXT-X-MAP:URI=\"media.mp4\",BYTERANGE=\"4@0\"\n" +
                    "#EXT-X-BYTERANGE:3@4\nmedia.mp4\n#EXT-X-BYTERANGE:2@7\nmedia.mp4\n#EXT-X-ENDLIST",
            ))
            server.enqueue(MockResponse().setBody("initoneto"))
            server.start()
            val root = File(tmp.root, "package")

            val playlist = OfflineHls.savePackage(root, server.url("/track.m3u8").toString(), emptyMap(), { _, _ -> }, null, null)

            assertEquals(
                "#EXTM3U\n#EXT-X-MAP:URI=\"segment-00000.m4s\",BYTERANGE=\"4@0\"\n" +
                    "#EXT-X-BYTERANGE:3@4\nsegment-00000.m4s\n#EXT-X-BYTERANGE:2@7\nsegment-00000.m4s\n#EXT-X-ENDLIST",
                playlist.readText(),
            )
            assertEquals("initoneto", File(root, "segment-00000.m4s").readText())
            assertEquals(2, server.requestCount)
        }
    }

    private fun enqueueFirstSegment(server: MockWebServer) {
        server.enqueue(MockResponse().setBody("#EXTM3U\none.m4s\ntwo.m4s\n"))
        server.enqueue(MockResponse().setBody("first fragment"))
    }

    private fun busy() = MockResponse().setResponseCode(503).setHeader("Retry-After", "1")
}
