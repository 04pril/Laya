package com.music.laya.connect

import com.music.laya.data.innertube.UploadedTracks
import com.music.laya.data.listentogether.PartyTrack
import com.music.laya.data.model.Song
import com.music.laya.playback.PartySyncLogic
import com.music.laya.playback.toPartyTrack

object ConnectTracks {
    private val YOUTUBE_VIDEO_ID = Regex("[A-Za-z0-9_-]{11}")
    private val RESERVED_IDS = setOf("local_music", "quick_picks")

    fun isShareableId(videoId: String): Boolean =
        videoId !in RESERVED_IDS && YOUTUBE_VIDEO_ID.matches(videoId) && !UploadedTracks.isKnown(videoId)

    fun isShareable(song: Song): Boolean =
        song.localUri == null && song.localPath == null && isShareableId(song.videoId) && PartySyncLogic.isShareable(song)

    fun sanitizeIncoming(playback: ConnectPlayback): ConnectPlayback? {
        if (playback.track?.videoId?.let(::isShareableId) != true) return null
        val queue = ArrayList<PartyTrack>(playback.queue.size)
        var index = 0
        playback.queue.forEachIndexed { i, track ->
            if (isShareableId(track.videoId)) {
                if (i < playback.index) index++
                queue += track
            }
        }
        if (queue.size <= ConnectPlayback.MAX_QUEUE) return playback.copy(queue = queue, index = index)
        return ConnectPlayback.windowed(queue, index, playback.isPlaying, playback.positionMs, playback.shuffle)
    }

    fun snapshot(
        queue: List<Song>,
        index: Int,
        isPlaying: Boolean,
        positionMs: Long,
        currentDurationMs: Long,
        shuffle: Boolean = false,
    ): ConnectPlayback? {
        val current = queue.getOrNull(index) ?: return null
        if (!isShareable(current)) return null
        var newIndex = -1
        val tracks = ArrayList<PartyTrack>(queue.size)
        queue.forEachIndexed { i, song ->
            if (i == index) {
                newIndex = tracks.size
                tracks += song.toPartyTrack(currentDurationMs)
            } else if (isShareable(song)) {
                tracks += song.toPartyTrack(durationMs(song.durationText))
            }
        }
        return ConnectPlayback.windowed(tracks, newIndex, isPlaying, positionMs, shuffle)
    }

    fun durationMs(text: String?): Long {
        val parts = text?.trim()?.split(':')?.map { it.toLongOrNull() ?: return 0L } ?: return 0L
        if (parts.isEmpty() || parts.size > 3) return 0L
        return parts.fold(0L) { total, part -> total * 60 + part } * 1_000
    }
}
