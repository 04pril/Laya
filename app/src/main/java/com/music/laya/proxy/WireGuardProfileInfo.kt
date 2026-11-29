package com.music.laya.proxy

import android.content.Context
import com.music.laya.data.Http
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.Request
import java.security.MessageDigest
import java.util.concurrent.TimeUnit

/**
 * What the proxy screen shows about the stored WireGuard profile, and the
 * connection test of the route this process is running on (ported from BitChord WG).
 * Never exposes the private or preshared key.
 */
object WireGuardProfileInfo {
    private const val PREFS = "laya_wg_profile_meta"
    private const val KEY_NAME = "name"
    private const val KEY_IMPORTED_AT = "imported_at"

    data class Summary(
        val name: String?,
        val importedAt: Long,
        val endpoint: String?,
        val addresses: String?,
        val dns: String?,
        val fingerprint: String,
    )

    data class TestResult(val ip: String, val country: String, val colo: String, val millis: Long)

    /** Hash of the profile the process started with; null when the tunnel isn't running. */
    @Volatile var runningFingerprint: String? = null
        internal set

    fun fingerprint(profile: String): String =
        MessageDigest.getInstance("SHA-256").digest(profile.toByteArray(Charsets.UTF_8))
            .take(4).joinToString("") { "%02X".format(it) }

    fun recordImport(context: Context, displayName: String?) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
            .putString(KEY_NAME, displayName)
            .putLong(KEY_IMPORTED_AT, System.currentTimeMillis())
            .commit()
    }

    /** Reads and parses the stored profile. Blocking (Keystore); call off the main thread. */
    fun summary(context: Context): Summary? {
        if (!WireGuardProfileStore.hasProfile(context)) return null
        val profile = runCatching { WireGuardProfileStore.load(context) }.getOrNull() ?: return null
        fun values(key: String): List<String> = profile.lineSequence()
            .map { it.substringBefore('#').trim() }
            .filter { '=' in it && it.substringBefore('=').trim().equals(key, ignoreCase = true) }
            .flatMap { it.substringAfter('=').split(',').map(String::trim).filter(String::isNotEmpty) }
            .toList()
        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        return Summary(
            name = prefs.getString(KEY_NAME, null),
            importedAt = prefs.getLong(KEY_IMPORTED_AT, 0L),
            endpoint = values("Endpoint").firstOrNull(),
            addresses = values("Address").joinToString(", ").ifEmpty { null },
            dns = values("DNS").joinToString(", ").ifEmpty { null },
            fingerprint = fingerprint(profile),
        )
    }

    /**
     * Asks Cloudflare's trace endpoint who we are, through the route this process
     * actually uses (the same shared client as playback): WireGuard, a proxy or direct.
     */
    suspend fun testRunningRoute(): Result<TestResult> = withContext(Dispatchers.IO) {
        runCatching {
            val client = Http.client.newBuilder().callTimeout(15, TimeUnit.SECONDS).build()
            val started = System.nanoTime()
            val body = client.newCall(
                Request.Builder().url("https://www.cloudflare.com/cdn-cgi/trace").build(),
            ).execute().use { response ->
                check(response.isSuccessful) { "HTTP ${response.code}" }
                response.body.string()
            }
            val millis = (System.nanoTime() - started) / 1_000_000
            val map = body.lineSequence().mapNotNull { line ->
                val i = line.indexOf('=')
                if (i > 0) line.substring(0, i) to line.substring(i + 1) else null
            }.toMap()
            TestResult(map["ip"].orEmpty(), map["loc"].orEmpty(), map["colo"].orEmpty(), millis)
        }
    }
}
