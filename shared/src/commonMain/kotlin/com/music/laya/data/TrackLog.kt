package com.music.laya.data

import com.music.laya.data.model.Song
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.withContext
import com.music.laya.platform.ConcurrentMap
import com.music.laya.platform.aboutContext
import com.music.laya.platform.currentAbout
import com.music.laya.platform.currentTimeMillis
import com.music.laya.platform.localOffsetMillis
import kotlinx.atomicfu.locks.SynchronizedObject
import kotlinx.atomicfu.locks.synchronized
import kotlin.concurrent.Volatile
import kotlin.coroutines.CoroutineContext

/**
 * The app's own record of how each track came to be playing, as text you can
 * paste somewhere.
 *
 * Diagnosing why a track played from the wrong source, at the wrong bitrate,
 * or not at all has meant plugging the phone in and reading `adb logcat` — and
 * the answer is usually in a stretch lasting a few seconds that has already
 * scrolled past by the time anyone notices something sounded wrong. This keeps
 * that stretch.
 *
 * ### Why not read logcat
 *
 * The obvious implementation shells out to `logcat`, and it works. But from
 * Android 13 an app that does so trips a system consent dialog — *"Allow
 * Laya to access all device logs?"* — which appears whenever the process
 * happens to spawn, asks for far more than this needs, and puts every other
 * app's output within reach of a paste made from a music player. None of that
 * is a reasonable price for a debug button.
 *
 * So the lines are kept here on the way past instead. Nothing is read back
 * from the system, no permission is involved, no dialog can appear, and what
 * ends up on the clipboard is only ever what this app itself wrote.
 *
 * ### What gets kept
 *
 * Only the paths that decide how a track plays: the resolver, the module
 * sandbox, the source ladder, the cache and the player. Deliberately not the
 * feeds, the artwork, the lyrics or the library — a paste that includes
 * everything is one nobody reads to the end of, and none of it has ever been
 * the answer to "why did this song sound wrong".
 *
 * ### Which lines are whose
 *
 * Every line is filed against the track it is about, and reading the log back
 * is a question about a track rather than about a stretch of time — see
 * [about] and [forTrack]. This app does most of a track's work nowhere near
 * the moment that track is playing: it is resolved while the one before it
 * plays, and the first seconds of every track are spent resolving the *next*
 * one. So "the last thirty seconds of log" is never the same thing as "this
 * song's story", and asking for one by way of the other pastes the wrong
 * song's log almost every time.
 *
 * Call [d], [w] and [e] exactly where `Log.d`/`w`/`e` would go; they forward
 * to logcat as well, so `adb logcat -s Laya` is unchanged.
 */
object TrackLog {
    /**
     * Where each line is echoed as it is logged — logcat on the phone's debug
     * builds, the desktop's own log. The held lines are recorded regardless.
     */
    @Volatile
    var echo: ((level: Char, tag: String, message: String, error: Throwable?) -> Unit)? = null

    /** The exported header's line on which sources may stand in for YouTube, where there is one. */
    @Volatile
    var sourcesLine: () -> String? = { null }

    /** The platform's own closing lines for an exported log's header — the build, the device. */
    @Volatile
    var headerLines: () -> List<String> = { emptyList() }


    // ── Writing ─────────────────────────────────────────────────────────────

    // logcat is only worth writing to in a debug build — nothing in prod ever
    // reads it (see the class doc), so a release build skips straight to
    // record(), which is what Copy Log actually depends on.

    fun d(tag: String, message: String, about: String? = currentAbout()) {
        echo?.invoke('D', tag, message, null)
        record('D', message, about)
    }

    fun i(tag: String, message: String, about: String? = currentAbout()) {
        echo?.invoke('I', tag, message, null)
        record('I', message, about)
    }

    fun w(tag: String, message: String, about: String? = currentAbout()) {
        echo?.invoke('W', tag, message, null)
        record('W', message, about)
    }

    fun w(tag: String, message: String, error: Throwable, about: String? = currentAbout()) {
        echo?.invoke('W', tag, message, error)
        record('W', "$message\n${error.stackTraceToString()}", about)
    }

    fun e(tag: String, message: String, about: String? = currentAbout()) {
        echo?.invoke('E', tag, message, null)
        record('E', message, about)
    }

    fun e(tag: String, message: String, error: Throwable, about: String? = currentAbout()) {
        echo?.invoke('E', tag, message, error)
        record('E', "$message\n${error.stackTraceToString()}", about)
    }

    // ── Whose line is it ────────────────────────────────────────────────────

    /**
     * A coroutine context that files everything logged inside it against [id].
     *
     *     scope.async(Dispatchers.IO + TrackLog.about(videoId)) { … }
     *
     * The alternative is passing an id down to every call that logs, and the
     * lines worth having are exactly the ones furthest from anyone who knows
     * which track they are for: a fetch inside a QuickJS export inside a module
     * search inside a source ladder. None of those layers has any other use for
     * a track id, and threading one through all of them to serve a debug button
     * would be a worse trade than the button is worth.
     *
     * Carried as a [kotlinx.coroutines.ThreadContextElement] rather than a bare
     * thread local because that work hops threads constantly —
     * `withContext(IO)` for a fetch, `Dispatchers.Default` for the JS engine —
     * and this follows it, including into every child coroutine.
     */
    fun about(id: String?): CoroutineContext = aboutContext(id)

    private class Line(val at: Long, val level: Char, val text: String, val track: String?, val diagnostic: Boolean)

    private val lines = ArrayDeque<Line>()

    /** Total characters held, so the buffer is bounded by size rather than by count. */
    private val lock = SynchronizedObject()

    private var held = 0

    // Opt-in continuous session buffer (off by default): keeps multi-track history
    // across the current app run so earlier auth/429 triggers aren't lost on later tracks.
    private var sessionRecording = false
    private var sessionStartedAt: Long? = null
    private val sessionLines = ArrayDeque<Line>()
    private var sessionHeld = 0
    private var sessionDropped = 0
    private val _sessionLineCount = MutableStateFlow(0)
    val sessionLineCountFlow: StateFlow<Int> = _sessionLineCount.asStateFlow()

    fun isSessionRecording(): Boolean = synchronized(lock) { sessionRecording }

    fun setSessionRecording(enabled: Boolean) {
        synchronized(lock) {
            if (enabled == sessionRecording) return
            sessionRecording = enabled
            if (enabled) {
                val now = currentTimeMillis()
                sessionStartedAt = now
                sessionDropped = 0
                appendSessionLineLocked(Line(now, 'I', "Session log recording enabled", null, diagnostic = false))
            } else {
                sessionStartedAt = null
                sessionLines.clear()
                sessionHeld = 0
                sessionDropped = 0
                _sessionLineCount.value = 0
            }
        }
    }

    fun clearSessionLog() {
        synchronized(lock) {
            sessionLines.clear()
            sessionHeld = 0
            sessionDropped = 0
            if (sessionRecording) {
                val now = currentTimeMillis()
                sessionStartedAt = now
                appendSessionLineLocked(Line(now, 'I', "Session log cleared", null, diagnostic = false))
            } else {
                _sessionLineCount.value = 0
            }
        }
    }

    fun sessionLineCount(): Int = synchronized(lock) { sessionLines.size }

    private fun appendSessionLineLocked(line: Line) {
        sessionLines.addLast(line)
        sessionHeld += line.text.length
        while (sessionHeld > MAX_SESSION_CHARS && sessionLines.isNotEmpty()) {
            sessionHeld -= sessionLines.removeFirst().text.length
            sessionDropped += 1
        }
        _sessionLineCount.value = sessionLines.size
    }

    /**
     * Bounded by bytes rather than by line count: one `callExport result` line
     * carrying a search response is worth several hundred ordinary lines, and a
     * limit that counts them the same either wastes memory or throws away the
     * history that matters.
     */
    /** An event whose fields were selected for sharing. Never pass URLs, raw errors or headers here. */
    fun playbackDiagnostic(trackId: String, message: String) = record('I', message, trackId, diagnostic = true)

    fun playbackTimeline(trackId: String): List<String> = synchronized(lock) {
        lines.filter { it.diagnostic && it.track == trackId }.map { "${clock(it.at)} ${it.text}" }
    }

    private fun record(level: Char, message: String, about: String?, diagnostic: Boolean = false) {
        val text = if (message.length > MAX_LINE_CHARS) {
            message.take(MAX_LINE_CHARS) + "…(${message.length - MAX_LINE_CHARS} more)"
        } else {
            message
        }
        synchronized(lock) {
            val line = Line(currentTimeMillis(), level, text, about, diagnostic)
            lines.addLast(line)
            held += text.length
            while (held > MAX_HELD_CHARS && lines.isNotEmpty()) {
                held -= lines.removeFirst().text.length
            }
            if (sessionRecording) {
                appendSessionLineLocked(line)
            }
        }
    }

    // ── Reading ─────────────────────────────────────────────────────────────

    /**
     * Wall-clock times at which each track became the current one.
     *
     * Only a floor for tracks with no lines of their own, now that lines say
     * which track they are about: a track served whole from the disk cache is
     * resolved by nobody and would otherwise have no start at all.
     */
    private val startedAt = ConcurrentMap<String, Long>()

    fun onTrackStarted(videoId: String) {
        val now = currentTimeMillis()
        if (startedAt.size >= MAX_REMEMBERED) startedAt.clear()
        startedAt[videoId] = now
        synchronized(lock) {
            if (sessionRecording) {
                appendSessionLineLocked(Line(now, 'I', "Track started", videoId, diagnostic = false))
            }
        }
    }

    /**
     * The log for [song]: the lines about that track, plus the ones about
     * nothing in particular, from where its own story starts.
     *
     * Both halves of that are the fix for the same bug, and a plain time window
     * gets both of them wrong:
     *
     *  - **Where it starts.** A track is resolved while the track *before* it
     *    is still playing — that is what read-ahead is — so the resolve that
     *    decides its source, its bitrate and whether it plays at all sits
     *    minutes earlier than the moment the queue reached it. No window
     *    measured back from the selection reaches that.
     *  - **What is in it.** The first seconds of every track are spent
     *    resolving the next one, so a window running from the selection to now
     *    is largely the *following* song's story: its ladder, its client walk,
     *    its read-ahead. That is what a paste taken a few seconds into a track
     *    was almost entirely made of.
     *
     * Falling back to everything held is still the right way to be wrong for a
     * track nothing was ever filed against — one served whole from the disk
     * cache, or the track a cold start resumes on.
     */
    suspend fun forTrack(song: Song, stats: NerdStats.Snapshot?): String = withContext(Dispatchers.Default) {
        val held = synchronized(lock) { lines.toList() }
        val from = listOfNotNull(
            held.firstOrNull { it.track == song.videoId }?.at,
            startedAt[song.videoId]?.minus(LEAD_IN_MS),
        ).minOrNull()
        val since = held.filter { from == null || it.at >= from }
        val window = since.filter { it.track == null || it.track == song.videoId }
        header(song, stats, from, window.size, since.size - window.size) + "\n" +
            window.joinToString("\n") { "${clock(it.at)} ${it.level} ${sanitizeForExport(it.text)}" } +
            "\n"
    }

    private class SessionSnapshot(
        val lines: List<Line>,
        val started: Long?,
        val dropped: Int,
        val recording: Boolean,
    )

    /**
     * Full continuous session log recorded while [setSessionRecording] has been on.
     * Every line keeps its `[trackId]` tag when present so overlapping prefetches
     * and earlier-track auth/cooldown events stay distinguishable in one timeline.
     */
    suspend fun forSession(stats: NerdStats.Snapshot? = null): String = withContext(Dispatchers.Default) {
        val snap = synchronized(lock) {
            SessionSnapshot(
                lines = sessionLines.toList(),
                started = sessionStartedAt,
                dropped = sessionDropped,
                recording = sessionRecording,
            )
        }
        val header = buildString {
            appendLine("Laya session log")
            stats?.let { appendLine("playing: ${it.describe()}") }
            sourcesLine()?.let(::appendLine)
            val stateLabel = if (snap.recording) "recording" else "stopped"
            val droppedSuffix = if (snap.dropped > 0) ", ${snap.dropped} older lines dropped" else ""
            appendLine(
                "session ($stateLabel): ${snap.started?.let(::clock) ?: "not started"} → " +
                    "${clock(currentTimeMillis())} (${snap.lines.size} lines$droppedSuffix)",
            )
            headerLines().forEach(::appendLine)
        }
        if (snap.lines.isEmpty()) {
            header + "\nNo session log lines recorded yet.\n"
        } else {
            header + "\n" +
                snap.lines.joinToString("\n") { line ->
                    val scope = line.track?.let { "[${exportTrackId(it)}] " } ?: ""
                    "${clock(line.at)} ${line.level} $scope${sanitizeForExport(line.text)}"
                } + "\n"
        }
    }

    private fun exportTrackId(id: String): String =
        if (PRIVATE_TRACK_ID.containsMatchIn(id)) "<redacted>" else id

    fun sanitizeForExport(text: String): String {
        var out = URL_SENSITIVE_REGEX.replace(text) { m ->
            val scheme = m.groupValues[1]
            val host = m.groupValues[2]
            val path = m.groupValues[3]
            val hasQueryOrFragment = m.groupValues[4].isNotEmpty()
            val isLoopback = host == "127.0.0.1" || host.startsWith("127.0.0.1:") ||
                host.equals("localhost", ignoreCase = true) || host.startsWith("localhost:", ignoreCase = true)
            if (isLoopback) {
                if (hasQueryOrFragment) "$scheme://$host$path?<redacted>" else "$scheme://$host$path"
            } else {
                // Hide remote hosts and signed paths/queries so module bases and signed stream URLs never leak.
                "$scheme://<redacted>"
            }
        }
        out = JSON_SECRET_FIELD_REGEX.replace(out) { m -> "${m.groupValues[1]}<redacted>${m.groupValues[3]}" }
        out = AUTH_HEADER_REGEX.replace(out) { m -> "${m.groupValues[1]}<redacted>" }
        out = API_KEY_HEADER_REGEX.replace(out) { m -> "${m.groupValues[1]}<redacted>" }
        out = BEARER_TOKEN_REGEX.replace(out) { m -> "${m.groupValues[1]}<redacted>" }
        out = COOKIE_HEADER_REGEX.replace(out) { m -> "${m.groupValues[1]}<redacted>" }
        out = BOTGUARD_REGEX.replace(out) { m -> "${m.groupValues[1]}<redacted>" }
        return out
    }

    // ── The part that isn't the log ─────────────────────────────────────────

    /**
     * What the lines alone can't say: which build produced them, on what, and
     * what the player believed it was playing when the log was taken.
     *
     * @param elsewhere how many lines in the same stretch belonged to another
     *   track and were left out. Stated rather than silently dropped: it is the
     *   difference between "nothing happened" and "nothing happened *to this
     *   track*", and the two send a reader looking in opposite places.
     */
    private fun header(
        song: Song,
        stats: NerdStats.Snapshot?,
        from: Long?,
        count: Int,
        elsewhere: Int,
    ) = buildString {
        appendLine("Laya log — ${song.title} — ${song.artist}")
        appendLine("id=${exportTrackId(song.videoId)} duration=${song.durationText ?: "?"} album=${song.albumName ?: "?"}")
        appendLine("playing: ${stats.describe()}")
        sourcesLine()?.let(::appendLine)
        appendLine(
            "window: ${from?.let { clock(it) } ?: "everything held"} → " +
                "${clock(currentTimeMillis())} ($count lines" +
                (if (elsewhere > 0) ", $elsewhere for other tracks left out)" else ")"),
        )
        headerLines().forEach(::appendLine)
    }

    private fun NerdStats.Snapshot?.describe(): String {
        if (this == null) return "nothing reported"
        val measured = listOfNotNull(
            sourceName?.let { "via $it" },
            mimeType,
            bitDepth?.let { "$it-bit" },
            bitrateKbps?.let { "$it kbps" },
            sampleRateHz?.let { "$it Hz" },
            channels?.let { "${it}ch" },
        ).joinToString(" · ").ifEmpty { "nothing reported" }
        val promised = claimed?.summary?.let { " (source said: $it)" }.orEmpty()
        val tier = when {
            isHiRes -> " [Hi-Res Lossless]"
            isLossless -> " [Lossless]"
            isHiQuality -> " [Hi-Quality]"
            else -> ""
        }
        return measured + promised + tier
    }

    private fun clock(epochMs: Long): String {
        val t = (epochMs + localOffsetMillis(epochMs)).mod(86_400_000L)
        fun Long.p(n: Int) = toString().padStart(n, '0')
        return "${(t / 3_600_000).p(2)}:${(t / 60_000 % 60).p(2)}:${(t / 1000 % 60).p(2)}.${(t % 1000).p(3)}"
    }

    /**
     * How far back of a track's selection to reach when nothing was ever filed
     * against it — see [startedAt].
     *
     * Only a fallback now. It used to be the whole of the window, on the
     * reasoning that the resolve runs a moment before the player reports the
     * item as current; what it actually reaches back into is the *previous*
     * track's playback, and what the track being asked about spent it doing is
     * usually nothing.
     */
    private const val LEAD_IN_MS = 20_000L

    /** Roughly the last few tracks' worth, and small enough to hold without thinking about it. */
    private const val MAX_HELD_CHARS = 512_000

    /** Opt-in continuous session buffer cap (~4 MB) covering multi-hour listening runs. */
    private const val MAX_SESSION_CHARS = 4_000_000

    /** Enough for a stack trace or a search response's opening; not a whole catalogue page. */
    private const val MAX_LINE_CHARS = 2_000

    private const val MAX_REMEMBERED = 32

    private val PRIVATE_TRACK_ID = Regex("""(?i)^(?:[\\/]|(?:~|\.\.?)[\\/]|[a-z]:[\\/]|local:|device-audio:)|(?:webdav:|smb:|https?://|file:|content:)""")

    // Redacts remote URLs (host, signed path, userinfo, query/fragment) and auth/cookie headers or JSON fields.
    private val URL_SENSITIVE_REGEX = Regex("""(?i)(https?)://(?:[^/\s@]+@)?([^/\s?#"'<>]+)([^\s?#"'<>]*)([?#][^\s"'<>]*)?""")
    private val JSON_SECRET_FIELD_REGEX = Regex("""(?i)("(?:authorization|cookie|set-cookie|x-api-key|x-goog-api-key|ocp-apim-subscription-key|api[_-]?key|access[_-]?token|refresh[_-]?token|token)"\s*:\s*")([^"\\]*(?:\\.[^"\\]*)*)("?)""")
    private val AUTH_HEADER_REGEX = Regex("""(?i)\b(authorization\s*[:=]\s*)[^\r\n]+""")
    private val API_KEY_HEADER_REGEX = Regex("""(?i)\b((?:x-api-key|x-goog-api-key|ocp-apim-subscription-key)\s*[:=]\s*)[^\s,;"'}]+""")
    private val BEARER_TOKEN_REGEX = Regex("""(?i)\b(bearer\s+)[^\s,;"]+""")
    private val COOKIE_HEADER_REGEX = Regex("""(?i)\b((?:set-)?cookie\s*[:=]\s*)[^\r\n]+""")
    private val BOTGUARD_REGEX = Regex("""(?i)\b(botguardResponse\s*[:=]\s*)[^\r\n",}]+""")
}
