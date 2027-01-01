package com.music.laya.auth

import android.content.Context
import android.content.SharedPreferences

/**
 * Encrypted-at-rest storage for credentials.
 *
 * Two live here: the YouTube Music session cookie, and — if the user turns on
 * the Discord integration — that account's own bearer token. Neither is a
 * password: the Google one is typed into accounts.google.com inside a WebView,
 * and the Discord one is read out of a completed login session. But both grant
 * full access to their account, so they don't go in the plain prefs the
 * scrobbler tokens use.
 *
 * A restored file whose keyset this device can't unwrap is recreated, and a
 * Keystore that can't be used at all degrades to plain prefs rather than
 * crashing on launch; see [EncryptedPrefs]. Kept out of backups for the first
 * reason, in backup_rules.xml and data_extraction_rules.xml.
 */
class AuthStore(context: Context) {

    private val prefs: SharedPreferences = EncryptedPrefs.open(
        context,
        STORE_NAME,
        "laya_auth_plain",
        preferPlainOnRecovery = false,
        overwriteKey = ::isOverwritableSecretKey,
    )

    var cookie: String?
        get() = prefs.getString(KEY_COOKIE, null)
        set(value) = prefs.edit().putString(KEY_COOKIE, value).apply()

    /**
     * The durable account registry. Credentials remain in this encrypted store;
     * the old single-cookie entry is migrated lazily so an update never logs a
     * listener out.
     */
    var sessions: List<GoogleAccountSession>
        get() {
            val saved = sessionsFromJson(prefs.getString(KEY_SESSIONS, null))
            if (saved.isNotEmpty()) return saved
            val legacy = cookie ?: return emptyList()
            val profile = YouTubeProfile(
                profileId = profileId(channelPageId, channelDataSyncId, channelName ?: "Personal"),
                name = channelName ?: "Personal",
                pageId = channelPageId,
                dataSyncId = channelDataSyncId,
                authUser = channelAuthUser,
                isBrandAccount = channelPageId != null,
            )
            return listOf(GoogleAccountSession(
                accountId = sessionId(legacy, channelDataSyncId), cookie = legacy,
                profiles = listOf(profile), activeProfileId = profile.profileId,
            )).also { replaceSessions(it) }
        }
        set(value) = replaceSessions(value)

    var activeAccountId: String?
        get() = prefs.getString(KEY_ACTIVE_ACCOUNT, null)
        set(value) = prefs.edit().putString(KEY_ACTIVE_ACCOUNT, value).apply()

    var activeProfileId: String?
        get() = prefs.getString(KEY_ACTIVE_PROFILE, null)
        set(value) = prefs.edit().putString(KEY_ACTIVE_PROFILE, value).apply()

    val activeSession: GoogleAccountSession?
        get() = sessions.firstOrNull { it.accountId == activeAccountId }
            ?: sessions.firstOrNull()

    fun replaceSessions(value: List<GoogleAccountSession>) {
        prefs.edit().putString(KEY_SESSIONS, value.toJson()).apply()
    }

    fun upsertSession(session: GoogleAccountSession, activate: Boolean = true) {
        val existing = sessions
        val index = existing.indexOfFirst { it.accountId == session.accountId }
        val next = if (index >= 0) {
            existing.toMutableList().also { it[index] = session }
        } else {
            existing + session
        }
        replaceSessions(next)
        if (activate) select(session.accountId, session.activeProfileId)
    }

    fun select(accountId: String, profileId: String?) {
        activeAccountId = accountId
        activeProfileId = profileId
    }

    fun removeAccount(accountId: String): GoogleAccountSession? {
        val remaining = sessions.filterNot { it.accountId == accountId }
        replaceSessions(remaining)
        val fallback = remaining.firstOrNull()
        select(fallback?.accountId.orEmpty(), fallback?.activeProfileId)
        prefs.edit().putString(KEY_COOKIE, fallback?.cookie).apply()
        BrowserSession.clearGoogleCookies()
        return fallback
    }

    val isSignedIn: Boolean
        get() = activeSession?.cookie?.let { hasApiSid(it) } == true

    /** The Discord account's bearer token. See DiscordRPC for why a user token. */
    private fun getSingleSecret(key: String): String? =
        prefs.getString(key, null)?.takeIf { it.isNotEmpty() }

    private fun setSingleSecret(key: String, value: String?): Boolean {
        val normalized = value?.takeIf { it.isNotEmpty() }
        val previous = runCatching { prefs.getString(key, null) }
        val committed = runCatching {
            val editor = if (normalized == null && EncryptedPrefs.isTransientFallback(STORE_NAME)) {
                // Keep an empty tombstone in plain fallback so Keystore recovery overwrites any older encrypted token.
                prefs.edit().putString(key, "")
            } else {
                prefs.edit().putString(key, normalized)
            }
            editor.commit()
        }.getOrDefault(false)
        if (committed) return true
        // A failed commit still lands in the in-memory cache, where a later read in this process would see it.
        if (previous.isSuccess) {
            runCatching { prefs.edit().putString(key, previous.getOrNull()).apply() }
        }
        return false
    }

    var discordToken: String?
        get() = getSingleSecret(KEY_DISCORD_TOKEN)
        set(value) { saveDiscordToken(value) }

    fun saveDiscordToken(value: String?): Boolean = setSingleSecret(KEY_DISCORD_TOKEN, value)

    /**
     * The WebDAV server password. Encrypted like every other credential here:
     * a backup export carries the server URL and username in plain prefs, but
     * never this.
     */
    var webdavPassword: String?
        get() = getSingleSecret(KEY_WEBDAV_PASSWORD)
        set(value) { setSingleSecret(KEY_WEBDAV_PASSWORD, value) }

    /**
     * The SMB share password. Encrypted like every other credential here:
     * exports carry the server, share and username in plain prefs, but never
     * this.
     */
    var smbPassword: String?
        get() = getSingleSecret(KEY_SMB_PASSWORD)
        set(value) { setSingleSecret(KEY_SMB_PASSWORD, value) }

    var microsoftTranslatorKey: String?
        get() = getSingleSecret(KEY_MICROSOFT_TRANSLATOR_KEY)
        set(value) { setSingleSecret(KEY_MICROSOFT_TRANSLATOR_KEY, value) }

    var geminiApiKey: String?
        get() = getSingleSecret(KEY_GEMINI_API_KEY)
        set(value) { setSingleSecret(KEY_GEMINI_API_KEY, value) }

    var claudeApiKey: String?
        get() = getSingleSecret(KEY_CLAUDE_API_KEY)
        set(value) { setSingleSecret(KEY_CLAUDE_API_KEY, value) }

    fun saveTranslationSecret(key: String, value: String?): Boolean = when (key) {
        KEY_MICROSOFT_TRANSLATOR_KEY, KEY_GEMINI_API_KEY, KEY_CLAUDE_API_KEY -> setSingleSecret(key, value)
        else -> false
    }

    /**
     * A failure when the encrypted store is in a transient fallback and the plain copy has
     * no entry for [key]: the encrypted key, if any, is out of reach rather than absent.
     */
    fun readTranslationSecret(key: String): Result<String?> = when {
        key != KEY_MICROSOFT_TRANSLATOR_KEY && key != KEY_GEMINI_API_KEY && key != KEY_CLAUDE_API_KEY ->
            Result.success(null)
        EncryptedPrefs.isTransientFallback(STORE_NAME) && !runCatching { prefs.contains(key) }.getOrDefault(false) ->
            Result.failure(IllegalStateException("encrypted store unavailable"))
        else -> runCatching { getSingleSecret(key) }
    }

    /**
     * Scrobbler and lyrics account tokens that used to sit in the backed-up
     * `laya_settings` file, kept here by their old preference key under a
     * prefix so they can never collide with a key above.
     */
    fun accountSecret(key: String): String? = getSingleSecret(ACCOUNT_SECRET_PREFIX + key)

    fun setAccountSecret(key: String, value: String): Boolean = setSingleSecret(ACCOUNT_SECRET_PREFIX + key, value)

    /**
     * The channel the listener chose to act as, if they chose one.
     *
     * Stored beside the cookie rather than in the plain settings because it is
     * only meaningful with that cookie and must not outlive it: a `dataSyncId`
     * from one login, replayed under another, is answered with 401 on every
     * request. [signOut] and [onNewSession] both clear it for that reason.
     *
     * A null [channelPageId] with a [channelDataSyncId] set is a real state,
     * not an absent one — it is the account's own channel, deliberately chosen
     * over a brand channel the web player would otherwise default to.
     */
    val channelPageId: String? get() = prefs.getString(KEY_CHANNEL_PAGE_ID, null)
    val channelDataSyncId: String? get() = prefs.getString(KEY_CHANNEL_DATASYNC_ID, null)

    /** The chosen channel's display name, for the settings row. */
    val channelName: String? get() = prefs.getString(KEY_CHANNEL_NAME, null)

    /** Which Google account in the jar it belongs to; null means "as the shell says". */
    val channelAuthUser: String? get() = prefs.getString(KEY_CHANNEL_AUTH_USER, null)

    fun selectChannel(
        pageId: String?,
        dataSyncId: String?,
        name: String?,
        authUser: String? = null,
    ) = prefs.edit()
        .putString(KEY_CHANNEL_PAGE_ID, pageId)
        .putString(KEY_CHANNEL_DATASYNC_ID, dataSyncId)
        .putString(KEY_CHANNEL_NAME, name)
        .putString(KEY_CHANNEL_AUTH_USER, authUser)
        .apply()

    /**
     * The chosen channel's name, once something knows it.
     *
     * Separate from [selectChannel] because the two are learned at different
     * times: a channel picked in the in-app browser is identified by ids the
     * moment it is picked, and named only after the next account fetch comes
     * back to say what it is called.
     */
    fun setChannelName(name: String?) =
        prefs.edit().putString(KEY_CHANNEL_NAME, name).apply()

    /** Back to whichever channel YouTube Music serves by default. */
    fun clearChannel() = prefs.edit()
        .remove(KEY_CHANNEL_PAGE_ID)
        .remove(KEY_CHANNEL_DATASYNC_ID)
        .remove(KEY_CHANNEL_NAME)
        .remove(KEY_CHANNEL_AUTH_USER)
        .apply()

    /**
     * A fresh login lands here. The cookie is new, so any channel chosen under
     * the old one names an identity this session cannot act as.
     */
    fun onNewSession(cookie: String) {
        this.cookie = cookie
        clearChannel()
    }

    /**
     * Signs out of YouTube Music only — the Discord login is a separate account.
     */
    fun signOut() {
        prefs.edit().remove(KEY_COOKIE).remove(KEY_SESSIONS)
            .remove(KEY_ACTIVE_ACCOUNT).remove(KEY_ACTIVE_PROFILE).apply()
        clearChannel()
        // The in-app browser keeps its own copy of the Google login, and a
        // sign-out that leaves it in place is not one: the next sign-in is
        // waved straight through as the account just signed out of, with no
        // opportunity to choose another. See [BrowserSession].
        BrowserSession.clearGoogleCookies()
    }

    companion object {
        /**
         * Whether a cookie header carries a secret Innertube requests can be
         * signed with.
         *
         * Matched on the cookie *name*, which reads as pedantry and is not. The
         * test used to be `cookie.contains("SAPISID")`, and `__Secure-3PAPISID`
         * contains "SAPISID" — so a jar holding only the `__Secure-` forms, which
         * is what a partitioned-cookie login produces, passed a check for a
         * cookie it did not have. The app then declared itself signed in and made
         * every request unsigned, which Google answers as a stranger. Library
         * reads degraded quietly and history was never written at all.
         */
        fun hasApiSid(cookieHeader: String): Boolean =
            cookieHeader.split(';').any { entry ->
                val name = entry.substringBefore('=').trim()
                val value = entry.substringAfter('=', "").trim()
                name in API_SID_NAMES && value.isNotEmpty()
            }

        private val API_SID_NAMES =
            setOf("SAPISID", "__Secure-3PAPISID", "__Secure-1PAPISID")

        private const val STORE_NAME = "laya_auth"
        private const val KEY_COOKIE = "cookie"
        private const val KEY_SESSIONS = "google_account_sessions_v2"
        private const val KEY_ACTIVE_ACCOUNT = "active_google_account_id_v2"
        private const val KEY_ACTIVE_PROFILE = "active_youtube_profile_id_v2"
        private const val KEY_CHANNEL_PAGE_ID = "channel_page_id"
        private const val KEY_CHANNEL_DATASYNC_ID = "channel_datasync_id"
        private const val KEY_CHANNEL_NAME = "channel_name"
        private const val KEY_CHANNEL_AUTH_USER = "channel_auth_user"
        private const val KEY_DISCORD_TOKEN = "discord_token"
        private const val KEY_WEBDAV_PASSWORD = "webdav_password"
        private const val KEY_SMB_PASSWORD = "smb_password"
        private const val KEY_MICROSOFT_TRANSLATOR_KEY = "microsoft_translator_key"
        private const val KEY_GEMINI_API_KEY = "gemini_api_key"
        private const val KEY_CLAUDE_API_KEY = "claude_api_key"
        private const val ACCOUNT_SECRET_PREFIX = "settings_secret_"
        private val OVERWRITABLE_SINGLE_KEYS = setOf(
            KEY_DISCORD_TOKEN,
            KEY_WEBDAV_PASSWORD,
            KEY_SMB_PASSWORD,
            KEY_MICROSOFT_TRANSLATOR_KEY,
            KEY_GEMINI_API_KEY,
            KEY_CLAUDE_API_KEY,
        )

        internal fun isOverwritableSecretKey(key: String): Boolean =
            key.startsWith(ACCOUNT_SECRET_PREFIX) || key in OVERWRITABLE_SINGLE_KEYS
    }
}
