package com.music.laya.data.settings

import com.russhwolf.settings.MapSettings
import com.russhwolf.settings.Settings
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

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
    fun keepAutoplayInRepeatOneDefaultsOffAndRoundTrips() {
        val store = MapSettings()
        AppSettings.init(store, AppSettingsHost())
        assertFalse(AppSettings.keepAutoplayInRepeatOne.value)

        AppSettings.setKeepAutoplayInRepeatOne(true)
        assertTrue(store.getBoolean("keep_autoplay_in_repeat_one", false))

        AppSettings.init(MapSettings(), AppSettingsHost())
        assertFalse(AppSettings.keepAutoplayInRepeatOne.value)
        AppSettings.init(store, AppSettingsHost())
        assertTrue(AppSettings.keepAutoplayInRepeatOne.value)

        AppSettings.setKeepAutoplayInRepeatOne(false)
        assertFalse(store.getBoolean("keep_autoplay_in_repeat_one", true))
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

    @Test
    fun unreadableTranslationKeyIsNotWipedWhenAnotherKeyIsSaved() {
        val store = MapSettings()
        val keychain = mutableMapOf("microsoft_translator_key" to "ms-key")
        var locked = true
        val host = object : AppSettingsHost() {
            override val managesTranslationSecrets: Boolean = true
            override fun readTranslationSecret(key: String): Result<String?> =
                if (locked) Result.failure(IllegalStateException("locked")) else Result.success(keychain[key])
            override fun saveTranslationSecret(key: String, value: String?): Boolean {
                if (value == null) keychain.remove(key) else keychain[key] = value
                return true
            }
        }

        AppSettings.init(store, host)
        locked = false
        assertTrue(AppSettings.setMicrosoftTranslator(AppSettings.microsoftTranslatorKey.value, "westeurope", keyEdited = false))
        assertTrue(AppSettings.setGemini("new-gemini", ""))
        assertEquals("ms-key", keychain["microsoft_translator_key"])
        assertEquals("new-gemini", keychain["gemini_api_key"])

        AppSettings.init(store, host)
        assertEquals("ms-key", AppSettings.microsoftTranslatorKey.value)
        assertEquals("westeurope", AppSettings.microsoftTranslatorRegion.value)
        assertEquals("new-gemini", AppSettings.geminiApiKey.value)
    }

    @Test
    fun explicitlyClearingAnUnreadableTranslationKeyDeletesIt() {
        val store = MapSettings()
        val keychain = mutableMapOf("claude_api_key" to "old-claude")
        var locked = true
        val host = object : AppSettingsHost() {
            override val managesTranslationSecrets: Boolean = true
            override fun readTranslationSecret(key: String): Result<String?> =
                if (locked) Result.failure(IllegalStateException("locked")) else Result.success(keychain[key])
            override fun saveTranslationSecret(key: String, value: String?): Boolean {
                if (value == null) keychain.remove(key) else keychain[key] = value
                return true
            }
        }

        AppSettings.init(store, host)
        locked = false
        assertTrue(AppSettings.setClaude("", "", keyEdited = true))

        AppSettings.init(store, host)
        assertEquals("", AppSettings.claudeApiKey.value)
        assertNull(keychain["claude_api_key"])
    }

    @Test
    fun failedTranslationKeySaveReportsFailureAndLeavesNoUncommittedKeyForReload() {
        // Like SharedPreferences: a failed commit still changes the in-memory cache that reads see.
        val disk = mutableMapOf("claude_api_key" to "old-claude")
        val cache = disk.toMutableMap()
        var writable = true
        val host = object : AppSettingsHost() {
            override val managesTranslationSecrets: Boolean = true
            override fun readTranslationSecret(key: String): Result<String?> = Result.success(cache[key])
            override fun saveTranslationSecret(key: String, value: String?): Boolean {
                if (value == null) cache.remove(key) else cache[key] = value
                if (!writable) return false
                disk.clear()
                disk.putAll(cache)
                return true
            }
        }

        AppSettings.init(MapSettings(), host)
        writable = false
        assertFalse(AppSettings.setClaude("new-claude", "claude-x"))
        assertEquals("old-claude", AppSettings.claudeApiKey.value)
        assertFalse(AppSettings.setClaude("", ""))
        assertEquals("old-claude", AppSettings.claudeApiKey.value)

        AppSettings.reload()
        assertEquals("old-claude", AppSettings.claudeApiKey.value)
        assertEquals("old-claude", disk["claude_api_key"])
    }

    @Test
    fun unverifiedTranslationKeyWriteIsRolledBackAndKeepsTheModel() {
        val store = MapSettings()
        val keychain = mutableMapOf("gemini_api_key" to "old-gemini")
        val host = object : AppSettingsHost() {
            override val managesTranslationSecrets: Boolean = true
            override fun readTranslationSecret(key: String): Result<String?> = Result.success(keychain[key])
            override fun saveTranslationSecret(key: String, value: String?): Boolean {
                // Reports success but stores something else for the new key.
                when (value) {
                    null -> keychain.remove(key)
                    "new-gemini" -> keychain[key] = "garbled"
                    else -> keychain[key] = value
                }
                return true
            }
        }

        AppSettings.init(store, host)
        val model = AppSettings.geminiModel.value
        assertFalse(AppSettings.setGemini("new-gemini", "other-model"))
        assertEquals("old-gemini", keychain["gemini_api_key"])
        assertEquals("old-gemini", AppSettings.geminiApiKey.value)
        assertEquals(model, AppSettings.geminiModel.value)

        AppSettings.init(store, host)
        assertEquals(model, AppSettings.geminiModel.value)
    }

    @Test
    fun modelOnlyChangeDoesNotRewriteTheStoredKey() {
        val keychain = mutableMapOf("gemini_api_key" to "old-gemini")
        val writes = mutableListOf<String?>()
        val host = object : AppSettingsHost() {
            override val managesTranslationSecrets: Boolean = true
            override fun readTranslationSecret(key: String): Result<String?> = Result.success(keychain[key])
            override fun saveTranslationSecret(key: String, value: String?): Boolean {
                writes += value
                return false
            }
        }

        AppSettings.init(MapSettings(), host)
        assertTrue(AppSettings.setGemini("old-gemini", "other-model", keyEdited = false))
        assertEquals("other-model", AppSettings.geminiModel.value)
        assertEquals(emptyList(), writes)
    }

    @Test
    fun clearingAnAccountTokenKeepsItWhenTheLegacyCopyCannotBeRemovedDurably() {
        val disk = MapSettings()
        disk.putString("listenbrainz_token", "old-token")
        val secure = mutableMapOf<String, String>()
        val host = object : AppSettingsHost() {
            override val managesAccountSecrets: Boolean = true
            override fun accountSecret(key: String): String? = secure[key]
            override fun setAccountSecret(key: String, value: String): Boolean {
                if (value.isEmpty()) secure.remove(key) else secure[key] = value
                return true
            }
            override fun removePreferenceDurably(settings: Settings, key: String): Boolean = false
        }

        // The durable removal failed during migration, so the plain token is still on disk.
        AppSettings.init(LosesAsyncRemovals(disk), host)
        AppSettings.setListenBrainzToken("")
        assertEquals("old-token", AppSettings.listenBrainzToken.value)
        assertEquals("old-token", secure["listenbrainz_token"])

        AppSettings.init(LosesAsyncRemovals(disk), host)
        assertEquals("old-token", AppSettings.listenBrainzToken.value)
    }

    @Test
    fun clearedAccountTokenIsNotRestoredWhenAnAsyncRemovalIsLost() {
        val disk = MapSettings()
        disk.putString("lastfm_session_key", "old-token")
        val secure = mutableMapOf<String, String>()
        var canRemove = false
        val host = object : AppSettingsHost() {
            override val managesAccountSecrets: Boolean = true
            override fun accountSecret(key: String): String? = secure[key]
            override fun setAccountSecret(key: String, value: String): Boolean {
                if (value.isEmpty()) secure.remove(key) else secure[key] = value
                return true
            }
            override fun removePreferenceDurably(settings: Settings, key: String): Boolean {
                if (!canRemove) return false
                disk.remove(key)
                return true
            }
        }

        val memory = LosesAsyncRemovals(disk)
        AppSettings.init(memory, host)
        assertEquals("old-token", AppSettings.lastfmSessionKey.value)
        memory.remove("lastfm_session_key")
        canRemove = true
        AppSettings.setLastfmSessionKey("")

        // The process dies before any asynchronous removal reaches disk.
        AppSettings.init(LosesAsyncRemovals(disk), host)
        assertEquals("", AppSettings.lastfmSessionKey.value)
        assertNull(secure["lastfm_session_key"])
    }

    @Test
    fun replacementAccountTokenSurvivesRestartAfterAnAsyncRemovalWasLost() {
        val key = "listenbrainz_token"
        val disk = MapSettings().apply { putString(key, "account-a") }
        var secure: String? = null
        var canRemove = false
        val host = object : AppSettingsHost() {
            override val managesAccountSecrets: Boolean = true
            override fun accountSecret(key: String): String? = secure.takeIf { key == "listenbrainz_token" }
            override fun setAccountSecret(key: String, value: String): Boolean {
                if (key != "listenbrainz_token") return false
                secure = value
                return true
            }
            override fun removePreferenceDurably(settings: Settings, key: String): Boolean {
                if (!canRemove) return false
                disk.remove(key)
                return true
            }
        }
        val memory = LosesAsyncRemovals(disk)
        AppSettings.init(memory, host)
        assertEquals("account-a", secure)
        memory.remove(key)
        canRemove = true

        AppSettings.setListenBrainzToken("account-b")
        AppSettings.init(LosesAsyncRemovals(disk), host)

        assertEquals("account-b", AppSettings.listenBrainzToken.value)
        assertEquals("account-b", secure)
        assertNull(disk.getStringOrNull(key))
    }

    @Test
    fun failedDiscordClearKeepsTheStoredSignIn() {
        val host = object : AppSettingsHost() {
            override fun saveDiscordToken(value: String?): Boolean =
                if (value == null) false else super.saveDiscordToken(value)
        }
        AppSettings.init(MapSettings(), host)
        AppSettings.setDiscordToken("live-discord-token")
        val signIn = AppSettings.discordSignIn.value

        AppSettings.setDiscordToken("")

        assertEquals("live-discord-token", host.discordToken)
        assertEquals("live-discord-token", AppSettings.discordToken.value)
        assertSame(signIn, AppSettings.discordSignIn.value)
    }

    @Test
    fun listenBrainzChangeMadeOnDowngradeReplacesTheEncryptedTokenAfterReupgrade() {
        val key = "listenbrainz_token"
        val disk = MapSettings()
        var secure = "account-a"
        var writable = false
        val host = object : AppSettingsHost() {
            override val managesAccountSecrets: Boolean = true
            override fun accountSecret(key: String): String? = secure.takeIf { key == "listenbrainz_token" }
            override fun setAccountSecret(key: String, value: String): Boolean {
                if (!writable || key != "listenbrainz_token") return false
                secure = value
                return true
            }
            override fun removePreferenceDurably(settings: Settings, key: String): Boolean {
                disk.remove(key)
                return true
            }
        }
        disk.putString(key, "account-b")
        AppSettings.init(LosesAsyncRemovals(disk), host)
        assertEquals("account-b", disk.getStringOrNull(key))
        assertEquals("account-b", AppSettings.listenBrainzToken.value)

        // Retrying the save while secure storage is still unwritable must keep legacy B intact.
        AppSettings.setListenBrainzToken("account-b")
        assertEquals("account-b", disk.getStringOrNull(key))
        assertEquals("account-b", AppSettings.listenBrainzToken.value)

        writable = true
        AppSettings.init(LosesAsyncRemovals(disk), host)

        assertEquals("account-b", secure)
        assertEquals("account-b", AppSettings.listenBrainzToken.value)
        assertNull(disk.getStringOrNull(key))
    }

    @Test
    fun failedSecureClearKeepsAccountFlowOnStoredToken() {
        val disk = MapSettings()
        val secure = mutableMapOf("listenbrainz_token" to "live-token")
        val host = object : AppSettingsHost() {
            override val managesAccountSecrets: Boolean = true
            override fun accountSecret(key: String): String? = secure[key]
            override fun setAccountSecret(key: String, value: String): Boolean = false
            override fun removePreferenceDurably(settings: Settings, key: String): Boolean {
                disk.remove(key)
                return true
            }
        }

        AppSettings.init(disk, host)
        assertEquals("live-token", AppSettings.listenBrainzToken.value)
        AppSettings.setListenBrainzToken("")
        assertEquals("live-token", AppSettings.listenBrainzToken.value)
    }

    @Test
    fun clearedTranslationKeyRemovesLegacyCopyDurablySoItCannotReturnOnRestart() {
        val disk = MapSettings()
        disk.putString("gemini_api_key", "legacy-gemini")
        val secure = mutableMapOf<String, String>()
        val host = object : AppSettingsHost() {
            override val managesTranslationSecrets: Boolean = true
            override fun readTranslationSecret(key: String): Result<String?> = Result.success(secure[key])
            override fun saveTranslationSecret(key: String, value: String?): Boolean {
                if (value == null) secure.remove(key) else secure[key] = value
                return true
            }
            override fun removePreferenceDurably(settings: Settings, key: String): Boolean {
                disk.remove(key)
                return true
            }
        }

        AppSettings.init(LosesAsyncRemovals(disk), host)
        assertEquals("legacy-gemini", AppSettings.geminiApiKey.value)
        assertTrue(AppSettings.setGemini("", AppSettings.geminiModel.value, keyEdited = true))

        // Simulate crash before any async apply() flushes.
        AppSettings.init(LosesAsyncRemovals(disk), host)
        assertEquals("", AppSettings.geminiApiKey.value)
        assertNull(secure["gemini_api_key"])
    }

    @Test
    fun migrationKeepsReadableSecureKeyWhenRewriteFails() {
        val store = MapSettings()
        store.putString("gemini_api_key", "legacy-gemini")
        val host = object : AppSettingsHost() {
            override val managesTranslationSecrets: Boolean = true
            override fun readTranslationSecret(key: String): Result<String?> =
                Result.success(if (key == "gemini_api_key") "secure-gemini" else null)
            override fun saveTranslationSecret(key: String, value: String?): Boolean = false
        }

        AppSettings.init(store, host)
        assertEquals("secure-gemini", AppSettings.geminiApiKey.value)
    }

    /** SharedPreferences `apply()`: a removal is visible in memory at once but reaches [disk] only later, if ever. */
    private class LosesAsyncRemovals(private val disk: MapSettings) : Settings by disk {
        private val removed = mutableSetOf<String>()
        override fun remove(key: String) { removed += key }
        override fun hasKey(key: String): Boolean = key !in removed && disk.hasKey(key)
        override fun getString(key: String, defaultValue: String): String =
            if (key in removed) defaultValue else disk.getString(key, defaultValue)
        override fun getStringOrNull(key: String): String? = if (key in removed) null else disk.getStringOrNull(key)
        override fun putString(key: String, value: String) {
            removed -= key
            disk.putString(key, value)
        }
    }
}
