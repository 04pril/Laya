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
    fun open(context: Context, name: String, plainName: String? = null): SharedPreferences =
        opened.getOrPut(name) { resolve(context.applicationContext, name, plainName) }

    /**
     * True when [name] already had a Keystore-wrapped file on disk but transiently failed to open
     * this launch and fell back to its plain sibling.
     */
    @Synchronized
    fun isTransientFallback(name: String): Boolean = name in transientFallbacks

    /** Synchronously flushes any queued [SharedPreferences.Editor.apply] writes for [name]. */
    fun flush(name: String) {
        val prefs = synchronized(this) { opened[name] } ?: return
        prefs.edit().commit()
    }

    private fun resolve(context: Context, name: String, plainName: String?): SharedPreferences {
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
            recreated = true
            try {
                create(context, name)
            } catch (retry: Throwable) {
                if (plainName == null) throw retry
                Log.w(TAG, "$name could not be recreated, falling back: ${describe(retry)}")
                return context.getSharedPreferences(plainName, Context.MODE_PRIVATE)
            }
        }
        transientFallbacks.remove(name)
        if (plainName != null) moveIn(context, plainName, encrypted, name, overwriteExisting = recreated)
        return encrypted
    }

    private fun create(context: Context, name: String): SharedPreferences =
        EncryptedSharedPreferences.create(
            context,
            name,
            MasterKey.Builder(context).setKeyScheme(MasterKey.KeyScheme.AES256_GCM).build(),
            EncryptedSharedPreferences.PrefKeyEncryptionScheme.AES256_SIV,
            EncryptedSharedPreferences.PrefValueEncryptionScheme.AES256_GCM,
        )

    /**
     * Moves what an earlier fallback wrote into the encrypted store, then
     * deletes the plain file.
     *
     * When [overwriteExisting] is false (the encrypted file already existed and
     * was not recreated), keys already present in [encrypted] are preserved so a
     * single transient Keystore outage cannot overwrite real saved data with
     * degraded fallback defaults.
     */
    private fun moveIn(
        context: Context,
        plainName: String,
        encrypted: SharedPreferences,
        name: String,
        overwriteExisting: Boolean,
    ) {
        val plain = context.getSharedPreferences(plainName, Context.MODE_PRIVATE)
        val merged = mergePlainEntries(plain, encrypted, overwriteExisting)
        if (!merged.committed) {
            Log.w(TAG, "could not write $plainName into $name; keeping the plain copy")
            return
        }
        if (merged.unmatched > 0) {
            Log.w(TAG, "${merged.unmatched} of ${merged.copied} entries from $plainName did not read back; keeping the plain copy")
            return
        }
        if (merged.totalPlain > 0) {
            context.deleteSharedPreferences(plainName)
            Log.d(TAG, "moved ${merged.copied}/${merged.totalPlain} entries from $plainName into $name")
        }
    }

    internal data class MergeResult(val totalPlain: Int, val copied: Int, val unmatched: Int, val committed: Boolean)

    internal fun mergePlainEntries(
        plain: SharedPreferences,
        encrypted: SharedPreferences,
        overwriteExisting: Boolean,
    ): MergeResult {
        val entries = plain.all
        if (entries.isEmpty()) return MergeResult(totalPlain = 0, copied = 0, unmatched = 0, committed = true)
        val toCopy = LinkedHashMap<String, Any?>()
        val edit = encrypted.edit()
        for ((key, value) in entries) {
            if (!overwriteExisting && encrypted.contains(key)) continue
            when (value) {
                is String -> edit.putString(key, value)
                is Boolean -> edit.putBoolean(key, value)
                is Int -> edit.putInt(key, value)
                is Long -> edit.putLong(key, value)
                is Float -> edit.putFloat(key, value)
                is Set<*> -> edit.putStringSet(key, value.filterIsInstance<String>().toSet())
                else -> continue
            }
            toCopy[key] = value
        }
        if (toCopy.isEmpty()) return MergeResult(totalPlain = entries.size, copied = 0, unmatched = 0, committed = true)
        if (!edit.commit()) return MergeResult(totalPlain = entries.size, copied = toCopy.size, unmatched = 0, committed = false)
        val stored = encrypted.all
        val unmatched = toCopy.keys.count { stored[it] != toCopy[it] }
        return MergeResult(totalPlain = entries.size, copied = toCopy.size, unmatched = unmatched, committed = true)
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
