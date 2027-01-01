package com.music.laya.playback

import android.os.Bundle
import androidx.media3.common.MediaItem
import androidx.media3.common.util.UnstableApi
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.music.laya.data.model.Song
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith

@UnstableApi
@RunWith(AndroidJUnit4::class)
class PlayerConnectionExplicitMetadataTest {
    @Test
    fun songBundleRoundTripsUnknownCleanAndExplicit() {
        for (explicit in listOf(null, false, true)) {
            val song = song(explicit)
            assertEquals(explicit, songFromBundle(song.toSongBundle()).isExplicit)
        }
    }

    @Test
    fun mediaItemRoundTripsUnknownCleanAndExplicit() {
        for (explicit in listOf(null, false, true)) {
            val song = song(explicit)
            val item = MediaItem.fromBundle(song.toMediaItem().toBundle())
            assertEquals(explicit, item.toSong().isExplicit)
        }
    }

    @Test
    fun songBundlesWithMissingKeysOrStoredBooleansStillRead() {
        val released = Bundle().apply { putString("videoId", "test-track") }
        assertEquals(null, songFromBundle(released).isExplicit)
        for (explicit in listOf(false, true)) {
            released.putBoolean("isExplicit", explicit)
            assertEquals(explicit, songFromBundle(released).isExplicit)
        }
    }

    private fun song(explicit: Boolean?) = Song(
        videoId = "test-track",
        title = "Test track",
        artist = "Test artist",
        thumbnailUrl = null,
        durationText = "3:00",
        isExplicit = explicit,
    )
}
