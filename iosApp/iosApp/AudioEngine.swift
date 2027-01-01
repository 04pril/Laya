import AVFoundation
import os
import Foundation
import MediaPlayer
import QuartzCore
import LayaKit
import UIKit

/// AVFoundation implementation of the Kotlin `AudioEngine`.
///
/// - Playback runs on an `AVQueuePlayer` holding the current item and, once
///   Kotlin has resolved it, the next one — so the next track starts by itself,
///   gaplessly, even with the screen locked.
/// - Media bytes go through `ChunkedResourceLoader` (bounded ranges, minting
///   client's headers), one loader per item.
/// - Owns the iOS side of a music app: audio session, interruptions (calls,
///   Siri, alarms), headphone unplug, and the lock screen / Control Center
///   Now Playing card with its remote commands.
final class AVAudioEngineImpl: NSObject, AudioEngine {
    /// Two decks: `player` is the one the app sees; `idle` holds the next track while a crossfade is armed or running.
    private var player = AVQueuePlayer()
    private var idle = AVQueuePlayer()

    /// Scopes Now Playing to the two audio decks. Without a session, every AVPlayer in the process pushes
    /// its own automatic updates to the system's now-playing state — the canvas loop and a music video's
    /// silent picture included — so a canvas looping over paused music kept the lock screen / Dynamic
    /// Island on the playing state no matter what the app published. A session follows only its players.
    private lazy var nowPlayingSession: MPNowPlayingSession = {
        let session = MPNowPlayingSession(players: [player, idle])
        session.automaticallyPublishesNowPlayingInfo = false
        return session
    }()
    private weak var listener: AudioEngineListener?

    private var timeObservers: [(AVQueuePlayer, Any)] = []
    private var deckObservations: [ObjectIdentifier: [NSKeyValueObservation]] = [:]

    /// Loader per queued item; an item's loader must live as long as the item.
    private var loaders: [ObjectIdentifier: ChunkedResourceLoader] = [:]
    private let byteTimings = NSMapTable<AVAsset, PlaybackByteTiming>(keyOptions: [.weakMemory, .objectPointerPersonality],
                                                                    valueOptions: .strongMemory)
    /// The same asset can move between decks and get a new AVPlayerItem. Keep its file timing with the asset.
    private let fileDurations = NSMapTable<AVAsset, FileDuration>(keyOptions: [.weakMemory, .objectPointerPersonality],
                                                                valueOptions: .strongMemory)
    private final class FileDuration: NSObject {
        let seconds: Double
        let estimated: Bool

        init(seconds: Double, estimated: Bool) {
            self.seconds = seconds
            self.estimated = estimated
        }
    }
    private var speed: Float = 1
    /// Racing through a silent stretch (see EqualizerTap.listen).
    private var skipping = false
    private var currentItem: AVPlayerItem? {
        didSet {
            guard oldValue !== currentItem else { return }
            let key = currentItem.map { UInt(bitPattern: Unmanaged.passUnretained($0).toOpaque()) }
            EqualizerTuning.silence.withLock {
                $0.item = key
                $0.reset()
            }
            setSkipping(false)
        }
    }
    private var nextItem: AVPlayerItem?
    /// Items already reported as failed, so the status, the notification and the loader don't report one failure three times.
    private var failedItems = Set<ObjectIdentifier>()
    /// Where the clock last stood still, and since when (see reportProgress).
    private var stuckAt: Double = -1
    private var stuckSince: CFTimeInterval = 0
    private var lastWatchedPosition: Double = -1

    private var statusObservation: NSKeyValueObservation?
    private var notificationTokens: [NSObjectProtocol] = []
    private var pendingSeekMs: Int64?
    /// Target of a seek still in flight. Reported as the position until it lands,
    /// so the timeline doesn't jump back to the old spot while the new range loads.
    private var seekingToMs: Int64?
    private var progressTicks = 0

    /// Paused by an interruption (call, Siri) rather than by the user, so it may resume after.
    private var pausedByInterruption = false
    /// Last reported playing state; by the time an interruption is announced iOS has already paused.
    private var wasPlaying = false
    private var wantsPlayback = false
    /// Whether the track is meant to sound now: paused neither by the listener nor by an interruption.
    private var shouldSound: Bool { wantsPlayback && !pausedByInterruption }

    private var nowPlaying: [String: Any] = [:]
    private var artworkTask: URLSessionDataTask?
    private var canvasTask: Task<Void, Never>?
    private var nowPlayingTrackId: String?
    private var canvasSource: URL?

    override init() {
        super.init()
        configureSession()
        observeDeck(player)
        observeDeck(idle)

        observeSystemEvents()
        configureRemoteCommands()
        nowPlayingSession.becomeActiveIfPossible()
        let watchdog = Timer(timeInterval: 0.5, repeats: true) { [weak self] _ in
            Self.mainBeat.beat()
            self?.checkStuckEnd()
        }
        RunLoop.main.add(watchdog, forMode: .common)
        Self.mainBeat.watch()
    }

    /// Notices the main thread not answering: the half-second timer above beats on it, and a background timer reads
    /// the beat. A stall over two seconds is logged as it starts and with its length when it ends, so "did the app
    /// freeze?" has an answer in Copy log (the scene-update watchdog kills at ten seconds).
    private static let mainBeat = MainBeat()

    private final class MainBeat {
        private let lock = NSLock()
        private var last = CACurrentMediaTime()
        private var stalledSince: CFTimeInterval?
        private var timer: DispatchSourceTimer?

        func beat() {
            lock.lock()
            let now = CACurrentMediaTime()
            let ended = stalledSince.map { now - $0 }
            stalledSince = nil
            last = now
            lock.unlock()
            if let ended { nativeLog(String(format: "AudioEngine: main thread answered again after %.1f s", ended), warn: true) }
        }

        func watch() {
            let timer = DispatchSource.makeTimerSource(queue: DispatchQueue.global(qos: .utility))
            timer.schedule(deadline: .now() + 1, repeating: 1)
            timer.setEventHandler { [weak self] in self?.check() }
            timer.resume()
            self.timer = timer
        }

        private var lastCheck = CACurrentMediaTime()

        private func check() {
            lock.lock()
            let now = CACurrentMediaTime()
            // This timer late too: the whole process was suspended (backgrounded with nothing playing), not main stuck.
            if now - lastCheck > 2.5 { last = now; stalledSince = nil }
            lastCheck = now
            let silent = now - last
            let starting = silent > 2 && stalledSince == nil
            if starting { stalledSince = last }
            lock.unlock()
            if starting { nativeLog(String(format: "AudioEngine: main thread not answering for %.1f s", silent), warn: true) }
        }
    }

    private func observeDeck(_ deck: AVQueuePlayer) {
        // AirPlay as audio: the receiver cannot fetch URLs from this phone's loader or local proxy.
        deck.allowsExternalPlayback = false
        deck.automaticallyWaitsToMinimizeStalling = true
        deck.actionAtItemEnd = .advance
        deck.volume = appGain

        let observer = deck.addPeriodicTimeObserver(
            forInterval: CMTime(value: 1, timescale: 4),
            queue: .main
        ) { [weak self, weak deck] _ in
            guard let self, let deck, deck === self.player else { return }
            self.logTiming(deck)
            self.reportProgress()
            self.abortSwapIfTooCloseToEnd()
            // The lock screen extrapolates between updates; re-anchor it every few
            // seconds so buffering stalls don't leave it running ahead.
            self.progressTicks += 1
            if self.progressTicks % 20 == 0 { self.updateNowPlayingTiming() }
        }
        timeObservers.append((deck, observer))

        // The queue player moved on to the item queued with setNext.
        let current = deck.observe(\.currentItem, options: [.old, .new]) { [weak self] deck, change in
            DispatchQueue.main.async {
                guard let self else { return }
                if deck === self.player {
                    self.currentItemChanged(from: change.oldValue ?? nil)
                }
            }
        }
        let timing = deck.observe(\.timeControlStatus, options: [.new]) { [weak self] deck, _ in
            DispatchQueue.main.async {
                guard let self, deck === self.player else { return }
                self.logTiming(deck)
                self.reportProgress()
                self.updateNowPlayingTiming()
            }
        }
        let status = deck.observe(\.status, options: [.new]) { [weak self] deck, _ in
            DispatchQueue.main.async {
                guard let self, deck.status == .failed else { return }
                if deck === self.player, let item = self.currentItem {
                    self.fail(item, message: "Playback deck failed", httpStatus: 0)
                } else if deck === self.idle {
                    self.replaceFailedIdleDeck()
                }
            }
        }
        deckObservations[ObjectIdentifier(deck)] = [current, timing, status]
    }

    private func freshDeck(replacing dead: AVQueuePlayer) -> AVQueuePlayer {
        deckObservations.removeValue(forKey: ObjectIdentifier(dead))?.forEach { $0.invalidate() }
        if let index = timeObservers.firstIndex(where: { $0.0 === dead }) {
            dead.removeTimeObserver(timeObservers.remove(at: index).1)
        }
        dead.cancelPendingPrerolls()
        dead.pause()
        dead.removeAllItems()
        let deck = AVQueuePlayer()
        observeDeck(deck)
        nowPlayingSession.addPlayer(deck)
        nowPlayingSession.removePlayer(dead)
        return deck
    }

    private func replaceFailedIdleDeck() {
        let canceledSwap = cancelSwap(resume: false)
        cancelFade()
        finishRetiringSwapDeck(placePendingNext: false)
        let old = parked ? nextItem : nil
        idle = freshDeck(replacing: idle)
        if let old {
            let fresh = rehomed(old)
            nextItem = fresh
            place(fresh)
            placeNext()
        } else if let nextItem, !player.items().contains(nextItem) {
            place(nextItem)
            placeNext()
        }
        if canceledSwap { swapRefused("idle deck failed"); materializeNextIfDue() }
    }

    // MARK: - Timing log

    /// When play() was asked, until the first sound: how long a start took, for "Copy log".
    private var startAskedAt: CFTimeInterval?
    private var startupWaitingReason: String?
    private var startupCheckpointLogged = false
    private var queuedStart: (item: ObjectIdentifier, at: CFTimeInterval)?
    /// When the playing deck ran dry mid-track, until it plays again.
    private var stalledAt: CFTimeInterval?
    private struct PlaybackTiming {
        let request: IosPlaybackRequest
        let path: String
    }
    private var playbackTiming: PlaybackTiming?
    private var seekTiming: IosPlaybackRequest?
    private var settledSeek: PlaybackTiming?
    private var seekGeneration = 0

    private func timing(_ event: String, for trace: PlaybackTiming, extra: String = "") {
        let elapsed = Int((ProcessInfo.processInfo.systemUptime - trace.request.uptime) * 1000)
        let route = AVAudioSession.sharedInstance().currentRoute.outputs.first?.portType.rawValue ?? "unknown"
        let network = PlaybackNetworkRoute.current == .direct ? "direct" : "proxy"
        nativeLog("iosPlayback id=\(trace.request.id) event=\(event) path=\(trace.path) route=\(route) network=\(network) elapsedMs=\(elapsed)\(extra)")
    }

    /// One line per start and per stall, from the playing deck's state changes (never per tick).
    private func logTiming(_ deck: AVQueuePlayer) {
        guard let item = currentItem, deck.currentItem === item else { return }
        let now = CACurrentMediaTime()
        switch deck.timeControlStatus {
        case .playing:
            if let queued = queuedStart, let item = deck.currentItem, queued.item == ObjectIdentifier(item) {
                queuedStart = nil
                nativeLog(String(format: "AudioEngine: queued item reported playing after %.0f ms", (now - queued.at) * 1000))
            }
            if let seek = settledSeek {
                settledSeek = nil
                timing("seekPlaying", for: seek)
            }
            if let asked = startAskedAt, pendingSeekMs == nil, seekingToMs == nil {
                startAskedAt = nil
                if let trace = playbackTiming {
                    let byte = byteTimings.object(forKey: item.asset)?.firstByte
                    let first = byte.map { String(Int(($0 - trace.request.uptime) * 1000)) } ?? "na"
                    timing("playing", for: trace, extra: " firstByteMs=\(first)")
                }
                nativeLog(String(format: "AudioEngine: first sound %.0f ms after insertion", (now - asked) * 1000))
                currentItem.flatMap { loaders[ObjectIdentifier($0)] }?
                    .logStartupRequests(phase: "playing", elapsedMs: Int((now - asked) * 1000),
                                        waitingReason: startupWaitingReason ?? "none reported", final: true)
            } else if let since = stalledAt {
                endRebuffer("playing")
                nativeLog(String(format: "AudioEngine: playing again after a %.1f s stall", now - since), warn: true)
            }
        case .waitingToPlayAtSpecifiedRate:
            if let asked = startAskedAt {
                recordStartupWait(deck, elapsedMs: Int((now - asked) * 1000))
                return
            }
            guard stalledAt == nil, seekingToMs == nil, deck.reasonForWaitingToPlay == .toMinimizeStalls else { return }
            stalledAt = now
            if let trace = playbackTiming { timing("rebufferStart", for: trace) }
            let at = deck.currentTime().seconds
            nativeLog("AudioEngine: stalled at \(at.isFinite ? String(format: "%.1f", at) : "?")s, waiting for data", warn: true)
        default:
            endRebuffer("paused")
            queuedStart = nil
        }
    }

    private func endRebuffer(_ outcome: String) {
        guard let since = stalledAt else { return }
        stalledAt = nil
        if let trace = playbackTiming {
            let ms = Int((CACurrentMediaTime() - since) * 1000)
            timing("rebufferEnd", for: trace, extra: " durationMs=\(ms) outcome=\(outcome)")
        }
    }

    private func recordStartupWait(_ deck: AVQueuePlayer, elapsedMs: Int) {
        let reason = deck.reasonForWaitingToPlay?.rawValue ?? "unspecified"
        guard startupWaitingReason != reason else { return }
        startupWaitingReason = reason
        nativeLog("AudioEngine: startup waiting at \(elapsedMs) ms, reason=\(reason)")
    }

    private func logStartupCheckpoint() {
        guard let asked = startAskedAt, let item = currentItem,
              player.timeControlStatus == .waitingToPlayAtSpecifiedRate else { return }
        let elapsedMs = Int((CACurrentMediaTime() - asked) * 1000)
        recordStartupWait(player, elapsedMs: elapsedMs)
        guard elapsedMs >= 10_000, !startupCheckpointLogged else { return }
        startupCheckpointLogged = true
        loaders[ObjectIdentifier(item)]?.logStartupRequests(phase: "still waiting", elapsedMs: elapsedMs,
                                                            waitingReason: startupWaitingReason ?? "unspecified", final: false)
    }

    // MARK: - AudioEngine

    /// Kotlin calls from its IO threads as well as main, and a deck's queue and the fade state below are main-only.
    /// Every call goes through main's FIFO, so their order is kept.
    private func onMain(playIntent: Bool? = nil, _ body: @escaping () -> Void) {
        let run: () -> Void = { [self] in
            // While the playing track's item is built off main, later calls wait for it, so their order still holds.
            if heldCalls != nil {
                if let playIntent { heldPlaybackPaused = !playIntent }
                heldCalls?.append(body)
            } else { body() }
        }
        if Thread.isMainThread { run() } else { DispatchQueue.main.async(execute: run) }
    }

    /// Calls that arrived while the playing track's item was being built off main; nil when none is.
    private var heldCalls: [() -> Void]?
    /// Bumped by every play and stop: a build that finishes under another generation is dropped.
    private var playGeneration = 0
    private var preparingPlayAsset: Built?
    private var heldPlaybackPaused = false

    /// Runs [calls] in order, holding again any that follow a play they contain.
    private func release(_ calls: [() -> Void]) {
        for call in calls {
            if heldCalls != nil { heldCalls?.append(call) } else { call() }
        }
    }

    func setListener(listener: AudioEngineListener?) {
        self.listener = listener
    }

    func play(url: String, headers: [String: String], mimeType: String, contentLength: Int64, chunkBytes: Int64,
              fileDurationMs: Int64, request: IosPlaybackRequest, path: String, allowSlowStart: Bool) {
        let asked = CACurrentMediaTime()
        let run: () -> Void = {
            self.playOnMain(url: url, headers: headers, mimeType: mimeType, contentLength: contentLength,
                            chunkBytes: chunkBytes, fileDurationMs: fileDurationMs, asked: asked,
                            trace: PlaybackTiming(request: request, path: path), allowSlowStart: allowSlowStart)
        }
        if Thread.isMainThread { run() } else { DispatchQueue.main.async(execute: run) }
    }

    private func playOnMain(url: String, headers: [String: String], mimeType: String, contentLength: Int64, chunkBytes: Int64,
                            fileDurationMs: Int64, asked: CFTimeInterval, trace: PlaybackTiming, allowSlowStart: Bool = false) {
        // Where a start spends its time before AVPlayer has the item: a Tidal fallback once took 6.9 s between Kotlin
        // handing the track over and the engine starting it, with nothing logged in between.
        var stages: [(String, CFTimeInterval)] = []
        var mark = CACurrentMediaTime()
        func lap(_ name: String) { let now = CACurrentMediaTime(); stages.append((name, now - mark)); mark = now }
        stages.append(("waited for main", mark - asked))
        stop()
        lap("stop")
        IosDsp.shared.reset()
        // Built off main, as the next track already is (materializeNextIfDue): creating the item took 11.8 s on a slow
        // connection with main blocked the whole time, the app frozen. Calls meanwhile are held (onMain), and a stop
        // meanwhile drops the result.
        playGeneration &+= 1
        let generation = playGeneration
        heldCalls = heldCalls ?? []
        // The opening range through the app proxy gets short time limits (ChunkedResourceLoader.proxyOpeningTimeouts).
        let fastProxyOpening = PlaybackNetworkRoute.current != .direct
        Self.foregroundAssetQueue.async { [weak self] in
            let began = ProcessInfo.processInfo.systemUptime
            let warm = trace.path == "cold" && URL(string: url).map(StreamCache.shared.hasCompleteStream) == true
            let trace = warm ? PlaybackTiming(request: trace.request, path: "warm") : trace
            let built = Self.build(url: url, headers: headers, mimeType: mimeType, contentLength: contentLength,
                                   chunkBytes: chunkBytes, fastProxyOpening: fastProxyOpening)
            let buildMs = Int((ProcessInfo.processInfo.systemUptime - began) * 1000)
            DispatchQueue.main.async {
                guard let self, self.playGeneration == generation else {
                    built?.loader?.cancelAll()
                    return
                }
                lap("make item (off main)")
                self.timing("built", for: trace, extra: " buildMs=\(buildMs)")
                self.preparingPlayAsset = built
                self.gateFlac(built, patient: allowSlowStart) { [weak self] result in
                    guard let self, self.playGeneration == generation else { return }
                    self.preparingPlayAsset = nil
                    let held = self.heldCalls ?? []
                    let paused = self.heldPlaybackPaused
                    self.heldCalls = nil
                    switch result {
                    case .ready:
                        if let built {
                            self.startBuilt(built, fileDurationMs: fileDurationMs, asked: asked, stages: stages, mark: mark,
                                            trace: trace, play: !paused)
                            self.release(held)
                            return
                        }
                    case .slow, .failed:
                        built?.loader?.cancelAll()
                    }
                    self.release(held)
                    guard self.playGeneration == generation else { return }
                    if paused {
                        self.listener?.onPlaybackNeedsReload(positionMs: self.pendingSeekMs ?? -1, resume: false)
                        return
                    }
                    switch result {
                    case .ready: self.listener?.onError(message: "Bad stream URL", httpStatus: 0)
                    case .slow: self.listener?.onSlowPlaybackStart(request: trace.request)
                    case let .failed(status):
                        self.listener?.onError(message: "Stream opening failed (\(status))", httpStatus: status > 0 ? Int32(status) : 0)
                    }
                }
            }
        }
    }

    private func gateFlac(_ built: Built?, patient: Bool,
                          completion: @escaping (ChunkedResourceLoader.FlacHeadResult) -> Void) {
        guard let loader = built?.loader, loader.needsFlacHead else { return completion(.ready) }
        loader.waitForFlacHead(patient: patient) { result in
            DispatchQueue.main.async { completion(result) }
        }
    }

    private func startBuilt(_ built: Built, fileDurationMs: Int64, asked: CFTimeInterval,
                            stages: [(String, CFTimeInterval)], mark: CFTimeInterval, trace: PlaybackTiming, play: Bool) {
        var stages = stages
        var mark = mark
        func lap(_ name: String) { let now = CACurrentMediaTime(); stages.append((name, now - mark)); mark = now }
        let item = adopt(built)
        readFileDuration(for: item, savedMs: fileDurationMs)
        lap("adopt")
        activateSession()
        lap("audio session")
        becomeCurrent(item)
        player.insert(item, after: nil)
        lap("queue")
        let total = CACurrentMediaTime() - asked
        if total > 0.5 {
            let parts = stages.filter { $0.1 > 0.05 }.map { String(format: "%@ %.0f ms", $0.0, $0.1 * 1000) }
            nativeLog(String(format: "AudioEngine: starting the track took %.0f ms before AVPlayer had it (%@)", total * 1000,
                             parts.joined(separator: ", ")), warn: true)
        }
        beginPlaybackTiming(trace)
        if play { go() }
    }

    private func beginPlaybackTiming(_ trace: PlaybackTiming) {
        playbackTiming = trace
        startAskedAt = CACurrentMediaTime()
        startupWaitingReason = nil
        startupCheckpointLogged = false
        stalledAt = nil
    }

    func setNext(url: String, headers: [String: String], mimeType: String, contentLength: Int64, chunkBytes: Int64,
                 fileDurationMs: Int64, preparation: Int64) {
        onMain { self.setNextOnMain(url: url, headers: headers, mimeType: mimeType, contentLength: contentLength,
                                    chunkBytes: chunkBytes, fileDurationMs: fileDurationMs, preparation: preparation) }
    }

    private func setNextOnMain(url: String, headers: [String: String], mimeType: String, contentLength: Int64,
                               chunkBytes: Int64, fileDurationMs: Int64, preparation: Int64) {
        if let f = fade, !f.swapped { return } // ponytail: a queue edit mid-fade keeps the track already fading in
        clearNextOnMain()
        guard currentItem != nil else { return }
        pendingNext = PendingNext(url: url, headers: headers, mimeType: mimeType, contentLength: contentLength,
                                  chunkBytes: chunkBytes, fileDurationMs: fileDurationMs, preparation: preparation)
        materializeNextIfDue()
    }

    private struct PendingNext {
        let url: String
        let headers: [String: String]
        let mimeType: String
        let contentLength: Int64
        let chunkBytes: Int64
        let fileDurationMs: Int64
        let preparation: Int64
    }

    /// The next track, held until the current one nears its end. AVQueuePlayer starts loading a queued item at once,
    /// so a track queued at the start of the current one opened a second connection to the same host for minutes;
    /// addon CDNs answer that with HTTP 429. Android's player likewise loads the next item only near the end.
    private var pendingNext: PendingNext?

    /// Generation of the next track's asset being built off main; nil when none is. A clear, a stop or a new
    /// pending track moves on from it, and a build that lands for an old generation is thrown away.
    private var preparingNext: Int?
    /// The asset being inspected before insertion, so a queue change can cancel its pending reads.
    private var preparingNextAsset: Built?
    /// Resolved metadata for the track currently building in [preparingNext], so manual Next can promote it too.
    private var preparingNextPending: PendingNext?
    private var nextGeneration = 0
    private var nextPreparation: Int64?
    /// How long the next track's length may take to read before it is queued without the end correction.
    private static let nextDurationWait: TimeInterval = 3
    /// Where the next track's asset is built. Creating an AVURLAsset asks mediaserverd synchronously; done on main,
    /// a slow answer froze the UI until the scene-update watchdog killed the app (0x8BADF00D, build 56). Serial, so
    /// one build waits for the one before it rather than piling up.
    private static let assetQueue = DispatchQueue(label: "laya.next-asset", qos: .userInitiated)
    private static let foregroundAssetQueue = DispatchQueue(label: "laya.current-asset", qos: .userInitiated)

    private func materializeNextIfDue() {
        guard let p = pendingNext, preparingNext == nil, let current = currentItem,
              swapItem == nil, !preparingSwap, retiringSwapDeck == nil else { return }
        let duration = streamDuration(of: current)
        let position = current.currentTime().seconds
        guard current.status == .readyToPlay, duration.isFinite, duration > 0, position.isFinite else { return }
        // Early enough for the blend's window when one is planned, and for the item to buffer before it is needed.
        let lead = max(45, transition.startMs >= 0 ? duration - Double(transition.startMs) / 1000 + 20 : Double(transition.fadeMs) / 1000 + 25)
        guard duration - position <= lead else { return }
        pendingNext = nil
        nextGeneration &+= 1
        let generation = nextGeneration
        preparingNext = generation
        preparingNextPending = p
        let asked = CACurrentMediaTime()
        Self.assetQueue.async { [weak self] in
            let built = Self.build(url: p.url, headers: p.headers, mimeType: p.mimeType,
                                   contentLength: p.contentLength, chunkBytes: p.chunkBytes)
            let file = built.flatMap { Self.fileDuration(for: $0.item.asset, savedMs: p.fileDurationMs) }
            DispatchQueue.main.async {
                guard let self, self.preparingNext == generation, self.currentItem != nil else {
                    built?.loader?.cancelAll() // superseded while it was built: a clear, a stop, a new track
                    return
                }
                let took = CACurrentMediaTime() - asked
                if took > 1 {
                    nativeLog(String(format: "AudioEngine: the next track's asset took %.1f s to create (off main)", took), warn: true)
                }
                guard let built else {
                    self.preparingNext = nil
                    self.preparingNextPending = nil
                    return
                }
                self.preparingNextAsset = built
                let durationDeadline = DispatchTime.now() + Self.nextDurationWait
                self.gateFlac(built, patient: true) { [weak self] result in
                    guard let self, self.preparingNext == generation else { return }
                    guard case .ready = result else { return self.cancelNextPreparation() }
                    if DispatchTime.now() < durationDeadline,
                       file != nil || built.loader?.durationHint != nil || p.mimeType.hasPrefix("audio/flac") {
                        // A boundary change on an already enqueued item can interrupt the outgoing audio.
                        let asset = built.item.asset
                        Task { @MainActor [weak self] in
                            guard self?.preparingNext == generation else { return }
                            let duration = (try? await asset.load(.duration))?.seconds ?? .nan
                            self?.insertPreparedNext(generation: generation, preparation: p.preparation, file: file, nativeDuration: duration)
                        }
                        // Don't sacrifice a gapless join waiting for the end correction.
                        DispatchQueue.main.asyncAfter(deadline: durationDeadline) { [weak self] in
                            guard let self, self.preparingNext == generation else { return }
                            nativeLog(String(format: "AudioEngine: the next track's length took over %.0f s; queued without the end correction",
                                             Self.nextDurationWait), warn: true)
                            self.insertPreparedNext(generation: generation, preparation: p.preparation, file: file, nativeDuration: .nan)
                        }
                    } else {
                        self.insertPreparedNext(generation: generation, preparation: p.preparation, file: file, nativeDuration: .nan)
                    }
                }
            }
        }
    }

    private func insertPreparedNext(generation: Int, preparation: Int64, file: FileDuration?, nativeDuration: Double) {
        guard preparingNext == generation, currentItem != nil, let built = preparingNextAsset else { return }
        preparingNext = nil
        preparingNextAsset = nil
        preparingNextPending = nil
        let item = adopt(built)
        if let file { fileDurations.setObject(file, forKey: item.asset) }
        configurePlaybackEnd(for: item, nativeDuration: nativeDuration, beforeInsertion: true)
        nextItem = item
        nextPreparation = preparation
        fadeSkipped = false
        place(item)
        updateFadeTimer()
    }

    func promoteNext(preparation: Int64, request: IosPlaybackRequest) -> Bool {
        guard Thread.isMainThread, heldCalls == nil, fade == nil, joinScheduled == nil,
              reopening == nil, retiringSwapDeck == nil, player.status != .failed else {
            return false
        }
        if nextPreparation == preparation, swapItem == nil,
           let old = currentItem, player.currentItem === old,
           let next = nextItem, next.status != .failed, !hasFailed(next) {
            if parked {
                guard idle.status != .failed, idle.currentItem === next, idle.rate == 0, parkedCueMs <= 0, next.currentTime() == .zero else { return false }
            } else {
                let items = player.items()
                guard items.count == 2, items[1] === next else { return false }
            }

            cancelSwap(resume: false)
            endRebuffer("skipped")
            nextItem = nil
            nextPreparation = nil
            player.pause()
            if parked {
                idle.cancelPendingPrerolls()
                next.cancelPendingSeeks()
                swap(&player, &idle)
                idle.removeAllItems()
            } else {
                player.advanceToNextItem()
            }
            parked = false
            parkedCueMs = -1
            fadeSkipped = false
            easing = false
            rampedSpeed = nil
            transition = Transition()
            IosTransition.shared.end()
            EqualizerTuning.fades = false
            pendingSeekMs = nil
            seekTiming = nil
            settledSeek = nil
            queuedStart = nil
            dropItem(old)
            IosDsp.shared.reset()
            becomeCurrent(next)
            updateFadeTimer()
            activateSession()
            beginPlaybackTiming(PlaybackTiming(request: request, path: "promoted-next"))
            pausedByInterruption = false
            go()
            updateNowPlayingTiming()
            return true
        }
        let held = (pendingNext?.preparation == preparation ? pendingNext : nil)
            ?? (preparingNextPending?.preparation == preparation ? preparingNextPending : nil)
        guard let pending = held else { return false }
        pendingNext = nil
        preparingNextPending = nil
        playOnMain(
            url: pending.url,
            headers: pending.headers,
            mimeType: pending.mimeType,
            contentLength: pending.contentLength,
            chunkBytes: pending.chunkBytes,
            fileDurationMs: pending.fileDurationMs,
            asked: CACurrentMediaTime(),
            trace: PlaybackTiming(request: request, path: "promoted-pending")
        )
        return true
    }

    private func cancelNextPreparation() {
        preparingNext = nil
        preparingNextPending = nil
        guard let built = preparingNextAsset else { return }
        preparingNextAsset = nil
        built.loader?.cancelAll()
        let asset = built.item.asset
        Self.assetQueue.async { asset.cancelLoading() }
    }

    func clearNext(cancelTransition: Bool) {
        onMain {
            if cancelTransition { self.cancelFade() }
            self.clearNextOnMain()
        }
    }

    private func clearNextOnMain() {
        if let f = fade, !f.swapped { return }
        pendingNext = nil
        cancelNextPreparation()
        nextPreparation = nil
        guard let item = nextItem else { return }
        nextItem = nil
        let pendingRetire = pendingRetireNext === item
        if pendingRetire { pendingRetireNext = nil }
        if joinScheduled != nil { joinScheduled = nil; idle.pause(); idle.automaticallyWaitsToMinimizeStalling = true }
        if parked { idle.removeAllItems(); parked = false }
        else if !pendingRetire { player.remove(item) }
        dropItem(item)
        updateFadeTimer()
    }

    private func dropItem(_ item: AVPlayerItem) {
        loaders.removeValue(forKey: ObjectIdentifier(item))?.cancelAll()
    }

    func pause() { onMain(playIntent: false) { self.pauseOnMain() } }

    private func pauseOnMain() {
        wantsPlayback = false
        if cancelSwap() { swapRefused("canceled by pause") }
        cancelJoin()
        pausedByInterruption = false
        resumeAfterSeek = false
        startAskedAt = nil // a start paused before it sounded is not timed
        player.pause()
        if fade != nil { idle.pause() }
        reportProgress()
        updateNowPlayingTiming()
    }

    func resume() {
        TidalHlsServer.shared.ensureListeningAsync()
        onMain(playIntent: true) {
            self.activateSession()
            // iOS may never announce an interruption's end: from here on the listener wants it playing.
            self.pausedByInterruption = false
            if self.reopening != nil || self.resumeAfterSeek {
                self.wantsPlayback = true
                self.resumeAfterSeek = true
            } else { self.go() }
            self.reportProgress()
        }
    }

    func seekTo(positionMs: Int64, request: IosPlaybackRequest? = nil) {
        onMain {
            self.settledSeek = nil
            if let request {
                self.seekTiming = request
            }
            self.seekOnMain(positionMs: positionMs)
        }
    }

    private func seekOnMain(positionMs: Int64, cancelActiveSwap: Bool = true) {
        endRebuffer("seek")
        if cancelActiveSwap && cancelSwap() { swapRefused("canceled by seek") }
        cancelFade()
        guard let item = player.currentItem, item.status == .readyToPlay else {
            pendingSeekMs = positionMs
            return
        }
        if let loader = loaders[ObjectIdentifier(item)], !loader.precise, loader.flacInfo != nil {
            // The reopen is this seek, made exactly; before the file is in, it lands on the estimate and is put right then.
            if loader.flacOnDisk, fade == nil { return reopenPrecise(item, loader, at: positionMs) }
            loader.estimatedSeek = true
        }
        let time = CMTime(value: positionMs, timescale: 1000)
        // Exact, as ExoPlayer seeks. With any tolerance AVPlayer may place a FLAC with no SEEKTABLE (most addon and
        // downloaded files) by a byte estimate and still report the asked-for time: audio and lyrics land off.
        let tolerance = CMTime.zero
        seekingToMs = positionMs
        lastWatchedPosition = -1 // a seek back is not the tail replaying
        IosDsp.shared.reset()
        reportProgress()
        let request = seekTiming
        if let request { byteTimings.object(forKey: item.asset)?.beginSeek(at: request.uptime) }
        let resumeAtEnd = player.timeControlStatus != .paused || resumeAfterSeek
        seekGeneration &+= 1
        let generation = seekGeneration
        player.seek(to: time, toleranceBefore: tolerance, toleranceAfter: tolerance) { [weak self, weak item] finished in
            DispatchQueue.main.async {
                guard let self, let item, item === self.currentItem, generation == self.seekGeneration else { return }
                self.seekingToMs = nil
                if let request, self.seekTiming === request {
                    let byte = self.byteTimings.object(forKey: item.asset)?.endSeek()
                    let first = byte.map { String(Int(($0.at - request.uptime) * 1000)) } ?? "na"
                    let trace = PlaybackTiming(request: request, path: byte?.range == true ? "range-seek" : self.playbackTiming?.path ?? "seek")
                    self.timing(finished ? "seekLanded" : "seekCancelled", for: trace, extra: " firstByteMs=\(first)")
                    self.seekTiming = nil
                    if finished && resumeAtEnd { self.settledSeek = trace }
                }
                if self.resumeAfterSeek { self.resumeAfterSeek = false; self.go() }
                self.logTiming(self.player)
                nativeLog("AudioEngine: seek landed requested=\(Double(positionMs) / 1000)s currentTime=\(self.player.currentTime().seconds)s")
                if LayaAppIdentity.scheme == "layatest" {
                    self.listener?.onPlaybackDiagnostic(message:
                        "seek completed=\(finished) requestedMs=\(positionMs) actualSeconds=\(item.currentTime().seconds)")
                }
                self.reportProgress()
                self.updateNowPlayingTiming()
            }
        }
    }

    func stop() {
        if !Thread.isMainThread { DispatchQueue.main.async { self.stop() }; return }
        stopOnMain()
    }

    func cancelPendingStart() {
        if !Thread.isMainThread { DispatchQueue.main.async { self.cancelPendingStart() }; return }
        if heldCalls != nil { stopOnMain() }
    }

    private func stopOnMain(replaceDecks: Bool = false) {
        endRebuffer("stopped")
        playGeneration &+= 1 // a track still being built is not started
        heldCalls = nil
        heldPlaybackPaused = false
        preparingPlayAsset?.loader?.cancelAll()
        preparingPlayAsset = nil
        finishRetiringSwapDeck(placePendingNext: false)
        cancelSwap(resume: false)
        pendingNext = nil
        cancelNextPreparation()
        for deck in [player, idle] { deck.pause(); deck.removeAllItems(); deck.volume = appGain }
        fade = nil
        easing = false
        IosTransition.shared.end()
        parked = false
        joinScheduled = nil
        nextPreparation = nil
        for deck in [player, idle] { deck.automaticallyWaitsToMinimizeStalling = true }
        fadeSkipped = false
        rampedSpeed = nil
        transition = Transition()
        EqualizerTuning.fades = false
        updateFadeTimer()
        statusObservation = nil
        currentItem = nil
        nextItem = nil
        loaders.values.forEach { $0.cancelAll() }
        loaders.removeAll()
        fileDurations.removeAllObjects()
        byteTimings.removeAllObjects()
        pendingSeekMs = nil
        seekingToMs = nil
        reopening = nil
        resumeAfterSeek = false
        pausedByInterruption = false
        failedItems.removeAll()
        startAskedAt = nil
        playbackTiming = nil
        seekTiming = nil
        settledSeek = nil
        queuedStart = nil
        stalledAt = nil
        wasPlaying = false
        wantsPlayback = false
        if replaceDecks || player.status == .failed { player = freshDeck(replacing: player) }
        if replaceDecks || idle.status == .failed { idle = freshDeck(replacing: idle) }
    }

    func dismissNowPlaying() {
        artworkTask?.cancel()
        artworkTask = nil
        canvasTask?.cancel()
        canvasTask = nil
        canvasSource = nil
        nowPlayingTrackId = nil
        nowPlaying.removeAll()
        nowPlayingSession.nowPlayingInfoCenter.nowPlayingInfo = nil
        nowPlayingSession.nowPlayingInfoCenter.playbackState = .stopped
        try? AVAudioSession.sharedInstance().setActive(false, options: .notifyOthersOnDeactivation)
    }

    /// Play at the chosen speed (play() alone would reset the rate to 1).
    private func go() {
        wantsPlayback = true
        player.play()
        player.rate = deckRate(player)
        if fade != nil { idle.play(); idle.rate = deckRate(idle) }
    }

    /// What a deck should run at: the listener's speed, with the blend's tempo match on the decks it applies to.
    private func deckRate(_ deck: AVQueuePlayer) -> Float {
        if let f = fade {
            if deck === f.inn { return f.inSpeed }
            if deck === f.out && f.swapped == false { return speed * transition.outRate }
        }
        return skipping ? speed * 4 : speed
    }

    func setSpeed(speed: Float) {
        if !Thread.isMainThread { DispatchQueue.main.async { self.setSpeed(speed: speed) }; return }
        self.speed = speed
        applyRate()
        updateNowPlayingTiming()
    }

    private func applyRate() {
        if player.timeControlStatus != .paused { player.rate = skipping ? speed * 4 : speed }
    }

    private func setSkipping(_ on: Bool) {
        guard on != skipping else { return }
        skipping = on
        applyRate()
    }

    func setEffects(dsp: Bool, skipSilence: Bool) {
        if !Thread.isMainThread {
            DispatchQueue.main.async { self.setEffects(dsp: dsp, skipSilence: skipSilence) }
            return
        }
        EqualizerTuning.dsp = dsp
        EqualizerTuning.onSkipping = { [weak self] on in self?.setSkipping(on) }
        EqualizerTuning.silence.withLock {
            guard $0.enabled != skipSilence else { return }
            $0.enabled = skipSilence
            $0.reset()
        }
        if !skipSilence { setSkipping(false) }
        if EqualizerTuning.wanted { [currentItem, nextItem].forEach { $0.map(EqualizerTap.attach) } }
    }

    func setEqualizer(gainsDb: [KotlinFloat], qs: [KotlinFloat], preampDb: Float, balance: Float) {
        func floats(_ a: [KotlinFloat]) -> [Float] { a.map { $0.floatValue } }
        EqualizerTuning.set(gains: floats(gainsDb), qs: floats(qs), preampDb: preampDb, balance: balance)
        if EqualizerTuning.wanted { [currentItem, nextItem].forEach { $0.map(EqualizerTap.attach) } }
    }

    func setNowPlaying(trackId: String, title: String, artist: String, album: String?, artworkUrl: String?) {
        artworkTask?.cancel()
        let sameTrack = nowPlayingTrackId == trackId
        let canvasKey: String?
        if #available(iOS 26.0, *) { canvasKey = NowPlayingCanvas.key } else { canvasKey = nil }
        let animated = sameTrack ? canvasKey.flatMap { nowPlaying[$0] } : nil
        if !sameTrack {
            canvasTask?.cancel()
            canvasSource = nil
        }
        nowPlayingTrackId = trackId
        nowPlaying = [
            MPMediaItemPropertyTitle: title,
            MPMediaItemPropertyArtist: artist,
            MPNowPlayingInfoPropertyMediaType: MPNowPlayingInfoMediaType.audio.rawValue,
            MPNowPlayingInfoPropertyElapsedPlaybackTime: 0.0,
            MPNowPlayingInfoPropertyPlaybackRate: 0.0,
        ]
        if let canvasKey, let animated { nowPlaying[canvasKey] = animated }
        if let album { nowPlaying[MPMediaItemPropertyAlbumTitle] = album }
        // Fill in duration/position/rate from the player right away: after an
        // automatic advance the new item is already ready, so no status change
        // will come along to do it.
        updateNowPlayingTiming()

        guard let artworkUrl else { return }
        let expectedTitle = title
        // Offline artwork is a plain path (downloads and imports keep covers on disk).
        if artworkUrl.hasPrefix("/") {
            if let image = UIImage(contentsOfFile: artworkUrl) {
                nowPlaying[MPMediaItemPropertyArtwork] = MPMediaItemArtwork(boundsSize: image.size) { _ in image }
                publishNowPlayingInfo()
            }
            return
        }
        fetchArtwork(artworkUrl, letterboxed: false, expectedTitle: expectedTitle)
    }

    func supportsNowPlayingCanvas() -> Bool {
        if #available(iOS 26.0, *) { return NowPlayingCanvas.key != nil }
        return false
    }

    func setNowPlayingCanvas(trackId: String, clipUrl: String?) {
        guard #available(iOS 26.0, *), let key = NowPlayingCanvas.key else { return }
        onMain { [weak self] in
            guard let self, trackId == self.nowPlayingTrackId else { return }
            let remote = clipUrl.flatMap { URL(string: $0) }
            guard remote != self.canvasSource else { return }
            self.canvasTask?.cancel()
            self.canvasSource = remote
            self.nowPlaying.removeValue(forKey: key)
            self.publishNowPlayingInfo()
            guard let remote else { return }
            self.canvasTask = Task { @MainActor [weak self] in
                do {
                    let cover = try await NowPlayingCanvas.artwork(from: remote, key: key)
                    guard !Task.isCancelled, let self,
                          self.nowPlayingTrackId == trackId, self.canvasSource == remote else { return }
                    self.nowPlaying[key] = cover
                    self.publishNowPlayingInfo()
                } catch {
                    if !Task.isCancelled, let self, self.canvasSource == remote, self.nowPlayingTrackId == trackId {
                        self.canvasSource = nil
                    }
                }
            }
        }
    }

    /// The lock screen's cover, square as the app's own: a music video's 16:9 frame (hq720) is cut to its middle square.
    /// An old upload has no hq720; its 4:3 hqdefault stands in, whose picture is the 16:9 band between baked-in bars.
    private func fetchArtwork(_ artworkUrl: String, letterboxed: Bool, expectedTitle: String) {
        guard let url = URL(string: artworkUrl) else { return }
        artworkTask = URLSession.shared.dataTask(with: url) { [weak self] data, response, _ in
            let ok = (response as? HTTPURLResponse).map { (200..<300).contains($0.statusCode) } ?? true
            guard ok, let data, let image = UIImage(data: data) else {
                if !letterboxed, artworkUrl.contains("/hq720.") {
                    let fallback = artworkUrl.replacingOccurrences(of: "/hq720.", with: "/hqdefault.")
                    DispatchQueue.main.async { self?.fetchArtwork(fallback, letterboxed: true, expectedTitle: expectedTitle) }
                }
                return
            }
            let square = Self.squared(image, letterboxed: letterboxed)
            DispatchQueue.main.async {
                guard let self, self.nowPlaying[MPMediaItemPropertyTitle] as? String == expectedTitle else { return }
                self.nowPlaying[MPMediaItemPropertyArtwork] =
                    MPMediaItemArtwork(boundsSize: square.size) { _ in square }
                self.publishNowPlayingInfo()
            }
        }
        artworkTask?.resume()
    }

    /// The centred square of [image]; of a letterboxed 4:3 thumbnail, the square inside its 16:9 band. A cover already
    /// square, near enough, is left as it came.
    private static func squared(_ image: UIImage, letterboxed: Bool) -> UIImage {
        guard let cg = image.cgImage else { return image }
        let w = cg.width, h = cg.height
        let side = letterboxed ? min(h, w * 9 / 16) : min(w, h)
        if side <= 0 || max(w, h) - side <= side / 50 { return image }
        guard let cut = cg.cropping(to: CGRect(x: (w - side) / 2, y: (h - side) / 2, width: side, height: side)) else { return image }
        return UIImage(cgImage: cut, scale: image.scale, orientation: image.imageOrientation)
    }

    func setQueueCapabilities(hasNext: Bool, hasPrevious: Bool) {
        let center = nowPlayingSession.remoteCommandCenter
        center.nextTrackCommand.isEnabled = hasNext
        center.previousTrackCommand.isEnabled = hasPrevious
    }

    // Like and Favorite (bookmark) both stand for the app's one like: whichever the system chooses to draw.
    func setLikeState(available: Bool, liked: Bool) {
        let center = nowPlayingSession.remoteCommandCenter
        for command in [center.likeCommand, center.bookmarkCommand] {
            command.isEnabled = available
            command.isActive = liked
        }
    }

    // MARK: - System volume

    private var volumeObservation: NSKeyValueObservation?
    private lazy var volumeView: MPVolumeView = {
        let v = MPVolumeView(frame: CGRect(x: -2000, y: -2000, width: 100, height: 40)) // offscreen: only its slider is used
        v.alpha = 0.01
        return v
    }()

    func systemVolume() -> Float {
        if volumeObservation == nil {
            volumeObservation = AVAudioSession.sharedInstance().observe(\.outputVolume, options: [.new]) { [weak self] _, change in
                DispatchQueue.main.async { self?.listener?.onVolumeChanged(level: change.newValue ?? 1) }
            }
        }
        return AVAudioSession.sharedInstance().outputVolume
    }

    /// [name, portType (AVAudioSession.Port raw value), sampleRateHz, outputChannels, ioBufferMs] of the current route's first output; the Kotlin bindings don't expose these.
    func outputRoute() -> [String] {
        let session = AVAudioSession.sharedInstance()
        let port = session.currentRoute.outputs.first
        return [port?.portName ?? "", port?.portType.rawValue ?? "",
                String(Int(session.sampleRate)), String(session.outputNumberOfChannels),
                String(Int(session.ioBufferDuration * 1000))]
    }

    func playbackDiagnostics(streamUrl: String?) -> [String] {
        let state = YTMUWGStateDescription(YTMUWGCurrentState())
        let kind = YTMUWGActiveKind()
        let proxy = "app proxy: enabled=\(YTMUWGSettingEnabled()) mode=\(kind.isEmpty ? "none" : kind) state=\(state)"
        guard let streamUrl, let url = URL(string: streamUrl) else { return [proxy] }
        return [proxy] + TidalHlsServer.shared.diagnostics(for: url)
    }

    func setCacheLimit(bytes: Int64) { StreamCache.shared.setCap(bytes) }
    func clearCache() {
        StreamCache.shared.clear()
        HlsAssembly.clearAll()
    }

    /// The app's own level ("In-app volume"): each deck's volume is this times its own swap fade. Crossfades run in the taps.
    private var appGain: Float = 1

    func setAppVolume(level: Float) {
        appGain = level
        player.volume = appGain
        if swapItem == nil { idle.volume = appGain }
    }

    func setSystemVolume(level: Float) {
        // The slider only exists once the view is in a window.
        if volumeView.superview == nil {
            let scene = UIApplication.shared.connectedScenes.compactMap { $0 as? UIWindowScene }.first
            (scene?.windows.first(where: \.isKeyWindow) ?? scene?.windows.first)?.addSubview(volumeView)
        }
        (volumeView.subviews.first { $0 is UISlider } as? UISlider)?.value = level
    }

    // MARK: - Items

    /// Without this, AVFoundation places a seek in a FLAC with no SEEKTABLE (most addon and downloaded files) by a byte
    /// estimate, seconds out, while reporting the asked-for time: audio, lyrics and seekbar part ways. With it, it scans
    /// the frames first and seeks exactly; that scan reads the whole file, so it is only asked for once the file is all
    /// on disk. Measured on a no-SEEKTABLE FLAC through a resource loader: -2 s to +4 s off without, under 30 ms with.
    private static let precise: [String: Any] = [AVURLAssetPreferPreciseDurationAndTimingKey: true]

    private struct Built {
        let item: AVPlayerItem
        let loader: ChunkedResourceLoader?
        var bytes: PlaybackByteTiming? = nil
    }

    /// An item for [url] and the loader serving it, touching no engine state: safe on any thread.
    private static func build(url: String, headers: [String: String], mimeType: String,
                              contentLength: Int64, chunkBytes: Int64, fastProxyOpening: Bool = false) -> Built? {
        guard let source = URL(string: url) else { return nil }
        if let resolved = TidalHlsServer.shared.reviveIfOwned(source) {
            let bytes = PlaybackByteTiming()
            TidalHlsServer.shared.observeFirstByte(for: resolved, timing: bytes)
            let item = AVPlayerItem(url: resolved)
            item.preferredForwardBufferDuration = 30
            return Built(item: item, loader: nil, bytes: bytes)
        }
        // A downloaded or imported file: AVFoundation reads it directly.
        if source.isFileURL {
            let flac = (try? FileHandle(forReadingFrom: source))
                .map { h in defer { try? h.close() }; return h.readData(ofLength: 4) == Data("fLaC".utf8) } ?? false
            let item = AVPlayerItem(asset: AVURLAsset(url: source, options: flac ? Self.precise : nil))
            item.preferredForwardBufferDuration = 30
            return Built(item: item, loader: nil)
        }
        let loader = ChunkedResourceLoader(
            source: source,
            headers: headers,
            mimeType: mimeType,
            knownLength: contentLength > 0 ? contentLength : nil,
            chunkBytes: max(64 * 1024, chunkBytes),
            fastProxyOpening: fastProxyOpening
        )
        // A FLAC already fetched whole (a replay) is precise from the start; one still downloading is reopened later.
        loader.precise = StreamCache.shared.isCompleteFlac(source)
        let asset = AVURLAsset(url: loader.proxyURL, options: loader.precise ? Self.precise : nil)
        asset.resourceLoader.setDelegate(loader, queue: loader.queue)
        let item = AVPlayerItem(asset: asset)
        item.preferredForwardBufferDuration = 30
        return Built(item: item, loader: loader, bytes: loader.byteTiming)
    }

    /// The engine taking on a built item: its taps and its loader. Main thread.
    private func adopt(_ built: Built) -> AVPlayerItem {
        prepare(built.item)
        if let bytes = built.bytes { byteTimings.setObject(bytes, forKey: built.item.asset) }
        if let loader = built.loader { adopt(loader, for: built.item) }
        return built.item
    }

    /// The precise copy of the playing item while it takes over (see reopenPrecise).
    private var reopening: AVPlayerItem?
    /// Paused for a reopen: playback goes on once its seek lands.
    private var resumeAfterSeek = false

    /// Replaces the playing FLAC [item] with the same stream reopened precisely, now its file is all on disk, at [ms].
    private func reopenPrecise(_ item: AVPlayerItem, _ loader: ChunkedResourceLoader, at ms: Int64) {
        let fresh = loader.reopened()
        fresh.precise = true
        let asset = AVURLAsset(url: fresh.proxyURL, options: Self.precise)
        asset.resourceLoader.setDelegate(fresh, queue: fresh.queue)
        let new = AVPlayerItem(asset: asset)
        new.preferredForwardBufferDuration = item.preferredForwardBufferDuration
        prepare(new)
        adopt(fresh, for: new)
        byteTimings.setObject(fresh.byteTiming, forKey: asset)
        nativeLog("AudioEngine: reopening the FLAC with precise timing at \(Double(ms) / 1000)s")
        reopening = new
        resumeAfterSeek = wantsPlayback && !pausedByInterruption
        player.pause() // nothing plays from 0 before the seek below lands
        player.insert(new, after: item)
        player.advanceToNextItem() // currentItemChanged hands it the seek
        pendingSeekMs = ms
        seekingToMs = ms
    }

    private func adopt(_ loader: ChunkedResourceLoader, for item: AVPlayerItem) {
        loader.observeTerminalFailure { [weak self, weak item] status in
            DispatchQueue.main.async {
                guard let self, let item else { return }
                let message = status > 0 ? "Stream failed (HTTP \(status))" : "Stream failed (transport code \(status))"
                self.fail(item, message: message, httpStatus: status > 0 ? Int32(status) : 0)
            }
        }
        loaders[ObjectIdentifier(item)] = loader
    }

    /// The playing item can't go on. AVQueuePlayer would quietly move to the queued next track
    /// (a skip nobody asked for), so the queue is held here and Kotlin decides: retry, or move on.
    /// A queued item's failure is left for when it becomes current.
    private func fail(_ item: AVPlayerItem, message: String, httpStatus: Int32, reportedError: Error? = nil) {
        guard item === currentItem else { return }
        // AVFoundation reads some fragmented MP4s as twice their length (see ChunkedResourceLoader.durationHint), so
        // the real end arrives as a failure. That is the track ending, not breaking: move on rather than retry it.
        // Nothing is retried or moved on from while paused: either would start playing. Kotlin keeps the place for Play.
        if !shouldSound || (player.status == .failed && !atStatedEnd(item)) {
            return reloadDecks(replaceBoth: false)
        }
        if atStatedEnd(item) { return endByHint(item, reason: "failure near end") }
        guard failedItems.insert(ObjectIdentifier(item)).inserted else { return }
        if let asked = startAskedAt {
            startAskedAt = nil
            if let trace = playbackTiming { timing("failed", for: trace, extra: " httpStatus=\(httpStatus)") }
            loaders[ObjectIdentifier(item)]?.logStartupRequests(phase: "failed", elapsedMs: Int((CACurrentMediaTime() - asked) * 1000),
                                                                waitingReason: startupWaitingReason ?? "none reported", final: true)
        }
        let detail = failureDetail(item, reportedError: reportedError)
        if LayaAppIdentity.scheme == "layatest" {
            let ns = item.error as NSError?
            let under = ns?.userInfo[NSUnderlyingErrorKey] as? NSError
            listener?.onPlaybackDiagnostic(message:
                "native playback error code=\(ns?.code ?? 0) underlyingCode=\(under?.code ?? 0) httpStatus=\(httpStatus)")
        }
        nativeLog("AudioEngine: item failed: \(message) \(detail) mime=\(loaders[ObjectIdentifier(item)]?.mimeType ?? "?") log=\(item.errorLog()?.events.last.map { "\($0.errorStatusCode) \($0.errorDomain)" } ?? "-")", warn: true)
        cancelSwap()
        cancelFade()
        clearNextOnMain()
        player.pause()
        // The detail rides along in the message: it reaches the shared TrackLog (and so a user's exported log), where
        // a bare "The operation couldn't be completed. (0)" said nothing about what broke. Only ever logged.
        listener?.onError(message: "\(message) \(detail)", httpStatus: httpStatus)
    }

    /// The error codes under AVFoundation's generic message, what the loader saw on the wire, and memory left.
    private func failureDetail(_ item: AVPlayerItem, reportedError: Error? = nil) -> String {
        // Free-form system errors and AVPlayer error comments may include a signed stream URL.
        let ns = (item.error ?? reportedError) as NSError?
        let under = ns?.userInfo[NSUnderlyingErrorKey] as? NSError
        let loader = loaders[ObjectIdentifier(item)]
        let at = item.currentTime().seconds
        return "[\(ns?.domain ?? "-") \(ns?.code ?? 0) / \(under?.domain ?? "-") \(under?.code ?? 0)]"
            + " at=\(at.isFinite ? String(format: "%.1f", at) : "?")s"
            + " length=\(loader?.knownLength.map(String.init) ?? "?")"
            + (loader.map { " \($0.diagnostics)" } ?? "")
            + " free=\(os_proc_available_memory() / 1_048_576)MB"
    }

    private func hasFailed(_ item: AVPlayerItem) -> Bool {
        !atStatedEnd(item) && (item.status == .failed || item.error != nil || failedItems.contains(ObjectIdentifier(item)))
    }

    /// Within the last seconds of a confirmed length (the stream's stated length, or a finite native length after the
    /// whole file has been delivered). If the position cannot be confirmed near the end, treat the error as a failure.
    private func atStatedEnd(_ item: AVPlayerItem) -> Bool {
        if item === currentItem, pendingSeekMs != nil || seekingToMs != nil { return false }
        return PlaybackDuration.isFailureNearEnd(
            position: item.currentTime().seconds,
            exactDuration: confirmedDuration(of: item),
            nativeDuration: item.duration.seconds,
            deliveredEnd: loaders[ObjectIdentifier(item)]?.deliveredEnd ?? false
        )
    }

    /// Twice a second, independent of the periodic observer (which goes quiet when playback stalls): a track whose
    /// clock has reached its end but that AVPlayer never ends (it misjudged the length and waits for bytes that don't
    /// exist, or keeps replaying its tail) is ended here. Any source; the stated length (dur=) is handled in reportProgress.
    private func checkStuckEnd() {
        logStartupCheckpoint()
        materializeNextIfDue()
        // A FLAC seeked while it downloaded plays from AVFoundation's estimate: once the file is in, reopen it where the
        // timeline (and the lyrics) say it is, so the audio comes back to them.
        if let item = currentItem, item === player.currentItem, fade == nil, seekingToMs == nil, item.status == .readyToPlay,
           let loader = loaders[ObjectIdentifier(item)], loader.estimatedSeek, loader.flacOnDisk {
            return reopenPrecise(item, loader, at: Int64(item.currentTime().seconds * 1000))
        }
        guard let item = player.currentItem, item === currentItem, pendingSeekMs == nil, seekingToMs == nil, fade == nil,
              player.timeControlStatus != .paused else { stuckAt = -1; lastWatchedPosition = -1; return }
        let position = player.currentTime().seconds
        let duration = streamDuration(of: item)
        guard position.isFinite, duration.isFinite, duration > 0 else { return }
        let delivered = loaders[ObjectIdentifier(item)]?.deliveredEnd ?? (item.asset is AVURLAsset)
        // The tail replaying: the clock jumping back near the end with nobody seeking.
        let replaying = delivered && lastWatchedPosition >= duration - 10 && position < lastWatchedPosition - 0.5
        lastWatchedPosition = position
        if replaying {
            nativeLog("AudioEngine: tail replaying (back to \(position)s of \(duration)s); ending the track")
            stuckAt = -1
            return endByHint(item, reason: "tail replay")
        }
        // Past the end only by a length the stream states exactly (dur=, or FLAC's STREAMINFO); AVFoundation's own
        // estimate can be short or long, so it never cuts a track by itself.
        // AVPlayer owns a healthy boundary. Manually advance only if it overruns a corrected endpoint
        // or if its clock has stopped near the end of a supplied file.
        let endpoint = configurePlaybackEnd(for: item)
        let overrun = endpoint.map { position > $0 + 0.15 } ?? false
        let atEnd = delivered && position >= duration - 2
        guard overrun || atEnd else { stuckAt = -1; return }
        if overrun || (abs(position - stuckAt) <= 0.05 && CACurrentMediaTime() - stuckSince > 1.5) {
            nativeLog("AudioEngine: \(overrun ? "past" : "stuck at") the end (\(position)s of \(duration)s, \(player.timeControlStatus.rawValue)); ending the track")
            stuckAt = -1
            return endByHint(item, reason: overrun ? "endpoint overrun" : "clock stopped near end")
        }
        if abs(position - stuckAt) > 0.05 { stuckAt = position; stuckSince = CACurrentMediaTime() }
    }

    private func confirmedDuration(of item: AVPlayerItem) -> Double? {
        let local = (item.asset as? AVURLAsset)?.url.isFileURL == true
        return PlaybackDuration.confirmedDuration(exact: exactDuration(of: item), native: item.duration.seconds,
                                                  isPlaylistOrLocal: isHls(item) || local)
    }

    /// The track's length as its source states it, when one does: googlevideo's dur=, or a FLAC's STREAMINFO.
    private func exactDuration(of item: AVPlayerItem, nativeDuration: Double? = nil) -> Double? {
        if let file = fileDurations.object(forKey: item.asset),
           !file.estimated || PlaybackDuration.correctsDoubledTimeline(native: nativeDuration ?? item.duration.seconds, file: file.seconds) {
            return file.seconds
        }
        guard let loader = loaders[ObjectIdentifier(item)] else { return nil }
        if let hint = loader.durationHint, hint.isFinite, hint > 0 { return hint }
        if let f = loader.flacInfo, f.totalSamples > 0, f.sampleRate > 0 { return Double(f.totalSamples) / Double(f.sampleRate) }
        return nil
    }

    private static func fileDuration(for asset: AVAsset, savedMs: Int64) -> FileDuration? {
        guard let asset = asset as? AVURLAsset, asset.url.isFileURL else { return nil }
        if savedMs > 0 {
            return FileDuration(seconds: Double(savedMs) / 1000, estimated: false)
        }
        guard asset.url.pathExtension.lowercased() == "m4a", let seconds = PlaybackDuration.estimateAAC(in: asset.url) else { return nil }
        return FileDuration(seconds: seconds, estimated: true)
    }

    private func readFileDuration(for item: AVPlayerItem, savedMs: Int64) {
        let asset = item.asset
        if savedMs > 0 {
            if let file = Self.fileDuration(for: asset, savedMs: savedMs) {
                fileDurations.setObject(file, forKey: asset)
            }
            return
        }
        guard let urlAsset = asset as? AVURLAsset, urlAsset.url.isFileURL, urlAsset.url.pathExtension.lowercased() == "m4a" else { return }
        DispatchQueue.global(qos: .utility).async { [weak self, weak asset] in
            guard let asset, let file = Self.fileDuration(for: asset, savedMs: 0) else { return }
            DispatchQueue.main.async { [weak self, weak asset] in
                guard let self, let asset, let current = self.currentItem, current.asset === asset else { return }
                self.fileDurations.setObject(file, forKey: asset)
                self.configurePlaybackEnd(for: current)
                self.reportProgress()
                self.updateNowPlayingTiming()
            }
        }
    }

    @discardableResult
    private func configurePlaybackEnd(for item: AVPlayerItem, nativeDuration: Double? = nil, beforeInsertion: Bool = false) -> Double? {
        let native = nativeDuration ?? item.duration.seconds
        guard let end = PlaybackDuration.endpoint(native: native, known: exactDuration(of: item, nativeDuration: native)) else { return nil }
        let boundary = CMTime(seconds: end, preferredTimescale: 1000)
        if item.forwardPlaybackEndTime != boundary {
            item.forwardPlaybackEndTime = boundary
            nativeLog(String(format: "AudioEngine: corrected duration from %.3fs to %.3fs (%@)%@",
                             native, end, fileDurations.object(forKey: item.asset) == nil ? "stream" : "file",
                             beforeInsertion ? " before queue insertion" : ""))
        }
        return end
    }

    /// [item] has played the whole of its stated length: on to the queued track as a natural end would.
    private func endByHint(_ item: AVPlayerItem, reason: String) {
        guard item === currentItem else { return }
        if let f = fade, !f.swapped, player.status != .failed, idle.status != .failed { return finishFade(f) }
        cancelFade()
        nativeLog("AudioEngine: track over at \(item.currentTime().seconds)s (reason=\(reason), parked=\(parked), next=\(nextItem != nil), held=\(pendingNext != nil))")
        // No forced build of a next track not yet placed: that would put an asset creation back on main. Kotlin
        // starts the next track from onEnded below instead (a short gap rather than a gapless join, in this rare case).
        if parked, idle.status != .failed { return handOverNow(oldItem: item) }
        if let next = nextItem, player.status != .failed, player.currentItem === item, player.items().contains(next) {
            player.advanceToNextItem()
            if player.currentItem !== item { currentItemChanged(from: item) }
            return
        }
        if nextItem != nil { clearNextOnMain() }
        player.pause()
        currentItem = nil
        dropItem(item)
        listener?.onEnded()
    }

    private func prepare(_ item: AVPlayerItem) {
        // A new item may sit at the address of one that failed and was freed: it has not failed itself.
        failedItems.remove(ObjectIdentifier(item))
        item.audioTimePitchAlgorithm = .spectral
        if EqualizerTuning.wanted { EqualizerTap.attach(to: item) }
    }

    /// Point the status observation and the end/fail notifications at [item].
    private func becomeCurrent(_ item: AVPlayerItem) {
        currentItem = item
        currentItemSounded = false
        // The loader dispatches back to main, after the caller reports the queue advance to Kotlin.
        loaders[ObjectIdentifier(item)]?.replayTerminalFailure()
        lastWatchedPosition = -1
        stuckAt = -1
        IosDsp.shared.setCurrent(key: Self.key(of: item))
        seekingToMs = nil
        // .initial: a queued item is usually ready before it becomes current.
        statusObservation = item.observe(\.status, options: [.initial, .new]) { [weak self] item, _ in
            DispatchQueue.main.async {
                guard let self, item === self.currentItem else { return }
                switch item.status {
                case .readyToPlay:
                    // This deck supplies audio only. A muxed fallback can have a picture;
                    // the independent picture player is created only for a visible surface.
                    for track in item.tracks where track.assetTrack?.mediaType == .video && track.isEnabled {
                        track.isEnabled = false
                    }
                    self.configurePlaybackEnd(for: item)
                    if let ms = self.pendingSeekMs {
                        self.pendingSeekMs = nil
                        self.seekOnMain(positionMs: ms, cancelActiveSwap: false)
                    }
                    self.updateNowPlayingTiming()
                    self.reportAudioFormat(item)
                case .failed:
                    self.fail(item, message: "Playback failed", httpStatus: 0)
                default:
                    break
                }
            }
        }
    }

    /// What the decoder was handed, for the player's nerd stats (codec, rate, channels, bitrate).
    private func reportAudioFormat(_ item: AVPlayerItem) {
        guard let track = item.tracks.first(where: { $0.assetTrack?.mediaType == .audio })?.assetTrack,
              let desc = (track.formatDescriptions as? [CMFormatDescription])?.first,
              let asbd = CMAudioFormatDescriptionGetStreamBasicDescription(desc)?.pointee else { return }
        let mime: String?
        switch CMFormatDescriptionGetMediaSubType(desc) {
        case kAudioFormatMPEG4AAC: mime = "audio/mp4a-latm"
        case kAudioFormatAppleLossless: mime = "audio/alac"
        case kAudioFormatFLAC: mime = "audio/flac"
        case kAudioFormatOpus: mime = "audio/opus"
        case kAudioFormatMPEGLayer3: mime = "audio/mpeg"
        default: mime = nil
        }
        var rate = Int32(asbd.mSampleRate), channels = Int32(asbd.mChannelsPerFrame), bits = Int32(asbd.mBitsPerChannel)
        var kbps = Int32(track.estimatedDataRate / 1000)
        let loader = loaders[ObjectIdentifier(item)]
        if let flac = loader?.flacInfo {
            // The decoder's description of FLAC carries no depth; the file's own STREAMINFO does.
            rate = Int32(flac.sampleRate); channels = Int32(flac.channels); bits = Int32(flac.bitDepth)
        } else if mime == "audio/alac" {
            // ALAC states the source depth in the format flags (1=16, 2=20, 3=24, 4=32).
            bits = [1: 16, 2: 20, 3: 24, 4: 32][Int32(asbd.mFormatFlags)] ?? 0
        }
        // Lossless average bitrate = bytes served over runtime, measured here rather than claimed by an addon.
        if let length = loader?.streamLength {
            let seconds = loader?.flacInfo.map { Double($0.totalSamples) / Double(max($0.sampleRate, 1)) } ?? item.duration.seconds
            if seconds.isFinite, seconds > 0 { kbps = Int32(Double(length) * 8 / seconds / 1000) }
        }
        listener?.onAudioFormat(mimeType: mime, sampleRateHz: rate, channels: channels, bitDepth: bits, bitrateKbps: kbps)
    }

    private func currentItemChanged(from old: AVPlayerItem?) {
        let now = player.currentItem
        if let old, old !== currentItem { return }
        if old !== now {
            let error = old?.error as NSError?
            nativeLog("AudioEngine: item changed (old at \(old?.currentTime().seconds ?? -1)s status=\(old?.status.rawValue ?? -1) error=\(error?.domain ?? "-") \(error?.code ?? 0), next=\(now != nil && now === nextItem), parked=\(parked))")
        }
        if let fresh = reopening, now === fresh {
            // The same track reopened precisely (reopenPrecise), not the next one.
            reopening = nil
            if let old { dropItem(old) }
            becomeCurrent(fresh) // its status observer makes the pending seek once it is ready
            seekingToMs = pendingSeekMs
            return
        }
        if let old, old !== now, old === currentItem, player.status == .failed || (hasFailed(old) && !shouldSound) {
            return fail(old, message: "Playback deck failed", httpStatus: 0)
        }
        if let old, old !== now, old === currentItem, hasFailed(old) {
            // The queue moved past a track that broke rather than ended. Undo that and let Kotlin recover it.
            cancelFade()
            if let now, now === nextItem { player.remove(now); dropItem(now); nextItem = nil } else { clearNextOnMain() }
            player.pause()
            let detail = failureDetail(old) // before dropItem takes the loader's record with it
            dropItem(old)
            if failedItems.insert(ObjectIdentifier(old)).inserted {
                listener?.onError(message: "Playback stopped \(detail)", httpStatus: 0)
            }
            return
        }
        if let old, old !== now {
            dropItem(old)
        }
        guard let now else {
            // Queue ran dry: the last item ended (or everything was removed by stop()).
            if old != nil && currentItem != nil {
                if let f = fade { return finishFade(f) } // the track ran out under its own fade
                if parked { return handOverNow() } // no fade happened: the parked track starts now
                currentItem = nil
                listener?.onEnded()
            }
            return
        }
        if now === nextItem {
            let position = now.currentTime().seconds
            let buffered = now.loadedTimeRanges.map(\.timeRangeValue).first {
                $0.start.seconds <= position && CMTimeRangeGetEnd($0).seconds > position
            }.map { CMTimeRangeGetEnd($0).seconds - position } ?? 0
            let playing = player.timeControlStatus == .playing
            queuedStart = playing ? nil : (ObjectIdentifier(now), CACurrentMediaTime())
            nativeLog(String(format: "AudioEngine: queued transition position=%.3fs buffered=%.3fs ready=%@ playing=%@ waiting=%@",
                             position, buffered, now.isPlaybackLikelyToKeepUp ? "true" : "false",
                             playing ? "true" : "false", player.reasonForWaitingToPlay?.rawValue ?? "none"))
            IosDsp.shared.reset()
            let prep = nextPreparation ?? 0
            nextItem = nil
            nextPreparation = nil
            endRebuffer("advanced")
            beginAutomaticTiming(now)
            seekTiming = nil
            settledSeek = nil
            becomeCurrent(now)
            currentItemSounded = playing
            listener?.onAdvancedToNext(preparation: prep)
            reportProgress()
        }
    }

    /// The stream's stated length when it has one (googlevideo's dur=, a FLAC's STREAMINFO), else AVFoundation's,
    /// which for a FLAC opened without precise timing is an estimate: the seekbar's scale.
    private func streamDuration(of item: AVPlayerItem) -> Double {
        exactDuration(of: item) ?? item.duration.seconds
    }

    private func beginAutomaticTiming(_ item: AVPlayerItem) {
        let request = IosPlaybackRequest(id: UUID().uuidString, uptime: ProcessInfo.processInfo.systemUptime)
        beginPlaybackTiming(PlaybackTiming(request: request, path: isHls(item) ? "hls" : "gapless"))
    }

    private func reportProgress() {
        guard let item = player.currentItem else { return }
        let position = (seekingToMs ?? pendingSeekMs).map { Double($0) / 1000 } ?? player.currentTime().seconds
        let duration = streamDuration(of: item)
        let isPlaying = player.timeControlStatus == .playing
        let isBuffering = player.timeControlStatus == .waitingToPlayAtSpecifiedRate
        if isPlaying { currentItemSounded = true }
        wasPlaying = isPlaying || isBuffering
        listener?.onProgress(
            positionMs: position.isFinite ? Int64(position * 1000) : 0,
            durationMs: duration.isFinite ? Int64(duration * 1000) : 0,
            isPlaying: isPlaying,
            isBuffering: isBuffering
        )
    }


    // MARK: - Source swap

    /// The other copy of the playing track (a better source landing mid-song), loading and cued on the idle deck.
    private var swapItem: AVPlayerItem?
    private var swapObservation: NSKeyValueObservation?
    private var preparingSwap = false
    private var preparingSwapAsset: Built?
    private var swapRetireTimer: Timer?
    private var retiringSwapDeck: AVQueuePlayer?
    private var pendingRetireNext: AVPlayerItem?
    private var swapGen = 0
    private var swapMinRemainingSec: Double = 0
    private var currentItemSounded = false
    private static let swapAssetQueue = DispatchQueue(label: "laya.swap-asset", qos: .userInitiated)
    private static let swapBuildTimeout: TimeInterval = 4
    private static let swapReadyTimeout: TimeInterval = 8
    private static let swapGuardedReadyTimeout: TimeInterval = 15

    /// Replaces the playing track with another copy of it, at the same position, without stopping the audio: the copy
    /// loads and seeks on the idle deck while the old one keeps playing, starts on the clock at the moment the old one
    /// reaches the same point, and takes over with a short crossfade (Android's smoothSwapCurrentTrackVersion).
    /// Gives up quietly (the old copy plays on) if anything gets in the way: a seek, a pause, a blend, a stop.
    func swapCurrent(url: String, headers: [String: String], mimeType: String, contentLength: Int64, chunkBytes: Int64, minRemainingMs: Int64) {
        onMain { self.swapOnMain(url: url, headers: headers, mimeType: mimeType, contentLength: contentLength, chunkBytes: chunkBytes, minRemainingMs: minRemainingMs) }
    }

    func cancelPendingSwap() {
        onMain {
            if self.cancelSwap(resume: true) {
                self.swapRefused("canceled by caller")
            }
        }
    }

    private func isCurrentItemUnheard(_ item: AVPlayerItem) -> Bool {
        !currentItemSounded && player.timeControlStatus != .playing &&
            (item.status == .unknown || (item.currentTime().seconds.isFinite && item.currentTime().seconds <= 0.05))
    }

    private func hasRemainingForSwap(_ referenceItem: AVPlayerItem, atPositionSec overridePos: Double? = nil) -> Bool {
        guard swapMinRemainingSec > 0 else { return true }
        let duration = streamDuration(of: referenceItem)
        let position = overridePos ?? (seekingToMs ?? pendingSeekMs).map { Double($0) / 1000 } ?? player.currentTime().seconds
        guard duration.isFinite, duration > 0, position.isFinite else { return false }
        return duration - position >= swapMinRemainingSec
    }

    private func abortSwapIfTooCloseToEnd() {
        guard swapMinRemainingSec > 0, swapItem != nil || preparingSwap,
              let old = currentItem, player.currentItem === old,
              !isCurrentItemUnheard(old) else { return }
        let duration = streamDuration(of: old)
        let position = (seekingToMs ?? pendingSeekMs).map { Double($0) / 1000 } ?? player.currentTime().seconds
        guard duration.isFinite, duration > 0, position.isFinite,
              duration - position < swapMinRemainingSec else { return }
        if cancelSwap() {
            swapRefusedAtEnd()
        }
    }

    private func swapOnMain(url: String, headers: [String: String], mimeType: String, contentLength: Int64, chunkBytes: Int64, minRemainingMs: Int64) {
        cancelSwap()
        swapMinRemainingSec = Double(max(0, minRemainingMs)) / 1000
        // Allow preparation while the opening copy is still unheard: if the better source opens first, it takes over
        // immediately at 0 s (or pendingSeekMs) instead of waiting on a stalled YouTube proxy fetch; if the opening
        // copy starts sounding first, swapAlign crossfades at the live playhead as usual.
        guard fade == nil, joinScheduled == nil, let old = currentItem, player.currentItem === old, old.status != .failed
        else { return swapRefused("skipped") }
        if !isCurrentItemUnheard(old) && !hasRemainingForSwap(old) {
            return swapRefusedAtEnd()
        }
        let gen = swapGen
        preparingSwap = true
        Self.swapAssetQueue.async { [weak self, weak old] in
            let began = CACurrentMediaTime()
            let built = Self.build(url: url, headers: headers, mimeType: mimeType,
                                   contentLength: contentLength, chunkBytes: chunkBytes)
            let elapsedMs = Int((CACurrentMediaTime() - began) * 1000)
            DispatchQueue.main.async {
                guard let self, gen == self.swapGen else {
                    built?.loader?.cancelAll()
                    return
                }
                nativeLog("AudioEngine: source swap asset built in \(elapsedMs) ms off main")
                guard let built, let old, self.currentItem === old, self.player.currentItem === old,
                      old.status != .failed, self.fade == nil, self.joinScheduled == nil else {
                    built?.loader?.cancelAll()
                    self.preparingSwap = false
                    self.materializeNextIfDue()
                    return self.swapRefused("dropped during preparation; staying on the playing copy")
                }
                self.preparingSwapAsset = built
                let readyTimeout = self.swapMinRemainingSec > 0 ? Self.swapGuardedReadyTimeout : Self.swapReadyTimeout
                DispatchQueue.main.asyncAfter(deadline: .now() + readyTimeout) { [weak self] in
                    guard let self, self.swapGen == gen, self.preparingSwapAsset != nil || self.swapItem != nil else { return }
                    self.cancelSwap()
                    self.swapRefused("did not become ready to switch in time; staying on the playing copy", warn: true)
                }
                self.gateFlac(built, patient: true) { [weak self, weak old] result in
                    guard let self, self.swapGen == gen else { return }
                    self.preparingSwap = false
                    self.preparingSwapAsset = nil
                    guard case .ready = result, let old, self.currentItem === old, self.player.currentItem === old,
                          old.status != .failed, self.fade == nil, self.joinScheduled == nil else {
                        built.loader?.cancelAll()
                        self.materializeNextIfDue()
                        return self.swapRefused("opening copy unavailable; staying on the playing copy")
                    }
                    if !self.isCurrentItemUnheard(old) && !self.hasRemainingForSwap(old) {
                        built.loader?.cancelAll()
                        self.materializeNextIfDue()
                        return self.swapRefusedAtEnd()
                    }
                    self.insertSwap(built, generation: gen)
                }
            }
        }
        DispatchQueue.main.asyncAfter(deadline: .now() + Self.swapBuildTimeout) { [weak self] in
            guard let self, self.swapGen == gen, self.preparingSwap, self.preparingSwapAsset == nil else { return }
            self.cancelSwap()
            self.swapRefused("asset preparation timed out; staying on the playing copy", warn: true)
        }
    }

    private func insertSwap(_ built: Built, generation gen: Int) {
        let began = CACurrentMediaTime()
        if idle.status == .failed { idle = freshDeck(replacing: idle) }
        let item = adopt(built)
        let adoptedAt = CACurrentMediaTime()
        finishRetiringSwapDeck(placePendingNext: false)
        clearNextOnMain() // Kotlin queues it again once the swap is in
        swapItem = item
        let deck = idle
        deck.removeAllItems()
        deck.volume = 0
        let clearedAt = CACurrentMediaTime()
        deck.insert(item, after: nil)
        deck.pause()
        let elapsedMs = Int((CACurrentMediaTime() - began) * 1000)
        let adoptMs = Int((adoptedAt - began) * 1000)
        let clearMs = Int((clearedAt - adoptedAt) * 1000)
        nativeLog("AudioEngine: source swap attached to idle deck in \(elapsedMs) ms (adopt \(adoptMs) ms, clear \(clearMs) ms)", warn: elapsedMs >= 500)
        swapObservation = item.observe(\.status, options: [.initial, .new]) { [weak self] item, _ in
            DispatchQueue.main.async {
                guard let self, gen == self.swapGen else { return }
                if item.status == .readyToPlay {
                    self.swapObservation = nil
                    if let old = self.currentItem, self.player.currentItem === old, self.isCurrentItemUnheard(old) {
                        self.swapTakeOverUnopened(deck, item, gen)
                    } else if let old = self.currentItem, self.player.currentItem === old, !self.hasRemainingForSwap(old) {
                        self.cancelSwap()
                        self.swapRefusedAtEnd()
                    } else {
                        self.swapAlign(item, deck, gen, attempt: 0)
                    }
                } else if item.status == .failed {
                    self.cancelSwap()
                    self.swapRefused("failed to load; staying on the playing copy", warn: true)
                }
            }
        }
    }

    /// Takes over immediately when the better source became ready while the opening copy has still never sounded.
    private func swapTakeOverUnopened(_ deck: AVQueuePlayer, _ item: AVPlayerItem, _ gen: Int) {
        guard gen == swapGen, swapItem === item, let old = currentItem, player.currentItem === old else { return }
        if !isCurrentItemUnheard(old) {
            if !hasRemainingForSwap(old) {
                cancelSwap()
                return swapRefusedAtEnd()
            }
            return swapAlign(item, deck, gen, attempt: 0)
        }
        let targetSeekMs = pendingSeekMs ?? seekingToMs
        if let seekMs = targetSeekMs, seekMs > 0, !hasRemainingForSwap(item, atPositionSec: Double(seekMs) / 1000) {
            cancelSwap()
            return swapRefusedAtEnd()
        }
        if let seekMs = targetSeekMs {
            // Keep pendingSeekMs intact until takeover commits, so if the opening item becomes ready first it still seeks.
            deck.seek(to: CMTime(seconds: Double(seekMs) / 1000, preferredTimescale: 1000),
                      toleranceBefore: .zero, toleranceAfter: .zero) { [weak self] _ in
                DispatchQueue.main.async {
                    guard let self, gen == self.swapGen, self.swapItem === item else { return }
                    self.finishUnopenedSwap(deck, item, gen, soughtMs: seekMs)
                }
            }
            return
        }
        finishUnopenedSwap(deck, item, gen, soughtMs: nil)
    }

    private func finishUnopenedSwap(_ deck: AVQueuePlayer, _ item: AVPlayerItem, _ gen: Int, soughtMs: Int64?) {
        guard gen == swapGen, swapItem === item, let oldItem = currentItem, player.currentItem === oldItem else { return }
        if !isCurrentItemUnheard(oldItem) {
            if !hasRemainingForSwap(oldItem) {
                cancelSwap()
                return swapRefusedAtEnd()
            }
            return swapAlign(item, deck, gen, attempt: 0)
        }
        if let seekMs = soughtMs ?? pendingSeekMs ?? seekingToMs, seekMs > 0,
           !hasRemainingForSwap(item, atPositionSec: Double(seekMs) / 1000) {
            cancelSwap()
            return swapRefusedAtEnd()
        }
        if listener?.canCommitSourceSwap() == false {
            cancelSwap()
            return swapRefused("no longer eligible; staying on the playing copy")
        }
        if soughtMs != nil, pendingSeekMs == soughtMs {
            pendingSeekMs = nil
        }
        swapItem = nil
        swapObservation = nil
        let out = player
        let wasPausedForReopen = resumeAfterSeek
        resumeAfterSeek = false
        let paused = out.timeControlStatus == .paused && !wasPausedForReopen
        player = deck
        idle = out
        deck.volume = appGain
        IosDsp.shared.reset()
        becomeCurrent(item)
        dropItem(oldItem)
        out.pause()
        out.removeAllItems()
        out.volume = appGain
        if paused {
            deck.pause()
        } else {
            activateSession()
            go()
        }
        materializeNextIfDue()
        reportProgress()
        updateNowPlayingTiming()
        nativeLog("AudioEngine: source swapped directly before opening copy sounded")
        listener?.onSourceSwap(applied: true, windowMissed: false)
    }

    /// Cues the copy a moment ahead of the playing one and starts it at the host time the old one gets there.
    private func swapAlign(_ item: AVPlayerItem, _ deck: AVQueuePlayer, _ gen: Int, attempt: Int) {
        guard gen == swapGen, let old = currentItem, player.currentItem === old else { return }
        if !hasRemainingForSwap(old) {
            cancelSwap()
            return swapRefusedAtEnd()
        }
        let rate = max(speed, 0.1)
        let running = player.timeControlStatus == .playing
        // A FLAC cue is far more data than an Opus one; the lead grows each time the copy can't get there in time.
        let target = player.currentTime().seconds + (running ? (1.5 + 1.5 * Double(attempt)) * Double(rate) : 0)
        func retry() {
            if attempt >= 3 { cancelSwap(); return swapRefused("could not line up; staying on the playing copy", warn: true) }
            swapAlign(item, deck, gen, attempt: attempt + 1)
        }
        deck.seek(to: CMTime(seconds: target, preferredTimescale: 1000), toleranceBefore: .zero, toleranceAfter: .zero) { [weak self] done in
            DispatchQueue.main.async {
                guard let self, gen == self.swapGen else { return }
                guard done else { return retry() }
                if !running {
                    if self.player.timeControlStatus == .playing { return retry() }
                    return self.swapCommit(deck, item, gen)
                }
                // Buffered at the cue before it is asked to sound. Started cold, a streaming FLAC stalls at once, and a deck
                // started with automaticallyWaitsToMinimizeStalling off stays stopped after a stall (Play had to be pressed).
                // preroll throws unless the deck is ready and stopped.
                guard deck.status == .readyToPlay, item.status == .readyToPlay, deck.rate == 0 else { return retry() }
                deck.preroll(atRate: rate) { [weak self] _ in
                    DispatchQueue.main.async {
                        guard let self, gen == self.swapGen else { return }
                        let wait = (target - self.player.currentTime().seconds) / Double(rate) // the buffering may have outlasted the lead
                        guard wait > 0.05 else { return retry() }
                        deck.automaticallyWaitsToMinimizeStalling = false
                        deck.setRate(rate, time: CMTime(seconds: target, preferredTimescale: 1000),
                                     atHostTime: CMTime(seconds: CACurrentMediaTime() + wait, preferredTimescale: 1000))
                        deck.automaticallyWaitsToMinimizeStalling = true
                        DispatchQueue.main.asyncAfter(deadline: .now() + wait) { [weak self] in self?.swapCommit(deck, item, gen) }
                    }
                }
            }
        }
    }

    /// The copy is sounding in step with the old one: it becomes the current track, and the old one fades out under it.
    private func swapCommit(_ deck: AVQueuePlayer, _ item: AVPlayerItem, _ gen: Int) {
        guard gen == swapGen, swapItem === item else { return }
        if let oldItem = currentItem, !hasRemainingForSwap(oldItem) {
            cancelSwap()
            return swapRefusedAtEnd()
        }
        if listener?.canCommitSourceSwap() == false {
            cancelSwap()
            return swapRefused("no longer eligible; staying on the playing copy")
        }
        finishRetiringSwapDeck(placePendingNext: false)
        swapItem = nil
        swapObservation = nil
        let out = player
        let oldItem = currentItem
        player = deck
        idle = out
        IosDsp.shared.reset()
        becomeCurrent(item)
        if let oldItem { dropItem(oldItem) }
        // A next track already queued behind the old copy would go with that deck: it moves to the new one (parked if
        // the copy is HLS and wants an exact join).
        // Placed once the old deck is cleared: parking uses that deck, which retire() empties.
        var moving: AVPlayerItem?
        if let queued = nextItem, !parked, out.items().contains(where: { $0 === queued }) {
            out.remove(queued)
            moving = rehomed(queued)
            nextItem = moving
        }
        retiringSwapDeck = out
        pendingRetireNext = moving
        let wasPausedForReopen = resumeAfterSeek
        resumeAfterSeek = false
        if out.timeControlStatus == .paused && !wasPausedForReopen { // paused (or interrupted) while the copy was lining up
            deck.pause()
            finishRetiringSwapDeck()
            materializeNextIfDue()
        } else {
            go() // a deck that stalled since its start sits at rate 0; this puts it back to playing (waiting for bytes if it must)
            let began = CACurrentMediaTime()
            let timer = Timer(timeInterval: 0.02, repeats: true) { [weak self] t in
                guard let self, self.retiringSwapDeck === out else { t.invalidate(); return }
                let f = min(1, (CACurrentMediaTime() - began) / 0.16)
                deck.volume = Float(f) * self.appGain
                out.volume = Float(1 - f) * self.appGain
                if f >= 1 {
                    t.invalidate()
                    self.finishRetiringSwapDeck()
                    self.materializeNextIfDue()
                }
            }
            swapRetireTimer = timer
            RunLoop.main.add(timer, forMode: .common)
        }
        reportProgress()
        updateNowPlayingTiming()
        nativeLog("AudioEngine: source swapped at \(player.currentTime().seconds)s")
        listener?.onSourceSwap(applied: true, windowMissed: false)
    }

    private func finishRetiringSwapDeck(placePendingNext: Bool = true) {
        swapRetireTimer?.invalidate()
        swapRetireTimer = nil
        guard let out = retiringSwapDeck else { return }
        retiringSwapDeck = nil
        let moving = pendingRetireNext
        pendingRetireNext = nil
        out.pause()
        out.removeAllItems()
        out.volume = appGain
        player.volume = appGain
        if placePendingNext, let moving, nextItem === moving, fade == nil {
            place(moving)
            placeNext()
        }
    }

    /// The asked-for copy will not play: Kotlin puts its record of the playing source back (what the player shows,
    /// the failure memory), which it had already moved to the copy when it asked.
    private func swapRefusedAtEnd() {
        swapRefused("too close to track end; staying on the playing copy", windowMissed: true)
    }

    private func swapRefused(_ why: String, warn: Bool = false, windowMissed: Bool = false) {
        nativeLog("AudioEngine: source swap \(why)", warn: warn)
        listener?.onSourceSwap(applied: false, windowMissed: windowMissed)
        if let item = currentItem, item === player.currentItem, item.status == .readyToPlay {
            reportAudioFormat(item)
        }
    }

    @discardableResult
    private func cancelSwap(resume: Bool = true) -> Bool {
        swapGen += 1
        let wasPreparing = preparingSwap
        preparingSwap = false
        preparingSwapAsset?.loader?.cancelAll()
        preparingSwapAsset = nil
        guard let item = swapItem else {
            if wasPreparing && resume { materializeNextIfDue() }
            return wasPreparing
        }
        swapItem = nil
        swapObservation = nil
        idle.pause()
        idle.removeAllItems()
        idle.volume = appGain
        dropItem(item)
        if resume { materializeNextIfDue() }
        return true
    }

    // MARK: - Crossfade

    private struct Transition { var startMs: Int64 = -1; var fadeMs: Int64 = 0; var cueMs: Int64 = 0; var rate: Float = 1; var outRate: Float = 1 }

    /// One fade in flight. `out` is the deck the track is leaving on, `inn` the deck it arrives on. Neither deck's volume
    /// is touched: each deck's tap (EqualizerTap -> IosDeck) renders its side of the blend (fader, filters, echo) from
    /// the shared TransitionRender, sample by sample, and this class only decides when it starts, hands off and ends.
    private final class Fade {
        let out: AVQueuePlayer, inn: AVQueuePlayer, item: AVPlayerItem, oldItem: AVPlayerItem?
        let start: Double, length: Double
        let preparation: Int64
        var swapped = false
        /// The incoming deck's speed now (the listener's, times the beatmatch stretch, times any phase-lock nudge).
        var inSpeed: Float
        init(out: AVQueuePlayer, inn: AVQueuePlayer, item: AVPlayerItem, oldItem: AVPlayerItem?, start: Double, length: Double, inSpeed: Float, preparation: Int64) {
            self.out = out; self.inn = inn; self.item = item; self.oldItem = oldItem; self.start = start; self.length = length; self.inSpeed = inSpeed; self.preparation = preparation
        }
    }

    private var transition = Transition()
    /// The queued next item waits paused on `idle`, cued, instead of behind the current one, so it can fade in.
    private var parked = false
    private var parkedCueMs: Int64 = -1
    /// This pair missed its window (a seek, a slow load); it joins gaplessly instead.
    private var fadeSkipped = false
    private var fade: Fade?
    private var fadeTimer: Timer?
    /// The playing track was sped up for a blend that has not (yet) come; the speed it has been brought to, if so.
    private var rampedSpeed: Float?
    /// A stretched track walking back to the listener's speed, a step per beat, after a blend that never came.
    private var easing = false
    private var easeItem: AVPlayerItem?

    private static func key(of item: AVPlayerItem) -> Int64 { Int64(Int(bitPattern: Unmanaged.passUnretained(item).toOpaque())) }

    func setTransition(startMs: Int64, fadeMs: Int64, cueMs: Int64, rate: Float, outRate: Float) {
        onMain {
            self.transition = Transition(startMs: startMs, fadeMs: max(0, fadeMs), cueMs: max(0, cueMs), rate: rate, outRate: outRate)
            self.materializeNextIfDue()
            // A blend renders through the taps, so every item needs one.
            let fades = fadeMs > 0
            if fades != EqualizerTuning.fades {
                EqualizerTuning.fades = fades
                if fades { [self.currentItem, self.nextItem].forEach { $0.map(EqualizerTap.attach) } }
            }
            self.placeNext()
        }
    }

    /// Whether the next item waits on the idle deck: for a fade, or for an exact join when either side is HLS.
    /// AVQueuePlayer does not prebuffer across an HLS boundary (Tidal's loopback playlists, long YouTube), whether
    /// HLS is outgoing or incoming: both sat at 0 s buffered and sounded 0.8–1.25 s late. Parked and prerolled on
    /// the other deck, it is started at the outgoing track's end instead.
    private func wantsPark(for item: AVPlayerItem? = nil) -> Bool {
        fade == nil && ((transition.fadeMs > 0 && !fadeSkipped) || isHls(currentItem) || isHls(item ?? nextItem))
    }

    private func isHls(_ item: AVPlayerItem?) -> Bool {
        guard let url = (item?.asset as? AVURLAsset)?.url else { return false }
        return url.pathExtension.lowercased() == "m3u8"
    }

    /// The parked item plays without a blend: started on the outgoing track's last sample, not faded in.
    private var exactJoin: Bool { parked && (transition.fadeMs <= 0 || fadeSkipped) }
    /// The parked item whose deck has been told the host time to start at.
    private var joinScheduled: AVPlayerItem?

    private func cancelJoin() {
        guard joinScheduled != nil else { return }
        joinScheduled = nil
        idle.pause()
        idle.automaticallyWaitsToMinimizeStalling = true
        parkedCueMs = -1 // cue and preroll the parked item again
        if parked, fade == nil { placeNext() }
    }

    /// Exact join: shortly before the outgoing track's end, the prerolled deck is set to start at that host time.
    private func joinTick() {
        guard let item = nextItem, let current = currentItem, joinScheduled == nil,
              player.timeControlStatus == .playing else { return }
        if parkedCueMs != transition.cueMs { return placeNext() } // cue and preroll the parked deck first
        let position = player.currentTime().seconds
        let boundary = current.forwardPlaybackEndTime
        let end = boundary.isValid && !boundary.isIndefinite ? boundary.seconds : confirmedDuration(of: current)
        guard let end, position.isFinite else { return }
        let rate = Double(player.rate > 0 ? player.rate : speed)
        let remaining = (end - position) / rate
        guard remaining <= 0.3 else { return }
        let deck = idle
        guard remaining > 0.02, item.status == .readyToPlay, deck.status == .readyToPlay, deck.currentItem === item else {
            return // too late or not ready: the outgoing track's end hands over (handOverNow)
        }
        joinScheduled = item
        deck.automaticallyWaitsToMinimizeStalling = false
        deck.setRate(speed, time: .invalid, atHostTime: CMTime(seconds: CACurrentMediaTime() + remaining, preferredTimescale: 1_000_000))
        nativeLog(String(format: "AudioEngine: exact join scheduled %.0f ms ahead of the end", remaining * 1000))
        DispatchQueue.main.asyncAfter(deadline: .now() + remaining) { [weak self] in
            guard let self, self.joinScheduled === item, self.fade == nil, self.parked, self.nextItem === item,
                  deck === self.idle, deck.status != .failed, self.player.status != .failed else { return }
            self.joinScheduled = nil
            deck.automaticallyWaitsToMinimizeStalling = true
            let f = Fade(out: self.player, inn: deck, item: item, oldItem: self.currentItem, start: 0, length: 0, inSpeed: self.speed, preparation: self.nextPreparation ?? 0)
            self.fade = f
            self.finishFade(f)
        }
    }

    private func place(_ item: AVPlayerItem) {
        if wantsPark(for: item) {
            if retiringSwapDeck != nil { finishRetiringSwapDeck(placePendingNext: false) }
            if idle.status == .failed { idle = freshDeck(replacing: idle) }
            idle.removeAllItems()
            idle.insert(item, after: nil)
            idle.pause()
            parked = true
            parkedCueMs = -1
        } else {
            player.insert(item, after: currentItem)
            parked = false
        }
    }

    /// A fresh item over [old]'s asset and loader, for another deck (a removed item cannot join one at once).
    private func rehomed(_ old: AVPlayerItem) -> AVPlayerItem {
        let item = AVPlayerItem(asset: old.asset)
        item.preferredForwardBufferDuration = old.preferredForwardBufferDuration
        item.forwardPlaybackEndTime = old.forwardPlaybackEndTime
        if let loader = loaders.removeValue(forKey: ObjectIdentifier(old)) { adopt(loader, for: item) }
        prepare(item)
        return item
    }

    /// Moves the queued next item to wherever the plan now wants it. A removed item cannot join another deck at once
    /// (AVFoundation throws), so it goes as a fresh item over the same asset.
    private func placeNext() {
        guard fade == nil, retiringSwapDeck == nil, let old = nextItem else { return updateFadeTimer() }
        if wantsPark(for: old) != parked {
            if parked { idle.removeAllItems() } else { player.remove(old) }
            let item = rehomed(old)
            nextItem = item
            place(item)
        }
        if parked && parkedCueMs != transition.cueMs {
            parkedCueMs = transition.cueMs
            let deck = idle
            let item = nextItem
            deck.seek(to: CMTime(value: transition.cueMs, timescale: 1000), toleranceBefore: .zero, toleranceAfter: .zero) { [weak self, weak deck] done in
                // Ready to sound the moment the blend asks: starting a cold deck costs a couple of hundred ms of phase.
                DispatchQueue.main.async {
                    // preroll throws (and the app aborts) unless the player is ready and stopped; by now the blend
                    // may have started, the decks swapped, or the item still be loading.
                    guard done, let self, let deck, deck === self.idle, self.parked, self.fade == nil,
                          let item, item === self.nextItem, deck.currentItem === item,
                          deck.status == .readyToPlay, item.status == .readyToPlay, deck.rate == 0 else { return }
                    deck.preroll(atRate: self.speed * self.transition.rate) { _ in }
                }
            }
        }
        updateFadeTimer()
    }

    /// A 50 Hz timer only while a fade is armed or running (or a tempo is easing back).
    private func updateFadeTimer() {
        let need = fade != nil || (parked && nextItem != nil) || easing
        if need && fadeTimer == nil {
            let timer = Timer(timeInterval: 0.02, repeats: true) { [weak self] _ in self?.fadeTick() }
            RunLoop.main.add(timer, forMode: .common)
            fadeTimer = timer
        } else if !need {
            fadeTimer?.invalidate()
            fadeTimer = nil
        }
    }

    private func fadeTick() {
        if let f = fade { return driveFade(f) }
        if easing { easeTick() }
        if exactJoin { return joinTick() }
        guard parked, !fadeSkipped, let item = nextItem, let current = currentItem,
              player.timeControlStatus == .playing else { return }
        let duration = streamDuration(of: current)
        guard duration.isFinite, duration > 0 else { return }
        // The playing track climbs to the incoming tempo over its last beats, a step per beat (Android's rampOutgoing).
        let position = player.currentTime().seconds
        let step = IosTransition.shared.rampRate(outPositionMs: Int64(position * 1000), speed: speed)
        if !step.isNaN {
            player.rate = step
            rampedSpeed = step
            print(String(format: "Transition: ramp -> %.4f at %.2fs", step, position))
        }
        // An Automix plan states its own window; a plain fade is kept to a third of the track and ends with it.
        let planned = transition.startMs >= 0
        let length = planned ? Double(transition.fadeMs) / 1000 : min(Double(transition.fadeMs) / 1000, duration / 3)
        let start = planned ? Double(transition.startMs) / 1000 : duration - length
        guard position >= start else { return }
        if position - start > 1 { // arrived late (a seek into the window): no fade for this pair
            fadeSkipped = true
            nativeLog("Crossfade: window missed (at \(position)s, due \(start)s); gapless")
            return abandonRamp()
        }
        guard item.status == .readyToPlay else { return } // still loading; the window allows a second of grace
        // The blend starts on the incoming tempo, however the ramp went.
        IosTransition.shared.finishRamp()
        let nowMs = Int64(CACurrentMediaTime() * 1000)
        guard IosTransition.shared.begin(outKey: Self.key(of: current), inKey: Self.key(of: item), startSec: start,
                                         fadeSec: length, outDurationSec: duration, nowMs: nowMs) else {
            fadeSkipped = true // a deck without its tap cannot be blended: join gaplessly
            return abandonRamp()
        }
        let deck = idle
        let inSpeed = speed * transition.rate
        let outSpeed = speed * transition.outRate
        // Start the incoming deck at a host time, at the point of its track that the outgoing one's position implies
        // (Android's cue is met as the fade starts; a deck started with a plain rate sounds ~200 ms late).
        let lead = 0.12
        let host = CACurrentMediaTime()
        let ratio = Double(transition.rate / transition.outRate)
        let at = Double(transition.cueMs) / 1000 + max(0, position + lead * Double(outSpeed) - start) * ratio
        // setRate(_:time:atHostTime:) throws unless the player is ready; a plain start is the safe fallback.
        if item.status == .readyToPlay, deck.status == .readyToPlay, at.isFinite {
            deck.automaticallyWaitsToMinimizeStalling = false
            deck.setRate(inSpeed, time: CMTime(seconds: at, preferredTimescale: 1000),
                         atHostTime: CMTime(seconds: host + lead, preferredTimescale: 1000))
            deck.automaticallyWaitsToMinimizeStalling = true
        } else {
            deck.rate = inSpeed
        }
        if transition.outRate != 1 { player.rate = outSpeed }
        rampedSpeed = nil
        fade = Fade(out: player, inn: deck, item: item, oldItem: current, start: position, length: length, inSpeed: inSpeed, preparation: nextPreparation ?? 0)
        nativeLog("Crossfade: begin out=\(position)s len=\(length)s cue=\(transition.cueMs)ms rate=\(transition.rate)/\(transition.outRate)")
    }

    private func driveFade(_ f: Fade) {
        let host = CACurrentMediaTime()
        let outEnded = f.out.currentItem == nil
        let outPos = f.out.currentTime().seconds
        let verdict = IosTransition.shared.drive(
            nowMs: Int64(host * 1000), hostSec: host,
            outPosSec: outEnded ? .infinity : outPos, inPosSec: f.inn.currentTime().seconds,
            outPlaying: f.out.timeControlStatus == .playing, inPlaying: f.inn.timeControlStatus == .playing, speed: speed)
        let nudge = IosTransition.shared.inSpeed
        if !nudge.isNaN {
            f.inSpeed = nudge
            f.inn.rate = nudge
        }
        // Verdict bits: 1 = the session moves to the incoming track (Android's HANDOFF_AT), 2 = the blend has run its course.
        if verdict & 1 != 0 && !f.swapped {
            swapDecks(f)
            guard fade === f else { return }
            let stalled = incomingStalled(f)
            nativeLog("Crossfade: handoff \(incomingState(f))\(stalled ? "; restarting the stalled deck" : "")", warn: stalled)
            if stalled { f.inn.rate = deckRate(f.inn) }
        }
        if verdict & 2 != 0 || outEnded { finishFade(f) }
    }

    private func incomingStalled(_ f: Fade) -> Bool {
        f.inn.currentItem === f.item && DeckHandoff.incomingStalled(
            wantsPlayback: wantsPlayback,
            interrupted: pausedByInterruption,
            incomingPaused: f.inn.timeControlStatus == .paused,
            outgoingPlaying: f.out.currentItem != nil && f.out.timeControlStatus == .playing
        )
    }

    private func incomingState(_ f: Fade) -> String {
        "status=\(f.inn.timeControlStatus.rawValue) rate=\(f.inn.rate) at=\(f.inn.currentTime().seconds)s volume=\(f.inn.volume)"
    }

    /// Halfway, where the two are equally loud: the incoming track becomes the current one for everything else (Android's HANDOFF_AT).
    private func swapDecks(_ f: Fade) {
        f.swapped = true
        player = f.inn
        idle = f.out
        nextItem = nil
        nextPreparation = nil
        endRebuffer("advanced")
        beginAutomaticTiming(f.item)
        seekTiming = nil
        settledSeek = nil
        parked = false
        fadeSkipped = false
        IosDsp.shared.reset()
        becomeCurrent(f.item)
        listener?.onAdvancedToNext(preparation: f.preparation)
    }

    private func finishFade(_ f: Fade) {
        if !f.swapped {
            swapDecks(f)
            guard fade === f else { return }
        }
        let state = incomingState(f)
        let stalled = incomingStalled(f)
        IosTransition.shared.end()
        f.out.pause()
        f.out.removeAllItems()
        if let old = f.oldItem { dropItem(old) }
        fade = nil
        // The blend's tempo match ends with it, as Android's finish() puts the incoming player back on the listener's speed.
        if stalled || player.timeControlStatus != .paused {
            player.rate = skipping ? speed * 4 : speed
        }
        placeNext()
        reportProgress()
        updateNowPlayingTiming()
        nativeLog("Crossfade: done \(state)\(stalled ? "; restarting the stalled deck" : "")", warn: stalled)
    }

    /// Nothing faded: the parked track starts now, the old one having run out.
    private func handOverNow(oldItem: AVPlayerItem? = nil) {
        guard let item = nextItem else { return }
        if idle.status == .failed {
            clearNextOnMain()
            currentItem = nil
            if let oldItem { dropItem(oldItem) }
            listener?.onEnded()
            return
        }
        joinScheduled = nil
        let deck = idle
        deck.automaticallyWaitsToMinimizeStalling = true
        if deck.rate == 0 { deck.rate = speed }
        let f = Fade(out: player, inn: deck, item: item, oldItem: oldItem, start: 0, length: 0, inSpeed: speed, preparation: nextPreparation ?? 0)
        fade = f
        finishFade(f)
    }

    /// A seek or a skip while a fade runs: before the swap the incoming track goes back to waiting; after, the fade is cut short.
    private func cancelFade() {
        cancelJoin()
        guard let f = fade else { return abandonRamp() }
        if f.swapped { return finishFade(f) }
        IosTransition.shared.end()
        f.inn.pause()
        parkedCueMs = -1
        fadeSkipped = true
        fade = nil
        placeNext()
        abandonRamp()
    }

    /// The playing track was sped up for a blend that is not coming: walk it back a step per beat (Android's beginEase).
    private func abandonRamp() {
        guard let ramped = rampedSpeed else { return }
        rampedSpeed = nil
        let plan = IosTransition.shared
        let rate = Double(ramped / speed)
        if plan.beginEase(rate: rate, analysis: plan.outAnalysis, positionMs: Int64(player.currentTime().seconds * 1000)) {
            easing = true
            easeItem = player.currentItem
            updateFadeTimer()
        } else {
            applyRate()
        }
    }

    private func easeTick() {
        let pos = Int64(player.currentTime().seconds * 1000)
        if easeItem !== player.currentItem || IosTransition.shared.easeLost(positionMs: pos) { return endEase() }
        let next = IosTransition.shared.easeStep(positionMs: pos, speed: speed)
        if next.isNaN { return }
        if next < 0 { return endEase() } // arrived
        player.rate = next
    }

    private func endEase() {
        easing = false
        easeItem = nil
        applyRate()
        updateFadeTimer()
    }

    // MARK: - Now Playing timing

    private var castPlaying: Bool?

    func setCastPlayback(active: Bool, playing: Bool) {
        onMain {
            let next = active ? playing : nil
            guard self.castPlaying != next else { return }
            self.castPlaying = next
            self.updateNowPlayingTiming()
        }
    }

    /// The lock screen extrapolates the position from elapsed time + rate, so
    /// it only needs telling on play/pause/seek/track change, not every tick.
    private func publishNowPlayingInfo() {
        nowPlayingSession.nowPlayingInfoCenter.nowPlayingInfo = nowPlaying
        if !nowPlaying.isEmpty { LayaBindNowPlayingApplication() }
    }

    private func updateNowPlayingTiming() {
        guard !nowPlaying.isEmpty else { return }
        let position = (seekingToMs ?? pendingSeekMs).map { Double($0) / 1000 } ?? player.currentTime().seconds
        if let item = player.currentItem, case let duration = streamDuration(of: item), duration.isFinite {
            nowPlaying[MPMediaItemPropertyPlaybackDuration] = duration
        }
        nowPlaying[MPNowPlayingInfoPropertyElapsedPlaybackTime] = position.isFinite ? position : 0
        let playing = castPlaying ?? (player.timeControlStatus != .paused)
        nowPlaying[MPNowPlayingInfoPropertyPlaybackRate] = castPlaying == nil && player.timeControlStatus == .playing ? Double(speed) : 0.0
        let center = nowPlayingSession.nowPlayingInfoCenter
        publishNowPlayingInfo()
        // The lock screen's button reads this, not the rate: a pause the app made itself (another device in a
        // Listen Together party) stopped the audio and left the button on Pause.
        center.playbackState = playing ? .playing : .paused
    }

    // MARK: - Audio session & system events

    private func configureSession() {
        let session = AVAudioSession.sharedInstance()
        try? session.setCategory(.playback, mode: .default)
    }

    /// Music recognition records in PlayAndRecord and hands back Playback while still active, which can leave the
    /// route on the earpiece. Called with nothing playing, so a reset here is silent.
    private func activateSession() {
        let session = AVAudioSession.sharedInstance()
        if session.category != .playback || session.currentRoute.outputs.contains(where: { $0.portType == .builtInReceiver }) {
            try? session.setActive(false)
            configureSession()
        }
        try? session.setActive(true)
    }

    private func observeSystemEvents() {
        let center = NotificationCenter.default
        notificationTokens.append(center.addObserver(
            forName: UIApplication.willEnterForegroundNotification, object: nil, queue: .main
        ) { _ in
            TidalHlsServer.shared.ensureListeningAsync()
        })
        notificationTokens.append(center.addObserver(
            forName: UIApplication.didBecomeActiveNotification, object: nil, queue: .main
        ) { [weak self] _ in
            if self?.nowPlaying.isEmpty == false { LayaBindNowPlayingApplication() }
        })
        notificationTokens.append(center.addObserver(
            forName: AVAudioSession.interruptionNotification, object: nil, queue: .main
        ) { [weak self] note in self?.handleInterruption(note) })

        notificationTokens.append(center.addObserver(
            forName: AVAudioSession.routeChangeNotification, object: nil, queue: .main
        ) { [weak self] note in self?.handleRouteChange(note) })

        notificationTokens.append(center.addObserver(
            forName: AVAudioSession.mediaServicesWereResetNotification, object: nil, queue: .main
        ) { [weak self] _ in
            self?.configureSession()
            self?.reloadDecks(replaceBoth: true)
        })

        notificationTokens.append(center.addObserver(
            forName: .AVPlayerItemFailedToPlayToEndTime, object: nil, queue: .main
        ) { [weak self] note in
            guard let self, let item = note.object as? AVPlayerItem else { return }
            let error = note.userInfo?[AVPlayerItemFailedToPlayToEndTimeErrorKey] as? Error
            self.fail(item, message: "Playback stopped", httpStatus: 0, reportedError: error)
        })
        if LayaAppIdentity.scheme == "layatest" {
            notificationTokens.append(center.addObserver(
                forName: .AVPlayerItemPlaybackStalled, object: nil, queue: .main
            ) { [weak self] note in
                guard let self, let item = note.object as? AVPlayerItem, item === self.currentItem else { return }
                self.listener?.onPlaybackDiagnostic(message: "AVPlayer stalled positionSeconds=\(item.currentTime().seconds)")
            })
        }
    }

    private func reloadDecks(replaceBoth: Bool) {
        let item = currentItem
        let seconds = item?.currentTime().seconds ?? .nan
        let position = pendingSeekMs ?? seekingToMs ?? (seconds.isFinite ? Int64(seconds * 1000) : -1)
        let resume = shouldSound
        if item != nil {
            stopOnMain(replaceDecks: replaceBoth)
        } else {
            player = freshDeck(replacing: player)
            idle = freshDeck(replacing: idle)
        }
        updateNowPlayingTiming()
        if item != nil { listener?.onPlaybackNeedsReload(positionMs: position, resume: resume) }
    }

    private func handleInterruption(_ note: Notification) {
        guard let raw = note.userInfo?[AVAudioSessionInterruptionTypeKey] as? UInt,
              let type = AVAudioSession.InterruptionType(rawValue: raw) else { return }
        switch type {
        case .began:
            // iOS has already paused the player; remember it wasn't the user.
            let shouldResume = wasPlaying || wantsPlayback || heldCalls != nil
            reportProgress()
            if shouldResume { listener?.onSystemPause() }
            pausedByInterruption = shouldResume
        case .ended:
            let optionsRaw = note.userInfo?[AVAudioSessionInterruptionOptionKey] as? UInt ?? 0
            let options = AVAudioSession.InterruptionOptions(rawValue: optionsRaw)
            // Play pressed during the interruption (see resume) may not have sounded: it is due now as well.
            if pausedByInterruption || (wantsPlayback && !wasPlaying) {
                if options.contains(.shouldResume) {
                    requestPlaying(true)
                } else if !wasPlaying {
                    // Not ours to restart: a reopened FLAC or rebuilt deck must stay paused until Play.
                    wantsPlayback = false
                    resumeAfterSeek = false
                }
            }
            pausedByInterruption = false
        @unknown default:
            break
        }
    }

    private func handleRouteChange(_ note: Notification) {
        guard let raw = note.userInfo?[AVAudioSessionRouteChangeReasonKey] as? UInt,
              let reason = AVAudioSession.RouteChangeReason(rawValue: raw) else { return }
        // Headphones unplugged / Bluetooth disconnected: pause rather than blast the speaker.
        if reason == .oldDeviceUnavailable {
            pause()
            listener?.onSystemPause()
        }
    }

    // MARK: - Remote commands (lock screen, Control Center, headphones)

    private func configureRemoteCommands() {
        let center = nowPlayingSession.remoteCommandCenter

        // Through Kotlin, like the app's own button: a Listen Together party has to hear these, or its next
        // reconcile puts the music straight back on.
        center.playCommand.addTarget { [weak self] _ in
            guard let self, self.remotePlayActionable else { return .noActionableNowPlayingItem }
            self.requestPlaying(true)
            return .success
        }
        center.pauseCommand.addTarget { [weak self] _ in
            self?.requestPlaying(false)
            return .success
        }
        center.togglePlayPauseCommand.addTarget { [weak self] _ in
            guard let self, self.remotePlayActionable else { return .noActionableNowPlayingItem }
            if let listener = self.listener {
                listener.onRemoteTogglePlayPause()
            } else {
                self.requestPlaying(self.player.timeControlStatus == .paused)
            }
            return .success
        }
        center.nextTrackCommand.addTarget { [weak self] _ in
            self?.listener?.onRemoteNext()
            return .success
        }
        center.previousTrackCommand.addTarget { [weak self] _ in
            self?.listener?.onRemotePrevious()
            return .success
        }
        center.changePlaybackPositionCommand.addTarget { [weak self] event in
            guard let self, let event = event as? MPChangePlaybackPositionCommandEvent else { return .commandFailed }
            let ms = Int64(event.positionTime * 1000)
            if let listener = self.listener { listener.onRemoteSeek(positionMs: ms) } else { self.seekTo(positionMs: ms) }
            return .success
        }
        center.likeCommand.localizedTitle = "Like"
        center.likeCommand.localizedShortTitle = "Like"
        center.bookmarkCommand.localizedTitle = "Favorite"
        center.bookmarkCommand.localizedShortTitle = "Favorite"
        for command in [center.likeCommand, center.bookmarkCommand] {
            command.isEnabled = false // until Kotlin says the track can be liked (setLikeState)
            command.addTarget { [weak self] _ in
                guard let listener = self?.listener else { return .commandFailed }
                listener.onRemoteLike()
                return .success
            }
        }
        center.dislikeCommand.isEnabled = false
        center.skipForwardCommand.isEnabled = false
        center.skipBackwardCommand.isEnabled = false
        UIApplication.shared.beginReceivingRemoteControlEvents()
    }

    /// Whether a lock-screen or headphone Play has something to start. Not only a loaded item: a queue restored at
    /// launch, a track that ran out, a cast session and a start still resolving show a song on the lock screen with
    /// no `currentItem` here, and only Kotlin knows whether it can start (or pause) them. An item still being built
    /// off main (`heldCalls`) counts too: a Pause then has to reach Kotlin, which stops the build.
    private var remotePlayActionable: Bool {
        if player.currentItem != nil || heldCalls != nil { return true }
        return listener?.canResumePlayback() == true
    }

    private func requestPlaying(_ play: Bool) {
        if let listener { listener.onRemotePlayPause(play: play) } else if play { resume() } else { pause() }
    }
}
