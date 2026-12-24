package com.music.laya.data.lyrics

object TagLyrics {
    fun linesOf(raw: String): List<LyricLine>? {
        if (TtmlLyrics.looksLike(raw)) return TtmlLyrics.parse(raw).ifEmpty { null }
        val synced = LrcLib.parseLrc(raw).takeIf { lines -> lines.any { it.text.isNotBlank() } }
        if (synced != null) return synced
        return raw.lineSequence().map { it.trim() }.filter { it.isNotEmpty() }
            .map { LyricLine(0L, it) }.toList().ifEmpty { null }
    }
}
