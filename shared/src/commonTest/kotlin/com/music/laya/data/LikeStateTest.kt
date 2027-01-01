package com.music.laya.data

import com.music.laya.data.model.LikeStatus
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class LikeStateTest {
    @BeforeTest
    @AfterTest
    fun clear() = LikeState.resetForTest()

    @Test
    fun spotifyDisconnectPreservesYouTubeLibraryLikesEvenIfSpotifySeededThemFirst() {
        val session = LikeState.currentSession()
        LikeState.updateSpotifyLike(LikeState.beginSpotifyLookup("spotify-only"), true)
        LikeState.updateSpotifyLike(LikeState.beginSpotifyLookup("both"), true)
        LikeState.seedLiked(setOf("both", "youtube-only"), session)

        LikeState.clearSpotifyLikes()

        assertEquals(mapOf("both" to LikeStatus.LIKE, "youtube-only" to LikeStatus.LIKE), LikeState.overrides.value)
    }

    @Test
    fun confirmedSpotifyUnlikeRemovesThePriorSpotifyLike() {
        LikeState.updateSpotifyLike(LikeState.beginSpotifyLookup("track"), true)
        assertEquals(LikeStatus.LIKE, LikeState.overrides.value["track"])

        LikeState.updateSpotifyLike(LikeState.beginSpotifyLookup("track"), false)

        assertNull(LikeState.overrides.value["track"])
    }

    @Test
    fun earlierSpotifyUnlikeCannotEraseANewerRatingForTheSameTrack() {
        LikeState.updateSpotifyLike(LikeState.beginSpotifyLookup("track"), true)
        val beforeTap = LikeState.beginSpotifyLookup("track")
        LikeState.set("track", LikeStatus.LIKE)
        assertFalse(LikeState.updateSpotifyLike(beforeTap, false))

        val beforeConfirmation = LikeState.beginSpotifyLookup("track")
        LikeState.rememberSpotifyOnlyRating("track", liked = true)
        assertFalse(LikeState.updateSpotifyLike(beforeConfirmation, false))
        assertEquals(LikeStatus.LIKE, LikeState.overrides.value["track"])
    }

    @Test
    fun optimisticSpotifyOnlyLikeClearsImmediatelyOnDisconnectAndAllowsNextAccountLookup() {
        val listener = LikeState.currentSession().listener
        LikeState.set("track", LikeStatus.LIKE, spotifyOnly = true)
        assertEquals(LikeStatus.LIKE, LikeState.overrides.value["track"])

        LikeState.clearSpotifyLikes()
        assertNull(LikeState.overrides.value["track"])

        LikeState.updateSpotifyLike(LikeState.beginSpotifyLookup("track"), true)
        assertEquals(LikeStatus.LIKE, LikeState.overrides.value["track"])

        LikeState.set("failed", LikeStatus.LIKE, spotifyOnly = true)
        LikeState.rollBack("failed", LikeStatus.LIKE, LikeStatus.INDIFFERENT, listener, spotifyOnly = true)
        assertNull(LikeState.overrides.value["failed"])
    }

    @Test
    fun negativeLookupStartedDuringPendingSpotifyOnlyLikeDoesNotEraseTheTap() {
        LikeState.set("pending", LikeStatus.LIKE, spotifyOnly = true)
        val lookupDuringWrite = LikeState.beginSpotifyLookup("pending")

        LikeState.updateSpotifyLike(lookupDuringWrite, false)
        assertEquals(LikeStatus.LIKE, LikeState.overrides.value["pending"])

        LikeState.rememberSpotifyOnlyRating("pending", liked = true)
        assertEquals(LikeStatus.LIKE, LikeState.overrides.value["pending"])

        LikeState.clearSpotifyLikes()
        assertNull(LikeState.overrides.value["pending"])
        assertFalse(LikeState.allowsSnapshotFallback("pending"))
    }

    @Test
    fun snapshotFallbackAllowedOnlyBeforeTrackIsRolledBackOrSessionCleared() {
        assertTrue(LikeState.allowsSnapshotFallback("unseen"))

        val listener = LikeState.currentSession().listener
        LikeState.set("refused", LikeStatus.LIKE, spotifyOnly = true)
        LikeState.rollBack("refused", LikeStatus.LIKE, LikeStatus.INDIFFERENT, listener, spotifyOnly = true)
        assertNull(LikeState.overrides.value["refused"])
        assertFalse(LikeState.allowsSnapshotFallback("refused"))
        assertTrue(LikeState.allowsSnapshotFallback("unseen"))

        LikeState.clearSpotifyLikes()
        assertFalse(LikeState.allowsSnapshotFallback("unseen"))
    }
}
