@file:OptIn(kotlinx.cinterop.ExperimentalForeignApi::class)

package com.music.laya.ios

import com.music.laya.data.innertube.StreamResolver
import com.music.laya.data.model.SearchResult
import com.music.laya.data.model.Song
import com.music.laya.platform.catalogKtorClient
import com.music.laya.platform.ktorClient
import io.ktor.client.HttpClient
import io.ktor.client.plugins.HttpTimeout
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.URLProtocol
import io.ktor.http.Url
import io.ktor.http.contentType
import io.ktor.http.isSuccess
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.put
import platform.Foundation.NSLocale
import platform.Foundation.countryCode
import platform.Foundation.currentLocale
import platform.Foundation.languageCode

/** Ordinary YouTube search and public audio playback, independent of the YouTube Music account. */
internal object IosRegularYouTube {
    private const val ORIGIN = "https://www.youtube.com"
    private const val WEB_VERSION = "2.20260708.00.00"
    private const val IOS_VERSION = "21.02.3"
    private const val MAX_RESULTS = 30
    private val videoIdPattern = Regex("[A-Za-z0-9_-]{11}")

    private val catalogHttp = catalogKtorClient {
        install(HttpTimeout) { requestTimeoutMillis = 12_000 }
    }
    private val playbackHttp = ktorClient {
        install(HttpTimeout) { requestTimeoutMillis = 12_000 }
    }

    data class Audio(val url: String, val length: Long, val kbps: Int)

    class AudioUnavailable(reason: String) : Exception(reason)

    suspend fun search(query: String): List<SearchResult> {
        val response = request(catalogHttp, "search", "WEB", WEB_VERSION, 1) { put("query", query) }
        val contents = response["contents"] ?: error("YouTube search did not return results")
        val tracks = linkedMapOf<String, SearchResult>()
        fun collect(element: JsonElement, depth: Int) {
            if (depth > 32 || tracks.size >= MAX_RESULTS) return
            when (element) {
                is JsonObject -> {
                    val video = element.obj("videoRenderer")
                    if (video == null) {
                        element.values.forEach { collect(it, depth + 1) }
                    } else {
                        val id = video.text("videoId")?.takeIf(videoIdPattern::matches) ?: return
                        val title = video.label("title") ?: return
                        val duration = video.label("lengthText") ?: return
                        val thumbnail = video.obj("thumbnail")?.array("thumbnails")?.lastOrNull() as? JsonObject
                        val song = Song(
                            videoId = id,
                            title = title,
                            artist = video.label("ownerText") ?: video.label("shortBylineText").orEmpty(),
                            thumbnailUrl = thumbnail?.text("url")?.takeIf { it.startsWith("https://") },
                            durationText = duration,
                            isRegularYouTube = true,
                        )
                        tracks[id] = SearchResult.Track(song)
                    }
                }
                is JsonArray -> element.forEach { collect(it, depth + 1) }
                else -> Unit
            }
        }
        collect(contents, 0)
        return tracks.values.toList()
    }

    suspend fun resolve(videoId: String, lowQuality: Boolean): Audio {
        require(videoIdPattern.matches(videoId))
        val response = request(playbackHttp, "player", "IOS", IOS_VERSION, 5) { put("videoId", videoId) }
        val status = response.obj("playabilityStatus") ?: error("YouTube did not report playback availability")
        val state = status.text("status")
        if (state != "OK") {
            val reason = status.text("reason")?.take(160) ?: "This video is unavailable on YouTube"
            if (state == "UNPLAYABLE" && response.obj("videoDetails")?.text("videoId") == videoId) {
                throw AudioUnavailable(reason)
            }
            throw StreamResolver.PermanentlyUnplayableException(reason)
        }
        val candidates = response.obj("streamingData")?.array("adaptiveFormats").orEmpty().mapNotNull {
            val format = it as? JsonObject ?: return@mapNotNull null
            val mime = format.text("mimeType") ?: return@mapNotNull null
            if (!mime.startsWith("audio/mp4;") || "mp4a" !in mime) return@mapNotNull null
            val raw = format.text("url") ?: return@mapNotNull null
            val url = runCatching { Url(raw) }.getOrNull() ?: return@mapNotNull null
            if (url.protocol != URLProtocol.HTTPS || !url.host.endsWith(".googlevideo.com")) return@mapNotNull null
            val bitrate = format.text("averageBitrate")?.toIntOrNull() ?: format.text("bitrate")?.toIntOrNull() ?: 0
            val length = format.text("contentLength")?.toLongOrNull() ?: url.parameters["clen"]?.toLongOrNull() ?: -1L
            Audio(raw, length, bitrate / 1_000)
        }
        val picked = (if (lowQuality) candidates.minByOrNull { it.kbps } else candidates.maxByOrNull { it.kbps })
            ?: throw AudioUnavailable("This video has no available AAC audio stream")
        if (!StreamResolver.probePlaybackUrl(picked.url, videoId)) {
            throw AudioUnavailable("the CDN did not serve a playable audio range")
        }
        return picked
    }

    private suspend fun request(
        http: HttpClient,
        action: String,
        client: String,
        version: String,
        clientId: Int,
        payload: kotlinx.serialization.json.JsonObjectBuilder.() -> Unit,
    ): JsonObject {
        val locale = NSLocale.currentLocale
        val body = buildJsonObject {
            put("context", buildJsonObject {
                put("client", buildJsonObject {
                    put("clientName", client)
                    put("clientVersion", version)
                    put("hl", locale.languageCode)
                    locale.countryCode?.let { put("gl", it) }
                    if (client == "IOS") {
                        put("deviceMake", "Apple")
                        put("deviceModel", "iPhone16,2")
                        put("osName", "iPhone")
                        put("osVersion", "18.7.0.22H20")
                        put("platform", "MOBILE")
                    }
                })
            })
            payload()
        }
        val response = http.post("$ORIGIN/youtubei/v1/$action?prettyPrint=false") {
            contentType(ContentType.Application.Json)
            header("Origin", ORIGIN)
            header("X-YouTube-Client-Name", clientId.toString())
            header("X-YouTube-Client-Version", version)
            setBody(body.toString())
        }
        if (!response.status.isSuccess()) error("YouTube request failed (HTTP ${response.status.value})")
        return Json.parseToJsonElement(response.bodyAsText()) as? JsonObject ?: error("Invalid YouTube response")
    }

    private fun JsonObject.obj(key: String) = this[key] as? JsonObject
    private fun JsonObject.array(key: String) = this[key] as? JsonArray
    private fun JsonObject.text(key: String) = (this[key] as? JsonPrimitive)?.contentOrNull
    private fun JsonObject.label(key: String): String? {
        val value = obj(key) ?: return null
        return (value.text("simpleText") ?: value.array("runs").orEmpty().joinToString("") {
            (it as? JsonObject)?.text("text").orEmpty()
        }).trim().takeIf { it.isNotEmpty() }
    }
}
