import Foundation

/// Byte ranges fetched ahead of the one being handed to AVPlayer, on a slow connection.
///
/// AVFoundation reads nearly all of a YouTube fragmented MP4 before it plays it, so a start waits for the whole file,
/// and ChunkedResourceLoader fetched it one 1 MB range at a time: on a connection giving ~200 KB/s per request a
/// 3.6 MB track took 12-30 s to start. With [depth] more ranges in flight beside the one being delivered, the file
/// arrives over several connections. Delivery stays in order; a range that fails here is simply fetched the usual way.
///
/// Confined to its owner's serial queue: every call, and every [Fetch] completion, runs there.
final class RangeReadAhead {
    /// Fetches [start, end]; calls back with the bytes or nil, and returns how to cancel it.
    typealias Fetch = (_ start: Int64, _ end: Int64, _ done: @escaping (Data?) -> Void) -> (() -> Void)

    private struct Slot {
        let id: UInt64
        let end: Int64
        var cancel: () -> Void = {}
        var data: Data?
        var waiters: [(Data?) -> Void] = []
    }

    let depth: Int
    private let fetch: Fetch
    private var slots: [Int64: Slot] = [:]
    private var nextSlotId: UInt64 = 0

    init(depth: Int, fetch: @escaping Fetch) {
        self.depth = depth
        self.fetch = fetch
    }

    /// Ranges held or in flight, for tests and logs.
    var count: Int { slots.count }

    /// Fetches up to [depth] ranges of [chunkBytes] after [after], none past [limit]. Ranges outside that window
    /// (behind the reader, or left from a position it seeked away from) are dropped unless something waits on them.
    func plan(after: Int64, limit: Int64, chunkBytes: Int64) {
        guard depth > 0, chunkBytes > 0 else { return }
        var window: [(Int64, Int64)] = []
        var offset = after + 1
        while window.count < depth, offset <= limit {
            let end = min(limit, offset + chunkBytes - 1)
            window.append((offset, end))
            offset = end + 1
        }
        let wanted = Dictionary(uniqueKeysWithValues: window)
        for (start, slot) in slots where wanted[start] != slot.end && slot.waiters.isEmpty {
            slots[start] = nil
            slot.cancel()
        }
        for (start, end) in window where slots[start] == nil {
            nextSlotId &+= 1
            let slotId = nextSlotId
            slots[start] = Slot(id: slotId, end: end)
            let cancel = fetch(start, end) { [weak self] data in
                self?.landed(start, end: end, slotId: slotId, data: data)
            }
            if slots[start]?.id == slotId {
                slots[start]?.cancel = cancel
            }
        }
    }

    /// Hands over [start, end] if it was fetched ahead: at once, or when it lands. nil means fetch it the usual way.
    /// Reserve this range before rolling the window forward, and roll it before a synchronous delivery can reenter.
    /// Returns false when no read-ahead covers that range.
    func take(_ start: Int64, end: Int64, planNext: (limit: Int64, chunkBytes: Int64)? = nil,
              _ deliver: @escaping (Data?) -> Void) -> Bool {
        var taken = false
        var ready: Data?
        if var slot = slots[start], slot.end == end {
            taken = true
            if let data = slot.data {
                slots[start] = nil
                ready = data
            } else {
                slot.waiters.append(deliver)
                slots[start] = slot
            }
        }
        if let planNext { plan(after: end, limit: planNext.limit, chunkBytes: planNext.chunkBytes) }
        if let ready { deliver(ready) }
        return taken
    }

    func cancelAll() {
        let all = Array(slots.values)
        slots.removeAll()
        for slot in all {
            slot.cancel()
            for waiter in slot.waiters {
                waiter(nil)
            }
        }
    }

    private func landed(_ start: Int64, end: Int64, slotId: UInt64, data: Data?) {
        guard var slot = slots[start], slot.id == slotId, slot.end == end else { return }
        // Only a complete range counts; a short one is fetched again the usual way.
        let complete = data.map { $0.count == Int(end - start + 1) } ?? false
        if !slot.waiters.isEmpty {
            let waiters = slot.waiters
            slots[start] = nil
            let payload = complete ? data : nil
            for waiter in waiters {
                waiter(payload)
            }
        } else if complete {
            slot.data = data
            slots[start] = slot
        } else {
            slots[start] = nil
        }
    }
}
