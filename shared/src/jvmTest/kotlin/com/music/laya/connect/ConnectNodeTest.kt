package com.music.laya.connect

import com.music.laya.data.listentogether.PartyTrack
import com.music.laya.data.model.QueueEntryIdentity
import com.music.laya.data.model.entryIdentityAt
import com.music.laya.playback.toQueueSong
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import okio.ByteString.Companion.encodeUtf8
import java.io.DataInputStream
import java.io.DataOutputStream
import java.net.BindException
import java.net.InetAddress
import java.net.Socket
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class ConnectNodeTest {
    private class MapStore(id: String) : ConnectStore {
        private val values = mutableMapOf(ConnectPeers.KEY_DEVICE_ID to id)
        @Volatile var failPeerReads = false
        @Volatile var failPeerWrites = false

        @Synchronized override fun get(key: String): String? {
            if (key == ConnectPeers.KEY_PEERS && failPeerReads) throw ConnectStorageException()
            return values[key]
        }

        @Synchronized override fun put(key: String, value: String?) {
            if (key == ConnectPeers.KEY_PEERS && failPeerWrites) throw ConnectStorageException()
            if (value == null) values.remove(key) else values[key] = value
        }
    }

    private class Lan {
        private val members = mutableListOf<Member>()

        inner class Member : ConnectDiscovery {
            private var service: ConnectService? = null
            private var found: (ConnectService) -> Unit = {}
            private var lost: (String) -> Unit = {}
            val errors = Channel<(String) -> Unit>(1)

            override fun start(
                self: ConnectIdentity,
                port: Int,
                onFound: (ConnectService) -> Unit,
                onLost: (String) -> Unit,
                onError: (String) -> Unit,
            ) {
                synchronized(members) {
                    found = onFound
                    lost = onLost
                    val mine = ConnectService(self.id, self.id, self.name, self.platform, PROTOCOL_VERSION, "127.0.0.1", port)
                    service = mine
                    members.forEach { other ->
                        other.service?.let(onFound)
                        other.found(mine)
                    }
                    members += this
                }
                errors.trySend(onError)
            }

            fun advertise(service: ConnectService) {
                synchronized(members) { found(service) }
            }

            override fun stop() {
                synchronized(members) {
                    members.remove(this)
                    val gone = service ?: return
                    service = null
                    members.forEach { it.lost(gone.instanceName) }
                }
            }
        }
    }

    /** Every row carries [entryId]: none by default, as for tracks a peer sent, or one kept by a re-queued row. */
    private class FakePlayer(
        initial: ConnectPlayback? = null,
        reportsChanges: Boolean = true,
        private val entryId: String? = null,
    ) : ConnectPlayer {
        val playback = MutableStateFlow(initial)
        var refuseWith: String? = null
        var blockSendWith: String? = null
        var onApply: () -> Unit = {}
        val controls = Channel<ConnectAction>(Channel.UNLIMITED)
        override val changes = if (reportsChanges) playback.map { Unit } else emptyFlow<Unit>()
        override suspend fun snapshot() = playback.value?.let { now ->
            val rows = now.queue.map { it.toQueueSong().copy(queueEntryId = entryId) }
            now.copy(localEntry = rows.entryIdentityAt(now.index))
        }
        override suspend fun apply(playback: ConnectPlayback): String? {
            onApply()
            this.playback.value = playback.copy(isPlaying = true)
            return null
        }
        override suspend fun pause(localEntry: QueueEntryIdentity?) {
            if (localEntry != null && localEntry != snapshot()?.localEntry) return
            playback.value = playback.value?.copy(isPlaying = false)
        }
        override suspend fun control(action: ConnectAction, positionMs: Long?) {
            when (action) {
                ConnectAction.PAUSE -> pause()
                ConnectAction.PLAY -> playback.value = playback.value?.copy(isPlaying = true)
                ConnectAction.SEEK -> playback.value = playback.value?.copy(positionMs = positionMs ?: 0)
                else -> Unit
            }
            controls.send(action)
        }
        override fun refusal(): String? = refuseWith
        override suspend fun sendBlocker(): String? = blockSendWith
    }

    private val lan = Lan()
    private val nodes = mutableListOf<ConnectNode>()
    private val watchers = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val tracks = listOf(
        PartyTrack("aaaaaaaaaaa", "First", "Artist", durationMs = 180_000),
        PartyTrack("bbbbbbbbbbb", "Second", "Artist", durationMs = 200_000),
    )

    private fun node(
        store: ConnectStore,
        player: FakePlayer,
        name: String,
        platform: ConnectPlatform,
        discovery: Lan.Member = lan.Member(),
    ) =
        ConnectNode(store, discovery, player, name, platform, preferredPort = 0, clock = { 12_345L })
            .also { nodes += it }

    private val ConnectNode.id: String get() = state.value.self!!.id

    private fun autoAnswer(node: ConnectNode, accept: Boolean = true, codes: MutableList<String> = CopyOnWriteArrayList()) {
        watchers.launch {
            node.state.map { it.pairing }.distinctUntilChanged().collect { prompt ->
                if (prompt?.incoming == true) {
                    codes += prompt.code
                    node.answerPairing(accept)
                }
            }
        }
    }

    @AfterTest
    fun tearDown() {
        watchers.cancel()
        nodes.forEach { it.stop() }
    }

    private suspend fun ConnectNode.awaitDevice(id: String, predicate: (ConnectDevice) -> Boolean): ConnectDevice =
        withTimeout(15_000) { state.first { it.devices.any { device -> device.id == id && predicate(device) } } }
            .devices.first { it.id == id }

    private suspend fun ConnectNode.awaitNotice(): ConnectNotice =
        withTimeout(15_000) { state.first { it.notice != null }.notice!! }

    private suspend fun ConnectNode.awaitPairing(incoming: Boolean): ConnectPairingPrompt =
        withTimeout(15_000) { state.first { it.pairing?.incoming == incoming }.pairing!! }

    @Test
    fun `pair, hand off, and carry on where the phone was`() = runBlocking {
        val phonePlayer = FakePlayer(ConnectPlayback(tracks, 1, isPlaying = true, positionMs = 61_000))
        val pcPlayer = FakePlayer()
        val phoneStore = MapStore("phone")
        val pcStore = MapStore("desktop")
        val phone = node(phoneStore, phonePlayer, "Pixel", ConnectPlatform.ANDROID)
        val pc = node(pcStore, pcPlayer, "Desktop", ConnectPlatform.DESKTOP)
        phone.start()
        pc.start()

        phone.awaitDevice(pc.id) { it.online && !it.paired }
        phone.sendTo(pc.id)
        assertEquals(pc.awaitPairing(incoming = true).code, phone.awaitPairing(incoming = false).code)
        pc.answerPairing(true)

        val notice = phone.awaitNotice()
        assertEquals(ConnectHandoff.Outcome.MovedTo(pc.id), notice.outcome)
        assertEquals("Desktop", notice.peerName)
        val received = assertNotNull(pcPlayer.playback.value)
        assertEquals("bbbbbbbbbbb", received.track?.videoId)
        assertEquals(2, received.queue.size)
        assertEquals(61_000L, received.positionMs)
        assertFalse(phonePlayer.playback.value!!.isPlaying)

        val key = assertNotNull(ConnectPeers(phoneStore).key(pc.id))
        val peerKey = assertNotNull(ConnectPeers(pcStore).key(phone.id))
        assertTrue(ConnectPairing.constantTimeEquals(key, peerKey))

        phone.awaitDevice(pc.id) { it.connected && it.isPlaying }
        phone.control(pc.id, ConnectAction.PAUSE)
        assertEquals(ConnectAction.PAUSE, withTimeout(15_000) { pcPlayer.controls.receive() })
        assertFalse(pcPlayer.playback.value!!.isPlaying)
    }

    @Test
    fun `paired devices reconnect without asking again and can pull`() = runBlocking {
        val phoneStore = MapStore("phone")
        val pcStore = MapStore("desktop")
        run {
            val phone = node(phoneStore, FakePlayer(), "Pixel", ConnectPlatform.ANDROID)
            val pc = node(pcStore, FakePlayer(), "Desktop", ConnectPlatform.DESKTOP)
            autoAnswer(pc)
            phone.start()
            pc.start()
            phone.awaitDevice(pc.id) { it.online }
            phone.pair(pc.id)
            phone.awaitDevice(pc.id) { it.connected && it.paired }
            pc.awaitDevice(phone.id) { it.connected && it.paired }
            phone.stop()
            pc.stop()
        }

        val pcPlayer = FakePlayer(ConnectPlayback(tracks, 0, isPlaying = true, positionMs = 5_000))
        val phonePlayer = FakePlayer()
        val phone = node(phoneStore, phonePlayer, "Pixel", ConnectPlatform.ANDROID)
        val pc = node(pcStore, pcPlayer, "Desktop", ConnectPlatform.DESKTOP)
        val prompts = CopyOnWriteArrayList<String>()
        autoAnswer(phone, accept = false, codes = prompts)
        autoAnswer(pc, accept = false, codes = prompts)
        phone.start()
        pc.start()
        val device = phone.awaitDevice(pc.id) { it.connected && it.isPlaying }
        assertEquals("aaaaaaaaaaa", device.playback?.track?.videoId)

        phone.takeFrom(pc.id)
        assertEquals(ConnectHandoff.Outcome.MovedHere(pc.id), phone.awaitNotice().outcome)
        assertEquals("aaaaaaaaaaa", phonePlayer.playback.value?.track?.videoId)
        withTimeout(15_000) { pcPlayer.playback.first { it?.isPlaying == false } }
        assertTrue(prompts.isEmpty())
    }

    @Test
    fun `declined pairing stores nothing and moves nothing`() = runBlocking {
        val phoneStore = MapStore("phone")
        val pcStore = MapStore("desktop")
        val phonePlayer = FakePlayer(ConnectPlayback(tracks, 0, isPlaying = true))
        val pcPlayer = FakePlayer()
        val phone = node(phoneStore, phonePlayer, "Pixel", ConnectPlatform.ANDROID)
        val pc = node(pcStore, pcPlayer, "Desktop", ConnectPlatform.DESKTOP)
        autoAnswer(pc, accept = false)
        phone.start()
        pc.start()
        phone.awaitDevice(pc.id) { it.online }
        phone.sendTo(pc.id)

        assertEquals(ConnectHandoff.Outcome.Failed(pc.id, ConnectReason.DECLINED), phone.awaitNotice().outcome)
        assertNull(ConnectPeers(phoneStore).find(pc.id))
        assertNull(ConnectPeers(pcStore).find(phone.id))
        assertNull(pcPlayer.playback.value)
        assertTrue(phonePlayer.playback.value!!.isPlaying)
    }

    @Test
    fun `receiver refusal leaves sender playing`() = runBlocking {
        val phonePlayer = FakePlayer(ConnectPlayback(tracks, 0, isPlaying = true))
        val pcPlayer = FakePlayer().apply { refuseWith = ConnectReason.IN_PARTY }
        val phone = node(MapStore("phone"), phonePlayer, "Pixel", ConnectPlatform.ANDROID)
        val pc = node(MapStore("desktop"), pcPlayer, "Desktop", ConnectPlatform.DESKTOP)
        autoAnswer(pc)
        phone.start()
        pc.start()
        phone.awaitDevice(pc.id) { it.online }
        phone.sendTo(pc.id)
        assertEquals(ConnectHandoff.Outcome.Failed(pc.id, ConnectReason.IN_PARTY), phone.awaitNotice().outcome)
        assertTrue(phonePlayer.playback.value!!.isPlaying)
    }

    @Test
    fun `handoff success leaves another copy of the song selected meanwhile playing`() = runBlocking {
        val repeated = listOf(tracks[0], tracks[1], tracks[0])
        for (entryId in listOf(null, "kept")) {
            val phonePlayer = FakePlayer(ConnectPlayback(repeated, 0, isPlaying = true, positionMs = 61_000), entryId = entryId)
            val pcPlayer = FakePlayer().apply {
                onApply = { phonePlayer.playback.value = ConnectPlayback(repeated, 2, isPlaying = true) }
            }
            val phone = node(MapStore("phone"), phonePlayer, "Pixel", ConnectPlatform.ANDROID)
            val pc = node(MapStore("desktop"), pcPlayer, "Desktop", ConnectPlatform.DESKTOP)
            autoAnswer(pc)
            phone.start()
            pc.start()
            phone.awaitDevice(pc.id) { it.online }
            phone.sendTo(pc.id)

            assertEquals(ConnectHandoff.Outcome.MovedTo(pc.id), phone.awaitNotice().outcome)
            assertEquals(ConnectPlayback(repeated, 2, isPlaying = true), phonePlayer.playback.value, "entry id $entryId")
            phone.stop()
            pc.stop()
        }
    }

    @Test
    fun `peer shown as playing is corrected when a pause was not reported as a change`() = runBlocking {
        val phonePlayer = FakePlayer(ConnectPlayback(tracks, 0, isPlaying = true), reportsChanges = false)
        val phone = node(MapStore("phone"), phonePlayer, "Pixel", ConnectPlatform.ANDROID)
        val pc = node(MapStore("desktop"), FakePlayer(), "Desktop", ConnectPlatform.DESKTOP)
        autoAnswer(pc)
        phone.start()
        pc.start()
        phone.awaitDevice(pc.id) { it.online }
        phone.pair(pc.id)
        pc.awaitDevice(phone.id) { it.isPlaying }

        phonePlayer.pause()
        pc.awaitDevice(phone.id) { it.connected && it.playback?.isPlaying == false }
        Unit
    }

    @Test
    fun `forgotten device requires another approval`() = runBlocking {
        val pcStore = MapStore("desktop")
        val phone = node(MapStore("phone"), FakePlayer(), "Pixel", ConnectPlatform.ANDROID)
        val pc = node(pcStore, FakePlayer(), "Desktop", ConnectPlatform.DESKTOP)
        phone.start()
        pc.start()
        phone.awaitDevice(pc.id) { it.online }
        phone.pair(pc.id)
        pc.awaitPairing(incoming = true)
        pc.answerPairing(true)
        phone.awaitDevice(pc.id) { it.connected }
        pc.awaitDevice(phone.id) { it.connected }

        pc.forget(phone.id)
        assertNull(ConnectPeers(pcStore).find(phone.id))
        phone.awaitDevice(pc.id) { !it.connected }
        phone.pair(pc.id)
        pc.awaitPairing(incoming = true)
        pc.answerPairing(true)
        phone.awaitDevice(pc.id) { it.connected }
        pc.awaitDevice(phone.id) { it.connected }
        Unit
    }

    @Test
    fun `pull refuses local playback with the privacy reason`() = runBlocking {
        val pcPlayer = FakePlayer().apply { blockSendWith = ConnectReason.LOCAL_TRACK }
        val phonePlayer = FakePlayer()
        val phone = node(MapStore("phone"), phonePlayer, "Pixel", ConnectPlatform.ANDROID)
        val pc = node(MapStore("desktop"), pcPlayer, "Desktop", ConnectPlatform.DESKTOP)
        autoAnswer(pc)
        phone.start()
        pc.start()
        phone.awaitDevice(pc.id) { it.online }
        phone.takeFrom(pc.id)
        assertEquals(ConnectHandoff.Outcome.Failed(pc.id, ConnectReason.LOCAL_TRACK), phone.awaitNotice().outcome)
        assertNull(phonePlayer.playback.value)
    }

    @Test
    fun `dial refuses a different Welcome identity before pairing`() = runBlocking {
        val discovery = lan.Member()
        val store = MapStore("phone")
        val phone = node(store, FakePlayer(), "Pixel", ConnectPlatform.ANDROID, discovery)
        val server = ConnectTransport.listen(0)
        try {
            phone.start()
            withTimeout(15_000) { discovery.errors.receive() }
            discovery.advertise(ConnectService("expected", "expected", "Desktop", ConnectPlatform.DESKTOP, 1, "127.0.0.1", server.localPort))
            phone.pair("expected")
            val reply = async(Dispatchers.IO) {
                val link = ConnectLink(server.accept())
                try {
                    link.setReadTimeout(15_000)
                    assertTrue(link.receive() is ConnectMessage.Hello)
                    val nonce = ConnectCrypto.randomBytes(16).base64()
                    link.send(ConnectMessage.Welcome(1, "different", "Desktop", ConnectPlatform.DESKTOP, nonce, false))
                    link.receive()
                } finally {
                    link.close()
                }
            }
            assertEquals(ConnectMessage.Bye(ConnectReason.AUTH), reply.await())
            assertEquals(ConnectHandoff.Outcome.Failed("expected", ConnectReason.AUTH), phone.awaitNotice().outcome)
            assertNull(ConnectPeers(store).find("different"))
        } finally {
            server.close()
        }
    }

    @Test
    fun `crossed first-time pairing keeps the preferred key for reconnect`() = runBlocking {
        val phoneStore = MapStore("phone")
        val pcStore = MapStore("desktop")
        val phone = node(phoneStore, FakePlayer(), "Pixel", ConnectPlatform.ANDROID)
        val pc = node(pcStore, FakePlayer(), "Desktop", ConnectPlatform.DESKTOP)
        phone.start()
        pc.start()
        phone.awaitDevice(pc.id) { it.online }
        pc.awaitDevice(phone.id) { it.online }
        phone.pair(pc.id)
        pc.pair(phone.id)
        phone.awaitPairing(incoming = true)
        pc.awaitPairing(incoming = true)

        phone.answerPairing(true)
        phone.awaitDevice(pc.id) { it.connected && it.paired }
        pc.awaitDevice(phone.id) { it.connected && it.paired && !it.connecting }
        val preferredKey = assertNotNull(ConnectPeers(phoneStore).key(pc.id))
        pc.answerPairing(true)
        phone.awaitDevice(pc.id) { it.connected && !it.connecting }
        pc.stop()
        phone.stop()

        assertTrue(ConnectPairing.constantTimeEquals(preferredKey, assertNotNull(ConnectPeers(phoneStore).key(pc.id))))
        assertTrue(ConnectPairing.constantTimeEquals(preferredKey, assertNotNull(ConnectPeers(pcStore).key(phone.id))))
        phone.start()
        pc.start()
        phone.awaitDevice(pc.id) { it.connected }
        pc.awaitDevice(phone.id) { it.connected }
        assertNull(phone.state.value.pairing)
        assertNull(pc.state.value.pairing)
    }

    @Test
    fun `client cancelling clears server pairing and allows retry`() = runBlocking {
        val phone = node(MapStore("phone"), FakePlayer(), "Pixel", ConnectPlatform.ANDROID)
        val pc = node(MapStore("desktop"), FakePlayer(), "Desktop", ConnectPlatform.DESKTOP)
        phone.start()
        pc.start()
        phone.awaitDevice(pc.id) { it.online }
        phone.pair(pc.id)
        pc.awaitPairing(incoming = true)
        phone.cancelPairing()
        withTimeout(5_000) { pc.state.first { it.pairing == null } }
        phone.pair(pc.id)
        pc.awaitPairing(incoming = true)
        pc.answerPairing(true)
        phone.awaitDevice(pc.id) { it.connected }
        assertNull(pc.state.value.pairing)
    }

    @Test
    fun `remote control is ignored while in a party`() = runBlocking {
        val player = FakePlayer(ConnectPlayback(tracks, 0, isPlaying = true)).apply { refuseWith = ConnectReason.IN_PARTY }
        val store = MapStore("desktop")
        val rawPeer = ConnectIdentity("phone", "Pixel", ConnectPlatform.ANDROID)
        val pc = node(store, player, "Desktop", ConnectPlatform.DESKTOP)
        val rawPeers = ConnectPeers(MapStore(rawPeer.id))
        val key = "0123456789abcdef0123456789abcdef".encodeUtf8()
        ConnectPeers(store).put(rawPeer, key)
        rawPeers.put(pc.state.value.self!!, key)
        pc.start()
        val port = withTimeout(15_000) { pc.state.first { it.running } }.port
        val link = ConnectLink(ConnectTransport.connect("127.0.0.1", port, 5_000))
        try {
            ConnectHandshake(rawPeer, rawPeers).asClient(link, false, pc.id, { _, _, _ -> }, {})
            link.setReadTimeout(5_000)
            link.send(ConnectMessage.Control(ConnectAction.PAUSE))
            link.send(ConnectMessage.Ping)
            do {
                val reply = link.receive()
            } while (reply != ConnectMessage.Pong)
            assertTrue(player.playback.value!!.isPlaying)
            assertTrue(player.controls.tryReceive().isFailure)
        } finally {
            link.close()
        }
    }

    @Test
    fun `retry starts the same node after a listen failure without duplicate listeners`() = runBlocking {
        val discovery = lan.Member()
        val attempts = AtomicInteger()
        val phone = ConnectNode(
            MapStore("phone"), discovery, FakePlayer(), "Pixel", ConnectPlatform.ANDROID,
            preferredPort = 0, clock = { 12_345L },
            listen = { port ->
                if (attempts.incrementAndGet() == 1) throw BindException("listen unavailable")
                ConnectTransport.listen(port)
            },
        ).also { nodes += it }

        phone.start()
        val failed = withTimeout(15_000) { phone.state.first { it.error != null } }
        assertFalse(failed.running)
        assertEquals("listen unavailable", failed.error)
        assertTrue(discovery.errors.tryReceive().isFailure)

        phone.retryStart()
        phone.retryStart()
        val running = withTimeout(15_000) { phone.state.first { it.running } }
        withTimeout(15_000) { discovery.errors.receive() }
        assertEquals(failed.self, running.self)
        assertNull(running.error)
        assertEquals(2, attempts.get())
    }

    @Test
    fun `startup reports unavailable storage without starting discovery`() = runBlocking {
        val store = MapStore("phone").apply { failPeerReads = true }
        val discovery = lan.Member()
        val phone = node(store, FakePlayer(), "Pixel", ConnectPlatform.ANDROID, discovery)
        phone.start()

        val stopped = withTimeout(15_000) { phone.state.first { it.error == ConnectReason.UNAVAILABLE } }
        assertFalse(stopped.running)
        assertTrue(discovery.errors.tryReceive().isFailure)
        phone.retryStart()
        assertEquals(stopped, phone.state.value)
    }

    @Test
    fun `a discovery callback contains unavailable storage and closes the run`() = runBlocking {
        val store = MapStore("phone")
        val discovery = lan.Member()
        val closed = CompletableDeferred<Unit>()
        val attempts = AtomicInteger()
        val phone = ConnectNode(
            store, discovery, FakePlayer(), "Pixel", ConnectPlatform.ANDROID,
            preferredPort = 0, clock = { 12_345L },
            listen = { port ->
                attempts.incrementAndGet()
                val server = ConnectTransport.listen(port)
                object : ConnectServer by server {
                    override fun close() {
                        server.close()
                        closed.complete(Unit)
                    }
                }
            },
        ).also { nodes += it }
        phone.start()
        withTimeout(15_000) { discovery.errors.receive() }
        store.failPeerReads = true

        discovery.advertise(ConnectService("peer", "peer", "Peer", ConnectPlatform.DESKTOP, PROTOCOL_VERSION, "127.0.0.1", 1))

        val stopped = withTimeout(15_000) { phone.state.first { it.error == ConnectReason.UNAVAILABLE } }
        withTimeout(15_000) { closed.await() }
        assertFalse(stopped.running)
        assertEquals(0, stopped.port)
        phone.retryStart()
        assertEquals(stopped, phone.state.value)
        assertEquals(1, attempts.get())
    }

    @Test
    fun `a rejected pairing write stops the run and preserves existing pairings`() = runBlocking {
        val store = MapStore("phone")
        val existing = ConnectIdentity("existing", "Existing", ConnectPlatform.DESKTOP)
        ConnectPeers(store).put(existing, "0123456789abcdef0123456789abcdef".encodeUtf8())
        val saved = assertNotNull(store.get(ConnectPeers.KEY_PEERS))
        val phone = node(store, FakePlayer(), "Pixel", ConnectPlatform.ANDROID)
        val pc = node(MapStore("desktop"), FakePlayer(), "PC", ConnectPlatform.DESKTOP)
        phone.start()
        pc.start()
        pc.awaitDevice(phone.id) { it.online }
        pc.pair(phone.id)
        phone.awaitPairing(incoming = true)

        store.failPeerWrites = true
        phone.answerPairing(true)

        val stopped = withTimeout(15_000) { phone.state.first { it.error == ConnectReason.UNAVAILABLE } }
        assertFalse(stopped.running)
        assertNull(stopped.pairing)
        assertEquals(saved, store.get(ConnectPeers.KEY_PEERS))
    }

    @Test
    fun `a peer read failure during session cleanup stops the run`() = runBlocking {
        val store = MapStore("desktop")
        val rawPeer = ConnectIdentity("phone", "Pixel", ConnectPlatform.ANDROID)
        val pc = node(store, FakePlayer(), "PC", ConnectPlatform.DESKTOP)
        val rawPeers = ConnectPeers(MapStore(rawPeer.id))
        val key = "0123456789abcdef0123456789abcdef".encodeUtf8()
        ConnectPeers(store).put(rawPeer, key)
        rawPeers.put(pc.state.value.self!!, key)
        pc.start()
        val port = withTimeout(15_000) { pc.state.first { it.running } }.port
        val link = ConnectLink(ConnectTransport.connect("127.0.0.1", port, 5_000))
        try {
            ConnectHandshake(rawPeer, rawPeers).asClient(link, false, pc.id, { _, _, _ -> }, {})
            pc.awaitDevice(rawPeer.id) { it.connected }

            store.failPeerReads = true
            link.close(ConnectReason.DISCONNECTED)

            val stopped = withTimeout(15_000) { pc.state.first { it.error == ConnectReason.UNAVAILABLE } }
            assertFalse(stopped.running)
        } finally {
            link.close()
        }
    }

    @Test
    fun `async discovery error is published only for its running node`() = runBlocking {
        val discovery = lan.Member()
        val phone = node(MapStore("phone"), FakePlayer(), "Pixel", ConnectPlatform.ANDROID, discovery)
        phone.start()
        val report = withTimeout(15_000) { discovery.errors.receive() }
        report("Local Network permission denied")
        phone.retryStart()
        assertTrue(phone.state.value.running)
        assertEquals("Local Network permission denied", phone.state.value.error)
        phone.stop()
        phone.start()
        withTimeout(15_000) { discovery.errors.receive() }
        report("Stale discovery")
        assertNull(phone.state.value.error)
    }

    @Test
    fun `stop closes an in flight handshake and permits a clean restart`() = runBlocking {
        val node = node(MapStore("phone"), FakePlayer(), "Pixel", ConnectPlatform.ANDROID)
        val initial = node.state.value
        node.start()
        val port = withTimeout(15_000) { node.state.first { it.running } }.port
        Socket(InetAddress.getByAddress(byteArrayOf(127, 0, 0, 1)), port).use { socket ->
            socket.soTimeout = 15_000
            val input = DataInputStream(socket.getInputStream())
            val output = DataOutputStream(socket.getOutputStream())
            val hello = """{"t":"hello","v":1,"id":"waiting","name":"PC","platform":"desktop","nonce":"AAAAAAAAAAAAAAAAAAAAAA=="}"""
                .encodeToByteArray()
            output.writeInt(hello.size)
            output.write(hello)
            output.flush()
            val welcome = ByteArray(input.readInt()).also { input.readFully(it) }
            assertTrue(ConnectCodec.decode(welcome.decodeToString()) is ConnectMessage.Welcome)

            node.stop()
            assertEquals(-1, input.read())
            assertEquals(initial, node.state.value)
        }
        node.start()
        val restarted = withTimeout(15_000) { node.state.first { it.running } }
        assertEquals(initial.self, restarted.self)
        assertTrue(restarted.devices.isEmpty())
        assertNull(restarted.pairing)
    }

    @Test
    fun `incoming state with unshareable track is hidden from remote playback`() = runBlocking {
        val store = MapStore("desktop")
        val rawPeer = ConnectIdentity("phone", "Pixel", ConnectPlatform.ANDROID)
        val pc = node(store, FakePlayer(), "Desktop", ConnectPlatform.DESKTOP)
        val rawPeers = ConnectPeers(MapStore(rawPeer.id))
        val key = "0123456789abcdef0123456789abcdef".encodeUtf8()
        ConnectPeers(store).put(rawPeer, key)
        rawPeers.put(pc.state.value.self!!, key)
        pc.start()
        val port = withTimeout(15_000) { pc.state.first { it.running } }.port
        val link = ConnectLink(ConnectTransport.connect("127.0.0.1", port, 5_000))
        try {
            ConnectHandshake(rawPeer, rawPeers).asClient(link, false, pc.id, { _, _, _ -> }, {})
            link.setReadTimeout(5_000)
            pc.awaitDevice(rawPeer.id) { it.connected }
            link.send(ConnectMessage.State(ConnectPlayback(listOf(PartyTrack("local_music", "Local")), 0, isPlaying = true)))
            link.send(ConnectMessage.Ping)
            do {
                val reply = link.receive()
            } while (reply != ConnectMessage.Pong)
            assertNull(pc.state.value.devices.first { it.id == rawPeer.id }.playback)

            link.send(ConnectMessage.State(ConnectPlayback(tracks, 0, isPlaying = true)))
            val shown = pc.awaitDevice(rawPeer.id) { it.playback?.track?.videoId == "aaaaaaaaaaa" }
            assertTrue(shown.isPlaying)
        } finally {
            link.close()
        }
    }

    @Test
    fun `crossed pairing with legacy peer never completes second pairing`() = runBlocking {
        val discovery = lan.Member()
        val mobileStore = MapStore("desktop")
        val mobile = node(mobileStore, FakePlayer(), "Phone", ConnectPlatform.ANDROID, discovery)
        val legacyId = ConnectIdentity("phone", "LegacyPC", ConnectPlatform.DESKTOP)
        val legacyStore = MapStore(legacyId.id)
        val legacyPeers = ConnectPeers(legacyStore)
        val legacyHandshake = ConnectHandshake(legacyId, legacyPeers)
        val legacyServer = ConnectTransport.listen(0)
        try {
            mobile.start()
            val mobilePort = withTimeout(15_000) { mobile.state.first { it.running } }.port
            withTimeout(15_000) { discovery.errors.receive() }
            discovery.advertise(ConnectService(legacyId.id, legacyId.id, legacyId.name, legacyId.platform, 1, "127.0.0.1", legacyServer.localPort))

            val serverReady = CompletableDeferred<Unit>()
            val serverApprove = CompletableDeferred<Unit>()
            val legacyServerTask = async(Dispatchers.IO) {
                val link = ConnectLink(legacyServer.accept())
                try {
                    val auth = legacyHandshake.asServer(link, askAccept = { _, _, _, _ ->
                        serverReady.complete(Unit)
                        serverApprove.await()
                        null
                    })
                    auth.newlyPairedKey?.let { legacyPeers.put(auth.peer, it) }
                    auth
                } catch (e: Exception) {
                    link.close()
                    throw e
                }
            }

            mobile.pair(legacyId.id)
            withTimeout(15_000) { serverReady.await() }

            val legacyClientLink = ConnectLink(ConnectTransport.connect("127.0.0.1", mobilePort, 5_000))
            val legacyClientTask = async(Dispatchers.IO) {
                try {
                    val auth = legacyHandshake.asClient(legacyClientLink, true, mobile.id, { _, _, _ -> }, {})
                    auth.newlyPairedKey?.let { legacyPeers.put(auth.peer, it) }
                    true
                } catch (_: Exception) {
                    false
                } finally {
                    legacyClientLink.close()
                }
            }

            mobile.awaitPairing(incoming = true)
            serverApprove.complete(Unit)

            val preferredAuth = withTimeout(15_000) { legacyServerTask.await() }
            try {
                assertFalse(withTimeout(15_000) { legacyClientTask.await() })
                mobile.awaitDevice(legacyId.id) { it.connected && it.paired }
                val mobileKey = assertNotNull(ConnectPeers(mobileStore).key(legacyId.id))
                val legacyKey = assertNotNull(legacyPeers.key(mobile.id))
                assertTrue(ConnectPairing.constantTimeEquals(mobileKey, legacyKey))
            } finally {
                preferredAuth.link.close()
            }
        } finally {
            legacyServer.close()
        }
    }

    @Test
    fun `disconnecting during incoming apply cancels playback load`() = runBlocking {
        val startedApply = CompletableDeferred<Unit>()
        val secondStartedApply = CompletableDeferred<Unit>()
        val cancelledApply = CompletableDeferred<Unit>()
        val slowPlayer = object : ConnectPlayer {
            val playing = MutableStateFlow(false)
            override val changes = playing.map { Unit }
            override suspend fun snapshot(): ConnectPlayback? = null
            override suspend fun apply(playback: ConnectPlayback): String? {
                if (!startedApply.complete(Unit)) {
                    secondStartedApply.complete(Unit)
                    playing.value = true
                    return null
                }
                try {
                    awaitCancellation()
                } catch (e: CancellationException) {
                    playing.value = false
                    cancelledApply.complete(Unit)
                    throw e
                }
            }
            override suspend fun pause(localEntry: QueueEntryIdentity?) {
                playing.value = false
            }
            override suspend fun control(action: ConnectAction, positionMs: Long?) = Unit
        }
        val store = MapStore("desktop")
        val rawPeer = ConnectIdentity("phone", "Pixel", ConnectPlatform.ANDROID)
        val pc = ConnectNode(store, lan.Member(), slowPlayer, "Desktop", ConnectPlatform.DESKTOP, preferredPort = 0, clock = { 12_345L })
            .also { nodes += it }
        val rawPeers = ConnectPeers(MapStore(rawPeer.id))
        val key = "0123456789abcdef0123456789abcdef".encodeUtf8()
        ConnectPeers(store).put(rawPeer, key)
        rawPeers.put(pc.state.value.self!!, key)
        pc.start()
        val port = withTimeout(15_000) { pc.state.first { it.running } }.port
        val link = ConnectLink(ConnectTransport.connect("127.0.0.1", port, 5_000))
        try {
            ConnectHandshake(rawPeer, rawPeers).asClient(link, false, pc.id, { _, _, _ -> }, {})
            pc.awaitDevice(rawPeer.id) { it.connected }
            link.send(ConnectMessage.Handoff("h1", ConnectPlayback(tracks, 0, isPlaying = true)))
            withTimeout(15_000) { startedApply.await() }
        } finally {
            link.close()
        }
        withTimeout(15_000) { cancelledApply.await() }
        assertFalse(slowPlayer.playing.value)

        // Verify handoff slot was freed and a subsequent handoff actually succeeds.
        val secondLink = ConnectLink(ConnectTransport.connect("127.0.0.1", port, 5_000))
        try {
            ConnectHandshake(rawPeer, rawPeers).asClient(secondLink, false, pc.id, { _, _, _ -> }, {})
            pc.awaitDevice(rawPeer.id) { it.connected }
            secondLink.setReadTimeout(5_000)
            secondLink.send(ConnectMessage.Handoff("h2", ConnectPlayback(tracks, 0, isPlaying = true)))
            withTimeout(15_000) { secondStartedApply.await() }
            var reply: ConnectMessage?
            do {
                reply = secondLink.receive()
            } while (reply !is ConnectMessage.HandoffResult)
            assertTrue(reply.ok)
            assertEquals("h2", reply.id)
        } finally {
            secondLink.close()
        }
    }

    @Test
    fun `disconnect right before handoff ack pauses receiver playback`() = runBlocking {
        val paused = CompletableDeferred<Unit>()
        val finishApply = CompletableDeferred<Unit>()
        val enteredApply = CompletableDeferred<Unit>()
        val player = object : ConnectPlayer {
            val playing = MutableStateFlow(false)
            override val changes = playing.map { Unit }
            override suspend fun snapshot(): ConnectPlayback? = null
            override suspend fun apply(playback: ConnectPlayback): String? {
                enteredApply.complete(Unit)
                // Finish without honoring cancellation to simulate apply returning just as peer drops.
                try {
                    withTimeout(5_000) { finishApply.await() }
                } catch (_: CancellationException) {
                }
                playing.value = true
                return null
            }
            override suspend fun pause(localEntry: QueueEntryIdentity?) {
                playing.value = false
                paused.complete(Unit)
            }
            override suspend fun control(action: ConnectAction, positionMs: Long?) = Unit
        }
        val store = MapStore("desktop")
        val rawPeer = ConnectIdentity("phone", "Pixel", ConnectPlatform.ANDROID)
        val pc = ConnectNode(store, lan.Member(), player, "Desktop", ConnectPlatform.DESKTOP, preferredPort = 0, clock = { 12_345L })
            .also { nodes += it }
        val rawPeers = ConnectPeers(MapStore(rawPeer.id))
        val key = "0123456789abcdef0123456789abcdef".encodeUtf8()
        ConnectPeers(store).put(rawPeer, key)
        rawPeers.put(pc.state.value.self!!, key)
        pc.start()
        val port = withTimeout(15_000) { pc.state.first { it.running } }.port
        val link = ConnectLink(ConnectTransport.connect("127.0.0.1", port, 5_000))
        try {
            ConnectHandshake(rawPeer, rawPeers).asClient(link, false, pc.id, { _, _, _ -> }, {})
            pc.awaitDevice(rawPeer.id) { it.connected }
            link.send(ConnectMessage.Handoff("h1", ConnectPlayback(tracks, 0, isPlaying = true)))
            withTimeout(15_000) { enteredApply.await() }
        } finally {
            link.close()
        }
        pc.awaitDevice(rawPeer.id) { !it.connected }
        finishApply.complete(Unit)
        withTimeout(15_000) { paused.await() }
        assertFalse(player.playing.value)
    }
}
