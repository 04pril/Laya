package com.music.laya.data.lyrics

import io.ktor.http.URLBuilder
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import kotlin.math.abs

/**
 * How Apple's catalogue spells a track, for searches that need the original-script name.
 *
 * YouTube Music shows a Korean listener "나나오 아카리" where ALSong has "ナナヲアカリ",
 * and a romanised "Kiseki" where it has "キセキ"; asked with YouTube's spelling, ALSong
 * finds nothing. The lyrs-eggsong plugin fixes this by asking Shazam's catalogue first;
 * this does the same through Apple's public iTunes Search API, the same catalogue.
 *
 * A search by title and artist trusts the top hit. A search by title alone (when the
 * artist is spelled too differently to match anything) is only believed when the hit's
 * length agrees with the playing track, so a same-named song is never taken for it.
 */
object CatalogName {
    data class Name(val title: String, val artist: String, val durationMs: Long)

    /** A hit by title alone must be this close in length to be the same recording. */
    private const val LENGTH_SLACK_MS = 5_000L

    suspend fun lookup(title: String, artist: String, durationMs: Long): Name? {
        val wantsJapan = KANA.containsMatchIn(title) || KANA.containsMatchIn(artist)
        val countries = if (wantsJapan) listOf("JP", "KR") else listOf("KR", "JP", "US")
        val terms = buildList {
            if (artist.isNotBlank()) add("$title $artist" to false)
            add(title to true)
        }
        for ((term, titleOnly) in terms) {
            if (titleOnly && durationMs <= 0L) continue
            for (country in countries) {
                currentCoroutineContext().ensureActive()
                val hits = search(term, country)
                if (hits.isEmpty()) continue
                val pick = when {
                    durationMs <= 0L -> hits.first()
                    else -> hits.firstOrNull { abs(it.durationMs - durationMs) <= LENGTH_SLACK_MS }
                        ?: if (titleOnly) null else hits.first()
                } ?: continue
                return pick
            }
        }
        return null
    }

    private suspend fun search(term: String, country: String): List<Name> {
        val url = URLBuilder("https://itunes.apple.com/search").apply {
            param("term", term)
            param("media", "music")
            param("entity", "song")
            param("limit", "10")
            param("country", country)
        }.buildString()
        val body = lyricsGetSuspend(url) ?: return emptyList()
        val results = runCatching { lyricsJson.parseToJsonElement(body).jsonObject["results"] as? JsonArray }
            .getOrNull() ?: return emptyList()
        return results.mapNotNull { element ->
            val song = element as? JsonObject ?: return@mapNotNull null
            val name = song["trackName"]?.jsonPrimitive?.contentOrNull?.forLyricsSearch() ?: return@mapNotNull null
            val by = song["artistName"]?.jsonPrimitive?.contentOrNull.orEmpty()
            val length = song["trackTimeMillis"]?.jsonPrimitive?.longOrNull ?: 0L
            Name(name, by, length).takeIf { name.isNotBlank() }
        }
    }

    private val KANA = Regex("""[぀-ヿ]""")
}
