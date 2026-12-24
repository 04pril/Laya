import Foundation

@main
struct PlaybackControlIntentTests {
    @MainActor
    static func main() async throws {
        if #available(iOS 18.0, *) {
            let previous = LayaWidgetCommands.handler
            defer { LayaWidgetCommands.handler = previous }
            var commands: [String] = []
            LayaWidgetCommands.handler = {
                commands.append($0)
                return true
            }

            let intent = LayaPlaybackToggleIntent()
            intent.value = false
            _ = try await intent.perform()
            intent.value = true
            _ = try await intent.perform()

            guard commands == ["transport_pause", "transport_play"] else {
                print("Unexpected playback commands: \(commands)")
                exit(1)
            }
        }
    }
}
