package com.music.laya.download

import com.music.laya.data.DebugLog as Log
import com.music.laya.data.Http
import com.music.laya.data.innertube.PlayerClient
import com.music.laya.data.innertube.StreamResolver
import com.music.laya.data.sources.StreamFormat
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.Request
import okhttp3.Response
import java.io.OutputStream
import java.io.InputStream
import kotlin.coroutines.coroutineContext

/**
 * Pulls a resolved stream onto disk.
 *
 * Two things here are not obvious and both are load-bearing:
 *
 *  - **Bounded ranges, not one long GET.** googlevideo paces a continuous
 *    response down to roughly playback speed — about 15kB/s, against 5.7MB/s
 *    for the same bytes asked for as ranges. That is the difference between a
 *    four-minute track saving in a second and saving in four minutes, and it is
 *    the same finding [ChunkedDataSource][com.music.laya.playback.ChunkedDataSource]
 *    exists for.
 *  - **The client's own headers.** googlevideo bakes the identity that minted a
 *    URL into it as `c=`/`cver=` and compares that against the headers of the
 *    request that comes back for the bytes. Fetching with anything else is a
 *    403 — so the fetch is dressed as whatever the URL says made it, which
 *    [PlayerClient.forStreamUrl] can recover from the URL alone.
 *
 * Sequential rather than parallel. Ranges are served at line rate, and a
 * typical AAC track is four megabytes: splitting that across connections buys
 * nothing a user could perceive and costs the temp files and reassembly that a
 * cancelled download would then have to clean up.
 *
 * None of the above is true of a stream from a configured source rather than
 * from YouTube, which is what [fetchDirect] is for.
 */
object Downloader {

    private const val TAG = "Laya"

    /** Matches the range size read-ahead settled on; large enough to amortise, small enough to cancel promptly. */
    private const val CHUNK_BYTES = 2L * 1024 * 1024

    private const val BUFFER_BYTES = 64 * 1024

    private val client by lazy {
        Http.client.newBuilder().addNetworkInterceptor { chain ->
            val response = chain.proceed(chain.request())
            val hint = response.header("Retry-After")
            // OkHttp internally replays a 503 on numeric zero and throws on values outside Int.
            if (response.code == 503 && !hint.isNullOrEmpty() && hint.all { it in '0'..'9' }) {
                when (hint.toIntOrNull()) {
                    0 -> response.newBuilder().header("Retry-After", "Thu, 01 Jan 1970 00:00:00 GMT").build()
                    null -> response.newBuilder().header("Retry-After", Int.MAX_VALUE.toString()).build()
                    else -> response
                }
            } else response
        }.build()
    }

    /**
     * Fetch all of [stream] into [sink].
     *
     * @param maxKbps the ceiling [stream] was resolved under, needed again for
     *   the re-resolve below. Resolving at a different one would pick a
     *   different rung of the selected audio ladder, and the length check that guards the
     *   resume would then fail a retry that had nothing wrong with it.
     * @param requireM4a whether a re-resolve must remain AAC-in-MP4 for an
     *   exported Music-folder destination.
     * @param onProgress called as bytes land, with the running total and the
     *   full size. Never called with a total of zero.
     * @return how many bytes were written.
     */
    suspend fun fetch(
        videoId: String,
        stream: StreamResolver.Stream,
        maxKbps: Int,
        requireM4a: Boolean,
        sink: OutputStream,
        onProgress: (written: Long, total: Long) -> Unit,
    ): Long = withContext(Dispatchers.IO) {
        var url = stream.url
        val total = contentLength(url) ?: error("Track unavailable: no length to fetch")

        var position = 0L
        var reresolved = false
        val buffer = ByteArray(BUFFER_BYTES)

        while (position < total) {
            coroutineContext.ensureActive()
            val length = minOf(CHUNK_BYTES, PlayerClient.rangeBytesFor(url), total - position)

            val refusal = try {
                open(url, position, length, total) { response ->
                    if (response.code in REFUSAL_CODES) return@open response.code
                    val source = response.body.byteStream()
                    var readForChunk = 0L
                    while (readForChunk < length) {
                        coroutineContext.ensureActive()
                        val wanted = minOf(buffer.size.toLong(), length - readForChunk).toInt()
                        val read = source.read(buffer, 0, wanted)
                        coroutineContext.ensureActive()
                        if (read == -1) break
                        sink.write(buffer, 0, read)
                        readForChunk += read
                        position += read
                        onProgress(position, total)
                    }
                    // A short response can resume; an empty one cannot make progress.
                    if (readForChunk == 0L) error("Download stalled at ${position}B")
                    null
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.w(TAG, "range at $position failed for $videoId (${e::class.simpleName})")
                throw e
            }

            // A URL that served its opening and then refuses is the one failure
            // worth a second attempt: it means the identity behind it has been
            // stood down mid-download, not that the track is gone. Telling the
            // resolver is what stops the next track failing the same way.
            if (refusal != null) {
                StreamResolver.onPlaybackRefused(url, refusal)
                if (reresolved) error("Download refused after ${position}B (HTTP $refusal)")
                reresolved = true
                Log.w(TAG, "re-resolving $videoId after HTTP $refusal at $position")
                url = StreamResolver.resolveForDownload(videoId, maxKbps, requireM4a).url
                // Resolving again re-runs the whole client walk, and a
                // different client can answer with a different format. Resuming
                // one stream into the middle of another produces a file that is
                // the right length and unplayable, so a length that has moved
                // is a failure rather than something to work around.
                if (contentLength(url) != total) error("The stream changed mid-download — try again")
            }
        }

        sink.flush()
        position
    }

    /**
     * Fetch all of [url] into [sink], for a stream that isn't googlevideo's.
     *
     * Deliberately not a parameterised [fetch], on two counts that both matter:
     *
     *  - **One GET, not ranges.** The chunk loop above exists to defeat
     *    googlevideo's pacing, and nothing else paces bytes that way. Worse, a
     *    server that ignores `Range` answers 200 with the whole file rather
     *    than 206 with the slice asked for — and that loop would then write the
     *    opening of the file into the middle of the output and commit something
     *    the right length and unplayable.
     *  - **The source's own headers.** A source hands them over alongside the
     *    URL — see [SourceStream.headers][com.music.laya.data.sources.SourceStream.headers]
     *    — and they are whatever that server binds its links to. The
     *    [PlayerClient] identity [fetch] recovers from a googlevideo URL means
     *    nothing here.
     *
     * There is no re-resolve on a refusal either. [fetch] has one because a
     * googlevideo URL is minted against a session that can be stood down
     * mid-download; a source's URL that stops working fails the download rather
     * than changing the selected rendition.
     *
     * @param onProgress called as bytes land, and only when the response stated
     *   a length to measure against — an unstated one leaves the progress
     *   indeterminate rather than dividing by zero.
     * @return how many bytes were written.
     */
    suspend fun fetchDirect(
        url: String,
        headers: Map<String, String>,
        sink: OutputStream,
        onProgress: (written: Long, total: Long) -> Unit,
    ): Long = withContext(Dispatchers.IO) {
        val request = Request.Builder().url(url)
            .apply { headers.forEach { (name, value) -> header(name, value) } }
            .build()

        execute(request) { response ->
            val total = response.header("Content-Length")?.toLongOrNull()?.takeIf { it > 0 }
            val written = copyBody(response.body.byteStream(), sink, coroutineContext::ensureActive) {
                if (total != null) onProgress(it, total)
            }
            sink.flush()

            // A stated length that didn't all arrive is the one failure the
            // pending-row dance cannot catch on its own: nothing threw, so
            // committing would publish a file that looks whole and stops
            // halfway through the song.
            if (total != null && written < total) {
                error("Download stopped at ${written}B of $total — try again")
            }
            if (written == 0L) error("Download failed: nothing was sent")
            Log.d(TAG, "fetched ${written}B directly")
            written
        }
    }

    /**
     * Verify that a source URL is a file in the container it advertised before
     * it is allowed to become a download route.
     *
     * Some module backends label an HLS master playlist as FLAC. Downloading
     * that text faithfully produces a tiny `.flac` which no player can open;
     * rejecting it here lets the ordinary YouTube fallback take over instead.
     */
    suspend fun isDirectAudioFile(
        url: String,
        headers: Map<String, String>,
        format: StreamFormat,
    ): Boolean = withContext(Dispatchers.IO) {
        try {
            val request = Request.Builder().url(url)
                .header("Range", "bytes=0-31")
                .apply { headers.forEach { (name, value) -> header(name, value) } }
                .build()
            execute(request) { response ->
                val type = response.header("Content-Type").orEmpty().lowercase()
                if ("mpegurl" in type || "vnd.apple.mpegurl" in type) return@execute false
                val head = response.body.byteStream().readNBytes(32)
                if (head.startsWith("#EXTM3U".toByteArray())) return@execute false
                when (format.codec?.lowercase()) {
                    "flac", "x-flac" -> head.startsWith("fLaC".toByteArray())
                    "m4a", "mp4", "alac" -> head.size >= 8 &&
                        head.copyOfRange(4, 8).contentEquals("ftyp".toByteArray())
                    else -> head.isNotEmpty()
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.w(TAG, "could not probe source file (${e::class.simpleName})")
            false
        }
    }

    private fun ByteArray.startsWith(prefix: ByteArray): Boolean =
        size >= prefix.size && prefix.indices.all { this[it] == prefix[it] }

    private suspend fun <T> open(url: String, position: Long, length: Long, total: Long? = null, consume: (Response) -> T): T =
        execute(
            Request.Builder()
                .url(url)
                .apply {
                    StreamResolver.mediaHeadersFor(url)
                        .forEach { (name, value) -> header(name, value) }
                }
                .header("Range", "bytes=$position-${position + length - 1}")
                .build(),
            allowRefusal = true,
            expectedTotal = total,
            consume = consume,
        )

    internal suspend fun <T> execute(
        request: Request,
        allowRefusal: Boolean = false,
        failureLabel: String = "Download failed",
        expectedTotal: Long? = null,
        consume: (Response) -> T,
    ): T =
        retryDownloadRequest {
            // Keep the cancellation hook installed until the response body is closed.
            suspendCancellableCoroutine { continuation ->
                val call = client.newCall(request)
                continuation.invokeOnCancellation { call.cancel() }
                continuation.resumeWith(runCatching {
                    call.execute().use { response ->
                        continuation.context.ensureActive()
                        if (!response.isSuccessful && !(allowRefusal && response.code in REFUSAL_CODES)) {
                            throw DownloadHttpFailure(response.code, response.header("Retry-After"), failureLabel)
                        }
                        check(!response.isSuccessful || matchesDownloadRange(
                            request.header("Range"), response.code, response.header("Content-Range"), expectedTotal,
                        )) { "Download response did not match the requested byte range" }
                        consume(response)
                    }
                })
            }
        }

    internal fun copyBody(
        input: InputStream,
        sink: OutputStream,
        ensureActive: () -> Unit,
        progress: (Long) -> Unit = {},
    ): Long {
        val buffer = ByteArray(BUFFER_BYTES)
        var written = 0L
        while (true) {
            ensureActive()
            val read = input.read(buffer)
            ensureActive()
            if (read == -1) return written
            sink.write(buffer, 0, read)
            written += read
            progress(written)
        }
    }

    /**
     * How many bytes the whole track is.
     *
     * Every progressive googlevideo URL carries it as `clen`, which costs no
     * request at all. The `bytes=0-0` probe behind it is for the URLs that
     * don't — the extraction failsafe can produce one — and reads the total out
     * of the `Content-Range` header of a one-byte response.
     */
    private suspend fun contentLength(url: String): Long? {
        url.toHttpUrlOrNull()?.queryParameter("clen")?.toLongOrNull()
            ?.takeIf { it > 0 }
            ?.let { return it }

        return try {
            open(url, 0, 1) { response ->
                if (!response.isSuccessful) return@open null
                response.header("Content-Range")
                    ?.substringAfter('/', "")
                    ?.toLongOrNull()
                    ?.takeIf { it > 0 }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: DownloadHttpFailure) {
            throw e
        } catch (e: Exception) {
            Log.w(TAG, "could not measure the track (${e::class.simpleName})")
            null
        }
    }

    private val REFUSAL_CODES = setOf(403, 404, 410)
}
