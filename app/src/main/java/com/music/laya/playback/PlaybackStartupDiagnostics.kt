package com.music.laya.playback

import android.app.ActivityManager
import android.app.ApplicationExitInfo
import android.content.Context
import android.content.Intent
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.os.Build
import android.os.Process
import android.os.SystemClock
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.ProcessLifecycleOwner
import androidx.media3.common.Player
import androidx.media3.session.MediaSessionService
import com.music.laya.data.TrackLog
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import java.io.File
import java.io.IOException
import java.io.RandomAccessFile
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.util.Collections
import java.util.concurrent.Executors

internal object PlaybackStartupDiagnostics {
    private const val TAG = "PLAYBACK_STARTUP"
    private val writer = Executors.newSingleThreadExecutor()
    private val persistenceWindow = StartupPersistenceWindow(SystemClock::elapsedRealtime)
    private var store: PlaybackStartupDiagnosticRing? = null

    @Volatile
    private var previous = emptyList<String>()

    @Synchronized
    fun init(context: Context) {
        val app = context.applicationContext
        val pid = Process.myPid()
        val startedAt = System.currentTimeMillis()
        val state = processState()
        writer.execute {
            if (store != null) return@execute
            runCatching {
                val ring = PlaybackStartupDiagnosticRing(File(app.noBackupFilesDir, "playback-startup-diag.log"), pid)
                ring.cleanupStaleStagingFiles()
                store = ring
                previous = Collections.unmodifiableList(ring.previousProcessSummaryLines())
            }
            val line = "process start: pid=$pid $state prevExit=${previousExit(app, pid)}"
            TrackLog.d(TAG, line, about = null)
            runCatching { store?.append(line, startedAt) }
        }
    }

    fun previousProcessSummaryLines(): List<String> = previous

    fun openPersistenceWindow() {
        persistenceWindow.shouldPersist(StartupPersistence.TRIGGER)
    }

    fun log(
        message: String,
        about: String? = null,
        persistence: StartupPersistence = StartupPersistence.MEMORY,
        warning: Boolean = false,
    ) {
        val persist = persistenceWindow.shouldPersist(persistence)
        val id = PlaybackStartupNames.trackTag(about)
        if (warning) TrackLog.w(TAG, message, about = id) else TrackLog.d(TAG, message, about = id)
        if (persist) {
            val now = System.currentTimeMillis()
            writer.execute { runCatching { store?.append(message, now) } }
        }
    }

    fun processState(): String {
        val importance = runCatching {
            ActivityManager.RunningAppProcessInfo().also(ActivityManager::getMyMemoryState).importance
        }.getOrNull()
        val ui = runCatching {
            ProcessLifecycleOwner.get().lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)
        }.getOrNull()
        return "ui=${ui?.let { if (it) "foreground" else "background" } ?: "unknown"} " +
            "importance=${importance?.let(PlaybackStartupNames::importance) ?: "unknown"}"
    }

    private fun previousExit(context: Context, pid: Int): String {
        if (Build.VERSION.SDK_INT < 30) return "unsupported"
        return runCatching {
            val exit = context.getSystemService(ActivityManager::class.java)
                ?.getHistoricalProcessExitReasons(null, 0, 2)
                ?.firstOrNull { it.pid != pid }
            if (exit == null) "none" else
                "${PlaybackStartupNames.exitReason(exit.reason)}(pid=${exit.pid},status=${exit.status})"
        }.getOrDefault("unknown")
    }
}

internal enum class StartupPersistence {
    MEMORY, ALWAYS, WINDOW, TRIGGER;

    companion object {
        fun triggerIf(condition: Boolean) = if (condition) TRIGGER else MEMORY
    }
}

internal class StartupPersistenceWindow(private val clock: () -> Long) {
    private var expiresAtMs = Long.MIN_VALUE

    @Synchronized
    fun shouldPersist(mode: StartupPersistence): Boolean = when (mode) {
        StartupPersistence.MEMORY -> false
        StartupPersistence.ALWAYS -> true
        StartupPersistence.WINDOW -> clock() < expiresAtMs
        StartupPersistence.TRIGGER -> {
            expiresAtMs = clock() + 60_000L
            true
        }
    }
}

internal class PlaybackStartupDiagnosticRing(
    private val file: File,
    private val pid: Int,
    private val clock: () -> Long = System::currentTimeMillis,
    private val maxLines: Int = 100,
    private val maxBytes: Int = 16 * 1024,
) {
    private data class Entry(val time: Long, val pid: Int, val message: String) {
        fun encode() = "$time\t$pid\t$message\n"
    }

    private fun readEntries(): ArrayDeque<Entry> {
        val entries = ArrayDeque<Entry>()
        try {
            RandomAccessFile(file, "r").use { input ->
                val length = input.length()
                val start = (length - maxBytes).coerceAtLeast(0)
                val atLineStart = if (start == 0L) true else {
                    input.seek(start - 1)
                    input.read() == '\n'.code
                }
                input.seek(start)
                val bytes = ByteArray((length - start).toInt())
                input.readFully(bytes)
                val lines = bytes.toString(Charsets.UTF_8).split('\n')
                // Ignore partial records at either end of the bounded read.
                for (index in (if (atLineStart) 0 else 1) until lines.lastIndex) {
                    val fields = lines[index].split('\t', limit = 3)
                    val time = fields[0].toLongOrNull()?.takeIf { it >= 0 } ?: continue
                    val owner = fields.getOrNull(1)?.toIntOrNull()?.takeIf { it > 0 } ?: continue
                    val message = fields.getOrNull(2)?.takeIf(::validMessage) ?: continue
                    entries.addLast(Entry(time, owner, redactMediaIds(message)))
                }
            }
        } catch (_: IOException) {
            // A missing or interrupted diagnostics file must not affect startup.
        }
        trim(entries)
        return entries
    }

    fun previousProcessSummaryLines(): List<String> = synchronized(fileLock) {
        val now = clock()
        readEntries().filter { it.pid != pid && it.time in (now - 15 * 60_000L)..now }
            .takeLast(20)
            .map { TrackLog.sanitizeForExport("prev-process: pid=${it.pid} ${it.message}") }
    }

    fun cleanupStaleStagingFiles(): Unit = synchronized(fileLock) {
        file.absoluteFile.parentFile?.listFiles { _, name ->
            name.startsWith(STAGING_PREFIX) && name.endsWith(STAGING_SUFFIX)
        }?.forEach { it.delete() }
    }

    fun append(message: String, time: Long = clock()): Unit = synchronized(fileLock) {
        if (!validMessage(message)) return@synchronized
        val entries = readEntries()
        entries.addLast(Entry(time, pid, redactMediaIds(message)))
        trim(entries)
        val staging = File.createTempFile(STAGING_PREFIX, STAGING_SUFFIX, file.absoluteFile.parentFile)
        try {
            staging.writeText(entries.joinToString("") { it.encode() })
            Files.move(
                staging.toPath(), file.toPath(),
                StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING,
            )
        } finally {
            staging.delete()
        }
    }
    private fun trim(entries: ArrayDeque<Entry>) {
        var size = entries.sumOf { it.encode().length }
        while (entries.size > maxLines || size > maxBytes) {
            size -= entries.removeFirst().encode().length
        }
    }

    private fun validMessage(message: String): Boolean =
        message.length in 1..768 && message.all { it in ' '..'~' }

    private fun redactMediaIds(message: String): String = mediaIdField.replace(message) { match ->
        val id = match.groupValues[1]
        "mediaId=${if (id == "none" || id == "redacted") id else PlaybackStartupNames.mediaId(id)}"
    }

    private companion object {
        const val STAGING_PREFIX = "playback-diag-"
        const val STAGING_SUFFIX = ".tmp"
        val fileLock = Any()
        val mediaIdField = Regex("(?<!\\S)mediaId=(\\S+)")
    }
}

internal object PlaybackStartupNames {
    private val mediaIdPattern = Regex("[A-Za-z0-9_-]{11}")
    private val packagePattern = Regex("[A-Za-z0-9_]+(?:\\.[A-Za-z0-9_]+)*")

    fun trackTag(id: String?): String? = id?.takeIf { mediaIdPattern.matches(it) }

    fun mediaId(id: String?): String = if (id.isNullOrBlank()) "none" else trackTag(id) ?: "redacted"

    fun packageName(name: String): String = name.takeIf { it.length <= 128 && packagePattern.matches(it) } ?: "unknown"

    fun startAction(action: String?): String = when (action) {
        null -> "none"
        Intent.ACTION_MEDIA_BUTTON -> "MEDIA_BUTTON"
        MediaSessionService.SERVICE_INTERFACE -> "MEDIA_SESSION_SERVICE"
        "androidx.media3.session.CUSTOM_NOTIFICATION_ACTION" -> "CUSTOM_NOTIFICATION_ACTION"
        else -> "other"
    }

    fun bluetoothCodec(name: String): String = when (name) {
        "SBC", "AAC", "aptX", "aptX HD", "aptX Adaptive", "LDAC", "LHDC", "LC3", "Opus", "System Managed" -> name
        else -> "unknown"
    }

    fun state(value: Int): String = when (value) {
        Player.STATE_IDLE -> "IDLE"
        Player.STATE_BUFFERING -> "BUFFERING"
        Player.STATE_READY -> "READY"
        Player.STATE_ENDED -> "ENDED"
        else -> "unknown($value)"
    }

    fun playWhenReadyReason(value: Int): String = when (value) {
        Player.PLAY_WHEN_READY_CHANGE_REASON_USER_REQUEST -> "USER_REQUEST"
        Player.PLAY_WHEN_READY_CHANGE_REASON_AUDIO_FOCUS_LOSS -> "AUDIO_FOCUS_LOSS"
        Player.PLAY_WHEN_READY_CHANGE_REASON_AUDIO_BECOMING_NOISY -> "AUDIO_BECOMING_NOISY"
        Player.PLAY_WHEN_READY_CHANGE_REASON_REMOTE -> "REMOTE"
        Player.PLAY_WHEN_READY_CHANGE_REASON_END_OF_MEDIA_ITEM -> "END_OF_MEDIA_ITEM"
        Player.PLAY_WHEN_READY_CHANGE_REASON_SUPPRESSED_TOO_LONG -> "SUPPRESSED_TOO_LONG"
        else -> "unknown($value)"
    }

    @Suppress("DEPRECATION")
    fun suppression(value: Int): String = when (value) {
        Player.PLAYBACK_SUPPRESSION_REASON_NONE -> "NONE"
        Player.PLAYBACK_SUPPRESSION_REASON_TRANSIENT_AUDIO_FOCUS_LOSS -> "TRANSIENT_AUDIO_FOCUS_LOSS"
        Player.PLAYBACK_SUPPRESSION_REASON_UNSUITABLE_AUDIO_ROUTE -> "UNSUITABLE_AUDIO_ROUTE"
        Player.PLAYBACK_SUPPRESSION_REASON_UNSUITABLE_AUDIO_OUTPUT -> "UNSUITABLE_AUDIO_OUTPUT"
        Player.PLAYBACK_SUPPRESSION_REASON_SCRUBBING -> "SCRUBBING"
        else -> "unknown($value)"
    }

    fun importance(value: Int): String = when (value) {
        ActivityManager.RunningAppProcessInfo.IMPORTANCE_FOREGROUND -> "FOREGROUND"
        ActivityManager.RunningAppProcessInfo.IMPORTANCE_FOREGROUND_SERVICE -> "FOREGROUND_SERVICE"
        ActivityManager.RunningAppProcessInfo.IMPORTANCE_VISIBLE -> "VISIBLE"
        ActivityManager.RunningAppProcessInfo.IMPORTANCE_PERCEPTIBLE -> "PERCEPTIBLE"
        ActivityManager.RunningAppProcessInfo.IMPORTANCE_SERVICE -> "SERVICE"
        ActivityManager.RunningAppProcessInfo.IMPORTANCE_CACHED -> "CACHED"
        ActivityManager.RunningAppProcessInfo.IMPORTANCE_GONE -> "GONE"
        else -> "unknown($value)"
    }

    fun exitReason(value: Int): String = when (value) {
        ApplicationExitInfo.REASON_LOW_MEMORY -> "LOW_MEMORY"
        ApplicationExitInfo.REASON_CRASH -> "CRASH"
        ApplicationExitInfo.REASON_CRASH_NATIVE -> "CRASH_NATIVE"
        ApplicationExitInfo.REASON_ANR -> "ANR"
        ApplicationExitInfo.REASON_USER_REQUESTED -> "USER_REQUESTED"
        ApplicationExitInfo.REASON_EXCESSIVE_RESOURCE_USAGE -> "EXCESSIVE_RESOURCE_USAGE"
        ApplicationExitInfo.REASON_FREEZER -> "FREEZER"
        else -> value.toString()
    }

    fun audioMode(value: Int): String = when (value) {
        AudioManager.MODE_NORMAL -> "NORMAL"
        AudioManager.MODE_RINGTONE -> "RINGTONE"
        AudioManager.MODE_IN_CALL -> "IN_CALL"
        AudioManager.MODE_IN_COMMUNICATION -> "IN_COMMUNICATION"
        else -> "unknown($value)"
    }

    fun deviceType(value: Int): String = when (value) {
        AudioDeviceInfo.TYPE_BUILTIN_SPEAKER -> "BUILTIN_SPEAKER"
        AudioDeviceInfo.TYPE_BUILTIN_EARPIECE -> "BUILTIN_EARPIECE"
        AudioDeviceInfo.TYPE_WIRED_HEADPHONES -> "WIRED_HEADPHONES"
        AudioDeviceInfo.TYPE_WIRED_HEADSET -> "WIRED_HEADSET"
        AudioDeviceInfo.TYPE_BLUETOOTH_A2DP -> "BLUETOOTH_A2DP"
        AudioDeviceInfo.TYPE_BLUETOOTH_SCO -> "BLUETOOTH_SCO"
        AudioDeviceInfo.TYPE_BLE_HEADSET -> "BLE_HEADSET"
        AudioDeviceInfo.TYPE_BLE_SPEAKER -> "BLE_SPEAKER"
        AudioDeviceInfo.TYPE_USB_DEVICE -> "USB_DEVICE"
        AudioDeviceInfo.TYPE_USB_HEADSET -> "USB_HEADSET"
        AudioDeviceInfo.TYPE_USB_ACCESSORY -> "USB_ACCESSORY"
        AudioDeviceInfo.TYPE_HDMI -> "HDMI"
        AudioDeviceInfo.TYPE_HEARING_AID -> "HEARING_AID"
        else -> "unknown($value)"
    }
}

internal class PlaybackStartupStallProbe {
    data class Leg(val mediaId: String?, val startedAtMs: Long, val baselinePosMs: Long)
    data class Sample(
        val mediaId: String?,
        val isPlaying: Boolean,
        val positionMs: Long,
        val playbackSpeed: Float = 1f,
    )

    private var active: Leg? = null
    private var earlyAdvance: Pair<String?, Long>? = null
    private var advancing = false
    private var probed = false
    private var lastProbePosMs: Long? = null
    private var job: Job? = null

    fun watch(
        scope: CoroutineScope,
        clock: () -> Long,
        mediaId: String?,
        baselinePosMs: Long,
        sample: () -> Sample?,
        onRecovery: (positionMs: Long) -> Unit = {},
        onStall: (elapsedMs: Long, positionMs: Long) -> Unit,
    ): Job? {
        val leg = start(mediaId, clock(), baselinePosMs) ?: return null
        return scope.launch {
            for (elapsedMs in listOf(2_000L, 5_000L)) {
                delay((leg.startedAtMs + elapsedMs - clock()).coerceAtLeast(0))
                val current = sample() ?: return@launch
                if (!probe(leg, current.mediaId, current.isPlaying, current.positionMs, elapsedMs, current.playbackSpeed)) {
                    if (leg === active && advancing && probed) onRecovery(current.positionMs)
                    return@launch
                }
                onStall(elapsedMs, current.positionMs)
            }
        }.also { job = it }
    }

    fun start(mediaId: String?, nowMs: Long, baselinePosMs: Long): Leg? {
        cancelWatch()
        val leg = Leg(mediaId, nowMs, baselinePosMs.coerceAtLeast(0L))
        active = leg
        advancing = earlyAdvance?.let { (id, time) -> id == mediaId && time <= nowMs } == true
        earlyAdvance = null
        probed = false
        lastProbePosMs = null
        return leg.takeUnless { advancing }
    }

    fun reset() {
        cancelWatch()
        active = null
        earlyAdvance = null
        advancing = false
        probed = false
        lastProbePosMs = null
    }

    fun probe(
        leg: Leg,
        currentMediaId: String?,
        isPlaying: Boolean,
        currentPositionMs: Long,
        elapsedMs: Long = 2_000L,
        playbackSpeed: Float = 1f,
    ): Boolean {
        if (leg !== active || currentMediaId != leg.mediaId || !isPlaying || advancing) return false
        val speed = playbackSpeed.takeIf { it.isFinite() && it > 0f }?.coerceIn(0.25f, 4f) ?: 1f
        // Pre-resume buffer skipping in DefaultAudioSink can snap currentPosition forward by
        // ~1 audio frame while AudioTrack stays frozen; require real playback progress.
        val minFromBaseline = (elapsedMs.coerceAtLeast(0L) * speed * 0.35f).toLong().coerceAtLeast(MIN_ADVANCE_MS)
        val previousProbePos = lastProbePosMs
        val movedFromBaseline = currentPositionMs - leg.baselinePosMs >= minFromBaseline
        val movedSincePreviousProbe = previousProbePos != null && currentPositionMs - previousProbePos >= MIN_ADVANCE_MS
        if (movedFromBaseline || movedSincePreviousProbe) {
            advancing = true
            return false
        }
        lastProbePosMs = currentPositionMs
        probed = true
        return true
    }

    fun advance(mediaId: String?, timeMs: Long): Boolean? {
        val leg = active
        if (leg == null) {
            earlyAdvance = mediaId to timeMs
            return null
        }
        if (mediaId != leg.mediaId || timeMs < leg.startedAtMs || advancing) return null
        advancing = true
        cancelWatch()
        return probed
    }

    private fun cancelWatch() {
        job?.cancel()
        job = null
    }

    companion object {
        internal const val MIN_ADVANCE_MS = 250L
    }
}

internal class AudioTrackLifecycleTracker {
    private var activeCount = 0
    private var lastInitializedAtMs: Long? = null

    fun onInitialized(nowMs: Long) {
        activeCount++
        lastInitializedAtMs = nowMs
    }

    fun onReleased() {
        if (activeCount > 0) activeCount--
        if (activeCount == 0) lastInitializedAtMs = null
    }

    fun reset() {
        activeCount = 0
        lastInitializedAtMs = null
    }

    fun describe(nowMs: Long): String {
        val initializedAt = lastInitializedAtMs
        return if (activeCount > 0 && initializedAt != null) {
            "active(count=$activeCount,ageMs=${(nowMs - initializedAt).coerceAtLeast(0)})"
        } else {
            "none"
        }
    }
}

internal enum class StartupTransportOutcome(val label: String) {
    LOCKED_PARTY("locked-party"),
    DEFERRED_PARTY("deferred-party"),
    CAST("cast"),
    LOCAL("local"),
}
