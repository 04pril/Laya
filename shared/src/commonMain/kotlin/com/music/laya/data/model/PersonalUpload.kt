package com.music.laya.data.model

import com.music.laya.data.innertube.UploadedTracks
import kotlinx.serialization.Serializable

@Serializable
enum class PartyCatalogueStatus { UNVERIFIED, PUBLIC, PRIVATE }

/**
 * The [Song.videoType] YouTube Music gives the listener's own uploads, as the parser keeps it (without
 * `MUSIC_VIDEO_TYPE_`). Also what a download record or a stored queue sets on its way back to a [Song], so the upload
 * stays one even if its id is no longer in [UploadedTracks].
 */
const val PRIVATELY_OWNED_TRACK = "PRIVATELY_OWNED_TRACK"

/** Whether [browseId] is one of the listener's own upload pages (`FEmusic_library_privately_owned_…`). */
fun isPrivatelyOwnedBrowseId(browseId: String?): Boolean =
    browseId?.contains("privately_owned", ignoreCase = true) == true

/** Whether this is the listener's own YouTube Music upload, by anything it or this session still knows. */
fun Song.isPersonalUpload(): Boolean {
    if (hasPersonalUploadMarker()) {
        UploadedTracks.confirm(videoId)
        return true
    }
    return UploadedTracks.isKnown(videoId)
}

internal fun Song.hasPersonalUploadMarker(): Boolean =
    partyCatalogueStatus == PartyCatalogueStatus.PRIVATE ||
        videoType?.contains("PRIVATELY_OWNED", ignoreCase = true) == true ||
        isPrivatelyOwnedBrowseId(albumId) ||
        isPrivatelyOwnedBrowseId(artistId) ||
        artists.any { isPrivatelyOwnedBrowseId(it.browseId) }

/** The [Song.videoType] a restored row takes for a stored upload flag; null leaves it as every other row. */
fun personalUploadVideoType(personalUpload: Boolean): String? = PRIVATELY_OWNED_TRACK.takeIf { personalUpload }
