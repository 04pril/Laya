package com.music.laya.data.lyrics

import kotlinx.coroutines.runBlocking
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class ProviderPlainTtmlTest {
    private fun unison(text: String) = LyricsRepository.result(
        LyricsSource.UNISON,
        requireNotNull(Unison.linesOf(Unison.Entry(lyrics = text, syncType = "plain"))),
    )

    @Test
    fun `TTML in a plain provider result keeps line timing`() {
        val result = unison("""
            <?xml version="1.0"?>
            <!-- Provider metadata -->
            <t:tt xmlns:t="http://www.w3.org/ns/ttml"><t:body><t:div>
            <t:p begin="1.2s" end="2s">first &amp; second</t:p>
            </t:div></t:body></t:tt>
        """.trimIndent())
        assertEquals(LyricsSource.UNISON, result?.source)
        assertEquals(listOf(LyricLine(1_200L, "first & second", sungUntilMs = 2_000L)), result?.lines)
    }

    @Test
    fun `TTML in a plain provider result keeps word timing`() {
        val line = unison("""
            <tt><body><div><p begin="1s"><span begin="1s" end="1.5s">one </span><span begin="1.5s" end="2s">two</span></p></div></body></tt>
        """.trimIndent())!!.lines.single()
        assertEquals("one two", line.text)
        assertEquals(listOf(LyricWord(1_000L, 1_500L, "one"), LyricWord(1_500L, 2_000L, "two")), line.words)
    }

    @Test
    fun `a duration on the body does not make its lines timed`() {
        val result = unison("""<tt><body dur="180s"><div begin="0s" end="180s"><p>one</p><p>two</p></div></body></tt>""")
        assertEquals(listOf(LyricLine(0L, "one"), LyricLine(0L, "two")), result?.lines)
    }

    @Test
    fun `untimed TTML in a plain provider result shows just its lyrics`() {
        val result = unison("""<tt><head><metadata>not a lyric</metadata></head><body><div><p>one <span>two</span></p><p>three</p></div></body></tt>""")
        assertEquals(listOf(LyricLine(0L, "one two"), LyricLine(0L, "three")), result?.lines)
    }

    @Test
    fun `malformed TTML in a plain provider result is absent`() {
        assertNull(unison("""<tt><body><div><p begin="1s">not a result</p></div></body>"""))
        assertNull(unison("""<tt><body><div><p begin=1s>not a result</p></div></body></tt>"""))
    }

    @Test
    fun `TTML with unreadable timing does not shadow another plain provider`() = runBlocking {
        val malformed = unison("""<tt><body><p begin="broken">not a result</p></body></tt>""")
        assertNull(malformed)
        val fallback = LyricsRepository.result(LyricsSource.YOUTUBE_MUSIC, listOf(LyricLine(0L, "fallback")))
        val picked = LyricsRepository.pick(
            listOf(
                LyricsSource.UNISON to suspend { malformed },
                LyricsSource.YOUTUBE_MUSIC to suspend { fallback },
            ),
            prioritizeSyllableSync = false,
        )
        assertEquals(LyricsSource.YOUTUBE_MUSIC, picked?.source)
    }

    @Test
    fun `readable timed lines survive alongside unreadable and unstamped lines`() {
        val result = unison("""
            <tt><body><p begin="1s">first</p><p begin="broken">skip</p><p>also skip</p><p begin="2s">second</p></body></tt>
        """.trimIndent())
        assertEquals(listOf(LyricLine(1_000L, "first"), LyricLine(2_000L, "second")), result?.lines)
    }

    @Test
    fun `ordinary provider lyrics can contain angle brackets`() {
        assertEquals(
            listOf(LyricLine(0L, "<3"), LyricLine(0L, "a < b and a literal <tt>")),
            unison("<3\na < b and a literal <tt>")?.lines,
        )
    }

    @Test
    fun `synced provider wins over higher priority untimed TTML`() = runBlocking {
        val plain = unison("<tt><body><div><p>plain</p></div></body></tt>")
        val synced = LyricsRepository.result(LyricsSource.LRCLIB, LrcLib.parseLrc("[00:01.00]synced"))
        val racing = listOf(
            LyricsSource.UNISON to suspend { plain },
            LyricsSource.LRCLIB to suspend { synced },
        )
        assertEquals(listOf(LyricLine(0L, "plain")), plain?.lines)
        val picked = LyricsRepository.pick(racing, prioritizeSyllableSync = false)
        assertEquals(LyricsSource.LRCLIB, picked?.source)
        assertEquals(listOf(LyricLine(1_000L, "synced")), picked?.lines)
    }
}
