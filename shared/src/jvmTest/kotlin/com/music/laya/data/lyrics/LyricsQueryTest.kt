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
    fun aLatinGlossAfterAnOriginalTitleComesOff() {
        assertEquals("未完成タイムリミッター", "未完成タイムリミッター - Mikansei Time Limiter".forLyricsSearch())
        assertEquals("ロキ", "ロキ - Roki (feat. 鏡音リン)".forLyricsSearch())
        assertEquals("메리 크리스마스", "메리 크리스마스 – Merry Christmas".forLyricsSearch())
        assertEquals("Song - Remix", "Song - Remix".forLyricsSearch())
        assertEquals("ハレ - 晴れ", "ハレ - 晴れ".forLyricsSearch())
    }

    @Test
    fun wordsThatMerelyContainACreditStay() {
        assertEquals("Gift Shop", "Gift Shop".forLyricsSearch())
        assertEquals("Left Behind (Remix)", "Left Behind (Remix)".forLyricsSearch())
    }
}
