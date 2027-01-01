import AVFoundation
import Foundation
import LayaKit

/// Serves AVPlayer's byte-range requests from googlevideo in bounded chunks,
/// sending the minting client's headers on each.
final class ChunkedResourceLoader: NSObject, AVAssetResourceLoaderDelegate {
    static let scheme = "bitchord-stream"

    let queue = DispatchQueue(label: "laya.resource-loader")
    let proxyURL: URL
    let byteTiming = PlaybackByteTiming()
    private var onTerminalFailure: ((Int) -> Void)?
    private var terminalFailure: Int?
    /// The stream's size once a response has stated it (or the caller knew it).
    var streamLength: Int64? { knownLength }
    /// FLAC's STREAMINFO as read from the bytes actually served, set when the first chunk lands.
    var flacInfo: FlacInfo? { chunkFlac ?? entry?.flacInfo }
    private var chunkFlac: FlacInfo?

    struct FlacInfo { let sampleRate: Int; let channels: Int; let bitDepth: Int; let totalSamples: Int64 }

    /// "fLaC" + metadata header + STREAMINFO: rate (20 bits), channels-1 (3), bits-1 (5), samples (36).
    static func parseFlac(_ data: Data) -> FlacInfo? {
        let b = [UInt8](data.prefix(26))
        guard b.count >= 26, b[0] == 0x66, b[1] == 0x4C, b[2] == 0x61, b[3] == 0x43 else { return nil }
        let rate = Int(b[18]) << 12 | Int(b[19]) << 4 | Int(b[20]) >> 4
        let samples = Int64(b[21] & 0x0F) << 32 | Int64(b[22]) << 24 | Int64(b[23]) << 16 | Int64(b[24]) << 8 | Int64(b[25])
        return FlacInfo(sampleRate: rate, channels: Int((b[20] >> 1) & 7) + 1,
                        bitDepth: Int((b[20] & 1) << 4 | b[21] >> 4) + 1, totalSamples: samples)
    }

    private var source: URL
    /// Other hosts serving the same file (StreamMirrors), tried in turn when this one refuses it.
    private var mirrors: [URL]
    private let headers: [String: String]
    let mimeType: String
    private(set) var knownLength: Int64?
    private let chunkBytes: Int64
    private let fastProxyOpening: Bool
    private var http: PlaybackHTTP { .shared(for: .current) }
    private lazy var handlesGoogleAACHeader: Bool = {
        guard let host = source.host, host == "googlevideo.com" || host.hasSuffix(".googlevideo.com"),
              mimeType.split(separator: ";").first == "audio/mp4"
        else { return false }
        return URLComponents(url: source, resolvingAgainstBaseURL: false)?
            .queryItems?.contains { $0.name == "itag" && $0.value == "140" } == true
    }()
    private var didLogGoogleAACHeader = false
    private var tasks: [ObjectIdentifier: URLSessionDataTask] = [:]
    private var activeFetches: [ChunkFetch] = []
    private var rangeCache = RangeMemoryCache(limitBytes: 10 * 1024 * 1024)
    private var cancelled: Set<ObjectIdentifier> = []
    private var invalidated = false

    struct RangeMemoryCache {
        private struct Segment {
            var start: Int64
            var data: Data
            var lastUsed: UInt64
        }

        let limitBytes: Int
        private var segments: [Segment] = []
        private var totalBytes = 0
        private var clock: UInt64 = 0

        init(limitBytes: Int) { self.limitBytes = limitBytes }

        mutating func clear() {
            segments.removeAll()
            totalBytes = 0
        }

        mutating func read(from start: Int64, maxEnd end: Int64) -> Data? {
            guard start <= end else { return nil }
            for i in segments.indices {
                let seg = segments[i]
                let segEnd = seg.start + Int64(seg.data.count)
                if start >= seg.start && start < segEnd {
                    clock &+= 1
                    segments[i].lastUsed = clock
                    let lower = Int(start - seg.start)
                    let upper = Int(min(end + 1, segEnd) - seg.start)
                    return Data(seg.data[lower..<upper])
                }
            }
            return nil
        }

        mutating func store(offset: Int64, data: Data) {
            guard !data.isEmpty, data.count <= limitBytes else { return }
            clock &+= 1
            let tick = clock
            let newStart = offset
            let newEnd = offset + Int64(data.count)

            var firstMatch: Int?
            var lastMatch: Int?
            for i in segments.indices {
                let seg = segments[i]
                let segEnd = seg.start + Int64(seg.data.count)
                if segEnd >= newStart && seg.start <= newEnd {
                    if firstMatch == nil { firstMatch = i }
                    lastMatch = i
                }
            }

            let insertedIndex: Int
            if let first = firstMatch, let last = lastMatch, first == last,
               newStart == segments[first].start + Int64(segments[first].data.count),
               segments[first].data.count <= limitBytes - data.count {
                segments[first].data.append(data)
                segments[first].lastUsed = tick
                totalBytes += data.count
                insertedIndex = first
            } else if let first = firstMatch, let last = lastMatch {
                let mergedStart = min(newStart, segments[first].start)
                let mergedEnd = max(newEnd, segments[last].start + Int64(segments[last].data.count))
                let mergedLen = Int(mergedEnd - mergedStart)
                let removedBytes = segments[first...last].reduce(0) { $0 + $1.data.count }
                if mergedLen <= limitBytes {
                    var merged = Data(count: mergedLen)
                    for i in first...last {
                        let seg = segments[i]
                        let pos = Int(seg.start - mergedStart)
                        merged.replaceSubrange(pos..<(pos + seg.data.count), with: seg.data)
                    }
                    let pos = Int(newStart - mergedStart)
                    merged.replaceSubrange(pos..<(pos + data.count), with: data)
                    segments.replaceSubrange(first...last, with: [Segment(start: mergedStart, data: merged, lastUsed: tick)])
                    totalBytes += merged.count - removedBytes
                    insertedIndex = first
                } else {
                    segments.replaceSubrange(first...last, with: [Segment(start: newStart, data: data, lastUsed: tick)])
                    totalBytes += data.count - removedBytes
                    insertedIndex = first
                }
            } else {
                let index = segments.firstIndex(where: { $0.start > newStart }) ?? segments.count
                segments.insert(Segment(start: newStart, data: data, lastUsed: tick), at: index)
                totalBytes += data.count
                insertedIndex = index
            }

            let protectedStart = segments[insertedIndex].start
            while totalBytes > limitBytes, segments.count > 1 {
                guard let victim = segments.indices
                    .filter({ segments[$0].start != protectedStart })
                    .min(by: { segments[$0].lastUsed < segments[$1].lastUsed }) else { break }
                totalBytes -= segments[victim].data.count
                segments.remove(at: victim)
            }
        }
    }

    private final class ChunkWaiter {
        let loadingRequest: AVAssetResourceLoadingRequest
        let key: ObjectIdentifier
        var next: Int64
        let end: Int64
        let chunkEnd: Int64
        let attempt: Int
        let probe: Bool
        let began: TimeInterval

        init(_ loadingRequest: AVAssetResourceLoadingRequest, start: Int64, end: Int64, chunkEnd: Int64, attempt: Int, began: TimeInterval) {
            self.loadingRequest = loadingRequest
            self.key = ObjectIdentifier(loadingRequest)
            self.next = start
            self.end = end
            self.chunkEnd = chunkEnd
            self.attempt = attempt
            self.probe = start == 0 && end == 1
            self.began = began
        }
    }

    private final class ChunkFetch {
        let requestStart: Int64
        var limit: Int64
        var received: Int64
        var deliveredLimit: Int64
        var task: URLSessionDataTask?
        var waiters: [ChunkWaiter] = []
        var detachedAt: TimeInterval?
        var completed = false

        init(requestStart: Int64, limit: Int64) {
            self.requestStart = requestStart
            self.limit = limit
            self.received = requestStart
            self.deliveredLimit = requestStart
        }
    }

    init(source: URL, headers: [String: String], mimeType: String, knownLength: Int64?, chunkBytes: Int64,
         fastProxyOpening: Bool = false) {
        self.source = source
        self.mirrors = StreamMirrors.shared.of(url: source.absoluteString).compactMap(URL.init(string:))
        self.headers = headers
        self.mimeType = mimeType
        self.knownLength = knownLength
        self.chunkBytes = chunkBytes
        self.fastProxyOpening = fastProxyOpening
        var components = URLComponents(url: source, resolvingAgainstBaseURL: false)!
        components.scheme = ChunkedResourceLoader.scheme
        self.proxyURL = components.url!
        super.init()
    }

    /// The file's last byte has been handed to AVPlayer: whatever it still waits for after this does not exist.
    private(set) var deliveredEnd = false

    /// googlevideo states the track's length in seconds as `dur=`. AVFoundation misreads some of
    /// those fragmented MP4s (itag 140 from the VISIONOS client: 215.7 s reported as 431.5 s, even
    /// from a local file, while AudioToolbox agrees with `dur`), so this is the length to show.
    /// Addon streams carry none.
    var durationHint: Double? {
        URLComponents(url: source, resolvingAgainstBaseURL: false)?
            .queryItems?.first { $0.name == "dur" }?.value.flatMap(Double.init)
    }

    /// The item reading through this was opened with AVURLAssetPreferPreciseDurationAndTimingKey. Main thread.
    var precise = false
    /// Seeked while not precise: the item's clock has been AVFoundation's estimate since. Main thread.
    var estimatedSeek = false
    /// A FLAC served from StreamCache whose file is now all on disk, so an asset over it can be precise.
    var flacOnDisk: Bool { streaming && flacInfo != nil && (entry?.state.complete ?? false) }

    /// A new loader over the same stream, for an item reopening it.
    func reopened() -> ChunkedResourceLoader {
        ChunkedResourceLoader(source: source, headers: headers, mimeType: mimeType, knownLength: knownLength, chunkBytes: chunkBytes)
    }

    func cancelAll() {
        queue.async {
            self.invalidated = true
            self.readAhead.cancelAll()
            self.tasks.values.forEach { $0.cancel() }
            self.tasks.removeAll()
            self.activeFetches.forEach { $0.task?.cancel() }
            self.activeFetches.removeAll()
            self.rangeCache.clear()
            self.releaseStreaming()
        }
    }

    func observeTerminalFailure(_ observer: @escaping (Int) -> Void) {
        queue.async {
            guard !self.invalidated else { return }
            self.onTerminalFailure = observer
            self.notifyRecordedTerminalFailure()
        }
    }

    /// A queued item may become current after the engine ignored its first failure notification.
    func replayTerminalFailure() {
        queue.async { self.notifyRecordedTerminalFailure() }
    }

    private func notifyRecordedTerminalFailure() {
        guard !invalidated, let status = terminalFailure else { return }
        onTerminalFailure?(status)
    }

    func resourceLoader(
        _ resourceLoader: AVAssetResourceLoader,
        shouldWaitForLoadingOfRequestedResource loadingRequest: AVAssetResourceLoadingRequest
    ) -> Bool {
        let key = ObjectIdentifier(loadingRequest)
        cancelled.remove(key)
        startupTrace?.record(loadingRequest)

        if let info = loadingRequest.contentInformationRequest {
            info.contentType = uti(for: mimeType)
            info.isByteRangeAccessSupported = true
            if let length = knownLength {
                info.contentLength = length
            }
        }

        guard let dataRequest = loadingRequest.dataRequest else {
            if knownLength != nil { loadingRequest.finishLoading() } else { fetch(loadingRequest, from: 0, end: 1) }
            return true
        }

        let start = dataRequest.requestedOffset
        var end: Int64
        if dataRequest.requestsAllDataToEndOfResource {
            end = (knownLength ?? Int64.max) - 1
        } else {
            end = start + Int64(dataRequest.requestedLength) - 1
        }
        if let length = knownLength { end = min(end, length - 1) }
        fetch(loadingRequest, from: start, end: end)
        return true
    }

    func resourceLoader(
        _ resourceLoader: AVAssetResourceLoader,
        didCancel loadingRequest: AVAssetResourceLoadingRequest
    ) {
        let key = ObjectIdentifier(loadingRequest)
        cancelled.insert(key)
        startupTrace?.cancelled += 1
        tasks.removeValue(forKey: key)?.cancel()
        detachWaiter(key: key)
        if let s = serves.removeValue(forKey: key) {
            if let t = s.token { entry?.cancelWait(t) }
            if rangeServe === s { rangeServe = nil; wakeRangeWaiter() }
        }
    }

    private func detachWaiter(key: ObjectIdentifier) {
        let now = ProcessInfo.processInfo.systemUptime
        for fetch in activeFetches {
            let before = fetch.waiters.count
            fetch.waiters.removeAll { $0.key == key }
            if before > 0 && fetch.waiters.isEmpty && fetch.detachedAt == nil {
                fetch.detachedAt = now
            }
        }
        trimDetachedFetches()
    }

    private func trimDetachedFetches(maxDetached: Int = 1) {
        let detached = activeFetches
            .filter { !$0.completed && $0.waiters.isEmpty }
            .sorted { ($0.detachedAt ?? 0) < ($1.detachedAt ?? 0) }
        guard detached.count > maxDetached else { return }
        for victim in detached.prefix(detached.count - maxDetached) {
            victim.completed = true
            victim.task?.cancel()
            activeFetches.removeAll { $0 === victim }
        }
    }

    /// Fetches [from, end] one chunk at a time, handing each to AVPlayer as it lands.
    /// A chunk that fails for a passing reason (dropped connection, timeout, 5xx, 429) is asked
    /// again before the item is failed: one bad range must not end the whole track.
    private static let retryDelays: [Double] = [0.5, 1, 2, 4]
    /// Only the opening YouTube range through the app proxy uses these inactivity limits.
    private static let proxyOpeningTimeouts: [TimeInterval] = [3, 5]
    private static let throttleDelays: [Double] = [1, 2, 4, 8, 16]
    /// Test hook (env only): this many requests past the first 2 MB fail, as a dropped connection or as LAYA_FAIL_STATUS.
    private static var injectedFailures = Int(ProcessInfo.processInfo.environment["LAYA_FAIL_RANGE"] ?? "") ?? 0
    private static let injectedStatus = Int(ProcessInfo.processInfo.environment["LAYA_FAIL_STATUS"] ?? "")

    /// What went wrong on the wire, for the failure report (AudioEngine.fail): written on `queue`, read on main.
    private let diagnosticsLock = NSLock()
    private var _retries = 0
    private var _lastFailure: String?
    var diagnostics: String {
        diagnosticsLock.lock(); defer { diagnosticsLock.unlock() }
        return "retries=\(_retries)" + (_lastFailure.map { " last=\($0)" } ?? "")
    }
    private func noteFailure(_ what: String) {
        diagnosticsLock.lock(); _lastFailure = what; diagnosticsLock.unlock()
    }
    private func noteRetry() {
        diagnosticsLock.lock(); _retries += 1; diagnosticsLock.unlock()
    }

    /// When the loader was made: the clock its first-bytes line reads from. Queue only, after init.
    private let createdAt = ProcessInfo.processInfo.systemUptime
    private var firstBytesLogged = false
    private var deliveredTotal = 0
    private var startupTrace: StartupTrace? = StartupTrace()
    /// A range slower than this is worth a line: a slow start without any failure leaves no other trace.
    private static let slowRangeSec = 4.0

    /// Counts every request on the loader queue, keeping only the first and last six for the log.
    private struct StartupTrace {
        var requests = 0
        var withMetadata = 0
        var cancelled = 0
        var httpStarted = 0
        var httpCompleted = 0
        var httpTotalMs = 0
        var httpMaxMs = 0
        var first: [String] = []
        var latest: [String] = []

        mutating func record(_ request: AVAssetResourceLoadingRequest) {
            requests += 1
            let metadata = request.contentInformationRequest != nil
            if metadata { withMetadata += 1 }
            let sample: String
            if let data = request.dataRequest {
                let length = data.requestsAllDataToEndOfResource ? "EOF" : String(data.requestedLength)
                sample = "#\(requests) \(data.requestedOffset)+\(length)\(metadata ? " info" : "")"
            } else {
                sample = "#\(requests) info-only"
            }
            if first.count < 6 {
                first.append(sample)
            } else {
                if latest.count == 6 { latest.removeFirst() }
                latest.append(sample)
            }
        }

        mutating func completeHTTP(after seconds: Double) {
            let ms = Int(seconds * 1000)
            httpCompleted += 1
            httpTotalMs += ms
            httpMaxMs = max(httpMaxMs, ms)
        }
    }

    func logStartupRequests(phase: String, elapsedMs: Int, waitingReason: String, final: Bool) {
        queue.async {
            guard let trace = self.startupTrace else { return }
            if final { self.startupTrace = nil }
            let samples = (trace.first + trace.latest).joined(separator: ", ")
            let mode = self.streaming ? "stream cache" : "HTTP ranges"
            nativeLog("Loader startup: \(phase) at \(elapsedMs) ms, waiting=\(waitingReason), mode=\(mode), avRequests=\(trace.requests) metadata=\(trace.withMetadata) cancelled=\(trace.cancelled) deliveredBytes=\(self.deliveredTotal), httpStarted=\(trace.httpStarted) httpCompleted=\(trace.httpCompleted) httpTotalMs=\(trace.httpTotalMs) httpMaxMs=\(trace.httpMaxMs); AV samples: [\(samples)]",
                      warn: !final)
        }
    }

    /// Logs when the player first had real audio to work with (past AVFoundation's few-byte type probe), which is how
    /// long the start waited on the network, and any slow range after. Queue only.
    private func noteDelivered(start: Int64, bytes: Int, tookSec: Double, rangeSeek: Bool = false) {
        if bytes > 0 { byteTiming.delivered(range: rangeSeek) }
        let host = source.host ?? "?"
        deliveredTotal += bytes
        if !firstBytesLogged {
            guard deliveredTotal >= 64 * 1024 else { return }
            firstBytesLogged = true
            nativeLog(String(format: "Loader: first 64 KB to the player after %.0f ms (last range %ld KB at %lld in %.0f ms, %@%@)",
                             (ProcessInfo.processInfo.systemUptime - createdAt) * 1000, bytes / 1024, start, tookSec * 1000,
                             host, streaming ? ", stream cache" : ""))
        }
    }

    private func retry(_ loadingRequest: AVAssetResourceLoadingRequest, from start: Int64, end: Int64, attempt: Int) -> Bool {
        guard attempt < Self.retryDelays.count else { return false }
        noteRetry()
        nativeLog("Loader: range at \(start) failed, retry \(attempt + 1)", warn: true)
        queue.asyncAfter(deadline: .now() + Self.retryDelays[attempt]) {
            self.fetch(loadingRequest, from: start, end: end, attempt: attempt + 1)
        }
        return true
    }

    private func fetch(_ loadingRequest: AVAssetResourceLoadingRequest, from start: Int64, end: Int64, attempt: Int = 0) {
        let key = ObjectIdentifier(loadingRequest)
        // Before the streaming branch: a request arriving after cancelAll must not acquire a StreamCache entry it never releases.
        if invalidated || cancelled.contains(key) || loadingRequest.isCancelled { return }
        if streaming { return stream(loadingRequest, from: start, end: end, attempt: attempt) }
        if start > end {
            loadingRequest.finishLoading()
            return
        }
        let chunkEnd = min(end, start + chunkBytes - 1)
        let headerEnd = Int64(GoogleAACPriming.headerBytes - 1)
        let isOpeningProbe = start == 0 && end == 1
        let readsHeader = handlesGoogleAACHeader && (isOpeningProbe || (start <= headerEnd && chunkEnd >= 8))
        let began = ProcessInfo.processInfo.systemUptime

        // Serve directly from memory when bytes (and content length, if requested) are already cached.
        if loadingRequest.contentInformationRequest == nil || knownLength != nil,
           let cached = rangeCache.read(from: start, maxEnd: chunkEnd) {
            if let length = knownLength { loadingRequest.contentInformationRequest?.contentLength = length }
            if loadingRequest.dataRequest == nil {
                loadingRequest.finishLoading()
            } else {
                deliver(cached, request: loadingRequest, start: start, began: began, probe: isOpeningProbe)
                advance(loadingRequest, next: start + Int64(cached.count), end: end)
            }
            return
        }

        // On a slow connection the ranges after this one are already on their way (RangeReadAhead): this one may have
        // landed, or be about to. The header range is always asked for itself, it is normalized as a unit.
        let lookahead = slowConnection ? (min(end, (knownLength ?? Int64.max) - 1), chunkBytes) : nil
        if !readsHeader, loadingRequest.dataRequest != nil,
           loadingRequest.contentInformationRequest == nil || knownLength != nil,
           readAhead.take(start, end: chunkEnd, planNext: lookahead, { [weak self] data in
            guard let self else { return }
            guard let data else { return self.request(loadingRequest, from: start, end: end, attempt: attempt) } // the usual way
            self.rangeCache.store(offset: start, data: data)
            guard self.isActive(loadingRequest) else { return }
            if let length = self.knownLength { loadingRequest.contentInformationRequest?.contentLength = length }
            self.deliver(data, request: loadingRequest, start: start, began: began, probe: isOpeningProbe)
            self.advance(loadingRequest, next: start + Int64(data.count), end: end)
        }) { return }

        // Join an in-flight chunk fetch that already covers [start] instead of opening a duplicate HTTP request.
        if let existing = activeFetches.first(where: { fetch in
            !fetch.completed &&
                fetch.requestStart <= start &&
                start >= fetch.deliveredLimit &&
                start <= fetch.limit &&
                (loadingRequest.contentInformationRequest == nil || knownLength != nil || fetch.requestStart == 0)
        }) {
            existing.detachedAt = nil
            existing.waiters.append(ChunkWaiter(loadingRequest, start: start, end: end, chunkEnd: chunkEnd, attempt: attempt, began: began))
            return
        }

        request(loadingRequest, from: start, end: end, attempt: attempt)
    }

    private func isActive(_ request: AVAssetResourceLoadingRequest) -> Bool {
        !invalidated && !cancelled.contains(ObjectIdentifier(request)) && !request.isCancelled
    }

    private func rangeRequest(from start: Int64, to end: Int64) -> URLRequest {
        var request = URLRequest(url: source)
        for (name, value) in headers { request.setValue(value, forHTTPHeaderField: name) }
        request.setValue("identity", forHTTPHeaderField: "Accept-Encoding")
        request.setValue("bytes=\(start)-\(end)", forHTTPHeaderField: "Range")
        return request
    }

    private func request(_ loadingRequest: AVAssetResourceLoadingRequest, from start: Int64, end: Int64, attempt: Int) {
        guard isActive(loadingRequest) else { return }
        let chunkEnd = min(end, start + chunkBytes - 1)
        let headerEnd = Int64(GoogleAACPriming.headerBytes - 1)
        let isOpeningProbe = start == 0 && end == 1
        let readsHeader = handlesGoogleAACHeader && (isOpeningProbe || (start <= headerEnd && chunkEnd >= 8))
        let requestStart = readsHeader ? 0 : start
        let requestEnd: Int64
        if readsHeader {
            requestEnd = min(max(headerEnd, chunkBytes - 1), (knownLength ?? Int64.max) - 1)
        } else {
            requestEnd = min(start + chunkBytes - 1, (knownLength ?? Int64.max) - 1)
        }

        var request = rangeRequest(from: requestStart, to: requestEnd)
        let host = source.host ?? ""
        let openingThroughProxy = (loadingRequest.dataRequest?.requestedOffset ?? 0) == 0 && !firstBytesLogged && fastProxyOpening
            && (host == "googlevideo.com" || host.hasSuffix(".googlevideo.com"))
        let openingTimeout = openingThroughProxy && attempt < Self.proxyOpeningTimeouts.count
            ? Self.proxyOpeningTimeouts[attempt] : nil
        if let openingTimeout { request.timeoutInterval = openingTimeout }

        trimDetachedFetches(maxDetached: 1)
        let began = ProcessInfo.processInfo.systemUptime
        startupTrace?.httpStarted += 1
        let chunkFetch = ChunkFetch(requestStart: requestStart, limit: requestEnd)
        chunkFetch.waiters.append(ChunkWaiter(loadingRequest, start: start, end: end, chunkEnd: chunkEnd, attempt: attempt, began: began))
        var header = Data()
        var normalize = readsHeader
        var refusal: Int?
        var injectedError: NSError?
        var accepted = false
        var stopAfterWindow = false
        var openEnded200 = false

        let task = http.task(request, on: queue, response: { [weak self, weak chunkFetch] response in
            guard let self, let chunkFetch, !self.invalidated, !chunkFetch.completed else { return false }
            if start > 2_000_000, Self.injectedFailures > 0 {
                Self.injectedFailures -= 1
                refusal = Self.injectedStatus
                if refusal == nil { injectedError = NSError(domain: NSURLErrorDomain, code: NSURLErrorNetworkConnectionLost) }
                print("Loader: injected failure at \(start) (attempt \(attempt))")
                return false
            }
            let status = response?.statusCode ?? 0
            let range = PlaybackContentRange(response?.value(forHTTPHeaderField: "Content-Range"))
            let encoding = response?.value(forHTTPHeaderField: "Content-Encoding")?.lowercased()
            guard encoding == nil || encoding == "identity" else { refusal = status; return false }
            if status == 206, let range, range.start == requestStart, range.end <= requestEnd {
                chunkFetch.limit = range.end
            } else if status != 200 || requestStart != 0 {
                refusal = status
                return false
            } else {
                let length = response?.expectedContentLength ?? -1
                openEnded200 = length < 0
                stopAfterWindow = length < 0 || length > requestEnd + 1
            }
            if self.knownLength == nil {
                self.knownLength = range?.total ?? (status == 200 ? response.flatMap { $0.expectedContentLength > 0 ? $0.expectedContentLength : nil } : nil)
            }
            if let length = self.knownLength {
                chunkFetch.limit = min(chunkFetch.limit, length - 1)
                for waiter in chunkFetch.waiters where self.isActive(waiter.loadingRequest) {
                    waiter.loadingRequest.contentInformationRequest?.contentLength = length
                }
                let infoOnly = chunkFetch.waiters.filter { self.isActive($0.loadingRequest) && $0.loadingRequest.dataRequest == nil }
                if !infoOnly.isEmpty {
                    chunkFetch.waiters.removeAll { $0.loadingRequest.dataRequest == nil }
                    for waiter in infoOnly { waiter.loadingRequest.finishLoading() }
                }
            }
            accepted = true
            return true
        }, data: { [weak self, weak chunkFetch] bytes in
            guard let self, let chunkFetch, !self.invalidated, !chunkFetch.completed, chunkFetch.received <= chunkFetch.limit else { return }
            let bounded = bytes.prefix(Int(min(Int64(bytes.count), chunkFetch.limit - chunkFetch.received + 1)))
            var output = bounded
            var offset = chunkFetch.received
            chunkFetch.received += Int64(bounded.count)
            if normalize {
                let need = Int(min(Int64(GoogleAACPriming.headerBytes), chunkFetch.limit + 1))
                let take = min(need - header.count, output.count)
                header.append(output.prefix(take))
                guard header.count == need else { return }
                if GoogleAACPriming.normalize(&header), !self.didLogGoogleAACHeader {
                    self.didLogGoogleAACHeader = true
                    nativeLog("Loader: explicit YouTube AAC priming")
                }
                header.append(output.dropFirst(take))
                output = header
                header = Data()
                offset = 0
                normalize = false
            }
            if offset == 0, self.chunkFlac == nil { self.chunkFlac = Self.parseFlac(output) }
            self.rangeCache.store(offset: offset, data: output)
            let outputEnd = offset + Int64(output.count)
            chunkFetch.deliveredLimit = max(chunkFetch.deliveredLimit, outputEnd)

            var remaining: [ChunkWaiter] = []
            var finished: [ChunkWaiter] = []
            for waiter in chunkFetch.waiters {
                guard self.isActive(waiter.loadingRequest) else { continue }
                if waiter.loadingRequest.dataRequest != nil, outputEnd > waiter.next, waiter.next <= waiter.chunkEnd {
                    let skip = Int(max(0, waiter.next - offset))
                    let take = Int(min(Int64(output.count - skip), waiter.chunkEnd - waiter.next + 1))
                    if take > 0 {
                        let supplied = output.dropFirst(skip).prefix(take)
                        self.deliver(supplied, request: waiter.loadingRequest, start: waiter.next, began: waiter.began, probe: waiter.probe)
                        waiter.next += Int64(supplied.count)
                    }
                }
                if waiter.next > waiter.chunkEnd {
                    finished.append(waiter)
                } else {
                    remaining.append(waiter)
                }
            }
            chunkFetch.waiters = remaining
            for waiter in finished {
                self.advance(waiter.loadingRequest, next: waiter.next, end: waiter.end)
            }
            if chunkFetch.waiters.isEmpty && chunkFetch.detachedAt == nil {
                chunkFetch.detachedAt = ProcessInfo.processInfo.systemUptime
                self.trimDetachedFetches(maxDetached: 1)
            }
            if stopAfterWindow, chunkFetch.received > chunkFetch.limit { chunkFetch.task?.cancel() }
        }, complete: { [weak self, weak chunkFetch] error in
            guard let self, let chunkFetch, !self.invalidated else { return }
            let wasCancelledLocally = chunkFetch.completed
            chunkFetch.completed = true
            self.activeFetches.removeAll { $0 === chunkFetch }
            let seconds = ProcessInfo.processInfo.systemUptime - began
            if !wasCancelledLocally { self.startupTrace?.completeHTTP(after: seconds) }
            let waiters = chunkFetch.waiters.filter { self.isActive($0.loadingRequest) }
            chunkFetch.waiters.removeAll()

            if let refusal {
                for waiter in waiters {
                    self.rangeFailure(waiter.loadingRequest, start: waiter.next, end: waiter.end, attempt: waiter.attempt, status: refusal)
                }
            } else if accepted, (chunkFetch.received > chunkFetch.limit || (openEnded200 && error == nil && chunkFetch.received > requestStart)) {
                if openEnded200 && chunkFetch.received <= chunkFetch.limit {
                    self.knownLength = chunkFetch.received
                    self.deliveredEnd = true
                }
                let fetchedBytes = chunkFetch.received - requestStart
                if seconds >= Self.slowRangeSec {
                    nativeLog(String(format: "Loader: slow range, %lld KB at %lld took %.1f s", fetchedBytes / 1024, requestStart, seconds), warn: true)
                }
                if !self.slowConnection, seconds >= Self.readAheadAfterSec, fetchedBytes >= Self.readAheadMinBytes {
                    self.slowConnection = true
                    nativeLog("Loader: slow connection; fetching \(self.readAhead.depth) more ranges at once")
                }
                for waiter in waiters {
                    if waiter.loadingRequest.dataRequest == nil || (openEnded200 && chunkFetch.received <= chunkFetch.limit) {
                        waiter.loadingRequest.finishLoading()
                    } else {
                        self.advance(waiter.loadingRequest, next: waiter.next, end: waiter.end)
                    }
                }
            } else if !wasCancelledLocally {
                let transport = injectedError ?? (error as NSError?) ?? NSError(domain: NSURLErrorDomain, code: NSURLErrorNetworkConnectionLost)
                for waiter in waiters {
                    self.rangeFailure(waiter.loadingRequest, start: waiter.next, end: waiter.end, attempt: waiter.attempt,
                                      error: transport, openingTimeout: openingTimeout)
                }
            }
        }, metrics: { [weak self] metrics in self?.recordRoute(metrics) })
        chunkFetch.task = task
        activeFetches.append(chunkFetch)
        task.resume()
    }

    private func rangeFailure(_ loadingRequest: AVAssetResourceLoadingRequest, start: Int64, end: Int64, attempt: Int,
                              status: Int = 0, error: NSError? = nil, openingTimeout: TimeInterval? = nil) {
        if let error {
            noteFailure("\(error.domain) \(error.code) at \(start)")
            if let openingTimeout, error.domain == NSURLErrorDomain, error.code == NSURLErrorTimedOut, !firstBytesLogged {
                nativeLog("Loader: opening YouTube range through proxy timed out after \(openingTimeout) s (attempt \(attempt + 1))", warn: true)
                if attempt == Self.proxyOpeningTimeouts.count - 1 {
                    loadingRequest.finishLoading(with: error)
                    reportTerminalFailure(error.code)
                    return
                }
            }
            if retry(loadingRequest, from: start, end: end, attempt: attempt) { return }
            loadingRequest.finishLoading(with: error)
            return
        }
        noteFailure("HTTP \(status) at \(start)")
        if status == 429 || status >= 500 || status == 0,
           retry(loadingRequest, from: start, end: end, attempt: attempt) { return }
        if [403, 404, 410].contains(status), nextMirror() {
            fetch(loadingRequest, from: start, end: end, attempt: 0)
            return
        }
        if [403, 404, 410].contains(status) { reportTerminalFailure(status) }
        loadingRequest.finishLoading(with: NSError(domain: "Laya", code: status,
                                                    userInfo: [NSLocalizedDescriptionKey: "HTTP \(status)"]))
    }

    private func deliver(_ bytes: Data, request: AVAssetResourceLoadingRequest, start: Int64, began: TimeInterval, probe: Bool = false) {
        request.dataRequest?.respond(with: bytes)
        if !probe { noteDelivered(start: start, bytes: bytes.count, tookSec: ProcessInfo.processInfo.systemUptime - began) }
    }

    private func advance(_ loadingRequest: AVAssetResourceLoadingRequest, next: Int64, end: Int64) {
        let finalEnd = min(end, (knownLength ?? Int64.max) - 1)
        if let length = knownLength, next >= length { deliveredEnd = true }
        if next > finalEnd {
            loadingRequest.finishLoading()
        } else {
            fetch(loadingRequest, from: next, end: finalEnd)
        }
    }

    // MARK: - Read-ahead on a slow connection

    private static let readAheadDepth = 2
    private static let readAheadAfterSec = 1.5
    private static let readAheadMinBytes = 256 * 1024
    /// Set once a full range took [readAheadAfterSec]: see [RangeReadAhead]. Queue only.
    private var slowConnection = false
    private var routeLogged = false

    private func recordRoute(_ metrics: URLSessionTaskMetrics) {
        guard !routeLogged else { return }
        let connections = metrics.transactionMetrics.filter { $0.resourceFetchType == .networkLoad && $0.response != nil }
        guard !connections.isEmpty else { return }
        routeLogged = true
        let proxied = connections.filter(\.isProxyConnection).count
        let route = proxied == 0 ? "direct" : proxied == connections.count ? "proxy" : "mixed"
        nativeLog("Loader route: YouTube audio network=\(route)")
    }

    private lazy var readAhead = RangeReadAhead(depth: Self.readAheadDepth) { [weak self] start, end, done in
        guard let self, !self.invalidated else { done(nil); return {} }
        let request = self.rangeRequest(from: start, to: end)
        let began = ProcessInfo.processInfo.systemUptime
        self.startupTrace?.httpStarted += 1
        var data = Data()
        let count = Int(end - start + 1)
        let task = self.http.task(request, on: self.queue, response: { response in
            let range = PlaybackContentRange(response?.value(forHTTPHeaderField: "Content-Range"))
            let encoding = response?.value(forHTTPHeaderField: "Content-Encoding")?.lowercased()
            return response?.statusCode == 206 && range?.start == start && range?.end == end &&
                (encoding == nil || encoding == "identity")
        }, data: { bytes in
            if data.count <= count { data.append(bytes.prefix(count + 1 - data.count)) }
        }, complete: { [weak self] error in
            guard let self, !self.invalidated else { return }
            self.startupTrace?.completeHTTP(after: ProcessInfo.processInfo.systemUptime - began)
            done(error == nil && data.count == count ? data : nil)
        })
        task.resume()
        return { task.cancel() }
    }

    // MARK: - Streaming (any host but googlevideo)

    /// PlayerClient.rangeBytesFor gives no bound for hosts other than googlevideo. Those are served from StreamCache's
    /// one sequential download per URL (shared with the Automix / karaoke / alignment readers): bytes already on disk
    /// are answered at once, later ones as they arrive.
    private var streaming: Bool { chunkBytes >= Int64.max / 2 }

    private final class Serve {
        let request: AVAssetResourceLoadingRequest
        var next: Int64
        var end: Int64 // inclusive; Int64.max - 1 = to the end of the file
        var token: Int?
        var rangeAllowed = true
        var waitingForRange = false
        init(_ request: AVAssetResourceLoadingRequest, from: Int64, end: Int64) { self.request = request; next = from; self.end = end }
    }

    private var serves: [ObjectIdentifier: Serve] = [:]
    private var entry: StreamCache.Entry?
    private var released = false
    private var rangeServe: Serve?
    private var rangeRefused = false
    private let seekWindow: Int64 = 1024 * 1024
    private var flacHeadToken: Int?
    private var flacHeadCompletion: ((FlacHeadResult) -> Void)?
    private var flacHeadDeadline: FlacHeadDeadline?

    enum FlacHeadResult { case ready, slow, failed(Int) }

    var needsFlacHead: Bool {
        streaming &&
            mimeType.split(separator: ";").first?.trimmingCharacters(in: .whitespaces).lowercased() == "audio/flac"
    }

    func waitForFlacHead(patient: Bool, completion: @escaping (FlacHeadResult) -> Void) {
        queue.async { [self] in
            guard !self.invalidated else { return }
            let deadline = FlacHeadDeadline(patient: patient)
            self.flacHeadCompletion = completion
            self.flacHeadDeadline = deadline
            if self.entry == nil { self.entry = StreamCache.shared.acquire(self.source, headers: self.headers) }
            self.queue.asyncAfter(deadline: deadline.time) { [weak self] in self?.checkFlacHead() }
            self.checkFlacHead()
        }
    }

    private func checkFlacHead() {
        guard let entry, let completion = flacHeadCompletion, let deadline = flacHeadDeadline else { return }
        if let token = flacHeadToken { entry.cancelWait(token); flacHeadToken = nil }
        let state = entry.state
        let result: FlacHeadResult
        if StreamCache.Entry.hasFlacHead(written: state.written, length: state.length, complete: state.complete) {
            result = .ready
        } else if state.status != 0 || state.complete {
            if switchedMirror(written: state.written) { return checkFlacHead() }
            result = .failed(state.status == 0 ? NSURLErrorZeroByteResource : state.status)
        } else {
            switch deadline.outcome(cooldown: entry.cooldownDeadline) {
            case .slow: result = .slow
            case let .failed(status):
                if status == 429, switchedMirror(written: state.written) { return checkFlacHead() }
                result = .failed(status)
            case .wait:
                flacHeadToken = entry.waitForFlacHead(until: deadline.time, on: queue) { [weak self, weak entry] in
                    guard let self, self.entry === entry else { return }
                    self.checkFlacHead()
                }
                return
            }
        }
        flacHeadCompletion = nil
        completion(result)
    }

    private func stream(_ lr: AVAssetResourceLoadingRequest, from start: Int64, end: Int64, attempt: Int) {
        if entry == nil { entry = StreamCache.shared.acquire(source, headers: headers) }
        let s = Serve(lr, from: start, end: end)
        serves[ObjectIdentifier(lr)] = s
        pump(s)
    }

    private func finish(_ s: Serve, error: Error? = nil) {
        let key = ObjectIdentifier(s.request)
        serves[key] = nil
        if let error { s.request.finishLoading(with: error) } else { s.request.finishLoading() }
    }

    private func pump(_ s: Serve) {
        let key = ObjectIdentifier(s.request)
        guard !invalidated, serves[key] === s, !cancelled.contains(key), !s.request.isCancelled, let entry else { serves[key] = nil; return }
        guard rangeServe !== s else { return }
        s.token = nil
        s.waitingForRange = false
        let st = entry.state
        if knownLength == nil { knownLength = st.length }
        if let length = knownLength {
            s.request.contentInformationRequest?.contentLength = length
            s.end = min(s.end, length - 1)
        }
        if s.request.contentInformationRequest != nil, knownLength == nil, !st.complete {
            if st.status != 0 {
                if switchedMirror(written: st.written) { return }
                return fail(s, st.status)
            }
            return waitFor(s, entry, need: nil)
        }
        let refused = st.status != 0 && st.written <= s.next
        if refused, switchedMirror(written: st.written) { return }
        if refused { return fail(s, st.status) }
        guard let data = s.request.dataRequest else { return finish(s) } // only the type-and-length ask
        let from = s.next
        while s.next <= s.end {
            let chunk = entry.read(at: s.next, count: Int(min(256 * 1024, s.end - s.next + 1)))
            if chunk.isEmpty { break }
            data.respond(with: chunk)
            s.next += Int64(chunk.count)
            if let length = knownLength, s.next >= length { deliveredEnd = true }
        }
        // From disk: no range timing here (StreamCache logs its own connections), only the first-bytes line.
        if s.next > from, !(from == 0 && s.end == 1) { noteDelivered(start: from, bytes: Int(s.next - from), tookSec: 0) }
        let now = entry.state
        if s.next > s.end || (now.complete && s.next >= now.written) { return finish(s) }
        if now.status != 0 && now.written <= s.next { return fail(s, now.status) }
        if s.rangeAllowed, !rangeRefused, !precise, !now.complete, s.next - now.written >= seekWindow {
            if !now.receivedHeaders { return waitFor(s, entry, need: nil, headers: true) }
            if now.acceptsRanges {
                if rangeServe == nil {
                    if let deadline = entry.cooldownDeadline {
                        return waitFor(s, entry, need: s.next + 1, retryAt: deadline)
                    }
                    return seekRange(s)
                }
                s.waitingForRange = true
            }
        }
        waitFor(s, entry, need: s.next + 1)
    }

    private func nextMirror() -> Bool {
        guard !mirrors.isEmpty else { return false }
        let from = source.host ?? ""
        source = mirrors.removeFirst()
        nativeLog("Loader: \(from) refused; trying \(source.host ?? "")", warn: true)
        return true
    }

    /// Moves every waiting serve onto the next mirror, when this host refused the file before sending any of it.
    private func switchedMirror(written: Int64) -> Bool {
        guard written == 0, let entry, nextMirror() else { return false }
        let waiting = Array(serves.values)
        waiting.forEach { o in o.token.map { entry.cancelWait($0) }; o.token = nil }
        entry.release()
        self.entry = StreamCache.shared.acquire(source, headers: headers)
        waiting.forEach { pump($0) }
        return true
    }

    private func seekRange(_ s: Serve) {
        let key = ObjectIdentifier(s.request)
        let start = s.next
        let end = start + min(seekWindow - 1, s.end - start)
        let began = ProcessInfo.processInfo.systemUptime
        var accepted = false
        var last = end
        rangeServe = s
        let task = http.task(rangeRequest(from: start, to: end), on: queue, response: { [weak self, weak s] response in
            guard let self, let s, self.isActive(s.request), self.rangeServe === s else { return false }
            let status = response?.statusCode
            let encoding = response?.value(forHTTPHeaderField: "Content-Encoding")?.lowercased()
            guard status == 206, encoding == nil || encoding == "identity",
                  let range = PlaybackContentRange(response?.value(forHTTPHeaderField: "Content-Range")),
                  range.start == start, range.end <= min(end, (range.total ?? Int64.max) - 1),
                  range.total == nil || self.knownLength == nil || self.knownLength == range.total else {
                if status == 200 || status == 416 || status == 206 { self.rangeRefused = true }
                return false
            }
            last = range.end
            if self.knownLength == nil { self.knownLength = range.total }
            accepted = true
            return true
        }, data: { [weak self, weak s] bytes in
            guard let self, let s, self.isActive(s.request), self.rangeServe === s, s.next <= last else { return }
            let chunk = bytes.prefix(Int(min(Int64(bytes.count), last - s.next + 1)))
            s.request.dataRequest?.respond(with: chunk)
            self.noteDelivered(start: s.next, bytes: chunk.count, tookSec: ProcessInfo.processInfo.systemUptime - began, rangeSeek: true)
            s.next += Int64(chunk.count)
            if let length = self.knownLength, s.next >= length { self.deliveredEnd = true }
        }, complete: { [weak self, weak s] error in
            guard let self, let s, self.rangeServe === s else { return }
            self.rangeServe = nil
            self.tasks[key] = nil
            if !accepted || error != nil || s.next <= last { s.rangeAllowed = false }
            self.wakeRangeWaiter()
            self.pump(s)
        })
        tasks[key] = task
        task.resume()
    }

    private func waitFor(_ s: Serve, _ entry: StreamCache.Entry, need: Int64?, headers: Bool = false,
                         retryAt: DispatchTime? = nil) {
        var token: Int?
        token = entry.wait(for: need, headers: headers, on: queue) { [weak self, weak s] in
            if let self, let s, s.token == token { self.pump(s) }
        }
        s.token = token
        if let retryAt, let token {
            queue.asyncAfter(deadline: retryAt) { [weak self, weak s] in
                guard let self, let s, s.token == token, self.isActive(s.request),
                      self.serves[ObjectIdentifier(s.request)] === s else { return }
                self.entry?.cancelWait(token)
                self.pump(s)
            }
        }
    }

    private func wakeRangeWaiter() {
        guard let s = serves.values.first(where: \.waitingForRange) else { return }
        if let token = s.token { entry?.cancelWait(token) }
        pump(s)
    }

    private func fail(_ s: Serve, _ status: Int) {
        let reason = status > 0 ? "HTTP \(status)" : "transport code \(status)"
        noteFailure("stream \(reason) at \(s.next)")
        reportTerminalFailure(status)
        finish(s, error: NSError(domain: "Laya", code: status, userInfo: [NSLocalizedDescriptionKey: reason]))
    }

    private func reportTerminalFailure(_ status: Int) {
        guard terminalFailure == nil else { return }
        terminalFailure = status
        notifyRecordedTerminalFailure()
    }

    private func releaseStreaming() {
        if let token = flacHeadToken { entry?.cancelWait(token) }
        flacHeadToken = nil
        flacHeadCompletion = nil
        serves.values.forEach { s in s.token.map { entry?.cancelWait($0) } }
        serves.removeAll()
        rangeServe = nil
        if !released { released = true; entry?.release() }
    }

    private func uti(for mime: String) -> String {
        let base = mime.split(separator: ";").first.map(String.init)?.trimmingCharacters(in: .whitespaces) ?? ""
        switch base {
        case "audio/mp4", "audio/m4a", "audio/x-m4a": return AVFileType.m4a.rawValue
        case "video/mp4": return AVFileType.mp4.rawValue
        case "audio/mpeg": return AVFileType.mp3.rawValue
        case "audio/aac": return "public.aac-audio"
        // Addon streams: FLAC plays natively from iOS 11 (ALAC arrives as audio/mp4 above).
        case "audio/flac", "audio/x-flac": return "org.xiph.flac"
        case "audio/wav", "audio/x-wav": return AVFileType.wav.rawValue
        case "audio/aiff", "audio/x-aiff": return AVFileType.aiff.rawValue
        default: return AVFileType.m4a.rawValue
        }
    }
}

/// Hands AVPlayer an HLS playlist it refuses to read from disk: a file URL is rejected outright
/// (-11800, no tracks), while the identical bytes under a scheme of our own load. Tidal's lossless
/// arrives as a DASH manifest that DashToHls rewrites into one of these, pointing at absolute CDN
/// segment URLs, so AVFoundation fetches the audio itself and only the playlist comes through here.
/// An item playing a Tidal playlist, one way or the other: the engine swaps it for the assembled file once that is in.
protocol PlaylistBacked: AnyObject {
    /// The playlist file this was made from, so the engine can ask [HlsAssembly] about the same track.
    var source: URL { get }
    /// The same track as one file, once HlsAssembly has it.
    var assembled: URL? { get set }
}

final class PlaylistResourceLoader: NSObject, AVAssetResourceLoaderDelegate, PlaylistBacked {
    static let scheme = "bitchord-playlist"

    let queue = DispatchQueue(label: "bitchord.playlist-loader")
    let proxyURL: URL
    let source: URL
    var assembled: URL?
    private let playlist: Data

    init?(file: URL) {
        guard let data = try? Data(contentsOf: file),
              var components = URLComponents(url: file, resolvingAgainstBaseURL: false) else { return nil }
        components.scheme = PlaylistResourceLoader.scheme
        guard let proxy = components.url else { return nil }
        playlist = data
        proxyURL = proxy
        source = file
        super.init()
    }

    func resourceLoader(
        _ resourceLoader: AVAssetResourceLoader,
        shouldWaitForLoadingOfRequestedResource loadingRequest: AVAssetResourceLoadingRequest
    ) -> Bool {
        loadingRequest.contentInformationRequest?.contentType = "public.m3u-playlist"
        loadingRequest.contentInformationRequest?.contentLength = Int64(playlist.count)
        loadingRequest.contentInformationRequest?.isByteRangeAccessSupported = true
        if let wanted = loadingRequest.dataRequest {
            let start = min(Int(wanted.requestedOffset), playlist.count)
            let end = wanted.requestsAllDataToEndOfResource
                ? playlist.count
                : min(start + wanted.requestedLength, playlist.count)
            wanted.respond(with: playlist.subdata(in: start..<end))
        }
        loadingRequest.finishLoading()
        return true
    }
}

/// A Tidal HLS playlist's segments served to AVPlayer as the one fragmented MP4 they add up to (the init segment,
/// then each media segment in order — the very file HlsAssembly writes), each byte range fetched off the CDN the
/// moment AVPlayer asks for it. It streams exactly like the playlist and starts as quickly, but AVPlayer sees an
/// ordinary file with an audio track instead of an HLS stream, and only then does it run an MTAudioProcessingTap:
/// on the playlist itself the equaliser, reverb and karaoke stay silent until the assembled file takes over.
///
/// AVPlayer wants the file's length before its first byte, so every segment's size is asked for up front, all at
/// once, with a one-byte range (its Content-Range names the size; a GET, because the URLs are signed for one).
/// A CDN that won't answer a range, or a file AVPlayer won't play, fails the item; the engine then remembers the
/// track as refused and plays the playlist instead.
final class SegmentedResourceLoader: NSObject, AVAssetResourceLoaderDelegate, PlaylistBacked {
    static let scheme = "bitchord-segments"
    /// Ranges are fetched at most this long, so the first audio and a seek's never wait on a whole segment.
    private static let pieceBytes: Int64 = 512 * 1024
    /// Renditions (the init segment's path, which outlives a re-resolve) that failed this way. Main thread only.
    private static var refused = Set<String>()

    let queue = DispatchQueue(label: "bitchord.segments-loader")
    let proxyURL: URL
    let source: URL
    var assembled: URL?
    /// Which rendition this is, for [refuse].
    let key: String
    private let parts: [URL]
    /// Where each part starts in the file, then the file's length; nil until every size is in.
    private var offsets: [Int64]?
    private var failed = false
    private var waiting: [AVAssetResourceLoadingRequest] = []
    private var tasks: [ObjectIdentifier: URLSessionTask] = [:]
    private let session: URLSession = {
        let config = URLSessionConfiguration.ephemeral
        config.timeoutIntervalForRequest = 30
        config.httpMaximumConnectionsPerHost = 16
        return URLSession(configuration: config)
    }()

    /// Nil for a playlist that names no whole track, or a rendition already refused.
    init?(file: URL) {
        guard let track = HlsAssembly.parse(file) else { return nil }
        let key = Self.key(track.initial)
        guard !Self.refused.contains(key),
              let proxy = URL(string: "\(Self.scheme)://track/\(UUID().uuidString).mp4") else { return nil }
        self.key = key
        parts = [track.initial] + track.segments
        proxyURL = proxy
        source = file
        super.init()
        measure()
    }

    deinit { session.invalidateAndCancel() }

    static func refuse(_ key: String) { refused.insert(key) }

    /// Whether [init] would take [file] (it names a whole track whose rendition was not refused). Reads the file.
    static func serves(_ file: URL) -> Bool {
        HlsAssembly.parse(file).map { !refused.contains(key($0.initial)) } ?? false
    }

    private static func key(_ initial: URL) -> String {
        URLComponents(url: initial, resolvingAgainstBaseURL: false)?.path ?? initial.path
    }

    private func measure() {
        var sizes = [Int64?](repeating: nil, count: parts.count)
        let group = DispatchGroup()
        for (i, url) in parts.enumerated() {
            group.enter()
            var request = URLRequest(url: url)
            request.setValue("bytes=0-0", forHTTPHeaderField: "Range")
            session.dataTask(with: request) { [weak self] _, response, _ in
                defer { group.leave() }
                let http = response as? HTTPURLResponse
                let total = (http?.value(forHTTPHeaderField: "Content-Range")?.split(separator: "/").last).flatMap { Int64($0) }
                self?.queue.async { sizes[i] = http?.statusCode == 206 ? total : nil }
            }.resume()
        }
        group.notify(queue: queue) { [weak self] in
            guard let self else { return }
            guard sizes.allSatisfy({ ($0 ?? 0) > 0 }) else {
                print("SegmentedResourceLoader: the CDN gave no segment sizes; failing over to the playlist")
                self.failed = true
                self.waiting.forEach { $0.finishLoading(with: URLError(.cannotParseResponse)) }
                self.waiting = []
                return
            }
            var at: Int64 = 0
            self.offsets = [0] + sizes.map { at += $0!; return at }
            let ready = self.waiting
            self.waiting = []
            ready.forEach(self.serve)
        }
    }

    func resourceLoader(
        _ resourceLoader: AVAssetResourceLoader,
        shouldWaitForLoadingOfRequestedResource loadingRequest: AVAssetResourceLoadingRequest
    ) -> Bool {
        if failed { loadingRequest.finishLoading(with: URLError(.cannotParseResponse)) }
        else if offsets == nil { waiting.append(loadingRequest) }
        else { serve(loadingRequest) }
        return true
    }

    func resourceLoader(_ resourceLoader: AVAssetResourceLoader, didCancel loadingRequest: AVAssetResourceLoadingRequest) {
        waiting.removeAll { $0 === loadingRequest }
        tasks.removeValue(forKey: ObjectIdentifier(loadingRequest))?.cancel()
    }

    private func serve(_ request: AVAssetResourceLoadingRequest) {
        guard let offsets, let length = offsets.last else { return }
        if let info = request.contentInformationRequest {
            info.contentType = AVFileType.mp4.rawValue
            info.contentLength = length
            info.isByteRangeAccessSupported = true
        }
        guard let data = request.dataRequest else { return request.finishLoading() }
        let end = data.requestsAllDataToEndOfResource
            ? length : min(length, data.requestedOffset + Int64(data.requestedLength))
        fetch(request, from: data.currentOffset, to: end)
    }

    /// [from]..<[to] of the file into [request], a piece at a time and never across a segment's end.
    private func fetch(_ request: AVAssetResourceLoadingRequest, from: Int64, to end: Int64) {
        guard let offsets, !request.isCancelled else { return }
        guard from < end else { tasks[ObjectIdentifier(request)] = nil; return request.finishLoading() }
        // The part [from] falls in: the last one starting at or before it.
        var lo = 0, hi = parts.count - 1
        while lo < hi { let mid = (lo + hi + 1) / 2; if offsets[mid] <= from { lo = mid } else { hi = mid - 1 } }
        let part = lo
        let stop = min(end, offsets[part + 1], from + Self.pieceBytes)
        var get = URLRequest(url: parts[part])
        get.setValue("bytes=\(from - offsets[part])-\(stop - offsets[part] - 1)", forHTTPHeaderField: "Range")
        let task = session.dataTask(with: get) { [weak self] body, response, error in
            self?.queue.async {
                guard let self, !request.isCancelled, !request.isFinished else { return }
                let status = (response as? HTTPURLResponse)?.statusCode ?? 0
                guard error == nil, status == 206, let body, Int64(body.count) == stop - from else {
                    if (error as? URLError)?.code == .cancelled { return }
                    self.tasks[ObjectIdentifier(request)] = nil
                    return request.finishLoading(with: error ?? URLError(.badServerResponse))
                }
                request.dataRequest?.respond(with: body)
                self.fetch(request, from: stop, to: end)
            }
        }
        tasks[ObjectIdentifier(request)] = task
        task.resume()
    }
}
