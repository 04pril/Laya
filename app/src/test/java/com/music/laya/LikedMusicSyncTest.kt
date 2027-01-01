package com.music.laya

import com.music.laya.data.LikeState
import com.music.laya.data.YtMusicRepository
import com.music.laya.data.YtMusicRepository.SongPage
import com.music.laya.data.canvas.SpotifyToken
import com.music.laya.data.innertube.Innertube
import com.music.laya.data.innertube.InnertubeParser
import com.music.laya.data.innertube.UploadedTracks
import com.music.laya.data.model.LikeStatus
import com.music.laya.data.model.PRIVATELY_OWNED_TRACK
import com.music.laya.data.model.Song
import com.music.laya.data.settings.AppSettings
import com.music.laya.data.spotify.SpotifyAccount
import com.music.laya.data.spotify.SpotifyAccount.LikeSync
import com.music.laya.data.spotify.SpotifyLibrary
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.yield
import kotlinx.serialization.json.Json
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * The liked-music sync behind issue #219: a liked collection larger than one
 * page (or than the old ten-page cap) must still have every id recognised as
 * liked, without holding the library page open, and a track menu that says
 * nothing about a rating must never downgrade a LIKE already known.
 */
class LikedMusicSyncTest {

    private fun song(id: String) = Song(videoId = id, title = "t", artist = "a", thumbnailUrl = null)

    private fun songs(n: Int, offset: Int): List<Song> =
        List(n) { song("v${offset + it}") }

    /** Also loads Innertube and its HTTP client here, outside the timed test. */
    @Before
    fun signedOut() {
        Innertube.cookie = null
    }

    @After
    fun tearDown() {
        LikeState.clear()
        Innertube.cookie = null
        SpotifyLibrary.auth = null
        AppSettings.spotifyLikeSync.value = false
        AppSettings.spotifySpdcToken.value = ""
    }

    // ---- A. Pagination beyond the old 1000-song (10 page) boundary ---------

    @Test
    fun `liked sync follows continuations past the old ten page cap`() = runBlocking {
        LikeState.clear()
        val pageCount = 12
        val perPage = 100
        val pages = LinkedHashMap<String, SongPage>()
        for (p in 0 until pageCount) {
            val token = "page-$p"
            val next = if (p == pageCount - 1) null else "page-${p + 1}"
            pages[token] = SongPage(songs = songs(perPage, p * perPage), continuation = next)
        }

        YtMusicRepository.syncLikedMusic("page-0") { pages[it] }

        // Every id across every page — well past the old MAX_PAGES=10 — must
        // be recognised as liked, not just the first ten pages' worth.
        val liked = LikeState.overrides.value
        assertEquals(pageCount * perPage, liked.size)
        assertEquals(pageCount * perPage, liked.values.count { it == LikeStatus.LIKE })
        assertTrue(liked.containsKey("v${pageCount * perPage - 1}"))
    }

    @Test
    fun `liked sync stops when a continuation points back at a page already read`() = runBlocking {
        LikeState.clear()
        val pages = LinkedHashMap<String, SongPage>()
        pages["t0"] = SongPage(songs = songs(3, 0), continuation = "t1")
        pages["t1"] = SongPage(songs = songs(3, 3), continuation = "t0")
        var calls = 0

        // "t0" points to "t1", which points back to "t0" — a malformed or
        // buggy feed. Without the repeat guard this spins forever; with it,
        // the loop ends the moment a token it has already consumed comes
        // back around, instead of running until cancelled from outside.
        val job = launch {
            YtMusicRepository.syncLikedMusic("t0") { calls++; pages[it] }
        }
        withTimeout(1000) { job.join() }

        assertEquals(2, calls)
        assertEquals(setOf("v0", "v1", "v2", "v3", "v4", "v5"), LikeState.overrides.value.keys)
    }

    // ---- D. Continuation exhaustion -----------------------------------------

    @Test
    fun `liked sync stops when the continuation runs dry`() = runBlocking {
        LikeState.clear()
        val pages = LinkedHashMap<String, SongPage>()
        pages["t0"] = SongPage(songs = songs(3, 0), continuation = "t1")
        pages["t1"] = SongPage(songs = songs(3, 3), continuation = null)
        var calls = 0

        YtMusicRepository.syncLikedMusic("t0") {
            calls++
            pages[it]
        }

        // Two pages consumed, then the null continuation ended the loop — no
        // attempt to read a page the feed never promised.
        assertEquals(2, calls)
        assertEquals(setOf("v0", "v1", "v2", "v3", "v4", "v5"), LikeState.overrides.value.keys)
    }

    @Test
    fun `liked sync is a no-op with no continuation`() = runBlocking {
        LikeState.clear()
        var calls = 0
        YtMusicRepository.syncLikedMusic(null) { calls++; error("never called") }
        assertEquals(0, calls)
        assertTrue(LikeState.overrides.value.isEmpty())
    }

    // ---- Performance: first page is ready before the sync finishes ----------

    /**
     * The Library tab must show its first page without waiting for the whole
     * liked collection. In the app that ordering is: [fetchLibrary] builds the
     * page from Liked Music's first page, seeds it, then launches the
     * continuation sync in `viewModelScope` without awaiting it. Here the
     * background sync is held open on its next continuation while the first
     * page's ids are already visible — the sync finishing later is exactly what
     * lets the UI paint while the background catches up.
     */
    @Test
    fun `first page is seeded while background sync is still in flight`() = runBlocking {
        LikeState.clear()
        val gate = CompletableDeferred<SongPage?>()

        // Background: the continuation sync, blocked on its next page. It must
        // not be required to finish before the first page is usable.
        val background = launch { YtMusicRepository.syncLikedMusic("t0") { gate.await() } }
        try {
            // Foreground: what fetchLibrary does with the first page — seed it
            // and render it — completes while the background sync is suspended.
            yield()
            val firstPageIds = setOf("v0", "v1", "v2")
            LikeState.seedLiked(firstPageIds)
            assertEquals(firstPageIds, LikeState.overrides.value.keys)
        } finally {
            // Always release the background job, even if an assertion above
            // failed, so runBlocking can't hang on a leaked suspension.
            if (!gate.isCompleted) gate.complete(SongPage(songs = songs(3, 3), continuation = null))
        }
        background.join()
        assertEquals(setOf("v0", "v1", "v2", "v3", "v4", "v5"), LikeState.overrides.value.keys)
    }

    // ---- Failure & cancellation should not crash or stall --------------------

    @Test
    fun `a failed continuation stops the sync without losing earlier ids`() = runBlocking {
        LikeState.clear()
        val pages = LinkedHashMap<String, SongPage>()
        pages["t0"] = SongPage(songs = songs(3, 0), continuation = "t1")

        YtMusicRepository.syncLikedMusic("t0") {
            // Once the continuation to t1 is refused, the loop ends quietly —
            // like the default `moreSongs(it).getOrNull()` returning null on a
            // failed request. IDs already seeded stay put.
            if (it == "t1") null else pages[it]
        }

        assertEquals(setOf("v0", "v1", "v2"), LikeState.overrides.value.keys)
    }

    @Test
    fun `cancelling the sync stops further pagination`() = runBlocking {
        LikeState.clear()
        val pages = LinkedHashMap<String, SongPage>()
        pages["t0"] = SongPage(songs = songs(3, 0), continuation = "t1")
        val reachedSecond = Channel<Unit>(1)

        val job = launch {
            YtMusicRepository.syncLikedMusic("t0") {
                if (it == "t1") {
                    reachedSecond.trySend(Unit)
                    yield()
                    SongPage(songs = songs(3, 3), continuation = "t2")
                } else pages[it]
            }
        }
        reachedSecond.receive()
        job.cancel()
        job.join()

        // The second page's ids must not have been seeded after cancellation.
        assertEquals(setOf("v0", "v1", "v2"), LikeState.overrides.value.keys)
    }

    /** A profile switch calls [LikeState.clear]; the old and new listeners share its one map. */
    @Test
    fun `a page landing after the listener switched is neither seeded nor followed`() = runBlocking {
        val oldPage = CompletableDeferred<SongPage>()
        val oldTokens = mutableListOf<String>()
        val oldSync = launch(start = CoroutineStart.UNDISPATCHED) {
            YtMusicRepository.syncLikedMusic("old-0") { token ->
                oldTokens += token
                if (token == "old-0") oldPage.await() else null
            }
        }
        try {
            assertEquals("the old page was requested", listOf("old-0"), oldTokens)
            LikeState.clear()
            YtMusicRepository.syncLikedMusic("new-0") { SongPage(songs = listOf(song("new")), continuation = null) }
        } finally {
            oldPage.complete(SongPage(songs = listOf(song("old")), continuation = "old-1"))
        }
        oldSync.join()

        assertEquals(mapOf("new" to LikeStatus.LIKE), LikeState.overrides.value)
        assertEquals(listOf("old-0"), oldTokens)
    }

    /** Validating a sign-in signs requests as it, and a refused one restores the cookie without a switch. */
    @Test
    fun `a page answered while a refused login was in force is not seeded`() = runBlocking {
        LikeState.clear()
        Innertube.cookie = "SAPISID=mine"

        YtMusicRepository.syncLikedMusic("t0") {
            Innertube.cookie = "SAPISID=refused"
            Innertube.cookie = "SAPISID=mine"
            SongPage(songs = songs(3, 0), continuation = null)
        }

        assertTrue(LikeState.overrides.value.isEmpty())
    }

    @Test
    fun `a refused rating is taken back from its own listener only`() {
        val old = LikeState.currentSession().listener
        LikeState.set("abc123", LikeStatus.LIKE)
        assertTrue(LikeState.rollBack("abc123", LikeStatus.LIKE, LikeStatus.INDIFFERENT, old))
        assertEquals(LikeStatus.INDIFFERENT, LikeState.overrides.value["abc123"])

        LikeState.clear()
        LikeState.set("abc123", LikeStatus.LIKE)
        assertFalse(LikeState.rollBack("abc123", LikeStatus.LIKE, LikeStatus.INDIFFERENT, old))
        assertEquals(LikeStatus.LIKE, LikeState.overrides.value["abc123"])
    }

    // ---- B. Missing like button means no stated rating ----------------------

    @Test
    fun `a row without a like button states no rating`() {
        val json = """
        {"contents":[{"playlistPanelVideoRenderer":{
          "videoId":"abc123",
          "menu":{"menuRenderer":{"items":[]}}
        }}]}
        """.trimIndent()

        val menu = InnertubeParser.parseSongMenu(Json.parseToJsonElement(json), "abc123")

        // Null, not INDIFFERENT: a missing button and a stated "no rating"
        // are different answers, and must not collapse into one.
        assertNull(menu?.likeStatus)
    }

    // ---- C. A stated LIKE is never overwritten by a silent menu -------------

    @Test
    fun `an existing like survives a menu that says nothing`() {
        LikeState.clear()
        LikeState.set("abc123", LikeStatus.LIKE)

        InnertubeParser.parseSongMenu(
            Json.parseToJsonElement(
                """{"contents":[{"playlistPanelVideoRenderer":{"videoId":"abc123"}}]}""",
            ),
            "abc123",
        )?.let { LikeState.rememberStated("abc123", it.likeStatus) }

        // The menu carried no rating (null), so the LIKE stays put.
        assertEquals(LikeStatus.LIKE, LikeState.overrides.value["abc123"])
    }

    @Test
    fun `a stated indifferent rating does not downgrade an existing like`() {
        LikeState.clear()
        LikeState.set("abc123", LikeStatus.LIKE)

        LikeState.rememberStated("abc123", LikeStatus.INDIFFERENT)

        assertEquals(LikeStatus.LIKE, LikeState.overrides.value["abc123"])
    }

    // ---- E. Spotify like sync never hears of an upload or a device file ------

    /** Turns like sync on and counts the requests to Spotify: each asks for a token first, and gets none here. */
    private fun countSpotifyRequests(): () -> Int {
        var requests = 0
        SpotifyLibrary.auth = SpotifyLibrary.Auth { requests++; null }
        AppSettings.spotifyLikeSync.value = true
        AppSettings.spotifySpdcToken.value = "token"
        return { requests }
    }

    private suspend fun syncLike(
        videoId: String,
        liked: Boolean,
        song: Song? = null,
        account: Any? = SpotifyToken.accountIdentity(),
    ) = SpotifyAccount.syncLike(videoId, liked, song, account)

    /** A catalogue song whose Spotify track is known, so the first token asked for is the one that saves it. */
    private fun matchedSong(id: String) =
        song(id).copy(albumId = "MPREb_public", setVideoId = "spotify:track:0123456789ABCDEFGHIJKL")

    @Test
    fun `a heart tapped before the Spotify account left is not sent for the next sign-in`() = runBlocking {
        val requests = countSpotifyRequests()
        val tapped = SpotifyToken.accountIdentity()
        // The same account signing in again is another sign-in too.
        SpotifyToken.invalidate()

        val song = matchedSong("accountSw01")
        assertEquals(LikeSync.OFF, syncLike(song.videoId, liked = true, song = song, account = tapped))
        assertEquals(0, requests())
    }

    @Test
    fun `a Spotify account leaving while its token is fetched ends the like there`() = runBlocking {
        val requests = countSpotifyRequests()
        val countOnly = SpotifyLibrary.auth!!
        SpotifyLibrary.auth = SpotifyLibrary.Auth { SpotifyToken.invalidate(); countOnly.tokens() }

        val song = matchedSong("accountSw02")
        assertEquals(LikeSync.OFF, syncLike(song.videoId, liked = true, song = song))
        assertEquals(1, requests())
    }

    @Test
    fun `an upload recorded by the liked check never reaches Spotify, even by id alone`() = runBlocking {
        val requests = countSpotifyRequests()
        val upload = song("uploadSeen1").copy(videoType = PRIVATELY_OWNED_TRACK)

        SpotifyAccount.checkLiked(upload)

        assertEquals(LikeSync.PRIVATE, syncLike(upload.videoId, liked = true))
        assertEquals(LikeSync.PRIVATE, syncLike(upload.videoId, liked = false))
        // A copy of the row that lost the marker, public link and all.
        val unmarked = song(upload.videoId).copy(albumId = "MPREb_public")
        SpotifyAccount.checkLiked(unmarked)
        assertEquals(LikeSync.PRIVATE, syncLike(upload.videoId, liked = true, song = unmarked))
        assertFalse(SpotifyAccount.mirrorsLikes(unmarked))
        assertEquals(0, requests())
    }

    @Test
    fun `an upload no liked check recorded never reaches Spotify`() = runBlocking {
        val requests = countSpotifyRequests()
        val upload = song("uploadNew01").copy(videoType = PRIVATELY_OWNED_TRACK)
        assertEquals(LikeSync.PRIVATE, syncLike(upload.videoId, liked = true, song = upload))

        UploadedTracks.mark("uploadNew02")
        try {
            assertEquals(LikeSync.PRIVATE, syncLike("uploadNew02", liked = true))
        } finally {
            UploadedTracks.forget("uploadNew02")
        }
        assertEquals(0, requests())
    }

    @Test
    fun `a file on the device never reaches Spotify`() = runBlocking {
        val requests = countSpotifyRequests()
        for (id in listOf("content://media/external/audio/media/7", "local:file:a.mp3", "device-audio:1", "webdav:https://nas/a.mp3")) {
            val file = song(id)
            SpotifyAccount.checkLiked(file)
            assertEquals(id, LikeSync.PRIVATE, syncLike(id, liked = true))
            assertEquals(id, LikeSync.PRIVATE, syncLike(id, liked = true, song = file))
            assertFalse(id, SpotifyAccount.mirrorsLikes(file))
        }
        assertEquals(0, requests())
    }

    @Test
    fun `a downloaded catalogue song still syncs`() = runBlocking {
        val requests = countSpotifyRequests()
        val downloaded = song("catalogue01").copy(albumId = "MPREb_public", localUri = "content://media/external/audio/media/8")
        assertTrue(SpotifyAccount.mirrorsLikes(downloaded))
        // Refused for want of a token, which only a request asks for.
        assertEquals(LikeSync.FAILED, syncLike(downloaded.videoId, liked = true, song = downloaded))
        assertTrue(requests() > 0)
    }

    @Test
    fun `adding an upload to a Spotify playlist still looks it up`() = runBlocking {
        val requests = countSpotifyRequests()
        val upload = song("uploadAdd01").copy(videoType = PRIVATELY_OWNED_TRACK)
        assertTrue(runCatching { SpotifyAccount.add("playlist", listOf(upload)) }.isFailure)
        assertTrue(requests() > 0)
    }
}
