package com.music.laya.playback

import android.net.Uri
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.TransferListener
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.music.laya.data.sources.StreamMirrors
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Assert.assertThrows
import org.junit.Test
import org.junit.runner.RunWith
import java.io.IOException
import java.io.InterruptedIOException

@UnstableApi
@RunWith(AndroidJUnit4::class)
class ChunkedDataSourceTest {
    @Test
    fun openingRefusalRetriesTheSameRangeWithoutForwardingCredentials() {
        val primary = "https://primary.example/track"
        val refused = "https://refused.example/track"
        val working = "https://working.example/track"
        StreamMirrors.remember(primary, listOf(refused, "$refused?duplicate", working))
        val upstream = RecordingSource { if (it.uri.toString() == working) null else IOException("refused") }
        val source = ChunkedDataSource(upstream, 32)
        try {
            val spec = request(primary).buildUpon()
                .setHttpRequestHeaders(mapOf("User-Agent" to "test", "Authorization" to "private", "x-token" to "private"))
                .build()
            assertEquals(48L, source.open(spec))
            assertEquals(listOf(primary, refused, working), upstream.opens.map { it.uri.toString() })
            for (open in upstream.opens.drop(1)) {
                assertEquals(64L, open.position)
                assertEquals(48L, open.length)
                assertEquals("track-key", open.key)
                assertEquals(mapOf("User-Agent" to "test"), open.httpRequestHeaders)
            }
            assertEquals(Uri.parse(primary), source.getUri())
        } finally {
            source.close()
        }
    }

    @Test
    fun exhaustedMirrorsThrowTheOriginalRefusal() {
        val primary = "https://exhausted.example/track"
        val mirror = "https://mirror.example/track"
        StreamMirrors.remember(primary, listOf(mirror))
        val original = IOException("original refusal")
        val upstream = RecordingSource { if (it.uri.toString() == primary) original else IOException("mirror refusal") }
        val source = ChunkedDataSource(upstream, 32)
        try {
            assertSame(original, assertThrows(IOException::class.java) { source.open(request(primary)) })
            assertEquals(listOf(primary, mirror), upstream.opens.map { it.uri.toString() })
        } finally {
            source.close()
        }
    }

    @Test
    fun interruptedMirrorOpenDoesNotTryTheNextMirror() {
        val primary = "https://interrupt.example/track"
        val mirror = "https://interrupted.example/track"
        StreamMirrors.remember(primary, listOf(mirror, "https://unused.example/track"))
        val interrupted = InterruptedIOException()
        val upstream = RecordingSource {
            if (it.uri.toString() == primary) IOException("refused") else IOException(interrupted)
        }
        val source = ChunkedDataSource(upstream, 32)
        try {
            assertSame(interrupted, assertThrows(IOException::class.java) { source.open(request(primary)) }.cause)
            assertEquals(listOf(primary, mirror), upstream.opens.map { it.uri.toString() })
        } finally {
            source.close()
        }
    }

    @Test
    fun laterRangeRefusalDoesNotStartMirrorFallback() {
        val primary = "https://chunked.example/track?clen=128"
        StreamMirrors.remember(primary, listOf("https://unused.example/track?clen=128"))
        val refused = IOException("second range refused")
        val upstream = RecordingSource { if (it.position == 64L) null else refused }
        val source = ChunkedDataSource(upstream, 32)
        try {
            assertEquals(48L, source.open(request(primary)))
            assertEquals(32, source.read(ByteArray(32), 0, 32))
            assertSame(refused, assertThrows(IOException::class.java) { source.read(ByteArray(16), 0, 16) })
            assertEquals(listOf(primary, primary), upstream.opens.map { it.uri.toString() })
        } finally {
            source.close()
        }
    }

    private fun request(url: String): DataSpec =
        DataSpec.Builder().setUri(url).setPosition(64).setLength(48).setKey("track-key").build()

    private class RecordingSource(private val failure: (DataSpec) -> IOException?) : DataSource {
        val opens = mutableListOf<DataSpec>()
        private var current: DataSpec? = null

        override fun addTransferListener(transferListener: TransferListener) = Unit

        override fun open(dataSpec: DataSpec): Long {
            check(current == null)
            current = dataSpec
            opens += dataSpec
            failure(dataSpec)?.let { throw it }
            return dataSpec.length
        }

        override fun read(buffer: ByteArray, offset: Int, length: Int): Int = length
        override fun getUri(): Uri? = current?.uri
        override fun close() { current = null }
    }
}
