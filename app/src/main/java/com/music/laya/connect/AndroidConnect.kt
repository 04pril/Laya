package com.music.laya.connect

import android.content.Context
import android.os.Build
import android.provider.Settings
import android.util.AtomicFile
import com.music.laya.R
import java.io.File
import java.io.IOException
import java.util.Properties
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

object AndroidConnect {
    private const val KEY_ENABLED = "connect_enabled"
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val lifecycle = Mutex()
    private lateinit var app: Context
    private lateinit var store: LocalConnectStore
    private val discovery by lazy { AndroidConnectDiscovery(app) }

    private val wanted = MutableStateFlow(false)
    val enabled: StateFlow<Boolean> = wanted.asStateFlow()
    private val _state = MutableStateFlow(ConnectState())
    val state: StateFlow<ConnectState> = _state.asStateFlow()
    val pickerOpen = MutableStateFlow(false)
    val messages = MutableStateFlow<String?>(null)

    @Volatile private var node: ConnectNode? = null
    private var player: AndroidConnectPlayer? = null
    private var mirror: Job? = null

    fun init(context: Context) {
        if (::app.isInitialized) return
        app = context.applicationContext
        store = LocalConnectStore(File(app.noBackupFilesDir, "laya_connect"))
        wanted.value = store.get(KEY_ENABLED) == "true"
        if (wanted.value) reconcile()
    }

    fun setEnabled(on: Boolean) {
        wanted.value = on
        reconcile()
    }

    fun retryStart() {
        scope.launch {
            lifecycle.withLock {
                if (wanted.value) node?.retryStart()
            }
        }
    }

    private fun reconcile() = scope.launch {
        lifecycle.withLock {
            val on = wanted.value
            val persisted = try {
                store.put(KEY_ENABLED, on.toString())
                true
            } catch (_: IOException) {
                false
            }
            if (on) {
                if (!wanted.value) return@withLock
                node?.let {
                    it.retryStart()
                    return@withLock
                }
                if (!persisted) {
                    _state.value = ConnectState(error = "settings")
                    return@withLock
                }
                val bridge = AndroidConnectPlayer(app)
                val created = try {
                    ConnectNode(store, discovery, bridge, deviceName(), ConnectPlatform.ANDROID)
                } catch (_: IOException) {
                    _state.value = ConnectState(error = "settings")
                    return@withLock
                }
                player = bridge
                node = created
                mirror = scope.launch {
                    var lastNotice: Long? = null
                    created.state.collect { state ->
                        _state.value = state
                        val notice = state.notice
                        if (notice != null && notice.seq != lastNotice) {
                            lastNotice = notice.seq
                            messages.value = noticeText(notice)
                        }
                    }
                }
                created.start()
            } else {
                val old = node
                node = null
                mirror?.cancelAndJoin()
                mirror = null
                _state.value = ConnectState()
                messages.value = if (persisted) null else app.getString(R.string.connect_reason_unavailable)
                try {
                    old?.stop()
                } finally {
                    player?.release()
                    player = null
                }
            }
        }
    }

    fun sendTo(id: String) { if (wanted.value) node?.sendTo(id) }
    fun takeFrom(id: String) { if (wanted.value) node?.takeFrom(id) }
    fun forget(id: String) {
        scope.launch {
            lifecycle.withLock {
                if (!wanted.value) return@withLock
                try {
                    node?.forget(id)
                } catch (_: IOException) {
                    messages.value = app.getString(R.string.connect_reason_unavailable)
                }
            }
        }
    }
    fun control(id: String, action: ConnectAction, positionMs: Long? = null) {
        if (wanted.value) node?.control(id, action, positionMs)
    }
    fun answerPairing(accept: Boolean) { if (wanted.value) node?.answerPairing(accept) }
    fun cancelPairing() { if (wanted.value) node?.cancelPairing() }
    fun positionOf(device: ConnectDevice): Long = node?.positionOf(device) ?: 0L

    private fun deviceName(): String {
        val named = runCatching { Settings.Global.getString(app.contentResolver, Settings.Global.DEVICE_NAME) }.getOrNull()
        return named?.takeIf { it.isNotBlank() } ?: Build.MODEL.orEmpty().ifBlank { "Android" }
    }

    private fun reasonText(reason: String): String = app.getString(
        when (reason) {
            ConnectReason.BUSY -> R.string.connect_reason_busy
            ConnectReason.DECLINED -> R.string.connect_reason_declined
            ConnectReason.TIMEOUT -> R.string.connect_reason_timeout
            ConnectReason.NOTHING_PLAYING -> R.string.connect_reason_nothing
            ConnectReason.LOCAL_TRACK -> R.string.connect_reason_local
            ConnectReason.IN_PARTY -> R.string.connect_reason_party
            ConnectReason.VERSION -> R.string.connect_reason_version
            else -> R.string.connect_reason_unavailable
        },
    )

    private fun noticeText(notice: ConnectNotice): String = when (val outcome = notice.outcome) {
        is ConnectHandoff.Outcome.MovedTo -> app.getString(R.string.connect_moved_to, notice.peerName)
        is ConnectHandoff.Outcome.MovedHere -> app.getString(R.string.connect_moved_here, notice.peerName)
        is ConnectHandoff.Outcome.Failed -> app.getString(R.string.connect_failed, notice.peerName, reasonText(outcome.reason))
    }
}

private class LocalConnectStore(file: File) : ConnectStore {
    private val file = AtomicFile(file)
    private var properties = Properties().apply {
        runCatching { this@LocalConnectStore.file.openRead().use { load(it) } }
    }

    @Synchronized
    override fun get(key: String): String? = properties.getProperty(key)

    @Synchronized
    override fun put(key: String, value: String?) {
        if (get(key) == value) return
        val next = Properties().apply {
            putAll(properties)
            if (value == null) remove(key) else setProperty(key, value)
        }
        val output = file.startWrite()
        try {
            next.store(output, null)
            file.finishWrite(output)
            properties = next
        } catch (failure: IOException) {
            file.failWrite(output)
            throw IOException("Unable to save Laya Connect settings", failure)
        }
    }
}
