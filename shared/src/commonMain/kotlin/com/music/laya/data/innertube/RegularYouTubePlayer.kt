package com.music.laya.data.innertube

import com.metrolist.innertubex.InnerTube
import com.metrolist.innertubex.InnerTubeHttpException
import com.metrolist.innertubex.models.YouTubeClient
import com.music.laya.data.TrackLog
import io.ktor.client.plugins.ResponseException
import io.ktor.client.statement.bodyAsText
import io.ktor.http.HttpStatusCode
import io.ktor.http.isSuccess
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject

class RegularYouTubePlayer internal constructor(
    initialVisitor: String?,
    private val fetchVisitor: suspend () -> String?,
    private val invalidateVisitor: () -> Unit = {},
    private val readVisitor: () -> String? = { null },
    private val requestPlayer: suspend (YouTubeClient, String, String) -> JsonObject,
) {
    constructor(playback: InnerTube) : this(
        initialVisitor = playback.visitorData,
        fetchVisitor = playback::fetchFreshVisitorData,
        invalidateVisitor = { playback.visitorData = null },
        readVisitor = { playback.visitorData },
        requestPlayer = { profile, id, visitor ->
            val response = playback.player(profile, id, requestVisitorData = visitor)
            if (!response.status.isSuccess()) throw InnerTubeHttpException("player:${profile.clientName}", response.status)
            Json.parseToJsonElement(response.bodyAsText()) as? JsonObject ?: error("Invalid YouTube response")
        },
    )

    data class Answer(val response: JsonObject, val profile: YouTubeClient)

    private class Session(val visitor: String, var primaryRejected: Boolean = false)

    private class Attempt(var session: Session, var cancellationRetries: Int = 2)

    private val lock = Mutex()
    private var session = initialVisitor?.takeIf(String::isNotBlank)?.let(::Session)

    suspend fun request(videoId: String, profile: YouTubeClient? = null): Answer? {
        val (current, firstProfile) = lock.withLock {
            val current = currentSession() ?: return null
            current to (profile ?: if (current.primaryRejected) FALLBACK_PROFILE else PRIMARY_PROFILE)
        }
        val attempt = Attempt(current)
        return try {
            request(videoId, firstProfile, attempt)
        } catch (failure: Exception) {
            if (!failure.isBadRequest()) throw failure
            val failed = attempt.session
            val refreshed = lock.withLock {
                syncSessionWithPlayback()
                if (session !== failed) {
                    session ?: throw failure
                } else {
                    if (profile == null && firstProfile == FALLBACK_PROFILE) failed.primaryRejected = false
                    TrackLog.d("Laya", "Regular YouTube: HTTP 400; refreshing guest session", about = videoId)
                    val nextVisitor = fetchGuestVisitor(recovering = true) ?: failed.visitor
                    // Replace the snapshot even if the token did not change, so overlapping failures share this refresh.
                    Session(nextVisitor, nextVisitor == failed.visitor && failed.primaryRejected).also { session = it }
                }
            }
            attempt.session = refreshed
            try {
                if (profile != null) return request(videoId, profile, attempt)

                var rejectedFreshVisitor: String? = null
                if (refreshed.visitor != failed.visitor || firstProfile == FALLBACK_PROFILE) {
                    try {
                        return request(videoId, PRIMARY_PROFILE, attempt)
                    } catch (retryFailure: Exception) {
                        if (!retryFailure.isBadRequest()) throw retryFailure
                        rejectedFreshVisitor = attempt.session.visitor.takeUnless { it == failed.visitor }
                    }
                }
                TrackLog.d("Laya", "Regular YouTube: falling back to VISIONOS 1.02", about = videoId)
                request(videoId, FALLBACK_PROFILE, attempt).also {
                    if (attempt.session.visitor == rejectedFreshVisitor) lock.withLock {
                        if (session === attempt.session) attempt.session.primaryRejected = true
                    }
                }
            } catch (recoveryFailure: Exception) {
                if (profile == null && recoveryFailure.isBadRequest()) lock.withLock {
                    syncSessionWithPlayback()
                    if (session === attempt.session) {
                        session = null
                        invalidateVisitor()
                    }
                }
                throw recoveryFailure
            }
        }
    }

    private suspend fun request(videoId: String, profile: YouTubeClient, attempt: Attempt): Answer {
        while (true) {
            try {
                return Answer(requestPlayer(profile, videoId, attempt.session.visitor), profile)
            } catch (cancelled: CancellationException) {
                currentCoroutineContext().ensureActive()
                if (attempt.cancellationRetries == 0) {
                    throw IllegalStateException("YouTube guest session changed during request", cancelled)
                }
                attempt.cancellationRetries--
                attempt.session = lock.withLock { currentSession() }
                    ?: throw IllegalStateException("YouTube guest session became unavailable during request", cancelled)
            }
        }
    }

    private suspend fun currentSession(): Session? {
        syncSessionWithPlayback()
        return session ?: fetchGuestVisitor()?.let(::Session)?.also { session = it }
    }

    private fun syncSessionWithPlayback() {
        // InnerTube's background refresh can publish after its waiting caller has timed out.
        val visitor = readVisitor()
        if (!visitor.isNullOrBlank() && session?.visitor != visitor) session = Session(visitor)
    }

    private suspend fun fetchGuestVisitor(recovering: Boolean = false): String? = try {
        fetchVisitor()?.takeIf(String::isNotBlank)
    } catch (_: CancellationException) {
        currentCoroutineContext().ensureActive()
        null
    } catch (failure: Exception) {
        if (!recovering) throw failure
        null
    }

    private fun Exception.isBadRequest(): Boolean = when (this) {
        is InnerTubeHttpException -> status == HttpStatusCode.BadRequest
        is ResponseException -> response.status == HttpStatusCode.BadRequest
        else -> false
    }

    companion object {
        private val PRIMARY_PROFILE = YouTubeClient.VISIONOS_0_1.copy(useMusicPlayerEndpoint = false)
        private val FALLBACK_PROFILE = YouTubeClient.VISIONOS.copy(useMusicPlayerEndpoint = false)
    }
}
