package com.music.laya.data.sources

import com.music.laya.data.sources.addon.AddonClient
import com.sun.net.httpserver.HttpServer
import kotlinx.coroutines.runBlocking
import java.net.InetSocketAddress
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals

/** A stream URL the player could not play is asked for again; every other kept answer still saves its call. */
class AddonForgetStreamTest {
    private lateinit var server: HttpServer
    private val base get() = "http://127.0.0.1:${server.address.port}"
    private val asked = mutableListOf<String>()
    private val added = mutableListOf<String>()

    /** `/one` and `/two` are two addons; every `/stream` and `/search` answer names a new link. Id `row` has one in its search row only. */
    @BeforeTest
    fun start() {
        server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/") { ex ->
            val path = ex.requestURI.path
            val body = when {
                path.endsWith("/manifest.json") -> """{"id":"a","name":"A","resources":["search","stream"]}"""
                else -> {
                    asked += path
                    val link = "$base/audio/${asked.size}.flac"
                    when {
                        path.endsWith("/search") -> """{"tracks":[{"id":"row","title":"Song","artist":"Artist","streamURL":"$link"}]}"""
                        path.endsWith("/row") -> """{"error":"nothing here"}"""
                        else -> """{"url":"$link","urls":["$link","$link?mirror"],"format":"flac"}"""
                    }
                }
            }
            ex.sendResponseHeaders(200, body.length.toLong())
            ex.responseBody.use { it.write(body.toByteArray()) }
        }
        server.start()
    }

    @AfterTest
    fun stop() {
        added.forEach(SourceRegistry::remove)
        server.stop(0)
    }

    private fun addon(name: String): AddonSource {
        val config = SourceConfig(kind = SourceKind.ADDON, label = name, baseUrl = "$base/$name")
        SourceRegistry.add(config)
        added += config.id
        return SourceRegistry.instance(config.id) as AddonSource
    }

    private fun AddonSource.link(id: String, request: StreamRequest = StreamRequest.Lossless) =
        runBlocking { stream(id, request) }!!.url

    @Test
    fun theFailedTrackIsAskedForAgain() {
        val one = addon("one")
        val dead = one.link("x")
        assertEquals(dead, one.link("x"), "an ordinary repeat keeps the answer")

        SourceRegistry.forgetStream(one.configId, "x", dead)

        val fresh = one.link("x")
        assertEquals("$base/audio/2.flac", fresh)
        assertEquals(fresh, one.link("x"))
        assertEquals(listOf("/one/stream/x", "/one/stream/x"), asked)
    }

    @Test
    fun keyedAddonAlsoRefreshesOnlyTheFailedTrack() = runBlocking {
        val keyed = AddonClient("$base/keyed", apiKey = "test")
        val dead = keyed.stream("x", AddonClient.TIER_LOSSLESS).getOrThrow().url
        val other = keyed.stream("y", AddonClient.TIER_LOSSLESS).getOrThrow().url

        keyed.forgetStream("x", dead)

        assertEquals(other, keyed.stream("y", AddonClient.TIER_LOSSLESS).getOrThrow().url)
        assertEquals("$base/audio/3.flac", keyed.stream("x", AddonClient.TIER_LOSSLESS).getOrThrow().url)
    }

    @Test
    fun onlyTheFailedSourceAndTrackAreRefreshedAcrossTiers() {
        val one = addon("one")
        val two = addon("two")
        val dead = one.link("x")
        one.link("x", StreamRequest.Best)
        val otherTrack = one.link("y")
        val otherSource = two.link("x")

        SourceRegistry.forgetStream(one.configId, "x", dead)
        SourceRegistry.forgetStream("not-a-source", "y", otherTrack)

        assertEquals(otherTrack, one.link("y"))
        assertEquals(otherSource, two.link("x"))
        assertEquals(4, asked.size)
        assertEquals("$base/audio/5.flac", one.link("x", StreamRequest.Best))
    }

    @Test
    fun aLinkFromTheSearchRowIsSearchedForAgain() {
        val one = addon("one")
        fun search() = runBlocking { one.search("song", request = StreamRequest.Lossless) }
        search()
        val dead = one.link("row")
        search()
        assertEquals(dead, one.link("row"))
        assertEquals(listOf("/one/search", "/one/stream/row"), asked)

        SourceRegistry.forgetStream(one.configId, "row", dead)
        search()

        assertEquals("$base/audio/3.flac", one.link("row"))
        assertEquals(listOf("/one/search", "/one/stream/row", "/one/search", "/one/stream/row"), asked)
    }
}
