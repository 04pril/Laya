package com.music.laya.auth

import android.content.Context
import android.content.SharedPreferences
import androidx.security.crypto.EncryptedSharedPreferences
import androidx.security.crypto.MasterKey
import com.music.laya.data.DebugLog as Log

/**
 * Encrypted preferences that repair themselves when their keyset stops
 * matching the device's Keystore.
 *
 * An [EncryptedSharedPreferences] file carries its Tink keyset wrapped by a
 * Keystore key, and the Keystore key never leaves the device. Anything that
 * restores the file without the key (auto-backup, a device transfer) leaves a
 * keyset nothing can unwrap: every open fails with keymint's
 * `VERIFICATION_FAILED`, measured on-device on every launch, and the old
 * fallback then kept credentials in plain prefs forever. The file's contents
 * are unreadable either way, so it is deleted and recreated, and whatever the
 * plain fallback collected meanwhile is moved back in.
 *
 * A Keystore that can't be used at all, which a handful of OEM builds ship,
 * still degrades to the plain file rather than failing launch.
 */
internal object EncryptedPrefs {

    private const val TAG = "Laya"

    /** Tink's own entry inside the prefs file; its presence is what makes a failed open a stale keyset. */
    private const val KEYSET_ENTRY = "__androidx_security_crypto_encrypted_prefs_key_keyset__"

    /** One store per file per process; every failed open was a Keystore round trip. */
    private val opened = HashMap<String, SharedPreferences>()
    private val transientFallbacks = HashSet<String>()

    @Synchronized
    fun open(
        context: Context,
        name: String,
        plainName: String? = null,
        preferPlainOnRecovery: Boolean = false,
        overwriteKey: (String) -> Boolean = { preferPlainOnRecovery },
    ): SharedPreferences =
        opened.getOrPut(name) {
            resolve(context.applicationContext, name, plainName, preferPlainOnRecovery, overwriteKey)
        }

    /**
     * True when the plain fallback cannot represent the complete encrypted store this launch.
     */
    @Synchronized
    fun isTransientFallback(name: String): Boolean = name in transientFallbacks

    /** Synchronously flushes any queued [SharedPreferences.Editor.apply] writes for [name]. */
    fun flush(name: String) {
        val prefs = synchronized(this) { opened[name] } ?: return
        prefs.edit().commit()
    }

    private fun resolve(
        context: Context,
        name: String,
        plainName: String?,
        preferPlainOnRecovery: Boolean,
        overwriteKey: (String) -> Boolean,
    ): SharedPreferences {
        var recreated = false
        val encrypted = try {
            create(context, name)
        } catch (e: Throwable) {
            val hasEncryptedKeyset =
                context.getSharedPreferences(name, Context.MODE_PRIVATE).contains(KEYSET_ENTRY)
            val staleKeyset = isUnverifiable(e) && hasEncryptedKeyset
            if (!staleKeyset) {
                if (plainName == null) throw e
                if (hasEncryptedKeyset) transientFallbacks += name
                Log.w(TAG, "EncryptedSharedPreferences unavailable for $name, falling back: ${describe(e)}")
                return context.getSharedPreferences(plainName, Context.MODE_PRIVATE)
            }
            Log.w(TAG, "$name's keyset no longer matches this device's Keystore (${describe(e)}); recreating it")
            context.deleteSharedPreferences(name)
            try {
                create(context, name).also { recreated = true }
            } catch (retry: Throwable) {
                if (plainName == null) throw retry
                Log.w(TAG, "$name could not be recreated, falling back: ${describe(retry)}")
                return context.getSharedPreferences(plainName, Context.MODE_PRIVATE)
            }
        }
        transientFallbacks.remove(name)
        if (plainName == null) return encrypted
        val plain = context.getSharedPreferences(plainName, Context.MODE_PRIVATE)
        val overwriteAll = recreated || preferPlainOnRecovery
        return recover(
            plain,
            encrypted,
            overwriteExisting = overwriteAll,
            overwriteKey = if (overwriteAll) { _ -> true } else overwriteKey,
        ) {
            context.deleteSharedPreferences(plainName)
        }.also {
            if (it === plain) {
                transientFallbacks += name
                Log.w(TAG, "could not migrate $plainName into $name; continuing to use the plain copy")
            }
        }
    }

    private fun create(context: Context, name: String): SharedPreferences =
        EncryptedSharedPreferences.create(
            context,
            name,
            MasterKey.Builder(context).setKeyScheme(MasterKey.KeyScheme.AES256_GCM).build(),
            EncryptedSharedPreferences.PrefKeyEncryptionScheme.AES256_SIV,
            EncryptedSharedPreferences.PrefValueEncryptionScheme.AES256_GCM,
        )

    internal fun recover(
        plain: SharedPreferences,
        encrypted: SharedPreferences,
        overwriteExisting: Boolean,
        overwriteKey: (String) -> Boolean = { overwriteExisting },
        retirePlain: () -> Boolean,
    ): SharedPreferences = if (moveIn(plain, encrypted, overwriteExisting, overwriteKey, retirePlain)) encrypted else plain

    private fun moveIn(
        plain: SharedPreferences,
        encrypted: SharedPreferences,
        overwriteExisting: Boolean,
        overwriteKey: (String) -> Boolean,
        retirePlain: () -> Boolean,
    ): Boolean {
        return try {
            val entries = plain.all
            if (entries.isEmpty()) return true
            val toCopy = LinkedHashMap<String, Any?>()
            val edit = encrypted.edit()
            for ((key, value) in entries) {
                if (!overwriteExisting && !overwriteKey(key) && encrypted.contains(key)) continue
                when (value) {
                    is String -> edit.putString(key, value)
                    is Boolean -> edit.putBoolean(key, value)
                    is Int -> edit.putInt(key, value)
                    is Long -> edit.putLong(key, value)
                    is Float -> edit.putFloat(key, value)
                    is Set<*> -> {
                        val strings = value.filterIsInstance<String>().toSet()
                        if (strings.size != value.size) return false
                        edit.putStringSet(key, strings)
                    }
                    else -> return false
                }
                toCopy[key] = value
            }
            if (toCopy.isNotEmpty()) {
                if (!edit.commit()) return false
                if (toCopy.any { (key, value) -> !readBackMatches(encrypted, key, value) }) return false
            }
            retirePlain()
        } catch (e: Throwable) {
            Log.w(TAG, "failed migrating fallback prefs: ${describe(e)}")
            false
        }
    }

    private fun readBackMatches(encrypted: SharedPreferences, key: String, expected: Any?): Boolean = when (expected) {
        is String -> encrypted.getString(key, null) == expected
        is Boolean -> encrypted.contains(key) && encrypted.getBoolean(key, !expected) == expected
        is Int -> encrypted.contains(key) && encrypted.getInt(key, expected xor 1) == expected
        is Long -> encrypted.contains(key) && encrypted.getLong(key, expected xor 1L) == expected
        is Float -> encrypted.contains(key) && encrypted.getFloat(key, 0f).toBits() == expected.toBits()
        is Set<*> -> encrypted.getStringSet(key, null) == expected
        else -> false
    }

    /**
     * Whether [e] says the stored keyset failed verification, which no retry
     * can change, as opposed to a Keystore that is merely unavailable.
     */
    private fun isUnverifiable(e: Throwable): Boolean = causes(e).any {
        it is javax.crypto.AEADBadTagException ||
            it.javaClass.name.endsWith("InvalidProtocolBufferException") ||
            // android.security.KeyStoreException is API 33+; matched by name so older devices never load it.
            (it.javaClass.name == "android.security.KeyStoreException" &&
                it.message.orEmpty().contains("VERIFICATION_FAILED", ignoreCase = true))
    }

    private fun describe(e: Throwable): String =
        causes(e).joinToString(" <- ") { "${it.javaClass.name}: ${it.message}" }

    private fun causes(e: Throwable): List<Throwable> =
        generateSequence(e) { it.cause?.takeIf { cause -> cause !== it } }.take(8).toList()
}
