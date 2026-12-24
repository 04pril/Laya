package com.music.laya.playback.audio.bitperfect.usb

import com.music.laya.data.settings.BitPerfectMode
import com.music.laya.playback.audio.bitperfect.FailedOpenCache
import com.music.laya.playback.audio.bitperfect.failedOpenScope
import java.nio.ByteBuffer
import java.nio.ByteOrder
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class SoftwareVolumeTest {

    private fun pcm16(vararg samples: Int): ByteBuffer =
        ByteBuffer.allocateDirect(samples.size * 2).order(ByteOrder.LITTLE_ENDIAN).apply {
            samples.forEach { putShort(it.toShort()) }
            flip()
        }

    private fun shorts(buffer: ByteBuffer): List<Int> {
        val b = buffer.duplicate().order(ByteOrder.LITTLE_ENDIAN)
        return List(b.remaining() / 2) { b.short.toInt() }
    }

    private fun render(volume: SoftwareVolume, source: ByteBuffer): List<Int> {
        var samples = emptyList<Int>()
        volume.write(source, source.remaining()) {
            samples = shorts(it)
            it.remaining()
        }
        return samples
    }

    @Test
    fun fullVolumePassesTheSameBufferThrough() {
        val volume = SoftwareVolume(containerBytes = 2, validBits = 16, channels = 2, startDb = 0.0)
        val source = pcm16(1000, -1000, 32767, -32768).apply { position(4) }
        val count = volume.write(source, 1024) {
            assertSame(source, it)
            assertEquals(listOf(32767, -32768), shorts(it))
            it.remaining()
        }
        assertEquals(4, count)
        assertEquals(4, source.position())
    }

    @Test
    fun halvesAtMinusSixDbWithDitherAndKeepsSilenceAndTheSource() {
        val volume = SoftwareVolume(containerBytes = 2, validBits = 16, channels = 2, startDb = -6.0206)
        val source = pcm16(*IntArray(128) { if (it % 2 == 0) 0 else 16000 })
        val out = render(volume, source)
        assertEquals(256, source.remaining())
        assertEquals(128, out.size)
        val signal = out.filterIndexed { i, _ -> i % 2 == 1 }
        assertTrue(out.filterIndexed { i, _ -> i % 2 == 0 }.all { it == 0 })
        assertTrue(signal.all { it in 7999..8001 })
        assertTrue("dither varies the quantized result", signal.toSet().size > 1)
    }

    @Test
    fun scales24BitContainersLeftAligned() {
        val volume = SoftwareVolume(containerBytes = 3, validBits = 24, channels = 1, startDb = -6.0206)
        val source = ByteBuffer.allocateDirect(3).order(ByteOrder.LITTLE_ENDIAN).apply {
            val v = -4_000_000
            put(v.toByte()); put((v shr 8).toByte()); put((v shr 16).toByte()); flip()
        }
        volume.write(source, 3) {
            val out = it.duplicate()
            val v = (out.get().toInt() and 255) or ((out.get().toInt() and 255) shl 8) or (out.get().toInt() shl 16)
            assertTrue("got $v", v in -2_000_002..-1_999_998)
            it.remaining()
        }
    }

    @Test
    fun volumeChangeRampsAcrossTheBlockAndReturnsToExactUnity() {
        val volume = SoftwareVolume(containerBytes = 2, validBits = 16, channels = 1, startDb = 0.0)
        val source = pcm16(10_000, 10_000, 10_000, 10_000)
        volume.db = -6.0206
        assertSamples(listOf(8750, 7500, 6250, 5000), render(volume, source))
        assertSamples(List(4) { 5000 }, render(volume, source))

        volume.db = 0.0
        val ramp = render(volume, source)
        assertSamples(listOf(6250, 7500, 8750, 10_000), ramp)
        assertEquals(10_000, ramp.last())
        assertEquals(8, volume.write(source, 8) {
            assertSame(source, it)
            it.remaining()
        })
    }

    @Test
    fun aShortWriteOnlyAdvancesTheRampForAcceptedFrames() {
        val volume = SoftwareVolume(containerBytes = 2, validBits = 16, channels = 1, startDb = 0.0)
        val source = pcm16(10_000, 10_000, 10_000, 10_000)
        volume.db = -6.0206
        assertEquals(0, volume.write(source, 8) { 0 })
        val count = volume.write(source, 8) {
            assertSamples(listOf(8750, 7500, 6250, 5000), shorts(it))
            2
        }
        source.position(source.position() + count)
        assertSamples(listOf(7500, 6250, 5000), render(volume, source))
    }

    @Test
    fun bottomOfTheRangeIsSilentAndStartIsClamped() {
        val volume = SoftwareVolume(containerBytes = 2, validBits = 16, channels = 1, startDb = -500.0)
        assertEquals(-100.0, volume.snapshot.currentDb, 0.0)
        assertEquals(listOf(0, 0), render(volume, pcm16(32767, -32768)))
        volume.db = 12.0
        assertEquals(0.0, volume.db, 0.0)
    }

    @Test
    fun startupCapsOnlyLoudLevelsRememberedFromAnEarlierSession() {
        assertEquals(-30.0, SoftwareVolume.startDb(null, setThisSession = false), 0.0)
        assertEquals(-20.0, SoftwareVolume.startDb(0.0, setThisSession = false), 0.0)
        assertEquals(-45.0, SoftwareVolume.startDb(-45.0, setThisSession = false), 0.0)
        assertEquals(-3.0, SoftwareVolume.startDb(-3.0, setThisSession = true), 0.0)
    }

    @Test
    fun eitherUsbVolumeToggleImmediatelyClearsRefusals() {
        val cache = FailedOpenCache { 1_000L }
        val mode = BitPerfectMode.USB_DIRECT
        val stream = "48k/2/24"
        val original = failedOpenScope(mode, 1, convert = false, allowFixedVolume = false, softwareVolume = false)
        val fixed = failedOpenScope(mode, 1, convert = false, allowFixedVolume = true, softwareVolume = false)
        val software = failedOpenScope(mode, 1, convert = false, allowFixedVolume = false, softwareVolume = true)

        cache.mark(original, stream)
        assertTrue(cache.contains(original, stream))
        assertFalse(cache.contains(fixed, stream))
        assertFalse(cache.contains(original, stream))

        cache.mark(original, stream)
        assertFalse(cache.contains(software, stream))
        assertFalse(cache.contains(original, stream))
    }

    private fun assertSamples(expected: List<Int>, actual: List<Int>) {
        assertEquals(expected.size, actual.size)
        expected.zip(actual).forEach { (want, got) -> assertTrue("expected $want, got $got", got in want - 1..want + 1) }
    }
}
