package com.music.laya.ios

import com.music.laya.connect.ConnectStorageException
import com.music.laya.connect.ConnectStore
import platform.Foundation.NSLock
import platform.Foundation.NSUserDefaults

internal object IosConnectStore : ConnectStore {
    private const val PREFIX = "laya_connect_"
    private val defaults = NSUserDefaults.standardUserDefaults
    private val lock = NSLock()
    private val store = ConnectStoreMigration(
        readSecure = { Keychain.read(PREFIX + it) },
        writeSecure = { key, value -> Keychain.set(PREFIX + key, value) },
        readLegacy = { key -> defaults.objectForKey(PREFIX + key) },
        removeLegacy = { key ->
            val legacyKey = PREFIX + key
            if (defaults.objectForKey(legacyKey) != null) defaults.removeObjectForKey(legacyKey)
            if (defaults.objectForKey(legacyKey) != null) throw ConnectStorageException()
        },
    )

    internal fun preflight() = locked { store.preflight() }

    override fun get(key: String): String? = locked { store.get(key) }

    override fun put(key: String, value: String?) = locked { store.put(key, value) }

    private inline fun <T> locked(block: () -> T): T {
        lock.lock()
        try {
            return block()
        } finally {
            lock.unlock()
        }
    }
}
