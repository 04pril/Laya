package com.music.laya.download

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class DownloadRangeTest {

    @Test
    fun acceptsTheAskedRangeOfTheSameFile() {
        assertTrue(matchesDownloadRange("bytes=2-3", 206, "bytes 2-3/4", 4))
        assertTrue(matchesDownloadRange("bytes=2-3", 206, "bytes 2-3/*", 4))
        assertTrue(matchesDownloadRange("bytes=2-9", 206, "bytes 2-3/4", 4))
        assertTrue(matchesDownloadRange("bytes=0-0", 206, "bytes 0-0/4"))
        assertTrue(matchesDownloadRange(null, 200, null))
    }

    @Test
    fun refusesAnotherFileOrAnotherRange() {
        assertFalse(matchesDownloadRange("bytes=2-3", 206, "bytes 2-3/5", 4))
        assertFalse(matchesDownloadRange("bytes=2-3", 206, "bytes 0-1/4", 4))
        assertFalse(matchesDownloadRange("bytes=2-3", 206, "bytes 2-4/9"))
        assertFalse(matchesDownloadRange("bytes=2-3", 206, "bytes 2-3/3"))
        assertFalse(matchesDownloadRange("bytes=2-3", 206, null, 4))
    }

    @Test
    fun aWholeFileAnswersOnlyARangeFromTheStart() {
        assertTrue(matchesDownloadRange("bytes=0-3", 200, null, 4))
        assertFalse(matchesDownloadRange("bytes=2-3", 200, null, 4))
    }

    @Test
    fun aResumeEndsWhereTheSameFileSaysItDoes() {
        assertEquals(4L, resumedDownloadEnd(2, 4, 206, "bytes 2-3/4"))
        assertEquals(3L, resumedDownloadEnd(2, 4, 206, "bytes 2-2/4"))
        assertNull(resumedDownloadEnd(2, 4, 206, "bytes 2-3/*"))
        assertNull(resumedDownloadEnd(2, 4, 206, "bytes 2-3/5"))
        assertNull(resumedDownloadEnd(2, 4, 206, "bytes 1-3/4"))
        assertNull(resumedDownloadEnd(2, 4, 206, null))
        assertNull(resumedDownloadEnd(0, 4, 200, null))
    }
}
