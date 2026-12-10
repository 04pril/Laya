package com.music.laya.data.lyrics

/**
 * A YouTube title, as a lyrics database would have indexed it.
 *
 * Every source here but [SimpMusicLyrics] is asked for a name, and the name
 * this app has is YouTube's, which is not the name anyone catalogued. "Dracula
 * (feat. JENNIE)" is filed by Apple, LRCLIB and everyone else as "Dracula", and
 * asked for verbatim it misses all of them — which is exactly how a track ends
 * up answered by whichever source happened to clean the title on its own
 * ([PaxSenix] was the only one that did) regardless of the order the user put
 * their sources in.
 *
 * ### What is taken off, and what is deliberately left on
 *
 * Only credits and packaging: who else is on the record, and how the upload was
 * labelled. Those are not part of the recording's name anywhere.
 *
 * Anything that names a *different recording* stays — "(Remix)", "(Acoustic)",
 * "(Live)", "(Remastered 2011)", "(Sped Up)". Those look like the same kind of
 * bracket and are the opposite: stripping them turns a search for one recording
 * into a search for another, and the lyrics that come back are confidently
 * wrong rather than merely missing. A miss is recoverable; the wrong words
 * scrolling in time with the right song is not.
 */
fun String.forLyricsSearch(): String {
    var name = this
    CREDITS.forEach { pattern -> name = pattern.replace(name, " ") }
    name = name.withoutLatinGloss()
    return name.replace(WHITESPACE, " ").trim().trimEnd(',', '-', '–', '—').trim()
        // A title that was *only* packaging is no title at all; better to ask
        // with what we were given than with nothing.
        .ifBlank { trim() }
}

/**
 * Trims " - Topic" off an auto-generated channel name.
 *
 * YouTube's own artist channels for licensed music are named this way, and it
 * reaches the player as the artist on anything played from one.
 */
fun String.artistForLyricsSearch(): String =
    removeSuffix(" - Topic").trim().ifBlank { trim() }

/** [forLyricsSearch] by name, for callers outside Kotlin's extension syntax (the lyrics search box). */
fun cleanLyricsTitle(title: String): String = title.forLyricsSearch()

/** [artistForLyricsSearch] by name, for the lyrics search box. */
fun cleanLyricsArtist(artist: String): String = artist.artistForLyricsSearch()

/**
 * "未完成タイムリミッター - Mikansei Time" → "未完成タイムリミッター": a romanised or English
 * name that the upload put after the original-script one. Catalogues filed the song by its
 * own name long before YouTube added the gloss, so asking with it only loses matches. Only
 * a wholly Latin tail after a title written in another script comes off; "Song - Remix",
 * whose head is Latin too, is left alone.
 */
private fun String.withoutLatinGloss(): String {
    val match = GLOSS.find(this) ?: return this
    val head = substring(0, match.range.first)
    return if (NON_LATIN.containsMatchIn(head)) head else this
}

private val GLOSS = Regex("""\s+[-–—~/|]\s+[A-Za-zÀ-ɏ0-9\s'’!?.,:&()\[\]-]+$""")
private val NON_LATIN = Regex("""[぀-ヿ㐀-䶿一-鿿가-힯ᄀ-ᇿ㄰-㆏ｦ-ﾟ]""")

private val WHITESPACE = Regex("""\s+""")

private val CREDITS = listOf(
    // Bracketed credits: (feat. X), [ft. X], (with X), and the full-width and lenticular forms.
    Regex("""\s*[(\[（【〔]\s*(feat|ft|featuring|with|prod)\b[^)\]）】〕]*[)\]）】〕]""", RegexOption.IGNORE_CASE),
    // The same, unbracketed and running to the end of the title, "feat.X" with no space included.
    Regex("""\s*(?<![\p{L}\p{N}])(feat|ft|featuring)(\.\s*|\s+).*$""", RegexOption.IGNORE_CASE),
    // How the upload was labelled, not what was recorded.
    Regex(
        """\s*[(\[]\s*(official\s*)?(music\s*)?""" +
            """(video|audio|visuali[sz]er|lyrics?\s*video|lyrics?|m/?v|hd|hq|4k|full\s*song)""" +
            """\s*[)\]]""",
        RegexOption.IGNORE_CASE,
    ),
    Regex("""\s*[(\[]\s*official\s*[)\]]""", RegexOption.IGNORE_CASE),
)
