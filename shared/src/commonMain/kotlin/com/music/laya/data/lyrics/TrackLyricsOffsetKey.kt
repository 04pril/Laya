package com.music.laya.data.lyrics

import com.music.laya.data.model.Song
import okio.ByteString.Companion.encodeUtf8

/** Offset source tag for lyrics read from the audio file itself, whose provider is unknown. */
const val EMBEDDED_LYRICS_OFFSET_SOURCE = "EMBEDDED"

/** Identifies the recording and the provider's original timeline, independently of translations. */
fun trackLyricsOffsetKey(song: Song, source: LyricsSource?, lines: List<LyricLine>?): String? =
    trackLyricsOffsetKeyForTag(song, source?.name, lines)

fun trackLyricsOffsetKeyForTag(song: Song, sourceTag: String?, lines: List<LyricLine>?): String? {
    if (sourceTag.isNullOrBlank() || lines.isNullOrEmpty() || lines.none { it.timeMs > 0 && !it.isGap }) return null
    return buildString {
        append(song.videoId.length).append(':').append(song.videoId)
        append(':').append(song.isVideo).append(':').append(sourceTag)
        for (line in lines) {
            append(':').append(line.timeMs).append(':').append(line.text.length).append(':').append(line.text)
            for (word in line.words) append(':').append(word.startMs).append(':').append(word.endMs)
        }
    }.encodeUtf8().sha256().hex()
}
