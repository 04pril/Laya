package com.music.laya.data.sources.lossless

import com.music.laya.data.LosslessMissReason
import com.music.laya.data.sources.addon.AddonUnavailable
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class BrokerMissReasonTest {
    @Test
    fun addonFailuresUseTheObservedStatusNotTheExceptionType() {
        assertEquals(LosslessMissReason.RATE_LIMITED, missReasonOf(AddonUnavailable("limited", 429)))
        assertEquals(LosslessMissReason.PROVIDER_DOWN, missReasonOf(AddonUnavailable("unavailable", 503)))
        assertNull(missReasonOf(AddonUnavailable("no HTTP response")))
    }

    @Test
    fun throttlingReadsAsRateLimited() {
        assertEquals(LosslessMissReason.RATE_LIMITED, brokerMissReason(429))
        assertEquals(LosslessMissReason.RATE_LIMITED, brokerMissReason(403, "TICKET_RATE_LIMITED"))
        assertEquals(LosslessMissReason.RATE_LIMITED, brokerMissReason(503, "COOLDOWN_ACTIVE"))
    }

    @Test
    fun aSessionTheBrokerWillNotTakeReadsAsVerifyRequired() {
        assertEquals(LosslessMissReason.VERIFY_REQUIRED, brokerMissReason(428, "VERIFY_REQUIRED"))
        assertEquals(LosslessMissReason.VERIFY_REQUIRED, brokerMissReason(401, "SESSION_EXPIRED"))
        assertEquals(LosslessMissReason.VERIFY_REQUIRED, missReasonOf(VerificationRequired()))
    }

    @Test
    fun aProviderOutageReadsAsProviderDown() {
        assertEquals(LosslessMissReason.PROVIDER_DOWN, brokerMissReason(503, "PROVIDER_UNAVAILABLE"))
        assertEquals(LosslessMissReason.PROVIDER_DOWN, brokerMissReason(502))
    }

    @Test
    fun anUnexplainedFailureNamesNoReason() {
        assertNull(brokerMissReason(400, "INVALID_REQUEST"))
        assertNull(missReasonOf(ZarzException("Invalid broker response (HTTP 200)")))
        assertNull(missReasonOf(IllegalStateException("boom")))
    }
}
