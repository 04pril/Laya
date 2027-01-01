package com.music.laya.data

import com.music.laya.data.model.Song
import com.music.laya.data.settings.AppSettings
import com.music.laya.data.settings.AppSettingsHost
import com.russhwolf.settings.MapSettings
import kotlinx.coroutines.runBlocking
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class TrackSessionLogTest {
    @AfterTest
    fun tearDown() {
        TrackLog.setSessionRecording(false)
    }

    @Test
    fun defaultOffDoesNotRecordAndAppSettingsDrivesSessionRecording() = runBlocking {
        val store = MapSettings()
        AppSettings.init(store, AppSettingsHost())
        assertFalse(AppSettings.continuousSessionLog.value)
        assertFalse(TrackLog.isSessionRecording())

        TrackLog.i("Test", "off-line-should-not-enter-session", about = "vid-off")
        assertEquals(0, TrackLog.sessionLineCount())
        assertFalse(TrackLog.forSession().contains("off-line-should-not-enter-session"))

        AppSettings.setContinuousSessionLog(true)
        assertTrue(AppSettings.continuousSessionLog.value)
        assertTrue(store.getBoolean("continuous_session_log", false))
        assertTrue(TrackLog.isSessionRecording())

        TrackLog.w("Zarz", "HTTP 428 pre-trigger", about = "vid-1")
        assertTrue(TrackLog.forSession().contains("[vid-1] HTTP 428 pre-trigger"))

        // Persisted setting re-enables session recording on next launch.
        TrackLog.setSessionRecording(false)
        AppSettings.init(store, AppSettingsHost())
        assertTrue(AppSettings.continuousSessionLog.value)
        assertTrue(TrackLog.isSessionRecording())

        AppSettings.setContinuousSessionLog(false)
        assertFalse(TrackLog.isSessionRecording())
        assertEquals(0, TrackLog.sessionLineCount())
    }

    @Test
    fun continuousSessionLogKeepsEarlierTracksAndAuthEventsInOrder() = runBlocking {
        TrackLog.setSessionRecording(true)
        TrackLog.onTrackStarted("track-a")
        TrackLog.w("Zarz", "tidal-web: HTTP 428 triggered on track A", about = "track-a")
        TrackLog.w("Zarz", "qobuz: HTTP 429 cooldown 120000ms", about = null)
        TrackLog.onTrackStarted("track-b")
        TrackLog.i("IosPlayer", "switched to track B", about = "track-b")

        val sessionLog = TrackLog.forSession()
        val idxA = sessionLog.indexOf("[track-a] tidal-web: HTTP 428 triggered on track A")
        val idxCooldown = sessionLog.indexOf("qobuz: HTTP 429 cooldown 120000ms")
        val idxStartB = sessionLog.indexOf("[track-b] Track started")
        val idxB = sessionLog.indexOf("[track-b] switched to track B")
        assertTrue(idxA >= 0)
        assertTrue(idxCooldown > idxA)
        assertTrue(idxStartB > idxCooldown)
        assertTrue(idxB > idxStartB)

        // Existing per-track export remains scoped to the requested track.
        val songB = Song(videoId = "track-b", title = "Track B", artist = "Artist", thumbnailUrl = null)
        val trackBLog = TrackLog.forTrack(songB, stats = null)
        assertTrue(trackBLog.contains("switched to track B"))
        assertFalse(trackBLog.contains("HTTP 428 triggered on track A"))

        TrackLog.clearSessionLog()
        val cleared = TrackLog.forSession()
        assertFalse(cleared.contains("HTTP 428 triggered on track A"))
        assertTrue(cleared.contains("Session log cleared"))
        assertEquals(1, TrackLog.sessionLineCountFlow.value)
    }

    @Test
    fun sessionLogRedactsPrivateTrackScopesOnStartAndDiagnosticLines() = runBlocking {
        TrackLog.setSessionRecording(true)
        val ids = listOf(
            "webdav:https://user:pass@nas.example/private/Music/track.flac",
            "SMB://nas.example/private/Music/track.flac",
            "http://localhost:8080/private/Music/track.flac",
            "https://nas.example/private/Music/track.flac",
            "file:///private/Music/track.flac",
            "content://media/private/Music/track.flac",
            "/private/Music/track.flac",
            """C:\private\Music\track.flac""",
        )
        ids.forEach { id ->
            TrackLog.onTrackStarted(id)
            TrackLog.d("Test", "Private track diagnostic", about = id)
        }

        val exported = TrackLog.forSession()
        assertEquals(ids.size, exported.lineSequence().count { it.endsWith("[<redacted>] Track started") })
        assertEquals(ids.size, exported.lineSequence().count { it.endsWith("[<redacted>] Private track diagnostic") })
        assertFalse(exported.contains("nas.example"))
        assertFalse(exported.contains("localhost:8080"))
        assertFalse(exported.contains("track.flac"))
    }

    @Test
    fun sessionLogRedactsSensitiveTokensUrlsAndBotguardPayloads() = runBlocking {
        TrackLog.setSessionRecording(true)
        val countBefore = TrackLog.sessionLineCountFlow.value
        TrackLog.d("QuickJS", "fetch https://user:secret@module-host.example/signed-path/audio.flac?token=secret-query-123#frag", about = "vid-sec")
        TrackLog.d("QuickJS", "upper HTTPS://UPPER-HOST.EXAMPLE/signed-upper/audio.flac?sig=upper-sig", about = "vid-sec")
        TrackLog.d("Auth", "Authorization: Basic fixture-basic-cred", about = "vid-sec")
        TrackLog.d("Auth", """Authorization: Digest username="u", realm="r", response="digest-secret-999"""", about = "vid-sec")
        TrackLog.d("Auth", "Authorization: Bearer super-secret-jwt", about = "vid-sec")
        TrackLog.d("Auth", "Cookie: first=A; second=fixture-cookie-2", about = "vid-sec")
        TrackLog.d("Auth", """Set-Cookie: sid="quoted-cookie-secret"; Path=/; HttpOnly""", about = "vid-sec")
        TrackLog.d("Auth", """{"Cookie": "first=A; second=json-cookie-2", "Authorization": "Basic json-basic", "ok": true}""", about = "vid-sec")
        val longTruncatedJson = """{"Cookie": "sid=TRUNCATED_SID_SECRET; prefs=${"x".repeat(2500)}"}"""
        TrackLog.d("Auth", longTruncatedJson, about = "vid-sec")
        TrackLog.d("PoToken", "botguardResponse: AAAA_SECRET_BOTGUARD_PAYLOAD_999", about = null)
        TrackLog.d("Tidal", "POST /dl/tid -> http://127.0.0.1:49152/tidal/index.m3u8", about = "vid-sec")

        assertEquals(countBefore + 11, TrackLog.sessionLineCountFlow.value)
        val exported = TrackLog.forSession()
        assertTrue(exported.contains("fetch https://<redacted>"))
        assertTrue(exported.contains("upper HTTPS://<redacted>"))
        assertTrue(exported.contains(""""ok": true"""))
        assertTrue(exported.contains("POST /dl/tid -> http://127.0.0.1:49152/tidal/index.m3u8"))
        assertFalse(exported.contains("module-host.example"))
        assertFalse(exported.contains("UPPER-HOST.EXAMPLE"))
        assertFalse(exported.contains("signed-path"))
        assertFalse(exported.contains("signed-upper"))
        assertFalse(exported.contains("user:secret"))
        assertFalse(exported.contains("secret-query-123"))
        assertFalse(exported.contains("upper-sig"))
        assertFalse(exported.contains("fixture-basic-cred"))
        assertFalse(exported.contains("digest-secret-999"))
        assertFalse(exported.contains("super-secret-jwt"))
        assertFalse(exported.contains("first=A"))
        assertFalse(exported.contains("fixture-cookie-2"))
        assertFalse(exported.contains("quoted-cookie-secret"))
        assertFalse(exported.contains("json-cookie-2"))
        assertFalse(exported.contains("json-basic"))
        assertFalse(exported.contains("TRUNCATED_SID_SECRET"))
        assertFalse(exported.contains("AAAA_SECRET_BOTGUARD_PAYLOAD_999"))
    }
}
