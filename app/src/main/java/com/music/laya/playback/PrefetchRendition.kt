package com.music.laya.playback

internal fun substituteCacheKey(videoId: String, mixSuffix: String): String = "$videoId#alt$mixSuffix"

internal data class PrefetchRendition(
    val cacheKey: String,
    val url: String,
    val headers: Map<String, String>,
    val contentLength: Long?,
) {
    companion object {
        fun select(
            videoId: String,
            mixSuffix: String,
            url: String,
            headers: Map<String, String>,
            substituted: Boolean,
            parseLength: (String) -> Long?,
            cachedYouTubeLength: (String) -> Long?,
        ): PrefetchRendition = PrefetchRendition(
            cacheKey = if (substituted) substituteCacheKey(videoId, mixSuffix) else videoId,
            url = url,
            headers = headers,
            contentLength = (parseLength(url) ?: if (substituted) null else cachedYouTubeLength(videoId))
                ?.takeIf { it > 0 },
        )
    }
}
