import Foundation
import WidgetKit

struct NowPlayingSnapshot: Codable {
    /// 0 means an older app process is still answering on a lower loopback port.
    var schema: Int = 0
    var title: String = ""
    var artist: String = ""
    var album: String = ""
    var coverUrl: String = ""
    var coverData: String = ""
    var isPlaying: Bool = false
    var positionMs: Int64 = 0
    var durationMs: Int64 = 0
    var lyrics: [String] = []
    var currentLyricIndex: Int = -1
    var updatedAtMs: Int64 = 0

    static var empty: NowPlayingSnapshot { NowPlayingSnapshot() }

    var hasTrack: Bool { !title.isEmpty }

    var progress: Double {
        guard durationMs > 0 else { return 0 }
        let elapsedMs = Double(positionMs)
        if isPlaying, updatedAtMs > 0 {
            let delta = Date().timeIntervalSince(Date(timeIntervalSince1970: Double(updatedAtMs) / 1000))
            return min(1, max(0, (elapsedMs + delta * 1000) / Double(durationMs)))
        }
        return min(1, max(0, elapsedMs / Double(durationMs)))
    }

    var currentLyric: String? {
        guard !lyrics.isEmpty else { return nil }
        let index = min(max(0, currentLyricIndex), lyrics.count - 1)
        let line = lyrics[index].trimmingCharacters(in: .whitespacesAndNewlines)
        return line.isEmpty ? nil : line
    }

    func lyricLines(count: Int) -> [String] {
        guard !lyrics.isEmpty else { return [] }
        let center = min(max(0, currentLyricIndex), lyrics.count - 1)
        let half = count / 2
        let start = max(0, center - half)
        let end = min(lyrics.count, start + count)
        return Array(lyrics[start..<end])
    }
}

private struct WidgetSnapshotResult {
    let snapshot: NowPlayingSnapshot
    let port: Int?
}

enum SpotubeWidgetClient {
    static let firstPort = 17891
    static let portCount = 10

    /// Loads the freshest snapshot instead of blindly trusting the first open port. SideStore
    /// tibans can leave an older app process answering on a lower port for a short while; taking
    /// the newest `updatedAtMs` keeps the widget on the build that is actually playing.
    static func load() async -> NowPlayingSnapshot {
        await loadWithPort().snapshot
    }

    private static func loadWithPort() async -> WidgetSnapshotResult {
        var best: NowPlayingSnapshot?
        var bestPort: Int?
        for port in firstPort..<(firstPort + portCount) {
            guard let url = URL(string: "http://127.0.0.1:\(port)/now-playing") else { continue }
            var request = URLRequest(url: url)
            request.timeoutInterval = 0.3
            request.cachePolicy = .reloadIgnoringLocalCacheData
            do {
                let (data, response) = try await URLSession.shared.data(for: request)
                guard let http = response as? HTTPURLResponse,
                      (200...299).contains(http.statusCode),
                      let snapshot = try? JSONDecoder().decode(NowPlayingSnapshot.self, from: data),
                      snapshot.schema >= 2
                else { continue }
                if let current = best {
                    if snapshot.updatedAtMs > current.updatedAtMs {
                        best = snapshot
                        bestPort = port
                    }
                } else {
                    best = snapshot
                    bestPort = port
                }
            } catch {
                continue
            }
        }
        return WidgetSnapshotResult(snapshot: best ?? .empty, port: bestPort)
    }

    /// Sends the tap to the same port that supplied the widget's snapshot, then falls back to the
    /// other ports. Otherwise Next could control a stale process and the widget would snap back
    /// to the old layout after every press.
    static func send(_ action: String) async {
        let current = await loadWithPort()
        var ports: [Int] = []
        if let port = current.port { ports.append(port) }
        let otherPorts = (firstPort..<(firstPort + portCount)).filter { port in
            guard let currentPort = current.port else { return true }
            return port != currentPort
        }
        ports.append(contentsOf: otherPorts)
        for port in ports {
            guard let url = URL(string: "http://127.0.0.1:\(port)/control?action=\(action)") else {
                continue
            }
            var request = URLRequest(url: url)
            request.httpMethod = "POST"
            request.timeoutInterval = 0.5
            do {
                let (_, response) = try await URLSession.shared.data(for: request)
                if let http = response as? HTTPURLResponse, (200...299).contains(http.statusCode) {
                    WidgetCenter.shared.reloadAllTimelines()
                    return
                }
            } catch {
                continue
            }
        }
    }
}
