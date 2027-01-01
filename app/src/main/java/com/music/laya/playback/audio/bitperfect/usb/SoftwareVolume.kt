/*
 * Copyright (C) 2026 BitChord Project
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *      http://www.apache.org/licenses/LICENSE-2.0
 */
package com.music.laya.playback.audio.bitperfect.usb

import com.music.laya.playback.audio.bitperfect.BitPerfectPcm
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.floor
import kotlin.math.pow
import kotlin.random.Random

internal class SoftwareVolume(
    private val containerBytes: Int,
    validBits: Int,
    private val channels: Int,
    startDb: Double,
) {
    @Volatile var db: Double = startDb.coerceIn(MIN_DB, MAX_DB)
        set(value) {
            field = value.coerceIn(MIN_DB, MAX_DB)
        }

    val snapshot: UsbVolume.Snapshot
        get() = UsbVolume.Snapshot(
            available = true,
            minDb = MIN_DB,
            maxDb = MAX_DB,
            currentDb = db,
            restoreLimitDb = MAX_DB,
        )

    private var applied = gainOf(db)
    private val random = Random(0)
    private val frameBytes = containerBytes * channels
    private val shift = 32 - validBits
    private val max = (1L shl (validBits - 1)) - 1
    private val min = -(1L shl (validBits - 1))
    private var scratch: ByteBuffer? = null

    fun write(source: ByteBuffer, limit: Int, writeBlock: (ByteBuffer) -> Int): Int {
        val target = gainOf(db)
        val start = applied
        if (target == 1.0 && start == 1.0) return writeBlock(source)
        val frames = minOf(source.remaining(), limit) / frameBytes
        if (frames == 0) return 0
        val out = scratch?.takeIf { it.capacity() >= frames * frameBytes }
            ?: ByteBuffer.allocateDirect(limit).order(ByteOrder.LITTLE_ENDIAN).also { scratch = it }
        out.clear()
        val input = source.duplicate().order(ByteOrder.LITTLE_ENDIAN)
        for (frame in 1..frames) {
            val gain = if (frame == frames) target else start + (target - start) * frame / frames
            repeat(channels) {
                BitPerfectPcm.putSample(out, scale(read(input), gain), containerBytes * 8)
            }
        }
        out.flip()
        val count = writeBlock(out)
        val written = count / frameBytes
        // A full native queue must not consume the gain ramp.
        applied = if (written == frames) target else start + (target - start) * written / frames
        return count
    }

    private fun read(input: ByteBuffer): Int = when (containerBytes) {
        2 -> input.short.toInt() shl 16
        3 -> ((input.get().toInt() and 255) shl 8) or
            ((input.get().toInt() and 255) shl 16) or
            (input.get().toInt() shl 24)
        else -> input.int
    }

    private fun scale(sample: Int, gain: Double): Int {
        if (gain == 1.0) return sample
        // Keep digital silence intact for DACs that mute on it.
        if (sample == 0 || gain == 0.0) return 0
        val value = (sample shr shift) * gain + random.nextDouble() - random.nextDouble()
        val rounded = floor(value + 0.5).toLong().coerceIn(min, max)
        return (rounded shl shift).toInt()
    }

    companion object {
        const val MIN_DB = -100.0
        const val MAX_DB = 0.0
        private const val START_DB = -30.0
        private const val START_CAP_DB = -20.0

        fun startDb(rememberedDb: Double?, setThisSession: Boolean): Double = when {
            rememberedDb == null -> START_DB
            setThisSession -> rememberedDb
            else -> minOf(rememberedDb, START_CAP_DB)
        }

        private fun gainOf(db: Double): Double = when {
            db <= MIN_DB -> 0.0
            db >= MAX_DB -> 1.0
            else -> 10.0.pow(db / 20.0)
        }
    }
}
