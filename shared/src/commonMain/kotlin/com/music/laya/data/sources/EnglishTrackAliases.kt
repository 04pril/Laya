package com.music.laya.data.sources

import com.music.laya.data.TrackLog
import com.music.laya.data.innertube.Innertube
import com.music.laya.data.innertube.InnertubeParser
import com.music.laya.platform.ioDispatcher
import kotlinx.atomicfu.locks.SynchronizedObject
import kotlinx.atomicfu.locks.synchronized
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withTimeoutOrNull

/**
 * Enriches YouTube targets whose artist or title lacks Latin script with
 * YouTube Music's official English (`hl=en`) metadata so lossless catalogues
 * filed in English/Romanized text can match without dropping the original text.
 */
internal object EnglishTrackAliases {
    private const val TAG = "SourceResolver"
    private const val MAX_CACHE_ENTRIES = 256
    private const val LOOKUP_TIMEOUT_MS = 2_000L

    private sealed interface FetchOutcome {
        data class Resolved(val text: InnertubeParser.TrackText?) : FetchOutcome
        data object Failed : FetchOutcome
    }

    private val lock = SynchronizedObject()
    private val cache = LinkedHashMap<String, InnertubeParser.TrackText?>()
    private val inFlight = HashMap<String, Deferred<FetchOutcome>>()
    private val scope = CoroutineScope(SupervisorJob() + ioDispatcher)
    private var generation = 0L

    internal var lookup: suspend (String) -> InnertubeParser.TrackText? = ::defaultLookup
    internal var timeoutMs: Long = LOOKUP_TIMEOUT_MS

    internal fun resetForTests() {
        val cancelled = synchronized(lock) {
            generation++
            cache.clear()
            inFlight.values.toList().also { inFlight.clear() }
        }
        cancelled.forEach { it.cancel() }
        lookup = ::defaultLookup
        timeoutMs = LOOKUP_TIMEOUT_MS
    }

    suspend fun enrich(target: TrackMatcher.Target): TrackMatcher.Target {
        if (!TrackMatcher.needsEnglishAlias(target)) return target
        val videoId = target.videoId ?: return target

        val cached = synchronized(lock) {
            if (videoId in cache) true to cache[videoId] else false to null
        }
        if (cached.first) {
            return apply(target, cached.second, logNew = false)
        }

        val deferred = synchronized(lock) {
            if (videoId in cache) {
                CompletableDeferred(FetchOutcome.Resolved(cache[videoId]))
            } else {
                inFlight[videoId] ?: startFetchLocked(videoId)
            }
        }

        val outcome = try {
            deferred.await()
        } catch (e: CancellationException) {
            currentCoroutineContext().ensureActive()
            FetchOutcome.Failed
        }
        return when (outcome) {
            is FetchOutcome.Resolved -> apply(target, outcome.text, logNew = true)
            FetchOutcome.Failed -> {
                currentCoroutineContext()[SourceResolver.SourceFailures]?.any = true
                target
            }
        }
    }

    private fun startFetchLocked(videoId: String): Deferred<FetchOutcome> {
        val fetcher = lookup
        val limit = timeoutMs
        val gen = generation
        lateinit var job: Deferred<FetchOutcome>
        job = scope.async(start = CoroutineStart.LAZY) {
            try {
                val outcome = withTimeoutOrNull(limit) {
                    FetchOutcome.Resolved(fetcher(videoId))
                } ?: FetchOutcome.Failed
                if (outcome is FetchOutcome.Resolved) {
                    synchronized(lock) {
                        if (generation == gen) {
                            if (cache.size >= MAX_CACHE_ENTRIES) {
                                cache.keys.firstOrNull()?.let { cache.remove(it) }
                            }
                            cache[videoId] = outcome.text
                        }
                    }
                }
                outcome
            } catch (e: CancellationException) {
                throw e
            } catch (_: Throwable) {
                FetchOutcome.Failed
            } finally {
                synchronized(lock) {
                    if (inFlight[videoId] === job) inFlight.remove(videoId)
                }
            }
        }
        inFlight[videoId] = job
        job.start()
        return job
    }

    private fun apply(
        target: TrackMatcher.Target,
        text: InnertubeParser.TrackText?,
        logNew: Boolean,
    ): TrackMatcher.Target {
        if (text == null) return target
        val enriched = TrackMatcher.withEnglishAlias(target, text.title, text.artist)
        if (logNew && (enriched.altTitle != null || enriched.altArtist != null)) {
            val parts = buildList {
                enriched.altTitle?.let { add("title='$it'") }
                enriched.altArtist?.let { add("artist='$it'") }
            }.joinToString(" ")
            TrackLog.d(TAG, "english alias for '${target.title}' by '${target.artist}': $parts")
        }
        return enriched
    }

    private suspend fun defaultLookup(videoId: String): InnertubeParser.TrackText? =
        InnertubeParser.parseTrackText(Innertube.nextLocalized(videoId, language = "en"), videoId)
}
