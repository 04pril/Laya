package com.music.laya.ui.player

import androidx.compose.runtime.Composable
import androidx.compose.runtime.State
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.music.laya.data.lyrics.EMBEDDED_LYRICS_OFFSET_SOURCE
import com.music.laya.data.lyrics.LyricLine
import com.music.laya.data.lyrics.LyricsSource
import com.music.laya.data.lyrics.trackLyricsOffsetKey
import com.music.laya.data.lyrics.trackLyricsOffsetKeyForTag
import com.music.laya.data.model.Song
import com.music.laya.data.settings.AppSettings
import com.music.laya.data.settings.IosCustomization

internal fun resolveTrackLyricsOffsetKey(
    song: Song,
    source: LyricsSource?,
    lines: List<LyricLine>?,
    savedOffsetKey: String? = null,
    embeddedFallback: Boolean = false,
    installed: Boolean = IosCustomization.installed,
): String? {
    if (!installed) return null
    if (lines.isNullOrEmpty() || lines.none { it.timeMs > 0 && !it.isGap }) return null
    return when {
        !savedOffsetKey.isNullOrBlank() -> savedOffsetKey
        source != null -> trackLyricsOffsetKey(song, source, lines)
        embeddedFallback -> trackLyricsOffsetKeyForTag(song, EMBEDDED_LYRICS_OFFSET_SOURCE, lines)
        else -> null
    }
}

@Composable
internal fun rememberTrackLyricsOffsetKey(
    song: Song,
    source: LyricsSource?,
    lines: List<LyricLine>?,
    savedOffsetKey: String? = null,
    embeddedFallback: Boolean = false,
): String? = remember(song.videoId, song.isVideo, source, lines, savedOffsetKey, embeddedFallback) {
    resolveTrackLyricsOffsetKey(song, source, lines, savedOffsetKey, embeddedFallback)
}

@Composable
internal fun trackLyricsOffset(key: String?): Int? {
    if (key == null) return null
    val revision by AppSettings.trackLyricsOffsetRevision.collectAsStateWithLifecycle()
    return remember(key, revision) { AppSettings.trackLyricsOffsetMs(key) }
}

@Composable
internal fun effectiveLyricsOffset(key: String?): State<Int> {
    val global by PlayerSettings.lyricsOffsetMs.collectAsStateWithLifecycle()
    return rememberUpdatedState(trackLyricsOffset(key) ?: global)
}
