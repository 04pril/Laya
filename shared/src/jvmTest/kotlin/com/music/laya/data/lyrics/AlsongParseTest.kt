package com.music.laya.data.lyrics

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class AlsongParseTest {
    @Test fun stackedLinesBecomeTheFirstLinesAnnotations() {
        // ALSong stacks original / pronunciation / translation under one stamp.
        val raw = listOf(
            "[00:01.00]line one",
            "[00:01.00]line one pronunciation",
            "[00:01.00]line one translation",
            "[00:04.50]line two",
            "[00:04.50]line two translation",
        ).joinToString("\n")
        val lines = Alsong.parse(raw)!!.filter { it.text.isNotBlank() }
        assertEquals(listOf("line one", "line two"), lines.map { it.text })
        assertEquals(listOf(1_000L, 4_500L), lines.map { it.timeMs })
        assertEquals(
            listOf(listOf("line one pronunciation", "line one translation"), listOf("line two translation")),
            lines.map { it.annotations },
        )
    }

    @Test fun aSingleLineHasNoAnnotations() {
        val lines = Alsong.parse("[00:01.00]solo\n[00:02.00]")!!
        assertEquals(emptyList(), lines.first().annotations)
    }

    @Test fun acceptsBrSeparators() {
        val lines = Alsong.parse("[00:00.50]alpha<br>[00:02.00]beta")!!.filter { it.text.isNotBlank() }
        assertEquals(listOf("alpha", "beta"), lines.map { it.text })
    }

    @Test fun sungTextWinsOverABareGapStampAtTheSameTime() {
        val lines = Alsong.parse("[00:03.00]\n[00:03.00]gamma")!!.filter { it.text.isNotBlank() }
        assertEquals(listOf("gamma"), lines.map { it.text })
    }

    @Test fun nothingSungIsNoLyric() {
        assertNull(Alsong.parse("[00:01.00]\n[00:02.00]"))
    }

    @Test fun wholeSecondAndSingleDigitFractionalStampsAreParsed() {
        val lines = Alsong.parse("[00:01]one\n[00:02.5]two")!!.filter { it.text.isNotBlank() }
        assertEquals(listOf("one", "two"), lines.map { it.text })
        assertEquals(listOf(1_000L, 2_500L), lines.map { it.timeMs })
    }
}
