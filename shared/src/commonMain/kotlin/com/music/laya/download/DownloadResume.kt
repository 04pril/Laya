package com.music.laya.download

import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import okio.BufferedSink

/** The body ended before the [total] bytes the file was stated to have. */
class DownloadCutShort(val written: Long, val total: Long) :
    IllegalStateException("Download stopped at ${written}B of $total")

/** An accepted media response. [read] fills the buffer from its body and gives the count, negative at the end. */
class DownloadResponse(
    val status: Int,
    val header: (String) -> String?,
    val read: suspend (ByteArray) -> Int,
)

/**
 * One file into [sink], carried on from the bytes already there when its connection drops, as long as the first
 * response stated the file's length and the next one proves it holds the rest of the same file.
 *
 * [request] sends a GET with the headers it is given and hands over the response; it raises [DownloadHttpFailure] for a
 * refused one.
 */
suspend fun downloadResuming(
    headers: Map<String, String>,
    sink: BufferedSink,
    retries: DownloadRetries,
    progress: (Long, Long) -> Unit,
    request: suspend (headers: Map<String, String>, consume: suspend (DownloadResponse) -> Unit) -> Unit,
) {
    val own = headers.filterKeys { it.lowercase() !in RANGE_HEADERS }
    val buffer = ByteArray(64 * 1024)
    var written = 0L
    var total: Long? = null
    var etag: String? = null
    var lastModified: String? = null
    var writeFailure: Throwable? = null
    while (true) {
        val known = total
        try {
            request(own + resumeHeaders(written, etag)) { response ->
                val end: Long?
                if (written == 0L || known == null) {
                    end = response.fileLength()
                    // An unasked part is worth keeping only when it is the whole file.
                    if (response.status == 206 &&
                        (end == null || resumedDownloadEnd(0, end, 206, response.header("Content-Range")) != end)
                    ) throw DownloadMismatch()
                    total = end
                    etag = response.header("ETag")?.trim()
                    lastModified = if (etag?.startsWith('"') == true) null
                        else response.header("Last-Modified")?.trim()?.takeIf { it.isNotEmpty() }
                } else {
                    val tag = response.header("ETag")?.trim()
                    if (etag != null && tag != null && tag != etag) throw DownloadMismatch()
                    if (lastModified != null && response.header("Last-Modified")?.trim() != lastModified) {
                        throw DownloadMismatch()
                    }
                    end = resumedDownloadEnd(written, known, response.status, response.header("Content-Range"))
                        ?: throw DownloadMismatch()
                }
                while (true) {
                    val count = response.read(buffer)
                    currentCoroutineContext().ensureActive()
                    if (count < 0) break
                    if (end != null && written + count > end) throw DownloadMismatch()
                    try {
                        sink.write(buffer, 0, count)
                        written += count
                        total?.let { progress(written, it) }
                    } catch (e: Throwable) {
                        writeFailure = e
                        throw e
                    }
                }
                total?.let { if (written < it) throw DownloadCutShort(written, it) }
            }
            return
        } catch (failure: Exception) {
            currentCoroutineContext().ensureActive()
            writeFailure?.let { throw it }
            if (written > 0L && failure !is DownloadMismatch) {
                if (written == total) return
                if (total == null) throw failure
            }
            retries.awaitRetry(failure)
        }
    }
}

/** The length of the file, unless it is unknown or counts encoded bytes rather than the ones the body gives. */
private fun DownloadResponse.fileLength(): Long? {
    val encoding = header("Content-Encoding")
    if (encoding != null && !encoding.trim().equals("identity", ignoreCase = true)) return null
    return header("Content-Length")?.trim()?.toLongOrNull()?.takeIf { it > 0 }
}

private fun resumeHeaders(written: Long, etag: String?): Map<String, String> = buildMap {
    if (written == 0L) return@buildMap
    put("Range", "bytes=$written-")
    // If-Range takes only strong tags.
    etag?.takeIf { it.startsWith('"') }?.let { put("If-Range", it) }
}

private val RANGE_HEADERS = setOf("range", "if-range")
