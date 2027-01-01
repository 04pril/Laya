package com.music.laya.data.sources

import com.music.laya.data.sources.addon.AddonClient
import com.sun.net.httpserver.HttpServer
import kotlinx.coroutines.runBlocking
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.SocketPolicy
import okio.Buffer
import java.net.InetSocketAddress
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Muzo as a keyed addon: entered with its key, asked by the track's own video id, and refused when it is another cut. */
class MuzoAddonTest {
    /** `fLaC` + a STREAMINFO header for [seconds] at 44.1 kHz. */
    private fun flacHead(seconds: Long): ByteArray {
        val rate = 44_100L
        val samples = seconds * rate
        val info = ByteArray(34)
        info[10] = (rate shr 12).toByte()
        info[11] = (rate shr 4).toByte()
        info[12] = (((rate and 0xF) shl 4) or (1L shl 1)).toByte()
        info[13] = ((15L shl 4) or ((samples shr 32) and 0xF)).toByte()
        info[14] = (samples shr 24).toByte()
        info[15] = (samples shr 16).toByte()
        info[16] = (samples shr 8).toByte()
        info[17] = samples.toByte()
        return "fLaC".toByteArray() + byteArrayOf(0x80.toByte(), 0, 0, 34) + info
    }

    private val asked = mutableListOf<String>()

    private val otherAddonKeys = mutableListOf<String?>()

    /**
     * A Muzo lookalike whose FLAC runs [copySec]; the answer's first URL is dead when [deadFirst], every URL
     * is dead when [cdnDown], and every lookup draws a daily-quota 429 when [quotaSpent]. `/other` is an
     * ordinary addon that records any key it is sent.
     */
    private fun withMuzo(
        copySec: Long,
        deadFirst: Boolean = false,
        cdnDown: Boolean = false,
        quotaSpent: Boolean = false,
        block: (AddonSource) -> Unit,
    ) {
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        val base = "http://127.0.0.1:${server.address.port}"
        server.createContext("/other") { ex ->
            otherAddonKeys += ex.requestHeaders.getFirst("X-API-Key")
            val body = """{"id":"other","name":"Other","resources":["search","stream"]}"""
            ex.sendResponseHeaders(200, body.length.toLong())
            ex.responseBody.use { it.write(body.toByteArray()) }
        }
        server.createContext("/api/v1/user/me") { ex ->
            val keyed = ex.requestHeaders.getFirst("X-API-Key") == "k"
            ex.sendResponseHeaders(if (keyed) 200 else 401, -1)
            ex.close()
        }
        server.createContext("/api/v1/stream/lossless") { ex ->
            val keyed = ex.requestHeaders.getFirst("X-API-Key") == "k"
            val id = ex.requestURI.query?.substringAfter("id=")
            id?.let { asked += it }
            val body = if (!keyed || quotaSpent) "" else {
                val good = if (cdnDown) "$base/gone2.flac?sig=1" else "$base/a.flac?sig=1"
                val first = if (deadFirst || cdnDown) "$base/gone.flac?sig=1" else good
                """{"format":"flac","url":"$first","urls":["$first","$good"]}"""
            }
            val code = when {
                !keyed -> 401
                id == null -> 400
                quotaSpent -> 429
                else -> 200
            }
            ex.sendResponseHeaders(code, if (body.isEmpty()) -1 else body.length.toLong())
            if (body.isNotEmpty()) ex.responseBody.use { it.write(body.toByteArray()) } else ex.close()
        }
        server.createContext("/a.flac") { ex ->
            val head = flacHead(copySec)
            ex.responseHeaders.add("Content-Range", "bytes 0-${head.size - 1}/20000000")
            ex.sendResponseHeaders(206, head.size.toLong())
            ex.responseBody.use { it.write(head) }
        }
        server.start()
        try {
            otherBase = "$base/other"
            block(AddonSource(SourceConfig(kind = SourceKind.ADDON, label = "Muzo", baseUrl = "$base/api/v1/stream/lossless", apiKey = "k")))
        } finally {
            server.stop(0)
        }
    }

    private var otherBase = ""

    @Test
    fun editingMuzoIntoAnotherAddonDropsTheKeyBeforeAnythingIsSentThere() = withMuzo(copySec = 207) { _ ->
        val muzo = runBlocking {
            SourceRegistry.identify("https://data.kouzu.in/api/v1/stream/lossless", apiKey = "k").getOrThrow()
        }

        val edited = runBlocking { SourceRegistry.identify(otherBase, existing = muzo, apiKey = "").getOrThrow() }
        runBlocking { SourceRegistry.probeCandidate(edited) }

        assertEquals("", edited.apiKey)
        assertEquals(muzo.id, edited.id)
        assertTrue(otherAddonKeys.isNotEmpty() && otherAddonKeys.all { it == null })
    }

    @Test
    fun aCdnOutageIsAFailureToRetryNotAMiss() = withMuzo(copySec = 207, cdnDown = true) { muzo ->
        val failures = SourceResolver.SourceFailures()
        val stream = runBlocking {
            kotlinx.coroutines.withContext(failures) {
                SourceResolver.bestAcross(listOf(muzo), track, StreamRequest.Lossless)
            }
        }

        assertNull(stream)
        assertTrue(failures.any)
    }

    @Test
    fun aSpentDailyQuotaStopsAskingUntilItResets() = withMuzo(copySec = 207, quotaSpent = true) { muzo ->
        assertNull(best(muzo, track))
        assertNull(best(muzo, track.copy(videoId = "bcdefghijkl")))

        assertEquals(listOf("abcdefghijk"), asked)
        assertTrue(runBlocking { muzo.health() } is SourceHealth.Unreachable)
    }

    private val track = TrackMatcher.Target(title = "Song", artist = "Artist", durationSec = 207, videoId = "abcdefghijk")

    private fun best(source: AddonSource, target: TrackMatcher.Target) = runBlocking {
        SourceResolver.bestAcross(listOf(source), target, StreamRequest.Lossless)?.second
    }

    @Test
    fun theTracksOwnVideoIdIsAskedAndItsFlacPlaysWithItsMeasuredLength() = withMuzo(copySec = 208) { muzo ->
        val stream = best(muzo, track)

        assertEquals(listOf("abcdefghijk"), asked)
        assertEquals(208, stream?.durationSec)
        assertEquals(true, stream?.format?.isLossless)
        assertEquals(muzo.configId, stream?.sourceConfigId)
    }

    @Test
    fun flacProbeFinishesAfterTheHeaderEvenWhenTheServerIgnoresRange() {
        MockWebServer().use { server ->
            server.enqueue(
                MockResponse().setBody(Buffer().write(flacHead(208)).write(ByteArray(128)))
                    .setSocketPolicy(SocketPolicy.DISCONNECT_DURING_RESPONSE_BODY),
            )
            val url = server.url("/audio.flac").toString()
            assertEquals<Pair<Int, Long?>?>(208 to null, runBlocking { AddonClient(url).flacInfo(url) })
        }
    }

    @Test
    fun aCopyOfAnotherCutIsRefusedAndSaidWhy() = withMuzo(copySec = 342) { muzo ->
        assertNull(best(muzo, track))
        assertEquals(
            "Muzo copy is 5:42, track is 3:27 (duration mismatch)",
            com.music.laya.data.NerdStats.upgradeMisses.value["abcdefghijk"],
        )
    }

    @Test
    fun aDeadCdnFallsThroughToAMirrorThatServesTheFile() = withMuzo(copySec = 207, deadFirst = true) { muzo ->
        assertTrue(best(muzo, track)!!.url.endsWith("/a.flac?sig=1"))
    }

    @Test
    fun aTrackWithNoYouTubeIdIsNeverAsked() = withMuzo(copySec = 207) { muzo ->
        assertNull(best(muzo, track.copy(videoId = null)))
        assertTrue(asked.isEmpty())
    }

    @Test
    fun theKeyIsCheckedWithoutSpendingALookup() = withMuzo(copySec = 207) { muzo ->
        assertTrue(runBlocking { muzo.health() }.isOk)
        val unkeyed = AddonSource(muzo.config.copy(apiKey = "wrong"))
        assertTrue(runBlocking { unkeyed.health() } is SourceHealth.Rejected)
        assertTrue(asked.isEmpty())
    }

    @Test
    fun aMuzoAddressNeedsAKeyAndBecomesItsEndpoint() = runBlocking {
        assertTrue(SourceRegistry.identify("https://data.kouzu.in/", apiKey = "").isFailure)

        val config = SourceRegistry.identify("https://data.kouzu.in/api/v1/stream/lossless", apiKey = " k ").getOrThrow()

        assertEquals("https://data.kouzu.in/api/v1/stream/lossless", config.baseUrl)
        assertEquals("k", config.apiKey)
        assertEquals("Muzo", config.displayName)
        assertEquals(SourceKind.ADDON, config.kind)
    }

    @Test
    fun anAddedMuzoIsAskedBeforeTheAddonsAlreadyThere() {
        val plain = SourceConfig(kind = SourceKind.ADDON, baseUrl = "https://plain.example")
        val muzo = SourceConfig(kind = SourceKind.ADDON, baseUrl = "https://data.kouzu.in/api/v1/stream/lossless", apiKey = "k")
        try {
            SourceRegistry.add(plain)
            SourceRegistry.add(muzo)

            val addons = SourceRegistry.configs.value.filter { it.kind.isUserAdded }
            assertEquals(muzo.id, addons.first().id)
        } finally {
            SourceRegistry.remove(muzo.id)
            SourceRegistry.remove(plain.id)
        }
    }
}
