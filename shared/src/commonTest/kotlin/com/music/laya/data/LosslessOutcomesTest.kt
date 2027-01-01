package com.music.laya.data

import com.music.laya.data.sources.StreamFormat
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class LosslessOutcomesTest {
    private val id = "outcome-test-track"

    @AfterTest
    fun forget() = LosslessOutcomes.clear(id)

    @Test
    fun aProviderAskedAgainKeepsOnlyItsLatestAnswer() {
        LosslessOutcomes.recordProvider(id, "Tidal", LosslessMissReason.RATE_LIMITED)
        LosslessOutcomes.recordProvider(id, "Qobuz", LosslessMissReason.NOT_FOUND)
        LosslessOutcomes.recordProvider(id, "Tidal", LosslessMissReason.VERIFY_REQUIRED)

        assertEquals(
            listOf(
                ProviderOutcome("Qobuz", LosslessMissReason.NOT_FOUND),
                ProviderOutcome("Tidal", LosslessMissReason.VERIFY_REQUIRED),
            ),
            LosslessOutcomes.forTrack(id)?.providers,
        )
    }

    @Test
    fun clearingDropsEverythingRecordedForTheTrack() {
        LosslessOutcomes.recordProvider(id, "Tidal", LosslessMissReason.RATE_LIMITED)
        LosslessOutcomes.recordOverall(id, LosslessMissReason.TIMEOUT)

        LosslessOutcomes.clear(id)

        assertNull(LosslessOutcomes.forTrack(id))
    }

    @Test
    fun headlinePrefersTheLookupWideReasonOverTheLastProvider() {
        LosslessOutcomes.recordProvider(id, "Tidal", LosslessMissReason.NOT_FOUND)
        assertEquals(LosslessMissReason.NOT_FOUND, LosslessOutcomes.forTrack(id)?.headline)

        LosslessOutcomes.recordOverall(id, LosslessMissReason.TIMEOUT)
        val outcome = LosslessOutcomes.forTrack(id)!!
        assertFalse(outcome.succeeded)
        assertEquals(LosslessMissReason.TIMEOUT, outcome.headline)
    }

    @Test
    fun aDeliveringProviderMeansNoHeadline() {
        LosslessOutcomes.recordProvider(id, "Tidal", LosslessMissReason.RATE_LIMITED)
        LosslessOutcomes.recordDelivered(id, "Qobuz", StreamFormat(codec = "flac"))

        val outcome = LosslessOutcomes.forTrack(id)!!
        assertTrue(outcome.succeeded)
        assertNull(outcome.headline)
    }

    @Test
    fun aLossyStreamIsNotRecordedAsDelivered() {
        LosslessOutcomes.recordDelivered(id, "JioSaavn", StreamFormat(codec = "aac", kbps = 320))

        assertNull(LosslessOutcomes.forTrack(id))
    }

    @Test
    fun aSwapThatFailedReplacesTheProvidersDelivery() {
        LosslessOutcomes.recordDelivered(id, "Tidal", StreamFormat(codec = "flac"))
        LosslessOutcomes.recordSwapFailed(id, "Tidal", StreamFormat(codec = "flac"))

        val outcome = LosslessOutcomes.forTrack(id)!!
        assertFalse(outcome.succeeded)
        assertEquals(LosslessMissReason.SWAP_FAILED, outcome.headline)
        assertEquals(listOf(ProviderOutcome("Tidal", LosslessMissReason.SWAP_FAILED)), outcome.providers)
    }

    @Test
    fun atmosSwapReportsWhenItWasTooLateOrFailed() {
        val atmos = StreamFormat(codec = "eac3-joc")
        LosslessOutcomes.recordSwapWindowMissed(id, atmos)
        assertTrue(LosslessOutcomes.forTrack(id)!!.swapWindowMissed)

        LosslessOutcomes.recordDelivered(id, "Tidal", atmos)
        assertFalse(LosslessOutcomes.forTrack(id)!!.swapWindowMissed)
        LosslessOutcomes.recordSwapFailed(id, "Tidal", atmos)
        assertEquals(LosslessMissReason.SWAP_FAILED, LosslessOutcomes.forTrack(id)?.headline)
    }

    @Test
    fun speculativeRepeatKeepsTheAudibleDeliveryUntilAccepted() {
        LosslessOutcomes.recordDelivered(id, "Tidal", StreamFormat(codec = "flac"))
        val repeat = LosslessOutcomes.track(id)
        repeat.provider("tidal", "Tidal", LosslessMissReason.RATE_LIMITED)

        assertTrue(LosslessOutcomes.forTrack(id)!!.succeeded)
        repeat.activate()
        assertEquals(LosslessMissReason.RATE_LIMITED, LosslessOutcomes.forTrack(id)?.headline)
    }

    @Test
    fun reusedLookupRetainsEvidenceAndSupersededLookupCannotWrite() {
        val first = LosslessOutcomes.track(id)
        first.activate()
        first.overall(LosslessMissReason.TIMEOUT)
        first.activate()
        assertEquals(LosslessMissReason.TIMEOUT, LosslessOutcomes.forTrack(id)?.headline)

        val retry = LosslessOutcomes.track(id)
        retry.activate(preserveDelivery = true)
        retry.provider("qobuz", "Qobuz", LosslessMissReason.NOT_FOUND)
        first.provider("tidal", "Tidal", LosslessMissReason.RATE_LIMITED)
        first.overall(LosslessMissReason.TIMEOUT)
        first.activate()

        val result = LosslessOutcomes.forTrack(id)!!
        assertEquals(LosslessMissReason.NOT_FOUND, result.headline)
        assertEquals(listOf("Qobuz"), result.providers.map { it.provider })
    }

    @Test
    fun fallbackWithdrawsDeliveryWithoutErasingProvidersWithTheSameLabel() {
        val lookup = LosslessOutcomes.track(id)
        lookup.activate()
        lookup.provider("addon-one", "My Addon", LosslessMissReason.PROVIDER_DOWN)
        lookup.provider("addon-two", "My Addon", LosslessMissReason.RATE_LIMITED)
        LosslessOutcomes.recordDelivered(id, "My Addon", StreamFormat(codec = "flac"), "addon-three")
        assertEquals(3, LosslessOutcomes.forTrack(id)?.providers?.size)

        LosslessOutcomes.recordSwapFailed(id, "My Addon", StreamFormat(codec = "aac"), "addon-two")
        assertTrue(LosslessOutcomes.forTrack(id)!!.succeeded)
        LosslessOutcomes.withdrawDelivery(id)

        val result = LosslessOutcomes.forTrack(id)!!
        assertFalse(result.succeeded)
        assertEquals(setOf(LosslessMissReason.PROVIDER_DOWN, LosslessMissReason.RATE_LIMITED), result.providers.map { it.reason }.toSet())
    }

    @Test
    fun onlyTheMostRecentTracksAreRemembered() {
        val ids = (0 until 200).map { "outcome-cap-$it" }
        try {
            ids.forEach { LosslessOutcomes.recordOverall(it, LosslessMissReason.NOT_FOUND) }

            assertTrue(LosslessOutcomes.all.value.size <= 64)
            assertNull(LosslessOutcomes.forTrack(ids.first()))
            assertEquals(LosslessMissReason.NOT_FOUND, LosslessOutcomes.forTrack(ids.last())?.overall)
        } finally {
            ids.forEach(LosslessOutcomes::clear)
        }
    }
}
