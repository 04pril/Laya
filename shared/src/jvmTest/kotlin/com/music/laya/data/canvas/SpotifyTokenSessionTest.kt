package com.music.laya.data.canvas

import com.music.laya.data.settings.AppSettings
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class SpotifyTokenSessionTest {
    @Test fun accountSwitchReplacesCachedAccessTokenAndClientIdentity() = runBlocking {
        withTokenSession {
            var harvests = 0
            SpotifyToken.harvester = { cookie ->
                harvests++
                when (cookie) {
                    "account-a" -> harvested("access-a", "client-a")
                    "account-b" -> harvested("access-b")
                    else -> error("unexpected fake account")
                }
            }
            assertEquals("access-a", SpotifyToken.accessToken())
            assertEquals("access-a", SpotifyToken.accessToken())
            assertEquals(1, harvests)
            assertEquals("client-token-a", SpotifyToken.clientToken {
                assertEquals("client-a", it)
                SpotifyToken.ClientGrant("client-token-a", 3600)
            })

            AppSettings.spotifySpdcToken.value = "account-b"

            assertNull(SpotifyToken.clientToken { error("prior account's client identity was reused") })
            assertEquals("access-b", SpotifyToken.accessToken())
            assertNull(SpotifyToken.clientToken { error("prior account's client ID survived the new harvest") })
            assertEquals(2, harvests)
        }
    }

    @Test fun accountSwitchDiscardsSuspendedHarvestAndQueuedOldRequest() = runBlocking {
        withTokenSession {
            val finishOldHarvest = CompletableDeferred<SpotifyToken.Harvested>()
            val harvests = mutableListOf<String>()
            SpotifyToken.harvester = { cookie ->
                harvests += cookie
                if (cookie == "account-a") finishOldHarvest.await() else harvested("access-b")
            }
            val old = async(start = CoroutineStart.UNDISPATCHED) { SpotifyToken.accessToken() }
            val queued = async(start = CoroutineStart.UNDISPATCHED) { SpotifyToken.accessToken() }

            AppSettings.spotifySpdcToken.value = "account-b"
            val current = async(start = CoroutineStart.UNDISPATCHED) { SpotifyToken.accessToken() }
            finishOldHarvest.complete(harvested("access-a", "client-a"))

            assertNull(old.await())
            assertNull(queued.await())
            assertEquals("access-b", current.await())
            assertEquals(listOf("account-a", "account-b"), harvests)
        }
    }

    @Test fun signOutDiscardsLateHarvest() = runBlocking {
        withTokenSession {
            val finishHarvest = CompletableDeferred<SpotifyToken.Harvested>()
            SpotifyToken.harvester = { finishHarvest.await() }
            val old = async(start = CoroutineStart.UNDISPATCHED) { SpotifyToken.accessToken() }

            AppSettings.spotifySpdcToken.value = ""
            finishHarvest.complete(harvested("access-a", "client-a"))

            assertNull(old.await())
            assertNull(SpotifyToken.accessToken())
            assertNull(SpotifyToken.clientToken { error("signed-out client request") })
        }
    }

    @Test fun invalidationDiscardsLateHarvestEvenWhenCookieIsRestored() = runBlocking {
        withTokenSession {
            val finishHarvest = CompletableDeferred<SpotifyToken.Harvested>()
            SpotifyToken.harvester = { finishHarvest.await() }
            val old = async(start = CoroutineStart.UNDISPATCHED) { SpotifyToken.accessToken() }

            SpotifyToken.invalidate()
            AppSettings.spotifySpdcToken.value = ""
            SpotifyToken.invalidate()
            AppSettings.spotifySpdcToken.value = "account-a"
            finishHarvest.complete(harvested("old-access"))

            assertNull(old.await())
            SpotifyToken.harvester = { harvested("fresh-access") }
            assertEquals("fresh-access", SpotifyToken.accessToken())
        }
    }

    @Test fun accountChangeStopsPreparingHarvestBeforeItSignsTheBrowserBackIn() = runBlocking {
        withTokenSession {
            val preparing = CompletableDeferred<Unit>()
            val routeReady = CompletableDeferred<Unit>()
            val browserSignIns = mutableListOf<String>()
            SpotifyToken.harvester = { cookie ->
                preparing.complete(Unit)
                routeReady.await()
                browserSignIns += cookie
                harvested("access-a")
            }
            val old = async(start = CoroutineStart.UNDISPATCHED) { SpotifyToken.accessToken() }
            preparing.await()

            AppSettings.spotifySpdcToken.value = ""
            SpotifyToken.invalidate()
            AppSettings.spotifySpdcToken.value = "account-a"
            SpotifyToken.invalidate()
            routeReady.complete(Unit)

            assertNull(old.await())
            assertEquals(emptyList<String>(), browserSignIns, "the disconnected session signed the browser back in")
            assertEquals("access-a", SpotifyToken.accessToken())
            assertEquals(listOf("account-a"), browserSignIns)
        }
    }

    @Test fun accountSwitchDiscardsLateClientToken() = runBlocking {
        withTokenSession {
            SpotifyToken.harvester = { harvested("access", "client-id") }
            assertEquals("access", SpotifyToken.accessToken())

            assertNull(SpotifyToken.clientToken {
                AppSettings.spotifySpdcToken.value = "account-b"
                SpotifyToken.ClientGrant("old-client-token", 3600)
            })
            SpotifyToken.harvester = { harvested("new-access", "new-client-id") }
            assertEquals("new-access", SpotifyToken.accessToken())
            assertEquals("fresh-client-token", SpotifyToken.clientToken {
                assertEquals("new-client-id", it)
                SpotifyToken.ClientGrant("fresh-client-token", 3600)
            })
            assertEquals("fresh-client-token", SpotifyToken.clientToken { error("valid client token was not cached") })
        }
    }

    private inline fun withTokenSession(block: () -> Unit) {
        val previousCookie = AppSettings.spotifySpdcToken.value
        val previousHarvester = SpotifyToken.harvester
        try {
            SpotifyToken.invalidate()
            AppSettings.spotifySpdcToken.value = "account-a"
            block()
        } finally {
            SpotifyToken.harvester = previousHarvester
            AppSettings.spotifySpdcToken.value = previousCookie
            SpotifyToken.invalidate()
        }
    }

    private fun harvested(token: String, clientId: String? = null) =
        SpotifyToken.Harvested(token, Long.MAX_VALUE, clientId)
}
