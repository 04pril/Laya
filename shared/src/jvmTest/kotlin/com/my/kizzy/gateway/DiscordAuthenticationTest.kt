package com.my.kizzy.gateway

import com.music.laya.data.settings.AppSettings
import com.music.laya.data.settings.AppSettingsHost
import com.my.kizzy.gateway.entities.presence.Presence
import com.my.kizzy.rpc.DiscordAuthenticationRefused
import com.my.kizzy.rpc.KizzyRPC
import com.russhwolf.settings.MapSettings
import io.ktor.client.HttpClient
import io.ktor.client.engine.okhttp.OkHttp
import java.net.UnknownHostException
import java.util.concurrent.CopyOnWriteArrayList
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.job
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotSame
import kotlin.test.assertTrue

class DiscordAuthenticationTest {
    @Test
    fun authenticationCloseStopsLoopAndLaterPresencePushes() = runBlocking {
        MockWebServer().use { server ->
            server.enqueue(gatewayResponse(closeCode = 4004))
            val refused = CompletableDeferred<Unit>()
            val events = CopyOnWriteArrayList<String>()
            val gateway = server.gateway(events::add) { refused.complete(Unit) }
            try {
                gateway.connect()
                val loop = gateway.coroutineContext.job.children.single()
                withTimeout(10_000) {
                    refused.await()
                    loop.join()
                    repeat(2) { gateway.sendActivity(Presence(emptyList())) }
                }
                gateway.connect()
                gateway.retryNow()
                assertTrue(gateway.coroutineContext.job.children.none())
                assertEquals(1, server.requestCount)
                assertEquals(1, events.count { it.contains("retries_stopped reason=authentication_refused") })
                assertTrue(events.none { it.contains("reconnect_wait") || it.contains(FIXTURE_TOKEN) })
            } finally {
                gateway.close()
            }
        }
    }

    @Test
    fun otherCloseCodeStillReconnects() = runBlocking {
        MockWebServer().use { server ->
            server.enqueue(gatewayResponse(closeCode = 4000))
            server.enqueue(gatewayResponse())
            val ready = CompletableDeferred<Unit>()
            val refused = CompletableDeferred<Unit>()
            val gateway = server.gateway({ if (it == "Discord gateway READY") ready.complete(Unit) }) {
                refused.complete(Unit)
            }
            try {
                gateway.connect()
                withTimeout(10_000) { ready.await() }
                assertTrue(gateway.isWebSocketConnected())
                assertEquals(2, server.requestCount)
                assertFalse(refused.isCompleted)
            } finally {
                gateway.close()
            }
        }
    }

    @Test
    fun newSignInWithSameTokenCanConnectAfterRefusal() = runBlocking {
        val preferences = MapSettings()
        val host = AppSettingsHost()
        AppSettings.init(preferences, host)
        try {
            MockWebServer().use { server ->
                server.enqueue(gatewayResponse(closeCode = 4004))
                server.enqueue(gatewayResponse())
                AppSettings.setDiscordToken(FIXTURE_TOKEN)
                val first = AppSettings.discordSignIn.value
                val refused = CompletableDeferred<Unit>()
                val gateway = server.gateway {
                    AppSettings.refuseDiscordSignIn(first)
                    refused.complete(Unit)
                }
                try {
                    gateway.connect()
                    withTimeout(10_000) { refused.await() }
                    assertTrue(AppSettings.discordSignIn.value.refused)
                    AppSettings.init(preferences, host)
                    assertTrue(AppSettings.discordSignIn.value.refused)
                } finally {
                    gateway.close()
                }

                AppSettings.setDiscordToken(FIXTURE_TOKEN)
                val second = AppSettings.discordSignIn.value
                assertNotSame(first, second)
                assertEquals(first.token, second.token)
                assertFalse(second.refused)
                assertFalse(AppSettings.refuseDiscordSignIn(first))
                val ready = CompletableDeferred<Unit>()
                val replacement = server.gateway({ if (it == "Discord gateway READY") ready.complete(Unit) }) {
                    AppSettings.refuseDiscordSignIn(second)
                }
                try {
                    replacement.wakeAndAwait(ready)
                    assertTrue(replacement.isWebSocketConnected())
                    assertEquals(2, server.requestCount)
                    assertFalse(AppSettings.discordSignIn.value.refused)
                } finally {
                    replacement.close()
                }
            }
        } finally {
            AppSettings.clearDiscordAccount()
        }
    }

    @Test
    fun offlineProfileCheckDoesNotRefuseSignIn(): Unit = runBlocking {
        HttpClient(OkHttp) {
            engine { config { dns { throw UnknownHostException("offline fixture") } } }
        }.use { client ->
            val failure = profile(client, "https://offline.invalid/").exceptionOrNull()
            assertIs<UnknownHostException>(failure)
        }
    }

    @Test
    fun onlyUnauthorizedProfileResponseRefusesSignIn() = runBlocking {
        MockWebServer().use { server ->
            server.enqueue(MockResponse().setResponseCode(401))
            server.enqueue(MockResponse().setResponseCode(403))
            HttpClient(OkHttp).use { client ->
                val url = server.url("/users/@me").toString()
                assertIs<DiscordAuthenticationRefused>(profile(client, url).exceptionOrNull())
                val forbidden = profile(client, url)
                assertTrue(forbidden.isFailure)
                assertFalse(forbidden.exceptionOrNull() is DiscordAuthenticationRefused)
            }
        }
    }

    private suspend fun DiscordWebSocket.wakeAndAwait(ready: CompletableDeferred<Unit>) {
        connect()
        withTimeout(10_000) { ready.await() }
    }

    private fun MockWebServer.gateway(
        diagnostics: ((String) -> Unit)? = null,
        onRefused: () -> Unit,
    ) = DiscordWebSocket(
        token = FIXTURE_TOKEN,
        gatewayUrl = url("/gateway").toString().replaceFirst("http://", "ws://"),
        diagnostics = diagnostics,
        onAuthenticationRefused = onRefused,
    )

    private fun gatewayResponse(closeCode: Int? = null) =
        MockResponse().withWebSocketUpgrade(object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) {
                webSocket.send("""{"op":10,"d":{"heartbeat_interval":60000}}""")
            }

            override fun onMessage(webSocket: WebSocket, text: String) {
                if (Json.parseToJsonElement(text).jsonObject["op"]?.jsonPrimitive?.int != 2) return
                if (closeCode != null) {
                    webSocket.close(closeCode, "Authentication failed".takeIf { closeCode == 4004 })
                } else {
                    webSocket.send("""{"op":0,"t":"READY","s":1,"d":{}}""")
                }
            }

            override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
                webSocket.close(code, null)
            }
        })

    private suspend fun profile(client: HttpClient, url: String) =
        KizzyRPC.getUserInfo(client, url, FIXTURE_TOKEN, "Test", null)

    private companion object {
        const val FIXTURE_TOKEN = "fixture-token"
    }
}
