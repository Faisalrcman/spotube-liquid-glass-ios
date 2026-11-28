import AppIntents
import WidgetKit

struct SpotubeControlIntent: AppIntent {
    static var title: LocalizedStringResource = "Play or pause Spotube"
    static var description = IntentDescription("Controls playback in the Spotube app.")

    @Parameter(title: "Action")
    var action: String

    init(action: String) {
        self.action = action
    }

    init() {
        self.action = "toggle"
    }

    func perform() async throws -> some IntentResult {
        await SpotubeWidgetClient.send(action)
        WidgetCenter.shared.reloadAllTimelines()
        return .result()
    }
}
