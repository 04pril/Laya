package com.music.laya.playback

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class QualityUpgradePlayheadTest {
    @Test
    fun `commit requires the same queue entry and seek within the warmed range`() {
        val audition = UpgradePlayhead(entryGeneration = 3, seekGeneration = 2, position = 10_000)
        assertTrue(audition.canCommit(audition.copy(position = 15_000), 20_000))
        assertFalse(audition.canCommit(audition.copy(entryGeneration = 4, position = 15_000), 20_000))
        assertFalse(audition.canCommit(audition.copy(seekGeneration = 3, position = 15_000), 20_000))
        assertFalse(audition.canCommit(audition.copy(position = 9_999), 20_000))
        assertFalse(audition.canCommit(audition.copy(position = 20_001), 20_000))
    }

    @Test
    fun `failed proof restores live progress or the latest accepted seek`() {
        val cut = UpgradePlayhead(entryGeneration = 3, seekGeneration = 2, position = 10_000)
        assertEquals(12_000L, cut.rollbackPosition(cut.copy(position = 12_000), null))
        assertEquals(31_000L, cut.rollbackPosition(cut.copy(seekGeneration = 3, position = 0), 31_000))
        assertEquals(4_000L, cut.rollbackPosition(cut.copy(seekGeneration = 3, position = 4_000), 3_000))
        assertNull(cut.rollbackPosition(cut.copy(entryGeneration = 4), null))
    }
}
