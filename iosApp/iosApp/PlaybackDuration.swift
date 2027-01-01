import AudioToolbox
import Foundation

enum PlaybackDuration {
    /// Cap AVFoundation's playback range only when its timeline materially exceeds the media length.
    static func endpoint(native: Double, known: Double?) -> Double? {
        guard let known, known.isFinite, known > 0, native.isFinite,
              native - known > max(0.5, known * 0.01) else { return nil }
        return known
    }

    /// An estimate from an older download is used only when it identifies the known doubled AAC timeline.
    static func correctsDoubledTimeline(native: Double, file: Double) -> Bool {
        native.isFinite && file.isFinite && file > 0 && abs(native - file * 2) < max(0.25, file * 0.02)
    }

    static func confirmedDuration(exact: Double?, native: Double, isPlaylistOrLocal: Bool) -> Double? {
        if let exact, exact.isFinite, exact > 0 { return exact }
        if isPlaylistOrLocal, native.isFinite, native > 0 { return native }
        return nil
    }

    /// Whether a playback failure at `position` is close enough to a confirmed track length to treat as track end.
    /// Delivering the last byte alone does not confirm playback has reached the end.
    static func isFailureNearEnd(
        position: Double,
        exactDuration: Double?,
        nativeDuration: Double,
        deliveredEnd: Bool,
        margin: Double = 3
    ) -> Bool {
        guard position.isFinite, position > 0 else { return false }
        if let exact = exactDuration, exact.isFinite, exact > 0 {
            return position >= exact - margin
        }
        guard deliveredEnd, nativeDuration.isFinite, nativeDuration > 0 else { return false }
        return position >= nativeDuration - margin
    }

    /// AudioToolbox reads the AAC packet timing independently of AVPlayer's fragmented MP4 timeline.
    /// AudioFileOpenURL can read on-disk metadata, so callers run it off the main thread.
    static func estimateAAC(in url: URL) -> Double? {
        var file: AudioFileID?
        guard AudioFileOpenURL(url as CFURL, .readPermission, 0, &file) == noErr, let file else { return nil }
        defer { AudioFileClose(file) }

        var format = AudioStreamBasicDescription()
        var size = UInt32(MemoryLayout.size(ofValue: format))
        guard AudioFileGetProperty(file, kAudioFilePropertyDataFormat, &size, &format) == noErr,
              [kAudioFormatMPEG4AAC, kAudioFormatMPEG4AAC_HE, kAudioFormatMPEG4AAC_HE_V2].contains(format.mFormatID)
        else { return nil }

        var duration = 0.0
        size = UInt32(MemoryLayout.size(ofValue: duration))
        guard AudioFileGetProperty(file, kAudioFilePropertyEstimatedDuration, &size, &duration) == noErr,
              duration.isFinite, duration > 0 else { return nil }
        return duration
    }
}

enum DeckHandoff {
    /// Whether the deck a track arrives on stopped without anyone pausing it: a stall after its host-time start can
    /// leave it at rate 0. iOS pauses both decks before it announces an interruption, so only an outgoing deck still
    /// playing shows that the silence is not meant.
    static func incomingStalled(
        wantsPlayback: Bool,
        interrupted: Bool,
        incomingPaused: Bool,
        outgoingPlaying: Bool
    ) -> Bool {
        wantsPlayback && !interrupted && incomingPaused && outgoingPlaying
    }
}
