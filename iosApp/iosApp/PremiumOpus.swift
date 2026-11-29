import AVFoundation

/// Remuxes the single, unlaced Opus track served by YouTube. Other WebM variants fall back to AAC.
enum PremiumOpus {
    private struct Unsupported: Error {}
    private struct Element {
        let id: UInt64
        let payload: Range<Int>
    }

    private struct WebM {
        let bytes: [UInt8]

        func vint(at offset: inout Int, end: Int, keepMarker: Bool = false) throws -> (UInt64, Bool) {
            guard offset < end, bytes[offset] != 0 else { throw Unsupported() }
            let first = bytes[offset]
            let width = first.leadingZeroBitCount + 1
            guard width <= end - offset else { throw Unsupported() }
            let marker = UInt8(0x80 >> (width - 1))
            var value = UInt64(first & (marker - 1))
            for index in 1..<width { value = (value << 8) | UInt64(bytes[offset + index]) }
            offset += width
            let unknown = value == (UInt64(1) << (width * 7)) - 1
            return (keepMarker ? value | (UInt64(1) << (width * 7)) : value, unknown)
        }

        func elements(_ range: Range<Int>) throws -> [Element] {
            var offset = range.lowerBound
            var result: [Element] = []
            while offset < range.upperBound {
                guard result.count < 65_536 else { throw Unsupported() }
                let (id, _) = try vint(at: &offset, end: range.upperBound, keepMarker: true)
                let (size, unknown) = try vint(at: &offset, end: range.upperBound)
                let remaining = range.upperBound - offset
                guard !unknown || id == 0x18538067, unknown || size <= UInt64(remaining) else { throw Unsupported() }
                let end = unknown ? range.upperBound : offset + Int(size)
                result.append(Element(id: id, payload: offset..<end))
                offset = end
            }
            return result
        }

        func integer(_ range: Range<Int>) throws -> Int {
            guard range.count <= 4 else { throw Unsupported() }
            return bytes[range].reduce(0) { $0 << 8 | Int($1) }
        }

        func packet(_ range: Range<Int>, track: Int) throws -> Range<Int>? {
            var offset = range.lowerBound
            let (number, _) = try vint(at: &offset, end: range.upperBound)
            guard number == track else { return nil }
            guard range.upperBound - offset >= 4, bytes[offset + 2] & 0x06 == 0 else { throw Unsupported() }
            return (offset + 3)..<range.upperBound
        }

        func frames(_ packet: Range<Int>) throws -> Int {
            let toc = Int(bytes[packet.lowerBound])
            let config = toc >> 3
            let frame = config >= 16 ? 120 << (config & 3)
                : config >= 12 ? 480 << (config & 1) : [480, 960, 1920, 2880][config & 3]
            let count: Int
            switch toc & 3 {
            case 0: count = 1
            case 1, 2: count = 2
            default:
                guard packet.count > 1 else { throw Unsupported() }
                count = Int(bytes[packet.lowerBound + 1] & 63)
            }
            guard count > 0, count * frame <= 5760 else { throw Unsupported() }
            return count * frame
        }
    }

    static func remux(_ source: URL, to destination: URL) async throws {
        let size = try source.resourceValues(forKeys: [.fileSizeKey]).fileSize ?? 0
        guard (1...16 * 1024 * 1024).contains(size) else { throw Unsupported() }
        let webm = WebM(bytes: Array(try Data(contentsOf: source)))
        let root = try webm.elements(webm.bytes.indices)
        guard root.first?.id == 0x1A45DFA3,
              let segment = root.first(where: { $0.id == 0x18538067 }) else { throw Unsupported() }
        let elements = try webm.elements(segment.payload)
        guard let tracks = elements.first(where: { $0.id == 0x1654AE6B }) else { throw Unsupported() }
        let entries = try webm.elements(tracks.payload).filter { $0.id == 0xAE }
        guard entries.count == 1, let entry = entries.first else { throw Unsupported() }
        let fields = try webm.elements(entry.payload)
        guard let codec = fields.first(where: { $0.id == 0x86 }),
              webm.bytes[codec.payload].elementsEqual("A_OPUS".utf8),
              let number = fields.first(where: { $0.id == 0xD7 }),
              let head = fields.first(where: { $0.id == 0x63A2 }),
              head.payload.count == 19 else { throw Unsupported() }
        let track = try webm.integer(number.payload)
        let cookie = Data(webm.bytes[head.payload])
        guard cookie.prefix(8).elementsEqual("OpusHead".utf8), cookie[8] == 1,
              (1...2).contains(cookie[9]), cookie[18] == 0 else { throw Unsupported() }
        var packets: [Range<Int>] = []
        var discardEnd = 0
        for cluster in elements where cluster.id == 0x1F43B675 {
            for element in try webm.elements(cluster.payload) {
                if element.id == 0xA3, let packet = try webm.packet(element.payload, track: track) {
                    guard discardEnd == 0 else { throw Unsupported() }
                    packets.append(packet)
                } else if element.id == 0xA0 {
                    let group = try webm.elements(element.payload)
                    guard let block = group.first(where: { $0.id == 0xA1 }),
                          let packet = try webm.packet(block.payload, track: track) else { continue }
                    guard discardEnd == 0 else { throw Unsupported() }
                    packets.append(packet)
                    if let padding = group.first(where: { $0.id == 0x75A2 }) {
                        guard let first = webm.bytes[padding.payload].first, first < 128 else { throw Unsupported() }
                        discardEnd = Int((Double(try webm.integer(padding.payload)) * 48_000 / 1_000_000_000).rounded())
                    }
                }
            }
        }
        guard !packets.isEmpty else { throw Unsupported() }

        var asbd = AudioStreamBasicDescription()
        asbd.mSampleRate = 48_000
        asbd.mFormatID = kAudioFormatOpus
        asbd.mChannelsPerFrame = UInt32(cookie[9])
        var format: CMAudioFormatDescription?
        let formatStatus = cookie.withUnsafeBytes {
            CMAudioFormatDescriptionCreate(allocator: kCFAllocatorDefault, asbd: &asbd, layoutSize: 0,
                                           layout: nil, magicCookieSize: $0.count, magicCookie: $0.baseAddress,
                                           extensions: nil, formatDescriptionOut: &format)
        }
        guard formatStatus == noErr, let format else { throw Unsupported() }
        let writer = try AVAssetWriter(outputURL: destination, fileType: .mp4)
        let input = AVAssetWriterInput(mediaType: .audio, outputSettings: nil, sourceFormatHint: format)
        guard writer.canAdd(input) else { throw Unsupported() }
        writer.add(input)
        guard writer.startWriting() else { throw writer.error ?? Unsupported() }
        defer { if writer.status == .writing { writer.cancelWriting() } }
        writer.startSession(atSourceTime: .zero)
        let deadline = ContinuousClock.now + .seconds(3)
        var position: Int64 = 0
        for packet in packets {
            try Task.checkCancellation()
            guard ContinuousClock.now < deadline else { throw Unsupported() }
            while !input.isReadyForMoreMediaData {
                guard writer.status == .writing, ContinuousClock.now < deadline else { throw writer.error ?? Unsupported() }
                try await Task.sleep(for: .milliseconds(2))
            }
            let frames = try webm.frames(packet)
            let buffer = try sample(webm.bytes[packet], format: format, position: position, frames: frames)
            guard input.append(buffer) else { throw writer.error ?? Unsupported() }
            position += Int64(frames)
        }
        guard discardEnd < position else { throw Unsupported() }
        writer.endSession(atSourceTime: CMTime(value: position - Int64(discardEnd), timescale: 48_000))
        input.markAsFinished()
        await writer.finishWriting()
        guard writer.status == .completed else { throw writer.error ?? Unsupported() }
        let asset = AVURLAsset(url: destination)
        guard try await asset.load(.isPlayable), let audio = try await asset.loadTracks(withMediaType: .audio).first else {
            throw Unsupported()
        }
        let reader = try AVAssetReader(asset: asset)
        let output = AVAssetReaderTrackOutput(track: audio, outputSettings: [AVFormatIDKey: kAudioFormatLinearPCM])
        guard reader.canAdd(output) else { throw Unsupported() }
        reader.add(output)
        guard reader.startReading(), output.copyNextSampleBuffer() != nil else { throw reader.error ?? Unsupported() }
        reader.cancelReading()
    }

    private static func sample(_ packet: ArraySlice<UInt8>, format: CMAudioFormatDescription,
                               position: Int64, frames: Int) throws -> CMSampleBuffer {
        var block: CMBlockBuffer?
        var size = packet.count
        guard CMBlockBufferCreateWithMemoryBlock(allocator: kCFAllocatorDefault, memoryBlock: nil, blockLength: size,
            blockAllocator: kCFAllocatorDefault, customBlockSource: nil, offsetToData: 0, dataLength: size,
            flags: kCMBlockBufferAssureMemoryNowFlag, blockBufferOut: &block) == noErr, let block else { throw Unsupported() }
        let copied = packet.withUnsafeBytes {
            CMBlockBufferReplaceDataBytes(with: $0.baseAddress!, blockBuffer: block, offsetIntoDestination: 0, dataLength: $0.count)
        }
        guard copied == noErr else { throw Unsupported() }
        var timing = CMSampleTimingInfo(duration: CMTime(value: Int64(frames), timescale: 48_000),
                                       presentationTimeStamp: CMTime(value: position, timescale: 48_000),
                                       decodeTimeStamp: .invalid)
        var sample: CMSampleBuffer?
        guard CMSampleBufferCreateReady(allocator: kCFAllocatorDefault, dataBuffer: block, formatDescription: format,
            sampleCount: 1, sampleTimingEntryCount: 1, sampleTimingArray: &timing,
            sampleSizeEntryCount: 1, sampleSizeArray: &size, sampleBufferOut: &sample) == noErr, let sample else { throw Unsupported() }
        return sample
    }
}
