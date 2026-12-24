package com.music.laya.playback

import java.net.URI
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class MusicLinkTest {
    @Test fun spotifyTrackIgnoresShareQuery() {
        assertEquals(
            LinkRequest.SpotifyTrack(trackId),
            parse("https://open.spotify.com/track/$trackId?utm_source=share"),
        )
    }

    @Test fun spotifyPlaylistUsesSpotifyBrowseId() {
        assertEquals(
            LinkRequest.Page("spotify:playlist:$playlistId"),
            parse("https://open.spotify.com/playlist/$playlistId"),
        )
    }

    @Test fun spotifyLinksAcceptLocaleSegment() {
        assertEquals(LinkRequest.SpotifyTrack(trackId), parse("https://open.spotify.com/intl-ko/track/$trackId"))
        assertEquals(
            LinkRequest.Page("spotify:playlist:$playlistId"),
            parse("https://open.spotify.com/intl-ko/playlist/$playlistId"),
        )
    }

    @Test fun spotifyLinksAcceptLegacyHost() {
        assertEquals(LinkRequest.SpotifyTrack(trackId), parse("https://play.spotify.com/track/$trackId"))
        assertEquals(LinkRequest.Page("spotify:playlist:$playlistId"), parse("https://play.spotify.com/playlist/$playlistId"))
    }

    @Test fun spotifyLinksRequireBase62IdsOfExactly22Characters() {
        assertNull(parse("https://open.spotify.com/track/${trackId.dropLast(1)}"))
        assertNull(parse("https://open.spotify.com/playlist/${playlistId}0"))
        assertNull(parse("https://open.spotify.com/track/${trackId.dropLast(1)}_"))
    }

    @Test fun spotifyAlbumsAndArtistsAreNotSupported() {
        assertNull(parse("https://open.spotify.com/album/$trackId"))
        assertNull(parse("https://open.spotify.com/artist/$trackId"))
    }

    @Test fun otherHostsAreNotSpotifyLinks() {
        assertNull(parse("https://open.spotify.com.example.org/track/$trackId"))
    }

    private fun parse(url: String): LinkRequest? {
        val uri = URI.create(url)
        return MusicLink.parseSpotify(uri.host, uri.path.split('/').filter(String::isNotEmpty))
    }

    private val trackId = "4cOdK2wGLETKBW3PvgPWqT"
    private val playlistId = "37i9dQZF1DXcBWIGoYBM5M"
}
