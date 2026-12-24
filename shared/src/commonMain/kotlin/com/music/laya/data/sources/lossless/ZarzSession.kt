package com.music.laya.data.sources.lossless

import com.music.laya.data.LosslessMissReason
import com.music.laya.data.sources.addon.AddonUnavailable
import com.music.laya.data.sources.addon.AddonNotFound
import com.music.laya.data.TrackLog
import com.music.laya.data.innertube.ExtractionGate
import com.music.laya.platform.HttpRequest
import com.music.laya.platform.HttpResponse
import com.music.laya.platform.NetHttp
import com.music.laya.platform.ioDispatcher
import io.ktor.http.URLBuilder
import io.ktor.http.decodeURLQueryComponent
import io.ktor.http.encodeURLParameter
import kotlinx.atomicfu.locks.SynchronizedObject
import kotlinx.atomicfu.locks.synchronized
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlin.coroutines.coroutineContext
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import okio.ByteString.Companion.encodeUtf8
import kotlin.time.Clock
import kotlin.time.Duration
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlin.time.Instant
import kotlin.time.TimeMark
import kotlin.time.TimeSource
import kotlin.uuid.Uuid

/**
 * Where session records are kept. Each platform points these at its own
 * (preferably encrypted) store at startup; until then nothing persists.
 */
object LosslessStore {
    var read: (key: String) -> String? = { null }
    var write: (key: String, value: String?) -> Unit = { _, _ -> }

    /**
     * Saves a DASH manifest the provider handed over as text and returns a URL the player can
     * open it from, or null where the player cannot play DASH directly.
     */
    var manifestFile: (name: String, mpd: String) -> String? = { _, _ -> null }

    /** Optional platform bridge for Tidal DASH audio, returning an already playable URL. */
    var tidalPlaybackUrl: ((mpd: String) -> String?)? = null
}

/** The broker wants its one-time browser check (a captcha) before it will answer. */
class VerificationRequired(val url: String = "") : Exception("Verification required")

class ZarzException(message: String, val reason: LosslessMissReason? = null) : Exception(message)

enum class VerificationLoss { Expired, Rejected }

private val RATE_LIMIT_CODES = setOf(
    "RATE_LIMITED", "RATE_LIMIT_EXCEEDED", "TOO_MANY_REQUESTS", "COOLDOWN_ACTIVE", "QUOTA_EXCEEDED", "TEMPORARILY_BLOCKED",
)
private val VERIFY_CODES = setOf(
    "VERIFY_REQUIRED", "SESSION_EXPIRED", "SESSION_INVALID", "SESSION_REVOKED", "REQUEST_AUTH_INVALID",
)
private val PROVIDER_DOWN_CODES = setOf("PROVIDER_UNAVAILABLE", "SERVICE_UNAVAILABLE", "INTERNAL_ERROR")

/** Why a broker (or catalogue) answer with [status] and error [code] kept lossless from playing; null when it says nothing. */
internal fun brokerMissReason(status: Int, code: String = ""): LosslessMissReason? {
    val c = code.uppercase()
    return when {
        status == 429 || c in RATE_LIMIT_CODES || c.endsWith("_RATE_LIMITED") -> LosslessMissReason.RATE_LIMITED
        status == 428 || c in VERIFY_CODES -> LosslessMissReason.VERIFY_REQUIRED
        status == 404 || c == "NOT_FOUND" -> LosslessMissReason.NOT_FOUND
        status in 500..599 || c in PROVIDER_DOWN_CODES -> LosslessMissReason.PROVIDER_DOWN
        else -> null
    }
}

/** The reason a lossless provider's call failed with [failure], when the failure names one. */
internal fun missReasonOf(failure: Throwable): LosslessMissReason? = when (failure) {
    is VerificationRequired -> LosslessMissReason.VERIFY_REQUIRED
    is ZarzException -> failure.reason
    is AddonUnavailable -> failure.status?.let { brokerMissReason(it) }
    is AddonNotFound -> LosslessMissReason.NOT_FOUND
    else -> null
}

internal class BrokerThrottle(private val retryClock: TimeSource = TimeSource.Monotonic) {
    val requestGate = ExtractionGate(foregroundByDefault = true)
    private val lock = SynchronizedObject()
    private var rateLimitedUntil: TimeMark? = null
    private var longCooldown = false

    fun cooldownRemaining(): Duration = synchronized(lock) {
        rateLimitedUntil?.let { -it.elapsedNow() } ?: Duration.ZERO
    }

    fun recordRateLimit(delay: Duration) = synchronized(lock) {
        val now = retryClock.markNow()
        if ((rateLimitedUntil?.let { -it.elapsedNow() } ?: Duration.ZERO) < delay) {
            rateLimitedUntil = now + delay
            longCooldown = delay > SHORT_WAIT_CEILING
        }
    }

    sealed interface CooldownAction {
        data object Proceed : CooldownAction
        data class Wait(val duration: Duration) : CooldownAction
        data class FailFast(val remaining: Duration) : CooldownAction
    }

    /**
     * Single synchronized decision for cooldown handling so a concurrent 429
     * cannot turn a short wait into a long sleep between checking and sleeping.
     * Background callers skip the whole of a long cooldown: waiting out its
     * tail and firing on expiry is what earns the broker's next long cooldown.
     */
    fun cooldownAction(foreground: Boolean): CooldownAction = synchronized(lock) {
        val remaining = rateLimitedUntil?.let { -it.elapsedNow() } ?: Duration.ZERO
        if (!remaining.isPositive()) {
            longCooldown = false
            return CooldownAction.Proceed
        }
        if (remaining > SHORT_WAIT_CEILING || (!foreground && longCooldown)) {
            CooldownAction.FailFast(remaining)
        } else {
            CooldownAction.Wait(remaining)
        }
    }

    fun failFastRemaining(foreground: Boolean): Duration? =
        (cooldownAction(foreground) as? CooldownAction.FailFast)?.remaining

    fun shouldFailFast(foreground: Boolean): Boolean = failFastRemaining(foreground) != null

    companion object {
        val SHORT_WAIT_CEILING = 10.seconds
    }
}

/**
 * A signed session with the `api.zarz.moe` broker the SpotiFLAC / Mornye Tidal and Qobuz
 * extensions stream through (LGPL-3.0, github.com/mornyeapp/Mornye — `signed_session/`).
 *
 * The handshake: `/bootstrap` either hands back a session or a challenge URL; the challenge is a
 * captcha page that redirects to [CALLBACK] carrying a `grant`, which `/session/exchange` trades
 * for a session id and secret. Every call after that is HMAC-signed with a key that rolls every
 * [WINDOW_SECONDS]. The broker scopes a session to [appVersion], so each provider holds its own.
 */
class ZarzSession internal constructor(
    val appVersion: String,
    private val userAgent: () -> String,
    private val execute: suspend (HttpRequest) -> HttpResponse,
    private val sleep: suspend (Long) -> Unit,
    private val retryClock: TimeSource = TimeSource.Monotonic,
    private val throttle: BrokerThrottle = BrokerThrottle(retryClock),
    private val wallClock: () -> Instant = { Clock.System.now() },
) {
    constructor(
        appVersion: String,
        userAgent: () -> String,
        execute: suspend (HttpRequest) -> HttpResponse,
    ) : this(appVersion, userAgent, execute, ::delay)

    constructor(appVersion: String, userAgent: () -> String) :
        this(appVersion, userAgent, NetHttp::executeSuspend, ::delay, TimeSource.Monotonic, sharedThrottle)

    @Serializable
    private data class Record(
        @SerialName("install_id") val installId: String = randomHex(16),
        @SerialName("session_id") val sessionId: String = "",
        @SerialName("session_secret") val sessionSecret: String = "",
        @SerialName("expires_at") val expiresAt: String = "",
    ) {
        fun expiry(): Instant? = expiresAt.takeIf { it.isNotBlank() }?.let { runCatching { Instant.parse(it) }.getOrNull() }
        fun held() = sessionId.isNotBlank() && sessionSecret.isNotBlank()
        fun usable(now: Instant) = held() && (expiry()?.let { now < it } ?: true)
        fun cleared() = copy(sessionId = "", sessionSecret = "", expiresAt = "")
        fun sameCredentials(other: Record) = sessionId == other.sessionId && sessionSecret == other.sessionSecret
    }

    private class BootstrapFailure(
        val generation: Long, val session: Record, val until: TimeMark, val reason: String, val miss: LosslessMissReason?,
    )

    private val key = "zarz_session_" + appVersion.substringBefore('@')
    private val mutex = Mutex()
    private var recentBootstrapFailure: BootstrapFailure? = null
    private val requestGate get() = throttle.requestGate
    private val stateLock = SynchronizedObject()
    private var generation = 0L
    private var record: Record = LosslessStore.read(key)
        ?.let { runCatching { json.decodeFromString(Record.serializer(), it) }.getOrNull() }
        ?: Record()
    private val _verified = MutableStateFlow(record.held())

    /** Whether a session is held, including one awaiting silent re-grant. */
    val verified: StateFlow<Boolean> get() = _verified

    private val _expiresAt = MutableStateFlow(record.expiry()?.takeIf { record.usable(wallClock()) }?.toEpochMilliseconds())
    /**
     * When the session held ends, as the broker stated it (epoch ms), or null when none is held or it states no end.
     * Moves later when the session is renewed, which happens by itself during its last hour of use.
     */
    val expiresAtMs: StateFlow<Long?> get() = _expiresAt

    private val _expired = MutableStateFlow(false)
    /** The last session ran out or was revoked (not [forget]); cleared once verified again or switched by hand. */
    val expired: StateFlow<Boolean> get() = _expired
    private val _verificationLoss = MutableStateFlow<VerificationLoss?>(null)
    /** Why the last held session needs verification, until the user switches or verifies again. */
    val verificationLoss: StateFlow<VerificationLoss?> get() = _verificationLoss

    private val _lost = MutableSharedFlow<Unit>(extraBufferCapacity = 1)
    /**
     * Fires when a session the listener held is lost: past its end, or refused by the broker. Each platform turns
     * the source off and says so once. Not replayed (an old loss must not be reported twice); a listener that
     * starts after one, such as a session found expired at launch, reads [expired] — see
     * [com.music.laya.data.sources.LosslessSource.lossesOf].
     */
    val lost: SharedFlow<Unit> get() = _lost

    private fun currentRecord(): Record = synchronized(stateLock) { record }
    private fun currentGeneration(): Long = synchronized(stateLock) { generation }
    private fun recordAt(expectedGeneration: Long): Record? = synchronized(stateLock) {
        record.takeIf { generation == expectedGeneration }
    }

    /**
     * Tries to re-grant a session past its end without waiting for the next request.
     */
    suspend fun check() {
        check(currentGeneration())
    }

    private suspend fun check(expectedGeneration: Long): Boolean {
        val current = recordAt(expectedGeneration) ?: return false
        if (!current.held() || current.usable(wallClock())) return false
        return try {
            regrantPastEnd(expectedGeneration)
            true
        } catch (_: VerificationRequired) {
            false
        } catch (_: ZarzException) {
            false
        }
    }

    /**
     * Renews a session in its last hour (no captcha), then [check]s it. Called by the expiry watcher, so a session
     * is extended even when nothing streams through it; requests alone would leave an idle one to run out.
     */
    suspend fun renewOrCheck() {
        val expectedGeneration = currentGeneration()
        refresh(onlyIfDue = true, expectedGeneration = expectedGeneration)
        check(expectedGeneration)
    }

    /**
     * Renews now, whatever time is left (an expiry reminder was tapped): the new end (epoch ms), or null when there
     * was no session to renew or the broker refused, which leaves verifying again by hand.
     */
    suspend fun renewNow(): Long? {
        val expectedGeneration = currentGeneration()
        val renewed = refresh(onlyIfDue = false, expectedGeneration = expectedGeneration)
        val regranted = check(expectedGeneration)
        return if (renewed || regranted) recordAt(expectedGeneration)?.expiry()?.toEpochMilliseconds() else null
    }

    /**
     * Renews a session that still has more than its last hour left. The broker accepts it and moves the end to a
     * full session from now (checked on a device, 2026-12-01), so a session renewed each time the app is opened only
     * runs out when the app goes unopened for a whole session. Logs the end before and after; refresh() logs the HTTP
     * status of a refusal. Nothing happens without a usable session.
     */
    suspend fun renewEarly() {
        val expectedGeneration = currentGeneration()
        val before = recordAt(expectedGeneration) ?: return
        if (!before.usable(wallClock())) return
        val renewed = refresh(onlyIfDue = false, expectedGeneration = expectedGeneration)
        val beforeExpiry = before.expiry()
        val after = currentRecord().expiry()
        val moved = renewed && after != beforeExpiry
        TrackLog.d(
            TAG,
            "$appVersion: early renewal ${if (renewed) "accepted" else "refused"}, end $beforeExpiry -> $after" +
                if (renewed) (if (moved) " (moved)" else " (unchanged)") else "",
        )
        check(expectedGeneration)
    }

    private fun loseLocked(stale: Record, reason: VerificationLoss = VerificationLoss.Expired) {
        if (record != stale || stale.sessionId.isBlank()) return
        // Mark expired before clearing verified so collectors watching verified=false see this as a real loss.
        _verificationLoss.value = reason
        _expired.value = true
        saveLocked(stale.cleared())
        _lost.tryEmit(Unit)
    }

    /** Re-reads the store; platforms call this once [LosslessStore] is wired, in case it was read before. */
    fun reload() {
        val expectedGeneration = synchronized(stateLock) {
            record = LosslessStore.read(key)
                ?.let { runCatching { json.decodeFromString(Record.serializer(), it) }.getOrNull() }
                ?: record
            _verified.value = record.held()
            _expiresAt.value = record.expiry()?.takeIf { record.usable(wallClock()) }?.toEpochMilliseconds()
            if (!record.held() || record.usable(wallClock())) return
            generation
        }
        refreshScope.launch { check(expectedGeneration) }
    }

    private fun saveLocked(next: Record) {
        record = next
        LosslessStore.write(key, json.encodeToString(Record.serializer(), next))
        _verified.value = next.held()
        _expiresAt.value = next.expiry()?.takeIf { next.usable(wallClock()) }?.toEpochMilliseconds()
        if (_verified.value) {
            _verificationLoss.value = null
            _expired.value = false
        }
    }

    /** Drops the session by hand (the switch): no [lost] report, and no longer [expired]. */
    fun forget() = synchronized(stateLock) {
        generation++
        activeRefresh = null
        activeRegrant = null
        _verificationLoss.value = null
        _expired.value = false
        saveLocked(record.cleared())
    }

    /**
     * The captcha page to show, or "" when the broker granted a session outright. Bootstrap is
     * unsigned; the `state` it carries is echoed back on the callback and is not checked here — the
     * grant is only ever read from a page this app opened itself.
     */
    /**
     * [callback] is where the page sends its grant: the default is caught inside an in-app WebView;
     * desktop passes a loopback URL so the check can run in the real browser, which the captcha
     * accepts where an embedded old WebKit does not.
     */
    suspend fun verificationUrl(callback: String = CALLBACK): String {
        val expectedGeneration = currentGeneration()
        return mutex.withLock { openVerification(callback, expectedGeneration) }
    }

    private suspend fun openVerification(callback: String, expectedGeneration: Long): String {
        val current = recordAt(expectedGeneration) ?: throw ZarzException("Session was forgotten")
        val response = bootstrap(current)
        if (response.code !in 200..299) throw ZarzException("Verification service returned ${response.failureDetails()}")
        val body = parse(response)
        if (recordAt(expectedGeneration) == null) throw ZarzException("Session was forgotten")
        val challenge = body.challengeUrl()
        val session = body.str("session_id")
        if (challenge == null && session.isNotBlank() && body.str("session_secret").isNotBlank()) {
            saveVerified(body, expectedGeneration)
            return ""
        }
        val url = challenge ?: throw ZarzException("Verification service returned neither a session nor a challenge")
        if (callback == CALLBACK) return url
        // As Mornye-Python's desktop flow: the challenge page with `cb` replaced outright.
        val builder = runCatching { URLBuilder(body.str("challenge_url").ifBlank { url }) }
            .getOrElse { throw ZarzException("Invalid verification challenge URL") }
        builder.parameters["cb"] = callback
        return builder.buildString()
    }

    private suspend fun bootstrap(current: Record): HttpResponse = send(
        "GET",
        "$BASE/bootstrap?app_version=${appVersion.encodeURLParameter()}&install_id=${current.installId}",
        null,
        emptyMap(),
    )

    private fun JsonObject.challengeUrl(): String? =
        str("auth_url").ifBlank { str("challenge_url") }.ifBlank {
            str("challenge_id").takeIf { it.isNotBlank() }?.let {
                "$BASE/challenge?id=${it.encodeURLParameter()}&cb=${"$CALLBACK?cb_version=v2grant".encodeURLParameter()}"
            }
        }

    /** Trades the grant from the captcha callback for a session. */
    suspend fun completeGrant(grant: String) {
        val expectedGeneration = currentGeneration()
        mutex.withLock { exchangeGrant(grant, expectedGeneration) }
    }

    private suspend fun exchangeGrant(grant: String, expectedGeneration: Long) {
        val current = recordAt(expectedGeneration) ?: throw ZarzException("Session was forgotten")
        val body = buildJsonObject {
            put("grant", grant)
            put("install_id", current.installId)
            put("app_version", appVersion)
            put("platform", PLATFORM)
        }.toString()
        val response = send(
            "POST", "$BASE/session/exchange", body, mapOf("Content-Type" to "application/json"),
            useAppProxyWhenEnabled = true,
        )
        if (response.code !in 200..299) throw ZarzException("Verification was not accepted (${response.failureDetails()})")
        val fields = parse(response)
        if (fields.str("session_id").isBlank() || fields.str("session_secret").isBlank()) {
            throw ZarzException("Verification response held no session")
        }
        saveVerified(fields, expectedGeneration)
        TrackLog.d(TAG, "$appVersion: verified")
    }

    private fun saveVerified(fields: JsonObject, expectedGeneration: Long) = synchronized(stateLock) {
        if (generation != expectedGeneration) throw ZarzException("Session was forgotten")
        saveLocked(record.copy(sessionId = fields.str("session_id"), sessionSecret = fields.str("session_secret"), expiresAt = fields.str("expires_at")))
    }

    /**
     * A signed POST to [path] under [BASE]. Throws [VerificationRequired] when the broker wants
     * the captcha again — the session is dropped then, so the sources screen shows "Verify".
     */
    suspend fun post(path: String, body: JsonObject, headers: Map<String, String> = emptyMap()): JsonObject =
        call("POST", path, body.toString(), headers)

    /** A signed GET; [path] may carry a query, which (as in Mornye) is not part of the signature. */
    suspend fun get(path: String): JsonObject = call("GET", path, null, emptyMap())

    internal suspend fun postWithTicket(
        path: String,
        body: JsonObject,
        ticket: JsonObject,
        onTicket: () -> Unit,
    ): JsonObject = call("POST", path, body.toString(), emptyMap(), ticket.toString(), onTicket)

    private class SignedRequest(val method: String, val path: String, val text: String?) {
        var providerRetries = 0
        var rateLimitRetries = 0
        var sessionRetries = 0
    }

    private class PendingTicket(val value: String, val session: Record)

    private suspend fun call(
        method: String,
        path: String,
        text: String?,
        headers: Map<String, String>,
        ticketBody: String? = null,
        onTicket: (() -> Unit)? = null,
    ): JsonObject {
        val expectedGeneration = currentGeneration()
        val priority = requestGate.requestPriority(coroutineContext)
        val request = SignedRequest(method, path, text)
        var ticketRequest = ticketBody?.let { SignedRequest("POST", "/tickets", it) }
        var pendingTicket: PendingTicket? = null
        var needsRefresh = true
        var regrantedPastEnd = false
        while (true) {
            var providerRetryDelay: Long? = null
            var rejected: Pair<SignedRequest, Record>? = null
            var pastEnd = false
            throttle.failFastRemaining(priority.isForeground)?.let { left ->
                val leftMs = left.inWholeMilliseconds.coerceAtLeast(1L)
                TrackLog.d(TAG, "$appVersion: broker cooldown ${leftMs}ms; skipping")
                throw ZarzException("Broker HTTP 429 cooldown (${leftMs}ms left)", LosslessMissReason.RATE_LIMITED)
            }
            val result = requestGate.withPermit(priority) {
                if (recordAt(expectedGeneration) == null) throw VerificationRequired()
                when (val action = throttle.cooldownAction(priority.isForeground)) {
                    is BrokerThrottle.CooldownAction.FailFast -> {
                        val leftMs = action.remaining.inWholeMilliseconds.coerceAtLeast(1L)
                        TrackLog.d(TAG, "$appVersion: broker cooldown ${leftMs}ms; skipping")
                        throw ZarzException("Broker HTTP 429 cooldown (${leftMs}ms left)", LosslessMissReason.RATE_LIMITED)
                    }
                    is BrokerThrottle.CooldownAction.Wait -> {
                        pendingTicket = null
                        val ms = action.duration.inWholeMilliseconds
                        val sleepMs = if (ms.milliseconds < action.duration) ms + 1 else ms
                        TrackLog.d(TAG, "$appVersion: broker cooldown ${sleepMs}ms")
                        sleep(sleepMs)
                        if (requestGate.hasHigherPriorityWaiter()) return@withPermit null
                    }
                    BrokerThrottle.CooldownAction.Proceed -> Unit
                }
                if (needsRefresh) {
                    refresh(onlyIfDue = true, expectedGeneration = expectedGeneration, reportChallenge = true)
                    needsRefresh = false
                }
                if (cooldownRemaining().isPositive()) {
                    pendingTicket = null
                    return@withPermit null
                }
                val current = recordAt(expectedGeneration) ?: throw VerificationRequired()
                val now = wallClock()
                if (!current.held()) throw VerificationRequired()
                if (!current.usable(now)) {
                    pendingTicket = null
                    pastEnd = true
                    return@withPermit null
                }
                val ticket = pendingTicket?.takeIf { it.session.sameCredentials(current) && it.session.usable(now) }?.value
                pendingTicket = null
                val signedRequest = (if (ticket == null) ticketRequest else null) ?: request
                val signed = signedHeaders(
                    current, signedRequest.method, "/v2" + signedRequest.path.substringBefore('?'),
                    signedRequest.text.orEmpty(), now.toEpochMilliseconds(), randomHex(12),
                )
                val json = if (signedRequest.text != null) mapOf("Content-Type" to "application/json") else emptyMap()
                val extra = when {
                    signedRequest !== request -> emptyMap()
                    ticket != null -> headers + ("X-Zarz-Ticket" to ticket)
                    else -> headers
                }
                val response = send(
                    signedRequest.method, BASE + signedRequest.path, signedRequest.text, signed + json + extra,
                    rateLimitAttempt = signedRequest.rateLimitRetries + 1,
                )
                val latest = recordAt(expectedGeneration) ?: throw VerificationRequired()
                val error = parseOrNull(response)
                val broker = BrokerError(error)
                when {
                    response.code in 200..299 -> {
                        val payload = error ?: invalidResponse(response)
                        if (signedRequest === request) return@withPermit payload
                        val minted = payload.str("ticket_id").ifBlank { payload.str("ticket") }.ifBlank {
                            throw ZarzException("Ticket response held no ticket")
                        }
                        onTicket?.invoke()
                        pendingTicket = PendingTicket(minted, current)
                        ticketRequest = SignedRequest("POST", "/tickets", signedRequest.text)
                        // Release before the download so a queued foreground lookup can go first.
                        return@withPermit null
                    }
                    response.code == 429 &&
                        ++signedRequest.rateLimitRetries <= MAX_RATE_LIMIT_RETRIES &&
                        !throttle.shouldFailFast(priority.isForeground) -> return@withPermit null
                    broker.canRetryProvider(response.code) && signedRequest.providerRetries < 2 -> {
                        val delayMs = providerRetryDelayMs(response, error)
                            ?: throw ZarzException(broker.details(response.code), brokerMissReason(response.code, broker.code))
                        signedRequest.providerRetries++
                        providerRetryDelay = delayMs
                        return@withPermit null
                    }
                    broker.rejectsSession(response.code) -> {
                        TrackLog.w(TAG, "$appVersion: signed session rejected (${broker.details(response.code)})")
                        error?.challengeUrl()?.let { challenge ->
                            rejectCredentials(current, expectedGeneration)
                            throw VerificationRequired(challenge)
                        }
                        if (signedRequest.sessionRetries < 1 && !latest.sameCredentials(current) && latest.usable(wallClock())) {
                            signedRequest.sessionRetries++
                            return@withPermit null
                        }
                        rejected = signedRequest to current
                        return@withPermit null
                    }
                    else -> throw ZarzException(broker.details(response.code), brokerMissReason(response.code, broker.code))
                }
            }
            if (result != null) return result
            if (pastEnd) {
                if (regrantedPastEnd) throw VerificationRequired()
                regrantPastEnd(expectedGeneration)
                regrantedPastEnd = true
            }
            rejected?.let { (signedRequest, current) ->
                recoverRejectedSession(
                    current, expectedGeneration,
                    canRetry = !regrantedPastEnd && signedRequest.sessionRetries < 1,
                )
                signedRequest.sessionRetries++
            }
            providerRetryDelay?.let { sleep(it) }
        }
    }

    private fun rejectCredentials(current: Record, expectedGeneration: Long) = synchronized(stateLock) {
        if (generation == expectedGeneration && record.sameCredentials(current)) {
            loseLocked(record, VerificationLoss.Rejected)
        }
    }

    private suspend fun recoverRejectedSession(current: Record, expectedGeneration: Long, canRetry: Boolean) = mutex.withLock {
        recoverSessionLocked(current, expectedGeneration, canRetry, VerificationLoss.Rejected)
    }

    private var activeRegrant: Deferred<Unit>? = null

    private suspend fun regrantPastEnd(expectedGeneration: Long) {
        val deferred = synchronized(stateLock) {
            if (generation != expectedGeneration || !record.held()) throw VerificationRequired()
            if (record.usable(wallClock())) return
            activeRegrant ?: refreshScope.async(start = CoroutineStart.LAZY) {
                mutex.withLock {
                    val current = recordAt(expectedGeneration) ?: throw VerificationRequired()
                    if (!current.held()) throw VerificationRequired()
                    if (!current.usable(wallClock())) {
                        recoverSessionLocked(current, expectedGeneration, canRetry = true, VerificationLoss.Expired)
                    }
                }
            }.also { job ->
                activeRegrant = job
                job.invokeOnCompletion {
                    synchronized(stateLock) { if (activeRegrant === job) activeRegrant = null }
                }
            }
        }
        deferred.await()
    }

    private suspend fun recoverSessionLocked(
        current: Record,
        expectedGeneration: Long,
        canRetry: Boolean,
        loss: VerificationLoss,
    ) {
        coroutineContext.ensureActive()
        val latest = synchronized(stateLock) {
            if (generation != expectedGeneration) throw VerificationRequired()
            val sameCredentials = record.sameCredentials(current)
            if (loss == VerificationLoss.Expired && record.usable(wallClock())) return
            if (!canRetry || !sameCredentials) {
                if (canRetry && record.usable(wallClock())) return
                if (sameCredentials) loseLocked(record, loss)
                throw VerificationRequired()
            }
            record
        }
        if (cooldownRemaining().isPositive()) throw ZarzException("Silent bootstrap deferred (HTTP 429 cooldown)", LosslessMissReason.RATE_LIMITED)
        recentBootstrapFailure?.let {
            if (it.generation == expectedGeneration && it.session.sameCredentials(current) && !it.until.hasPassedNow()) {
                throw ZarzException("Silent bootstrap failed: ${it.reason}", it.miss)
            }
        }
        recentBootstrapFailure = null

        var candidate: Record? = null
        var challenge: String? = null
        var transient: Boolean
        var miss: LosslessMissReason? = null
        val failure = try {
            val response = bootstrap(latest)
            val fields = parseOrNull(response)
            val broker = BrokerError(fields)
            miss = brokerMissReason(response.code, broker.code)
            val retryStatus = response.code == 408 || response.code == 425 || response.code == 429
            challenge = fields?.challengeUrl()?.takeUnless { retryStatus }
            transient = challenge == null && (
                retryStatus || response.code in 500..599 ||
                    (response.code in 400..499 && (broker.asksToRetry() || retryAfterHint(response, fields) != null ||
                        miss == LosslessMissReason.RATE_LIMITED || miss == LosslessMissReason.PROVIDER_DOWN)) ||
                    (response.code in 200..299 && fields == null)
                )
            when {
                challenge != null -> "challenge required"
                response.code !in 200..299 -> broker.details(response.code)
                fields == null -> "invalid response"
                else -> {
                    val next = latest.copy(
                        sessionId = fields.str("session_id"),
                        sessionSecret = fields.str("session_secret"),
                        expiresAt = fields.str("expires_at"),
                    )
                    if (loss == VerificationLoss.Rejected && next.sameCredentials(current)) {
                        "returned the rejected session"
                    } else {
                        candidate = next
                        "no usable session"
                    }
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            transient = true
            "request failed"
        }

        val saved = synchronized(stateLock) {
            coroutineContext.ensureActive()
            if (generation != expectedGeneration) throw VerificationRequired()
            val now = wallClock()
            val next = candidate
            val sameCredentials = record.sameCredentials(current)
            when {
                !sameCredentials && record.usable(now) -> return
                sameCredentials && next != null && next.usable(now) -> {
                    saveLocked(next.copy(installId = record.installId))
                    true
                }
                else -> {
                    if (sameCredentials && !transient) loseLocked(record, loss)
                    false
                }
            }
        }
        if (saved) {
            TrackLog.d(TAG, "$appVersion: silent bootstrap recovered the session")
        } else {
            TrackLog.w(TAG, "$appVersion: silent bootstrap did not recover the session: $failure")
            if (transient) {
                if (!cooldownRemaining().isPositive()) {
                    recentBootstrapFailure = BootstrapFailure(expectedGeneration, current, retryClock.markNow() + 2.seconds, failure, miss)
                }
                throw ZarzException("Silent bootstrap failed: $failure", miss)
            }
            throw VerificationRequired(challenge.orEmpty())
        }
    }

    private fun cooldownRemaining(): Duration = throttle.cooldownRemaining()

    internal fun failFastCooldownRemaining(foreground: Boolean): Duration? =
        throttle.failFastRemaining(foreground)

    private data class RetryAfterHint(val seconds: Long, val source: String)

    private fun retryAfterHint(response: HttpResponse, error: JsonObject?): RetryAfterHint? {
        val header = response.headers.entries
            .firstOrNull { it.key.equals("Retry-After", ignoreCase = true) }
            ?.value?.firstOrNull()?.trim()
        if (!header.isNullOrEmpty()) {
            header.toLongOrNull()?.takeIf { it >= 0 }?.let { return RetryAfterHint(it, "header") }
            val now = wallClock()
            parseHttpDate(header, now)?.let { target ->
                val deltaMs = (target.toEpochMilliseconds() - now.toEpochMilliseconds()).coerceAtLeast(0L)
                val seconds = if (deltaMs == 0L) 0L else (deltaMs + 999L) / 1_000L
                return RetryAfterHint(seconds, "header-date")
            }
        }
        error?.nonNegativeLong("retry_after_seconds")?.let { return RetryAfterHint(it, "retry_after_seconds") }
        error?.nonNegativeLong("retry_after")?.let { return RetryAfterHint(it, "retry_after") }
        return null
    }

    private fun retryAfterSeconds(response: HttpResponse, error: JsonObject?): Long? =
        retryAfterHint(response, error)?.seconds

    private fun rateLimitDelay(hint: RetryAfterHint?, attempt: Int): Duration =
        hint?.seconds?.takeIf { it > 0 }?.coerceAtMost(MAX_RATE_LIMIT_DELAY_SECONDS)?.seconds
            ?: (RATE_LIMIT_BASE_MS * attempt).milliseconds

    private fun providerRetryDelayMs(response: HttpResponse, error: JsonObject?): Long? {
        val seconds = retryAfterSeconds(response, error)?.takeIf { it > 0 } ?: return PROVIDER_RETRY_MS
        if (seconds > MAX_PROVIDER_RETRY_SECONDS) return null
        return seconds * 1_000L
    }

    private val refreshScope = CoroutineScope(SupervisorJob() + ioDispatcher)
    private var activeRefresh: Deferred<Boolean>? = null

    /**
     * Mornye refreshes within the last hour of a session's life; a transient failure leaves the old one in use.
     *
     * Runs on [refreshScope] so a cancelled caller returns promptly without waiting for a slow
     * refresh, while an in-flight broker refresh still finishes and saves any rotated credentials.
     */
    private suspend fun refresh(
        onlyIfDue: Boolean,
        expectedGeneration: Long = currentGeneration(),
        reportChallenge: Boolean = false,
    ): Boolean {
        coroutineContext.ensureActive()
        val deferred = synchronized(stateLock) {
            if (generation != expectedGeneration) return false
            val existing = activeRefresh?.takeIf { it.isActive }
            if (existing != null) {
                existing
            } else {
                val now = wallClock()
                val current = record
                val expiry = current.expiry() ?: return false
                if (!current.usable(now) || (onlyIfDue && expiry - now > 1.hours)) return false
                lateinit var job: Deferred<Boolean>
                job = refreshScope.async {
                    try {
                        performRefresh(onlyIfDue, expectedGeneration)
                    } finally {
                        synchronized(stateLock) {
                            if (activeRefresh === job) activeRefresh = null
                        }
                    }
                }
                activeRefresh = job
                job
            }
        }
        return try {
            deferred.await()
        } catch (e: VerificationRequired) {
            if (reportChallenge) throw e
            false
        }
    }

    private suspend fun performRefresh(onlyIfDue: Boolean, expectedGeneration: Long): Boolean = mutex.withLock {
        val now = wallClock()
        val current = recordAt(expectedGeneration) ?: return@withLock false
        if (cooldownRemaining().isPositive()) return@withLock false
        val expiry = current.expiry() ?: return@withLock false
        if (!current.usable(now) || (onlyIfDue && expiry - now > 1.hours)) return@withLock false
        val text = buildJsonObject { put("install_id", current.installId) }.toString()
        try {
            val signed = signedHeaders(current, "POST", "/v2/session/refresh", text, now.toEpochMilliseconds(), randomHex(12))
            val response = send("POST", "$BASE/session/refresh", text, signed + ("Content-Type" to "application/json"))
            if (response.code in 200..299) {
                val fields = parse(response)
                val updated = synchronized(stateLock) {
                    if (generation != expectedGeneration || record != current) return@synchronized null
                    current.copy(
                        sessionId = fields.str("session_id").ifBlank { current.sessionId },
                        sessionSecret = fields.str("session_secret").ifBlank { current.sessionSecret },
                        expiresAt = fields.str("expires_at").ifBlank { current.expiresAt },
                    ).also(::saveLocked)
                } ?: return@withLock false
                TrackLog.d(TAG, "$appVersion: session renewed until ${updated.expiry()}")
                true
            } else {
                val error = parseOrNull(response)
                val broker = BrokerError(error)
                TrackLog.w(TAG, "$appVersion: session refresh returned ${broker.details(response.code)}")
                if (!broker.rejectsSession(response.code) || recordAt(expectedGeneration) == null) return@withLock false
                error?.challengeUrl()?.let { challenge ->
                    rejectCredentials(current, expectedGeneration)
                    throw VerificationRequired(challenge)
                }
                try {
                    recoverSessionLocked(current, expectedGeneration, canRetry = true, VerificationLoss.Rejected)
                    recordAt(expectedGeneration)?.usable(wallClock()) == true
                } catch (_: ZarzException) {
                    false
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: VerificationRequired) {
            throw e
        } catch (_: Throwable) {
            TrackLog.w(TAG, "$appVersion: session refresh request failed")
            false
        }
    }

    private suspend fun send(
        method: String,
        url: String,
        body: String?,
        headers: Map<String, String>,
        useAppProxyWhenEnabled: Boolean = true,
        rateLimitAttempt: Int = 1,
    ): HttpResponse =
        withContext(ioDispatcher) {
            execute(
                HttpRequest(
                    url = url,
                    method = method,
                    headers = mapOf("Accept" to "application/json", "User-Agent" to userAgent()) + headers,
                    body = body?.encodeToByteArray(),
                    contentType = if (body != null) "application/json" else null,
                    callTimeoutMs = CALL_TIMEOUT_MS,
                    useAppProxyWhenEnabled = useAppProxyWhenEnabled,
                ),
            ).also { response ->
                if (response.code == 429) {
                    val error = parseOrNull(response)
                    val hint = retryAfterHint(response, error)
                    val delay = rateLimitDelay(hint, rateLimitAttempt)
                    val path = if (url.startsWith(BASE)) url.removePrefix(BASE).substringBefore('?') else "<external>"
                    val retrySummary = hint?.let { "${it.seconds}s(${it.source})" } ?: "none"
                    val details = BrokerError(error).details(response.code)
                    TrackLog.w(TAG, "$appVersion: HTTP 429 on $method $path (cooldown ${delay.inWholeMilliseconds}ms, retryAfter=$retrySummary, $details)")
                    throttle.recordRateLimit(delay)
                }
            }
        }

    private fun parseOrNull(response: HttpResponse): JsonObject? =
        runCatching { json.parseToJsonElement(response.text()) as? JsonObject }.getOrNull()

    private fun parse(response: HttpResponse): JsonObject = parseOrNull(response) ?: invalidResponse(response)

    private fun invalidResponse(response: HttpResponse): Nothing =
        throw ZarzException("Invalid broker response (HTTP ${response.code})")

    private fun HttpResponse.failureDetails(): String = BrokerError(parseOrNull(this)).details(code)

    private class BrokerError(fields: JsonObject?) {
        val code = fields?.str("code")?.uppercase().orEmpty()
        val origin = fields?.str("origin")?.lowercase().orEmpty()
        val action = fields?.str("action")?.lowercase().orEmpty()
        val retryable = fields?.bool("retryable") == true
        val retryMode = fields?.str("retry_mode")?.lowercase().orEmpty()

        fun rejectsSession(status: Int): Boolean = (origin.isEmpty() || origin == "gateway") && when (status) {
            401 -> code == "SESSION_INVALID"
            403 -> code == "REQUEST_AUTH_INVALID"
            428 -> code == "VERIFY_REQUIRED"
            else -> false
        }

        fun canRetryProvider(status: Int): Boolean =
            status == 503 && origin == "provider" && code == "PROVIDER_UNAVAILABLE" &&
                retryable && retryMode == "same_operation"

        fun asksToRetry(): Boolean = retryable || when (action) {
            "retry_later", "retry", "wait", "backoff", "cooldown" -> true
            else -> false
        }

        fun details(status: Int): String =
            "HTTP $status, code=${safe(code, KNOWN_ERROR_CODES)}, " +
                "origin=${safe(origin, KNOWN_ERROR_ORIGINS)}, action=${safe(action, KNOWN_ERROR_ACTIONS)}"

        private fun safe(value: String, known: Set<String>): String = when {
            value.isEmpty() -> "-"
            value in known -> value
            else -> "<unrecognized>"
        }
    }

    private fun signedHeaders(record: Record, method: String, path: String, body: String, nowMs: Long, nonce: String): Map<String, String> =
        signedHeaders(record.sessionId, record.sessionSecret, appVersion, method, path, body, nowMs, nonce)

    companion object {
        const val BASE = "https://api.zarz.moe/v2"
        /** Where the captcha page sends its grant. Never opened by the OS: the WebView catches it. */
        const val CALLBACK = "mornye://session-grant"
        internal val sharedThrottle = BrokerThrottle()
        private const val SCHEME = "ZARZ-HMAC-V1"
        private const val PREFIX = "X-Zarz-"
        private const val PLATFORM = "extension"
        private const val WINDOW_SECONDS = 300L
        private const val CALL_TIMEOUT_MS = 30_000L
        private const val PROVIDER_RETRY_MS = 1_500L
        private const val MAX_PROVIDER_RETRY_SECONDS = 3L
        private const val MAX_RATE_LIMIT_RETRIES = 2
        private const val RATE_LIMIT_BASE_MS = 1_200L
        // Matches Mornye's 15-minute cap so a client that switches networks recovers without restart.
        private const val MAX_RATE_LIMIT_DELAY_SECONDS = 900L
        private const val TAG = "Laya"
        private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }
        private val KNOWN_ERROR_CODES = setOf(
            "SESSION_INVALID",
            "SESSION_EXPIRED",
            "SESSION_REVOKED",
            "REQUEST_AUTH_INVALID",
            "VERIFY_REQUIRED",
            "PROVIDER_UNAVAILABLE",
            "RATE_LIMITED",
            "RATE_LIMIT_EXCEEDED",
            "TOO_MANY_REQUESTS",
            "TICKET_RATE_LIMITED",
            "CLIENT_RATE_LIMITED",
            "SESSION_RATE_LIMITED",
            "PROVIDER_RATE_LIMITED",
            "UPSTREAM_RATE_LIMITED",
            "TEMPORARILY_BLOCKED",
            "IP_BLOCKED",
            "QUOTA_EXCEEDED",
            "COOLDOWN_ACTIVE",
            "TICKET_INVALID",
            "TICKET_EXPIRED",
            "INVALID_REQUEST",
            "BAD_REQUEST",
            "FORBIDDEN",
            "NOT_FOUND",
            "INTERNAL_ERROR",
            "SERVICE_UNAVAILABLE",
        )
        private val KNOWN_ERROR_ORIGINS = setOf("gateway", "provider")
        private val KNOWN_ERROR_ACTIONS = setOf(
            "bootstrap_session",
            "verify",
            "retry_later",
            "retry",
            "wait",
            "backoff",
            "cooldown",
            "refresh_session",
            "reverify",
            "none",
        )
        private val HTTP_MONTHS = mapOf(
            "jan" to 1, "feb" to 2, "mar" to 3, "apr" to 4, "may" to 5, "jun" to 6,
            "jul" to 7, "aug" to 8, "sep" to 9, "oct" to 10, "nov" to 11, "dec" to 12,
        )

        private fun JsonObject.str(name: String): String =
            this[name]?.let { runCatching { it.jsonPrimitive.contentOrNull }.getOrNull() }.orEmpty()

        private fun JsonObject.bool(name: String): Boolean? =
            this[name]?.let { runCatching { it.jsonPrimitive.takeIf { p -> !p.isString }?.booleanOrNull }.getOrNull() }

        private fun JsonObject.nonNegativeLong(name: String): Long? =
            this[name]?.let { runCatching { it.jsonPrimitive.contentOrNull?.toLongOrNull() }.getOrNull() }?.takeIf { it >= 0 }

        internal fun parseHttpDate(raw: String, now: Instant): Instant? {
            val trimmed = raw.trim()
            if (trimmed.isEmpty()) return null
            val parts = trimmed.split(Regex("\\s+"))
            val parsed = when {
                // IMF-fixdate: Sun, 06 Nov 1994 08:49:37 GMT
                parts.size == 6 && parts[0].endsWith(",") && parts[5].equals("GMT", ignoreCase = true) -> {
                    val day = parts[1].toIntOrNull()
                    val month = HTTP_MONTHS[parts[2].lowercase()]
                    val year = parts[3].toIntOrNull()
                    toUtcInstant(year, month, day, parts[4])
                }
                // RFC 850: Sunday, 06-Nov-94 08:49:37 GMT
                parts.size == 4 && parts[0].endsWith(",") && parts[3].equals("GMT", ignoreCase = true) -> {
                    val dateParts = parts[1].split('-')
                    if (dateParts.size != 3) null else {
                        val day = dateParts[0].toIntOrNull()
                        val month = HTTP_MONTHS[dateParts[1].lowercase()]
                        val twoDigit = dateParts[2].toIntOrNull()?.takeIf { it in 0..99 }
                        resolveRfc850Instant(twoDigit, month, day, parts[2], now)
                    }
                }
                // ANSI C asctime(): Sun Nov  6 08:49:37 1994
                parts.size == 5 -> {
                    val month = HTTP_MONTHS[parts[1].lowercase()]
                    val day = parts[2].toIntOrNull()
                    val year = parts[4].toIntOrNull()
                    toUtcInstant(year, month, day, parts[3])
                }
                else -> null
            }
            return parsed
        }

        private fun resolveRfc850Instant(yy: Int?, month: Int?, day: Int?, time: String, now: Instant): Instant? {
            if (yy == null) return null
            val nowYear = now.toString().substringBefore('-').toIntOrNull() ?: 2000
            val baseYear = (nowYear / 100) * 100 + yy
            val cutoff = plusFiftyYears(now)
            val candidate = toUtcInstant(baseYear, month, day, time)
            if (candidate != null) {
                if (cutoff != null && candidate > cutoff) {
                    return toUtcInstant(baseYear - 100, month, day, time)
                }
                val nextCentury = toUtcInstant(baseYear + 100, month, day, time)
                if (cutoff != null && nextCentury != null && nextCentury <= cutoff) {
                    return nextCentury
                }
                return candidate
            }
            // Leap day (e.g. 29-Feb) can be invalid in baseYear but valid in the adjusted century.
            val prevCentury = toUtcInstant(baseYear - 100, month, day, time)
            if (prevCentury != null && (cutoff == null || prevCentury <= cutoff)) return prevCentury
            val nextCentury = toUtcInstant(baseYear + 100, month, day, time)
            if (nextCentury != null && (cutoff == null || nextCentury <= cutoff)) return nextCentury
            return null
        }

        private fun plusFiftyYears(now: Instant): Instant? {
            val iso = now.toString()
            val dash = iso.indexOf('-')
            if (dash <= 0) return null
            val targetYear = (iso.substring(0, dash).toIntOrNull() ?: return null) + 50
            val rest = iso.substring(dash)
            val direct = runCatching { Instant.parse(targetYear.toString().padStart(4, '0') + rest) }.getOrNull()
            if (direct != null) return direct
            // Feb 29 + 50 years lands on a non-leap year; use the same time on Feb 28 as the 50-year cutoff.
            return runCatching {
                Instant.parse(targetYear.toString().padStart(4, '0') + rest.replaceFirst("-02-29", "-02-28"))
            }.getOrNull()
        }

        private fun toUtcInstant(year: Int?, month: Int?, day: Int?, time: String): Instant? {
            if (year == null || month == null || day == null) return null
            if (year !in 1..9999 || month !in 1..12 || day !in 1..31) return null
            val hms = time.split(':')
            if (hms.size != 3) return null
            val hour = hms[0].toIntOrNull()?.takeIf { it in 0..23 } ?: return null
            val minute = hms[1].toIntOrNull()?.takeIf { it in 0..59 } ?: return null
            val rawSecond = hms[2].toIntOrNull()?.takeIf { it in 0..60 } ?: return null
            val second = rawSecond.coerceAtMost(59)
            val iso = buildString {
                append(year.toString().padStart(4, '0')).append('-')
                append(month.toString().padStart(2, '0')).append('-')
                append(day.toString().padStart(2, '0')).append('T')
                append(hour.toString().padStart(2, '0')).append(':')
                append(minute.toString().padStart(2, '0')).append(':')
                append(second.toString().padStart(2, '0')).append('Z')
            }
            return runCatching { Instant.parse(iso) }.getOrNull()
        }

        /** The `grant` on a captcha callback, or null when [url] is not one. */
        fun grantFrom(url: String, callback: String = CALLBACK): String? {
            if (!url.startsWith(callback)) return null
            return url.substringAfter('?', "").split('&')
                .firstOrNull { it.startsWith("grant=") }
                ?.removePrefix("grant=")
                ?.decodeURLQueryComponent()
                ?.takeIf { it.isNotBlank() }
        }

        /** Hex SHA-256, as the broker hashes ticket resources and bodies. */
        fun sha256Hex(text: String): String = text.encodeUtf8().sha256().hex()

        /** Ported from Mornye's `protocol::signed_headers`; pure so it can be checked against fixed inputs. */
        fun signedHeaders(
            sessionId: String,
            sessionSecret: String,
            appVersion: String,
            method: String,
            path: String,
            body: String,
            nowMs: Long,
            nonce: String,
        ): Map<String, String> {
            val iso = Instant.fromEpochMilliseconds(nowMs).toString()
            val timestamp = iso.substringBefore('.').removeSuffix("Z") + "." + (nowMs % 1000).toString().padStart(3, '0') + "Z"
            val hash = sha256Hex(body)
            val window = (nowMs / 1000) / WINDOW_SECONDS
            val rolling = hmac(sessionSecret, "$window:$sessionId")
            val signing = listOf(SCHEME, method, path, "", hash, timestamp, nonce, sessionId, appVersion, PLATFORM).joinToString("\n")
            return mapOf(
                "Session" to sessionId,
                "Timestamp" to timestamp,
                "Nonce" to nonce,
                "Body-SHA256" to hash,
                "Signature" to hmac(rolling, signing),
                "App-Version" to appVersion,
                "Platform" to PLATFORM,
            ).mapKeys { PREFIX + it.key }
        }

        private fun hmac(key: String, message: String): String =
            message.encodeUtf8().hmacSha256(key.encodeUtf8()).base64Url().trimEnd('=')

        private fun randomHex(bytes: Int): String =
            (Uuid.random().toHexString() + Uuid.random().toHexString()).take(bytes * 2)
    }
}
