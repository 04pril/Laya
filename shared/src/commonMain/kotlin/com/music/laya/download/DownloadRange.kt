package com.music.laya.download

/**
 * Whether a response holds the bytes [requested] asked for, out of the same file: [total] is the length the download
 * was started with, where it is known.
 */
fun matchesDownloadRange(requested: String?, status: Int, contentRange: String?, total: Long? = null): Boolean {
    if (requested == null) return true
    val asked = REQUESTED_RANGE.matchEntire(requested.trim())?.groupValues ?: return false
    val start = asked[1].toLongOrNull() ?: return false
    if (status == 200) return start == 0L
    if (status != 206) return false
    val returned = contentRange?.trim()?.let(RESPONSE_RANGE::matchEntire)?.groupValues ?: return false
    val end = returned[2].toLongOrNull() ?: return false
    val lastAsked = asked[2].toLongOrNull() ?: Long.MAX_VALUE
    if (returned[1].toLongOrNull() != start || end !in start..lastAsked) return false
    val stated = returned[3].toLongOrNull() ?: return true
    return end < stated && (total == null || stated == total)
}

/**
 * Where the body of a resumed download ends (exclusive), or null unless the response is a 206 for the bytes from
 * [start] of a file stated to be [total] long. Stricter than [matchesDownloadRange], since these bytes are joined to
 * ones from an earlier connection.
 */
fun resumedDownloadEnd(start: Long, total: Long, status: Int, contentRange: String?): Long? {
    if (status != 206 || !matchesDownloadRange("bytes=$start-", status, contentRange, total)) return null
    val (_, last, stated) = RESPONSE_RANGE.matchEntire(contentRange.orEmpty().trim())?.destructured ?: return null
    return if (stated.toLongOrNull() == total) last.toLong() + 1 else null
}

private val REQUESTED_RANGE = Regex("""bytes=(\d+)-(\d*)""", RegexOption.IGNORE_CASE)
private val RESPONSE_RANGE = Regex("""bytes (\d+)-(\d+)/(\d+|\*)""", RegexOption.IGNORE_CASE)

fun hasHlsByteRanges(playlist: String): Boolean = playlist.lineSequence().any {
    val line = it.trimStart()
    line.startsWith("#EXT-X-BYTERANGE:") || (line.startsWith("#EXT-X-MAP:") && "BYTERANGE=" in line)
}
