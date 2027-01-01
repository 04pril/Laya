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

    /** Library pages are seeded off the main thread, where a switch clears. */
    private val lock = SynchronizedObject()
    private var listener = Any()
    private val _overrides = MutableStateFlow<Map<String, LikeStatus>>(emptyMap())
    val overrides: StateFlow<Map<String, LikeStatus>> = _overrides.asStateFlow()

    fun currentSession(): Session = synchronized(lock) { Session(listener, Innertube.playlistWriteGeneration()) }

    fun isCurrent(session: Session): Boolean = synchronized(lock) {
        session.listener === listener && session.identity === Innertube.playlistWriteGeneration()
    }

    fun set(videoId: String, status: LikeStatus) {
        synchronized(lock) { _overrides.value += (videoId to status) }
    }

    /**
     * Takes back a rating its service refused, unless it has changed since or the [listener] who gave
     * it has left: the next one may have rated the same track. Returns whether it did.
     */
    fun rollBack(videoId: String, refused: LikeStatus, previous: LikeStatus, listener: Any): Boolean =
        synchronized(lock) {
            val stands = listener === this.listener && _overrides.value[videoId] == refused
            if (stands) set(videoId, previous)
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
            if (stated != null && stated != LikeStatus.INDIFFERENT && videoId !in _overrides.value) {
                set(videoId, stated)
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
                videoIds.forEach { next.getOrPut(it) { LikeStatus.LIKE } }
                if (next != _overrides.value) _overrides.value = next
            }
        }
    }

    fun clear() {
        synchronized(lock) {
            listener = Any()
            _overrides.value = emptyMap()
        }
    }
}
