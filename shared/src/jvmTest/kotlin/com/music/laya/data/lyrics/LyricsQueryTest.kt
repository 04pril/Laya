package com.music.laya.data.lyrics

import kotlin.test.Test
import kotlin.test.assertEquals

class LyricsQueryTest {
    @Test
    fun creditsComeOffHoweverTheyAreWritten() {
        assertEquals("チューリングラブ", "チューリングラブ feat.Sou".forLyricsSearch())
        assertEquals("チューリングラブ", "チューリングラブ (feat. Sou)".forLyricsSearch())
        assertEquals("チューリングラブ", "チューリングラブ（feat.Sou）".forLyricsSearch())
        assertEquals("Dracula", "Dracula [ft. JENNIE]".forLyricsSearch())
        assertEquals("Song", "Song ft. Someone".forLyricsSearch())
    }

    @Test
    fun wordsThatMerelyContainACreditStay() {
        assertEquals("Gift Shop", "Gift Shop".forLyricsSearch())
        assertEquals("Left Behind (Remix)", "Left Behind (Remix)".forLyricsSearch())
    }
}
