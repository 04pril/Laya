package com.music.laya.data.innertube

import com.metrolist.innertubex.InnerTube
import com.metrolist.innertubex.InnerTubeHttpException
import com.metrolist.innertubex.models.YouTubeClient
import io.ktor.client.HttpClient
import io.ktor.client.engine.HttpClientEngineBase
import io.ktor.client.engine.HttpClientEngineConfig
import io.ktor.client.engine.callContext
import io.ktor.client.plugins.contentnegotiation.ContentNegotiation
import io.ktor.client.request.HttpRequestData
import io.ktor.client.request.HttpResponseData
import io.ktor.http.Headers
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpProtocolVersion
import io.ktor.http.HttpStatusCode
import io.ktor.http.content.OutgoingContent
import io.ktor.http.encodedPath
import io.ktor.serialization.kotlinx.json.json
import io.ktor.util.date.GMTDate
import io.ktor.utils.io.ByteReadChannel
import io.ktor.utils.io.InternalAPI
import java.io.IOException
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.supervisorScope
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertSame

class RegularYouTubePlayerTest {
    private val primary = YouTubeClient.VISIONOS_0_1.copy(useMusicPlayerEndpoint = false)
    private val fallback = YouTubeClient.VISIONOS.copy(useMusicPlayerEndpoint = false)
    private val payload = Json.parseToJsonElement(
        """{"streamingData":{"adaptiveFormats":[{"mimeType":"audio/mp4; codecs=\"mp4a.40.2\"",
            "url":"https://rr1---sn.googlevideo.com/videoplayback?itag=140"}]}}""",
    ).jsonObject

    private data class Call(val profile: YouTubeClient, val video: String, val visitor: String)

    private class Transport(
        initialVisitor: String? = "old",
        fetch: suspend () -> String? = { "new" },
        respond: suspend (Call) -> Unit = {},
        payload: JsonObject,
    ) {
        val calls = mutableListOf<Call>()
        var refreshes = 0
            private set
        var invalidations = 0
            private set

        val player = RegularYouTubePlayer(initialVisitor, {
            refreshes++
            fetch()
        }, invalidateVisitor = { invalidations++ }) { profile, video, visitor ->
            val call = Call(profile, video, visitor)
            calls += call
            respond(call)
            payload
        }
    }

    @OptIn(InternalAPI::class)
    private class PlayerEngine(private val respond: suspend (HttpRequestData) -> Pair<HttpStatusCode, String>) :
        HttpClientEngineBase("test-player") {
        override val config = HttpClientEngineConfig()

        override suspend fun execute(data: HttpRequestData): HttpResponseData {
            val (status, body) = respond(data)
            return HttpResponseData(
                status, GMTDate(), Headers.Empty, HttpProtocolVersion.HTTP_1_1, ByteReadChannel(body), callContext(),
            )
        }
    }

    private fun badRequest() = InnerTubeHttpException("player:VISIONOS", HttpStatusCode.BadRequest)

    @Test fun healthySessionUsesOnlyThePrimaryRequest() = runBlocking {
        val wire = Transport(payload = payload)

        assertEquals(RegularYouTubePlayer.Answer(payload, primary), wire.player.request("first"))
        assertEquals(listOf(Call(primary, "first", "old")), wire.calls)
        assertEquals(0, wire.refreshes)
    }

    @Test fun poisonedVisitorIsReplacedAndTheReplacementIsReused() = runBlocking {
        val wire = Transport(respond = { if (it.visitor == "old") throw badRequest() }, payload = payload)

        assertEquals(primary, wire.player.request("first")?.profile)
        assertEquals(primary, wire.player.request("next")?.profile)
        assertEquals(
            listOf(Call(primary, "first", "old"), Call(primary, "first", "new"), Call(primary, "next", "new")),
            wire.calls,
        )
        assertEquals(1, wire.refreshes)
    }

    @Test fun overlappingBadRequestsShareOneRefresh() = runBlocking {
        val release = CompletableDeferred<Unit>()
        val wire = Transport(respond = {
            if (it.visitor == "old") {
                release.await()
                throw badRequest()
            }
        }, payload = payload)

        val first = async(start = CoroutineStart.UNDISPATCHED) { wire.player.request("first") }
        val second = async(start = CoroutineStart.UNDISPATCHED) { wire.player.request("second") }
        assertEquals(listOf(Call(primary, "first", "old"), Call(primary, "second", "old")), wire.calls)
        release.complete(Unit)
        assertEquals(primary, first.await()?.profile)
        assertEquals(primary, second.await()?.profile)
        assertEquals(1, wire.refreshes)
        assertEquals(setOf(Call(primary, "first", "new"), Call(primary, "second", "new")), wire.calls.drop(2).toSet())
    }

    @Test fun innerTubeSessionPublicationDoesNotCancelTheOverlappingPlayerCall() = runBlocking {
        val secondInFlight = CompletableDeferred<Unit>()
        val refreshes = AtomicInteger()
        val engine = PlayerEngine { request ->
            when (request.url.encodedPath) {
                "/sw.js_data" -> {
                    refreshes.incrementAndGet()
                    HttpStatusCode.OK to ")]}'\n[[null,null,[[[null,null,null,null,null,null,null,null,null,null,null,null,null,\"new\"]]]]]"
                }
                "/youtubei/v1/player" -> {
                    val body = (request.body as OutgoingContent.ByteArrayContent).bytes().decodeToString()
                    val video = Json.parseToJsonElement(body).jsonObject.getValue("videoId").jsonPrimitive.content
                    when (request.headers["X-Goog-Visitor-Id"]) {
                        "old" -> {
                            if (video == "second") {
                                secondInFlight.complete(Unit)
                                awaitCancellation()
                            }
                            HttpStatusCode.BadRequest to "{}"
                        }
                        "new" -> HttpStatusCode.OK to """{"videoDetails":{"videoId":"$video"}}"""
                        else -> error("Player request used an unexpected visitor")
                    }
                }
                else -> error("Unexpected endpoint: ${request.url.encodedPath}")
            }
        }
        val client = HttpClient(engine) { install(ContentNegotiation) { json() } }
        val playback = InnerTube(client).apply { visitorData = "old" }
        try {
            val player = RegularYouTubePlayer(playback)
            withTimeout(5_000) {
                val second = async { player.request("second") }
                secondInFlight.await()
                val firstAnswer = assertNotNull(player.request("first"))
                val secondAnswer = assertNotNull(second.await())
                assertEquals(primary, firstAnswer.profile)
                assertEquals(primary, secondAnswer.profile)
                assertEquals("first", firstAnswer.response["videoDetails"]?.jsonObject?.get("videoId")?.jsonPrimitive?.content)
                assertEquals("second", secondAnswer.response["videoDetails"]?.jsonObject?.get("videoId")?.jsonPrimitive?.content)
                assertEquals(1, refreshes.get())
            }
        } finally {
            playback.close()
            client.close()
            engine.close()
        }
    }

    @Test fun fallbackSuppliesItsUserAgentAndIsPreferredUntilItAlsoFails() = runBlocking {
        val visitors = listOf("new", "newer").iterator()
        val wire = Transport(fetch = { visitors.next() }, respond = {
            if (it.profile == primary && it.visitor != "newer" || it.video == "third" && it.visitor == "new") {
                throw badRequest()
            }
        }, payload = payload)

        val first = assertNotNull(wire.player.request("first"))
        assertEquals(fallback, first.profile)
        val audio = assertNotNull(RegularYouTubeParser.pickAdaptiveAudio(first.response, false, first.profile))
        assertEquals(YouTubeClient.VISIONOS.userAgent, audio.headers[HttpHeaders.UserAgent])
        assertEquals(fallback, wire.player.request("next")?.profile)
        assertEquals(1, wire.refreshes)
        assertEquals(primary, wire.player.request("third")?.profile)
        assertEquals(primary, wire.player.request("fourth")?.profile)
        assertEquals(2, wire.refreshes)
        assertEquals(
            listOf(
                Call(primary, "first", "old"), Call(primary, "first", "new"), Call(fallback, "first", "new"),
                Call(fallback, "next", "new"), Call(fallback, "third", "new"), Call(primary, "third", "newer"),
                Call(primary, "fourth", "newer"),
            ),
            wire.calls,
        )
    }

    @Test fun unusableRefreshFallsBackWithThePreviousVisitor() = runBlocking {
        for (visitor in listOf("old", " ", null)) {
            val wire = Transport(
                fetch = { visitor },
                respond = { if (it.profile == primary) throw badRequest() },
                payload = payload,
            )

            assertEquals(fallback, wire.player.request("first")?.profile)
            assertEquals(listOf(Call(primary, "first", "old"), Call(fallback, "first", "old")), wire.calls)
            assertEquals(1, wire.refreshes)
        }
    }

    @Test fun otherPlayerFailuresArePropagatedWithoutRecovery() = runBlocking {
        val failures = listOf(
            InnerTubeHttpException("player:VISIONOS", HttpStatusCode.Forbidden),
            InnerTubeHttpException("player:VISIONOS", HttpStatusCode.TooManyRequests),
            InnerTubeHttpException("player:VISIONOS", HttpStatusCode.InternalServerError),
            IOException(),
        )
        for (failure in failures) {
            val wire = Transport(respond = { throw failure }, payload = payload)

            assertSame(failure, assertFailsWith<Exception> { wire.player.request("first") })
            assertEquals(listOf(Call(primary, "first", "old")), wire.calls)
            assertEquals(0, wire.refreshes)
        }
    }

    @Test fun internalRefreshTimeoutKeepsThePreviousVisitorForFallback() = runBlocking {
        val wire = Transport(
            fetch = { withTimeout(0) { awaitCancellation() } },
            respond = { if (it.profile == primary) throw badRequest() },
            payload = payload,
        )

        assertEquals(fallback, wire.player.request("first")?.profile)
        assertEquals(listOf(Call(primary, "first", "old"), Call(fallback, "first", "old")), wire.calls)
        assertEquals(1, wire.refreshes)
    }

    @Test fun internalBootstrapTimeoutDoesNotCancelTheCaller() = runBlocking {
        val wire = Transport(
            initialVisitor = null,
            fetch = { withTimeout(0) { awaitCancellation() } },
            payload = payload,
        )

        assertNull(wire.player.request("first"))
        assertEquals(emptyList(), wire.calls)
        assertEquals(1, wire.refreshes)
    }

    @Test fun cancellingTheCallerDuringRefreshDoesNotFallBack() = runBlocking {
        val wire = Transport(fetch = { awaitCancellation() }, respond = { throw badRequest() }, payload = payload)
        val caller = async(start = CoroutineStart.UNDISPATCHED) { wire.player.request("first") }

        caller.cancel()
        assertFailsWith<CancellationException> { caller.await() }
        assertEquals(listOf(Call(primary, "first", "old")), wire.calls)
        assertEquals(1, wire.refreshes)
    }

    @Test fun activeCallerRetriesInternalPlayerCancellationOnlyTwice() = runBlocking {
        val cancellation = CancellationException("InnerTube session changed")
        val wire = Transport(respond = { throw cancellation }, payload = payload)

        val failure = assertFailsWith<IllegalStateException> { wire.player.request("first") }
        assertSame(cancellation, failure.cause)
        assertEquals(List(3) { Call(primary, "first", "old") }, wire.calls)
        assertEquals(0, wire.refreshes)
    }

    @Test fun activeCallerThrowsOrdinaryFailureWhenSessionDisappearsOnInternalCancellation() = runBlocking {
        val cancellation = CancellationException("InnerTube session changed")
        val releaseSibling = CompletableDeferred<Unit>()
        val player = RegularYouTubePlayer(
            initialVisitor = "old",
            fetchVisitor = { null },
            requestPlayer = { _, video, _ ->
                if (video == "second") {
                    releaseSibling.await()
                    throw cancellation
                }
                throw badRequest()
            },
        )

        supervisorScope {
            val sibling = async(start = CoroutineStart.UNDISPATCHED) { player.request("second") }
            assertFailsWith<InnerTubeHttpException> { player.request("first") }
            releaseSibling.complete(Unit)
            val failure = assertFailsWith<IllegalStateException> { sibling.await() }
            assertEquals("YouTube guest session became unavailable during request", failure.message)
            assertSame(cancellation, generateSequence<Throwable>(failure) { it.cause }.last())
        }
    }

    @Test fun explicitProfileBootstrapsAndRetriesWithoutSwitchingClients() = runBlocking {
        val visitors = listOf("old", "new").iterator()
        val explicit = YouTubeClient.IOS_PRODUCER
        val wire = Transport(
            initialVisitor = null,
            fetch = { visitors.next() },
            respond = { if (it.visitor == "old") throw badRequest() },
            payload = payload,
        )

        assertEquals(explicit, wire.player.request("first", explicit)?.profile)
        assertEquals(listOf(Call(explicit, "first", "old"), Call(explicit, "first", "new")), wire.calls)
        assertEquals(2, wire.refreshes)
    }

    @Test fun exhaustedRecoveryClearsTheVisitorForTheNextAttempt() = runBlocking {
        val visitors = listOf("new", "newer").iterator()
        val wire = Transport(fetch = { visitors.next() }, respond = {
            if (it.visitor != "newer") throw badRequest()
        }, payload = payload)

        assertEquals(HttpStatusCode.BadRequest, assertFailsWith<InnerTubeHttpException> { wire.player.request("first") }.status)
        assertEquals(1, wire.refreshes)
        assertEquals(1, wire.invalidations)
        assertEquals(primary, wire.player.request("next")?.profile)
        assertEquals(2, wire.refreshes)
        assertEquals(
            listOf(
                Call(primary, "first", "old"), Call(primary, "first", "new"),
                Call(fallback, "first", "new"), Call(primary, "next", "newer"),
            ),
            wire.calls,
        )
    }

    @Test fun exhaustedExplicitRecoveryDoesNotInvalidateTheGuestSession() = runBlocking {
        val explicit = YouTubeClient.IOS_PRODUCER
        val wire = Transport(respond = { if (it.profile == explicit) throw badRequest() }, payload = payload)

        assertEquals(HttpStatusCode.BadRequest, assertFailsWith<InnerTubeHttpException> {
            wire.player.request("first", explicit)
        }.status)
        assertEquals(0, wire.invalidations)
        assertEquals(primary, wire.player.request("next")?.profile)
        assertEquals(listOf(Call(explicit, "first", "old"), Call(explicit, "first", "new"), Call(primary, "next", "new")), wire.calls)
        assertEquals(1, wire.refreshes)
    }
}
