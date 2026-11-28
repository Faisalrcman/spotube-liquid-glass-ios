import SwiftUI
import UIKit
import WidgetKit

private struct CoverArt: View {
    let url: String
    let data: String
    let side: CGFloat

    private var decodedImage: UIImage? {
        guard !data.isEmpty,
              let bytes = Data(base64Encoded: data) else { return nil }
        return UIImage(data: bytes)
    }

    var body: some View {
        ZStack {
            RoundedRectangle(cornerRadius: side * 0.22, style: .continuous)
                .fill(LinearGradient(colors: [.pink.opacity(0.55), .purple.opacity(0.35)],
                                     startPoint: .topLeading,
                                     endPoint: .bottomTrailing))
            if let image = decodedImage {
                // The app publishes a small JPEG in the snapshot. Rendering it synchronously is
                // reliable in WidgetKit; AsyncImage often never finishes before the snapshot is
                // rasterized, which is why the cover used to be blank.
                Image(uiImage: image)
                    .resizable()
                    .widgetAccentedRenderingMode(.fullColor)
                    .scaledToFill()
                    .clipShape(RoundedRectangle(cornerRadius: side * 0.22, style: .continuous))
            } else if let link = URL(string: url), !url.isEmpty {
                AsyncImage(url: link) { phase in
                    switch phase {
                    case .success(let image):
                        image.resizable()
                            .widgetAccentedRenderingMode(.fullColor)
                            .scaledToFill()
                    default:
                        Image(systemName: "music.note")
                            .widgetAccentedRenderingMode(.fullColor)
                            .font(.system(size: side * 0.36, weight: .semibold))
                            .foregroundStyle(.white.opacity(0.9))
                    }
                }
                .clipShape(RoundedRectangle(cornerRadius: side * 0.22, style: .continuous))
            } else {
                Image(systemName: "music.note")
                    .widgetAccentedRenderingMode(.fullColor)
                    .font(.system(size: side * 0.36, weight: .semibold))
                    .foregroundStyle(.white.opacity(0.9))
            }
        }
        .frame(width: side, height: side)
    }
}

private struct GlassWidgetBackground: View {
    var body: some View {
        ZStack {
            LinearGradient(colors: [.white.opacity(0.30), .white.opacity(0.06), .black.opacity(0.10)],
                           startPoint: .topLeading,
                           endPoint: .bottomTrailing)
            RoundedRectangle(cornerRadius: 22, style: .continuous)
                .stroke(.white.opacity(0.22), lineWidth: 1)
        }
    }
}

private struct PlayPauseButton: View {
    let isPlaying: Bool
    var body: some View {
        Button(intent: SpotubeControlIntent(action: "toggle")) {
            Image(systemName: isPlaying ? "pause.circle.fill" : "play.circle.fill")
                .font(.system(size: 26, weight: .semibold))
                .foregroundStyle(.primary)
                .accessibilityLabel(isPlaying ? "Pause" : "Play")
        }
        .buttonStyle(.plain)
    }
}

struct SpotubeLockScreenView: View {
    @Environment(\.widgetFamily) private var family
    let entry: SpotubeEntry

    var body: some View {
        Group {
            switch family {
            case .accessoryInline:
                HStack(spacing: 6) {
                    Image(systemName: entry.snapshot.isPlaying ? "waveform" : "music.note")
                    Text(entry.snapshot.hasTrack ? entry.snapshot.title : "Spotube")
                        .lineLimit(1)
                }
            default:
                accessoryRectangular
            }
        }
        .containerBackground(for: .widget) {
            GlassWidgetBackground()
        }
    }

    private var accessoryRectangular: some View {
        VStack(alignment: .leading, spacing: 6) {
            HStack(spacing: 10) {
                CoverArt(url: entry.snapshot.coverUrl, data: entry.snapshot.coverData, side: 38)
                VStack(alignment: .leading, spacing: 2) {
                    Text(entry.snapshot.hasTrack ? entry.snapshot.title : "Spotube")
                        .font(.headline)
                        .lineLimit(1)
                    Text(entry.snapshot.hasTrack ? entry.snapshot.artist : "Buka Spotube untuk memutar")
                        .font(.caption)
                        .foregroundStyle(.secondary)
                        .lineLimit(1)
                }
                Spacer(minLength: 2)
                PlayPauseButton(isPlaying: entry.snapshot.isPlaying)
            }
            if entry.snapshot.hasTrack && entry.snapshot.durationMs > 0 {
                ProgressView(value: entry.snapshot.progress)
                    .tint(.pink)
            }
        }
    }
}

struct SpotubeHomeView: View {
    @Environment(\.widgetFamily) private var family
    let entry: SpotubeEntry

    var body: some View {
        Group {
            switch family {
            case .systemLarge:
                largeContent
            default:
                mediumContent
            }
        }
        .containerBackground(for: .widget) {
            GlassWidgetBackground()
        }
    }

    private var mediumContent: some View {
        VStack(alignment: .leading, spacing: 10) {
            HStack(spacing: 12) {
                CoverArt(url: entry.snapshot.coverUrl, data: entry.snapshot.coverData, side: 66)
                VStack(alignment: .leading, spacing: 3) {
                    Text(entry.snapshot.hasTrack ? entry.snapshot.title : "Spotube")
                        .font(.headline)
                        .lineLimit(1)
                    Text(entry.snapshot.hasTrack ? entry.snapshot.artist : "Lagu yang sedang diputar")
                        .font(.subheadline)
                        .foregroundStyle(.secondary)
                        .lineLimit(1)
                    if entry.snapshot.hasTrack && entry.snapshot.durationMs > 0 {
                        ProgressView(value: entry.snapshot.progress)
                            .tint(.pink)
                    }
                }
                Spacer(minLength: 0)
                PlayPauseButton(isPlaying: entry.snapshot.isPlaying)
            }
            Divider().opacity(0.25)
            HStack(spacing: 6) {
                Image(systemName: "quote.opening")
                    .foregroundStyle(.pink)
                Text(entry.snapshot.currentLyric ?? "Lirik akan muncul di sini")
                    .font(.footnote)
                    .foregroundStyle(.secondary)
                    .lineLimit(2)
                Spacer(minLength: 0)
            }
        }
        .padding(4)
    }

    private var largeContent: some View {
        VStack(alignment: .leading, spacing: 12) {
            HStack(spacing: 12) {
                CoverArt(url: entry.snapshot.coverUrl, data: entry.snapshot.coverData, side: 74)
                VStack(alignment: .leading, spacing: 3) {
                    Text(entry.snapshot.hasTrack ? entry.snapshot.title : "Spotube")
                        .font(.title3.weight(.semibold))
                        .lineLimit(1)
                    Text(entry.snapshot.hasTrack ? entry.snapshot.artist : "Lagu yang sedang diputar")
                        .font(.subheadline)
                        .foregroundStyle(.secondary)
                        .lineLimit(1)
                }
                Spacer(minLength: 0)
            }

            if entry.snapshot.hasTrack && entry.snapshot.durationMs > 0 {
                ProgressView(value: entry.snapshot.progress)
                    .tint(.pink)
            }

            VStack(alignment: .leading, spacing: 8) {
                ForEach(Array(entry.snapshot.lyricLines(count: 5).enumerated()), id: \.offset) { _, line in
                    let trimmed = line.trimmingCharacters(in: .whitespacesAndNewlines)
                    if !trimmed.isEmpty {
                        Text(trimmed)
                            .font(.subheadline.weight(line == entry.snapshot.currentLyric ? .semibold : .regular))
                            .foregroundStyle(line == entry.snapshot.currentLyric ? .primary : .secondary)
                            .lineLimit(1)
                    }
                }
                if entry.snapshot.currentLyric == nil {
                    Text("Lirik akan muncul di sini")
                        .font(.subheadline)
                        .foregroundStyle(.secondary)
                }
            }
            .frame(maxWidth: .infinity, alignment: .leading)

            Spacer(minLength: 0)

            HStack(spacing: 22) {
                Button(intent: SpotubeControlIntent(action: "previous")) {
                    Image(systemName: "backward.fill")
                        .font(.title3)
                }
                .buttonStyle(.plain)
                PlayPauseButton(isPlaying: entry.snapshot.isPlaying)
                Button(intent: SpotubeControlIntent(action: "next")) {
                    Image(systemName: "forward.fill")
                        .font(.title3)
                }
                .buttonStyle(.plain)
            }
            .frame(maxWidth: .infinity)
        }
        .padding(4)
    }
}

struct SpotubeLockScreenWidget: Widget {
    let kind = "SpotubeLockScreenWidget"

    var body: some WidgetConfiguration {
        StaticConfiguration(kind: kind, provider: SpotubeWidgetProvider()) { entry in
            SpotubeLockScreenView(entry: entry)
        }
        .configurationDisplayName("Spotube Mini Player")
        .description("Cover, putar/jeda, dan progres di Layar Kunci.")
        .supportedFamilies([.accessoryRectangular, .accessoryInline])
    }
}

struct SpotubeHomeWidget: Widget {
    let kind = "SpotubeHomeWidget"

    var body: some WidgetConfiguration {
        StaticConfiguration(kind: kind, provider: SpotubeWidgetProvider()) { entry in
            SpotubeHomeView(entry: entry)
        }
        .configurationDisplayName("Spotube Lirik")
        .description("Cover, putar/jeda, dan lirik di Layar Utama.")
        .supportedFamilies([.systemMedium, .systemLarge])
    }
}
