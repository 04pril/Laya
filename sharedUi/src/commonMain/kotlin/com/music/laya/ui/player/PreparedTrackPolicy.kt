package com.music.laya.ui.player

import com.music.laya.data.settings.AudioQuality
import com.music.laya.data.settings.permits
import com.music.laya.data.sources.SourceConfig
import com.music.laya.data.sources.SourceKind

private data class ActiveSourceIdentity(
    val id: String,
    val kind: SourceKind,
    val baseUrl: String,
    val userAgent: String,
    val checkValidLossless: Boolean,
)

private fun SourceConfig.activeIdentity(): ActiveSourceIdentity =
    ActiveSourceIdentity(id, kind, baseUrl, userAgent, checkValidLossless)

private fun effectivePlaybackOrder(sources: List<SourceConfig>, quality: AudioQuality): List<SourceConfig> =
    sources
        .filter { it.enabled && it.isComplete && !it.awaitsLosslessOutput && quality.permits(it.kind) }
        .sortedBy { if (it.kind.isOrderable) SourceKind.USER_ADDED else it.kind.rank }

/**
 * Returns whether a track prepared under [oldSources] may still be promoted under [newSources].
 * A prepared copy stays valid when its serving source is still enabled with unchanged transport
 * settings and no new higher-ranked active source has appeared ahead of it in effective playback order.
 */
internal fun preparedSourcesStillValid(
    oldSources: List<SourceConfig>,
    newSources: List<SourceConfig>,
    servedConfigId: String?,
    quality: AudioQuality = AudioQuality.LOSSLESS,
    explicitConfigId: String? = null,
    isLocal: Boolean = false,
): Boolean {
    if (oldSources == newSources || isLocal) return true
    val oldActive = effectivePlaybackOrder(oldSources, quality)
    val newActive = effectivePlaybackOrder(newSources, quality)
    if (explicitConfigId != null && explicitConfigId != servedConfigId) {
        val oldExplicit = oldActive.firstOrNull { it.id == explicitConfigId }?.activeIdentity()
        val newExplicit = newActive.firstOrNull { it.id == explicitConfigId }?.activeIdentity()
        if (newExplicit != null && newExplicit != oldExplicit) return false
    }
    if (servedConfigId != null) {
        val oldIndex = oldActive.indexOfFirst { it.id == servedConfigId }
        val newIndex = newActive.indexOfFirst { it.id == servedConfigId }
        if (oldIndex < 0 || newIndex < 0) return false
        if (oldActive[oldIndex].activeIdentity() != newActive[newIndex].activeIdentity()) return false
        val oldHigher = oldActive.take(oldIndex).mapTo(hashSetOf()) { it.activeIdentity() }
        return newActive.take(newIndex).all { it.activeIdentity() in oldHigher }
    }
    val oldYouTube = oldActive.any { it.kind == SourceKind.YOUTUBE }
    val newYouTube = newActive.any { it.kind == SourceKind.YOUTUBE }
    if (oldYouTube != newYouTube) return false
    val oldNonYouTube = oldActive.filter { it.kind != SourceKind.YOUTUBE }.mapTo(hashSetOf()) { it.activeIdentity() }
    return newActive.filter { it.kind != SourceKind.YOUTUBE }.all { it.activeIdentity() in oldNonYouTube }
}
