package com.music.laya.data.lyrics

import com.music.laya.data.model.Song
import kotlinx.atomicfu.locks.SynchronizedObject
import kotlinx.atomicfu.locks.synchronized
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.serialization.Serializable
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.Json
import okio.ByteString.Companion.encodeUtf8
import okio.FileSystem
import okio.Path

/** The lyrics a downloaded track plays offline with, exactly as they were shown when it was saved. */
data class SavedTrackLyrics(
    val videoId: String,
    val isVideo: Boolean,
    val source: LyricsSource?,
    val lines: List<LyricLine>,
    val alsongId: String? = null,
    val offsetKey: String? = null,
)

data class SavedLyricsStatus(
    val isDownloaded: Boolean = false,
    val hasSavedLyrics: Boolean = false,
    val savedSource: LyricsSource? = null,
    val savedAlsongId: String? = null,
    val showingEmbeddedFallback: Boolean = false,
    val savedOffsetKey: String? = null,
    val savedContentHash: String? = null,
)

/** Deterministic content hash of persisted lyric fields (omitting display-only [LyricLine.timingSource]). */
fun lyricsContentHash(lines: List<LyricLine>): String =
    DownloadedLyricsStore.contentHash(lines)

/** App-managed lyrics snapshots for downloaded tracks, one JSON file per track. */
object DownloadedLyricsStore {
    private const val MAX_BYTES = 512L * 1024
    private val lock = SynchronizedObject()
    private val json = Json { ignoreUnknownKeys = true }
    private val lineListSerializer = ListSerializer(LineDto.serializer())
    private var dir: Path? = null
    private var fs: FileSystem = FileSystem.SYSTEM

    private val _version = MutableStateFlow(0)

    /** Bumped on every saved or removed snapshot. */
    val version: StateFlow<Int> = _version.asStateFlow()

    internal fun contentHash(lines: List<LyricLine>): String =
        json.encodeToString(lineListSerializer, lines.map { it.toDto() }).encodeUtf8().sha256().hex()

    fun init(directory: Path, fileSystem: FileSystem = FileSystem.SYSTEM) {
        synchronized(lock) {
            runCatching { fileSystem.createDirectories(directory) }
            dir = directory
            fs = fileSystem
        }
    }

    fun snapshotFor(
        videoId: String,
        isVideo: Boolean,
        source: LyricsSource,
        lines: List<LyricLine>,
        alsongId: String? = null,
    ): SavedTrackLyrics = SavedTrackLyrics(
        videoId = videoId,
        isVideo = isVideo,
        source = source,
        lines = lines,
        alsongId = alsongId,
        offsetKey = trackLyricsOffsetKey(Song(videoId, "", "", null, isVideo = isVideo), source, lines),
    )

    fun save(snapshot: SavedTrackLyrics, allowWrite: () -> Boolean = { true }, overwrite: Boolean = true): Boolean {
        if (snapshot.videoId.isBlank() || snapshot.lines.none { it.text.isNotBlank() }) return false
        val bytes = runCatching { json.encodeToString(SnapshotDto.serializer(), snapshot.toDto()).encodeUtf8() }
            .getOrNull() ?: return false
        if (bytes.size > MAX_BYTES) return false
        val saved = synchronized(lock) {
            if (!allowWrite()) return false
            val directory = dir ?: return false
            val target = directory / fileName(snapshot.videoId)
            if (!overwrite && fs.exists(target)) return false
            val tmp = directory / "${fileName(snapshot.videoId)}.tmp"
            runCatching {
                fs.createDirectories(directory)
                fs.write(tmp) { write(bytes) }
                fs.atomicMove(tmp, target)
            }.onFailure { runCatching { fs.delete(tmp, mustExist = false) } }.isSuccess
        }
        if (saved) _version.update { it + 1 }
        return saved
    }

    fun load(videoId: String): SavedTrackLyrics? {
        if (videoId.isBlank()) return null
        val text = synchronized(lock) {
            val directory = dir ?: return null
            val file = directory / fileName(videoId)
            runCatching {
                val metadata = fs.metadataOrNull(file) ?: return null
                if ((metadata.size ?: 0L) > MAX_BYTES) return null
                fs.read(file) { readUtf8() }
            }.getOrNull()
        } ?: return null
        val dto = runCatching { json.decodeFromString(SnapshotDto.serializer(), text) }.getOrNull() ?: return null
        val lines = dto.lines.map { it.toLine() }
        if (lines.none { it.text.isNotBlank() }) return null
        return SavedTrackLyrics(
            videoId = dto.videoId,
            isVideo = dto.isVideo,
            source = LyricsSource.entries.firstOrNull { it.name == dto.sourceName },
            lines = lines,
            alsongId = dto.alsongId,
            offsetKey = dto.offsetKey,
        )
    }

    fun delete(videoId: String) {
        if (videoId.isBlank()) return
        val deleted = synchronized(lock) {
            val directory = dir ?: return
            val file = directory / fileName(videoId)
            runCatching {
                val existed = fs.exists(file)
                fs.delete(file, mustExist = false)
                existed
            }.getOrDefault(false)
        }
        if (deleted) _version.update { it + 1 }
    }

    private fun fileName(videoId: String) = "${videoId.encodeUtf8().sha256().hex()}.json"
}

@Serializable
private data class SnapshotDto(
    val schemaVersion: Int = 1,
    val videoId: String,
    val isVideo: Boolean = false,
    val sourceName: String? = null,
    val alsongId: String? = null,
    val offsetKey: String? = null,
    val lines: List<LineDto> = emptyList(),
)

@Serializable
private data class LineDto(
    val timeMs: Long,
    val text: String,
    val words: List<WordDto> = emptyList(),
    val sungUntilMs: Long? = null,
    val background: BackgroundDto? = null,
    val alignment: LyricAlignment = LyricAlignment.Start,
    val annotations: List<String> = emptyList(),
)

/** A [LineDto] without its own background, since background vocals never nest. */
@Serializable
private data class BackgroundDto(
    val timeMs: Long,
    val text: String,
    val words: List<WordDto> = emptyList(),
    val sungUntilMs: Long? = null,
    val alignment: LyricAlignment = LyricAlignment.Start,
    val annotations: List<String> = emptyList(),
)

@Serializable
private data class WordDto(
    val startMs: Long,
    val endMs: Long,
    val text: String,
    val syllables: List<SyllableDto> = emptyList(),
)

@Serializable
private data class SyllableDto(val startMs: Long, val endMs: Long, val startChar: Int, val endChar: Int)

private fun SavedTrackLyrics.toDto() = SnapshotDto(
    videoId = videoId,
    isVideo = isVideo,
    sourceName = source?.name,
    alsongId = alsongId,
    offsetKey = offsetKey,
    lines = lines.map { it.toDto() },
)

private fun LyricLine.toDto() = LineDto(
    timeMs = timeMs,
    text = text,
    words = words.map { it.toDto() },
    sungUntilMs = sungUntilMs,
    background = background?.let {
        BackgroundDto(it.timeMs, it.text, it.words.map { word -> word.toDto() }, it.sungUntilMs, it.alignment, it.annotations)
    },
    alignment = alignment,
    annotations = annotations,
)

private fun LineDto.toLine() = LyricLine(
    timeMs = timeMs,
    text = text,
    words = words.map { it.toWord() },
    sungUntilMs = sungUntilMs,
    background = background?.let {
        LyricLine(
            timeMs = it.timeMs,
            text = it.text,
            words = it.words.map { word -> word.toWord() },
            sungUntilMs = it.sungUntilMs,
            alignment = it.alignment,
            annotations = it.annotations,
        )
    },
    alignment = alignment,
    annotations = annotations,
)

private fun LyricWord.toDto() = WordDto(startMs, endMs, text, syllables.map { SyllableDto(it.startMs, it.endMs, it.startChar, it.endChar) })

private fun WordDto.toWord() = LyricWord(startMs, endMs, text, syllables.map { LyricSyllable(it.startMs, it.endMs, it.startChar, it.endChar) })
