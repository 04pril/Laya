import CryptoKit
import Foundation

/// Android's AudioCache for hosts that are not googlevideo: one file per URL in Caches/, filled by ONE sequential
/// GET (`Range: bytes=0-`, resumed from the last byte on a drop, 429 backed off), shared by every reader of that URL:
/// the AVPlayer item's ChunkedResourceLoader, the PcmReader behind Automix / karaoke / version alignment, and seeks.
/// Addon CDNs (Cloudflare on tracks.monochrome.st) answer HTTP 429 to anything more.
final class StreamCache {
    static let shared = StreamCache()
    /// The Song cache limit setting (AppSettings.audioCacheLimitBytes), pushed by Kotlin; its default until then.
    private var capBytes: Int64 = 512 << 20

    /// All download state lives on this queue; readers on other threads go through the entry's lock.
    fileprivate let queue = DispatchQueue(label: "laya.stream-cache")
    private let dir: URL
    private var entries: [String: Entry] = [:]
    private let lock = NSLock()
    private var cooldowns: [String: DispatchTime] = [:]
    private let cooldownLock = NSLock()

    private init() {
        dir = FileManager.default.urls(for: .cachesDirectory, in: .userDomainMask)[0].appendingPathComponent("laya-stream")
        try? FileManager.default.createDirectory(at: dir, withIntermediateDirectories: true)
    }

    /// The entry for [url], with a reference held until `release()`. The download runs while any reference is held.
    func acquire(_ url: URL, headers: [String: String]) -> Entry {
        lock.lock()
        let key = url.absoluteString
        let entry: Entry
        if let have = entries[key] { entry = have } else {
            evict()
            let name = Self.name(key)
            entry = Entry(cache: self, url: url, headers: headers, path: path(key), id: String(name.prefix(6)))
            entries[key] = entry
        }
        entry.retain()
        lock.unlock()
        return entry
    }

    private static func name(_ key: String) -> String {
        SHA256.hash(data: Data(key.utf8)).prefix(12).map { String(format: "%02x", $0) }.joined()
    }
    private func path(_ key: String) -> URL { dir.appendingPathComponent(Self.name(key) + ".bin") }

    private func discardIdleEntry(_ entry: Entry, for url: URL) {
        lock.lock(); defer { lock.unlock() }
        let key = url.absoluteString
        if entries[key] === entry, !entry.inUse { entries[key] = nil }
    }

    private func cooldown(for host: String?) -> DispatchTime? {
        guard let host else { return nil }
        cooldownLock.lock(); defer { cooldownLock.unlock() }
        cooldowns = cooldowns.filter { $0.value > .now() }
        return cooldowns[host]
    }

    private func throttle(_ host: String?, until deadline: DispatchTime) {
        guard let host else { return }
        cooldownLock.lock(); defer { cooldownLock.unlock() }
        cooldowns[host] = max(cooldowns[host] ?? deadline, deadline)
    }

    /// Applies a new limit at once, trimming the folder down to it.
    func setCap(_ bytes: Int64) {
        lock.lock(); capBytes = bytes; evict(); lock.unlock()
    }

    /// Everything nobody is reading; the playing track's file stays.
    func clear() {
        lock.lock(); defer { lock.unlock() }
        let inUse = Set(entries.values.filter { $0.inUse }.map { $0.path })
        let files = (try? FileManager.default.contentsOfDirectory(at: dir, includingPropertiesForKeys: nil)) ?? []
        for file in files where !inUse.contains(file) { try? FileManager.default.removeItem(at: file) }
        entries = entries.filter { inUse.contains($0.value.path) }
    }

    /// Once a download is whole: evict() runs before a fetch starts, so without this the folder overshoots by every file in flight.
    fileprivate func trim() { lock.lock(); evict(); lock.unlock() }

    /// Whether [url] is a FLAC this run has already fetched to its end.
    func isCompleteFlac(_ url: URL) -> Bool {
        lock.lock()
        let entry = entries[url.absoluteString]
        lock.unlock()
        guard let entry, entry.state.complete else { return false }
        return entry.flacInfo != nil
    }

    func hasCompleteStream(_ url: URL) -> Bool {
        lock.lock(); defer { lock.unlock() }
        return entries[url.absoluteString]?.state.complete == true
    }

    /// Every cached file no reader holds: Settings' Clear cache and its automatic clearing (#27). The one playing,
    /// and anything else being read, is kept and goes on downloading.
    func clearIdle() {
        lock.lock(); defer { lock.unlock() }
        let inUse = Set(entries.values.filter { $0.inUse }.map { $0.path })
        let files = (try? FileManager.default.contentsOfDirectory(at: dir, includingPropertiesForKeys: nil)) ?? []
        for file in files where file.pathExtension == "bin" && !inUse.contains(file) {
            try? FileManager.default.removeItem(at: file)
            try? FileManager.default.removeItem(at: Entry.lengthRecord(for: file))
        }
        entries = entries.filter { inUse.contains($0.value.path) }
    }

    /// Oldest files out until the folder fits the cap; files a reader holds are kept. Called with `lock` held.
    private func evict() {
        let keys: [URLResourceKey] = [.fileSizeKey, .contentModificationDateKey]
        // The cached files only: a length record (.len) is tiny and goes with its file below.
        let files = ((try? FileManager.default.contentsOfDirectory(at: dir, includingPropertiesForKeys: keys)) ?? [])
            .filter { $0.pathExtension == "bin" }
        var info = files.map { f -> (url: URL, size: Int64, date: Date) in
            let v = try? f.resourceValues(forKeys: Set(keys))
            return (f, Int64(v?.fileSize ?? 0), v?.contentModificationDate ?? .distantPast)
        }.sorted { $0.date < $1.date }
        var total = info.reduce(0) { $0 + $1.size }
        let inUse = Set(entries.values.filter { $0.inUse }.map { $0.path })
        while total > capBytes, !info.isEmpty {
            let old = info.removeFirst()
            if inUse.contains(old.url) { continue }
            try? FileManager.default.removeItem(at: old.url)
            try? FileManager.default.removeItem(at: Entry.lengthRecord(for: old.url))
            entries = entries.filter { $0.value.path != old.url }
            total -= old.size
        }
    }

    final class Entry: NSObject, URLSessionDataDelegate {
        static let flacHeadBytes: Int64 = 512 * 1024

        static func hasFlacHead(written: Int64, length: Int64?, complete: Bool) -> Bool {
            written > 0 && (complete || written >= min(flacHeadBytes, length ?? flacHeadBytes))
        }

        fileprivate let path: URL
        private unowned let cache: StreamCache
        private let url: URL
        private let host: String?
        private let headers: [String: String]
        private let id: String
        private let lock = NSLock()
        // Guarded by `lock`: read by any thread, written on the cache queue.
        private var _written: Int64 = 0
        private var _length: Int64?
        private var _acceptsRanges = false
        private var _receivedHeaders = false
        private var _status = 0 // a refusal the retries gave up on
        private var _complete = false
        private var fileFailed = false
        private var refs = 0
        private enum Readiness { case bytes(Int64), length, headers, flacHead(DispatchTime) }
        private var waiters: [Int: (need: Readiness, queue: DispatchQueue, block: () -> Void)] = [:]
        private var nextToken = 0
        /// Opened on demand and closed once nobody holds the entry, so idle entries don't pin descriptors. Guarded by `lock`.
        private var rfd: Int32 = -1
        // Cache queue only.
        private var session: URLSession?
        private var task: URLSessionDataTask?
        private var lengthCheck: UUID?
        private var retryPending = false
        /// Opened when a download starts, closed when it ends or the entry goes idle.
        private var wfd: Int32 = -1
        private var skip: Int64 = 0
        private var requestedOffset: Int64 = 0
        private var responseEnd: Int64?
        private var partialResponse = false
        private var attempt = 0
        private var progressed = false
        private var connections = 0
        private static let retryDelays: [Double] = [0.5, 1, 2, 4]
        /// Under this much on disk, a failure is still the track failing to start (see retry).
        private static let startBytes: Int64 = 256 * 1024
        private static let startRetries = 2
        private static let throttleDelays: [Double] = [1, 2, 4, 8, 16]

        fileprivate init(cache: StreamCache, url: URL, headers: [String: String], path: URL, id: String) {
            self.cache = cache; self.url = url; host = url.host?.lowercased()
            self.headers = headers; self.path = path; self.id = id
            super.init()
            if !FileManager.default.fileExists(atPath: path.path) {
                FileManager.default.createFile(atPath: path.path, contents: nil)
            } // else keeps what a previous run left
            var st = stat()
            if stat(path.path, &st) == 0 { _written = Int64(st.st_size) }
            // A file an earlier run fetched to its end starts complete: asking the host for what follows it gets a 416,
            // and Akamai (Qobuz) sends that without the "bytes */total" that would prove the file whole, so a 250 MB
            // track already on disk failed in a tenth of a second on every play.
            let record = Self.lengthRecord(for: path)
            if let text = try? String(contentsOf: record, encoding: .utf8), let length = Int64(text), length > 0 {
                if length == _written { _length = length; _complete = true } else { try? FileManager.default.removeItem(at: record) }
            }
        }

        /// Beside the cached file: its full length, written once the download reached the end.
        fileprivate static func lengthRecord(for path: URL) -> URL { path.deletingPathExtension().appendingPathExtension("len") }

        deinit { if wfd >= 0 { close(wfd) }; if rfd >= 0 { close(rfd) } }

        var inUse: Bool { lock.lock(); defer { lock.unlock() }; return refs > 0 }
        var cooldownDeadline: DispatchTime? { cache.cooldown(for: host) }
        var state: (written: Int64, length: Int64?, complete: Bool, status: Int, acceptsRanges: Bool, receivedHeaders: Bool) {
            lock.lock(); defer { lock.unlock() }
            return (_written, _length, _complete, _status, _acceptsRanges, _receivedHeaders)
        }
        /// FLAC's STREAMINFO, once the first 26 bytes are on disk.
        var flacInfo: ChunkedResourceLoader.FlacInfo? { ChunkedResourceLoader.parseFlac(read(at: 0, count: 26)) }

        /// Up to [count] bytes at [offset] that are on disk now (fewer, or none, when the download has not got there).
        func read(at offset: Int64, count: Int) -> Data {
            lock.lock(); defer { lock.unlock() }
            let n = Int(max(0, min(Int64(count), _written - offset)))
            guard n > 0 else { return Data() }
            if rfd < 0 { rfd = open(path.path, O_RDONLY) }
            guard rfd >= 0 else {
                failReadingFile()
                return Data()
            }
            var data = Data(count: n)
            let fd = rfd
            let got = data.withUnsafeMutableBytes { pread(fd, $0.baseAddress, n, off_t(offset)) }
            guard got == n else {
                failReadingFile()
                return Data()
            }
            // A peek at an idle entry (isCompleteFlac) leaves nothing open behind it.
            if refs <= 0 { close(rfd); rfd = -1 }
            return data
        }

        /// Called with the entry lock held, so a reader sees failure before it can wait on the same bytes again.
        private func failReadingFile() {
            markFileFailed(NSURLErrorCannotOpenFile)
            cache.queue.async { self.fail(NSURLErrorCannotOpenFile) }
        }

        private func markFileFailed(_ status: Int) {
            fileFailed = true
            _status = status
            _written = 0
            _complete = false
            if rfd >= 0 { close(rfd); rfd = -1 }
        }

        /// Waits for the byte count, or for the content length when `need` is nil. A terminal result wakes either.
        func wait(for need: Int64?, headers: Bool = false, on queue: DispatchQueue, _ block: @escaping () -> Void) -> Int {
            wait(for: headers ? .headers : (need.map(Readiness.bytes) ?? .length), on: queue, block)
        }

        func waitForFlacHead(until deadline: DispatchTime, on queue: DispatchQueue, _ block: @escaping () -> Void) -> Int {
            wait(for: .flacHead(deadline), on: queue, block)
        }

        private func wait(for need: Readiness, on queue: DispatchQueue, _ block: @escaping () -> Void) -> Int {
            lock.lock()
            nextToken += 1
            let token = nextToken
            if canWake(need) {
                lock.unlock()
                queue.async(execute: block)
            } else {
                waiters[token] = (need, queue, block)
                lock.unlock()
            }
            return token
        }

        func cancelWait(_ token: Int) { lock.lock(); waiters[token] = nil; lock.unlock() }

        /// Called with the entry lock held.
        private func canWake(_ need: Readiness) -> Bool {
            if _complete || _status != 0 { return true }
            switch need {
            case let .bytes(count): return _written >= count
            case .length: return _length != nil
            case .headers: return _receivedHeaders
            case let .flacHead(deadline):
                return Self.hasFlacHead(written: _written, length: _length, complete: _complete) ||
                    (cooldownDeadline.map { $0 >= deadline } ?? false)
            }
        }

        fileprivate func retain() {
            lock.lock()
            refs += 1
            // A new reader gets a fresh try: an earlier give-up (a dropped network, an expired link) must not fail this
            // URL for the rest of the run. Cleared here, under the lock, before the caller's first look at `state`.
            let retry = _status != 0 && !_complete && !fileFailed
            if retry { _status = 0 }
            lock.unlock()
            try? FileManager.default.setAttributes([.modificationDate: Date()], ofItemAtPath: path.path)
            cache.queue.async {
                if retry { self.attempt = 0 }
                self.startIfNeeded()
            }
        }

        func release() {
            lock.lock(); refs -= 1; let idle = refs <= 0; lock.unlock()
            // Nobody reads: stop downloading and let go of the file (it stays; the next reader resumes from its end).
            guard idle else { return }
            cache.queue.async {
                self.lock.lock()
                let stillIdle = self.refs <= 0
                let failed = self.fileFailed
                if stillIdle, self.rfd >= 0 { close(self.rfd); self.rfd = -1 }
                self.lock.unlock()
                guard stillIdle else { return } // re-acquired meanwhile
                self.closeDownload(cancel: true)
                if failed { self.cache.discardIdleEntry(self, for: self.url) }
            }
        }

        private func wake() {
            lock.lock()
            let due = waiters.filter { canWake($0.value.need) }
            due.keys.forEach { waiters[$0] = nil }
            lock.unlock()
            due.values.forEach { $0.queue.async(execute: $0.block) }
        }

        // MARK: download (cache queue)

        private func startIfNeeded() {
            let s = state
            lock.lock(); let held = refs > 0; lock.unlock()
            guard held, task == nil, !retryPending, !s.complete, s.status == 0 else { return }
            if let deadline = cache.cooldown(for: host) { return deferStart(until: deadline) }
            if let length = s.length, s.written >= length { return finish() }
            if wfd < 0 {
                let flags = O_WRONLY | O_APPEND | (s.written == 0 ? O_CREAT : 0)
                wfd = open(path.path, flags, 0o644)
            }
            guard wfd >= 0 else { return fail(NSURLErrorCannotWriteToFile, disk: true) }
            if session == nil {
                let config = URLSessionConfiguration.default
                config.timeoutIntervalForRequest = 20
                config.httpMaximumConnectionsPerHost = 1
                let ops = OperationQueue()
                ops.underlyingQueue = cache.queue
                ops.maxConcurrentOperationCount = 1
                session = URLSession(configuration: config, delegate: self, delegateQueue: ops)
            }
            var request = URLRequest(url: url)
            // A one-byte cache repeatedly failed to resume in a Qobuz report. Fetch from zero and skip the cached byte.
            requestedOffset = s.written == 1 ? 0 : s.written
            for (name, value) in headers { request.setValue(value, forHTTPHeaderField: name) }
            request.setValue("identity", forHTTPHeaderField: "Accept-Encoding")
            request.setValue("bytes=\(requestedOffset)-", forHTTPHeaderField: "Range")
            connections += 1
            progressed = false
            skip = 0
            responseEnd = nil
            partialResponse = false
            nativeLog("StreamCache[\(id)]: connection #\(connections) \(url.host ?? "?") bytes=\(requestedOffset)- (attempt \(attempt))")
            task = session?.dataTask(with: request)
            task?.resume()
        }

        private func finish() {
            lock.lock()
            guard !fileFailed else { lock.unlock(); return }
            _complete = true; let length = _length ?? _written
            lock.unlock()
            try? Data(String(length).utf8).write(to: Self.lengthRecord(for: path), options: .atomic)
            nativeLog("StreamCache[\(id)]: complete, \(state.written) bytes in \(connections) connection(s)")
            closeDownload(cancel: false)
            wake()
            cache.trim()
        }

        private func fail(_ status: Int, disk: Bool = false) {
            nativeLog("StreamCache[\(id)]: giving up, \(status > 0 ? "HTTP" : "transport code") \(status)", warn: true)
            lock.lock()
            if !fileFailed {
                if disk { markFileFailed(status) } else { _status = status }
            }
            let failed = fileFailed
            lock.unlock()
            closeDownload(cancel: true)
            if failed { cache.discardIdleEntry(self, for: url) }
            wake()
        }

        private func closeDownload(cancel: Bool) {
            lengthCheck = nil
            task = nil
            if cancel { session?.invalidateAndCancel() } else { session?.finishTasksAndInvalidate() }
            session = nil
            if wfd >= 0 { close(wfd); wfd = -1 }
        }

        /// A headerless 416 cannot distinguish a whole old cache file from a refused resume.
        private func checkLengthAfter416(written: Int64) {
            guard let session else { return fail(416) }
            let check = UUID()
            lengthCheck = check
            var request = URLRequest(url: url)
            request.httpMethod = "HEAD"
            for (name, value) in headers where name.lowercased() != "range" {
                request.setValue(value, forHTTPHeaderField: name)
            }
            request.setValue("identity", forHTTPHeaderField: "Accept-Encoding")
            task = session.dataTask(with: request) { [weak self] _, response, error in
                guard let self else { return }
                self.cache.queue.async {
                    guard self.lengthCheck == check else { return }
                    self.lengthCheck = nil
                    guard error == nil, let http = response as? HTTPURLResponse,
                          http.statusCode == 200, http.expectedContentLength == written else { return self.fail(416) }
                    self.lock.lock(); self._length = written; self.lock.unlock()
                    self.finish()
                }
            }
            task?.resume()
        }

        /// Asks again from the last byte. Attempts count only failures without progress; 429 waits at least as long as Retry-After.
        private func retry(status: Int, retryAfter: Double = 0, error: NSError? = nil) {
            task = nil
            let delays = status == 429 ? Self.throttleDelays : Self.retryDelays
            if progressed { attempt = 0 }
            let reason = error.map { "\($0.domain) \($0.code)" } ?? (status == 0 ? "incomplete response" : "HTTP \(status)")
            // Still at the start (next to nothing on disk): someone is waiting on silence, and the source behind this
            // stream gets its turn only once this gives up. A Qobuz file that sent 1 byte and dropped took five tries,
            // 18 s, before falling back. Two retries there; the full ladder mid-track, and always for 429 (throttling).
            let atStart = state.written < Self.startBytes && status != 429
            let allowed = atStart ? min(Self.startRetries, delays.count) : delays.count
            let delay = max(delays[min(attempt, allowed - 1)], retryAfter)
            let deadline = DispatchTime.now() + delay
            if status == 429 {
                cache.throttle(host, until: deadline)
                wake()
            }
            guard attempt < allowed else {
                nativeLog("StreamCache[\(id)]: last failure: \(reason)", warn: true)
                let transportCode = error.flatMap { $0.domain == NSURLErrorDomain ? $0.code : nil }
                return fail(status == 0 ? (transportCode ?? NSURLErrorNetworkConnectionLost) : status)
            }
            attempt += 1
            nativeLog("StreamCache[\(id)]: broke at \(state.written) (\(reason)), resuming in \(delay)s", warn: true)
            deferStart(until: deadline)
        }

        private func deferStart(until deadline: DispatchTime) {
            retryPending = true
            cache.queue.asyncAfter(deadline: deadline) { [weak self] in
                guard let self else { return }
                self.retryPending = false
                self.startIfNeeded()
            }
        }

        private static func retryAfter(_ value: String?) -> Double {
            guard let value else { return 0 }
            if let seconds = Double(value), seconds.isFinite { return max(0, seconds) }
            let formatter = DateFormatter()
            formatter.locale = Locale(identifier: "en_US_POSIX")
            formatter.dateFormat = "EEE, dd MMM yyyy HH:mm:ss zzz"
            return max(0, formatter.date(from: value)?.timeIntervalSinceNow ?? 0)
        }

        func urlSession(_ session: URLSession, dataTask: URLSessionDataTask, didReceive response: URLResponse,
                        completionHandler: @escaping (URLSession.ResponseDisposition) -> Void) {
            guard dataTask === task else { return completionHandler(.cancel) }
            let http = response as? HTTPURLResponse
            let status = http?.statusCode ?? 0
            let written = state.written
            if status == 416, written > 0, requestedOffset == written { // already have it all (a finished file from an earlier run)
                completionHandler(.cancel)
                guard let total = Self.total(http?.value(forHTTPHeaderField: "Content-Range")) ?? state.length else {
                    return checkLengthAfter416(written: written)
                }
                guard total == written else { return fail(status) }
                lock.lock(); _length = total; lock.unlock()
                return finish()
            }
            guard status == 200 || status == 206 else {
                completionHandler(.cancel)
                if status == 429 || status >= 500 || status == 0 {
                    return retry(status: status, retryAfter: Self.retryAfter(http?.value(forHTTPHeaderField: "Retry-After")))
                }
                return fail(status)
            }
            let range = PlaybackContentRange(http?.value(forHTTPHeaderField: "Content-Range"))
            let encoding = http?.value(forHTTPHeaderField: "Content-Encoding")?.lowercased()
            let length = status == 206 ? range?.total : (response.expectedContentLength > 0 ? response.expectedContentLength : nil)
            if (status == 206 && range?.start != requestedOffset) || (encoding != nil && encoding != "identity") ||
                length.map({ $0 < written || (written > 0 && state.length != nil && state.length != $0) }) == true {
                completionHandler(.cancel)
                return fail(NSURLErrorBadServerResponse)
            }
            skip = status == 200 ? written : written - requestedOffset
            partialResponse = status == 206
            responseEnd = status == 206 ? range.map { $0.end + 1 } : length
            lock.lock()
            _acceptsRanges = status == 206 || http?.value(forHTTPHeaderField: "Accept-Ranges")?.lowercased() == "bytes"
            _receivedHeaders = true
            if let length { _length = length }
            lock.unlock()
            wake() // readers waiting only for the length
            completionHandler(.allow)
        }

        func urlSession(_ session: URLSession, dataTask: URLSessionDataTask, didReceive data: Data) {
            guard dataTask === task else { return }
            var chunk = data
            if skip > 0 {
                let drop = Int(min(skip, Int64(chunk.count)))
                chunk = chunk.subdata(in: drop..<chunk.count)
                skip -= Int64(drop)
            }
            if chunk.isEmpty { return }
            if let end = responseEnd, Int64(chunk.count) > end - state.written {
                return fail(NSURLErrorBadServerResponse)
            }
            let count = chunk.withUnsafeBytes { write(wfd, $0.baseAddress, chunk.count) }
            if count > 0 {
                lock.lock()
                if !fileFailed { _written += Int64(count) }
                lock.unlock()
            }
            guard count == chunk.count else { return fail(NSURLErrorCannotWriteToFile, disk: true) }
            progressed = true
            if state.written >> 22 != (state.written - Int64(chunk.count)) >> 22 { print("StreamCache[\(id)]: \(state.written >> 20) MB of \(state.length.map { String($0 >> 20) } ?? "?")") }
            wake()
        }

        func urlSession(_ session: URLSession, task finished: URLSessionTask, didCompleteWithError error: Error?) {
            guard finished === task else { return }
            let s = state
            if let error, (error as NSError).code == NSURLErrorCancelled { return fail(NSURLErrorCancelled) }
            if error == nil, skip == 0, (responseEnd == nil || s.written == responseEnd),
               s.length.map({ s.written == $0 }) ?? !partialResponse {
                lock.lock(); _length = _length ?? _written; lock.unlock()
                return finish()
            }
            retry(status: 0, error: error as NSError?)
        }

        /// "bytes 0-1023/4567890" or "bytes */4567890" -> 4567890
        private static func total(_ range: String?) -> Int64? {
            guard let range, let slash = range.lastIndex(of: "/") else { return nil }
            return Int64(range[range.index(after: slash)...])
        }
    }
}
