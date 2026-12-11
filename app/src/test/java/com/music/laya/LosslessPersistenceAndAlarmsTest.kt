package com.music.laya

import android.content.SharedPreferences
import com.music.laya.auth.EncryptedPrefs
import com.music.laya.data.sources.LosslessReminderAlarms
import com.music.laya.data.sources.SourceConfig
import com.music.laya.data.sources.SourceKind
import com.music.laya.data.sources.SourceRegistry
import com.music.laya.data.sources.SourcesHost
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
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
    fun `transient fallback merge preserves existing encrypted addons and sessions`() {
        val encrypted = InMemoryPrefs(
            mutableMapOf(
                "sources" to """[{"id":"custom-addon","kind":"ADDON","baseUrl":"https://addon.example"}]""",
                "zarz_session_tidal-web" to """{"session_id":"real-session"}""",
            ),
        )
        val plain = InMemoryPrefs(
            mutableMapOf(
                "sources" to """[{"id":"default-only","kind":"YOUTUBE"}]""",
                "zarz_session_tidal-web" to """{"session_id":""}""",
                "new_key_only_in_plain" to "kept",
            ),
        )

        val result = EncryptedPrefs.mergePlainEntries(plain, encrypted, overwriteExisting = false)

        assertTrue(result.committed)
        assertEquals(0, result.unmatched)
        assertEquals(1, result.copied)
        assertTrue(encrypted.getString("sources", null)!!.contains("custom-addon"))
        assertTrue(encrypted.getString("zarz_session_tidal-web", null)!!.contains("real-session"))
        assertEquals("kept", encrypted.getString("new_key_only_in_plain", null))
    }

    @Test
    fun `recreated encrypted store accepts all entries from plain fallback`() {
        val encrypted = InMemoryPrefs(mutableMapOf())
        val plain = InMemoryPrefs(mutableMapOf("sources" to "saved-from-plain", "flag" to true))

        val result = EncryptedPrefs.mergePlainEntries(plain, encrypted, overwriteExisting = true)

        assertTrue(result.committed)
        assertEquals(0, result.unmatched)
        assertEquals(2, result.copied)
        assertEquals("saved-from-plain", encrypted.getString("sources", null))
        assertTrue(encrypted.getBoolean("flag", false))
    }

    @Test
    fun `SourceRegistry init does not persist seeded defaults on transient fallback`() {
        val fakeHost = object : SourcesHost {
            override var storedSources: String? = null
            override var jioSaavnOptInDone: Boolean = false
            override var sourceOrderUnified: Boolean = false
            override val persistInitialSeed: Boolean = false
        }

        SourceRegistry.init(fakeHost)

        assertNull("must not overwrite fallback prefs with defaults", fakeHost.storedSources)
        assertFalse(fakeHost.jioSaavnOptInDone)
        assertFalse(fakeHost.sourceOrderUnified)
        assertTrue(SourceRegistry.configs.value.any { it.kind == SourceKind.YOUTUBE })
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

        assertFalse(LosslessReminderAlarms.shouldNotifyFailure(notifyOnFailure = false, now, expiringEnd, 180))
        assertFalse(LosslessReminderAlarms.shouldNotifyFailure(notifyOnFailure = true, now, renewedEnd, 60))
        assertFalse(LosslessReminderAlarms.shouldNotifyFailure(notifyOnFailure = true, now, null, 60))
        assertTrue(LosslessReminderAlarms.shouldNotifyFailure(notifyOnFailure = true, now, expiringEnd, 60))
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
        override fun getAll(): MutableMap<String, *> = HashMap(map)
        override fun getString(key: String?, defValue: String?): String? = (map[key] as? String) ?: defValue
        override fun getStringSet(key: String?, defValues: MutableSet<String>?): MutableSet<String>? =
            @Suppress("UNCHECKED_CAST") ((map[key] as? Set<String>)?.toMutableSet() ?: defValues)
        override fun getInt(key: String?, defValue: Int): Int = (map[key] as? Int) ?: defValue
        override fun getLong(key: String?, defValue: Long): Long = (map[key] as? Long) ?: defValue
        override fun getFloat(key: String?, defValue: Float): Float = (map[key] as? Float) ?: defValue
        override fun getBoolean(key: String?, defValue: Boolean): Boolean = (map[key] as? Boolean) ?: defValue
        override fun contains(key: String?): Boolean = map.containsKey(key)
        override fun edit(): SharedPreferences.Editor = Editor(map)
        override fun registerOnSharedPreferenceChangeListener(listener: SharedPreferences.OnSharedPreferenceChangeListener?) = Unit
        override fun unregisterOnSharedPreferenceChangeListener(listener: SharedPreferences.OnSharedPreferenceChangeListener?) = Unit

        private class Editor(private val target: MutableMap<String, Any?>) : SharedPreferences.Editor {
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
                if (clear) target.clear()
                pending.forEach { (k, v) -> if (v == null) target.remove(k) else target[k] = v }
                return true
            }
            override fun apply() { commit() }
        }
    }
}
