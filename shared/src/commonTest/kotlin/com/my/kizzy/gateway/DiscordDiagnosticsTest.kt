package com.my.kizzy.gateway

import kotlinx.coroutines.CancellationException
import kotlinx.io.IOException
import kotlin.test.Test
import kotlin.test.assertEquals

class DiscordDiagnosticsTest {
    @Test
    fun snapshotRepeatsGatewayStateAndAges() {
        assertEquals(
            "socketUp=false session=NONE ackAge=none lastDisconnect=none disconnectAge=none lastDrop=none dropAge=none",
            discordGatewaySnapshot(100, false, DiscordSession.NONE, null, null, null),
        )
        assertEquals(
            "socketUp=true session=RESUMED ackAge=400ms lastDisconnect=closed code=4009 reason=Session timed out " +
                "disconnectAge=9000ms lastDrop=heartbeat_watchdog dropAge=10000ms",
            discordGatewaySnapshot(
                10_000, true, DiscordSession.RESUMED, 9_600,
                DiscordDisconnect(1_000, discordClose(4009, "Session timed out")),
                DiscordDisconnect(0, "heartbeat_watchdog"),
            ),
        )
    }

    @Test
    fun terminalResultsDistinguishSendSkipAndTimeout() {
        val results = listOf(
            DiscordPushOutcome.SENT to "frame_sent",
            DiscordPushOutcome.DUPLICATE to "already_delivered",
            DiscordPushOutcome.TIMEOUT to "session_wait_timeout",
            DiscordPushOutcome.RPC_CLOSED to "failed stage=waiting_for_session error=rpc_closed",
            DiscordPushOutcome.SOCKET_DOWN to "failed stage=socket_send error=socket_down",
        )
        for ((outcome, expected) in results) {
            val lines = mutableListOf<String>()
            val push = DiscordPresencePush(1, lines::add)
            push.outcome = outcome
            push.finish(null, cancelled = false)
            assertEquals(listOf("Discord push #1 $expected"), lines)
        }
    }

    @Test
    fun cancelledPushIsNotAFailureAndOnlyReportsOnce() {
        val lines = mutableListOf<String>()
        val push = DiscordPresencePush(2, lines::add)
        push.markSuperseded()
        push.finish(CancellationException("private message"), cancelled = true)
        push.finish(null, cancelled = false)
        DiscordPresencePush(3, lines::add).finish(null, cancelled = true)
        assertEquals(listOf("Discord push #2 superseded", "Discord push #3 cancelled"), lines)
    }

    @Test
    fun errorsAndPeerReasonsNeverExposeUntrustedText() {
        val secretFields = "token=a session_id=b resume=wss://private.invalid user_id=c " +
            "username=d asset=https://asset.invalid/?token=e\n{\"payload\":\"private\"}"
        val error = IOException(secretFields)
        assertEquals("closed code=4000 reason=redacted", discordClose(4000, secretFields))
        assertEquals("IOException/io", discordFailure(error))
        val lines = mutableListOf<String>()
        for (stage in DiscordPushStage.entries) {
            val push = DiscordPresencePush(4, lines::add)
            push.stage = stage
            if (stage == DiscordPushStage.ASSET_UPLOAD) push.assetFallback(error, 502)
            push.finish(error, cancelled = false)
        }
        assertEquals(
            listOf(
                "Discord push #4 failed stage=prepare error=IOException/io",
                "Discord push #4 asset_fallback error=IOException/io http=502",
                "Discord push #4 failed stage=asset_upload error=IOException/io",
                "Discord push #4 failed stage=waiting_for_session error=IOException/io",
                "Discord push #4 failed stage=socket_send error=IOException/io",
            ),
            lines,
        )
    }

    @Test
    fun knownPeerReasonIsKeptWithDiscordsTrailingPeriod() {
        assertEquals("closed code=4004 reason=Authentication failed", discordClose(4004, "Authentication failed."))
    }

    private class GatewayLog {
        var now = 0L
        val lines = mutableListOf<String>()
        val log = DiscordGatewayLog({ now }, 120_000) { lines += it.removePrefix("Discord gateway ") }

        fun attempt(session: DiscordSession?, close: String, livedMs: Long) {
            log.connecting()
            log.event("connected")
            session?.let(log::session)
            now += livedMs
            log.event(close)
        }
    }

    @Test
    fun rejectedTokenLoopStaysBoundedAndStillShowsTheCloseCode() {
        val close = discordClose(4004, "Authentication failed.")
        val gateway = GatewayLog()
        repeat(10_000) { gateway.attempt(null, close, livedMs = 1_200) }

        assertEquals(listOf("connecting attempt=1", "connected", close), gateway.lines.take(3))
        assertEquals(
            ((1..8) + listOf(16, 32, 64, 128, 256, 512, 1024, 2048, 4096, 8192)).map { "connecting attempt=$it" },
            gateway.lines.filter { it.startsWith("connecting") },
        )
        assertEquals(18 * 3, gateway.lines.size)
    }

    @Test
    fun sessionThatKeepsBeingClosedStaysBounded() {
        val gateway = GatewayLog()
        repeat(1_000) { gateway.attempt(DiscordSession.READY, "closed code=4002 reason=Decode error", livedMs = 1_200) }
        assertEquals(14, gateway.lines.count { it == "READY" })
    }

    @Test
    fun recoveryAndItsCloseAreWrittenAfterALongFailureStreak() {
        val gateway = GatewayLog()
        repeat(10) { gateway.attempt(null, "connection_error error=UnknownHostException/io", livedMs = 60_000) }
        gateway.lines.clear()
        gateway.attempt(DiscordSession.RESUMED, "closed code=1006 reason=none", livedMs = 600_000)
        assertEquals(listOf("RESUMED", "closed code=1006 reason=none"), gateway.lines)

        gateway.lines.clear()
        gateway.attempt(DiscordSession.READY, "closed code=1000 reason=none", livedMs = 1_000)
        assertEquals(
            listOf("connecting attempt=1", "connected", "READY", "closed code=1000 reason=none"),
            gateway.lines,
        )
    }
}
