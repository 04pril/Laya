package com.music.laya

import android.content.SharedPreferences
import com.music.laya.auth.AuthStore
import com.music.laya.auth.EncryptedPrefs
import com.music.laya.data.sources.LosslessReminderAlarms
import com.music.laya.data.sources.SourceKind
import com.music.laya.data.sources.SourceRegistry
import com.music.laya.data.sources.SourcesHost
import com.music.laya.data.sources.lossless.VerificationLoss
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class LosslessPersistenceAndAlarmsTest {

    private val hostBefore = SourceRegistry.host
    private val configsBefore = SourceRegistry.configs.value

    @After
    fun tearDown() {
        SourceRegistry.host = hostBefore
        SourceRegistry.configs.value = configsBefore
    }

    @Test
    fun `fallback reverification replaces only the renewed provider session`() {
        val renewed = """{"session_id":"new-session"}"""
        val encrypted = InMemoryPrefs(
            mutableMapOf(
                "zarz_session_tidal-web" to """{"session_id":"old-session"}""",
                "zarz_session_qobuz" to """{"session_id":"unchanged-session"}""",
            ),
        )
        val plain = InMemoryPrefs(
            mutableMapOf(
                "zarz_session_tidal-web" to renewed,
            ),
        )

        EncryptedPrefs.recover(plain, encrypted, overwriteExisting = true) { plain.edit().clear().commit() }

        assertEquals(renewed, encrypted.getString("zarz_session_tidal-web", null))
        assertEquals("""{"session_id":"unchanged-session"}""", encrypted.getString("zarz_session_qobuz", null))
    }

    @Test
    fun `recreated encrypted store accepts all entries from plain fallback`() {
        val encrypted = InMemoryPrefs(mutableMapOf())
        val plain = InMemoryPrefs(mutableMapOf("sources" to "saved-from-plain", "flag" to true))

        EncryptedPrefs.recover(plain, encrypted, overwriteExisting = true) { plain.edit().clear().commit() }

        assertEquals("saved-from-plain", encrypted.getString("sources", null))
        assertTrue(encrypted.getBoolean("flag", false))
    }

    @Test
    fun `toggling a built-in during transient fallback cannot replace saved custom sources`() {
        val savedSources = """[{"id":"custom-addon","kind":"ADDON","baseUrl":"https://addon.example"}]"""
        val encrypted = InMemoryPrefs(mutableMapOf("sources" to savedSources))
        val plain = InMemoryPrefs(mutableMapOf())
        val fakeHost = object : SourcesHost {
            override var storedSources: String?
                get() = plain.getString("sources", null)
                set(value) = plain.edit().putString("sources", value).apply()
            override var jioSaavnOptInDone: Boolean = false
            override var sourceOrderUnified: Boolean = false
            override val persistInitialSeed: Boolean = false
        }

        SourceRegistry.init(fakeHost)
        val builtIn = SourceRegistry.configs.value.first { it.kind != SourceKind.YOUTUBE }
        SourceRegistry.setEnabled(builtIn.id, !builtIn.enabled)
        assertTrue(plain.contains("sources"))
        EncryptedPrefs.recover(plain, encrypted, overwriteExisting = false) { plain.edit().clear().commit() }

        assertEquals(savedSources, encrypted.getString("sources", null))
        assertFalse(fakeHost.jioSaavnOptInDone)
        assertFalse(fakeHost.sourceOrderUnified)
        assertTrue(SourceRegistry.configs.value.any { it.kind == SourceKind.YOUTUBE })
    }

    @Test
    fun `unsupported fallback values prevent retiring the original preferences`() {
        val plain = InMemoryPrefs(mutableMapOf("sources" to "edited-source-list", "unreadable" to doubleArrayOf(1.0)))
        val encrypted = InMemoryPrefs(mutableMapOf("sources" to "older-source-list"))

        val active = EncryptedPrefs.recover(plain, encrypted, overwriteExisting = true) { plain.edit().clear().commit() }

        assertEquals("edited-source-list", active.getString("sources", null))
        assertTrue(active.contains("unreadable"))
    }

    @Test
    fun `renewal after a failed migration wins on the next launch`() {
        val key = "zarz_session_tidal-web"
        val plain = InMemoryPrefs(mutableMapOf(key to "fallback"))
        val encrypted = InMemoryPrefs(mutableMapOf(key to "expired"))
        encrypted.commitSucceeds = false
        val active = EncryptedPrefs.recover(plain, encrypted, overwriteExisting = true) { error("not migrated") }
        encrypted.commitSucceeds = true
        active.edit().putString(key, "renewed").apply()
        val reopened = EncryptedPrefs.recover(plain, encrypted, overwriteExisting = true) { plain.edit().clear().commit() }

        assertEquals("renewed", reopened.getString(key, null))
        assertFalse(plain.contains(key))
    }

    @Test
    fun `auth store secret updates and clears survive transient fallback recovery`() {
        val encrypted = InMemoryPrefs(
            mutableMapOf(
                "settings_secret_lastfm_session_key" to "old-lastfm",
                "settings_secret_spotify_spdc_token" to "old-spdc",
                "gemini_api_key" to "old-gemini",
                "google_account_sessions_v2" to """[{"accountId":"keep"}]""",
            ),
        )
        val plain = InMemoryPrefs(
            mutableMapOf(
                "settings_secret_lastfm_session_key" to "new-lastfm",
                "settings_secret_spotify_spdc_token" to "",
                "gemini_api_key" to "",
                "google_account_sessions_v2" to """[{"accountId":"degraded"}]""",
            ),
        )

        EncryptedPrefs.recover(
            plain,
            encrypted,
            overwriteExisting = false,
            overwriteKey = AuthStore::isOverwritableSecretKey,
        ) { plain.edit().clear().commit() }

        assertEquals("new-lastfm", encrypted.getString("settings_secret_lastfm_session_key", null))
        assertEquals("", encrypted.getString("settings_secret_spotify_spdc_token", null))
        assertEquals("", encrypted.getString("gemini_api_key", null))
        assertEquals("""[{"accountId":"keep"}]""", encrypted.getString("google_account_sessions_v2", null))
    }

    @Test
    fun `unreadable unrelated encrypted entries do not crash or fail per-key recovery`() {
        val key = "zarz_session_tidal-web"
        val plain = InMemoryPrefs(mutableMapOf(key to "renewed"))
        val encrypted = InMemoryPrefs(mutableMapOf(key to "expired", "corrupt" to "bad")).apply {
            throwOnGetAll = true
        }

        val active = EncryptedPrefs.recover(plain, encrypted, overwriteExisting = true) { plain.edit().clear().commit() }

        assertTrue(active === encrypted)
        assertEquals("renewed", encrypted.getString(key, null))
        assertFalse(plain.contains(key))
    }

    @Test
    fun `alarmPlan schedules early silent renewals before final reminder leads`() {
        val now = 1_000_000_000_000L
        val end24h = now + 24 * 60 * 60_000L

        val plan = LosslessReminderAlarms.alarmPlan(now, end24h)

        assertEquals(listOf(360, 180, 60, 30), plan.map { it.slot })
        assertEquals(listOf(false, false, true, true), plan.map { it.notifyOnFailure })
        assertEquals(end24h - 360 * 60_000L, plan[0].triggerAtMs)
        assertEquals(end24h - 180 * 60_000L, plan[1].triggerAtMs)
    }

    @Test
    fun `alarmPlan adds a silent midpoint renewal for short sessions under 3 hours`() {
        val now = 1_000_000_000_000L
        val end2h30m = now + 150 * 60_000L

        val plan = LosslessReminderAlarms.alarmPlan(now, end2h30m)

        assertEquals(listOf(120, 60, 30), plan.map { it.slot })
        assertEquals(listOf(false, true, true), plan.map { it.notifyOnFailure })
        assertEquals(now + 75 * 60_000L, plan[0].triggerAtMs)
    }

    @Test
    fun `shouldNotifyFailure suppresses early alarms and already-renewed sessions`() {
        val now = 1_000_000_000_000L
        val renewedEnd = now + 10 * 60 * 60_000L
        val expiringEnd = now + 45 * 60_000L

        assertFalse(LosslessReminderAlarms.shouldNotifyFailure(false, now, expiringEnd, 180, sessionLost = false))
        assertFalse(LosslessReminderAlarms.shouldNotifyFailure(true, now, renewedEnd, 60, sessionLost = false))
        assertTrue(LosslessReminderAlarms.shouldNotifyFailure(true, now, expiringEnd, 60, sessionLost = false))
    }

    @Test
    fun `only user-facing alarms notify when failed renewal loses the session`() {
        val now = 1_000_000_000_000L

        assertFalse(LosslessReminderAlarms.shouldNotifyFailure(false, now, null, 180, sessionLost = true))
        assertFalse(LosslessReminderAlarms.shouldNotifyFailure(true, now, null, 30, sessionLost = false))
        assertTrue(LosslessReminderAlarms.shouldNotifyFailure(true, now, null, 30, sessionLost = true))
    }

    @Test
    fun `only a future deadline uses the countdown message`() {
        val now = 1_000_000L
        assertEquals(R.string.lossless_renew_failed_body, LosslessReminderAlarms.failureBody(now, now + 1, null))
        assertEquals(R.string.lossless_verify_expired_notice, LosslessReminderAlarms.failureBody(now, now, null))
        assertEquals(R.string.lossless_verify_expired_notice, LosslessReminderAlarms.failureBody(now, null, VerificationLoss.Expired))
        assertEquals(R.string.lossless_verify_rejected_notice, LosslessReminderAlarms.failureBody(now, null, VerificationLoss.Rejected))
        assertEquals(R.string.lossless_verify_rejected_notice, LosslessReminderAlarms.failureBody(now, now + 60_000L, VerificationLoss.Rejected))
        assertEquals(R.string.lossless_verify_expired_notice, LosslessReminderAlarms.failureBody(now, now + 60_000L, VerificationLoss.Expired))
    }

    @Test
    fun `shouldRenewOnRestore triggers only when session is valid and within 6 hours of expiry`() {
        val now = 1_000_000_000_000L
        assertFalse(LosslessReminderAlarms.shouldRenewOnRestore(now, null))
        assertFalse(LosslessReminderAlarms.shouldRenewOnRestore(now, now - 1_000L))
        assertTrue(LosslessReminderAlarms.shouldRenewOnRestore(now, now + 2 * 60 * 60_000L))
        assertFalse(LosslessReminderAlarms.shouldRenewOnRestore(now, now + 12 * 60 * 60_000L))
    }

    private class InMemoryPrefs(private val map: MutableMap<String, Any?>) : SharedPreferences {
        var commitSucceeds = true
        var throwOnGetAll = false
        override fun getAll(): MutableMap<String, *> {
            if (throwOnGetAll) throw SecurityException("unreadable unrelated key")
            return HashMap(map)
        }
        override fun getString(key: String?, defValue: String?): String? = (map[key] as? String) ?: defValue
        override fun getStringSet(key: String?, defValues: MutableSet<String>?): MutableSet<String>? =
            @Suppress("UNCHECKED_CAST") ((map[key] as? Set<String>)?.toMutableSet() ?: defValues)
        override fun getInt(key: String?, defValue: Int): Int = (map[key] as? Int) ?: defValue
        override fun getLong(key: String?, defValue: Long): Long = (map[key] as? Long) ?: defValue
        override fun getFloat(key: String?, defValue: Float): Float = (map[key] as? Float) ?: defValue
        override fun getBoolean(key: String?, defValue: Boolean): Boolean = (map[key] as? Boolean) ?: defValue
        override fun contains(key: String?): Boolean = map.containsKey(key)
        override fun edit(): SharedPreferences.Editor = Editor(map, commitSucceeds)
        override fun registerOnSharedPreferenceChangeListener(listener: SharedPreferences.OnSharedPreferenceChangeListener?) = Unit
        override fun unregisterOnSharedPreferenceChangeListener(listener: SharedPreferences.OnSharedPreferenceChangeListener?) = Unit

        private class Editor(private val target: MutableMap<String, Any?>, private val commitSucceeds: Boolean) : SharedPreferences.Editor {
            private val pending = LinkedHashMap<String, Any?>()
            private var clear = false
            override fun putString(key: String?, value: String?) = apply { if (key != null) pending[key] = value }
            override fun putStringSet(key: String?, values: MutableSet<String>?) = apply { if (key != null) pending[key] = values?.toSet() }
            override fun putInt(key: String?, value: Int) = apply { if (key != null) pending[key] = value }
            override fun putLong(key: String?, value: Long) = apply { if (key != null) pending[key] = value }
            override fun putFloat(key: String?, value: Float) = apply { if (key != null) pending[key] = value }
            override fun putBoolean(key: String?, value: Boolean) = apply { if (key != null) pending[key] = value }
            override fun remove(key: String?) = apply { if (key != null) pending[key] = null }
            override fun clear() = apply { clear = true }
            override fun commit(): Boolean {
                if (!commitSucceeds) return false
                if (clear) target.clear()
                pending.forEach { (k, v) -> if (v == null) target.remove(k) else target[k] = v }
                return true
            }
            override fun apply() { commit() }
        }
    }
}
