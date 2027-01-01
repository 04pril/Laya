package com.music.laya.data.spotify

import com.music.laya.data.innertube.UploadedTracks
import com.music.laya.data.model.SearchResult
import com.music.laya.data.model.Song
import kotlinx.coroutines.runBlocking
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull

class SpotifyImporterCatalogueEvidenceTest {
    @Test
    fun `a matched Spotify track stays exportable after registry evidence is gone`() = runBlocking {
        val song = Song("SpImport001", "Track", "Artist", null)
        val track = SpotifyTrack("spotify-id", song.title, song.artist, null, 0, null)
        val matched = try {
            UploadedTracks.noteCatalogueEvidence(song.videoId)
            SpotifyImporter.matchTrack(track) { _, _ ->
                Result.success(listOf(SearchResult.Track(song)))
            }
        } finally {
            UploadedTracks.forget(song.videoId)
        }

        assertEquals(listOf(song.videoId), DevicePlaylistExport.plan(listOf(assertNotNull(matched))).videoIds)
    }

    @Test
    fun `playlist resolution keeps evidence at selection without trusting unproven rows`() = runBlocking {
        val proven = Song("SpImport002", "Proven", "Artist", null)
        val unproven = Song("SpImport003", "Unproven", "Artist", null)
        val missing = SpotifyImportTrack("Missing", "Artist")
        val tracks = listOf(
            SpotifyImportTrack(proven.title, proven.artist),
            SpotifyImportTrack(unproven.title, unproven.artist),
            missing,
        )
        val (songs, unmatched) = try {
            SpotifyImporter.resolveToSongs(tracks, language = null, search = { query, _ ->
                val matches = when (query) {
                    "${proven.title} ${proven.artist}" -> {
                        UploadedTracks.noteCatalogueEvidence(proven.videoId)
                        listOf(SearchResult.Track(proven))
                    }
                    "${unproven.title} ${unproven.artist}" -> listOf(SearchResult.Track(unproven))
                    else -> emptyList()
                }
                Result.success(matches)
            }) { completed, total ->
                if (completed == total) UploadedTracks.forget(proven.videoId)
            }
        } finally {
            UploadedTracks.forget(proven.videoId)
        }

        assertEquals(listOf(proven.videoId, unproven.videoId), songs.map { it.videoId })
        assertEquals(listOf(missing), unmatched)
        assertEquals(listOf(proven.videoId), DevicePlaylistExport.plan(songs).videoIds)
    }
}
