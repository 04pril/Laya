package com.music.laya.data.spotify

import com.music.laya.data.LikeState
import com.music.laya.data.canvas.SpotifyToken
import com.music.laya.data.innertube.Innertube
import com.music.laya.data.innertube.InnertubeParser
import com.music.laya.data.lyrics.param
import com.music.laya.data.model.PRIVATELY_OWNED_TRACK
import com.music.laya.data.model.Song
import com.music.laya.data.model.isPersonalUpload
import com.music.laya.data.settings.AppSettings
import com.music.laya.data.sources.SourceTrackKeys
import com.music.laya.data.sources.TrackMatcher
import com.music.laya.platform.HttpRequest
import com.music.laya.platform.HttpResponse
import com.music.laya.platform.NetHttp
import com.music.laya.platform.ioDispatcher
import io.ktor.http.URLBuilder
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.add
import kotlinx.serialization.json.addJsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject
import io.ktor.http.encodeURLPathPart
import com.music.laya.platform.currentTimeMillis
import kotlin.coroutines.cancellation.CancellationException
import kotlin.io.encoding.Base64
import kotlin.io.encoding.ExperimentalEncodingApi

/** The signed-in Spotify user, for the account button and for telling which playlists are theirs. */
/** [country] is the account's region (ISO code, e.g. "IN"), when Spotify says. */
@kotlinx.serialization.Serializable
data class SpotifyProfile(val id: String, val displayName: String, val imageUrl: String?, val country: String? = null)

fun spotifyTrackUri(trackId: String) = "spotify:track:$trackId"

private const val TRACK_URI_PREFIX = "spotify:track:"
private val TRACK_ID = Regex("[A-Za-z0-9]{22}")
private val YOUTUBE_VIDEO_ID = Regex("[A-Za-z0-9_-]{11}")

/** A real Spotify track id, as opposed to the positional keys a public playlist's rows get. */
fun isSpotifyTrackId(id: String) = TRACK_ID.matches(id)

/**
 * The per-entry id a Spotify playlist page stores on a row (in [Song.setVideoId]): the track uri, plus the entry's
 * uid when known, so one of several copies of a track can be removed alone. Null for a row with no real track id.
 */
fun spotifyRowId(trackId: String, uid: String? = null): String? =
    if (!isSpotifyTrackId(trackId)) null else spotifyTrackUri(trackId) + (uid?.let { "#$it" } ?: "")

/** The track id in a row id from [spotifyRowId] (or a bare track uri); null for anything else. */
fun spotifyTrackIdOfRow(rowId: String?): String? =
    rowId?.takeIf { it.startsWith(TRACK_URI_PREFIX) }?.removePrefix(TRACK_URI_PREFIX)?.substringBefore('#')
        ?.takeIf(::isSpotifyTrackId)

val SpotifyTrack.rowId: String? get() = spotifyRowId(id, uid)

/** A Spotify page's row before its YouTube match arrives — every platform's loader builds the same one. */
fun SpotifyTrack.asPendingSong() = Song(
    videoId = com.music.laya.data.model.SPOTIFY_PENDING_PREFIX + id,
    title = title,
    artist = artist,
    thumbnailUrl = imageUrl,
    durationText = durationMs.takeIf { it > 0 }?.let { "${it / 60000}:${(it / 1000 % 60).toString().padStart(2, '0')}" },
    albumName = album,
    setVideoId = rowId,
    localDateAddedSeconds = addedAtSeconds,
)

/** The YouTube Music version of this Spotify row, or a row marked missing. */
suspend fun SpotifyTrack.matchedRow(): Song {
    val match = try {
        SpotifyImporter.matchTrack(this)
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (_: Exception) {
        null
    }
    return match?.copy(
        thumbnailUrl = match.thumbnailUrl ?: imageUrl,
        setVideoId = rowId,
        localDateAddedSeconds = addedAtSeconds,
    ) ?: asPendingSong().copy(videoId = com.music.laya.data.model.SPOTIFY_MISSING_PREFIX + id)
}

/**
 * Finds every Spotify row's YouTube Music match, [parallelism] at a time, always taking next whichever unmatched row
 * comes first in [order] — the indices of [tracks] the page shows now, sorted and narrowed by its filter box (see
 * [com.music.laya.data.visibleOrder]). Re-read before each pick, so a page sorted or searched while matching resolves
 * what is on screen first, and only that: rows the filter hides wait until it is cleared. [onMatch] gets each
 * finished row (matched, or marked missing) and returns false once the page has closed; [active] says the same while
 * everything shown is done and the rest are waiting.
 */
suspend fun matchSpotifyRows(
    tracks: List<SpotifyTrack>,
    parallelism: Int,
    order: () -> List<Int>,
    active: () -> Boolean = { true },
    onMatch: (SpotifyTrack, Song) -> Boolean,
) = kotlinx.coroutines.coroutineScope {
    val claimed = BooleanArray(tracks.size)
    var claimedCount = 0
    val lock = kotlinx.coroutines.sync.Mutex()
    var current: List<Int>? = null
    var cursor = 0
    // The next index to match; DONE once every row is claimed, WAIT while the rest are hidden by the filter.
    suspend fun pick(): Int = lock.withLock {
        if (claimedCount == tracks.size) return@withLock DONE
        val o = order()
        if (o !== current) { current = o; cursor = 0 }
        while (cursor < o.size && claimed[o[cursor]]) cursor++
        o.getOrNull(cursor)?.also { claimed[it] = true; claimedCount++ } ?: WAIT
    }
    suspend fun next(): Int? {
        while (true) {
            when (val i = pick()) {
                DONE -> return null
                WAIT -> if (active()) kotlinx.coroutines.delay(300) else return null
                else -> return i
            }
        }
    }
    repeat(parallelism) {
        launch {
            while (true) {
                val track = tracks[next() ?: break]
                if (!onMatch(track, track.matchedRow())) break
            }
        }
    }
}

/**
 * The Spotify account as the rest of the app sees it: who is signed in, their playlists (cached for the Library and
 * the Add to playlist picker), and the edits Melo offers — add, remove, rename, delete, create. Reads use the same
 * web-player token as [SpotifyLibrary]; writes go to the Web API (api.spotify.com/v1) with that token.
 *
 * Laya's tracks are YouTube's, so adding one to a Spotify playlist first finds its Spotify counterpart with
 * [TrackMatcher], the matcher Laya already uses the other way round.
 */
object SpotifyAccount {
    private val _profile = MutableStateFlow<SpotifyProfile?>(null)
    val profile: StateFlow<SpotifyProfile?> = _profile.asStateFlow()
    private val _playlists = MutableStateFlow<List<SpotifyPlaylist>>(emptyList())
    /** Liked Songs first, then the library's playlists; empty while signed out. */
    val playlists: StateFlow<List<SpotifyPlaylist>> = _playlists.asStateFlow()
    private val _connected = MutableStateFlow(false)
    /** Signed in (a Spotify session is held), whether or not the profile call has succeeded yet. */
    val connected: StateFlow<Boolean> = _connected.asStateFlow()

    private const val API = "https://api.spotify.com/v1"
    private const val PLAYLIST_SERVICE = "https://spclient.wg.spotify.com/playlist/v2"
    private const val IMAGE_UPLOAD = "https://image-upload.spotify.com/v4/playlist"
    /** playlist4 `Op.Kind` values. */
    private const val ADD = 2
    private const val REM = 3
    /** Rows of the library list read to find one to delete; ponytail: one read, page it if anyone has more. */
    private const val ROOTLIST_READ = 5000
    /** Entries read to find one to remove, in one read so its position and the revision agree. */
    private const val PLAYLIST_READ = 10000
    private const val UPDATE_LIST_ATTRIBUTES = 6
    private val json = Json { ignoreUnknownKeys = true; isLenient = true }

    /** Reloads profile and playlists; called by each app when its Spotify sign-in changes. Signed out clears. */
    suspend fun refresh(connected: Boolean) {
        if (!connected) return clear()
        refreshLikedAccount()
        _connected.value = true
        if (_profile.value == null) _profile.value = cachedProfile()
        val session = AppSettings.spotifySpdcToken.value
        fun stillConnected() = _connected.value && session == AppSettings.spotifySpdcToken.value
        runCatching { me() }.onSuccess { fresh ->
            if (stillConnected() && fresh != _profile.value) {
                AppSettings.spotifyProfileCache = json.encodeToString(SpotifyProfile.serializer(), fresh)
                _profile.value = fresh
            }
        }
        if (!stillConnected()) return
        runCatching { SpotifyLibrary.playlists() }.onSuccess { if (stillConnected()) _playlists.value = it }
    }

    fun clear() {
        _connected.value = false
        _profile.value = null
        AppSettings.spotifyProfileCache = ""
        _playlists.value = emptyList()
        kotlinx.atomicfu.locks.synchronized(likedGuard) { resetLikedAccount(null) }
    }

    private fun cachedProfile(): SpotifyProfile? =
        AppSettings.spotifyProfileCache.takeIf { it.isNotBlank() }
            ?.let { runCatching { json.decodeFromString(SpotifyProfile.serializer(), it) }.getOrNull() }

    /** Whether the account may edit [playlist]: its own playlists and Liked Songs. */
    fun owns(playlist: SpotifyPlaylist): Boolean {
        if (playlist.id == SpotifyLibrary.LIKED_ID) return true
        val me = _profile.value ?: return false
        return playlist.ownerId?.let { it == me.id } ?: (playlist.owner == me.displayName)
    }

    /** [owns] for a page id (`spotify:playlist:…`). */
    fun ownsPage(browseId: String): Boolean =
        browseId.startsWith(SPOTIFY_PAGE_PREFIX) &&
            _playlists.value.firstOrNull { SPOTIFY_PAGE_PREFIX + it.id == browseId }?.let(::owns) == true

    // ── Writes ──────────────────────────────────────────────────────────────

    /**
     * What an add did: how many went in, the titles no Spotify counterpart was found for, and the track uri each
     * matched song went in as (by video id), which is a Spotify page row's per-entry id.
     */
    data class AddResult(val added: Int, val unmatched: List<String>, val uris: Map<String, String> = emptyMap())

    /** Adds [songs] to [playlistId] (or Liked Songs), matching each YouTube track to Spotify's first. */
    suspend fun add(
        playlistId: String,
        songs: List<Song>,
        account: Any? = SpotifyToken.accountIdentity(),
    ): AddResult = withContext(ioDispatcher) {
        val matched = songs.map { it to spotifyIdOf(it) }
        val ids = matched.mapNotNull { it.second }
        if (playlistId == SpotifyLibrary.LIKED_ID) {
            ids.chunked(50).forEach { setSaved(it, saved = true, account = account) }
        } else {
            ids.chunked(100).forEach { chunk ->
                playlistChange(playlistId, op(ADD) {
                    putJsonObject("add") {
                        put("addLast", true)
                        putJsonArray("items") { chunk.forEach { id -> addJsonObject { put("uri", spotifyTrackUri(id)) } } }
                    }
                }, account)
            }
        }
        AddResult(
            ids.size,
            matched.filter { it.second == null }.map { it.first.title },
            matched.mapNotNull { (song, id) -> id?.let { song.videoId to spotifyTrackUri(it) } }.toMap(),
        )
    }

    /**
     * Takes the rows [rowIds] (see [spotifyRowId]) out of [playlistId] or Liked Songs. In a playlist each row is one
     * entry, never every copy of its track; a row that can't be told apart from another copy fails instead.
     */
    suspend fun remove(
        playlistId: String,
        rowIds: List<String>,
        account: Any? = SpotifyToken.accountIdentity(),
    ) = withContext(ioDispatcher) {
        val trackIds = rowIds.map { spotifyTrackIdOfRow(it) ?: error("Not a Spotify playlist row: $it") }
        if (playlistId == SpotifyLibrary.LIKED_ID) {
            trackIds.chunked(50).forEach { setSaved(it, saved = false, account = account) }
        } else {
            rowIds.zip(trackIds).forEach { (rowId, trackId) ->
                removeEntry(playlistId, spotifyTrackUri(trackId), rowId.substringAfter('#', "").ifEmpty { null }, account)
            }
        }
    }

    private suspend fun removeEntry(playlistId: String, uri: String, uid: String?, account: Any?) {
        val path = "/playlist/${playlistId.encodeURLPathPart()}"
        // A REM names its row by position, so the position and the revision come from the same read.
        val page = playlistService(
            "GET", "$path?decorate=revision&from=0&length=$PLAYLIST_READ", null, SpotifyLibrary.authHeaders(account),
        )
        val items = page["contents"]?.jsonObject?.get("items")?.jsonArray.orEmpty().map { it.jsonObject }
        val at = spotifyEntryIndex(items, uri, uid) ?: error("That entry couldn't be found in the Spotify playlist")
        removeAt(path, page.str("revision"), at, uri, _profile.value?.id, account)
    }

    private suspend fun removeAt(
        path: String,
        revision: String?,
        at: Int,
        uri: String,
        user: String?,
        account: Any? = SpotifyToken.accountIdentity(),
    ) {
        playlistService("POST", "$path/changes", buildJsonObject {
            revision?.let { put("baseRevision", it) }
            putJsonArray("deltas") {
                addJsonObject {
                    putJsonArray("ops") {
                        add(op(REM) {
                            putJsonObject("rem") {
                                put("fromIndex", at)
                                put("length", 1)
                                putJsonArray("items") { addJsonObject { put("uri", uri) } }
                            }
                        })
                    }
                    putJsonObject("info") {
                        user?.let { put("user", it) }
                        put("timestamp", currentTimeMillis().toString())
                    }
                }
            }
            put("wantResultingRevisions", false)
            put("wantSyncResult", false)
        }, SpotifyLibrary.authHeaders(account))
    }

    suspend fun rename(playlistId: String, name: String) = withContext(ioDispatcher) {
        playlistChange(playlistId, nameOp(name))
        _playlists.value = _playlists.value.map { if (it.id == playlistId) it.copy(name = name) else it }
    }

    /**
     * Spotify has no delete: a playlist is taken out of the library (the rootlist), as the web player does, which for
     * its owner is deleting it. The Web API's unfollow is rate-limited for this token, see [create].
     */
    suspend fun delete(playlistId: String) = withContext(ioDispatcher) {
        val me = _profile.value ?: me().also { _profile.value = it }
        val uri = "spotify:playlist:$playlistId"
        val path = "/user/${me.id.encodeURLPathPart()}/rootlist"
        // A REM names its row by position, so the position and the revision come from the same read.
        val page = playlistService("GET", "$path?decorate=revision&from=0&length=$ROOTLIST_READ", null)
        val at = page["contents"]?.jsonObject?.get("items")?.jsonArray
            ?.indexOfFirst { it.jsonObject.str("uri") == uri }
            ?.takeIf { it >= 0 } ?: error("That playlist isn't in the Spotify library")
        removeAt(path, page.str("revision"), at, uri, me.id)
        _playlists.value = _playlists.value.filterNot { it.id == playlistId }
    }

    /**
     * A new playlist named [name], public or private, with [songs] matched and added and [coverJpeg] (see
     * [setCover]) as its picture. Returns it. A cover Spotify refuses fails the call after the playlist exists, so
     * the caller can say the playlist was made without it.
     */
    suspend fun create(
        name: String,
        public: Boolean = false,
        songs: List<Song> = emptyList(),
        coverJpeg: ByteArray? = null,
    ): SpotifyPlaylist = withContext(ioDispatcher) {
        val me = _profile.value ?: me().also { _profile.value = it }
        // The web player's own way: the public Web API rate-limits the web player's token into uselessness (429).
        val uri = playlistService("POST", "/playlist", buildJsonObject { putJsonArray("ops") { add(nameOp(name)) } })
            .str("uri") ?: error("Spotify did not return the new playlist")
        val id = uri.substringAfterLast(':')
        // The service has been seen to ignore a name sent with the create; setting it again is harmless if it didn't.
        runCatching { playlistChange(id, nameOp(name)) }
        // A playlist belongs to the account once it's in the rootlist (the library), which is also where public lives.
        val now = currentTimeMillis().toString()
        listChange("/user/${me.id.encodeURLPathPart()}/rootlist", op(ADD) {
            putJsonObject("add") {
                put("fromIndex", 0)
                putJsonArray("items") {
                    addJsonObject {
                        put("uri", uri)
                        putJsonObject("attributes") { put("timestamp", now); put("public", public) }
                    }
                }
            }
        }, me.id)
        val playlist = SpotifyPlaylist(
            id = id,
            name = name,
            owner = me.displayName,
            imageUrl = null,
            ownerId = me.id,
        )
        // After Liked Songs, as the library lists the newest first.
        _playlists.value = _playlists.value.let { it.take(1) + playlist + it.drop(1) }
        if (songs.isNotEmpty()) add(playlist.id, songs)
        coverJpeg?.let { setCover(playlist.id, it) }
        playlist
    }

    /** Spotify's ceiling on a cover upload: the base64 text, not the JPEG, may be at most this many bytes. */
    const val MAX_COVER_BASE64 = 256 * 1024

    /**
     * Sets [playlistId]'s picture to [jpeg] the web player's way (the Web API's upload is rate-limited, see [create]):
     * the bytes go to the image service for an upload token, the playlist registers it for a picture id, and a
     * list-attributes change sets that id. [jpeg] is kept under [MAX_COVER_BASE64], the Web API's limit, to be safe.
     */
    suspend fun setCover(playlistId: String, jpeg: ByteArray) = withContext(ioDispatcher) {
        val token = json.parseToJsonElement(call("POST", IMAGE_UPLOAD, jpeg, "image/jpeg").text()).jsonObject
            .str("uploadToken") ?: error("Spotify gave no upload token")
        // Proto3 JSON's base64 for the image id's bytes: passed through as it came.
        val picture = playlistService(
            "POST",
            "/playlist/${playlistId.encodeURLPathPart()}/register-image",
            buildJsonObject { put("uploadToken", token) },
        ).str("picture") ?: error("Spotify did not register the picture")
        playlistChange(playlistId, op(UPDATE_LIST_ATTRIBUTES) {
            putJsonObject("updateListAttributes") { putJsonObject("newAttributes") { putJsonObject("values") { put("picture", picture) } } }
        })
    }

    // ── Liked Songs sync (AppSettings.spotifyLikeSync) ───────────────────────

    /**
     * What mirroring a heart to Spotify came to: off, done, no Spotify version found, refused, or a [PRIVATE] upload or
     * file Spotify is never told about (see [mirrorsLikes]).
     */
    enum class LikeSync { OFF, SYNCED, NO_MATCH, FAILED, PRIVATE }

    /** Spotify ids found per YouTube video id this session; null where nothing matched. */
    private val matched = MutableStateFlow<Map<String, String?>>(emptyMap())
    /**
     * Songs [identify] has settled, so a heart tapped later has the title and artist to match on, and an upload stays
     * one whatever a later copy of its song has lost.
     */
    private val seen = MutableStateFlow<Map<String, Song>>(emptyMap())
    private val _likedOnSpotify = MutableStateFlow<Set<String>>(emptySet())
    /** Video ids Spotify's Liked Songs is known to hold — the desktop's heart reads this; the phones read LikeState. */
    val likedOnSpotify: StateFlow<Set<String>> = _likedOnSpotify.asStateFlow()
    private val likedGuard = kotlinx.atomicfu.locks.SynchronizedObject()
    private var likedAccount: Any? = null

    private fun resetLikedAccount(account: Any?, hadPreviousAccount: Boolean = true) {
        likedAccount = account
        _likedOnSpotify.value = emptySet()
        if (hadPreviousAccount) LikeState.clearSpotifyLikes()
    }

    internal fun refreshLikedAccount() {
        kotlinx.atomicfu.locks.synchronized(likedGuard) {
            val account = SpotifyToken.accountIdentity()
            val previous = likedAccount
            if (previous !== account) {
                // First detection after cold start adopts the restored account without clearing widget snapshot fallback.
                resetLikedAccount(account, hadPreviousAccount = previous != null)
            }
        }
    }

    /** Records [liked] unless [account], the [SpotifyToken.accountIdentity] it was asked or set for, has left; true if recorded. */
    private fun recordLiked(videoId: String, liked: Boolean, account: Any?, lookup: LikeState.SpotifyLookup? = null): Boolean =
        kotlinx.atomicfu.locks.synchronized(likedGuard) {
            if (SpotifyToken.accountIdentity() !== account) return@synchronized false
            val previous = likedAccount
            if (previous !== account) resetLikedAccount(account, hadPreviousAccount = previous != null)
            if (lookup == null) LikeState.rememberSpotifyOnlyRating(videoId, liked)
            else if (!LikeState.updateSpotifyLike(lookup, liked)) return@synchronized false
            _likedOnSpotify.update { if (liked) it + videoId else it - videoId }
            true
        }

    private val likeSyncLocks = mutableMapOf<String, kotlinx.coroutines.sync.Mutex>()
    private val likeSyncLocksGuard = kotlinx.atomicfu.locks.SynchronizedObject()

    private fun likeSyncMutex(videoId: String): kotlinx.coroutines.sync.Mutex =
        kotlinx.atomicfu.locks.synchronized(likeSyncLocksGuard) {
            likeSyncLocks.getOrPut(videoId) { kotlinx.coroutines.sync.Mutex() }
        }

    val likeSyncOn: Boolean
        get() = AppSettings.spotifyLikeSync.value &&
            (_connected.value || AppSettings.spotifySpdcToken.value.isNotBlank())

    /**
     * Whether [song]'s heart may reach Spotify: never for the listener's own YouTube uploads and files, whose titles
     * must not go to someone else's search. Says yes to an upload nothing here marks as one; [syncLike] finds those out.
     */
    fun mirrorsLikes(song: Song): Boolean =
        isCatalogueId(song.videoId) && !song.isPersonalUpload() && seen.value[song.videoId]?.isPersonalUpload() != true

    /** A file's id is its address (`content://…`, `local:file:…`, `webdav:…`); a downloaded song keeps its catalogue id. */
    private fun isCatalogueId(videoId: String): Boolean =
        YOUTUBE_VIDEO_ID.matches(videoId) || SourceTrackKeys.parse(videoId) != null

    /**
     * [song], marked if it is an upload. Rows rebuilt from storage (cached songs, home cards) lose that marker, so one
     * without a title, or without the public artist or album link no upload has, is settled by YouTube's own entry.
     * Null, and not remembered, when YouTube lists no entry to settle it by.
     */
    private suspend fun identify(song: Song): Song? {
        val settled = song.takeIf { it.isPersonalUpload() }?.copy(videoType = PRIVATELY_OWNED_TRACK)
            ?: seen.value[song.videoId]
            ?: song.takeIf {
                it.title.isNotBlank() &&
                    (it.artistId != null || it.albumId != null || SourceTrackKeys.parse(it.videoId) != null)
            }
            ?: watchEntry(Innertube.next(song.videoId), song.videoId)
                ?.let { if (it.isPersonalUpload() || song.title.isBlank()) it else song }
            ?: return null
        seen.update { it + (song.videoId to settled) }
        return settled
    }

    private suspend fun matchedId(song: Song): String? {
        matched.value.let { if (song.videoId in it) return it[song.videoId] }
        return spotifyIdOf(song).also { id -> matched.update { it + (song.videoId to id) } }
    }

    /**
     * Asks whether Spotify's Liked Songs has [song] (the one now playing), and if so shows it liked: the heart is
     * filled when either service has it. A rating already set this session is left alone, and Spotify is not asked
     * about an upload or a file (see [mirrorsLikes]). An answer that outlived either service's account is dropped.
     */
    suspend fun checkLiked(song: Song) = withContext(ioDispatcher) {
        if (!likeSyncOn || !isCatalogueId(song.videoId)) return@withContext
        val account = SpotifyToken.accountIdentity()
        val lookup = LikeState.beginSpotifyLookup(song.videoId)
        val id = try {
            identify(song)?.takeUnless { it.isPersonalUpload() }?.let { matchedId(it) }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            null
        } ?: return@withContext
        val liked = runCatching { isSaved(id, account) }.getOrNull() ?: return@withContext
        recordLiked(song.videoId, liked, account, lookup)
    }

    /**
     * Does to Spotify's Liked Songs what the heart just did on YouTube Music. [song] gives the title and artist to
     * match on; without it, one seen by [checkLiked] or YouTube's own entry for [videoId] is used. An upload or a file
     * is [LikeSync.PRIVATE]: nothing is sent, and a like Spotify already has stays.
     *
     * [account] is the [SpotifyToken.accountIdentity] read as the heart was tapped, before anything is waited for.
     * Once it has left, this is [LikeSync.OFF]: nothing goes to the account signed in since.
     */
    suspend fun syncLike(
        videoId: String,
        liked: Boolean,
        song: Song? = null,
        account: Any?,
    ): LikeSync = withContext(ioDispatcher) {
        if (!likeSyncOn) return@withContext LikeSync.OFF
        if (!isCatalogueId(videoId)) return@withContext LikeSync.PRIVATE
        likeSyncMutex(videoId).withLock {
            if (!likeSyncOn || SpotifyToken.accountIdentity() !== account) return@withLock LikeSync.OFF
            val id = try {
                val track = identify(song ?: Song(videoId, "", "", null))?.takeUnless { it.isPersonalUpload() }
                    ?: return@withLock LikeSync.PRIVATE
                matchedId(track)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                return@withLock LikeSync.FAILED
            } ?: return@withLock if (liked) LikeSync.NO_MATCH else LikeSync.SYNCED
            runCatching { setSaved(listOf(id), liked, account) }.fold(
                onSuccess = { if (recordLiked(videoId, liked, account)) LikeSync.SYNCED else LikeSync.OFF },
                onFailure = { if (SpotifyToken.accountIdentity() === account) LikeSync.FAILED else LikeSync.OFF },
            )
        }
    }

    // ── Reading ─────────────────────────────────────────────────────────────

    // The web player's own queries come first: the public Web API (api.spotify.com) often refuses the web
    // player's token, which left the profile, its photo and country, and the Liked Songs sync all missing.
    private val PROFILE = SpotifyLibrary.Op("profileAttributes", "08ffb4730af3746e04a8301396f20875dbbce10c75243803091a9274eacc8ac0")
    private val ACCOUNT = SpotifyLibrary.Op("accountAttributes", "be4ce359daee01463ddb8e77536220e108e3d28105e12199f244d7a5954e9d14")
    private val SAVE = SpotifyLibrary.Op("addToLibrary", "896ebcb47815681340860d121cb5d494e157e2a78d3950385cd54e0393c67148")
    private val UNSAVE = SpotifyLibrary.Op("removeFromLibrary", "896ebcb47815681340860d121cb5d494e157e2a78d3950385cd54e0393c67148")
    private val IN_LIBRARY = SpotifyLibrary.Op("areEntitiesInLibrary", "134337999233cc6fdd6b1e6dbf94841409f04a946c5c7b744b09ba0dfe5a85ed")
    private val SEARCH = SpotifyLibrary.Op("searchTracks", "b02683192a98dde7966b5e6655a79eeb62713eab703eda9902c932818dd52751")

    private suspend fun me(): SpotifyProfile = withContext(ioDispatcher) {
        runCatching {
            val profile = parseProfile(SpotifyLibrary.query(PROFILE, buildJsonObject {}))
                ?: error("Spotify profile was empty")
            val country = runCatching { parseCountry(SpotifyLibrary.query(ACCOUNT, buildJsonObject {})) }.getOrNull()
            profile.copy(country = country)
        }.getOrElse { webApiMe() }
    }

    private suspend fun webApiMe(): SpotifyProfile {
        val root = json.parseToJsonElement(call("GET", "$API/me", null).text()).jsonObject
        return SpotifyProfile(
            id = root.str("id") ?: error("Spotify profile had no id"),
            displayName = root.str("display_name")?.takeIf { it.isNotBlank() } ?: root.str("id").orEmpty(),
            imageUrl = root["images"]?.jsonArray?.map { it.jsonObject }?.maxByOrNull { it.int("width") ?: 0 }?.str("url"),
            country = root.str("country")?.takeIf { it.length == 2 }?.uppercase(),
        )
    }

    /** Saves [ids] to, or takes them out of, the Liked Songs of [account]; fails rather than touch another's. */
    private suspend fun setSaved(ids: List<String>, saved: Boolean, account: Any?) {
        runCatching {
            SpotifyLibrary.query(
                if (saved) SAVE else UNSAVE,
                buildJsonObject { putJsonArray("libraryItemUris") { ids.forEach { add(spotifyTrackUri(it)) } } },
                SpotifyLibrary.authHeaders(account),
            )
        }.getOrElse { refused ->
            if (SpotifyToken.accountIdentity() !== account) throw refused
            call(
                if (saved) "PUT" else "DELETE",
                "$API/me/tracks",
                buildJsonObject { putJsonArray("ids") { ids.forEach(::add) } },
                SpotifyLibrary.authHeaders(account),
            )
        }
    }

    /** Whether Liked Songs holds track [id]. */
    private suspend fun isSaved(id: String, account: Any?): Boolean =
        runCatching {
            parseSaved(SpotifyLibrary.query(
                IN_LIBRARY,
                buildJsonObject { putJsonArray("uris") { add(spotifyTrackUri(id)) } },
                SpotifyLibrary.authHeaders(account),
            )) ?: error("no answer")
        }.getOrElse {
            json.parseToJsonElement(
                call("GET", "$API/me/tracks/contains?ids=$id", null, SpotifyLibrary.authHeaders(account)).text(),
            ).jsonArray.firstOrNull()?.jsonPrimitive?.contentOrNull?.toBooleanStrictOrNull() ?: error("no answer")
        }

    /**
     * The Spotify id of [song]: the one a Spotify page row already carries, else the best of a Spotify search
     * by [TrackMatcher] — null when nothing there is genuinely the same recording. A search that fails throws, so
     * it is never taken (and remembered) as no match.
     */
    private suspend fun spotifyIdOf(song: Song): String? {
        spotifyTrackIdOfRow(song.setVideoId)?.let { return it }
        val target = TrackMatcher.targetOf(song)
        var failure: Exception? = null
        for (query in TrackMatcher.queries(target)) {
            val candidates = try {
                searchTracks(query)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (e: Exception) {
                failure = e
                continue
            }
            TrackMatcher.best(candidates, target)?.let { return it.videoId }
        }
        failure?.let { throw it }
        return null
    }

    suspend fun search(query: String): List<SpotifyTrack> = withContext(ioDispatcher) {
        searchTracks(query).map {
            val ms = it.durationText?.split(':')?.mapNotNull(String::toIntOrNull)
                ?.takeIf { it.size == 2 }?.let { (minutes, seconds) -> (minutes * 60 + seconds) * 1000 } ?: 0
            SpotifyTrack(it.videoId, it.title, it.artist, it.albumName, ms, it.thumbnailUrl)
        }
    }

    /**
     * Spotify tracks for [query], each as a Song whose videoId is the Spotify track id. The Web API is asked when
     * the web player's search fails or finds nothing; it failing too throws only if neither search answered.
     */
    private suspend fun searchTracks(query: String): List<Song> {
        val player = try {
            graphSearch(query)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            null
        }
        if (!player.isNullOrEmpty()) return player
        return try {
            webApiSearch(query)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (e: Exception) {
            if (player != null) emptyList() else throw e
        }
    }

    private suspend fun graphSearch(query: String): List<Song> =
        parseSearchTracks(
            SpotifyLibrary.query(SEARCH, buildJsonObject {
                put("searchTerm", query)
                put("offset", 0)
                put("limit", 10)
                put("numberOfTopResults", 20)
                put("includeAudiobooks", false)
                put("includePreReleases", false)
                put("includeAlbumPreReleases", false)
                put("includeAuthors", false)
                put("includeEpisodeContentRatingsV2", false)
            }),
        ) ?: error("Spotify search answered without tracks")

    private suspend fun webApiSearch(query: String): List<Song> {
        val url = URLBuilder("$API/search").apply {
            param("q", query)
            param("type", "track")
            param("limit", "10")
        }.buildString()
        val root = json.parseToJsonElement(call("GET", url, null).text()).jsonObject
        return parseWebApiSearchTracks(root) ?: error("Spotify Web API search answered without tracks")
    }

    // ── The web player's playlist service (spclient) ─────────────────────────
    // JSON forms of Spotify's playlist4 protobufs, as open.spotify.com sends them. Undocumented: Spotify may change it.

    private suspend fun playlistService(
        method: String,
        path: String,
        body: JsonObject?,
        headers: Map<String, String>? = null,
    ): JsonObject {
        val text = call(method, PLAYLIST_SERVICE + path, body, headers).text()
        return if (text.isBlank()) JsonObject(emptyMap()) else json.parseToJsonElement(text).jsonObject
    }

    /** Applies [op] to the list at [path] on top of its current revision; a clash with another edit is retried once. */
    private suspend fun listChange(
        path: String,
        op: JsonObject,
        user: String? = null,
        account: Any? = SpotifyToken.accountIdentity(),
    ) {
        repeat(2) { attempt ->
            val revision = playlistService(
                "GET", "$path?decorate=revision&length=0", null, SpotifyLibrary.authHeaders(account),
            ).str("revision")
            val sent = runCatching {
                playlistService("POST", "$path/changes", buildJsonObject {
                    revision?.let { put("baseRevision", it) }
                    putJsonArray("deltas") {
                        addJsonObject {
                            putJsonArray("ops") { add(op) }
                            putJsonObject("info") {
                                user?.let { put("user", it) }
                                put("timestamp", currentTimeMillis().toString())
                            }
                        }
                    }
                    put("wantResultingRevisions", false)
                    put("wantSyncResult", false)
                }, SpotifyLibrary.authHeaders(account))
            }
            if (sent.isSuccess) return
            val conflict = sent.exceptionOrNull()?.message?.contains("(409)") == true
            if (!conflict || attempt == 1) throw sent.exceptionOrNull()!!
        }
    }

    private suspend fun playlistChange(playlistId: String, op: JsonObject, account: Any? = SpotifyToken.accountIdentity()) =
        listChange("/playlist/${playlistId.encodeURLPathPart()}", op, _profile.value?.id, account)

    private fun op(kind: Int, body: kotlinx.serialization.json.JsonObjectBuilder.() -> Unit) =
        buildJsonObject { put("kind", kind); body() }

    private fun nameOp(name: String) = op(UPDATE_LIST_ATTRIBUTES) {
        putJsonObject("updateListAttributes") { putJsonObject("newAttributes") { putJsonObject("values") { put("name", name) } } }
    }

    private suspend fun call(method: String, url: String, body: JsonObject?, headers: Map<String, String>? = null): HttpResponse =
        call(method, url, body?.toString()?.encodeToByteArray(), body?.let { "application/json" }, headers)

    private suspend fun call(
        method: String,
        url: String,
        body: ByteArray?,
        contentType: String?,
        headers: Map<String, String>? = null,
    ): HttpResponse {
        // The web player's full header set: with the bearer alone (no Client-Token) Spotify answers every call 429.
        val response = NetHttp.execute(
            HttpRequest(
                url = url,
                method = method,
                headers = headers ?: SpotifyLibrary.authHeaders(),
                body = body,
                contentType = contentType,
            ),
        )
        if (!response.isSuccessful) {
            throw IllegalStateException("Spotify refused the change (${response.code}): ${response.text().take(300)}")
        }
        return response
    }
}

private fun JsonObject.str(key: String): String? =
    this[key]?.takeIf { it !is kotlinx.serialization.json.JsonNull }?.jsonPrimitive?.contentOrNull

private fun JsonObject.int(key: String): Int? =
    this[key]?.takeIf { it !is kotlinx.serialization.json.JsonNull }?.jsonPrimitive?.intOrNull

private const val DONE = -1
private const val WAIT = -2

private fun spotifySong(id: String, title: String, artists: List<String>, ms: Int, album: String?, image: String?) = Song(
    videoId = id,
    title = title,
    artist = artists.joinToString(", "),
    thumbnailUrl = image,
    durationText = ms.takeIf { it > 0 }?.let { "${it / 60000}:${(it / 1000 % 60).toString().padStart(2, '0')}" },
    albumName = album,
)

private fun JsonObject.child(key: String): JsonObject? = this[key] as? JsonObject

/**
 * YouTube's own entry for [videoId] in its `next` [page]. Null when a watch page lists none, as for an upload asked
 * about signed out; a [page] that is no watch page answers nothing, so it throws like a failed request.
 */
internal fun watchEntry(page: JsonObject, videoId: String): Song? =
    InnertubeParser.parseWatchQueue(page).firstOrNull { it.videoId == videoId } ?: run {
        check(page.child("contents")?.child("singleColumnMusicWatchNextResultsRenderer") != null) { "not a watch page" }
        null
    }

/** `profileAttributes`: the account's id (from its uri), name and largest avatar. */
internal fun parseProfile(root: JsonObject): SpotifyProfile? {
    val profile = root.child("data")?.child("me")?.child("profile") ?: return null
    val id = profile.str("uri")?.substringAfterLast(':') ?: profile.str("username") ?: return null
    val avatar = (profile.child("avatar")?.get("sources") as? kotlinx.serialization.json.JsonArray)
        ?.mapNotNull { it as? JsonObject }?.maxByOrNull { it.int("width") ?: 0 }?.str("url")
    return SpotifyProfile(id = id, displayName = profile.str("name")?.takeIf { it.isNotBlank() } ?: id, imageUrl = avatar)
}

/** `accountAttributes`: the account's country. */
internal fun parseCountry(root: JsonObject): String? =
    root.child("data")?.child("me")?.child("account")?.str("country")?.takeIf { it.length == 2 }?.uppercase()

/** `areEntitiesInLibrary` for one uri: its `saved` flag, wherever the answer nests it. */
internal fun parseSaved(root: JsonObject): Boolean? {
    fun find(node: kotlinx.serialization.json.JsonElement): Boolean? = when (node) {
        is JsonObject -> (node["saved"] as? kotlinx.serialization.json.JsonPrimitive)?.contentOrNull?.toBooleanStrictOrNull()
            ?: node.values.firstNotNullOfOrNull(::find)
        is kotlinx.serialization.json.JsonArray -> node.firstNotNullOfOrNull(::find)
        else -> null
    }
    return root["data"]?.let(::find)
}

/**
 * `searchTracks`: `searchV2.tracksV2.items[].item.data`, each a track. Empty when the search found nothing; null when
 * the answer has no track results at all.
 */
internal fun parseSearchTracks(root: JsonObject): List<Song>? {
    val tracks = root.child("data")?.child("searchV2")?.child("tracksV2") ?: return null
    val items = tracks["items"] as? JsonArray ?: return null
    return items.mapNotNull { element ->
        val wrapper = (element as? JsonObject)?.child("item") ?: element as? JsonObject ?: return@mapNotNull null
        val t = wrapper.child("data") ?: wrapper
        val id = t.str("uri")?.takeIf { it.startsWith("spotify:track:") }?.substringAfterLast(':') ?: return@mapNotNull null
        val artists = (t.child("artists")?.get("items") as? kotlinx.serialization.json.JsonArray).orEmpty()
            .mapNotNull { (it as? JsonObject)?.child("profile")?.str("name") }
        val album = t.child("albumOfTrack")
        spotifySong(
            id,
            t.str("name").orEmpty(),
            artists,
            t.child("duration")?.int("totalMilliseconds") ?: 0,
            album?.str("name"),
            ((album?.child("coverArt")?.get("sources") as? JsonArray)?.firstOrNull() as? JsonObject)?.str("url"),
        )
    }
}

internal fun parseWebApiSearchTracks(root: JsonObject): List<Song>? {
    val items = root.child("tracks")?.get("items") as? JsonArray ?: return null
    return items.mapNotNull { element ->
        val t = element as? JsonObject ?: return@mapNotNull null
        val id = t.str("id") ?: return@mapNotNull null
        val album = t.child("album")
        spotifySong(
            id,
            t.str("name").orEmpty(),
            (t["artists"] as? JsonArray).orEmpty().mapNotNull { (it as? JsonObject)?.str("name") },
            t.int("duration_ms") ?: 0,
            album?.str("name"),
            ((album?.get("images") as? JsonArray)?.firstOrNull() as? JsonObject)?.str("url"),
        )
    }
}

/**
 * Which of a playlist's [items] (the playlist service's `contents.items`) is the entry with [uid] of track [uri]:
 * the one whose `attributes.itemId` carries that uid, else the track's only entry. Null when copies can't be told
 * apart, so a removal never takes the wrong one.
 */
@OptIn(ExperimentalEncodingApi::class)
internal fun spotifyEntryIndex(items: List<JsonObject>, uri: String, uid: String?): Int? {
    val copies = items.indices.filter { items[it].str("uri") == uri }
    if (uid != null) {
        return copies.firstOrNull { i ->
            val itemId = items[i].child("attributes")?.str("itemId") ?: return@firstOrNull false
            itemId == uid || runCatching {
                Base64.decode(itemId).joinToString("") { (it.toInt() and 0xff).toString(16).padStart(2, '0') }
            }.getOrNull() == uid
        }
    }
    return copies.singleOrNull()
}
