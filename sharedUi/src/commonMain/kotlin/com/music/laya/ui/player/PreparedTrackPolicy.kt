package com.music.laya.ui.player

import com.music.laya.data.model.Song
import com.music.laya.data.settings.AudioQuality
import com.music.laya.data.settings.IosPlaybackMode
import com.music.laya.data.settings.permits
import com.music.laya.data.sources.SourceConfig
import com.music.laya.data.sources.SourceKind
import io.ktor.http.Url
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.updateAndGet

internal class SharedPreparationLookup<T>(val result: Deferred<T>) {
    private val owners = MutableStateFlow(0)

    @OptIn(ExperimentalCoroutinesApi::class)
    fun join(): Deferred<T>? {
        // A negative count closes admission before the last owner cancels the lookup.
        do {
            val count = owners.value
            if (count < 0) return null
        } while (!owners.compareAndSet(count, count + 1))
        val consumer = CompletableDeferred<T>()
        val completion = result.invokeOnCompletion { failure ->
            if (failure == null) consumer.complete(result.getCompleted()) else consumer.completeExceptionally(failure)
        }
        consumer.invokeOnCompletion {
            completion.dispose()
            if (owners.updateAndGet { if (it == 1 && !result.isCompleted) -1 else it - 1 } < 0) result.cancel()
        }
        return consumer
    }
}

private data class ActiveSourceIdentity(
    val id: String,
    val kind: SourceKind,
    val baseUrl: String,
    val userAgent: String,
    val checkValidLossless: Boolean,
)

private fun SourceConfig.activeIdentity(): ActiveSourceIdentity =
    ActiveSourceIdentity(id, kind, baseUrl, userAgent, checkValidLossless)

internal fun SourceConfig.isAllowedForPlayback(quality: AudioQuality): Boolean =
    enabled && isComplete && !awaitsLosslessOutput && quality.permits(kind)

internal fun pendingSwapStillAllowed(
    configId: String?,
    config: SourceConfig?,
    quality: AudioQuality,
    losslessSessionExpired: Boolean,
    pendingReverify: Boolean,
): Boolean {
    if (configId == null) return true
    if (config == null) return false
    return config.isAllowedForPlayback(quality) ||
        (config.kind.isLossless && !config.enabled && config.isComplete && !config.awaitsLosslessOutput &&
            quality.permits(config.kind) && losslessSessionExpired && pendingReverify)
}

private fun effectivePlaybackOrder(sources: List<SourceConfig>, quality: AudioQuality): List<SourceConfig> =
    sources
        .filter { it.isAllowedForPlayback(quality) }
        .sortedBy { if (it.kind.isOrderable) SourceKind.USER_ADDED else it.kind.rank }

internal data class ExhaustedLookup(
    val sources: List<SourceConfig>,
    val quality: AudioQuality,
    val ruledOut: Set<String>,
    val durationSec: Int,
) {
    fun stillExhausted(
        nowSources: List<SourceConfig>,
        nowQuality: AudioQuality,
        nowRuledOut: Set<String>,
        measuredDurationSec: Int,
        sameRecording: (Int, Int) -> Boolean,
        byHand: Boolean = false,
    ): Boolean =
        !byHand &&
            sources == nowSources &&
            quality == nowQuality &&
            ruledOut == nowRuledOut &&
            sameRecording(durationSec, measuredDurationSec)
}

internal data class InFlightNextPreparation(
    val generation: Long,
    val queueIndex: Int,
    val song: Song,
    val policy: NextPolicy,
    val swapAheadWanted: Boolean,
)

internal fun canKeepInFlightNextPreparation(
    inFlight: InFlightNextPreparation?,
    isJobActive: Boolean,
    currentGeneration: Long,
    upcomingIndex: Int,
    upcoming: Song?,
    nowPolicy: NextPolicy?,
    nowSwapAheadWanted: Boolean,
): Boolean =
    isJobActive &&
        inFlight != null &&
        upcoming != null &&
        nowPolicy != null &&
        inFlight.generation == currentGeneration &&
        inFlight.queueIndex == upcomingIndex &&
        inFlight.song == upcoming &&
        inFlight.policy == nowPolicy &&
        inFlight.swapAheadWanted == nowSwapAheadWanted

internal fun canReattachPreparedTrack(
    prepared: Song,
    upcoming: Song,
    url: String,
    isLoopback: Boolean,
    pending: Job?,
    nowEpochSeconds: Long,
): Boolean {
    // A loopback playlist can be evicted or belong to a retired listener port.
    if (prepared != upcoming || isLoopback || pending?.isCancelled == true) return false
    if (url.startsWith("file:")) return url.removePrefix("file:").isNotBlank()
    if (!url.startsWith("https://") && !url.startsWith("http://")) return false
    val parsed = runCatching { Url(url) }.getOrNull() ?: return false
    val expires = parsed.parameters["expire"]?.toLongOrNull()
    return parsed.host.isNotBlank() && (expires == null || expires > nowEpochSeconds)
}

internal data class NextPolicy(
    val mode: IosPlaybackMode,
    val quality: AudioQuality,
    val premium: Boolean,
    val sources: List<SourceConfig>,
    val direct: Boolean,
    val uploaded: Boolean,
    val pinned: Boolean,
    val download: String?,
    val ruledOut: Set<String>,
    val sessionVersion: Int,
    val sessionEpoch: Long,
) {
    fun allowsPreparation(
        now: NextPolicy,
        servedConfigId: String?,
        explicitConfigId: String?,
        isLocal: Boolean,
        hasPending: Boolean,
    ): Boolean =
        mode == now.mode &&
            quality == now.quality &&
            premium == now.premium &&
            direct == now.direct &&
            uploaded == now.uploaded &&
            pinned == now.pinned &&
            download == now.download &&
            ruledOut == now.ruledOut &&
            sessionVersion == now.sessionVersion &&
            sessionEpoch == now.sessionEpoch &&
            (!hasPending || sources == now.sources) &&
            preparedSourcesStillValid(sources, now.sources, servedConfigId, now.quality, explicitConfigId, isLocal)

    fun allowsPlaying(now: NextPolicy, servedConfigId: String?, isLocal: Boolean, kbps: Int?): Boolean {
        if (isLocal) return true
        if (servedConfigId != null) {
            return now.mode != IosPlaybackMode.REGULAR_YOUTUBE &&
                now.sources.firstOrNull { it.id == servedConfigId }?.isAllowedForPlayback(now.quality) == true
        }
        // YouTube can be opened as a fallback even if its source was already off at preparation time.
        if (mode != now.mode || sessionVersion != now.sessionVersion || sessionEpoch != now.sessionEpoch) {
            return false
        }
        if (sources.any { it.kind == SourceKind.YOUTUBE && it.isAllowedForPlayback(quality) } &&
            now.sources.none { it.kind == SourceKind.YOUTUBE && it.isAllowedForPlayback(now.quality) }
        ) {
            return false
        }
        return now.quality.maxKbps >= quality.maxKbps || (kbps != null && kbps <= now.quality.maxKbps)
    }
}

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
