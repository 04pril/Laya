package com.music.laya.connect

import com.music.laya.data.listentogether.PartyTrack
import com.music.laya.data.model.QueueEntryIdentity
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class ConnectProtocolTest {
    private fun track(i: Int) = PartyTrack(videoId = "v$i", title = "Song $i", artist = "A", durationMs = 200_000)

    @Test
    fun everyMessageSurvivesRoundTrip() {
        val playback = ConnectPlayback(listOf(track(1), track(2)), 1, isPlaying = true, positionMs = 42_000)
        val messages = listOf(
            ConnectMessage.Hello(1, "id", "Pixel", ConnectPlatform.ANDROID, "bm9uY2U="),
            ConnectMessage.Welcome(1, "id2", "PC", ConnectPlatform.DESKTOP, "bm9uY2U=", known = true),
            ConnectMessage.Auth("mac"),
            ConnectMessage.AuthOk("mac"),
            ConnectMessage.PairStart("pub"),
            ConnectMessage.PairCommit("pub", "commit"),
            ConnectMessage.PairNonce("n"),
            ConnectMessage.PairReveal("n"),
            ConnectMessage.PairAccepted("m"),
            ConnectMessage.PairDone("m"),
            ConnectMessage.State(playback),
            ConnectMessage.State(null),
            ConnectMessage.Handoff("h1", playback),
            ConnectMessage.HandoffRequest("h2"),
            ConnectMessage.HandoffResult("h3", ok = false, reason = ConnectReason.BUSY),
            ConnectMessage.Control(ConnectAction.SEEK, 1_000),
            ConnectMessage.Ping,
            ConnectMessage.Pong,
            ConnectMessage.Bye(ConnectReason.VERSION),
        )
        messages.forEach { assertEquals(it, ConnectCodec.decode(ConnectCodec.encode(it))) }
        val withLocalEntry = ConnectMessage.Handoff("h1", playback.copy(localEntry = QueueEntryIdentity("v2", "id", 0)))
        assertEquals(ConnectMessage.Handoff("h1", playback), ConnectCodec.decode(ConnectCodec.encode(withLocalEntry)))
    }

    @Test
    fun wireNamesAndJsonMatchPc() {
        val names = listOf("android", "desktop", "other")
        assertEquals(names, ConnectPlatform.entries.map { it.wire })
        ConnectPlatform.entries.zip(names).forEach { (platform, wire) ->
            val hello = ConnectMessage.Hello(1, "id", "PC", platform, "n")
            assertEquals("""{"t":"hello","v":1,"id":"id","name":"PC","platform":"$wire","nonce":"n"}""", ConnectCodec.encode(hello))
            assertEquals(platform, ConnectPlatform.fromWire(wire))
        }
        assertEquals("""{"t":"ping"}""", ConnectCodec.encode(ConnectMessage.Ping))
    }

    @Test
    fun unknownFieldsAreIgnoredAndUnknownTypesAreDropped() {
        val newer = """{"t":"control","action":"PLAY","volume":0.5}"""
        assertEquals(ConnectMessage.Control(ConnectAction.PLAY), ConnectCodec.decode(newer))
        assertNull(ConnectCodec.decode("""{"t":"teleport"}"""))
        assertNull(ConnectCodec.decode("not json"))
    }

    @Test
    fun positionMovesOnlyWhilePlayingAndStaysInsideTrack() {
        val playing = ConnectPlayback(listOf(track(1)), 0, isPlaying = true, positionMs = 10_000)
        assertEquals(12_500L, playing.positionAfter(2_500))
        assertEquals(200_000L, playing.positionAfter(10_000_000))
        assertEquals(10_000L, playing.copy(isPlaying = false).positionAfter(2_500))
        assertEquals(10_000L, playing.positionAfter(-50))
    }

    @Test
    fun longQueueIsCutAroundCurrentTrack() {
        val queue = (0 until 1_000).map(::track)
        val cut = ConnectPlayback.windowed(queue, 500, isPlaying = true, positionMs = 5)!!
        assertEquals(ConnectPlayback.MAX_QUEUE, cut.queue.size)
        assertEquals("v500", cut.track?.videoId)
        assertEquals(ConnectPlayback.MAX_AHEAD, cut.queue.size - cut.index - 1)

        val nearStart = ConnectPlayback.windowed(queue, 3, isPlaying = false, positionMs = 0)!!
        assertEquals("v3", nearStart.track?.videoId)
        assertEquals(3, nearStart.index)

        val short = ConnectPlayback.windowed(queue.take(5), 4, isPlaying = false, positionMs = 0)!!
        assertEquals(5, short.queue.size)
        assertNull(ConnectPlayback.windowed(queue.take(5), 5, isPlaying = false, positionMs = 0))
    }
}
