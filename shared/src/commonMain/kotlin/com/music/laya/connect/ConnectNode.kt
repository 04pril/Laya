package com.music.laya.connect

import com.music.laya.platform.currentTimeMillis
import com.music.laya.platform.ioDispatcher
import kotlinx.atomicfu.locks.SynchronizedObject
import kotlinx.atomicfu.locks.synchronized
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.conflate
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.selects.select
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

class ConnectNode internal constructor(
    store: ConnectStore,
    private val discovery: ConnectDiscovery,
    private val player: ConnectPlayer,
    private val deviceName: String,
    private val platform: ConnectPlatform,
    private val preferredPort: Int,
    private val clock: () -> Long,
    private val listen: (Int) -> ConnectServer,
) {
    constructor(
        store: ConnectStore,
        discovery: ConnectDiscovery,
        player: ConnectPlayer,
        deviceName: String,
        platform: ConnectPlatform,
        preferredPort: Int = CONNECT_PREFERRED_PORT,
        clock: () -> Long = ::currentTimeMillis,
    ) : this(store, discovery, player, deviceName, platform, preferredPort, clock, ConnectTransport::listen)

    private val peers = ConnectPeers(store)
    private val identity = ConnectIdentity(peers.deviceId(), deviceName.ifBlank { "Laya" }, platform)
    private val initialState = ConnectState(self = identity)
    private val mutableState = MutableStateFlow(initialState)
    val state: StateFlow<ConnectState> = mutableState.asStateFlow()

    private val lifecycle = SynchronizedObject()
    private val lock = SynchronizedObject()
    private var active: Run? = null
    private var listenFailed = false
    private var noticeSeq = 0L

    fun start() = start(afterListenFailure = false)

    fun retryStart() = start(afterListenFailure = true)

    private fun start(afterListenFailure: Boolean) {
        val run = synchronized(lock) {
            if (active != null) return
            if (afterListenFailure && !listenFailed) return
            listenFailed = false
            mutableState.value = initialState
            Run().also { active = it }
        }
        run.scope.launch { run.start() }
    }

    fun stop() = stopRun()

    private fun stopRun(failed: Run? = null) = synchronized(lifecycle) {
        val run = synchronized(lock) selectRun@{
            val old = active
            if (failed != null && old !== failed) return@selectRun null
            active = null
            listenFailed = false
            mutableState.value = if (failed != null) initialState.copy(error = ConnectReason.UNAVAILABLE) else initialState
            old
        } ?: return@synchronized

        runCatching { run.server?.close() }
        synchronized(lock) {
            run.links.forEach(ConnectLink::close)
            run.links.clear()
        }
        run.scope.cancel()
        runCatching { discovery.stop() }
        Unit
    }

    fun sendTo(peerId: String) = launch {
        val blocker = sendBlocker()
        if (blocker != null) {
            notify(ConnectHandoff.Outcome.Failed(peerId, blocker))
        } else if (connect(peerId, userInitiated = true)) {
            val snapshot = snapshotOrNull()
            handoff { push(peerId, snapshot, clock()) }
        }
    }

    fun takeFrom(peerId: String) = launch {
        if (connect(peerId, userInitiated = true)) handoff { pull(peerId, clock()) }
    }

    internal fun pair(peerId: String) = launch { connect(peerId, userInitiated = true) }

    fun control(peerId: String, action: ConnectAction, positionMs: Long? = null) = launch {
        locked { sessions[peerId] }?.send(ConnectMessage.Control(action, positionMs))
    }

    fun forget(peerId: String) {
        synchronized(lock) {
            val run = active
            try {
                peers.remove(peerId)
                if (run == null) return
                run.sessions[peerId]?.link?.close()
                run.publish()
            } catch (e: ConnectStorageException) {
                run?.markStorageFailedLocked()
                throw e
            }
        }
    }

    fun answerPairing(accept: Boolean) {
        synchronized(lock) { active?.pendingAccept }?.decision?.complete(if (accept) null else ConnectReason.DECLINED)
    }

    fun cancelPairing() {
        synchronized(lock) { active?.cancelPairing() }
    }

    fun positionOf(device: ConnectDevice): Long =
        device.playback?.positionAfter(clock() - device.playbackAtMs) ?: 0L

    private fun launch(block: suspend Run.() -> Unit) {
        val run = synchronized(lock) { active } ?: return
        run.scope.launch { run.block() }
    }

    private class Session(val auth: Authenticated, var lastHeardMs: Long) {
        val peer: ConnectIdentity get() = auth.peer
        val link: ConnectLink get() = auth.link

        /** Whether the last state sent said playing; guarded by the state send lock. */
        var toldPlaying = false

        suspend fun send(message: ConnectMessage): Boolean = try {
            link.send(message)
            true
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            link.close()
            false
        }
    }

    private class Dial(val userInitiated: Boolean, val result: CompletableDeferred<Boolean> = CompletableDeferred()) {
        var cancelled = false
    }

    private class PendingAccept(
        val peerId: String,
        val link: ConnectLink,
        val decision: CompletableDeferred<String?> = CompletableDeferred(),
    )

    private class ApplyTask(val peer: String, val id: String, val job: Job)

    // A stopped run may still unwind blocking I/O, but cannot publish into a new run.
    private inner class Run {
        val scope = CoroutineScope(SupervisorJob() + ioDispatcher)
        var server: ConnectServer? = null
        val links = mutableSetOf<ConnectLink>()
        val sessions = mutableMapOf<String, Session>()
        val outgoing = mutableMapOf<String, ConnectLink>()
        var pendingAccept: PendingAccept? = null
        var promptOwner: Any? = null

        private var storageFailed = false
        private val services = mutableMapOf<String, ConnectService>()
        private val instanceToId = mutableMapOf<String, String>()
        private val remote = mutableMapOf<String, Pair<ConnectPlayback?, Long>>()
        private val connecting = mutableMapOf<String, Dial>()
        private val pairingCommit = mutableMapOf<String, ConnectLink>()
        private var applyTask: ApplyTask? = null
        private val lastAttempt = mutableMapOf<String, Long>()
        private val firstSeen = mutableMapOf<String, Long>()
        private val stateSendLock = Mutex()
        private val handoff = ConnectHandoff(ConnectCrypto::randomUuid)
        private val handshake = ConnectHandshake(identity, peers)

        fun <T> locked(block: () -> T): T? = synchronized(lock) {
            if (active !== this || storageFailed) return@synchronized null
            try {
                block()
            } catch (_: ConnectStorageException) {
                markStorageFailedLocked()
                null
            }
        }

        fun markStorageFailedLocked() {
            if (active !== this || storageFailed) return
            storageFailed = true
            // Discovery callbacks may be native; teardown must not run on their stack or under lock.
            scope.launch { stopRun(failed = this@Run) }
        }

        fun cancelPairing() {
            val link = promptOwner as? ConnectLink ?: outgoing.values.singleOrNull() ?: return
            val peer = outgoing.entries.firstOrNull { it.value === link }?.key ?: return
            connecting[peer]?.cancelled = true
            link.close()
        }

        suspend fun start() {
            val listener = synchronized(lifecycle) {
                if (locked { true } != true) return
                val opened = try {
                    listen(preferredPort)
                } catch (e: Exception) {
                    scope.cancel()
                    synchronized(lock) {
                        active = null
                        listenFailed = true
                        mutableState.value = initialState.copy(error = e.message ?: e.toString())
                    }
                    return
                }
                server = opened
                if (locked {
                    publish()
                    mutableState.value = mutableState.value.copy(running = true, port = opened.localPort, error = null)
                    true
                } != true) return
                try {
                    discovery.start(identity, opened.localPort, ::found, { instance -> lost(instance) }, ::discoveryError)
                } catch (e: Exception) {
                    discoveryError("discovery: ${e.message ?: e}")
                }
                opened
            }
            scope.launch { acceptLoop(listener) }
            scope.launch { tickLoop() }
            scope.launch { player.changes.conflate().collect { delay(STATE_COALESCE_MS); broadcastState() } }
            scope.launch {
                while (isActive) {
                    delay(STATE_HEARTBEAT_MS)
                    broadcastState(heartbeat = true)
                }
            }
        }

        private fun track(socket: ConnectSocket): ConnectLink? {
            val link = ConnectLink(socket)
            if (locked { links.add(link) } == true) return link
            link.close()
            return null
        }

        private fun release(link: ConnectLink) {
            link.close()
            synchronized(lock) { links.remove(link) }
        }

        private suspend fun acceptLoop(listener: ConnectServer) {
            try {
                while (currentCoroutineContext().isActive) {
                    val link = track(listener.accept()) ?: return
                    scope.launch { incoming(link) }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                locked { mutableState.value = mutableState.value.copy(error = e.message ?: e.toString()) }
            }
        }

        private suspend fun incoming(link: ConnectLink) {
            try {
                val auth = handshake.asServer(
                    link,
                    askAccept = { peerId, peerName, code, nextFrame -> askAccept(link, peerId, peerName, code, nextFrame) },
                    commitPairing = { peerId -> commitPairing(peerId, link) },
                )
                if (installSession(auth)) return
            } catch (e: CancellationException) {
                release(link)
                throw e
            } catch (_: ConnectStorageException) {
                synchronized(lock) { markStorageFailedLocked() }
            } catch (_: Exception) {
            } finally {
                releasePairingCommit(link)
            }
            release(link)
        }

        private fun discoveryError(message: String) {
            locked {
                if (mutableState.value.running) mutableState.value = mutableState.value.copy(error = message)
            }
        }

        private fun found(service: ConnectService) {
            if (service.id == identity.id || service.id.isBlank() || service.version != PROTOCOL_VERSION) return
            if (!ConnectTransport.isLanHost(service.host)) return
            locked {
                services[service.id] = service
                firstSeen.getOrPut(service.id, clock)
                instanceToId[service.instanceName] = service.id
                publish()
            }
            scope.launch { maybeReconnect(service.id) }
        }

        private fun lost(instanceName: String) = locked {
            val id = instanceToId.remove(instanceName) ?: return@locked
            if (services[id]?.instanceName == instanceName) {
                services.remove(id)
                firstSeen.remove(id)
                publish()
            }
        }

        private fun maybeReconnect(id: String) {
            val attempt = locked {
                if (sessions[id]?.link?.closed == false || id in connecting || id !in services || peers.find(id) == null) {
                    return@locked false
                }
                val now = clock()
                if (identity.id > id && now - (firstSeen[id] ?: now) < YIELD_RECONNECT_MS) return@locked false
                if (lastAttempt[id]?.let { now - it < RECONNECT_BACKOFF_MS } == true) return@locked false
                lastAttempt[id] = now
                true
            }
            if (attempt == true) scope.launch { connect(id, userInitiated = false) }
        }

        suspend fun connect(peerId: String, userInitiated: Boolean): Boolean {
            var service: ConnectService? = null
            val dial = locked {
                if (sessions[peerId]?.link?.closed == false) return@locked null
                val found = services[peerId] ?: return@locked null
                connecting.getOrPut(peerId) {
                    service = found
                    Dial(userInitiated)
                }.also { publish() }
            } ?: return locked { sessions[peerId]?.link?.closed == false } == true
            val target = service
            if (target == null) {
                if (!userInitiated) return false
                if (dial.result.await()) return true
                if (dial.userInitiated && locked { dial.cancelled } != true) return false
                return connect(peerId, userInitiated = true)
            }

            var link: ConnectLink? = null
            var adopted = false
            try {
                val opened = track(ConnectTransport.connect(target.host, target.port, CONNECT_TIMEOUT_MS)) ?: return false
                link = opened
                if (userInitiated) locked { outgoing[peerId] = opened }
                val auth = handshake.asClient(
                    opened,
                    allowPairing = userInitiated,
                    expectedPeerId = peerId,
                    showCode = { id, name, code -> locked {
                        if (pendingAccept == null) setPairing(opened, ConnectPairingPrompt(id, name, code, incoming = false))
                    } },
                    clearCode = { locked { clearPairing(opened) } },
                    commitPairing = { id -> commitPairing(id, opened) },
                )
                adopted = installSession(auth)
                return adopted || locked { sessions[peerId]?.link?.closed == false } == true
            } catch (e: CancellationException) {
                throw e
            } catch (_: ConnectStorageException) {
                synchronized(lock) { markStorageFailedLocked() }
                return false
            } catch (e: Exception) {
                val reason = (e as? ConnectHandshakeException)?.reason ?: ConnectReason.UNAVAILABLE
                val superseded = reason == ConnectReason.REPLACED ||
                    locked { sessions[peerId]?.link?.closed == false || pairingCommit[peerId] != null } == true
                if (userInitiated && !superseded && locked { !dial.cancelled } == true) {
                    notify(ConnectHandoff.Outcome.Failed(peerId, reason))
                }
                return false
            } finally {
                link?.let(::releasePairingCommit)
                if (!adopted) link?.let(::release)
                val connected = locked {
                    if (outgoing[peerId] === link) outgoing.remove(peerId)
                    if (connecting[peerId] === dial) {
                        connecting.remove(peerId)
                        publish()
                    }
                    sessions[peerId]?.link?.closed == false
                }
                dial.result.complete(adopted || connected == true)
            }
        }

        private fun installSession(auth: Authenticated): Boolean {
            val session = Session(auth, clock())
            var replaced: Session? = null
            var obsoleteOutgoing: ConnectLink? = null
            var obsoleteAccept: PendingAccept? = null
            var finishedDial: Dial? = null
            val kept = locked {
                if (auth.link.closed) return@locked false
                val old = sessions[auth.peer.id]
                val preferred = minOf(identity.id, auth.peer.id)
                if (old?.link?.closed == false && old.auth.initiatorId == preferred && auth.initiatorId != preferred) {
                    return@locked false
                }
                if (auth.newlyPairedKey != null) {
                    peers.put(auth.peer, auth.newlyPairedKey)
                } else {
                    if (peers.find(auth.peer.id) == null) return@locked false
                    peers.rename(auth.peer.id, auth.peer.name, auth.peer.platform)
                }
                replaced = sessions.put(auth.peer.id, session)
                if (pairingCommit[auth.peer.id] === auth.link) pairingCommit.remove(auth.peer.id)
                if (outgoing[auth.peer.id] === auth.link) outgoing.remove(auth.peer.id)
                obsoleteOutgoing = outgoing[auth.peer.id]?.takeIf { it !== auth.link }
                obsoleteAccept = pendingAccept?.takeIf { it.peerId == auth.peer.id && it.link !== auth.link }
                finishedDial = connecting.remove(auth.peer.id)
                lastAttempt.remove(auth.peer.id)
                publish()
                true
            } == true
            if (!kept) return false
            finishedDial?.result?.complete(true)
            obsoleteAccept?.decision?.complete(ConnectReason.REPLACED)
            obsoleteOutgoing?.let { old ->
                locked { connecting[auth.peer.id]?.cancelled = true }
                old.close()
            }
            replaced?.link?.close()
            scope.launch { readLoop(session) }
            scope.launch { stateSendLock.withLock { sendState(session, snapshotOrNull()) } }
            return true
        }

        private suspend fun readLoop(session: Session) {
            val id = session.peer.id
            try {
                while (currentCoroutineContext().isActive) {
                    val message = session.link.receive()
                    val current = locked {
                        session.lastHeardMs = clock()
                        sessions[id] === session
                    } == true
                    if (!current || message is ConnectMessage.Bye) break
                    if (message != null) handle(session, message)
                }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
            } finally {
                release(session.link)
                var cancelApply: Job? = null
                val effects = locked {
                    if (sessions[id] !== session) return@locked emptyList()
                    sessions.remove(id)
                    remote.remove(id)
                    publish()
                    applyTask?.takeIf { it.peer == id }?.let {
                        applyTask = null
                        cancelApply = it.job
                    }
                    handoff.disconnected(id).also { publishHandoff() }
                }.orEmpty()
                cancelApply?.cancel()
                if (effects.isNotEmpty()) scope.launch { runEffects(effects, clock()) }
            }
        }

        private suspend fun handle(session: Session, message: ConnectMessage) {
            val peer = session.peer.id
            when (message) {
                ConnectMessage.Ping -> session.send(ConnectMessage.Pong)
                is ConnectMessage.State -> locked {
                    if (sessions[peer] === session) {
                        remote[peer] = message.playback?.let(ConnectTracks::sanitizeIncoming) to clock()
                        publish()
                    }
                }
                is ConnectMessage.Control -> {
                    if (player.refusal() != null) return
                    player.control(message.action, message.positionMs)
                }
                is ConnectMessage.Handoff, is ConnectMessage.HandoffRequest, is ConnectMessage.HandoffResult -> {
                    val receivedAt = clock()
                    val blocker = if (message is ConnectMessage.HandoffRequest) sendBlocker() else null
                    if (message is ConnectMessage.HandoffRequest && blocker != null) {
                        session.send(ConnectMessage.HandoffResult(message.id, ok = false, reason = blocker))
                        return
                    }
                    val local = if (message is ConnectMessage.HandoffRequest) snapshotOrNull() else null
                    val sanitized = if (message is ConnectMessage.Handoff) ConnectTracks.sanitizeIncoming(message.playback) else null
                    val safeMessage = if (message is ConnectMessage.Handoff && sanitized != null) {
                        message.copy(playback = sanitized)
                    } else message
                    handoff(receivedAt) {
                        if (sessions[peer] !== session) emptyList()
                        else onMessage(peer, safeMessage, receivedAt, localPlayback = { local }, canReceive = {
                            if (message is ConnectMessage.Handoff && sanitized == null) ConnectReason.LOCAL_TRACK else player.refusal()
                        })
                    }
                }
                else -> Unit
            }
        }

        suspend fun handoff(receivedAt: Long = clock(), change: ConnectHandoff.() -> List<ConnectHandoff.Effect>) {
            val effects = locked { handoff.change().also { publishHandoff() } } ?: return
            runEffects(effects, receivedAt)
        }

        private suspend fun runEffects(effects: List<ConnectHandoff.Effect>, receivedAt: Long) {
            for (effect in effects) {
                currentCoroutineContext().ensureActive()
                when (effect) {
                    is ConnectHandoff.Effect.Send -> locked { sessions[effect.peer] }?.send(effect.message)
                    is ConnectHandoff.Effect.Apply -> {
                        lateinit var task: ApplyTask
                        val job = scope.launch(start = CoroutineStart.LAZY) {
                            val playback = effect.playback.copy(positionMs = effect.playback.positionAfter(clock() - receivedAt))
                            val refusal = try {
                                player.apply(playback)
                            } catch (e: CancellationException) {
                                throw e
                            } catch (_: Exception) {
                                ConnectReason.FAILED
                            }
                            withContext(NonCancellable) {
                                if (refusal == null) {
                                    val session = locked {
                                        if (applyTask === task) applyTask = null
                                        sessions[effect.peer]?.takeUnless { it.link.closed }
                                    }
                                    val delivered = session != null && session.send(ConnectMessage.HandoffResult(effect.id, ok = true))
                                    if (!delivered) {
                                        try {
                                            player.pause()
                                        } catch (_: Exception) {
                                        }
                                        locked { handoff.applied(effect.id, false, ConnectReason.DISCONNECTED).also { publishHandoff() } }
                                        broadcastState()
                                    } else {
                                        val doneEffects = locked {
                                            handoff.applied(effect.id, true, null).also { publishHandoff() }
                                        }.orEmpty()
                                        val notices = doneEffects.filterIsInstance<ConnectHandoff.Effect.Notify>()
                                        if (notices.isNotEmpty()) runEffects(notices, clock())
                                        broadcastState()
                                    }
                                } else {
                                    val doneEffects = locked {
                                        if (applyTask === task) applyTask = null
                                        handoff.applied(effect.id, false, refusal).also { publishHandoff() }
                                    }.orEmpty()
                                    if (doneEffects.isNotEmpty()) runEffects(doneEffects, clock())
                                }
                            }
                        }
                        task = ApplyTask(effect.peer, effect.id, job)
                        job.invokeOnCompletion {
                            locked {
                                if (applyTask === task) applyTask = null
                                handoff.applied(effect.id, false, ConnectReason.DISCONNECTED).also { publishHandoff() }
                            }
                        }
                        val shouldStart = locked {
                            if (sessions[effect.peer]?.link?.closed == false) {
                                applyTask = task
                                true
                            } else {
                                handoff.applied(effect.id, false, ConnectReason.DISCONNECTED).also { publishHandoff() }
                                false
                            }
                        } == true
                        if (shouldStart) job.start() else job.cancel()
                    }
                    is ConnectHandoff.Effect.PauseHere -> {
                        try {
                            player.pause(effect.localEntry)
                        } catch (e: CancellationException) {
                            throw e
                        } catch (_: Exception) {
                        }
                        broadcastState()
                    }
                    is ConnectHandoff.Effect.Notify -> notify(effect.outcome)
                }
            }
        }

        private suspend fun tickLoop() {
            var seconds = 0
            while (true) {
                delay(1_000)
                seconds++
                handoff { tick(clock()) }
                if (seconds % PING_EVERY_S == 0) {
                    val now = clock()
                    val sessions = locked { sessions.values.map { it to it.lastHeardMs } }.orEmpty()
                    for ((session, lastHeard) in sessions) {
                        if (now - lastHeard > SILENCE_LIMIT_MS) session.link.close() else session.send(ConnectMessage.Ping)
                    }
                }
                if (seconds % 3 == 0) {
                    locked { services.keys.toList() }.orEmpty().forEach { maybeReconnect(it) }
                }
            }
        }

        suspend fun snapshotOrNull(): ConnectPlayback? = try {
            player.snapshot()
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            null
        }

        suspend fun sendBlocker(): String? = try {
            player.sendBlocker()
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            ConnectReason.UNAVAILABLE
        }

        private suspend fun broadcastState(heartbeat: Boolean = false) {
            stateSendLock.withLock {
                val sessions = locked { sessions.values.toList() }.orEmpty()
                if (sessions.isEmpty()) return
                val snapshot = snapshotOrNull()
                sessions
                    .filter { !heartbeat || snapshot?.isPlaying == true || it.toldPlaying }
                    .forEach { sendState(it, snapshot) }
            }
        }

        private suspend fun sendState(session: Session, playback: ConnectPlayback?) {
            session.toldPlaying = playback?.isPlaying == true
            session.send(ConnectMessage.State(playback))
        }

        private fun commitPairing(peerId: String, link: ConnectLink): Boolean {
            var obsoleteOutgoing: ConnectLink? = null
            var obsoleteAccept: PendingAccept? = null
            val allowed = locked {
                if (link.closed || sessions[peerId]?.link?.closed == false) return@locked false
                val existing = pairingCommit[peerId]
                if (existing != null && existing !== link) return@locked false
                pairingCommit[peerId] = link
                obsoleteOutgoing = outgoing[peerId]?.takeIf { it !== link }
                obsoleteAccept = pendingAccept?.takeIf { it.peerId == peerId && it.link !== link }
                true
            } == true
            if (!allowed) return false
            obsoleteAccept?.decision?.complete(ConnectReason.REPLACED)
            obsoleteOutgoing?.let { old ->
                locked { connecting[peerId]?.cancelled = true }
                old.close()
            }
            return true
        }

        private fun releasePairingCommit(link: ConnectLink) = locked {
            val iterator = pairingCommit.entries.iterator()
            while (iterator.hasNext()) {
                if (iterator.next().value === link) iterator.remove()
            }
        }

        private suspend fun askAccept(
            link: ConnectLink,
            peerId: String,
            peerName: String,
            code: String,
            nextFrame: Deferred<ConnectMessage>,
        ): String? {
            var refused: String? = null
            val pending = locked {
                if (sessions[peerId]?.link?.closed == false || pairingCommit[peerId] != null) {
                    refused = ConnectReason.REPLACED
                    return@locked null
                }
                if (pendingAccept != null) {
                    refused = ConnectReason.BUSY
                    return@locked null
                }
                PendingAccept(peerId, link).also {
                    pendingAccept = it
                    setPairing(it, ConnectPairingPrompt(peerId, peerName, code, incoming = true))
                }
            } ?: return refused ?: ConnectReason.UNAVAILABLE
            try {
                val decision = withTimeoutOrNull(ConnectHandshake.PAIR_TIMEOUT_MS) {
                    select<Pair<Boolean, String?>> {
                        nextFrame.onAwait { throw ConnectHandshakeException(ConnectReason.AUTH) }
                        pending.decision.onAwait { true to it }
                    }
                } ?: return ConnectReason.TIMEOUT
                return decision.second
            } finally {
                locked {
                    if (pendingAccept === pending) pendingAccept = null
                    clearPairing(pending)
                }
            }
        }

        private fun setPairing(owner: Any, prompt: ConnectPairingPrompt) {
            promptOwner = owner
            mutableState.value = mutableState.value.copy(pairing = prompt)
        }

        private fun clearPairing(owner: Any) {
            if (promptOwner !== owner) return
            promptOwner = null
            mutableState.value = mutableState.value.copy(pairing = null)
        }

        fun notify(outcome: ConnectHandoff.Outcome) = locked {
            val id = when (outcome) {
                is ConnectHandoff.Outcome.Failed -> outcome.peer
                is ConnectHandoff.Outcome.MovedHere -> outcome.peer
                is ConnectHandoff.Outcome.MovedTo -> outcome.peer
            }
            val name = sessions[id]?.peer?.name ?: services[id]?.name ?: peers.find(id)?.name ?: id.take(8)
            mutableState.value = mutableState.value.copy(notice = ConnectNotice(++noticeSeq, outcome, name))
        }

        private fun publishHandoff() {
            val peer = when (val phase = handoff.phase) {
                is ConnectHandoff.Phase.Pushing -> phase.peer
                is ConnectHandoff.Phase.Pulling -> phase.peer
                ConnectHandoff.Phase.Idle -> null
            }
            mutableState.value = mutableState.value.copy(handoffPeer = peer)
        }

        fun publish() {
            val paired = peers.all().associateBy { it.id }
            val ids = sessions.keys + services.keys + paired.keys
            val devices = ids.map { id ->
                val session = sessions[id]?.takeUnless { it.link.closed }
                val service = services[id]
                val stored = paired[id]
                val report = remote[id]
                ConnectDevice(
                    id = id,
                    name = session?.peer?.name ?: service?.name ?: stored?.name ?: id.take(8),
                    platform = session?.peer?.platform ?: service?.platform ?: stored?.platform ?: ConnectPlatform.OTHER,
                    paired = stored != null,
                    online = service != null || session != null,
                    connected = session != null,
                    connecting = id in connecting,
                    playback = report?.first,
                    playbackAtMs = report?.second ?: 0L,
                )
            }.sortedWith(compareByDescending<ConnectDevice> { it.connected }.thenByDescending { it.online }.thenBy { it.name.lowercase() })
            mutableState.value = mutableState.value.copy(devices = devices)
        }
    }

    private companion object {
        const val CONNECT_TIMEOUT_MS = 5_000
        const val RECONNECT_BACKOFF_MS = 10_000L
        const val YIELD_RECONNECT_MS = 8_000L
        const val PING_EVERY_S = 15
        const val SILENCE_LIMIT_MS = 45_000L
        const val STATE_COALESCE_MS = 300L
        const val STATE_HEARTBEAT_MS = 5_000L
    }
}
