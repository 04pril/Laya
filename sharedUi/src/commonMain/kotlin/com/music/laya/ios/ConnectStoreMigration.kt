package com.music.laya.ios

import com.music.laya.connect.ConnectStorageException
import com.music.laya.connect.ConnectStore

internal class ConnectStoreMigration(
    private val readSecure: (String) -> Result<String?>,
    private val writeSecure: (String, String?) -> Boolean,
    private val readLegacy: (String) -> Any?,
    private val removeLegacy: (String) -> Unit,
) : ConnectStore {
    internal fun preflight() {
        val identity = readSlot(KEY_DEVICE)
        val peers = readSlot(KEY_PEERS)
        if (peers.value != null && identity.value == null) throw ConnectStorageException()
        migrate(KEY_DEVICE, identity)
        migrate(KEY_PEERS, peers)
    }

    override fun get(key: String): String? {
        val slot = readSlot(key)
        migrate(key, slot)
        return slot.value
    }

    override fun put(key: String, value: String?) {
        if (value != null && value.isBlank()) throw ConnectStorageException()
        val slot = readSlot(key)
        // Deleting Keychain with defaults still present could resurrect the defaults.
        if (value == null && slot.legacy != null) throw ConnectStorageException()
        writeVerified(key, value)
        if (slot.legacy != null) removeLegacy(key)
    }

    private class Slot(val secure: String?, val legacy: Any?) {
        val value = secure ?: legacy?.let {
            (it as? String)?.takeIf(String::isNotBlank) ?: throw ConnectStorageException()
        }
    }

    private fun readSlot(key: String): Slot {
        require(key == KEY_DEVICE || key == KEY_PEERS) { "Unsupported Connect storage key" }
        val secure = secureValue(key)
        val legacy = readLegacy(key)
        if (secure != null && legacy != null && secure != legacy) throw ConnectStorageException()
        return Slot(secure, legacy)
    }

    private fun migrate(key: String, slot: Slot) {
        val value = slot.value ?: return
        if (slot.legacy == null) return
        if (slot.secure == null) writeVerified(key, value)
        removeLegacy(key)
    }

    private fun secureValue(key: String): String? =
        readSecure(key).getOrElse { throw ConnectStorageException() }
            ?.also { if (it.isBlank()) throw ConnectStorageException() }

    private fun writeVerified(key: String, value: String?) {
        if (!writeSecure(key, value) || secureValue(key) != value) throw ConnectStorageException()
    }

    private companion object {
        const val KEY_DEVICE = "connect_device_id"
        const val KEY_PEERS = "connect_paired_peers"
    }
}
