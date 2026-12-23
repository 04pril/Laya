package com.music.laya.playback

import android.app.ActivityManager.RunningAppProcessInfo
import android.content.Intent
import android.media.AudioDeviceInfo
import android.media.AudioManager
import androidx.media3.common.Player
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.IOException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

@OptIn(ExperimentalCoroutinesApi::class)
class PlaybackStartupDiagnosticsTest {
    @get:Rule
    val temporaryFolder = TemporaryFolder()

    private val file: File get() = temporaryFolder.root.resolve("startup.log")
    private var now = 1_000_000L

    private fun ring(pid: Int, maxLines: Int = 100, maxBytes: Int = 16 * 1024) =
        PlaybackStartupDiagnosticRing(file, pid, { now }, maxLines, maxBytes)

    @Test
    fun `restart can export previous events but not current PID events`() {
        ring(101).append("process start")
        ring(202).append("service create")

        assertEquals(listOf("prev-process: pid=101 process start"), ring(202).previousProcessSummaryLines())
        assertEquals(
            listOf("prev-process: pid=101 process start", "prev-process: pid=202 service create"),
            ring(303).previousProcessSummaryLines(),
        )
    }

    @Test
    fun `disk line cap retains the newest entries`() {
        val writer = ring(101, maxLines = 3)
        repeat(5) { writer.append("event $it") }

        assertEquals(3, file.readLines().size)
        assertEquals(
            listOf("prev-process: pid=101 event 2", "prev-process: pid=101 event 3", "prev-process: pid=101 event 4"),
            ring(202).previousProcessSummaryLines(),
        )
    }

    @Test
    fun `disk byte cap includes record metadata and newlines`() {
        val writer = ring(101, maxBytes = 40)
        writer.append("event 1")
        writer.append("event 2")
        writer.append("event 3")

        assertEquals(40L, file.length())
        assertEquals(
            listOf("prev-process: pid=101 event 2", "prev-process: pid=101 event 3"),
            ring(202).previousProcessSummaryLines(),
        )
    }

    @Test
    fun `previous processes must be inside the last fifteen minutes`() {
        ring(101).apply {
            append("too old", now - 900_001)
            append("at cutoff", now - 900_000)
            append("recent", now)
            append("future", now + 1)
        }

        assertEquals(
            listOf("prev-process: pid=101 at cutoff", "prev-process: pid=101 recent"),
            ring(202).previousProcessSummaryLines(),
        )
    }

    @Test
    fun `previous process export only includes the latest twenty events`() {
        val writer = ring(101)
        repeat(23) { writer.append("event $it") }

        val summary = ring(202).previousProcessSummaryLines()
        assertEquals(20, summary.size)
        assertEquals("prev-process: pid=101 event 3", summary.first())
        assertEquals("prev-process: pid=101 event 22", summary.last())
    }

    @Test
    fun `empty and damaged files do not prevent further diagnostics`() {
        file.writeText("")
        assertTrue(ring(202).previousProcessSummaryLines().isEmpty())

        file.writeText("garbage\n$now\t101\tvalid record\n$now\tbad pid\tbad\n$now\t101\tbad\u0000text\n$now\t101\tpartial")
        ring(202).append("after damage")
        assertEquals(
            listOf("prev-process: pid=101 valid record", "prev-process: pid=202 after damage"),
            ring(303).previousProcessSummaryLines(),
        )
    }

    @Test
    fun `oversized damaged file can recover whole records at its tail`() {
        file.writeText("x".repeat(1_000) + "\n$now\t101\ttail record\n")
        val writer = ring(202, maxBytes = 48)
        assertEquals(listOf("prev-process: pid=101 tail record"), writer.previousProcessSummaryLines())
        writer.append("next event")
        assertTrue(file.length() <= 48L)
    }

    @Test
    fun `diagnostics decode playback and platform constants without Android runtime calls`() {
        assertEquals("READY", PlaybackStartupNames.state(Player.STATE_READY))
        assertEquals("AUDIO_FOCUS_LOSS", PlaybackStartupNames.playWhenReadyReason(Player.PLAY_WHEN_READY_CHANGE_REASON_AUDIO_FOCUS_LOSS))
        assertEquals("SCRUBBING", PlaybackStartupNames.suppression(Player.PLAYBACK_SUPPRESSION_REASON_SCRUBBING))
        assertEquals("FOREGROUND_SERVICE", PlaybackStartupNames.importance(RunningAppProcessInfo.IMPORTANCE_FOREGROUND_SERVICE))
        assertEquals("BLUETOOTH_A2DP", PlaybackStartupNames.deviceType(AudioDeviceInfo.TYPE_BLUETOOTH_A2DP))
        assertEquals("IN_COMMUNICATION", PlaybackStartupNames.audioMode(AudioManager.MODE_IN_COMMUNICATION))
        assertEquals("unknown(999)", PlaybackStartupNames.suppression(999))
    }

    @Test
    fun `diagnostic names omit arbitrary intent actions and URI media IDs`() {
        assertEquals("MEDIA_BUTTON", PlaybackStartupNames.startAction(Intent.ACTION_MEDIA_BUTTON))
        assertEquals("other", PlaybackStartupNames.startAction("https://example.org?token=synthetic"))
        val writer = ring(101)
        val privateIds = listOf("content://media/external/audio/media/42", "urn:opaque", "voice-notes.mp3", "SignedPathToken_01")
        privateIds.forEach { id ->
            writer.append("session play: mediaId=${PlaybackStartupNames.mediaId(id)}")
            assertNull(PlaybackStartupNames.trackTag(id))
        }
        writer.append("session play: mediaId=${PlaybackStartupNames.mediaId("abcd_DE-123")}")
        assertEquals("abcd_DE-123", PlaybackStartupNames.trackTag("abcd_DE-123"))
        assertEquals("none", PlaybackStartupNames.mediaId(null))
        assertEquals("none", PlaybackStartupNames.mediaId("   "))
        assertEquals(4, file.readLines().count { it.endsWith("mediaId=redacted") })
        assertFalse(privateIds.any { it in file.readText() })
        assertTrue(file.readText().contains("mediaId=abcd_DE-123"))
    }

    @Test
    fun `previous process headers sanitize legacy media IDs URLs and credentials`() {
        file.writeText(
            "$now\t101\tmediaId=voice-notes.mp3 route=https://example.org/signed?token=example\n" +
                "$now\t101\tauthorization=Bearer plausible-secret\n",
        )

        assertEquals(
            listOf(
                "prev-process: pid=101 mediaId=redacted route=https://<redacted>",
                "prev-process: pid=101 authorization=<redacted>",
            ),
            ring(202).previousProcessSummaryLines(),
        )
    }

    @Test
    fun `a play leg probes only while current and playing and reports recovery once`() {
        val probe = PlaybackStartupStallProbe()
        val leg = requireNotNull(probe.start("song", 100, 200))

        assertFalse(probe.probe(leg, "song", isPlaying = false, currentPositionMs = 200))
        assertFalse(probe.probe(leg, "next", isPlaying = true, currentPositionMs = 200))
        assertNull(probe.advance("next", 2_100))
        assertTrue(probe.probe(leg, "song", isPlaying = true, currentPositionMs = 200))
        assertEquals(true, probe.advance("song", 5_500))
        assertFalse(probe.probe(leg, "song", isPlaying = true, currentPositionMs = 200))
        assertNull(probe.advance("song", 6_000))
    }

    @Test
    fun `advancing before a probe prevents a false stall`() {
        val probe = PlaybackStartupStallProbe()
        probe.advance("song", 100)
        assertNull(probe.start("song", 101, 200))

        probe.reset()
        val leg = requireNotNull(probe.start("song", 200, 300))
        assertEquals(false, probe.advance("song", 201))
        assertFalse(probe.probe(leg, "song", isPlaying = true, currentPositionMs = 300))
    }

    @Test
    fun `replacement rejects an old probe and stale advance even with the same media ID`() {
        val probe = PlaybackStartupStallProbe()
        val oldLeg = requireNotNull(probe.start("song", 100, 200))
        probe.reset()
        assertFalse(probe.probe(oldLeg, "song", isPlaying = true, currentPositionMs = 200))

        val currentLeg = requireNotNull(probe.start("song", 200, 300))
        assertFalse(probe.probe(oldLeg, "song", isPlaying = true, currentPositionMs = 300))
        assertNull(probe.advance("song", 199))
        assertTrue(probe.probe(currentLeg, "song", isPlaying = true, currentPositionMs = 300))
    }

    @Test
    fun `frozen clock logs at two and five seconds from arming`() = runTest {
        val stalled = mutableListOf<Pair<Long, Long>>()
        PlaybackStartupStallProbe().watch(this, { testScheduler.currentTime }, "song", 12_000,
            sample = { PlaybackStartupStallProbe.Sample("song", true, 12_000) },
        ) { offset, position -> stalled.add(offset to position) }

        advanceTimeBy(1_999)
        assertTrue(stalled.isEmpty())
        advanceTimeBy(1)
        runCurrent()
        assertEquals(listOf(2_000L to 12_000L), stalled)
        advanceTimeBy(3_000)
        runCurrent()
        assertEquals(listOf(2_000L to 12_000L, 5_000L to 12_000L), stalled)
    }

    @Test
    fun `advancing callback cancels the remaining probe immediately`() = runTest {
        val probe = PlaybackStartupStallProbe()
        val stalled = mutableListOf<Long>()
        val job = requireNotNull(probe.watch(this, { testScheduler.currentTime }, "song", 0,
            sample = { PlaybackStartupStallProbe.Sample("song", true, 0) },
        ) { elapsed, _ -> stalled.add(elapsed) })
        advanceTimeBy(2_000)
        runCurrent()
        assertEquals(true, probe.advance("song", testScheduler.currentTime))
        assertTrue(job.isCancelled)
        advanceTimeBy(3_000)
        runCurrent()
        assertEquals(listOf(2_000L), stalled)
    }

    @Test
    fun `first-frame position snap on stalled resume still fires two and five second warnings`() = runTest {
        val cases = listOf(
            Triple(88_234L, 1L, 1f),
            Triple(88_234L, 20L, 1f),
            Triple(88_234L, 186L, 1f),
            Triple(88_234L, 186L, 0.25f),
        )
        for ((baseline, snapMs, speed) in cases) {
            val stalled = mutableListOf<Pair<Long, Long>>()
            val recovered = mutableListOf<Long>()
            PlaybackStartupStallProbe().watch(
                this,
                { testScheduler.currentTime },
                "rlYOsUfpi3M",
                baseline,
                sample = { PlaybackStartupStallProbe.Sample("rlYOsUfpi3M", true, baseline + snapMs, speed) },
                onRecovery = { recovered.add(it) },
            ) { elapsed, pos -> stalled.add(elapsed to pos) }

            advanceTimeBy(5_000)
            runCurrent()
            assertEquals(
                listOf(2_000L to (baseline + snapMs), 5_000L to (baseline + snapMs)),
                stalled,
            )
            assertTrue(recovered.isEmpty())
        }
    }

    @Test
    fun `small jump between first and second probe does not count as recovery`() = runTest {
        var position = 88_234L
        val stalled = mutableListOf<Pair<Long, Long>>()
        val recovered = mutableListOf<Long>()
        PlaybackStartupStallProbe().watch(
            this,
            { testScheduler.currentTime },
            "rlYOsUfpi3M",
            position,
            sample = { PlaybackStartupStallProbe.Sample("rlYOsUfpi3M", true, position) },
            onRecovery = { recovered.add(it) },
        ) { elapsed, pos -> stalled.add(elapsed to pos) }

        advanceTimeBy(2_000)
        runCurrent()
        position += 20L
        advanceTimeBy(3_000)
        runCurrent()
        assertEquals(listOf(2_000L to 88_234L, 5_000L to 88_254L), stalled)
        assertTrue(recovered.isEmpty())
    }

    @Test
    fun `moving adopted and resumed tracks stop probing without an audio callback`() = runTest {
        val cases = listOf(
            Triple("crossfade", 300L, 1f to 1_800L),
            Triple("version-swap", 46_000L, 1f to 1_900L),
            Triple("bit-perfect-resume", 87_000L, 1f to 1_700L),
            Triple("half-speed-resume", 10_000L, 0.5f to 900L),
            Triple("quarter-speed-resume", 10_000L, 0.25f to 450L),
        )
        for ((id, baseline, speedAndMove) in cases) {
            val (speed, moveMs) = speedAndMove
            var samples = 0
            val stalled = mutableListOf<Long>()
            PlaybackStartupStallProbe().watch(this, { testScheduler.currentTime }, id, baseline,
                sample = {
                    samples++
                    PlaybackStartupStallProbe.Sample(id, true, baseline + moveMs, speed)
                },
            ) { elapsed, _ -> stalled.add(elapsed) }
            advanceTimeBy(5_000)
            runCurrent()
            assertTrue(stalled.isEmpty())
            assertEquals(1, samples)
        }
    }

    @Test
    fun `progress by second probe records recovery even without an audio callback`() = runTest {
        var position = 4_000L
        val recovered = mutableListOf<Long>()
        val stalled = mutableListOf<Long>()
        PlaybackStartupStallProbe().watch(this, { testScheduler.currentTime }, "song", position,
            sample = { PlaybackStartupStallProbe.Sample("song", true, position) },
            onRecovery = { recovered.add(it) },
        ) { elapsed, _ -> stalled.add(elapsed) }
        advanceTimeBy(2_000)
        runCurrent()
        position += 1_000L
        advanceTimeBy(3_000)
        runCurrent()
        assertEquals(listOf(2_000L), stalled)
        assertEquals(listOf(5_000L), recovered)
    }

    @Test
    fun `seek starts a new timer and compares against the seek destination`() = runTest {
        val probe = PlaybackStartupStallProbe()
        val stalled = mutableListOf<Long>()
        var position = 45_000L
        fun arm() = probe.watch(this, { testScheduler.currentTime }, "song", position,
            sample = { PlaybackStartupStallProbe.Sample("song", true, position) },
        ) { _, at -> stalled.add(at) }

        val original = requireNotNull(arm())
        advanceTimeBy(1_000)
        position = 10_000
        arm()
        assertTrue(original.isCancelled)
        position += 1_500L
        advanceTimeBy(2_000)
        runCurrent()
        assertTrue(stalled.isEmpty())

        position = 65_000
        arm()
        position += 20L
        advanceTimeBy(2_000)
        runCurrent()
        assertEquals(listOf(65_020L), stalled)
        probe.reset()
    }

    @Test
    fun `late outgoing AudioTrack release leaves replacement active`() {
        val tracker = AudioTrackLifecycleTracker()
        tracker.onInitialized(100)
        tracker.onInitialized(120)
        assertEquals("active(count=2,ageMs=10)", tracker.describe(130))
        tracker.onReleased()
        assertEquals("active(count=1,ageMs=20)", tracker.describe(140))
        tracker.onReleased()
        tracker.onReleased()
        assertEquals("none", tracker.describe(150))
    }

    @Test
    fun `per-player AudioTrack trackers preserve state across adoption, seek overlap, and paused swap`() {
        val outgoing = AudioTrackLifecycleTracker()
        val incoming = AudioTrackLifecycleTracker()
        outgoing.onInitialized(50)
        incoming.onInitialized(100)
        // Outgoing stops after adoption; incoming keeps its own live track.
        outgoing.onReleased()
        assertEquals("none", outgoing.describe(110))
        assertEquals("active(count=1,ageMs=10)", incoming.describe(110))
        // Seek on the adopted player initializes a replacement before the adopted track releases.
        incoming.onInitialized(120)
        assertEquals("active(count=2,ageMs=10)", incoming.describe(130))
        incoming.onReleased()
        assertEquals("active(count=1,ageMs=20)", incoming.describe(140))
        incoming.onReleased()
        assertEquals("none", incoming.describe(150))
    }

    @Test
    fun `cleanup removes orphaned staging files without touching logs or unrelated files`() {
        val orphan = File(temporaryFolder.root, "playback-diag-orphan.tmp").apply { writeText("partial") }
        val unrelated = File(temporaryFolder.root, "keep.tmp").apply { writeText("keep") }
        val writer = ring(101)
        writer.append("process start")

        writer.cleanupStaleStagingFiles()
        assertFalse(orphan.exists())
        assertTrue(unrelated.exists())
        assertTrue(file.exists())
    }

    @Test
    fun `cold and external trigger windows preserve the startup chain across PID restart`() {
        val window = StartupPersistenceWindow { now }
        val writer = ring(101)
        fun log(mode: StartupPersistence, message: String) {
            if (window.shouldPersist(mode)) writer.append(message)
        }
        log(StartupPersistence.WINDOW, "before start")
        log(StartupPersistence.ALWAYS, "process start")
        log(StartupPersistence.TRIGGER, "service create")
        log(StartupPersistence.WINDOW, "playWhenReady")
        log(StartupPersistence.WINDOW, "suppression")
        now += 59_999
        log(StartupPersistence.WINDOW, "playback state")
        now++
        log(StartupPersistence.WINDOW, "window expired")
        log(StartupPersistence.ALWAYS, "audio sink error")
        log(StartupPersistence.TRIGGER, "session play: outcome=local")
        log(StartupPersistence.WINDOW, "isPlaying")
        log(StartupPersistence.WINDOW, "audio track initialized")
        log(StartupPersistence.ALWAYS, "audio underrun")
        log(StartupPersistence.ALWAYS, "audio stall +2s")
        log(StartupPersistence.WINDOW, "audio track released")
        log(StartupPersistence.WINDOW, "audio advancing")
        log(StartupPersistence.ALWAYS, "audio codec error")
        log(StartupPersistence.ALWAYS, "service destroy")

        assertEquals(
            listOf(
                "process start", "service create", "playWhenReady", "suppression", "playback state", "audio sink error",
                "session play: outcome=local", "isPlaying", "audio track initialized", "audio underrun",
                "audio stall +2s", "audio track released", "audio advancing", "audio codec error", "service destroy",
            ).map { "prev-process: pid=101 $it" },
            ring(202).previousProcessSummaryLines(),
        )
    }

    @Test
    fun `transport outcomes have distinct export labels`() {
        assertEquals(
            listOf("locked-party", "deferred-party", "cast", "local"),
            StartupTransportOutcome.entries.map { it.label },
        )
    }

    @Test
    fun `concurrent ring instances keep both writers records and leave no staging files`() {
        val writers = listOf(ring(101), ring(202))
        val ready = CountDownLatch(writers.size)
        val start = CountDownLatch(1)
        val executor = Executors.newFixedThreadPool(writers.size)
        try {
            val writes = writers.mapIndexed { index, writer ->
                executor.submit {
                    ready.countDown()
                    check(start.await(5, TimeUnit.SECONDS))
                    repeat(5) { writer.append("writer $index event $it") }
                }
            }
            assertTrue(ready.await(5, TimeUnit.SECONDS))
            start.countDown()
            writes.forEach { it.get(5, TimeUnit.SECONDS) }
        } finally {
            executor.shutdownNow()
            assertTrue(executor.awaitTermination(5, TimeUnit.SECONDS))
        }
        assertEquals(
            setOf(101, 202).flatMap { pid ->
                (0..4).map { "prev-process: pid=$pid writer ${if (pid == 101) 0 else 1} event $it" }
            }.toSet(),
            ring(303).previousProcessSummaryLines().toSet(),
        )
        assertEquals(listOf("startup.log"), temporaryFolder.root.list()?.toList())
    }

    @Test
    fun `failed atomic replacement cleans up its staging file`() {
        assertTrue(file.mkdir())
        val writer = ring(101)

        assertThrows(IOException::class.java) { writer.append("event") }
        assertEquals(listOf("startup.log"), temporaryFolder.root.list()?.toList())
    }
}
