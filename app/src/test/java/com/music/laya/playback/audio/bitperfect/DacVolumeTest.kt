package com.music.laya.playback.audio.bitperfect

import com.music.laya.playback.audio.bitperfect.usb.UsbVolume
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

class DacVolumeTest {

    private fun snapshot(current: Double, min: Double = -127.0, max: Double = 0.0) =
        UsbVolume.Snapshot(available = true, minDb = min, maxDb = max, currentDb = current, restoreLimitDb = current)

    private val sent = mutableListOf<Double>()
    private val originalSend = DacVolume.send

    @Before
    fun capture() {
        DacVolume.send = { sent += it }
    }

    @After
    fun clear() {
        DacVolume.send = originalSend
        DacVolume.onSnapshot(null)
    }

    @Test
    fun aRefusedWriteShowsTheLastConfirmedLevelNotTheRequestedOne() {
        val dac = Any()
        DacVolume.onSnapshot(snapshot(0.0), dac)
        DacVolume.set(0f)
        assertEquals(1, sent.size)
        assertEquals(0f, DacVolume.level.value!!, 0f)

        DacVolume.onFailed(dac, settled = true)
        assertEquals("the DAC never left full volume", 1f, DacVolume.level.value!!, 0f)
    }

    @Test
    fun aReplyFromAReleasedDacIsIgnored() {
        val old = Any()
        val current = Any()
        DacVolume.onSnapshot(snapshot(-40.0), old)
        DacVolume.onSnapshot(snapshot(0.0), current)

        assertFalse(DacVolume.onConfirmed(old, snapshot(-127.0), settled = true))
        DacVolume.onFailed(old, settled = true)
        assertEquals(1f, DacVolume.level.value!!, 0f)

        DacVolume.onSnapshot(null)
        assertFalse(DacVolume.onConfirmed(current, snapshot(-40.0), settled = true))
        assertNull("no DAC is open any more", DacVolume.level.value)
    }

    @Test
    fun travelStartsAtMinus80SoTheLowerHalfIsAudible() {
        val volume = snapshot(-40.0)
        assertEquals(0.5f, DacVolume.fractionOf(volume), 1e-6f)
        assertEquals(-40.0, DacVolume.dbOf(volume, 0.5f), 1e-9)
        assertEquals(0f, DacVolume.fractionOf(snapshot(-100.0)), 0f)
        // Only the very bottom is the DAC's own minimum.
        assertEquals(-127.0, DacVolume.dbOf(volume, 0f), 0.0)
    }

    @Test
    fun narrowRangesUseTheirOwnMinimum() {
        val volume = snapshot(-30.0, min = -60.0)
        assertEquals(0.5f, DacVolume.fractionOf(volume), 1e-6f)
        assertEquals(-60.0, DacVolume.dbOf(volume, 0f), 0.0)
    }

    @Test
    fun stepsInSixteenthsAndReportsTheEnds() {
        DacVolume.onSnapshot(snapshot(0.0))
        assertEquals(1f, DacVolume.level.value!!, 0f)
        assertFalse("already at the top", DacVolume.step(+1))
        assertTrue(DacVolume.step(-1))
        assertEquals(15f / 16f, DacVolume.level.value!!, 1e-6f)
    }

    @Test
    fun partialChannelFailureUpdatesToLoudestOrMarksLevelUnknown() {
        val dac = Any()
        DacVolume.onSnapshot(snapshot(-80.0), dac)
        assertEquals(0f, DacVolume.level.value!!, 0f)
        // Channel 1 moved to -10 dB before channel 2 refused and rollback failed: HUD must reflect -10 dB so volume-down works.
        DacVolume.onFailed(dac, settled = true, updatedSnapshot = snapshot(-10.0))
        assertTrue(DacVolume.level.value!! > 0.8f)
        assertTrue(DacVolume.step(-1))

        // If re-read also failed, level becomes unknown instead of falsely showing silence.
        DacVolume.onFailed(dac, settled = true, levelUnknown = true)
        assertNull(DacVolume.level.value)
    }

    @Test
    fun noDacMeansNoLevel() {
        DacVolume.onSnapshot(UsbVolume.Snapshot(available = false))
        assertNull(DacVolume.level.value)
        assertFalse(DacVolume.step(+1))
    }
}
