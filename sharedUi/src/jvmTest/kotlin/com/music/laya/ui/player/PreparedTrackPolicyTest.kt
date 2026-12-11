package com.music.laya.ui.player

import com.music.laya.data.settings.AudioQuality
import com.music.laya.data.sources.SourceConfig
import com.music.laya.data.sources.SourceKind
import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class PreparedTrackPolicyTest {

    private val tidal = SourceConfig(id = "tidal", kind = SourceKind.TIDAL, enabled = true)
    private val qobuz = SourceConfig(id = "qobuz", kind = SourceKind.QOBUZ, enabled = true)
    private val jiosaavn = SourceConfig(id = "jiosaavn", kind = SourceKind.JIOSAAVN, enabled = true)
    private val youtube = SourceConfig(id = "yt", kind = SourceKind.YOUTUBE, enabled = true)
    private val addon = SourceConfig(id = "addon", kind = SourceKind.ADDON, baseUrl = "https://a.example", enabled = true)

    @Test
    fun keepsPreparedQobuzWhenHigherRankedTidalIsDisabled() {
        val old = listOf(tidal, qobuz, youtube)
        val now = listOf(tidal.copy(enabled = false), qobuz, youtube)
        assertTrue(preparedSourcesStillValid(old, now, servedConfigId = qobuz.id))
    }

    @Test
    fun keepsPreparedQobuzWhenPromotedAboveTidal() {
        val old = listOf(tidal, qobuz, youtube)
        val now = listOf(qobuz, tidal, youtube)
        assertTrue(preparedSourcesStillValid(old, now, servedConfigId = qobuz.id))
    }

    @Test
    fun rejectsPreparedQobuzWhenHigherRankedSourceIsEnabledOrMovedAbove() {
        val enabled = preparedSourcesStillValid(
            oldSources = listOf(tidal.copy(enabled = false), qobuz, youtube),
            newSources = listOf(tidal, qobuz, youtube),
            servedConfigId = qobuz.id,
        )
        assertFalse(enabled)

        val movedAbove = preparedSourcesStillValid(
            oldSources = listOf(qobuz, addon, youtube),
            newSources = listOf(addon, qobuz, youtube),
            servedConfigId = qobuz.id,
        )
        assertFalse(movedAbove)

        val addonStoredAfterJioSaavn = preparedSourcesStillValid(
            oldSources = listOf(jiosaavn, youtube, addon.copy(enabled = false)),
            newSources = listOf(jiosaavn, youtube, addon),
            servedConfigId = jiosaavn.id,
            quality = AudioQuality.LOSSLESS,
        )
        assertFalse(addonStoredAfterJioSaavn)

        val addonDisallowedByHighQuality = preparedSourcesStillValid(
            oldSources = listOf(jiosaavn, youtube, addon.copy(enabled = false)),
            newSources = listOf(jiosaavn, youtube, addon),
            servedConfigId = jiosaavn.id,
            quality = AudioQuality.HIGH,
        )
        assertTrue(addonDisallowedByHighQuality)
    }

    @Test
    fun rejectsPreparedSourceWhenDisabledOrTransportChanged() {
        val disabled = preparedSourcesStillValid(
            oldSources = listOf(tidal, qobuz, youtube),
            newSources = listOf(tidal, qobuz.copy(enabled = false), youtube),
            servedConfigId = qobuz.id,
        )
        assertFalse(disabled)

        val changedUrl = preparedSourcesStillValid(
            oldSources = listOf(addon, youtube),
            newSources = listOf(addon.copy(baseUrl = "https://b.example"), youtube),
            servedConfigId = addon.id,
        )
        assertFalse(changedUrl)
    }

    @Test
    fun handlesPreparedYouTubeWhenSourcesToggle() {
        assertTrue(
            preparedSourcesStillValid(
                oldSources = listOf(tidal, qobuz, youtube),
                newSources = listOf(tidal.copy(enabled = false), qobuz, youtube),
                servedConfigId = null,
            ),
        )
        assertFalse(
            preparedSourcesStillValid(
                oldSources = listOf(tidal.copy(enabled = false), qobuz, youtube),
                newSources = listOf(tidal, qobuz, youtube),
                servedConfigId = null,
            ),
        )
        assertFalse(
            preparedSourcesStillValid(
                oldSources = listOf(qobuz, youtube),
                newSources = listOf(qobuz, youtube.copy(enabled = false)),
                servedConfigId = null,
            ),
        )
    }

    @Test
    fun rejectsFallbackWhenExplicitSourceIsReEnabledBelowFallbackRank() {
        val reEnabled = preparedSourcesStillValid(
            oldSources = listOf(tidal, addon.copy(enabled = false), youtube),
            newSources = listOf(tidal, addon, youtube),
            servedConfigId = tidal.id,
            quality = AudioQuality.LOSSLESS,
            explicitConfigId = addon.id,
        )
        assertFalse(reEnabled)

        val stillDisabled = preparedSourcesStillValid(
            oldSources = listOf(qobuz, tidal, addon.copy(enabled = false), youtube),
            newSources = listOf(qobuz.copy(enabled = false), tidal, addon.copy(enabled = false), youtube),
            servedConfigId = tidal.id,
            quality = AudioQuality.LOSSLESS,
            explicitConfigId = addon.id,
        )
        assertTrue(stillDisabled)
    }

    @Test
    fun keepsLocalCopyRegardlessOfSourceChanges() {
        assertTrue(
            preparedSourcesStillValid(
                oldSources = listOf(qobuz, youtube),
                newSources = listOf(tidal, qobuz.copy(enabled = false), youtube),
                servedConfigId = null,
                isLocal = true,
            ),
        )
    }
}
