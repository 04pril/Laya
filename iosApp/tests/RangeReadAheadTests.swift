import Foundation

// swiftc iosApp/iosApp/RangeReadAhead.swift iosApp/tests/RangeReadAheadTests.swift
@main
enum RangeReadAheadTests {
    static func main() {
        var asked: [(Int64, Int64)] = []
        var pending: [Int64: (Data?) -> Void] = [:]
        var cancelled: [Int64] = []
        let ahead = RangeReadAhead(depth: 2) { start, end, done in
            asked.append((start, end)); pending[start] = done
            return { cancelled.append(start) }
        }
        func bytes(_ start: Int64, _ end: Int64) -> Data { Data(repeating: 1, count: Int(end - start + 1)) }
        func check(_ ok: Bool, _ what: String) { if !ok { print("FAIL: \(what)"); exit(1) } }

        // Reading [0, 999] of a 4000-byte file in 1000-byte ranges: the next two go out at once.
        ahead.plan(after: 999, limit: 3999, chunkBytes: 1000)
        check(asked.map { $0.0 } == [1000, 2000] && asked.map { $0.1 } == [1999, 2999], "plans the next two ranges")
        ahead.plan(after: 999, limit: 3999, chunkBytes: 1000)
        check(asked.count == 2, "does not ask twice for a range in flight")

        // Landed before it was wanted: handed over at once.
        pending[1000]!(bytes(1000, 1999))
        var got: Data?? = nil
        check(ahead.take(1000, end: 1999) { got = $0 }, "covers a fetched range")
        check(got??.count == 1000, "hands over a landed range at once")

        // Rolling the window forward must not cancel the in-flight range being consumed.
        var later: Data?? = nil
        check(ahead.take(2000, end: 2999, planNext: (3999, 1000)) { later = $0 }, "covers an in-flight range while planning ahead")
        check(later == nil, "waits for it")
        let originalPayload = Data(repeating: 7, count: 1000)
        pending[2000]!(originalPayload)
        check(later == .some(originalPayload), "hands over the original payload after the window advances")

        // A short or failed range is nil: fetched the usual way.
        ahead.plan(after: 2999, limit: 3999, chunkBytes: 1000)
        check(asked.last.map { $0.0 == 3000 && $0.1 == 3999 } == true, "the window moves on, clipped to the file")
        var failed: Data?? = .some(Data())
        _ = ahead.take(3000, end: 3999) { failed = $0 }
        pending[3000]!(Data(count: 10))
        check(failed == .some(nil), "a short range falls back")

        // Nothing covers a range it never planned, and a seek drops the old window.
        check(!ahead.take(5000, end: 5999) { _ in }, "an unplanned range is not covered")
        ahead.plan(after: 999, limit: 9999, chunkBytes: 1000)
        ahead.plan(after: 7999, limit: 9999, chunkBytes: 1000)
        check(cancelled.contains(1000) || cancelled.contains(2000), "a seek cancels the old window")
        check(ahead.count == 2, "only the new window is held")
        ahead.cancelAll()
        check(ahead.count == 0, "cancelAll empties it")

        // Multiple waiters for the same in-flight range all receive the payload.
        ahead.plan(after: 999, limit: 3999, chunkBytes: 1000)
        var firstWaiter: Data?? = nil
        var secondWaiter: Data?? = nil
        check(ahead.take(1000, end: 1999) { firstWaiter = $0 }, "first waiter attaches to in-flight range")
        check(ahead.take(1000, end: 1999) { secondWaiter = $0 }, "second waiter attaches without dropping first")
        pending[1000]!(bytes(1000, 1999))
        check(firstWaiter??.count == 1000 && secondWaiter??.count == 1000, "both waiters receive the landed bytes")

        // A late response from a cancelled fetch must not disturb a new slot for the same range.
        ahead.cancelAll()
        ahead.plan(after: 999, limit: 3999, chunkBytes: 1000)
        let staleDone = pending[1000]!
        ahead.cancelAll()
        ahead.plan(after: 999, limit: 3999, chunkBytes: 1000)
        let freshDone = pending[1000]!
        var freshWaiter: Data?? = nil
        check(ahead.take(1000, end: 1999) { freshWaiter = $0 }, "attaches to the replanned slot")
        staleDone(nil)
        check(freshWaiter == nil, "stale nil from cancelled fetch is ignored")
        staleDone(Data(repeating: 9, count: 1000))
        check(freshWaiter == nil, "stale payload from cancelled fetch is ignored")
        freshDone(Data(repeating: 7, count: 1000))
        check(freshWaiter??.first == 7 && freshWaiter??.count == 1000, "fresh fetch delivers to the new slot")

        print("PASS: read-ahead plans, hands over in order, falls back and follows a seek")
    }
}
