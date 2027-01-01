import AVFoundation
import Foundation

@main struct PlaybackDurationTests {
    static func main() throws {
        // A healthy timeline, including normal rounding around the end, should advance by itself.
        precondition(PlaybackDuration.endpoint(native: 214.25, known: 214.25) == nil)
        precondition(PlaybackDuration.endpoint(native: 214.45, known: 214.25) == nil)
        precondition(PlaybackDuration.endpoint(native: 200, known: 214.25) == nil)
        precondition(PlaybackDuration.endpoint(native: .nan, known: 214.25) == nil)
        precondition(PlaybackDuration.endpoint(native: 428.5, known: 214.25) == 214.25)
        precondition(PlaybackDuration.endpoint(native: 428.5, known: nil) == nil)

        // An old download has no saved duration. Only use its estimated timing for the doubled case.
        precondition(PlaybackDuration.correctsDoubledTimeline(native: 428.5, file: 214.25))
        precondition(!PlaybackDuration.correctsDoubledTimeline(native: 214.25, file: 214.25))
        precondition(!PlaybackDuration.correctsDoubledTimeline(native: 360, file: 214.25))
        precondition(!PlaybackDuration.correctsDoubledTimeline(native: 428.5, file: 0))

        // Mid-track failures must recover rather than advance, even after the full file is downloaded.
        precondition(!PlaybackDuration.isFailureNearEnd(position: 35, exactDuration: 210, nativeDuration: 210, deliveredEnd: true))
        precondition(!PlaybackDuration.isFailureNearEnd(position: 35, exactDuration: nil, nativeDuration: 210, deliveredEnd: true))
        precondition(!PlaybackDuration.isFailureNearEnd(position: 35, exactDuration: nil, nativeDuration: .nan, deliveredEnd: true))
        precondition(!PlaybackDuration.isFailureNearEnd(position: 35, exactDuration: nil, nativeDuration: 0, deliveredEnd: true))
        precondition(!PlaybackDuration.isFailureNearEnd(position: 0, exactDuration: 2, nativeDuration: 2, deliveredEnd: true))
        precondition(!PlaybackDuration.isFailureNearEnd(position: 198, exactDuration: nil, nativeDuration: 200, deliveredEnd: false))
        precondition(!PlaybackDuration.isFailureNearEnd(position: 198, exactDuration: 215, nativeDuration: 200, deliveredEnd: true),
                     "A fully delivered stream's shorter native estimate must not override its exact duration")
        precondition(PlaybackDuration.isFailureNearEnd(position: 214, exactDuration: 215.7, nativeDuration: 431.5, deliveredEnd: false))
        precondition(PlaybackDuration.isFailureNearEnd(position: 208, exactDuration: 210, nativeDuration: 210, deliveredEnd: true))
        precondition(PlaybackDuration.isFailureNearEnd(position: 198, exactDuration: nil, nativeDuration: 200, deliveredEnd: true))

        let nativeEnd = PlaybackDuration.confirmedDuration(exact: nil, native: 200, isPlaylistOrLocal: true)
        precondition(nativeEnd == 200, "HLS and local files can join without a saved duration")
        precondition(PlaybackDuration.isFailureNearEnd(position: 199, exactDuration: nativeEnd,
                                                       nativeDuration: 200, deliveredEnd: false),
                     "The same native endpoint can confirm a real end reported as a failure")
        precondition(PlaybackDuration.confirmedDuration(exact: 215, native: 200, isPlaylistOrLocal: true) == 215)
        precondition(PlaybackDuration.confirmedDuration(exact: nil, native: .nan, isPlaylistOrLocal: true) == nil)
        precondition(PlaybackDuration.confirmedDuration(exact: nil, native: 200, isPlaylistOrLocal: false) == nil,
                     "A stream estimate cannot schedule an early join or confirm an undelivered end")

        func stalled(wants: Bool = true, interrupted: Bool = false, incomingPaused: Bool = true,
                     outgoingPlaying: Bool = true) -> Bool {
            DeckHandoff.incomingStalled(wantsPlayback: wants, interrupted: interrupted, incomingPaused: incomingPaused,
                                        outgoingPlaying: outgoingPlaying)
        }
        precondition(stalled(), "A deck that stalled under a playing one must be started again at the handoff")
        precondition(!stalled(incomingPaused: false), "A sounding or buffering deck is left alone")
        precondition(!stalled(wants: false), "A pause must survive the handoff")
        precondition(!stalled(interrupted: true), "An announced interruption must survive the handoff")
        precondition(!stalled(outgoingPlaying: false),
                     "An outgoing deck paused or run out may be an interruption not announced yet")

        let url = FileManager.default.temporaryDirectory.appendingPathComponent("laya-\(UUID()).m4a")
        defer { try? FileManager.default.removeItem(at: url) }
        try writeAAC(to: url)
        guard let seconds = PlaybackDuration.estimateAAC(in: url), abs(seconds - 2) < 0.1 else {
            fatalError("AudioToolbox did not read the AAC duration")
        }
        print("PASS: safe playback endpoints, stalled handoffs and independent local AAC duration")
    }

    private static func writeAAC(to url: URL) throws {
        let file = try AVAudioFile(forWriting: url, settings: [
            AVFormatIDKey: kAudioFormatMPEG4AAC,
            AVSampleRateKey: 44_100,
            AVNumberOfChannelsKey: 1,
        ])
        let buffer = AVAudioPCMBuffer(pcmFormat: file.processingFormat, frameCapacity: 88_200)!
        buffer.frameLength = buffer.frameCapacity
        buffer.floatChannelData?[0].update(repeating: 0, count: Int(buffer.frameLength))
        try file.write(from: buffer)
    }
}
