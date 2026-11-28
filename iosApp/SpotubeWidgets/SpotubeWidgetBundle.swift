import WidgetKit
import SwiftUI

@main
struct SpotubeWidgetBundle: WidgetBundle {
    var body: some Widget {
        SpotubeLockScreenWidget()
        SpotubeHomeWidget()
    }
}
