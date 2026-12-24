package com.music.laya.data.innertube

import com.metrolist.innertubex.extraction.StreamAttemptDiagnostic
import com.metrolist.innertubex.extraction.StreamDiagnostics
import com.metrolist.innertubex.extraction.StreamResolveException
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse

class RefusalDiagnosticsTest {

    @Test
    fun namesTheReasonAndEachClientsOutcome() {
        val refused = StreamResolveException(
            StreamResolveException.Reason.NO_PLAYABLE_STREAM,
            "no playable stream",
            null,
            StreamDiagnostics(
                listOf(
                    StreamAttemptDiagnostic("WEB_REMIX", "web", "agent-string", "LOGIN_REQUIRED"),
                    StreamAttemptDiagnostic("VISIONOS", "vision", "agent-string", "UNPLAYABLE"),
                ),
                true,
            ),
        )

        val line = StreamResolver.whyRefused(refused)

        assertEquals(
            " [reason=NO_PLAYABLE_STREAM, signed-in retry, attempts: " +
                "WEB_REMIX/web: LOGIN_REQUIRED; VISIONOS/vision: UNPLAYABLE]",
            line,
        )
        assertFalse("agent-string" in line)
    }

    @Test
    fun addsNothingForOtherFailures() {
        assertEquals("", StreamResolver.whyRefused(IllegalStateException("timeout")))
    }
}
