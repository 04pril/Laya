package com.music.laya.data.innertube

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull

class PlaybackResolutionTest {
    @Test
    fun foregroundWaiterGetsTheGateBeforeExplicitAndUntaggedBackgroundWork() = runBlocking {
        withTimeout(5_000) {
            val gate = ExtractionGate()
            val entered = mutableListOf<String>()
            val releaseOwner = CompletableDeferred<Unit>()
            val owner = launch(start = CoroutineStart.UNDISPATCHED) {
                gate.withPermit {
                    entered += "owner"
                    releaseOwner.await()
                }
            }
            val background = launch(ExtractionPriority(false), start = CoroutineStart.UNDISPATCHED) {
                gate.withPermit { entered += "warmup" }
            }
            val video = launch(start = CoroutineStart.UNDISPATCHED) {
                gate.withPermit { entered += "video" }
            }
            val foreground = launch(ExtractionPriority(true), start = CoroutineStart.UNDISPATCHED) {
                gate.withPermit { entered += "playback" }
            }
            val download = launch(start = CoroutineStart.UNDISPATCHED) {
                gate.withPermit { entered += "download" }
            }
            assertEquals(listOf("owner"), entered)
            releaseOwner.complete(Unit)
            joinAll(owner, foreground, background, video, download)
            assertEquals(listOf("owner", "playback", "warmup", "video", "download"), entered)
        }
    }

    @Test
    fun latestForegroundWaiterGoesBeforeAnOlderForegroundWaiter() = runBlocking {
        withTimeout(5_000) {
            val gate = ExtractionGate()
            val releaseOwner = CompletableDeferred<Unit>()
            val entered = mutableListOf<String>()
            launch(start = CoroutineStart.UNDISPATCHED) { gate.withPermit { releaseOwner.await() } }
            val older = launch(ExtractionPriority(true), start = CoroutineStart.UNDISPATCHED) {
                gate.withPermit { entered += "older" }
            }
            val latest = launch(ExtractionPriority(true), start = CoroutineStart.UNDISPATCHED) {
                gate.withPermit { entered += "latest" }
            }
            releaseOwner.complete(Unit)
            joinAll(older, latest)
            assertEquals(listOf("latest", "older"), entered)
        }
    }

    @Test
    fun joiningAQueuedWarmFlightMakesItTheNewestForegroundRequest() = runBlocking {
        val session = PlaybackResolutionSession()
        try {
            withTimeout(5_000) {
                val gate = ExtractionGate()
                val flights = PlaybackResolutionFlights<String, Unit>(session, Dispatchers.Unconfined)
                val releaseOwner = CompletableDeferred<Unit>()
                val entered = mutableListOf<String>()
                launch(start = CoroutineStart.UNDISPATCHED) { gate.withPermit { releaseOwner.await() } }
                val warm = launch(start = CoroutineStart.UNDISPATCHED) {
                    flights.resolve("A", foreground = false) { gate.withPermit { entered += "A" } }
                }
                val other = launch(start = CoroutineStart.UNDISPATCHED) {
                    flights.resolve("B") { gate.withPermit { entered += "B" } }
                }
                val playback = launch(start = CoroutineStart.UNDISPATCHED) {
                    flights.resolve("A") { error("Playback must join the warm flight") }
                }
                releaseOwner.complete(Unit)
                joinAll(warm, other, playback)
                assertEquals(listOf("A", "B"), entered)
            }
        } finally {
            session.reset()
        }
    }

    @Test
    fun foregroundJoinsAndPromotesTheSameWalkEvenAfterTheWarmWaiterCancels() = runBlocking {
        val session = PlaybackResolutionSession()
        try {
            withTimeout(5_000) {
                val gate = ExtractionGate()
                val flights = PlaybackResolutionFlights<String, String>(session, Dispatchers.Unconfined)
                val releaseOwner = CompletableDeferred<Unit>()
                val entered = mutableListOf<String>()
                launch(start = CoroutineStart.UNDISPATCHED) { gate.withPermit { releaseOwner.await() } }
                val background = launch(ExtractionPriority(false), start = CoroutineStart.UNDISPATCHED) {
                    gate.withPermit { entered += "other warmup" }
                }
                val warm = async(start = CoroutineStart.UNDISPATCHED) {
                    flights.resolve("track", foreground = false) {
                        gate.withPermit {
                            entered += "track"
                            "original walk"
                        }
                    }
                }
                warm.cancelAndJoin()
                val playback = async(start = CoroutineStart.UNDISPATCHED) {
                    flights.resolve("track") { error("Foreground must join the existing walk") }
                }
                assertEquals(emptyList(), entered)
                releaseOwner.complete(Unit)
                assertEquals("original walk", playback.await())
                background.join()
                assertEquals(listOf("track", "other warmup"), entered)
            }
        } finally {
            session.reset()
        }
    }

    @Test
    fun sharedWalkReturnsToBackgroundOrderWhenItsForegroundWaiterCancels() = runBlocking {
        val session = PlaybackResolutionSession()
        try {
            withTimeout(5_000) {
                val gate = ExtractionGate()
                val flights = PlaybackResolutionFlights<String, Unit>(session, Dispatchers.Unconfined)
                val releaseOwner = CompletableDeferred<Unit>()
                val entered = mutableListOf<String>()
                launch(start = CoroutineStart.UNDISPATCHED) { gate.withPermit { releaseOwner.await() } }
                val background = launch(ExtractionPriority(false), start = CoroutineStart.UNDISPATCHED) {
                    gate.withPermit { entered += "other warmup" }
                }
                val warm = launch(start = CoroutineStart.UNDISPATCHED) {
                    flights.resolve("skipped", foreground = false) {
                        gate.withPermit { entered += "skipped" }
                    }
                }
                val skipped = launch(start = CoroutineStart.UNDISPATCHED) {
                    flights.resolve("skipped") { error("Foreground must join the existing walk") }
                }
                skipped.cancelAndJoin()
                val current = launch(start = CoroutineStart.UNDISPATCHED) {
                    flights.resolve("current") { gate.withPermit { entered += "current" } }
                }

                releaseOwner.complete(Unit)
                joinAll(current, background, warm)
                assertEquals(listOf("current", "other warmup", "skipped"), entered)
            }
        } finally {
            session.reset()
        }
    }

    @Test
    fun cancellingNewestForegroundWaiterRestoresPreviousRecencyOrder() = runBlocking {
        val session = PlaybackResolutionSession()
        try {
            withTimeout(5_000) {
                val gate = ExtractionGate()
                val flights = PlaybackResolutionFlights<String, Unit>(session, Dispatchers.Unconfined)
                val releaseOwner = CompletableDeferred<Unit>()
                val entered = mutableListOf<String>()
                launch(start = CoroutineStart.UNDISPATCHED) { gate.withPermit { releaseOwner.await() } }
                val firstA = launch(start = CoroutineStart.UNDISPATCHED) {
                    flights.resolve("A") { gate.withPermit { entered += "A" } }
                }
                val b = launch(start = CoroutineStart.UNDISPATCHED) {
                    flights.resolve("B") { gate.withPermit { entered += "B" } }
                }
                val newerA = launch(start = CoroutineStart.UNDISPATCHED) {
                    flights.resolve("A") { error("Must join existing flight A") }
                }
                newerA.cancelAndJoin()

                releaseOwner.complete(Unit)
                joinAll(firstA, b)
                assertEquals(listOf("B", "A"), entered)
            }
        } finally {
            session.reset()
        }
    }

    @Test
    fun backgroundCoroutineContextKeepsDefaultResolveInBackground() = runBlocking {
        val session = PlaybackResolutionSession()
        try {
            withTimeout(5_000) {
                val gate = ExtractionGate()
                val flights = PlaybackResolutionFlights<String, Unit>(session, Dispatchers.Unconfined)
                val releaseOwner = CompletableDeferred<Unit>()
                val entered = mutableListOf<String>()
                launch(start = CoroutineStart.UNDISPATCHED) { gate.withPermit { releaseOwner.await() } }
                val foreground = launch(start = CoroutineStart.UNDISPATCHED) {
                    flights.resolve("playing") { gate.withPermit { entered += "playing" } }
                }
                val fallbackPrefetch = launch(ExtractionPriority(false), start = CoroutineStart.UNDISPATCHED) {
                    flights.resolve("prefetch") { gate.withPermit { entered += "prefetch" } }
                }

                releaseOwner.complete(Unit)
                joinAll(foreground, fallbackPrefetch)
                assertEquals(listOf("playing", "prefetch"), entered)
            }
        } finally {
            session.reset()
        }
    }

    @Test
    fun sessionResetDiscardsPreparedAudioAndRejectsAStaleWalk() = runBlocking {
        val session = PlaybackResolutionSession()
        val allowOldPublish = CompletableDeferred<Unit>()
        try {
            withTimeout(5_000) {
                val prepared = mutableMapOf<String, String>()
                val flights = PlaybackResolutionFlights<String, String>(session, Dispatchers.Unconfined) { prepared.clear() }
                flights.resolve("other track") {
                    "old cached audio".also { commit { prepared["other track"] = it } }
                }
                val oldStarted = CompletableDeferred<Unit>()
                val oldPublished = CompletableDeferred<Boolean>()
                val old = async(start = CoroutineStart.UNDISPATCHED) {
                    flights.resolve("track") {
                        try {
                            oldStarted.complete(Unit)
                            awaitCancellation()
                        } finally {
                            withContext(NonCancellable) {
                                allowOldPublish.await()
                                oldPublished.complete(runCatching { commit { prepared["track"] = "old audio" } }.isSuccess)
                            }
                        }
                    }
                }
                oldStarted.await()
                session.reset()
                assertNull(flights.read { prepared["other track"] })
                val fresh = flights.resolve("track") { "new audio".also { commit { prepared["track"] = it } } }
                assertEquals("new audio", fresh)

                allowOldPublish.complete(Unit)
                assertFailsWith<CancellationException> { old.await() }
                assertFalse(oldPublished.await())
                assertEquals("new audio", flights.read { prepared["track"] })
            }
        } finally {
            allowOldPublish.complete(Unit)
            session.reset()
        }
    }
}
