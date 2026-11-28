import Foundation
import WidgetKit

struct SpotubeEntry: TimelineEntry {
    let date: Date
    let snapshot: NowPlayingSnapshot

    static var placeholder: SpotubeEntry {
        SpotubeEntry(date: Date(), snapshot: .empty)
    }
}

struct SpotubeWidgetProvider: TimelineProvider {
    func placeholder(in context: Context) -> SpotubeEntry {
        .placeholder
    }

    func getSnapshot(in context: Context, completion: @escaping (SpotubeEntry) -> Void) {
        Task {
            let snapshot = context.isPreview ? previewSnapshot : await SpotubeWidgetClient.load()
            completion(SpotubeEntry(date: Date(), snapshot: snapshot))
        }
    }

    func getTimeline(in context: Context, completion: @escaping (Timeline<SpotubeEntry>) -> Void) {
        Task {
            let snapshot = await SpotubeWidgetClient.load()
            let entry = SpotubeEntry(date: Date(), snapshot: snapshot)
            // The app explicitly reloads on track/play/lyric changes; a slower fallback avoids
            // burning WidgetKit's daily reload budget.
            completion(Timeline(entries: [entry], policy: .after(Date().addingTimeInterval(60))))
        }
    }

    private var previewSnapshot: NowPlayingSnapshot {
        var snapshot = NowPlayingSnapshot.empty
        snapshot.schema = 2
        snapshot.title = "Midnight City"
        snapshot.artist = "M83"
        snapshot.album = "Hurry Up, We're Dreaming"
        snapshot.isPlaying = true
        snapshot.positionMs = 42_000
        snapshot.durationMs = 240_000
        snapshot.lyrics = ["Waiting in the car", "The city lights are glowing", "Midnight city"]
        snapshot.currentLyricIndex = 1
        return snapshot
    }
}
