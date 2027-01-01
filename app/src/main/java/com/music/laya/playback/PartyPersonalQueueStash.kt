package com.music.laya.playback

import android.content.Context
import android.content.SharedPreferences
import androidx.media3.common.Player
import com.music.laya.data.model.Song
import com.music.laya.data.model.PartyCatalogueStatus
import com.music.laya.data.model.QueueTier
import com.music.laya.data.model.isPersonalUpload
import com.music.laya.data.model.personalUploadVideoType
import com.music.laya.playback.QueueCoordinator.asQueueEntry
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

/**
 * Persists the user's personal queue, index, playhead, and playing state before
 * entering a Listen Together party, and restores it when the user leaves.
 *
 * Files on the device and private uploads come along: a party never hears of
 * them, so this is the only place they are kept while one is on.
 *
 * Backed by SharedPreferences so the personal queue survives process death or
 * recreation while in a party.
 */
object PartyPersonalQueueStash {

    data class Snapshot(
        val songs: List<Song>,
        val index: Int,
        val positionMs: Long,
        val wasPlaying: Boolean,
    ) {
        internal fun recoverBoundedContext(persisted: BoundedContextPersistence.State): BoundedContextPersistence.State? {
            val current = songs.getOrNull(index) ?: return null
            val savedCurrent = persisted.entries.getOrNull(persisted.currentIndex)?.song ?: return null
            if (current.queueEntryId.isNullOrBlank() || current.queueEntryId != savedCurrent.queueEntryId ||
                current.videoId != savedCurrent.videoId || current.queueTier != savedCurrent.queueTier
            ) return null

            val savedById = persisted.entries.associateBy { it.song.queueEntryId }
            val entries = songs.mapIndexed { row, song ->
                val saved = savedById[song.queueEntryId]
                if (saved != null) {
                    if (saved.song.videoId != song.videoId) return null
                    when {
                        saved.song.queueTier == song.queueTier -> saved
                        saved.canonicalIndex != null && song.queueTier == QueueTier.USER_QUEUE ->
                            BoundedContextPersistence.Entry(
                                song = saved.song.copy(queueTier = song.queueTier),
                                promotedCanonicalIndex = saved.canonicalIndex,
                                promotedCycleId = saved.cycleId,
                            )
                        else -> return null
                    }
                } else {
                    // A future context row needs an anchor or an explicit appended-tail marker.
                    if (row >= index && song.queueTier == QueueTier.CONTEXT) return null
                    BoundedContextPersistence.Entry(song.asQueueEntry(song.queueTier))
                }
            }
            return persisted.copy(entries = entries, currentIndex = index, positionMs = positionMs)
        }
    }

    private lateinit var prefs: SharedPreferences
    private val json = Json { ignoreUnknownKeys = true }

    fun init(context: Context) {
        prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
    }

    fun initForTesting(testPrefs: SharedPreferences) {
        prefs = testPrefs
    }

    /** Stash directly from a live player. */
    fun stashFromPlayer(player: Player): Boolean {
        if (!::prefs.isInitialized) return false
        if (player.mediaItemCount == 0) {
            // Player is empty; check if LastPlayed holds a restorable personal queue
            val fallback = LastPlayed.load()
            if (fallback != null && fallback.songs.isNotEmpty()) {
                stash(
                    songs = fallback.songs,
                    index = fallback.index,
                    positionMs = fallback.positionMs,
                    wasPlaying = false,
                )
                return true
            }
            return false
        }
        stash(
            songs = (0 until player.mediaItemCount).map { player.getMediaItemAt(it).toSong() },
            index = player.currentMediaItemIndex,
            positionMs = player.currentPosition.coerceAtLeast(0L),
            wasPlaying = player.playWhenReady,
        )
        return true
    }

    fun stashSongs(
        allSongs: List<Song>,
        currentEntryId: String?,
        fallbackIndex: Int,
        positionMs: Long,
        wasPlaying: Boolean,
    ) {
        if (allSongs.isEmpty()) return
        val idx = currentEntryId?.let { id -> allSongs.indexOfFirst { it.queueEntryId == id } }
            ?.takeIf { it >= 0 }
            ?: fallbackIndex.coerceIn(allSongs.indices)
        stash(allSongs, idx, positionMs, wasPlaying)
    }

    /** Adds [songs] to the end of the stashed queue's own section, to come back with it on leaving. */
    fun append(songs: List<Song>) {
        val stored = read() ?: return
        val at = QueueTimeline.findUserQueueInsertionIndex(stored.tracks.map(StoredTrack::toSong), stored.index, isNext = false)
        write(stored.copy(tracks = stored.tracks.take(at) + partyRows(songs) + stored.tracks.drop(at)))
    }

    /**
     * [append] for rows the party's order takes off the player, which nothing else keeps: a listener who
     * joined with no queue to come back to gets these back, paused.
     */
    fun setAside(songs: List<Song>) {
        if (read() != null) append(songs) else write(StoredQueue(partyRows(songs)))
    }

    private fun partyRows(songs: List<Song>) = songs.map { StoredTrack.from(it).copy(setAside = true) }

    /**
     * The listener dismissed the player. What was set aside since joining goes with it; their queue from
     * before the party is still theirs to come back to, but not to start by itself.
     */
    fun onDismissed() {
        val stored = read() ?: return
        val before = stored.tracks.filterNot { it.setAside }
        if (before.isEmpty()) clear() else write(stored.copy(tracks = before, wasPlaying = false))
    }

    fun stash(songs: List<Song>, index: Int, positionMs: Long, wasPlaying: Boolean) {
        if (!::prefs.isInitialized || songs.isEmpty()) return
        write(
            StoredQueue(
                tracks = songs.map { StoredTrack.from(it) },
                index = index.coerceIn(songs.indices),
                positionMs = positionMs.coerceAtLeast(0L),
                wasPlaying = wasPlaying,
            ),
        )
    }

    private fun write(stored: StoredQueue) {
        if (!::prefs.isInitialized) return
        val encoded = runCatching {
            json.encodeToString(StoredQueue.serializer(), stored)
        }.getOrNull() ?: return
        prefs.edit().putString(KEY_STASH, encoded).commit()
    }

    fun hasStash(): Boolean {
        if (!::prefs.isInitialized) return false
        return prefs.contains(KEY_STASH)
    }

    private fun read(): StoredQueue? {
        if (!::prefs.isInitialized) return null
        val raw = prefs.getString(KEY_STASH, null) ?: return null
        return runCatching { json.decodeFromString<StoredQueue>(raw) }.getOrNull()?.takeIf { it.tracks.isNotEmpty() }
    }

    fun load(): Snapshot? {
        val stored = read() ?: return null
        val songs = stored.tracks.map(StoredTrack::toSong)
        return Snapshot(
            songs = songs,
            index = stored.index.coerceIn(songs.indices),
            positionMs = stored.positionMs.coerceAtLeast(0L),
            wasPlaying = stored.wasPlaying,
        )
    }

    fun clear() {
        if (!::prefs.isInitialized) return
        prefs.edit().remove(KEY_STASH).commit()
    }

    @Serializable
    private data class StoredQueue(
        val tracks: List<StoredTrack>,
        val index: Int = 0,
        val positionMs: Long = 0L,
        val wasPlaying: Boolean = false,
    )

    @Serializable
    private data class StoredTrack(
        val id: String,
        val title: String,
        val artist: String,
        val artwork: String? = null,
        val auto: Boolean = false,
        val tier: String? = null,
        val entryId: String? = null,
        val local: String? = null,
        val path: String? = null,
        val duration: String? = null,
        val album: String? = null,
        val explicit: Boolean? = null,
        val video: Boolean = false,
        val regularYouTube: Boolean = false,
        val radio: String? = null,
        val source: String? = null,
        val sourceType: String? = null,
        val sourceId: String? = null,
        /** The listener's own YouTube Music upload. Left out of the JSON when false, so other tracks don't grow. */
        val upload: Boolean = false,
        val partyCatalogueStatus: PartyCatalogueStatus? = null,
        /** Queued during the party rather than before it. */
        val setAside: Boolean = false,
        val setVideoId: String? = null,
    ) {
        fun toSong(): Song {
            val resolvedTier = tier?.let { runCatching { com.music.laya.data.model.QueueTier.valueOf(it) }.getOrNull() }
                ?: if (auto) com.music.laya.data.model.QueueTier.AUTOPLAY else com.music.laya.data.model.QueueTier.CONTEXT
            return Song(
                videoId = id,
                title = title,
                artist = artist,
                thumbnailUrl = artwork,
                durationText = duration,
                albumName = album,
                isExplicit = explicit,
                isVideo = video,
                isRegularYouTube = regularYouTube,
                queueTier = resolvedTier,
                queueEntryId = entryId,
                setVideoId = setVideoId,
                radioName = radio,
                playbackSource = source,
                playbackSourceType = sourceType?.let {
                    runCatching { com.music.laya.data.model.PlaybackSourceType.valueOf(it) }.getOrNull()
                },
                playbackSourceId = sourceId,
                localUri = local,
                localPath = path,
                videoType = personalUploadVideoType(upload),
                partyCatalogueStatus = PartySyncLogic.restoredCatalogueStatus(id, partyCatalogueStatus),
            )
        }

        companion object {
            fun from(song: Song) = StoredTrack(
                id = song.videoId,
                title = song.title,
                artist = song.artist,
                artwork = song.thumbnailUrl,
                auto = song.fromAutoplay,
                tier = song.queueTier.name,
                entryId = song.queueEntryId,
                setVideoId = song.setVideoId,
                local = song.localUri,
                path = song.localPath,
                duration = song.durationText,
                album = song.albumName,
                explicit = song.isExplicit,
                video = song.isVideo,
                regularYouTube = song.isRegularYouTube,
                radio = song.radioName,
                source = song.playbackSource,
                sourceType = song.playbackSourceType?.name,
                sourceId = song.playbackSourceId,
                upload = song.isPersonalUpload(),
                partyCatalogueStatus = PartySyncLogic.catalogueStatusForStorage(song),
            )
        }
    }

    private const val PREFS_NAME = "laya_party_queue_stash"
    private const val KEY_STASH = "stashed_queue"
}
