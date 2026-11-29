@file:OptIn(kotlinx.cinterop.ExperimentalForeignApi::class)

package com.music.laya.ios

import com.music.laya.data.innertube.StreamResolver
import com.music.laya.data.TrackLog
import com.music.laya.data.model.SearchResult
import com.music.laya.data.model.Song
import com.music.laya.platform.catalogKtorClient
import com.music.laya.platform.ktorClient
import com.metrolist.innertubex.InnerTube
import com.metrolist.innertubex.models.YouTubeClient
import com.metrolist.innertubex.models.YouTubeLocale
import io.ktor.client.plugins.HttpTimeout
import io.ktor.client.plugins.contentnegotiation.ContentNegotiation
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.URLProtocol
import io.ktor.http.Url
import io.ktor.http.contentType
import io.ktor.http.isSuccess
import io.ktor.serialization.kotlinx.json.json
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull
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
    private const val MAX_RESULTS = 30
    private val videoIdPattern = Regex("[A-Za-z0-9_-]{11}")

    private val catalogHttp = catalogKtorClient {
        install(HttpTimeout) { requestTimeoutMillis = 12_000 }
    }
    private val playerProfile = YouTubeClient.VISIONOS_0_1.copy(useMusicPlayerEndpoint = false)
    val audioHeaders = mapOf(HttpHeaders.UserAgent to playerProfile.userAgent)
    private val visitorLock = Mutex()
    private val playback = InnerTube(ktorClient {
        install(HttpTimeout) { requestTimeoutMillis = 12_000 }
        install(ContentNegotiation) {
            json(Json { ignoreUnknownKeys = true; explicitNulls = false; encodeDefaults = true })
        }
    }).apply {
        val deviceLocale = NSLocale.currentLocale
        locale = YouTubeLocale(gl = deviceLocale.countryCode.orEmpty(), hl = deviceLocale.languageCode)
    }

    data class Audio(val url: String, val length: Long, val kbps: Int)

    private data class Recording(val title: String, val author: String, val channel: String, val seconds: Int)

    suspend fun search(query: String): List<SearchResult> {
        val response = searchResponse(query)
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
        val visitor = visitorLock.withLock {
            playback.visitorData ?: playback.fetchFreshVisitorData()
        } ?: error("YouTube did not start a guest playback session")
        val initial = playerResponse(videoId, visitor)
        val response = if (initial.playability() == "UNPLAYABLE") {
            try {
                withTimeoutOrNull(4_000) { findCurrentRecording(initial, videoId, visitor) } ?: initial
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                TrackLog.w("Laya", "Regular YouTube: current video lookup failed (${failure::class.simpleName})", about = videoId)
                initial
            }
        } else initial
        if (response.playability() != "OK") {
            throw StreamResolver.PermanentlyUnplayableException(
                response.obj("playabilityStatus")?.text("reason")?.take(160)
                    ?: "This video is unavailable on YouTube",
            )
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
            ?: throw StreamResolver.PermanentlyUnplayableException("This video has no available AAC audio stream")
        if (!StreamResolver.probePlaybackUrl(picked.url, videoId, audioHeaders)) {
            throw StreamResolver.PermanentlyUnplayableException("YouTube did not serve a playable audio range")
        }
        return picked
    }

    private suspend fun playerResponse(videoId: String, visitor: String): JsonObject =
        parseResponse(playback.player(playerProfile, videoId, requestVisitorData = visitor))

    /** A catalogued recording may have a new public video ID on the same official channel. */
    private suspend fun findCurrentRecording(original: JsonObject, id: String, visitor: String): JsonObject? {
        val recording = original.recording()?.takeIf { it.author.endsWith(" - Topic") } ?: return null
        val artist = recording.author.removeSuffix(" - Topic")
        val candidates = search("${recording.title} $artist")
            .filterIsInstance<SearchResult.Track>()
            .map { it.song }
            .filter {
                it.videoId != id && it.title.equals(recording.title, ignoreCase = true) &&
                    it.artist.removeSuffix(" - Topic").equals(artist, ignoreCase = true)
            }
            .take(2)
        for (candidate in candidates) {
            val latest = playerResponse(candidate.videoId, visitor)
            if (latest.playability() == "OK" && latest.obj("videoDetails")?.text("videoId") == candidate.videoId &&
                latest.recording() == recording
            ) {
                TrackLog.d("Laya", "Regular YouTube: current public video ID ${candidate.videoId}", about = id)
                return latest
            }
        }
        return null
    }

    private fun JsonObject.recording(): Recording? {
        val details = obj("videoDetails") ?: return null
        val title = details.text("title") ?: return null
        val author = details.text("author") ?: return null
        val channel = details.text("channelId") ?: return null
        val seconds = details.text("lengthSeconds")?.toIntOrNull()?.takeIf { it > 0 } ?: return null
        return Recording(title, author, channel, seconds)
    }

    private fun JsonObject.playability() = obj("playabilityStatus")?.text("status")

    private suspend fun searchResponse(query: String): JsonObject {
        val profile = YouTubeClient.WEB
        val deviceLocale = NSLocale.currentLocale
        val body = buildJsonObject {
            put("context", buildJsonObject {
                put("client", buildJsonObject {
                    put("clientName", profile.clientName)
                    put("clientVersion", profile.clientVersion)
                    put("hl", deviceLocale.languageCode)
                    deviceLocale.countryCode?.let { put("gl", it) }
                })
            })
            put("query", query)
        }
        return parseResponse(catalogHttp.post("$ORIGIN/youtubei/v1/search?prettyPrint=false") {
            contentType(ContentType.Application.Json)
            header("Origin", ORIGIN)
            header("X-YouTube-Client-Name", profile.clientId)
            header("X-YouTube-Client-Version", profile.clientVersion)
            setBody(body.toString())
        })
    }

    private suspend fun parseResponse(response: HttpResponse): JsonObject {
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
