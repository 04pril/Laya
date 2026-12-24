package com.music.laya.data

import com.music.laya.data.innertube.Innertube
import com.music.laya.data.innertube.InnertubeParser
import com.music.laya.data.model.Song
import com.music.laya.data.model.isPersonalUpload
import io.ktor.client.plugins.HttpTimeout
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.parameter
import io.ktor.client.statement.bodyAsText
import com.fleeksoft.ksoup.Ksoup
import com.music.laya.platform.decimalSeparator
import com.music.laya.platform.ioDispatcher
import com.music.laya.platform.ktorClient
import kotlinx.atomicfu.locks.SynchronizedObject
import kotlinx.atomicfu.locks.synchronized
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.*

data class SongInfo(
    val album: String? = null,
    val releaseYear: String? = null,
    val releaseDate: String? = null,
    val views: String? = null,
    val likes: String? = null,
    val comments: String? = null,
    val failed: Boolean = false,
    val genre: String? = null,
    val file: String? = null,
    val online: Boolean = true,
)

enum class SongInfoField { ALBUM, RELEASE_DATE, GENRE, FILE, VIEWS, LIKES, COMMENTS }

fun SongInfo?.rows(song: Song): List<Pair<SongInfoField, String?>> = buildList {
    val info = this@rows
    add(SongInfoField.ALBUM to (info?.album ?: song.albumName))
    add(SongInfoField.RELEASE_DATE to (info?.releaseDate ?: info?.releaseYear))
    info?.genre?.let { add(SongInfoField.GENRE to it) }
    info?.file?.let { add(SongInfoField.FILE to it) }
    if (info?.online != false && !song.isPersonalUpload()) {
        add(SongInfoField.VIEWS to info?.views?.let(::compactCount))
        add(SongInfoField.LIKES to info?.likes)
        add(SongInfoField.COMMENTS to info?.comments)
    }
}

class LocalFileInfo(
    val album: String? = null,
    val date: String? = null,
    val genre: String? = null,
    val codec: String? = null,
    val bitsPerSample: Int? = null,
    val sampleRateHz: Int? = null,
    val bitrateKbps: Int? = null,
    val sizeBytes: Long? = null,
    val texts: List<String> = emptyList(),
)

fun youtubeIdIn(texts: List<String>): String? = texts.firstNotNullOfOrNull { text ->
    YOUTUBE_LINK.find(text)?.groupValues?.get(1)
}

private val YOUTUBE_LINK =
    Regex("""(?:youtube\.com/(?:watch\?(?:[^\s"]*&)?v=|shorts/|embed/)|youtu\.be/)([A-Za-z0-9_-]{11})(?![A-Za-z0-9_-])""")

internal fun LocalFileInfo.fileLine(): String? = listOfNotNull(
    codec,
    bitsPerSample?.takeIf { it > 0 }?.let { "$it-bit" },
    sampleRateHz?.takeIf { it > 0 }?.let { hz -> if (hz % 1000 == 0) "${hz / 1000} kHz" else "${hz / 100 / 10.0} kHz".replace(".", decimalSeparator().toString()) },
    bitrateKbps?.takeIf { it > 0 }?.let { "$it kbps" },
    sizeBytes?.takeIf { it > 0 }?.let { b -> "${b * 10 / 1_048_576 / 10.0} MB".replace(".", decimalSeparator().toString()) },
).takeIf { it.isNotEmpty() }?.joinToString(" · ")

/**
 * YouTube-style short form of a raw count: 950 → "950", 1234 → "1.2K",
 * 100000 → "100K", 2345678 → "2.3M". Truncated rather than rounded, as YouTube
 * does, so 999999 never shows as "1000K". Text that isn't a plain number is
 * returned unchanged.
 */
fun compactCount(raw: String): String {
    val n = raw.toLongOrNull()?.takeIf { it >= 0 } ?: return raw
    val (unit, suffix) = when {
        n >= 1_000_000_000 -> 1_000_000_000L to "B"
        n >= 1_000_000 -> 1_000_000L to "M"
        n >= 1_000 -> 1_000L to "K"
        else -> return n.toString()
    }
    val whole = n / unit
    if (whole >= 10) return "$whole$suffix"
    val tenth = n % unit * 10 / unit
    val separator = decimalSeparator()
    return if (tenth == 0L) "$whole$suffix" else "$whole$separator$tenth$suffix"
}

/** Counts belong to this exact upload, never a search match. */
object SongInfoRepository {
    private val client = ktorClient {
        install(HttpTimeout) { requestTimeoutMillis = 15_000 }
    }

    private const val WARM_AFTER_MS = 30_000L
    private val videoId = Regex("[A-Za-z0-9_-]{11}")
    private val scope = CoroutineScope(SupervisorJob() + ioDispatcher)
    private val lookups = SongInfoLookups(scope, WARM_AFTER_MS, ::fetch)

    var localFiles: (suspend (Song) -> LocalFileInfo?)? = null

    internal fun fetchable(song: Song): Boolean =
        !song.isPersonalUpload() && videoId.matches(song.videoId)

    fun playing(song: Song?) = lookups.playing(song?.takeIf(::fetchable))

    suspend fun load(song: Song): SongInfo {
        val file = local(song)
        if (!fetchable(song)) return file
        val upload = lookups.load(song)
        if (!upload.online || song.isPersonalUpload()) return file
        return upload.copy(
            album = file.album ?: upload.album,
            releaseDate = upload.releaseDate ?: file.releaseDate,
            releaseYear = upload.releaseYear ?: file.releaseYear,
            genre = file.genre,
            file = file.file,
        )
    }

    private suspend fun local(song: Song): SongInfo {
        val file = localFiles?.let { read ->
            try {
                withContext(ioDispatcher) { read(song) }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                null
            }
        }
        // A device file's tags cannot authorize sending a video ID to YouTube.
        val date = file?.date?.trim()
        return SongInfo(
            album = file?.album ?: song.albumName,
            releaseDate = date?.takeIf { Regex("\\d{4}-\\d{2}-\\d{2}").matches(it) },
            releaseYear = date?.let { Regex("(?:19|20)\\d{2}").find(it)?.value },
            genre = file?.genre,
            file = file?.fileLine(),
            online = false,
        )
    }

    private suspend fun fetch(song: Song): SongInfo = withContext(ioDispatcher) {
        if (!fetchable(song)) return@withContext SongInfo(online = false)
        val statistics = async {
            attempt {
                check(!song.isPersonalUpload())
                val response = client.get("https://www.youtube.com/watch") {
                    header("User-Agent", "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36")
                    // Without a consent answer an EU request is redirected to
                    // consent.youtube.com, whose page has no player response.
                    // SOCS=CAI is "reject all": it answers the question and
                    // opts into nothing.
                    header("Cookie", "SOCS=CAI")
                    parameter("v", song.videoId)
                    parameter("hl", Innertube.currentLanguage)
                }
                check(response.status.value == 200)
                SongInfoParser.parse(response.bodyAsText(), song.videoId)
            }
        }
        var album = song.albumName
        var year: String? = null
        val release = attempt {
            check(!song.isPersonalUpload())
            val linked = if (song.albumId == null) {
                YtMusicRepository.trackLinks(song.videoId).getOrThrow()
            } else song
            album = album ?: linked.albumName
            linked.albumId?.let { id ->
                val header = InnertubeParser.parseBrowseHeader(Innertube.browse(id))
                album = album ?: header?.title
                year = header?.subtitle?.split('•')?.map { it.trim() }
                    ?.firstOrNull { it.matches(Regex("(?:19|20)[0-9]{2}")) }
            }
        }
        (statistics.await().getOrNull() ?: SongInfo(failed = true)).copy(
            album = album, releaseYear = year,
        ).let { it.copy(failed = it.failed || release.isFailure) }
    }

    private suspend fun <T> attempt(block: suspend () -> T): Result<T> = try {
        Result.success(block())
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        Result.failure(e)
    }
}

internal class SongInfoLookups(
    private val scope: CoroutineScope,
    private val warmAfterMs: Long,
    private val fetch: suspend (Song) -> SongInfo,
) {
    private companion object {
        const val KEPT = 100
    }

    private class InFlight(val result: Deferred<SongInfo>, var demanded: Boolean)

    private val guard = SynchronizedObject()
    private val cache = LinkedHashMap<String, SongInfo>()
    private val inFlight = HashMap<String, InFlight>()
    private var warming: String? = null
    private var warmJob: Job? = null

    fun playing(song: Song?) {
        val id = song?.videoId
        synchronized(guard) {
            if (id == warming) return
            warmJob?.cancel()
            val previous = warming
            if (previous != null && inFlight[previous]?.demanded == false) {
                inFlight.remove(previous)?.result?.cancel()
            }
            warming = id
            warmJob = if (song == null || id == null || id in cache) null else scope.launch {
                delay(warmAfterMs)
                val context = currentCoroutineContext()
                val pending = synchronized(guard) {
                    context.ensureActive()
                    if (id in cache) null else lookupLocked(song, demanded = false)
                }
                pending?.start()
            }
        }
    }

    suspend fun load(song: Song): SongInfo {
        val id = song.videoId
        val pending = synchronized(guard) {
            cache.remove(id)?.let { info ->
                cache[id] = info
                return info
            }
            lookupLocked(song, demanded = true)
        }
        return pending.await()
    }

    private fun lookupLocked(song: Song, demanded: Boolean): Deferred<SongInfo> {
        val id = song.videoId
        inFlight[id]?.let {
            if (demanded) it.demanded = true
            return it.result
        }
        lateinit var entry: InFlight
        val result = scope.async(start = CoroutineStart.LAZY) {
            var info: SongInfo? = null
            try {
                fetch(song).also { info = it }
            } finally {
                synchronized<Unit>(guard) {
                    if (inFlight[id] === entry) {
                        inFlight.remove(id)
                        info?.let {
                            if (it.online && !it.failed) {
                                cache[id] = it
                                if (cache.size > KEPT) cache.remove(cache.keys.first())
                            }
                            Unit
                        }
                    }
                }
            }
        }
        entry = InFlight(result, demanded)
        inFlight[id] = entry
        return result
    }
}

internal object SongInfoParser {
    fun parse(html: String, videoId: String): SongInfo {
        val scripts = Ksoup.parse(html).select("script").map { it.data() }
        val player = scripts.firstNotNullOfOrNull { extract(it, "ytInitialPlayerResponse") }
            ?: error("Missing player metadata")
        val details = player.obj("videoDetails")
        check(details.str("videoId") == videoId) { "Metadata belongs to another track" }
        val data = scripts.firstNotNullOfOrNull { extract(it, "ytInitialData") }
        // Only the current video's primary renderer: recommendations also carry counts.
        val primary = data?.find("videoPrimaryInfoRenderer")?.firstOrNull()
        val oldLike = primary?.find("toggleButtonRenderer")?.firstOrNull {
            it.obj("defaultIcon").str("iconType") == "LIKE"
        }?.get("defaultText")?.text()
        val newLike = primary?.find("likeButtonViewModel")?.firstOrNull()
            ?.find("buttonViewModel")?.firstOrNull()?.str("title")
        val comments = data?.find("commentsHeaderRenderer")?.firstNotNullOfOrNull {
            it["countText"]?.text()?.withCount()
        }
            ?: data?.find("commentsEntryPointHeaderRenderer")?.firstOrNull()
                ?.get("commentCount")?.text()?.withCount()
            ?: data?.find("engagementPanelSectionListRenderer")?.firstOrNull {
                it.str("targetId") == "engagement-panel-comments-section" ||
                    it.str("panelIdentifier") == "engagement-panel-comments-section"
            }?.find("engagementPanelTitleHeaderRenderer")?.firstOrNull()
                ?.get("contextualInfo")?.text()?.withCount()
        return SongInfo(
            releaseDate = releaseDate(details.str("shortDescription")),
            views = details.str("viewCount")?.takeIf { it.toLongOrNull()?.let { n -> n >= 0 } == true },
            likes = (newLike ?: oldLike)?.withCount(),
            comments = comments,
            failed = data == null,
        )
    }

    /** Catalogue uploads explicitly state this in their description. Upload/publish dates
     * describe the video and must never substitute for a recording's release date. */
    private fun releaseDate(description: String?): String? {
        val date = description?.lineSequence()?.firstNotNullOfOrNull { line ->
            Regex("Released on:\\s*(\\d{4}-\\d{2}-\\d{2})", RegexOption.IGNORE_CASE)
                .matchEntire(line.trim())?.groupValues?.get(1)
        } ?: return null
        val (year, month, day) = date.split('-').map { it.toInt() }
        val days = when (month) {
            2 -> if (year % 4 == 0 && (year % 100 != 0 || year % 400 == 0)) 29 else 28
            4, 6, 9, 11 -> 30
            else -> 31
        }
        return date.takeIf { month in 1..12 && day in 1..days }
    }

    /** Balanced JSON extraction tolerates braces inside titles and trailing script statements. */
    private fun extract(script: String, name: String): JsonObject? {
        val assignment = Regex("(?:var\\s+)?${name}\\s*=\\s*").find(script) ?: return null
        val start = assignment.range.last + 1
        if (script.getOrNull(start) != '{') return null
        var depth = 0
        var quoted = false
        var escaped = false
        for (i in start until script.length) {
            val c = script[i]
            if (quoted) {
                if (escaped) escaped = false
                else if (c == '\\') escaped = true
                else if (c == '"') quoted = false
            } else when (c) {
                '"' -> quoted = true
                '{' -> depth++
                '}' -> if (--depth == 0) return runCatching {
                    Json.parseToJsonElement(script.substring(start, i + 1)) as? JsonObject
                }.getOrNull()
            }
        }
        return null
    }

    private fun JsonObject.obj(key: String) = this[key] as? JsonObject ?: JsonObject(emptyMap())
    private fun JsonObject.str(key: String) = (this[key] as? JsonPrimitive)?.contentOrNull
    private fun String.withCount(): String? = takeIf { it.any(Char::isDigit) }
    private fun JsonElement.text(): String? = (this as? JsonObject)?.let {
        it.str("simpleText") ?: (it["runs"] as? JsonArray)?.joinToString("") { run ->
            (run as? JsonObject)?.str("text").orEmpty()
        }
    }?.takeIf { it.isNotBlank() }
    private fun JsonElement.find(key: String): List<JsonObject> = when (this) {
        is JsonObject -> listOfNotNull(this[key] as? JsonObject) + values.flatMap { it.find(key) }
        is JsonArray -> flatMap { it.find(key) }
        else -> emptyList()
    }
}
