package com.music.laya.data

import com.music.laya.data.sources.StreamFormat
import kotlinx.atomicfu.locks.SynchronizedObject
import kotlinx.atomicfu.locks.synchronized
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext

/** Why a track did not play lossless, in the words the player shows. */
enum class LosslessMissReason {
    RATE_LIMITED,
    VERIFY_REQUIRED,
    NOT_FOUND,
    TOO_LONG,
    TIMEOUT,
    SWAP_FAILED,
    PROVIDER_DOWN,
    LOOKUP_FAILED,
    DISABLED,
}

/** One provider's answer for a track: [reason] is null when it delivered the stream. */
data class ProviderOutcome(val provider: String, val reason: LosslessMissReason?, val providerId: String = provider)

/** What the lossless lookup came to for one track (keyed by its player media id). */
data class LosslessOutcome(
    val mediaId: String,
    val providers: List<ProviderOutcome> = emptyList(),
    /** Set when the whole lookup was skipped or failed before asking a provider. */
    val overall: LosslessMissReason? = null,
    val swapWindowMissed: Boolean = false,
) {
    val succeeded: Boolean get() = providers.any { it.reason == null }

    /** The one reason a single line shows: the lookup-wide one, else the last provider's. */
    val headline: LosslessMissReason?
        get() = if (succeeded) null else overall ?: providers.lastOrNull { it.reason != null }?.reason
}

object LosslessOutcomes {
    private const val MAX_REMEMBERED = 64
    private val lock = SynchronizedObject()
    private val owners = mutableMapOf<String, Track>()
    private val state = MutableStateFlow<Map<String, LosslessOutcome>>(emptyMap())
    val all: StateFlow<Map<String, LosslessOutcome>> = state.asStateFlow()

    /** Records [provider]'s result for [mediaId], replacing that provider's earlier one. */
    fun recordProvider(mediaId: String?, provider: String, reason: LosslessMissReason?, providerId: String = provider) {
        if (mediaId.isNullOrBlank() || provider.isBlank()) return
        update(mediaId) { it.withProvider(provider, reason, providerId) }
    }

    /** Records a reason that applies before or across providers (too long, disabled, timeout, swap failed). */
    fun recordOverall(mediaId: String?, reason: LosslessMissReason) {
        if (mediaId.isNullOrBlank()) return
        update(mediaId) { it.copy(overall = reason) }
    }

    /** Drops what was recorded for [mediaId], so a fresh lookup starts clean. */
    fun clear(mediaId: String?) {
        if (mediaId.isNullOrBlank()) return
        synchronized(lock) {
            owners.remove(mediaId)
            state.update { it - mediaId }
        }
    }

    fun forTrack(mediaId: String?): LosslessOutcome? = mediaId?.let { state.value[it] }

    /** Records [provider] as delivering [mediaId]'s stream when [format] is what lossless was asked for. */
    fun recordDelivered(mediaId: String?, provider: String?, format: StreamFormat?, providerId: String? = provider) {
        if (mediaId.isNullOrBlank()) return
        update(mediaId) {
            val withdrawn = it.copy(providers = it.providers.filter { p -> p.reason != null })
            if (provider != null && providerId != null && (format?.isLossless == true || format?.isDolbyAtmos == true)) {
                withdrawn.withProvider(provider, null, providerId).copy(swapWindowMissed = false)
            } else withdrawn
        }
    }

    /** Records a swapped-in stream that never took over: against its provider and the lookup as a whole. */
    fun recordSwapFailed(mediaId: String?, provider: String?, format: StreamFormat?, providerId: String? = provider) {
        if (mediaId.isNullOrBlank() || (format?.isLossless != true && format?.isDolbyAtmos != true)) return
        update(mediaId) {
            val next = if (provider != null && providerId != null) {
                it.withProvider(provider, LosslessMissReason.SWAP_FAILED, providerId)
            } else it.copy(providers = it.providers.filter { p -> p.reason != null })
            next.copy(overall = LosslessMissReason.SWAP_FAILED)
        }
    }

    fun recordSwapWindowMissed(mediaId: String, format: StreamFormat) {
        if (format.isLossless == true || format.isDolbyAtmos) update(mediaId) { it.copy(swapWindowMissed = true) }
    }

    fun withdrawDelivery(mediaId: String) = update(mediaId) {
        it.copy(providers = it.providers.filter { p -> p.reason != null })
    }

    class Track internal constructor(val mediaId: String?) : AbstractCoroutineContextElement(Track) {
        companion object Key : CoroutineContext.Key<Track>

        private var evidence = LosslessOutcome(mediaId.orEmpty())
        private var promoted = false

        fun activate(preserveDelivery: Boolean = false) = synchronized(lock) {
            val id = mediaId ?: return@synchronized
            if (promoted) return@synchronized
            promoted = true
            val deliveries = if (preserveDelivery) state.value[id]?.providers.orEmpty().filter { it.reason == null }
                else emptyList()
            owners[id] = this
            publish(id, evidence.copy(providers = evidence.providers.filterNot { p ->
                deliveries.any { it.providerId == p.providerId }
            } + deliveries))
        }

        fun provider(id: String, label: String, reason: LosslessMissReason) =
            change { it.withProvider(label, reason, id) }

        fun overall(reason: LosslessMissReason) = change { it.copy(overall = reason) }

        private fun change(transform: (LosslessOutcome) -> LosslessOutcome) = synchronized(lock) {
            val id = mediaId ?: return@synchronized
            evidence = transform(evidence)
            if (owners[id] === this) publish(id, transform(state.value[id] ?: evidence))
        }
    }

    fun track(mediaId: String?): Track = Track(mediaId?.takeIf { it.isNotBlank() })

    suspend fun currentLookup(): Track? = currentCoroutineContext()[Track]

    private fun LosslessOutcome.withProvider(label: String, reason: LosslessMissReason?, id: String): LosslessOutcome =
        copy(providers = providers.filterNot { it.providerId == id } + ProviderOutcome(label, reason, id))

    private fun update(mediaId: String, change: (LosslessOutcome) -> LosslessOutcome) = synchronized(lock) {
        publish(mediaId, change(state.value[mediaId] ?: LosslessOutcome(mediaId)))
    }

    private fun publish(mediaId: String, next: LosslessOutcome) {
        val map = state.value
        if (mediaId !in map && next == LosslessOutcome(mediaId) && mediaId !in owners) return
        val oldest = map.keys.firstOrNull()?.takeIf { map.size >= MAX_REMEMBERED && mediaId !in map }
        if (oldest != null) owners.remove(oldest)
        state.value = (if (oldest == null) map else map - oldest) + (mediaId to next)
    }
}
