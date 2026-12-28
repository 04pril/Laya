package com.music.laya.data.spotify

import com.music.laya.data.YtMusicRepository
import com.music.laya.data.innertube.Innertube
import com.music.laya.data.innertube.UploadedTracks
import com.music.laya.data.model.PartyCatalogueStatus
import com.music.laya.data.model.PlaylistPrivacy
import com.music.laya.data.model.Song
import com.music.laya.playback.PartySyncLogic

object DevicePlaylistExport {
    class Plan internal constructor(
        val videoIds: List<String>,
        val skipped: Int,
        internal val generation: Any?,
    )

    data class Outcome(val playlistId: String?, val added: Int, val complete: Boolean)

    fun plan(songs: List<Song>): Plan = plan(songs, Innertube.playlistWriteGeneration())

    internal fun plan(songs: List<Song>, generation: Any?): Plan {
        val ids = buildList {
            for (song in songs) {
                if (song.isRegularYouTube || song.sourceQuality != null ||
                    song.localUri != null || song.localPath != null || UploadedTracks.isKnown(song.videoId)
                ) continue
                val status = PartySyncLogic.catalogueStatusForStorage(song)
                if (PartySyncLogic.restoredCatalogueStatus(song.videoId, status) == PartyCatalogueStatus.PUBLIC) {
                    add(song.videoId)
                }
            }
        }
        return Plan(ids, songs.size - ids.size, generation)
    }

    suspend fun export(title: String, plan: Plan): Outcome = export(
        title, plan,
        currentGeneration = Innertube::playlistWriteGeneration,
        begin = Innertube::playlistWriteGuard,
        create = YtMusicRepository::createPlaylist,
        add = YtMusicRepository::addToPlaylist,
    )

    internal suspend fun export(
        title: String,
        plan: Plan,
        currentGeneration: () -> Any?,
        begin: suspend () -> (() -> Boolean)?,
        create: suspend (String, PlaylistPrivacy, List<String>, () -> Boolean) -> Result<String>,
        add: suspend (String, List<String>, () -> Boolean) -> Result<Map<String, String>>,
    ): Outcome {
        val name = title.trim()
        val ids = plan.videoIds
        val notCreated = Outcome(playlistId = null, added = 0, complete = false)
        if (name.isEmpty() || ids.isEmpty()) return notCreated
        val generation = plan.generation ?: return notCreated
        if (currentGeneration() !== generation) return notCreated
        val writeGuard = begin() ?: return notCreated
        val isCurrent = { writeGuard() && currentGeneration() === generation }
        if (!isCurrent()) return notCreated

        val seed = ids.take(BATCH_SIZE)
        val playlistId = create(name, PlaylistPrivacy.PRIVATE, seed, isCurrent)
            .getOrNull()?.takeIf { it.isNotBlank() } ?: return notCreated
        var added = seed.size
        for (batch in ids.drop(BATCH_SIZE).chunked(BATCH_SIZE)) {
            if (!isCurrent() || add(playlistId, batch, isCurrent).isFailure) break
            added += batch.size
        }
        return Outcome(playlistId, added, complete = added == ids.size)
    }

    private const val BATCH_SIZE = 50
}
