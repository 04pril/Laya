import Foundation

final class PlaybackByteTiming {
    private let lock = NSLock()
    private var first: Double?
    private var seekSince: Double?
    private var seekByte: (at: Double, range: Bool)?

    func delivered(range: Bool = false) {
        let now = ProcessInfo.processInfo.systemUptime
        lock.lock()
        if first == nil { first = now }
        if let since = seekSince, now >= since, seekByte == nil || (range && seekByte?.range == false) {
            seekByte = (now, range)
        }
        lock.unlock()
    }

    func beginSeek(at uptime: Double) {
        lock.lock()
        seekSince = uptime
        seekByte = nil
        lock.unlock()
    }

    var firstByte: Double? {
        lock.lock(); defer { lock.unlock() }
        return first
    }

    func endSeek() -> (at: Double, range: Bool)? {
        lock.lock(); defer { lock.unlock() }
        seekSince = nil
        return seekByte
    }
}
