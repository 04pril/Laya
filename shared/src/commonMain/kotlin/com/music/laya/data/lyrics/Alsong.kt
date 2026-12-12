package com.music.laya.data.lyrics

import com.music.laya.platform.HttpRequest
import com.music.laya.platform.NetHttp
import com.music.laya.platform.ioDispatcher
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import kotlin.math.abs

/**
 * Line-synced lyrics from ALSong's lyric database (알송 가사).
 *
 * ALSong is the desktop player whose SOAP web service has carried crowd-synced
 * `[mm:ss.xx]` LRC for Korean, Japanese and pop catalogues for two decades —
 * strongest exactly where the Apple-backed hosts are thinnest. The protocol is
 * the one the ALSong client itself speaks (see medAndro/lyrs-eggsong for the
 * Lyrs plugin this follows): `GetResembleLyricList2` searches by title and
 * artist, `GetLyricByID2` returns the document.
 *
 * Plain HTTP only: the host does not answer on 443. Android and iOS carry a
 * cleartext exception for this one domain and nothing else.
 *
 * ### Matching
 *
 * The search answers with names only — no length — so a candidate is scored
 * on how well its title and artist match, the best few are fetched, and the
 * one whose last timestamp fits inside the playing track (and comes closest to
 * its end) wins. A lyric that keeps going past the end of the song is a
 * different edit, whatever it is called.
 *
 * When the title and artist find nothing the title is tried alone, the same
 * waterfall the ALSong client uses — a YouTube channel name is very often not
 * how ALSong spells the artist.
 *
 * ### Several lines on one stamp
 *
 * ALSong documents routinely stack the original, a pronunciation and a Korean
 * translation under one timestamp — the three-line view ALSong is known for.
 * The first is the sung line; the rest ride along as its [LyricLine.annotations]
 * and are drawn small underneath it, so all three read as one row.
 */
object Alsong {
    private const val ENDPOINT = "http://lyrics.alsong.co.kr/alsongwebservice/service1.asmx"
    private const val USER_AGENT = "gSOAP/2.7"

    // The client key every ALSong build sends; not a user credential.
    private const val ENC_DATA =
        "7c2d15b8f51ac2f3b2a37d7a445c3158455defb8a58d621eb77a3ff8ae4921318e49cefe24e515f79892a4c29c9a3e20" +
            "4358698c1cfe79c151c04f9561e945096ccd1d1c0a8d8f265a2f3fa7995939b21d8f663b246bbc433c7589da7e680475" +
            "24b80e16f9671b6ea0faaf9d6cde1b7dbcf1b89aa8a1d67a8bbc566664342e12"

    /** The service answers under either namespace depending on the mirror; this one first. */
    private val NAMESPACES = listOf("ALSongWebServer", "ALSongWebService")

    /** How many top-scored candidates are downloaded to be checked against the track length. */
    private const val CANDIDATES = 3

    /** A lyric may end this far past the track and still be the same recording (outro stamps). */
    private const val OVERRUN_MS = 8_000L

    data class Candidate(val id: String, val title: String, val artist: String, val album: String)

    suspend fun lyrics(title: String, artist: String, durationMs: Long): List<LyricLine>? =
        withContext(ioDispatcher) {
            val cleanTitle = title.trim()
            val cleanArtist = artist.trim()
            if (cleanTitle.isEmpty()) return@withContext null

            val (found, goalTitle, goalArtist) = waterfall(cleanTitle, cleanArtist, durationMs)
            if (found.isEmpty()) return@withContext null

            val ranked = found
                .distinctBy { it.id }
                .sortedByDescending { score(it, goalTitle, goalArtist) }
                .take(CANDIDATES)

            val documents = coroutineScope {
                ranked.map { candidate ->
                    async {
                        try {
                            lyricById(candidate.id)
                        } catch (e: CancellationException) {
                            throw e
                        } catch (_: Throwable) {
                            null
                        }
                    }
                }.awaitAll()
            }.filterNotNull().filter { lines -> lines.any { it.text.isNotBlank() } }
            if (documents.isEmpty()) return@withContext null
            if (durationMs <= 0L) return@withContext documents.first()

            // Rank order is kept among the ones that fit; length only breaks a
            // tie between a fitting lyric and one that runs on past the song.
            // Among those, one that carries ALSong's stacked pronunciation and translation
            // is the reason anyone turns this source on, so it goes before a bare one.
            val fitting = documents.filter { lastStamp(it) <= durationMs + OVERRUN_MS }
            fitting.firstOrNull(::stacked) ?: fitting.firstOrNull()
        }

    /**
     * Every match for a typed title and artist, best first, for the provider sheet's list —
     * the listener picks one by eye when the automatic choice is the wrong edit. Falls back
     * to the title alone like [lyrics].
     */
    suspend fun candidates(title: String, artist: String, durationMs: Long = 0L): List<Candidate> = withContext(ioDispatcher) {
        val cleanTitle = title.trim()
        val cleanArtist = artist.trim()
        if (cleanTitle.isEmpty()) return@withContext emptyList()
        val (found, goalTitle, goalArtist) = waterfall(cleanTitle, cleanArtist, durationMs)
        found.distinctBy { it.id }.sortedByDescending { score(it, goalTitle, goalArtist) }
    }

    private data class Found(val candidates: List<Candidate>, val title: String, val artist: String)

    /**
     * The ALSong client's waterfall — title and artist, then the title alone — tried first
     * with the catalogue's own spelling of the track ([CatalogName]) and then with the one
     * given. The spelling that found something is what the matches are scored against.
     */
    private suspend fun waterfall(title: String, artist: String, durationMs: Long): Found {
        val catalogue = try {
            CatalogName.lookup(title, artist, durationMs)
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (_: Throwable) {
            null
        }
        val spellings = buildList {
            if (catalogue != null) add(catalogue.title to catalogue.artist)
            add(title to artist)
        }.distinct()
        for ((t, a) in spellings) {
            currentCoroutineContext().ensureActive()
            if (t.isBlank()) continue
            var found = try {
                search(t, a)
            } catch (e: CancellationException) {
                throw e
            } catch (_: Throwable) {
                emptyList()
            }
            if (found.isEmpty() && a.isNotEmpty()) {
                currentCoroutineContext().ensureActive()
                found = try {
                    search(t, "")
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Throwable) {
                    emptyList()
                }
            }
            if (found.isNotEmpty()) return Found(found, t, a)
        }
        return Found(emptyList(), title, artist)
    }

    private fun stacked(lines: List<LyricLine>): Boolean = lines.any { it.annotations.isNotEmpty() }

    /** One document by its ALSong id, as picked from [candidates]. */
    suspend fun lyricsById(id: String): List<LyricLine>? = withContext(ioDispatcher) {
        try {
            lyricById(id)
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (_: Throwable) {
            null
        }
    }

    /** Raw search, exposed for tests and for any picker that wants to list matches. */
    suspend fun search(title: String, artist: String): List<Candidate> {
        val body = soap(
            "GetResembleLyricList2",
            listOf("title" to title, "artist" to artist, "pageNo" to "1"),
        ) ?: return emptyList()
        return ITEM.findAll(body).mapNotNull { match ->
            val item = match.groupValues[1]
            val id = tag(item, "lyricID")?.takeIf { it.isNotBlank() } ?: return@mapNotNull null
            Candidate(
                id = id,
                title = tag(item, "title").orEmpty(),
                artist = tag(item, "artist").orEmpty(),
                album = tag(item, "album").orEmpty(),
            )
        }.toList()
    }

    private suspend fun lyricById(id: String): List<LyricLine>? {
        val body = soap("GetLyricByID2", listOf("lyricID" to id)) ?: return null
        val raw = tag(body, "lyric")?.takeIf { it.isNotBlank() } ?: return null
        return parse(raw)
    }

    /**
     * ALSong's LRC: the first text on each stamp is the sung line and the
     * others on the same stamp become its annotations (see the class note);
     * `<br>` counts as a line break, which some older documents use instead of
     * newlines.
     */
    internal fun parse(raw: String): List<LyricLine>? {
        // Stamp -> every sung text under it, in document order (empty while only a bare gap stamp was seen).
        val byStamp = LinkedHashMap<String, MutableList<String>>()
        raw.replace(BR, "\n").lineSequence().forEach { line ->
            val stamps = STAMP.findAll(line).toList()
            if (stamps.isEmpty()) return@forEach
            val text = line.substring(stamps.last().range.last + 1).trim()
            stamps.forEach { stamp ->
                val normalized = stampMs(stamp.value)?.let(::formatStamp) ?: stamp.value
                val texts = byStamp.getOrPut(normalized) { mutableListOf() }
                if (text.isNotEmpty() && text !in texts) texts += text
            }
        }
        val annotations = HashMap<Long, List<String>>()
        val lrc = byStamp.entries.joinToString("\n") { (stamp, texts) ->
            if (texts.size > 1) {
                stampMs(stamp)?.let { annotations[it] = texts.drop(1) }
            }
            stamp + texts.firstOrNull().orEmpty()
        }
        return LrcLib.parseLrc(lrc)
            .map { line -> annotations[line.timeMs]?.takeIf { !line.isGap }?.let { line.copy(annotations = it) } ?: line }
            .takeIf { lines -> lines.any { it.text.isNotBlank() } }
    }

    private fun formatStamp(ms: Long): String {
        val minutes = ms / 60_000
        val seconds = (ms % 60_000) / 1_000
        val millis = ms % 1_000
        val mm = minutes.toString().padStart(2, '0')
        val ss = seconds.toString().padStart(2, '0')
        val mmm = millis.toString().padStart(3, '0')
        return "[$mm:$ss.$mmm]"
    }

    /** `[mm:ss.xx]` in milliseconds, read the way [LrcLib.parseLrc] reads it. */
    private fun stampMs(stamp: String): Long? {
        val match = STAMP_PARTS.matchEntire(stamp) ?: return null
        val (minutes, seconds, fraction) = match.destructured
        val fractionMs = when (fraction.length) {
            1 -> fraction.toLong() * 100
            2 -> fraction.toLong() * 10
            3 -> fraction.toLong()
            else -> 0L
        }
        return minutes.toLong() * 60_000 + seconds.toLong() * 1_000 + fractionMs
    }

    private fun lastStamp(lines: List<LyricLine>): Long =
        lines.lastOrNull { it.text.isNotBlank() }?.timeMs ?: 0L

    private fun score(candidate: Candidate, title: String, artist: String): Int {
        val t = candidate.title.comparable()
        val a = candidate.artist.comparable()
        val goalT = title.comparable()
        val goalA = artist.comparable()
        var score = 0
        when {
            t == goalT -> score += 50
            t.isNotEmpty() && goalT.isNotEmpty() && (t.contains(goalT) || goalT.contains(t)) -> score += 20
        }
        if (goalA.isNotEmpty()) {
            when {
                a == goalA -> score += 30
                a.isNotEmpty() && (a.contains(goalA) || goalA.contains(a)) -> score += 10
            }
        }
        return score
    }

    private fun String.comparable() = lowercase().replace(NOT_WORD, "")

    private suspend fun soap(action: String, params: List<Pair<String, String>>): String? {
        for (ns in NAMESPACES) {
            currentCoroutineContext().ensureActive()
            val envelope = buildString {
                append("""<?xml version="1.0" encoding="utf-8"?>""")
                append("""<soap:Envelope xmlns:xsi="http://www.w3.org/2001/XMLSchema-instance" """)
                append("""xmlns:xsd="http://www.w3.org/2001/XMLSchema" """)
                append("""xmlns:soap="http://schemas.xmlsoap.org/soap/envelope/">""")
                append("<soap:Body><").append(action).append(" xmlns=\"").append(ns).append("\">")
                append("<encData>").append(ENC_DATA).append("</encData>")
                params.forEach { (key, value) ->
                    append('<').append(key).append('>')
                    append("<![CDATA[").append(value.replace("]]>", "]]]]><![CDATA[>")).append("]]>")
                    append("</").append(key).append('>')
                }
                append("</").append(action).append("></soap:Body></soap:Envelope>")
            }
            val body = try {
                val response = NetHttp.executeSuspend(
                    HttpRequest(
                        url = ENDPOINT,
                        method = "POST",
                        headers = mapOf("User-Agent" to USER_AGENT, "SOAPAction" to "$ns/$action"),
                        body = envelope.encodeToByteArray(),
                        contentType = "text/xml; charset=utf-8",
                        callTimeoutMs = 8_000,
                        connectTimeoutMs = 4_000,
                    ),
                )
                if (response.isSuccessful) response.text() else null
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (_: Throwable) {
                null
            } ?: continue
            if ("<soap:Fault>" in body) continue
            return body
        }
        return null
    }

    private fun tag(xml: String, name: String): String? {
        val match = Regex("<$name>(.*?)</$name>", RegexOption.DOT_MATCHES_ALL).find(xml) ?: return null
        return EnhancedLrc.decodeEntities(match.groupValues[1].removeSurrounding("<![CDATA[", "]]>"))
    }

    private val ITEM = Regex("<ST_SEARCHLYRIC_LIST>(.*?)</ST_SEARCHLYRIC_LIST>", RegexOption.DOT_MATCHES_ALL)
    private val STAMP = Regex("""\[\d{1,2}:\d{2}(?:[.:]\d{1,3})?]""")
    private val STAMP_PARTS = Regex("""\[(\d{1,2}):(\d{2})(?:[.:](\d{1,3}))?]""")
    private val BR = Regex("""(?i)<br\s*/?>""")
    private val NOT_WORD = Regex("""[\s.,!?'"`’‘“”()\[\]{}<>\-_~·・&/:;]""")
}
