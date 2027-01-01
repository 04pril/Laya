package com.music.laya.data

import com.music.laya.data.innertube.Innertube
import com.music.laya.data.model.LikeStatus
import kotlinx.atomicfu.locks.SynchronizedObject
import kotlinx.atomicfu.locks.synchronized
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * Ratings changed during this app session, shared by the UI and playback service.
 *
 * The library remains the source for ratings that were already known at load time;
 * these overrides win over it so a notification tap and a player-screen tap paint
 * the same result immediately.
 */
object LikeState {
    /**
     * Who a request made now is answered for. [listener] is replaced when [clear] drops the ratings
     * of the one who left; [identity] whenever requests go out as another login or channel, which a
     * sign-in still being validated already does before anyone has switched.
     */
    class Session internal constructor(val listener: Any, internal val identity: Any?)

    internal class SpotifyLookup internal constructor(val videoId: String, val session: Session, val writeVersion: Long)

    /** Library pages are seeded off the main thread, where a switch clears. */
    private val lock = SynchronizedObject()
    private var listener = Any()
    private var snapshotFallbackCleared = false
    private val _overrides = MutableStateFlow<Map<String, LikeStatus>>(emptyMap())
    private val spotifyLikes = mutableSetOf<String>()
    private val spotifySeeded = mutableSetOf<String>()
    private val writeVersions = mutableMapOf<String, Long>()
    val overrides: StateFlow<Map<String, LikeStatus>> = _overrides.asStateFlow()

    /**
     * Whether a missing entry in [overrides] still means "unseen in this process"
     * rather than cleared or rolled back, so a cold widget/watch snapshot may fill in.
     */
    fun allowsSnapshotFallback(videoId: String): Boolean = synchronized(lock) {
        !snapshotFallbackCleared && videoId !in writeVersions && videoId !in _overrides.value
    }

    fun currentSession(): Session = synchronized(lock) { Session(listener, Innertube.playlistWriteGeneration()) }

    fun isCurrent(session: Session): Boolean = synchronized(lock) {
        session.listener === listener && session.identity === Innertube.playlistWriteGeneration()
    }

    fun set(videoId: String, status: LikeStatus, spotifyOnly: Boolean = false) {
        synchronized(lock) {
            spotifySeeded.remove(videoId)
            if (spotifyOnly) {
                spotifyLikes.add(videoId)
            } else if (Innertube.playlistWriteGeneration() != null) {
                spotifyLikes.remove(videoId)
            }
            advanceWriteVersion(videoId)
            _overrides.value += (videoId to status)
        }
    }

    /**
     * Takes back a rating its service refused, unless it has changed since or the [listener] who gave
     * it has left: the next one may have rated the same track. Returns whether it did.
     */
    fun rollBack(
        videoId: String,
        refused: LikeStatus,
        previous: LikeStatus,
        listener: Any,
        spotifyOnly: Boolean = false,
    ): Boolean =
        synchronized(lock) {
            val stands = listener === this.listener && _overrides.value[videoId] == refused
            if (stands) {
                if (spotifyOnly && previous == LikeStatus.INDIFFERENT) {
                    spotifyLikes.remove(videoId)
                    spotifySeeded.remove(videoId)
                    advanceWriteVersion(videoId)
                    _overrides.value -= videoId
                } else {
                    set(videoId, previous, spotifyOnly = spotifyOnly)
                }
            }
            stands
        }

    /**
     * Records a rating read off a track's own menu, but only when the menu
     * actually states one. A missing like button or an absent rating (null)
     * must never overwrite what this session already knows — kept null
     * rather than INDIFFERENT so the two stay distinct — and an explicit
     * override already made this session always wins.
     */
    fun rememberStated(videoId: String, stated: LikeStatus?) {
        synchronized(lock) {
            if (stated != null && stated != LikeStatus.INDIFFERENT &&
                (videoId !in _overrides.value || spotifyLikes.remove(videoId))
            ) {
                spotifySeeded.remove(videoId)
                _overrides.value += (videoId to stated)
            }
        }
    }

    /**
     * Seeds only ratings not already changed explicitly during this session.
     * [session] is the one [videoIds] were requested in: the map is shared by
     * every account, so an answer that outlived its session is dropped.
     */
    fun seedLiked(videoIds: Set<String>, session: Session = currentSession()) {
        synchronized(lock) {
            if (videoIds.isNotEmpty() && isCurrent(session)) {
                val next = _overrides.value.toMutableMap()
                videoIds.forEach {
                    spotifyLikes.remove(it)
                    spotifySeeded.remove(it)
                    next.getOrPut(it) { LikeStatus.LIKE }
                }
                if (next != _overrides.value) _overrides.value = next
            }
        }
    }

    private fun writeVersion(videoId: String): Long = writeVersions[videoId] ?: 0L

    private fun advanceWriteVersion(videoId: String) {
        writeVersions[videoId] = writeVersion(videoId) + 1
    }

    internal fun beginSpotifyLookup(videoId: String): SpotifyLookup =
        synchronized(lock) { SpotifyLookup(videoId, currentSession(), writeVersion(videoId)) }

    internal fun updateSpotifyLike(lookup: SpotifyLookup, liked: Boolean): Boolean =
        synchronized(lock) {
            val videoId = lookup.videoId
            if (!isCurrent(lookup.session) || writeVersion(videoId) != lookup.writeVersion) return@synchronized false
            if (liked) {
                if (videoId !in _overrides.value) {
                    spotifyLikes.add(videoId)
                    spotifySeeded.add(videoId)
                    _overrides.value += (videoId to LikeStatus.LIKE)
                }
            } else if (spotifySeeded.remove(videoId)) {
                spotifyLikes.remove(videoId)
                advanceWriteVersion(videoId)
                _overrides.value -= videoId
            }
            true
        }

    internal fun rememberSpotifyOnlyRating(videoId: String, liked: Boolean) {
        synchronized(lock) {
            advanceWriteVersion(videoId)
            val status = if (liked) LikeStatus.LIKE else LikeStatus.INDIFFERENT
            if (Innertube.playlistWriteGeneration() == null && _overrides.value[videoId] == status) {
                spotifySeeded.remove(videoId)
                spotifyLikes.add(videoId)
            }
        }
    }

    internal fun clearSpotifyLikes() {
        synchronized(lock) {
            spotifyLikes.forEach(::advanceWriteVersion)
            if (Innertube.playlistWriteGeneration() == null) snapshotFallbackCleared = true
            _overrides.value -= spotifyLikes
            spotifyLikes.clear()
            spotifySeeded.clear()
        }
    }

    fun clear() {
        synchronized(lock) {
            listener = Any()
            snapshotFallbackCleared = true
            spotifyLikes.clear()
            spotifySeeded.clear()
            writeVersions.clear()
            _overrides.value = emptyMap()
        }
    }

    internal fun resetForTest() {
        synchronized(lock) {
            clear()
            snapshotFallbackCleared = false
        }
    }
}
