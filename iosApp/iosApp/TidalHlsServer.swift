import Foundation
import Network

/// Serves a Tidal HLS index to AVPlayer on loopback. Every segment is fetched by Laya's
/// URLSession so the configured app proxy also applies to the media bytes.
final class TidalHlsServer {
    static let shared = TidalHlsServer()

    private struct Playlist {
        let text: Data
        let segments: [URL]
        let requiresByteRanges: Bool
        /// Sent with every upstream fetch: a YouTube stream wants its minting client's headers (none for Tidal).
        var headers: [String: String] = [:]
        var network = NetworkReport()
        var timings: [WeakTiming] = []
    }

    private final class WeakTiming {
        weak var value: PlaybackByteTiming?
        init(_ value: PlaybackByteTiming) { self.value = value }
    }

    private struct NetworkReport {
        var requests = 0
        var replies = 0
        var proxied = 0
        var direct = 0
        var slowestMs = 0
        var bytes: Int64 = 0
        var lastFailure: String?
        var slowFetches: [String] = []
    }

    private final class StreamSession: NSObject, URLSessionDataDelegate, @unchecked Sendable {
        private let lock = NSLock()
        private var bridges: [Int: SegmentBridge] = [:]
        private var session: URLSession!

        override init() {
            super.init()
            let config = URLSessionConfiguration.ephemeral
            config.timeoutIntervalForRequest = 12
            config.timeoutIntervalForResource = 18
            config.requestCachePolicy = .reloadIgnoringLocalCacheData
            session = URLSession(configuration: config, delegate: self, delegateQueue: nil)
        }

        func start(_ request: URLRequest, bridge: SegmentBridge) -> URLSessionDataTask {
            let task = session.dataTask(with: request)
            lock.lock()
            bridges[task.taskIdentifier] = bridge
            lock.unlock()
            bridge.attach(task)
            task.resume()
            return task
        }

        private func bridge(for task: URLSessionTask, remove: Bool = false) -> SegmentBridge? {
            lock.lock(); defer { lock.unlock() }
            return remove ? bridges.removeValue(forKey: task.taskIdentifier) : bridges[task.taskIdentifier]
        }

        func urlSession(_ session: URLSession, dataTask: URLSessionDataTask, didReceive response: URLResponse,
                        completionHandler: @escaping (URLSession.ResponseDisposition) -> Void) {
            guard let bridge = bridge(for: dataTask) else { return completionHandler(.cancel) }
            completionHandler(bridge.accept(response as? HTTPURLResponse) ? .allow : .cancel)
        }

        func urlSession(_ session: URLSession, dataTask: URLSessionDataTask, didReceive data: Data) {
            bridge(for: dataTask)?.enqueue(data)
        }

        func urlSession(_ session: URLSession, task: URLSessionTask, didCompleteWithError error: Error?) {
            bridge(for: task, remove: true)?.complete(error)
        }

        func urlSession(_ session: URLSession, task: URLSessionTask, didFinishCollecting metrics: URLSessionTaskMetrics) {
            bridge(for: task)?.record(metrics)
        }
    }

    struct SegmentBody {
        private var remaining: Int64?
        var isChunked: Bool { remaining == nil }

        init(length: Int64?, head: Bool) {
            remaining = head ? 0 : length
        }

        mutating func frame(_ data: Data) -> Data? {
            if let remaining {
                guard Int64(data.count) <= remaining else { return nil }
                self.remaining = remaining - Int64(data.count)
                return data
            }
            var chunk = Data("\(String(data.count, radix: 16))\r\n".utf8)
            chunk.append(data)
            chunk.append(contentsOf: [13, 10])
            return chunk
        }

        func finish(_ error: Error?) throws -> Data? {
            if let error { throw error }
            if let remaining {
                guard remaining == 0 else { throw URLError(.networkConnectionLost) }
                return nil
            }
            return Data("0\r\n\r\n".utf8)
        }
    }

    private final class SegmentBridge {
        private static let highWaterBytes = 256 * 1024
        private static let lowWaterBytes = 128 * 1024

        private weak var server: TidalHlsServer?
        private let connection: NWConnection
        private let key: ObjectIdentifier
        private let playlist: String
        private let segment: Int
        private let head: Bool
        private let requestedRange: String?
        private let observe: Bool

        private var task: URLSessionDataTask?
        private var status = 0
        private var body: SegmentBody?
        private var pending: [(data: Data, isBody: Bool)] = []
        private var pendingIndex = 0
        private var pendingBytes = 0
        private var sending = false
        private var suspended = false
        private var upstreamDone = false
        private var closed = false
        private var firstByteNotified = false

        init(server: TidalHlsServer, connection: NWConnection, playlist: String, segment: Int,
             head: Bool, requestedRange: String?, observe: Bool) {
            self.server = server
            self.connection = connection
            self.key = ObjectIdentifier(connection)
            self.playlist = playlist
            self.segment = segment
            self.head = head
            self.requestedRange = requestedRange
            self.observe = observe
        }

        func attach(_ task: URLSessionDataTask) {
            self.task = task
        }

        func accept(_ response: HTTPURLResponse?) -> Bool {
            let code = response?.statusCode ?? 0
            let rawRange = response?.value(forHTTPHeaderField: "Content-Range")
            let range = PlaybackContentRange(rawRange)
            let expected = response?.expectedContentLength ?? -1
            let encoding = response?.value(forHTTPHeaderField: "Content-Encoding")
            let valid = response?.url?.scheme == "https" && (code == 200 || code == 206) &&
                (encoding == nil || encoding?.lowercased() == "identity") &&
                (head || requestedRange == nil || code == 206) &&
                (code != 206 || (range.map { info in
                    (expected < 0 || expected == info.length) &&
                        (requestedRange.map(info.matches(requested:)) ?? true)
                } ?? false))
            let length = (code == 206 ? range?.length : nil) ?? (expected >= 0 ? expected : nil)
            server?.queue.async { [self] in
                guard !closed else { return }
                status = code
                guard valid else {
                    recordFailure(code: URLError.badServerResponse.rawValue)
                    return
                }
                let body = SegmentBody(length: length, head: head)
                self.body = body
                if observe { server?.playlists[playlist]?.network.replies += 1 }
                let label = code == 206 ? "206 Partial Content" : "200 OK"
                let header = server?.responseHeader(status: label, type: "audio/mp4", length: length,
                                                    range: code == 206 ? rawRange : nil, chunked: body.isChunked) ?? Data()
                push(header, isBody: false)
            }
            return valid
        }

        func enqueue(_ data: Data) {
            guard !head, !data.isEmpty else { return }
            server?.queue.async { [self] in
                guard !closed, body != nil else { return }
                guard let frame = body?.frame(data) else {
                    recordFailure(code: URLError.badServerResponse.rawValue)
                    cancel()
                    return
                }
                push(frame, isBody: true)
            }
        }

        func complete(_ error: Error?) {
            server?.queue.async { [self] in
                guard !closed else { return }
                guard let body else {
                    let errCode = (error as NSError?)?.code ?? 0
                    if errCode != NSURLErrorCancelled { recordFailure(code: errCode) }
                    if let header = server?.responseHeader(status: "502 Bad Gateway", type: "text/plain", length: 0) {
                        connection.send(content: header, completion: .contentProcessed { [weak self] _ in
                            self?.close()
                        })
                    } else {
                        close()
                    }
                    return
                }
                do {
                    if let terminal = try body.finish(error) { push(terminal, isBody: false) }
                } catch {
                    let code = (error as NSError).code
                    if code != NSURLErrorCancelled { recordFailure(code: code) }
                    close()
                    return
                }
                upstreamDone = true
                if !sending && pendingIndex >= pending.count { close() }
            }
        }

        func record(_ metrics: URLSessionTaskMetrics) {
            guard observe else { return }
            server?.queue.async { [self] in
                server?.recordMetrics(id: playlist, segment: segment, metrics: metrics)
            }
        }

        func cancel() {
            if closed { return }
            closed = true
            pending.removeAll()
            pendingIndex = 0
            pendingBytes = 0
            if suspended {
                suspended = false
                task?.resume()
            }
            task?.cancel()
            task = nil
            server?.tasks[key] = nil
            connection.cancel()
        }

        private func close() {
            if closed { return }
            closed = true
            pending.removeAll()
            pendingIndex = 0
            pendingBytes = 0
            task = nil
            server?.tasks[key] = nil
            connection.cancel()
        }

        private func recordFailure(code: Int) {
            guard observe else { return }
            server?.playlists[playlist]?.network.lastFailure = "segment=\(segment) HTTP=\(status) errorCode=\(code)"
        }

        private func push(_ data: Data, isBody: Bool) {
            pending.append((data, isBody))
            pendingBytes += data.count
            if isBody && !suspended && pendingBytes >= Self.highWaterBytes {
                suspended = true
                task?.suspend()
            }
            if !sending { pump() }
        }

        private func pump() {
            guard !closed else { return }
            if pendingIndex >= pending.count {
                pending.removeAll(keepingCapacity: true)
                pendingIndex = 0
                sending = false
                if upstreamDone { close() }
                return
            }
            sending = true
            let entry = pending[pendingIndex]
            pendingIndex += 1
            if pendingIndex > 16 && pendingIndex * 2 >= pending.count {
                pending.removeFirst(pendingIndex)
                pendingIndex = 0
            }
            connection.send(content: entry.data, completion: .contentProcessed { [weak self] error in
                guard let self, let server = self.server else { return }
                server.queue.async {
                    guard !self.closed else { return }
                    if error != nil { self.cancel(); return }
                    self.pendingBytes = max(0, self.pendingBytes - entry.data.count)
                    if entry.isBody && !self.firstByteNotified {
                        self.firstByteNotified = true
                        server.playlists[self.playlist]?.timings.forEach { $0.value?.delivered() }
                    }
                    if self.suspended && self.pendingBytes <= Self.lowWaterBytes {
                        self.suspended = false
                        self.task?.resume()
                    }
                    self.pump()
                }
            })
        }
    }

    private let queue = DispatchQueue(label: "laya.tidal-hls")
    private let lifecycleQueue = DispatchQueue(label: "laya.tidal-hls.lifecycle")
    private var listener: NWListener?
    private var port: NWEndpoint.Port?
    private var playlists: [String: Playlist] = [:]
    private var playlistOrder: [String] = []
    private var tasks: [ObjectIdentifier: SegmentBridge] = [:]
    private var sessions: [PlaybackNetworkRoute: StreamSession] = [:]
    private var shouldObserve: Bool { LayaAppIdentity.scheme == "layatest" }

    private func sessionForMedia() -> StreamSession {
        let route = PlaybackNetworkRoute.current
        if let session = sessions[route] { return session }
        let session = StreamSession()
        sessions[route] = session
        return session
    }

    func start() {
        ensureListeningAsync()
    }

    func stop() {
        lifecycleQueue.sync {
            queue.sync {
                listener?.cancel()
                listener = nil
                port = nil
            }
        }
    }

    /// Checks listener liveness off the main thread and restarts on the same port when iOS reclaimed the socket.
    func ensureListeningAsync() {
        lifecycleQueue.async { [weak self] in
            _ = self?.livePortLocked()
        }
    }

    private func startIfNeeded(preferred: NWEndpoint.Port? = nil, onReady: (() -> Void)? = nil) {
        guard listener == nil else { onReady?(); return }
        let parameters = NWParameters.tcp
        parameters.requiredLocalEndpoint = .hostPort(host: "127.0.0.1", port: preferred ?? .any)
        parameters.allowLocalEndpointReuse = true
        guard let listener = try? NWListener(using: parameters) else {
            // The old port is taken: any port will do, at the cost of URLs handed out before.
            if preferred != nil { startIfNeeded(onReady: onReady) } else { onReady?() }
            return
        }
        self.listener = listener
        var answered = false
        listener.stateUpdateHandler = { [weak self, weak listener] state in
            // A cancelled listener reports after its replacement exists; it must not clear the new one.
            guard let self, let listener, self.listener === listener else { return }
            switch state {
            case .ready:
                self.port = listener.port
                if !answered { answered = true; onReady?() }
            case .failed, .cancelled, .waiting:
                listener.cancel()
                self.port = nil
                self.listener = nil
                if preferred != nil, !answered {
                    answered = true
                    self.startIfNeeded(onReady: onReady)
                } else if !answered { answered = true; onReady?() }
            default: break
            }
        }
        listener.newConnectionHandler = { [weak self] connection in self?.accept(connection) }
        listener.start(queue: queue)
    }

    private let probeQueue = DispatchQueue(label: "laya.tidal-hls.probe")

    /// Whether something answers on [port]. iOS takes a suspended app's listening socket away without the listener
    /// ever reporting it: after hours in the background the port still read "ready" and every Tidal item failed with
    /// "could not connect" (-1004), so the queued next track fell back to YouTube with a gap.
    private func answers(on port: NWEndpoint.Port) -> Bool {
        let done = DispatchSemaphore(value: 0)
        var alive = false
        let connection = NWConnection(host: "127.0.0.1", port: port, using: .tcp)
        connection.stateUpdateHandler = { state in
            switch state {
            case .ready: alive = true; done.signal()
            case .failed, .waiting, .cancelled: done.signal()
            default: break
            }
        }
        connection.start(queue: probeQueue)
        let answered = done.wait(timeout: .now() + 0.5) == .success
        connection.stateUpdateHandler = nil
        connection.cancel()
        return answered && alive
    }

    /// The listener's port, restarted (on the same port when it is free, so URLs handed out earlier still work) when
    /// the socket has gone. Called off [queue] and [lifecycleQueue].
    private func livePort() -> NWEndpoint.Port? {
        lifecycleQueue.sync { livePortLocked() }
    }

    private func livePortLocked() -> NWEndpoint.Port? {
        if let current = queue.sync(execute: { port }), answers(on: current) { return current }
        let ready = DispatchSemaphore(value: 0)
        queue.sync {
            let previous = port
            listener?.cancel()
            listener = nil
            port = nil
            if previous != nil { nativeLog("TidalHlsServer: loopback listener was gone; restarting", warn: true) }
            startIfNeeded(preferred: previous) { ready.signal() }
        }
        _ = ready.wait(timeout: .now() + 1.5)
        return queue.sync { port }
    }

    private func playlistId(for url: URL) -> String? {
        guard url.scheme == "http", url.host == "127.0.0.1", url.lastPathComponent == "playlist.m3u8" else {
            return nil
        }
        let parts = url.pathComponents
        guard parts.count == 4, parts[1] == "tidal" else { return nil }
        return parts[2]
    }

    func register(playlist: String, segments: [String], headers: [String: String] = [:]) -> String? {
        let urls = segments.compactMap { raw -> URL? in
            guard let url = URL(string: raw), url.scheme == "https", url.host != nil,
                  url.user == nil, url.password == nil, url.fragment == nil else { return nil }
            return url
        }
        guard urls.count == segments.count, urls.count > 1 else { return nil }
        guard livePort() != nil else { return nil }
        return queue.sync {
            guard let port else { return nil }
            let id = UUID().uuidString
            let requiresByteRanges = urls.allSatisfy { $0 == urls.first }
            playlists[id] = Playlist(text: Data(playlist.utf8), segments: urls, requiresByteRanges: requiresByteRanges, headers: headers)
            playlistOrder.append(id)
            if playlistOrder.count > 64 { playlists.removeValue(forKey: playlistOrder.removeFirst()) }
            return "http://127.0.0.1:\(port.rawValue)/tidal/\(id)/playlist.m3u8"
        }
    }

    /// Re-verifies and restarts the loopback listener for a retained playlist URL, rebinding to the active port if needed.
    func reviveIfOwned(_ url: URL) -> URL? {
        guard let id = playlistId(for: url) else { return nil }
        guard queue.sync(execute: { playlists[id] != nil }) else { return nil }
        guard let activePort = livePort() else { return nil }
        return queue.sync {
            guard playlists[id] != nil else { return nil }
            return URL(string: "http://127.0.0.1:\(activePort.rawValue)/tidal/\(id)/playlist.m3u8")
        }
    }

    func revive(url: String) -> String? {
        guard let parsed = URL(string: url) else { return nil }
        return reviveIfOwned(parsed)?.absoluteString
    }

    func observeFirstByte(for url: URL, timing: PlaybackByteTiming) {
        let id = url.deletingLastPathComponent().lastPathComponent
        queue.sync {
            playlists[id]?.timings.removeAll { $0.value == nil }
            playlists[id]?.timings.append(WeakTiming(timing))
        }
    }

    func diagnostics(for url: URL) -> [String] {
        queue.sync {
            let id = url.deletingLastPathComponent().lastPathComponent
            guard let playlist = playlists[id] else { return ["tidal HLS: no retained network observations"] }
            let report = playlist.network
            let unknown = max(0, report.replies - report.proxied - report.direct)
            return [
                "tidal HLS: segments=\(playlist.segments.count - 1) requests=\(report.requests) received=\(report.replies)",
                "tidal network (URLSession): proxy=\(report.proxied) direct=\(report.direct) unclassified=\(unknown)",
                "tidal network: bytesReceived=\(report.bytes) slowestRequestMs=\(report.slowestMs)",
            ] + (report.lastFailure.map { ["tidal latest fetch failure: \($0)"] } ?? []) + report.slowFetches
        }
    }

    private func recordMetrics(id: String, segment: Int, metrics: URLSessionTaskMetrics) {
        guard let transfer = metrics.transactionMetrics.last,
              transfer.resourceFetchType == .networkLoad,
              let reply = transfer.response as? HTTPURLResponse, [200, 206].contains(reply.statusCode) else { return }
        let ms = Int(metrics.taskInterval.duration * 1000)
        let route = transfer.isProxyConnection ? "proxy" : "direct"
        if transfer.isProxyConnection { playlists[id]?.network.proxied += 1 }
        else { playlists[id]?.network.direct += 1 }
        playlists[id]?.network.bytes += transfer.countOfResponseBodyBytesReceived
        if let slowest = playlists[id]?.network.slowestMs, ms > slowest {
            playlists[id]?.network.slowestMs = ms
        }
        if ms >= 750, let count = playlists[id]?.network.slowFetches.count {
            if count >= 12 { playlists[id]?.network.slowFetches.removeFirst() }
            playlists[id]?.network.slowFetches.append(
                "tidal slow fetch: segment=\(segment) elapsedMs=\(ms) route=\(route)"
            )
        }
    }

    private func accept(_ connection: NWConnection) {
        let key = ObjectIdentifier(connection)
        connection.stateUpdateHandler = { [weak self] state in
            switch state {
            case .failed, .cancelled: self?.tasks.removeValue(forKey: key)?.cancel()
            default: break
            }
        }
        connection.start(queue: queue)
        readRequest(connection, accumulated: Data())
        queue.asyncAfter(deadline: .now() + 22) { [weak connection] in connection?.cancel() }
    }

    private func readRequest(_ connection: NWConnection, accumulated: Data) {
        connection.receive(minimumIncompleteLength: 1, maximumLength: 8192) { [weak self] data, _, complete, error in
            guard let self, error == nil, let data else { connection.cancel(); return }
            var request = accumulated
            request.append(data)
            if request.count > 8192 { self.respond(connection, status: "400 Bad Request"); return }
            if let end = request.range(of: Data("\r\n\r\n".utf8)) {
                self.handle(connection, request: String(decoding: request[..<end.lowerBound], as: UTF8.self))
            } else if complete {
                connection.cancel()
            } else {
                self.readRequest(connection, accumulated: request)
            }
        }
    }

    private func handle(_ connection: NWConnection, request: String) {
        let lines = request.components(separatedBy: "\r\n")
        let line = lines.first?.split(separator: " ") ?? []
        guard line.count == 3, line[0] == "GET" || line[0] == "HEAD" else {
            respond(connection, status: "405 Method Not Allowed")
            return
        }
        let head = line[0] == "HEAD"
        let path = line[1].split(separator: "/")
        guard path.count == 3, path[0] == "tidal", let playlist = playlists[String(path[1])] else {
            respond(connection, status: "404 Not Found")
            return
        }
        let playlistId = String(path[1])
        let file = path[2]
        if file == "playlist.m3u8" {
            respond(connection, type: "application/vnd.apple.mpegurl", body: playlist.text, head: head)
            return
        }
        guard file.hasPrefix("segment-"), file.hasSuffix(".m4s"),
              let index = Int(file.dropFirst(8).dropLast(4)), playlist.segments.indices.contains(index) else {
            respond(connection, status: "404 Not Found")
            return
        }

        var upstream = URLRequest(url: playlist.segments[index])
        upstream.httpMethod = head ? "HEAD" : "GET"
        for (name, value) in playlist.headers where name.lowercased() != "range" { upstream.setValue(value, forHTTPHeaderField: name) }
        upstream.setValue("identity", forHTTPHeaderField: "Accept-Encoding")
        let range = lines.dropFirst().first(where: { $0.lowercased().hasPrefix("range:") })?
            .dropFirst(6).trimmingCharacters(in: .whitespaces)
        if let range, range.range(of: #"^bytes=(?:[0-9]+-[0-9]*|-[0-9]+)$"#, options: .regularExpression) != nil {
            upstream.setValue(range, forHTTPHeaderField: "Range")
        } else if playlist.requiresByteRanges && !head {
            respond(connection, status: "416 Range Not Satisfiable")
            return
        }

        let session = sessionForMedia()
        let observe = shouldObserve && !head
        if observe { playlists[playlistId]?.network.requests += 1 }
        let key = ObjectIdentifier(connection)
        let bridge = SegmentBridge(
            server: self,
            connection: connection,
            playlist: playlistId,
            segment: index,
            head: head,
            requestedRange: upstream.value(forHTTPHeaderField: "Range"),
            observe: observe
        )
        tasks[key] = bridge
        _ = session.start(upstream, bridge: bridge)
        connection.receive(minimumIncompleteLength: 1, maximumLength: 1) { [weak self] _, _, _, _ in
            self?.tasks.removeValue(forKey: key)?.cancel()
            connection.cancel()
        }
    }

    private func responseHeader(status: String, type: String, length: Int64?, range: String? = nil,
                                chunked: Bool = false) -> Data {
        var fields = "HTTP/1.1 \(status)\r\nContent-Type: \(type)\r\n"
        if let length { fields += "Content-Length: \(length)\r\n" }
        else if chunked { fields += "Transfer-Encoding: chunked\r\n" }
        if let range { fields += "Content-Range: \(range)\r\n" }
        return Data((fields + "Connection: close\r\n\r\n").utf8)
    }

    private func respond(_ connection: NWConnection, status: String = "200 OK", type: String = "text/plain",
                         body: Data = Data(), head: Bool = false, length: Int64? = nil, range: String? = nil) {
        var response = responseHeader(status: status, type: type, length: length ?? Int64(body.count), range: range)
        if !head { response.append(body) }
        connection.send(content: response, completion: .contentProcessed { _ in connection.cancel() })
    }
}
