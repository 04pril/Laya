package com.music.laya.download

import io.ktor.util.date.GMTDateParser
import io.ktor.util.date.getTimeMillis
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive

/** A rejected media response, reported before any of its body reaches the destination. */
class DownloadHttpFailure(val status: Int, val retryAfter: String?, label: String = "Download failed") :
    IllegalStateException("$label (HTTP $status)")

/** [request] must release a rejected response before raising [DownloadHttpFailure]. */
suspend fun <T> retryDownloadRequest(request: suspend () -> T): T {
    repeat(2) { attempt ->
        currentCoroutineContext().ensureActive()
        try {
            return request()
        } catch (failure: DownloadHttpFailure) {
            if (failure.status !in TRANSIENT_STATUSES) throw failure
            val wait = retryAfterMillis(failure.retryAfter) ?: (250L shl attempt)
            if (wait > MAX_WAIT_MS) throw failure
            delay(wait)
        }
    }
    currentCoroutineContext().ensureActive()
    return request()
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
