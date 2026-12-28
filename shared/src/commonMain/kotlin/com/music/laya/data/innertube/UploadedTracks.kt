package com.music.laya.data.innertube

import com.music.laya.platform.ioDispatcher
import com.russhwolf.settings.Settings
import kotlinx.atomicfu.locks.SynchronizedObject
import kotlinx.atomicfu.locks.synchronized
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

object UploadedTracks {
    private val registry = UploadRegistry(CoroutineScope(ioDispatcher))

    fun install(store: Settings) = registry.install(store)
    fun mark(videoId: String) = registry.mark(videoId)
    fun contains(videoId: String) = registry.contains(videoId)
    fun isKnown(videoId: String) = registry.isKnown(videoId)
    internal fun isConfirmed(videoId: String) = registry.isConfirmed(videoId)
    internal fun noteCatalogueEvidence(videoId: String) = registry.noteCatalogueEvidence(videoId)
    internal fun hasCatalogueEvidence(videoId: String) = registry.hasCatalogueEvidence(videoId)
    internal fun confirm(videoId: String) = registry.confirm(videoId)
    /** Undoes a speculative resolution hint without discarding catalogue or private-upload evidence. */
    fun forgetHint(videoId: String) = registry.forgetHint(videoId)
    fun forget(videoId: String) = registry.forget(videoId)
    fun clear() = registry.clear()
}

internal class UploadRegistry(
    private val scope: CoroutineScope,
    private val limit: Int = 20_000,
) {
    private val lock = SynchronizedObject()
    private val sessionIds = HashSet<String>()
    private val knownIds = LinkedHashSet<String>()
    private val publicIds = LinkedHashSet<String>()
    private var settings: Settings? = null
    private var writePending = false

    fun install(store: Settings) = synchronized(lock) {
        if (settings != null) return@synchronized
        settings = store
        val earlyIds = knownIds.toList()
        knownIds.clear()
        store.getString(KEY, "").lineSequence().filter(::validId).forEach(::addKnown)
        earlyIds.forEach(::addKnown)
        if (earlyIds.isNotEmpty()) scheduleWrite()
    }

    /** A resolver hint can be tentative. Only confirmed ids survive an account switch or restart. */
    fun mark(videoId: String) = synchronized(lock) {
        if (videoId.isBlank()) return@synchronized
        if (sessionIds.size >= limit) sessionIds.clear()
        sessionIds.add(videoId)
        Unit
    }

    fun contains(videoId: String): Boolean = synchronized(lock) { videoId in sessionIds }

    fun isKnown(videoId: String): Boolean = synchronized(lock) { videoId in sessionIds || videoId in knownIds }

    fun isConfirmed(videoId: String): Boolean = synchronized(lock) { videoId in knownIds }

    fun confirm(videoId: String) = synchronized(lock) {
        publicIds.remove(videoId)
        if (validId(videoId) && addKnown(videoId)) scheduleWrite()
    }

    fun noteCatalogueEvidence(videoId: String) = synchronized(lock) {
        if (validId(videoId) && videoId !in knownIds && publicIds.add(videoId) && publicIds.size > limit) {
            publicIds.remove(publicIds.first())
        }
        Unit
    }

    fun hasCatalogueEvidence(videoId: String) = synchronized(lock) { videoId in publicIds }

    fun forgetHint(videoId: String) {
        synchronized(lock) { sessionIds.remove(videoId) }
    }

    fun forget(videoId: String) = synchronized(lock) {
        sessionIds.remove(videoId)
        publicIds.remove(videoId)
        if (knownIds.remove(videoId)) write()
    }

    /** A different account needs fresh resolver hints, but old private rows can still be on disk. */
    fun clear() = synchronized(lock) { sessionIds.clear() }

    private fun addKnown(videoId: String): Boolean {
        if (!knownIds.add(videoId)) return false
        if (knownIds.size > limit) knownIds.remove(knownIds.first())
        return true
    }

    private fun scheduleWrite() {
        if (settings == null || writePending) return
        writePending = true
        scope.launch {
            delay(WRITE_BATCH_MS)
            synchronized(lock) {
                writePending = false
                write()
            }
        }
    }

    private fun write() {
        settings?.putString(KEY, knownIds.joinToString("\n"))
    }

    private fun validId(id: String) = id.length in 1..11 &&
        id.all { it in 'A'..'Z' || it in 'a'..'z' || it in '0'..'9' || it == '_' || it == '-' }

    private companion object {
        const val KEY = "known_private_upload_ids"
        const val WRITE_BATCH_MS = 200L
    }
}
