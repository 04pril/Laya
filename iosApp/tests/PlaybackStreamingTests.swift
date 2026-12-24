import Foundation

@main
enum PlaybackStreamingTests {
    static func main() throws {
        cacheCoalescesAndKeepsNewestBytes()
        cacheEnforcesBudgetWhenAppending()
        flacHeadRequiresRealBytes()
        try chunkedBodyEndsOnlyOnCleanEOF()
        try fixedLengthAndHeadBodiesStayUnframed()
        try loopbackReviveRebindsPortAndServesRetainedPlaylist()
        print("PASS: FLAC prefix readiness, byte-range cache, and HLS segment framing, truncation, and loopback revive")
    }

    private static func cacheCoalescesAndKeepsNewestBytes() {
        var cache = ChunkedResourceLoader.RangeMemoryCache(limitBytes: 18)
        cache.store(offset: 14, data: Data([14, 15]))
        cache.store(offset: 0, data: Data([0, 1]))
        cache.store(offset: 2, data: Data([2, 3]))
        cache.store(offset: 4, data: Data([4, 5]))
        precondition(cache.read(from: 0, maxEnd: 15) == Data([0, 1, 2, 3, 4, 5]), "Contiguous appends must preserve the full prefix")

        cache.store(offset: 4, data: Data([40, 41, 6, 7]))
        precondition(cache.read(from: 2, maxEnd: 15) == Data([2, 3, 40, 41, 6, 7]), "Overlapping writes must replace old bytes")
        precondition(cache.read(from: 8, maxEnd: 15) == nil, "A gap must not be readable before it is filled")

        cache.store(offset: 8, data: Data([8, 9, 10, 11, 12, 13]))
        precondition(cache.read(from: 0, maxEnd: 15) == Data([0, 1, 2, 3, 40, 41, 6, 7, 8, 9, 10, 11, 12, 13, 14, 15]),
                     "A write touching both sides of a gap must make the entire range readable")

        cache.store(offset: 30, data: Data([30, 31]))
        precondition(cache.read(from: 0, maxEnd: 15)?.count == 16, "Merged bytes must count only once against the budget")
        cache.store(offset: 32, data: Data([32]))
        precondition(cache.read(from: 0, maxEnd: 15) == nil, "Merged bytes must still count toward eviction")
    }

    private static func cacheEnforcesBudgetWhenAppending() {
        var cache = ChunkedResourceLoader.RangeMemoryCache(limitBytes: 8)
        cache.store(offset: 20, data: Data([20, 21]))
        cache.store(offset: 10, data: Data([10, 11]))
        cache.store(offset: 0, data: Data([0, 1]))
        cache.store(offset: 2, data: Data([2, 3]))
        precondition(cache.read(from: 10, maxEnd: 11) == Data([10, 11]), "An append that exactly fills the budget must not evict")
        precondition(cache.read(from: 20, maxEnd: 21) == Data([20, 21]), "Both separate ranges must fit at the budget")

        cache.store(offset: 4, data: Data([4, 5]))
        precondition(cache.read(from: 10, maxEnd: 11) == nil, "An append over budget must evict the least recently used range")
        precondition(cache.read(from: 20, maxEnd: 21) == Data([20, 21]), "Eviction must preserve the recently read range")
        precondition(cache.read(from: 0, maxEnd: 5) == Data([0, 1, 2, 3, 4, 5]), "Eviction must preserve the appended range")

        cache.store(offset: 6, data: Data([6, 7, 8]))
        cache.store(offset: 30, data: Data([30, 31, 32]))
        precondition(cache.read(from: 0, maxEnd: 5) == nil, "A single range cannot grow beyond the whole budget")
        precondition(cache.read(from: 6, maxEnd: 8) == Data([6, 7, 8]), "An oversized append must keep the newly arrived bytes")
        precondition(cache.read(from: 20, maxEnd: 21) == Data([20, 21]), "The discarded prefix must not still count against the budget")
        precondition(cache.read(from: 30, maxEnd: 32) == Data([30, 31, 32]), "Freed space must be reusable")
    }

    private static func flacHeadRequiresRealBytes() {
        let ready = StreamCache.Entry.hasFlacHead
        precondition(!ready(524_287, 6_000_000, false), "A long FLAC must wait for the whole 512 KiB prefix")
        precondition(ready(524_288, nil, false), "The full prefix is sufficient before EOF even without Content-Length")
        precondition(!ready(0, 230_000, false) && !ready(229_999, 230_000, false),
                     "Headers, a terminal wake, or a partial short file cannot stand in for the bytes")
        precondition(ready(230_000, 230_000, false), "A short FLAC can start as soon as all its bytes are written")
        precondition(ready(230_000, nil, true), "Clean EOF confirms a short response without a stated length")
        precondition(!ready(0, nil, true), "An empty completed response cannot start a decoder")
    }

    private static func chunkedBodyEndsOnlyOnCleanEOF() throws {
        var body = TidalHlsServer.SegmentBody(length: nil, head: false)
        precondition(body.isChunked, "A GET without a length must use chunked encoding")
        let first = body.frame(Data("0123456789".utf8))
        let second = body.frame(Data([0x00, 0xff]))
        precondition(first == Data("a\r\n0123456789\r\n".utf8) && second == Data([0x32, 13, 10, 0x00, 0xff, 13, 10]),
                     "Each chunk needs a hexadecimal length and CRLF delimiters around the unchanged body bytes")
        let terminal = try body.finish(nil)
        precondition(terminal == Data("0\r\n\r\n".utf8), "Clean upstream EOF must send the terminal chunk")

        for code: URLError.Code in [.networkConnectionLost, .cancelled] {
            do {
                _ = try body.finish(URLError(code))
                preconditionFailure("A dropped or cancelled upstream must not produce a terminal chunk")
            } catch let error as URLError {
                precondition(error.code == code, "The upstream failure must propagate")
            }
        }
    }

    private static func fixedLengthAndHeadBodiesStayUnframed() throws {
        var body = TidalHlsServer.SegmentBody(length: 3, head: false)
        precondition(!body.isChunked)
        precondition(body.frame(Data([1, 2])) == Data([1, 2]), "A known-length segment must send raw bytes")
        do {
            _ = try body.finish(nil)
            preconditionFailure("A short fixed-length body must fail even on a clean upstream EOF")
        } catch let error as URLError {
            precondition(error.code == .networkConnectionLost)
        }
        precondition(body.frame(Data([3])) == Data([3]))
        let fixedEnd = try body.finish(nil)
        precondition(fixedEnd == nil, "A complete fixed-length segment needs no terminal chunk")

        let head = TidalHlsServer.SegmentBody(length: nil, head: true)
        let headEnd = try head.finish(nil)
        precondition(!head.isChunked && headEnd == nil, "A HEAD response must not send a chunked body")
    }

    private static func loopbackReviveRebindsPortAndServesRetainedPlaylist() throws {
        let server = TidalHlsServer()
        defer { server.stop() }
        let playlist = "#EXTM3U\n#EXT-X-VERSION:7\n"
        guard let registered = server.register(
            playlist: playlist,
            segments: ["https://example.com/init.m4s", "https://example.com/seg-1.m4s"]
        ) else {
            preconditionFailure("TidalHlsServer.register must bind a loopback playlist URL")
        }
        guard let parsed = URL(string: registered), let id = parsed.pathComponents.dropFirst(2).first else {
            preconditionFailure("Registered URL must follow /tidal/<id>/playlist.m3u8")
        }

        // Rebinding a stale port for a retained playlist must return the active port.
        let stalePortUrl = "http://127.0.0.1:1/tidal/\(id)/playlist.m3u8"
        precondition(server.revive(url: stalePortUrl) == registered,
                     "revive(url:) must rebind a stale port to the live loopback port")
        precondition(server.revive(url: "http://127.0.0.1:1/tidal/nonexistent/playlist.m3u8") == nil,
                     "revive(url:) must reject unknown playlist IDs")
        precondition(server.revive(url: "https://example.com/tidal/\(id)/playlist.m3u8") == nil,
                     "revive(url:) must reject non-loopback URLs")

        // After the listener is stopped, revive(url:) must restart it and keep serving the retained playlist.
        server.stop()
        guard let revived = server.revive(url: stalePortUrl), let revivedUrl = URL(string: revived) else {
            preconditionFailure("revive(url:) must restart a stopped listener for a retained playlist")
        }

        let done = DispatchSemaphore(value: 0)
        var fetchedStatus = 0
        var fetchedBody: Data?
        let session = URLSession(configuration: .ephemeral)
        session.dataTask(with: revivedUrl) { data, response, _ in
            fetchedStatus = (response as? HTTPURLResponse)?.statusCode ?? 0
            fetchedBody = data
            done.signal()
        }.resume()
        precondition(done.wait(timeout: .now() + 3) == .success, "Loopback playlist fetch must complete promptly")
        precondition(fetchedStatus == 200 && fetchedBody == Data(playlist.utf8),
                     "Revived loopback URL must serve the retained HLS playlist after listener restart")
    }
}

// The standalone test does not link the app's logging and proxy frameworks.
func nativeLog(_ message: String, warn: Bool = false) {}
func YTMUWGActiveThisLaunch() -> Bool { false }
func YTMUWGCatalogOnlyThisLaunch() -> Bool { false }
func YTMUWGCurrentState() -> (rawValue: Int, unused: Void) { (0, ()) }
func YTMUWGActiveKind() -> String { "" }
