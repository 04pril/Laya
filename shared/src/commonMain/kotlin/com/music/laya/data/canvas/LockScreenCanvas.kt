package com.music.laya.data.canvas

import com.music.laya.data.model.Song
import com.music.laya.data.model.isPersonalUpload

/**
 * What motion art the Android lock-screen player may show in its cover square, and for which tracks it may go
 * looking. See [CanvasRepository.lockScreenCanvasFor].
 */
object LockScreenCanvas {

    /** The in-app player's own gate: the Animated cover art setting, and Wi-Fi unless mobile data is allowed too. */
    fun allowed(enabled: Boolean, overCellular: Boolean, metered: Boolean?): Boolean =
        enabled && (metered != true || overCellular)

    /**
     * Whether [song] may be asked about at the motion-art services at all. Not for the listener's own YouTube Music
     * uploads, files on the device or songs imported into the app: none is a catalogue release, and sending their
     * titles to someone else's search would only leak a private library for a clip that cannot exist.
     */
    fun searchable(song: Song): Boolean {
        val id = song.videoId
        if (id.isBlank()) return false
        if (LOCAL_ID_PREFIXES.any { id.startsWith(it) }) return false
        return !song.isPersonalUpload()
    }

    /** Never a Spotify Canvas: it is 9:16, and the lock screen's cover is a square. */
    fun shows(canvas: CanvasArtwork): Boolean = canvas.source != CanvasSource.SPOTIFY

    // Android's device files are their own content:// or file:// URI (a path, for some restored rows);
    // "device-audio:" is the iPhone's imported audio (IosDeviceAudio.DEVICE_AUDIO_TRACK_PREFIX).
    private val LOCAL_ID_PREFIXES = listOf("content://", "file://", "/", "device-audio:")
}
