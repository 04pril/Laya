import Foundation

struct PlaybackContentRange {
    let start: Int64
    let end: Int64
    let total: Int64?

    init?(_ value: String?) {
        guard let value, value.lowercased().hasPrefix("bytes ") else { return nil }
        let parts = value.dropFirst(6).split(separator: "/", omittingEmptySubsequences: false)
        guard parts.count == 2 else { return nil }
        let bounds = parts[0].split(separator: "-", omittingEmptySubsequences: false)
        guard bounds.count == 2, let start = Int64(bounds[0]), let end = Int64(bounds[1]),
              start >= 0, end >= start, end < Int64.max else { return nil }
        let total = Int64(parts[1])
        guard parts[1] == "*" || (total.map { $0 > end } ?? false) else { return nil }
        self.start = start
        self.end = end
        self.total = total
    }

    var length: Int64 { end - start + 1 }

    func matches(requested value: String) -> Bool {
        guard value.hasPrefix("bytes=") else { return false }
        let bounds = value.dropFirst(6).split(separator: "-", omittingEmptySubsequences: false)
        guard bounds.count == 2 else { return false }
        if let from = Int64(bounds[0]), from == start {
            if bounds[1].isEmpty { return total.map { end == $0 - 1 } ?? true }
            guard let to = Int64(bounds[1]) else { return false }
            return end == (total.map { min(to, $0 - 1) } ?? to)
        }
        guard bounds[0].isEmpty, let suffix = Int64(bounds[1]), suffix > 0, let total else { return false }
        return end == total - 1 && start == max(0, total - suffix)
    }
}

enum PlaybackNetworkRoute: Hashable {
    case direct
    case appProxy(kind: String, policyState: Int)

    static var current: Self {
        guard YTMUWGActiveThisLaunch(), !YTMUWGCatalogOnlyThisLaunch() else { return .direct }
        let state = YTMUWGCurrentState()
        // WireGuard rebinds behind the same SOCKS listener; a failed tunnel must not select the direct pool.
        return .appProxy(kind: YTMUWGActiveKind(), policyState: state.rawValue)
    }
}

final class PlaybackHTTP: NSObject, URLSessionDataDelegate, @unchecked Sendable {
    private struct Receiver {
        let queue: DispatchQueue
        let response: (HTTPURLResponse?) -> Bool
        let data: (Data) -> Void
        let complete: (Error?) -> Void
        let metrics: ((URLSessionTaskMetrics) -> Void)?
    }

    private static let poolLock = NSLock()
    private static var pool: [PlaybackNetworkRoute: PlaybackHTTP] = [:]
    static func shared(for route: PlaybackNetworkRoute) -> PlaybackHTTP {
        poolLock.lock(); defer { poolLock.unlock() }
        if let have = pool[route] { return have }
        let created = PlaybackHTTP()
        pool[route] = created
        return created
    }

    private let lock = NSLock()
    private var receivers: [Int: Receiver] = [:]
    private var session: URLSession!

    private override init() {
        super.init()
        // Use the native configuration hooks, including their fail-closed protocol when the proxy is unavailable.
        let config = URLSessionConfiguration.default
        config.timeoutIntervalForRequest = 20
        config.httpMaximumConnectionsPerHost = 4
        session = URLSession(configuration: config, delegate: self, delegateQueue: nil)
    }

    func task(_ request: URLRequest, on queue: DispatchQueue, response: @escaping (HTTPURLResponse?) -> Bool,
              data: @escaping (Data) -> Void, complete: @escaping (Error?) -> Void,
              metrics: ((URLSessionTaskMetrics) -> Void)? = nil) -> URLSessionDataTask {
        let task = session.dataTask(with: request)
        lock.lock()
        receivers[task.taskIdentifier] = Receiver(queue: queue, response: response, data: data, complete: complete, metrics: metrics)
        lock.unlock()
        return task
    }

    private func receiver(_ task: URLSessionTask, remove: Bool = false) -> Receiver? {
        lock.lock(); defer { lock.unlock() }
        return remove ? receivers.removeValue(forKey: task.taskIdentifier) : receivers[task.taskIdentifier]
    }

    func urlSession(_ session: URLSession, dataTask: URLSessionDataTask, didReceive response: URLResponse,
                    completionHandler: @escaping (URLSession.ResponseDisposition) -> Void) {
        guard let handler = receiver(dataTask) else { return completionHandler(.cancel) }
        let accepted = handler.queue.sync { handler.response(response as? HTTPURLResponse) }
        completionHandler(accepted ? .allow : .cancel)
    }

    func urlSession(_ session: URLSession, dataTask: URLSessionDataTask, didReceive data: Data) {
        guard let handler = receiver(dataTask) else { return }
        handler.queue.sync { handler.data(data) }
    }

    func urlSession(_ session: URLSession, task: URLSessionTask, didCompleteWithError error: Error?) {
        guard let handler = receiver(task, remove: true) else { return }
        handler.queue.async { handler.complete(error) }
    }

    func urlSession(_ session: URLSession, task: URLSessionTask, didFinishCollecting metrics: URLSessionTaskMetrics) {
        guard let handler = receiver(task), let record = handler.metrics else { return }
        handler.queue.async { record(metrics) }
    }
}
