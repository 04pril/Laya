package com.music.laya.data.settings

import com.russhwolf.settings.MapSettings
import kotlin.test.Test
import kotlin.test.assertEquals

class AppSettingsTest {
    /** Keys are hard-coded: they are what Android's `laya_settings` file already holds, so a rename must fail here. */
    @Test
    fun valuesRoundTripUnderTheLegacyKeys() {
        val store = MapSettings()
        AppSettings.init(store, AppSettingsHost())
        AppSettings.setThemeMode(ThemeMode.LIGHT)
        AppSettings.setCrossfadeSeconds(7)
        AppSettings.setWebDavUrl("http://nas/ ")
        assertEquals("LIGHT", store.getString("theme_mode", ""))
        assertEquals(7, store.getInt("crossfade_seconds", -1))
        assertEquals("http://nas", store.getString("webdav_url", ""))

        AppSettings.init(store, AppSettingsHost())
        assertEquals(ThemeMode.LIGHT, AppSettings.themeMode.value)
        assertEquals(7, AppSettings.crossfadeSeconds.value)
        assertEquals("http://nas", AppSettings.webdavUrl.value)
    }

    @Test
    fun failedSecretMigrationKeepsLegacyPreferenceUntilWriteSucceeds() {
        val store = MapSettings()
        store.putString("gemini_api_key", "legacy-gemini")
        store.putString("lastfm_session_key", "legacy-lastfm")

        val failingHost = object : AppSettingsHost() {
            private var inMemoryGemini: String? = null
            private val inMemoryAccount = mutableMapOf<String, String>()
            override val managesTranslationSecrets: Boolean = true
            override var geminiApiKey: String?
                get() = inMemoryGemini
                set(value) { inMemoryGemini = value }
            override fun saveTranslationSecret(key: String, value: String?): Boolean {
                // Simulate an async/failed disk commit whose in-memory read-back still looks populated.
                if (key == "gemini_api_key") inMemoryGemini = value
                return false
            }
            override val managesAccountSecrets: Boolean = true
            override fun accountSecret(key: String): String? = inMemoryAccount[key]
            override fun setAccountSecret(key: String, value: String): Boolean {
                inMemoryAccount[key] = value
                return false
            }
        }

        AppSettings.init(store, failingHost)
        assertEquals("legacy-gemini", AppSettings.geminiApiKey.value)
        assertEquals("legacy-lastfm", AppSettings.lastfmSessionKey.value)
        assertEquals("legacy-gemini", store.getString("gemini_api_key", ""))
        assertEquals("legacy-lastfm", store.getString("lastfm_session_key", ""))

        // Reloading the same process while disk writes still fail must not mistake
        // the in-memory copy for a durable migration and delete the legacy keys.
        AppSettings.init(store, failingHost)
        assertEquals("legacy-gemini", AppSettings.geminiApiKey.value)
        assertEquals("legacy-lastfm", AppSettings.lastfmSessionKey.value)
        assertEquals("legacy-gemini", store.getString("gemini_api_key", ""))
        assertEquals("legacy-lastfm", store.getString("lastfm_session_key", ""))

        val persisted = mutableMapOf<String, String>()
        val workingHost = object : AppSettingsHost() {
            override val managesTranslationSecrets: Boolean = true
            override var geminiApiKey: String?
                get() = persisted["gemini"]
                set(value) {
                    if (value == null) persisted.remove("gemini") else persisted["gemini"] = value
                }
            override fun saveTranslationSecret(key: String, value: String?): Boolean {
                if (key != "gemini_api_key") return false
                if (value == null) persisted.remove("gemini") else persisted["gemini"] = value
                return true
            }
            override val managesAccountSecrets: Boolean = true
            override fun accountSecret(key: String): String? = persisted[key]
            override fun setAccountSecret(key: String, value: String): Boolean {
                persisted[key] = value
                return true
            }
        }

        AppSettings.init(store, workingHost)
        assertEquals("legacy-gemini", AppSettings.geminiApiKey.value)
        assertEquals("legacy-lastfm", AppSettings.lastfmSessionKey.value)
        assertEquals("", store.getString("gemini_api_key", ""))
        assertEquals("", store.getString("lastfm_session_key", ""))
        assertEquals("legacy-gemini", persisted["gemini"])
        assertEquals("legacy-lastfm", persisted["lastfm_session_key"])
    }
}
