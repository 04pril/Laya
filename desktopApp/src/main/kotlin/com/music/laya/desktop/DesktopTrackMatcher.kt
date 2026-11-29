package com.music.laya.desktop

import com.music.laya.data.model.Song
import com.music.laya.data.sources.TrackMatcher

/**
 * Cross-catalogue matching for source fallback: the shared [TrackMatcher] the phone uses.
 *
 * The desktop used to carry its own copy, which kept only `a-z0-9` of a title. Every Korean,
 * Japanese or Chinese title came out empty there, so it was never even searched for and a
 * lossless source could not stand in for it. The shared matcher keeps CJK letters, bridges
 * kana/romaji and bracketed translations ("Good day (좋은 날)" against "좋은 날"), and judges
 * artist, runtime and album the same way on both apps.
 */
internal object DesktopTrackMatcher {

    fun best(candidates: List<Song>, target: Song): Song? = ranked(candidates, target).firstOrNull()

    /** Every candidate that is the same recording, most confident first. */
    fun ranked(candidates: List<Song>, target: Song): List<Song> =
        TrackMatcher.ranked(candidates, TrackMatcher.targetOf(target))

    /** Whether two rows agree on runtime to within [seconds]. */
    fun withinSeconds(candidate: Song, target: Song, seconds: Int): Boolean =
        TrackMatcher.withinSeconds(candidate, TrackMatcher.targetOf(target), seconds)

    /** What to ask a catalogue for, in the order to ask it. */
    fun queries(target: Song): List<String> = TrackMatcher.queries(TrackMatcher.targetOf(target))

    /** The title with the packaging taken off, version markers kept. */
    internal fun searchableTitle(title: String, artist: String = ""): String =
        TrackMatcher.searchableTitle(title, artist)

    /** The first credited artist — who a catalogue is most likely to file the track under. */
    internal fun primaryArtist(artist: String): String = TrackMatcher.primaryArtist(artist)
}
