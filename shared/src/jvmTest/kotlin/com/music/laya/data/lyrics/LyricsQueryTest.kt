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
    fun ambiguousLatinSuffixesStayInPrimaryQuery() {
        assertEquals("未完成タイムリミッター - Mikansei Time Limiter", "未完成タイムリミッター - Mikansei Time Limiter".forLyricsSearch())
        assertEquals("ロキ - Roki", "ロキ - Roki (feat. 鏡音リン)".forLyricsSearch())
        assertEquals("봄날 - Re-recorded", "봄날 - Re-recorded".forLyricsSearch())
        assertEquals("봄날 - Nightcore", "봄날 - Nightcore".forLyricsSearch())
        assertEquals("Song - Remix", "Song - Remix".forLyricsSearch())
        assertEquals("ハレ - 晴れ", "ハレ - 晴れ".forLyricsSearch())
    }

    @Test
    fun wordsThatMerelyContainACreditStay() {
        assertEquals("Gift Shop", "Gift Shop".forLyricsSearch())
        assertEquals("Left Behind (Remix)", "Left Behind (Remix)".forLyricsSearch())
    }

    @Test
    fun editionQualifiersAfterNonLatinTitlesStay() {
        assertEquals("봄날 - Live", "봄날 - Live".forLyricsSearch())
        assertEquals("밤양갱 - Acoustic", "밤양갱 - Acoustic".forLyricsSearch())
        assertEquals("夜に駆ける - Remix", "夜に駆ける - Remix".forLyricsSearch())
    }
}
