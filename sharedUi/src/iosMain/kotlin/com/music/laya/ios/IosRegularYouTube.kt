@file:OptIn(kotlinx.cinterop.ExperimentalForeignApi::class)

package com.music.laya.ios

import com.music.laya.data.innertube.StreamResolver
import com.music.laya.data.TrackLog
import com.music.laya.data.model.SearchResult
import com.music.laya.data.model.Song
import com.music.laya.data.sources.TrackMatcher
import com.music.laya.platform.currentTimeMillis
import com.music.laya.platform.normalizeNfkc
import com.music.laya.platform.observedIosHttpClient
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
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update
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
import kotlin.concurrent.Volatile
import platform.Foundation.NSLocale
import platform.Foundation.countryCode
import platform.Foundation.currentLocale
import platform.Foundation.languageCode

/** Ordinary YouTube search and public audio playback, independent of the YouTube Music account. */
internal object IosRegularYouTube {
    private const val ORIGIN = "https://www.youtube.com"
    private const val MAX_RESULTS = 30
    private const val MAX_RECORDING_CANDIDATES = 3
    private const val MAX_PREPARED_AUDIO = 32
    private const val PREPARED_AUDIO_SECONDS = 5 * 60L
    private const val UNKNOWN_EXPIRY_SECONDS = 60L
    private const val EXPIRY_MARGIN_SECONDS = 30L
    private val videoIdPattern = Regex("[A-Za-z0-9_-]{11}")

    @Volatile private var lastSearchRoute: String? = null
    private val catalogHttp = observedIosHttpClient(catalog = true, onRoute = { path, route ->
        if (path == "/youtubei/v1/search") {
            lastSearchRoute = route
            TrackLog.d("Laya", "Regular YouTube route: catalog search network=$route")
        }
    }) {
        install(HttpTimeout) { requestTimeoutMillis = 12_000 }
    }
    private val playerProfile = YouTubeClient.VISIONOS_0_1.copy(useMusicPlayerEndpoint = false)
    private val visitorLock = Mutex()
    private val playback = InnerTube(observedIosHttpClient(catalog = false, onRoute = { path, route ->
        val operation = when (path) {
            "/youtubei/v1/player" -> "player URL"
            "/youtubei/v1/search" -> "current video lookup"
            "/youtubei/v1/browse" -> "official channel lookup"
            "/sw.js_data" -> "guest session"
            else -> null
        }
        if (operation != null) TrackLog.d("Laya", "Regular YouTube route: $operation network=$route")
    }) {
        install(HttpTimeout) { requestTimeoutMillis = 12_000 }
        install(ContentNegotiation) {
            json(Json { ignoreUnknownKeys = true; explicitNulls = false; encodeDefaults = true })
        }
    }).apply {
        val deviceLocale = NSLocale.currentLocale
        locale = YouTubeLocale(gl = deviceLocale.countryCode.orEmpty(), hl = deviceLocale.languageCode)
    }

    data class Audio(
        val url: String, val length: Long, val kbps: Int, val mime: String, val profile: YouTubeClient,
    ) {
        val headers get() = mapOf(HttpHeaders.UserAgent to profile.userAgent)
    }

    private data class Resolved(val videoId: String, val audio: Audio)

    private data class Prepared(
        val resolved: Resolved,
        val lowQuality: Boolean,
        val reusableUntil: Long,
    )

    // Queue preloads and manual starts use the same cache. Update atomically so a failure on an
    // older URL does not invalidate a replacement already prepared for the same song.
    private val prepared = MutableStateFlow<Map<String, Prepared>>(emptyMap())

    fun discardAudio(songId: String, url: String) {
        prepared.update { entries ->
            val entry = entries[songId]?.takeIf { it.resolved.audio.url == url }
            if (entry == null) entries else entries + (songId to entry.copy(reusableUntil = 0))
        }
    }

    private fun rememberAudio(songId: String, resolved: Resolved, lowQuality: Boolean) {
        val now = currentTimeMillis() / 1_000
        val expiry = Url(resolved.audio.url).parameters["expire"]?.toLongOrNull()
            ?.takeIf { it > EXPIRY_MARGIN_SECONDS }
        val reusableUntil = if (expiry == null) now + UNKNOWN_EXPIRY_SECONDS
            else minOf(now + PREPARED_AUDIO_SECONDS, expiry - EXPIRY_MARGIN_SECONDS)
        val entry = Prepared(resolved, lowQuality, reusableUntil)
        prepared.update { entries ->
            val updated = (entries - songId) + (songId to entry)
            if (updated.size > MAX_PREPARED_AUDIO) updated - updated.keys.first() else updated
        }
    }

    private data class Recording(val title: String, val author: String, val channel: String, val seconds: Int) {
        fun isSameRelease(other: Recording, expectedTitle: Set<String>): Boolean =
            channel == other.channel && author == other.author && seconds == other.seconds &&
                titleAliases(other.title) == expectedTitle
    }

    // The same official title can list the Korean and English names in either order, with either name repeated.
    // Retain every distinct part, including edition marks such as "(Inst.)".
    private fun titleParts(title: String): List<String> =
        normalizeNfkc(title).split('(', ')', '[', ']').map { it.trim() }.filter { it.isNotEmpty() }

    private fun titleAliases(title: String): Set<String> =
        titleParts(title).map { it.lowercase() }.toSet()

    suspend fun search(query: String): List<SearchResult> = searchRows(searchResponse(query))

    private fun searchRows(response: JsonObject): List<SearchResult> {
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

    suspend fun resolve(song: Song, lowQuality: Boolean): Audio {
        if (song.isRegularYouTube) {
            lastSearchRoute?.let { TrackLog.d("Laya", "Regular YouTube route: last catalog search network=$it", about = song.videoId) }
        }
        val previous = prepared.value[song.videoId]
        if (previous != null && previous.lowQuality == lowQuality &&
            currentTimeMillis() / 1_000 < previous.reusableUntil
        ) {
            TrackLog.d("Laya", "Regular YouTube: reused prepared audio for ${previous.resolved.videoId}", about = song.videoId)
            return previous.resolved.audio
        }

        val visitor = visitorLock.withLock {
            playback.visitorData ?: playback.fetchFreshVisitorData()
        } ?: error("YouTube did not start a guest playback session")
        val resolved = resolveFresh(song, lowQuality, visitor, previous)
        rememberAudio(song.videoId, resolved, lowQuality)
        return resolved.audio
    }

    private suspend fun resolveFresh(song: Song, lowQuality: Boolean, visitor: String, previous: Prepared?): Resolved {
        // An ordinary ID already goes straight to its player. Only the previously matched ID or
        // progressive format needs a shortcut here to avoid running the discovery path again.
        val remembered = previous?.resolved
        val rememberedProgressiveId = remembered?.takeIf { it.audio.mime == "video/mp4" }?.videoId
        if (remembered != null && (remembered.videoId != song.videoId || rememberedProgressiveId != null)) {
            val id = remembered.videoId
            val audio = if (rememberedProgressiveId != null) {
                progressiveAudio(id, visitor)
            } else {
                val response = playerResponse(id, visitor)
                if (response.playability() == "OK" && response.obj("videoDetails")?.text("videoId") == id) {
                    pickAdaptiveAudio(response, lowQuality)
                } else null
            }
            if (audio != null && probeAudio(audio, song.videoId)) {
                TrackLog.d("Laya", "Regular YouTube: refreshed audio for saved video ID $id", about = song.videoId)
                return Resolved(id, audio)
            }
            TrackLog.d("Laya", "Regular YouTube: saved video ID $id could not be refreshed", about = song.videoId)
            prepared.update { entries -> if (entries[song.videoId] === previous) entries - song.videoId else entries }
        }

        val videoId = song.videoId.takeIf(videoIdPattern::matches) ?: matchVideo(song)
            ?: throw StreamResolver.PermanentlyUnplayableException("This track has no verified match on YouTube")
        val initial = playerResponse(videoId, visitor)
        val state = initial.playability()
        if (state != "OK") TrackLog.d("Laya", "Regular YouTube: player status=${state ?: "missing"}", about = videoId)
        val response = if (state == "UNPLAYABLE") {
            try {
                val replacement = withTimeoutOrNull(4_000) { findCurrentRecording(initial, videoId, visitor, song.albumName) }
                if (replacement == null) TrackLog.d("Laya", "Regular YouTube: no verified current video", about = videoId)
                replacement ?: initial
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                TrackLog.w("Laya", "Regular YouTube: current video lookup failed (${failure::class.simpleName})", about = videoId)
                initial
            }
        } else initial
        val selectedId = if (response === initial) videoId
            else response.obj("videoDetails")?.text("videoId") ?: videoId
        val picked = if (response.playability() == "OK") {
            pickAdaptiveAudio(response, lowQuality)
                ?: throw StreamResolver.PermanentlyUnplayableException("This video has no available AAC audio stream")
        } else {
            val progressive = if (state == "UNPLAYABLE" && videoId != rememberedProgressiveId &&
                initial.recording()?.author?.endsWith(" - Topic") == true
            ) {
                withTimeoutOrNull(4_000) { progressiveAudio(videoId, visitor) }
            } else null
            progressive ?: throw StreamResolver.PermanentlyUnplayableException(
                response.obj("playabilityStatus")?.text("reason")?.take(160)
                    ?: "This video is unavailable on YouTube",
            )
        }
        if (!probeAudio(picked, song.videoId)) {
            throw StreamResolver.PermanentlyUnplayableException("YouTube did not serve a playable audio range")
        }
        return Resolved(selectedId, picked)
    }

    private fun pickAdaptiveAudio(response: JsonObject, lowQuality: Boolean): Audio? {
        val formats = response.obj("streamingData")?.array("adaptiveFormats").orEmpty()
            .mapNotNull { it as? JsonObject }
            .mapNotNull { readAudio(it, "audio/mp4", playerProfile) }
        return if (lowQuality) formats.minByOrNull { it.kbps } else formats.maxByOrNull { it.kbps }
    }

    private suspend fun probeAudio(audio: Audio, songId: String): Boolean =
        StreamResolver.probePlaybackUrl(audio.url, songId, audio.headers, allowProgressiveMp4 = audio.mime == "video/mp4")

    private suspend fun matchVideo(song: Song): String? {
        val target = TrackMatcher.targetOf(song)
        if (target.artist.isBlank()) return null
        val query = TrackMatcher.queries(target).firstOrNull() ?: return null
        val candidates = search(query).filterIsInstance<SearchResult.Track>().map { it.song }
        val match = TrackMatcher.best(candidates, target) ?: return null
        TrackLog.d("Laya", "Regular YouTube: matched catalog track to ${match.videoId}", about = song.videoId)
        return match.videoId
    }

    private fun readAudio(format: JsonObject, mime: String, profile: YouTubeClient): Audio? {
        val declared = format.text("mimeType") ?: return null
        if (declared.substringBefore(';') != mime || "mp4a" !in declared) return null
        val raw = format.text("url") ?: return null
        val url = runCatching { Url(raw) }.getOrNull() ?: return null
        if (url.protocol != URLProtocol.HTTPS || !url.host.endsWith(".googlevideo.com")) return null
        val bitrate = if (mime == "audio/mp4") {
            format.text("averageBitrate")?.toIntOrNull() ?: format.text("bitrate")?.toIntOrNull() ?: 0
        } else 0 // The MP4's advertised bitrate includes video.
        val length = format.text("contentLength")?.toLongOrNull() ?: url.parameters["clen"]?.toLongOrNull() ?: -1L
        return Audio(raw, length, bitrate / 1_000, mime, profile)
    }

    private suspend fun progressiveAudio(videoId: String, visitor: String): Audio? {
        val profile = YouTubeClient.IOS_PRODUCER
        TrackLog.d("Laya", "Regular YouTube: trying the same video as progressive MP4", about = videoId)
        val response = playerResponse(videoId, visitor, profile)
        if (response.playability() != "OK" || response.obj("videoDetails")?.text("videoId") != videoId) return null
        return response.obj("streamingData")?.array("formats").orEmpty()
            .mapNotNull { it as? JsonObject }
            .firstOrNull { it.text("itag") == "18" }
            ?.let { readAudio(it, "video/mp4", profile) }
    }

    private suspend fun playerResponse(
        videoId: String, visitor: String, profile: YouTubeClient = playerProfile,
    ): JsonObject = parseResponse(playback.player(profile, videoId, requestVisitorData = visitor))

    /** A catalogued recording may have a new public video ID on the same official channel. */
    private suspend fun findCurrentRecording(
        original: JsonObject, id: String, visitor: String, albumName: String?,
    ): JsonObject? {
        val recording = original.recording()?.takeIf { it.author.endsWith(" - Topic") }
        if (recording == null) {
            TrackLog.d("Laya", "Regular YouTube: missing official recording metadata for current video lookup", about = id)
            return null
        }
        val artist = recording.author.removeSuffix(" - Topic")
        val title = normalizeNfkc(recording.title)
        val aliases = titleAliases(title)
        if (aliases.isEmpty()) return null
        val checked = mutableSetOf(id)
        suspend fun verify(candidates: Sequence<String>): JsonObject? {
            for (candidate in candidates.filter { checked.add(it) }.take(MAX_RECORDING_CANDIDATES)) {
                val latest = playerResponse(candidate, visitor)
                val details = latest.recording()
                if (latest.playability() == "OK" && latest.obj("videoDetails")?.text("videoId") == candidate &&
                    details != null && recording.isSameRelease(details, aliases)
                ) {
                    TrackLog.d("Laya", "Regular YouTube: current public video ID $candidate", about = id)
                    return latest
                }
                TrackLog.d("Laya", "Regular YouTube: rejected current video candidate status=${latest.playability() ?: "missing"}", about = id)
            }
            return null
        }
        // Use the same guest session that will play the resulting ID.
        val queries = (listOf("$title $artist") + titleParts(title).map { "$it $artist" } +
            "$title ${recording.author}").distinct().take(4)
        for (query in queries) {
            val results = parseResponse(playback.search(YouTubeClient.WEB, query = query, setLogin = false))
            val candidates = searchRows(results).filterIsInstance<SearchResult.Track>()
                .map { it.song }
                .filter { it.videoId !in checked && titleAliases(it.title) == aliases }
                .sortedByDescending { it.artist.removeSuffix(" - Topic").equals(artist, ignoreCase = true) }
            TrackLog.d("Laya", "Regular YouTube: direct current video lookup, ${candidates.size} title matches", about = id)
            verify(candidates.asSequence().map { it.videoId })?.let { return it }
        }
        // Some Topic audio uploads are listed in an artist's official release card only.
        val channel = parseResponse(playback.browse(YouTubeClient.WEB, browseId = recording.channel))
        val releaseTitles = setOf(aliases) + listOfNotNull(albumName?.let(::titleAliases)?.takeIf { it.isNotEmpty() })
        val previews = channel["contents"]?.let { youtubeReleasePreviews(it, releaseTitles) } ?: return null
        return verify(previews)
    }

    private fun youtubeReleasePreviews(
        node: JsonElement, titles: Set<Set<String>>, depth: Int = 0,
    ): Sequence<String> = sequence {
        if (depth > 32) return@sequence
        when (node) {
            is JsonObject -> {
                val card = node.obj("lockupViewModel")
                if (card == null) {
                    for (child in node.values) yieldAll(youtubeReleasePreviews(child, titles, depth + 1))
                } else if (card.text("contentType") == "LOCKUP_CONTENT_TYPE_ALBUM") {
                    val title = card.obj("metadata")?.obj("lockupMetadataViewModel")?.obj("title")?.text("content")
                    if (title != null && titleAliases(title) in titles) {
                        val inline = card.obj("itemPlayback")?.obj("inlinePlayerData")
                        for (action in listOf("onVisible", "onSelect")) {
                            val id = inline?.obj(action)?.obj("innertubeCommand")?.obj("watchEndpoint")?.text("videoId")
                            if (id != null && videoIdPattern.matches(id)) yield(id)
                        }
                    }
                }
            }
            is JsonArray -> for (child in node) yieldAll(youtubeReleasePreviews(child, titles, depth + 1))
            else -> Unit
        }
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
