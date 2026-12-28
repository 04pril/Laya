package com.music.laya.download

import com.music.laya.data.TrackLog
import io.ktor.util.date.GMTDateParser
import io.ktor.util.date.getTimeMillis
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive

/** A rejected media response, reported before any of its body reaches the destination. */
class DownloadHttpFailure(val status: Int, val retryAfter: String?, label: String = "Download failed") :
    IllegalStateException("$label (HTTP $status)")

/** A response that doesn't hold the bytes that were asked for. Never retried. */
class DownloadMismatch : IllegalStateException("Download response did not match the requested bytes")

/** A retry was due, but the network in hand no longer allows downloads. */
class DownloadNetworkRefused : IllegalStateException("Download is waiting for a network that allows it")

/** [request] must release a rejected response before raising [DownloadHttpFailure]. */
suspend fun <T> retryDownloadRequest(request: suspend () -> T): T {
    repeat(MAX_REFUSALS) { attempt ->
        currentCoroutineContext().ensureActive()
        try {
            return request()
        } catch (failure: DownloadHttpFailure) {
            delay(failure.retryWait(attempt) ?: throw failure)
        }
    }
    currentCoroutineContext().ensureActive()
    return request()
}

/**
 * The retries one file or segment may spend: three in all, dropped connections and refusals (429/5xx) together, and no
 * more of them on refusals than [retryDownloadRequest] allows. For one request at a time.
 */
class DownloadRetries(
    private val sleep: suspend (Long) -> Unit = { delay(it) },
    private val networkAllows: () -> Boolean,
) {
    private var drops = 0
    private var refusals = 0

    val retrying: Boolean get() = drops + refusals > 0

    /** A file fetched in ranges got one of them: refusals count per range, drops for the whole file. */
    fun rangeArrived() {
        refusals = 0
    }

    /** [request] must not have written to the destination when it fails; a failed write belongs outside it. */
    suspend fun <T> attempt(request: suspend () -> T): T {
        while (true) {
            try {
                return request()
            } catch (failure: Exception) {
                awaitRetry(failure)
            }
        }
    }

    /** Returns when the request that ended in [failure] may be sent again; throws when it may not. */
    suspend fun awaitRetry(failure: Exception) {
        // The transport can report our own cancellation as an ordinary failure.
        currentCoroutineContext().ensureActive()
        if (failure is CancellationException || failure is DownloadMismatch || failure is DownloadNetworkRefused ||
            drops + refusals >= MAX_RETRIES
        ) throw failure
        val wait = if (failure is DownloadHttpFailure) {
            if (refusals >= MAX_REFUSALS) throw failure
            (failure.retryWait(refusals) ?: throw failure).also { refusals++ }
        } else {
            DROP_WAIT_MS shl drops++
        }
        // Transport messages may carry a signed URL.
        val reason = if (failure is DownloadHttpFailure) "HTTP ${failure.status}" else failure::class.simpleName
        TrackLog.w("Laya", "download interrupted ($reason); retry ${drops + refusals}/$MAX_RETRIES")
        sleep(wait)
        if (!networkAllows()) throw DownloadNetworkRefused()
    }
}

/** How long to wait before asking again after [earlier] other refusals, or null when asking again is no use. */
private fun DownloadHttpFailure.retryWait(earlier: Int): Long? {
    if (status !in TRANSIENT_STATUSES) return null
    return (retryAfterMillis(retryAfter) ?: (250L shl earlier)).takeIf { it <= MAX_WAIT_MS }
}

private fun retryAfterMillis(header: String?): Long? {
    val value = header?.trim()?.takeIf { it.isNotEmpty() } ?: return null
    if (value.all { it in '0'..'9' }) {
        val seconds = value.trimStart('0').ifEmpty { "0" }.toLongOrNull() ?: return Long.MAX_VALUE
        return if (seconds > MAX_WAIT_MS / 1_000) Long.MAX_VALUE else seconds * 1_000
    }
    return runCatching {
        (HTTP_DATE.parse(value).timestamp - getTimeMillis()).coerceAtLeast(0)
    }.getOrNull()
}

private val HTTP_DATE = GMTDateParser("***, dd MMM YYYY hh:mm:ss zzz")
private val TRANSIENT_STATUSES = setOf(429, 500, 502, 503, 504)
private const val MAX_WAIT_MS = 2_000L
private const val MAX_REFUSALS = 2
private const val MAX_RETRIES = 3

/** Doubled per drop: a move from Wi-Fi to cellular is reported a moment after it breaks the connection. */
private const val DROP_WAIT_MS = 500L
