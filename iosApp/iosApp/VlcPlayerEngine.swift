// Copyright (C) 2026 Kingkor Roy Tirtho and Spotube Contributors
//
// This program is free software: you can redistribute it and/or modify
// it under the terms of the GNU Affero General Public License as published by
// the Free Software Foundation, either version 3 of the License, or
// (at your option) any later version.
//
// This program is distributed in the hope that it will be useful,
// but WITHOUT ANY WARRANTY; without even the implied warranty of
// MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the
// GNU Affero General Public License for more details.
//
// You should have received a copy of the GNU Affero General Public License
// along with this program.  If not, see <https://www.gnu.org/licenses/>.

import AVFoundation
import ComposeApp
import CoreMedia
import Foundation
import MobileVLCKit
import WidgetKit

/// The audio session is process-wide. Reconfiguring it from the second engine while the first is
/// still playing briefly tears down the audio hardware and is heard as a dropout during crossfade.
/// Set it up exactly once, on the first play.
private final class SharedAudioSession {
    static let shared = SharedAudioSession()
    private var ready = false

    func activate() throws {
        let session = AVAudioSession.sharedInstance()
        if !ready {
            // Reconfiguring the category while another engine is playing causes an audible dropout.
            try session.setCategory(.playback, mode: .default, options: [])
            ready = true
        }
        // iOS deactivates the session on interruptions (calls, Siri, route changes). Always
        // re-activate on play, otherwise audio stays silent until the app is killed and relaunched.
        try session.setActive(true)
    }
}

/// Asks WidgetKit to re-fetch the snapshot when the app publishes a new track, play state or
/// lyric line. Without this the home-screen widget can stay stuck on its placeholder because
/// WidgetKit budgets periodic timeline reloads.
private final class WidgetReloader: WidgetReloadListener {
    func onReload() {
        WidgetCenter.shared.reloadAllTimelines()
    }
}

/// Registers the MobileVLCKit engine with the shared Kotlin `AudioPlayer`. Call before the first
/// `ComposeView` is created.
func registerNativePlayerEngine() {
    NativePlayerRegistry.shared.factory = VlcPlayerEngineFactory()
    WidgetReloadRegistry.shared.listener = WidgetReloader()
}

final class VlcPlayerEngineFactory: NSObject, NativePlayerEngineFactory {
    func create() -> NativePlayerEngine {
        VlcPlayerEngine()
    }
}

/// Plays one URL at a time with MobileVLCKit. The Kotlin `AudioPlayer` owns the playlist; see
/// `NativePlayerEngine.kt` for the contract.
///
/// Every VLC call is made on the main queue, in the order the Kotlin side issued it.
final class VlcPlayerEngine: NSObject, NativePlayerEngine, VLCMediaPlayerDelegate {
    private let player = VLCMediaPlayer()
    private var listener: NativePlayerListener?
    private var released = false

    private var rate: Float = 1
    private var volumePercent: Int32 = 100
    /// Set while we ourselves stop/swap media, so the resulting `.stopped` is not mistaken for a
    /// natural end of the track. Cleared right before the next `player.play()`.
    private var stopInitiated = false
    private var lastReportedDurationMs: Int64 = 0
    private var lastReportedState: NativePlayerState?
    private var scopedFolder: URL?

    override init() {
        super.init()
        player.delegate = self
    }

    // MARK: NativePlayerEngine

    func setListener(listener: NativePlayerListener?) {
        onMain { self.listener = listener }
    }

    func load(url: String, autoPlay: Bool, startPositionMs: Int64, folderBookmark: String?, relativePath: String?) {
        onMain {
            guard !self.released else { return }
            // Swapping media makes VLC emit `.stopped` for the old item; that is not a track end.
            self.stopInitiated = true
            let mediaUrl: URL
            var nextScope: URL?
            if let folderBookmark, let relativePath {
                guard let data = Data(base64Encoded: folderBookmark) else {
                    self.listener?.onError(message: "Invalid music folder bookmark")
                    return
                }
                let components = relativePath.split(separator: "/")
                guard !components.isEmpty, !components.contains(".."), !components.contains(".") else {
                    self.listener?.onError(message: "Invalid path inside the selected music folder")
                    return
                }
                do {
                    var isStale = false
                    let folder = try URL(resolvingBookmarkData: data, options: [], relativeTo: nil, bookmarkDataIsStale: &isStale)
                    mediaUrl = components.reduce(folder) { $0.appendingPathComponent(String($1)) }
                    if folder.startAccessingSecurityScopedResource() {
                        nextScope = folder
                    } else if !FileManager.default.isReadableFile(atPath: mediaUrl.path) {
                        self.listener?.onError(message: "Access to the selected music folder has expired")
                        return
                    }
                } catch {
                    self.listener?.onError(message: "Could not open the selected music folder: \(error.localizedDescription)")
                    return
                }
            } else if url.hasPrefix("/") {
                mediaUrl = URL(fileURLWithPath: url)
            } else if let parsed = URL(string: url) {
                mediaUrl = parsed
            } else {
                self.listener?.onError(message: "Invalid URL: \(url)")
                return
            }

            if self.scopedFolder != nil {
                self.player.stop()
                self.player.media = nil
                self.releaseFolderAccess()
            }
            self.scopedFolder = nextScope
            let media = VLCMedia(url: mediaUrl)
            if startPositionMs > 0 {
                media.addOption(":start-time=\(Double(startPositionMs) / 1000.0)")
            }
            self.lastReportedDurationMs = 0
            self.player.media = media
            self.applyPlaybackSettings()
            // With autoPlay=false (e.g. restoring a paused queue) VLC never reaches .playing.
            // Reporting OPENING would strand the UI in BUFFERING with no usable play button.
            self.report(autoPlay ? .opening : .paused)
            if autoPlay { self.startPlayback() }
        }
    }

    func play() {
        onMain {
            guard !self.released else { return }
            self.startPlayback()
        }
    }

    func pause() {
        onMain {
            guard !self.released, self.player.isPlaying else { return }
            self.player.pause()
        }
    }

    func stop() {
        onMain {
            guard !self.released else { return }
            self.stopInitiated = true
            self.player.stop()
            self.player.media = nil
            self.releaseFolderAccess()
        }
    }

    func seekTo(positionMs: Int64) {
        onMain {
            guard !self.released, self.player.isSeekable else { return }
            self.player.time = VLCTime(number: NSNumber(value: positionMs))
        }
    }

    func setVolume(volume: Float) {
        onMain {
            guard !self.released else { return }
            let next = Int32((min(max(volume, 0), 1) * 100).rounded())
            guard next != self.volumePercent else { return }
            self.volumePercent = next
            self.player.audio?.volume = next
        }
    }

    func setRate(rate: Float) {
        onMain {
            guard !self.released, self.rate != rate else { return }
            self.rate = rate
            self.player.rate = rate
        }
    }

    /// Reads the first ~30 seconds off the main thread and estimates a beat tempo. This is used only
    /// for DJ-style beat matching during a crossfade; a failure simply means no tempo adjustment.
    func estimateBpm(url: String, folderBookmark: String?, relativePath: String?) {
        onMain {
            guard let resolved = self.resolveAnalysisUrl(
                url: url,
                folderBookmark: folderBookmark,
                relativePath: relativePath
            ) else {
                self.listener?.onBpm(url: url, bpm: nil)
                return
            }
            let scope = resolved.scope
            if let scope, !scope.startAccessingSecurityScopedResource() {
                self.listener?.onBpm(url: url, bpm: nil)
                return
            }
            // Utility priority keeps BPM scanning from stealing CPU from the decoder during a fade.
            DispatchQueue.global(qos: .utility).async {
                let bpm = self.bpmFromAsset(resolved.url)
                scope?.stopAccessingSecurityScopedResource()
                DispatchQueue.main.async {
                    let boxed = bpm.map { KotlinFloat(value: $0) }
                    self.listener?.onBpm(url: url, bpm: boxed)
                }
            }
        }
    }

    /// Stops and frees this player but leaves the shared `AVAudioSession` active. Crossfade uses this
    /// for the outgoing engine so the incoming engine is not interrupted.
    func releasePlayer() {
        onMain {
            guard !self.released else { return }
            self.released = true
            self.player.delegate = nil
            self.player.stop()
            self.player.media = nil
            self.releaseFolderAccess()
            self.listener = nil
        }
    }

    func destroy() {
        onMain {
            guard !self.released else { return }
            self.released = true
            self.player.delegate = nil
            self.player.stop()
            self.player.media = nil
            self.releaseFolderAccess()
            do {
                try AVAudioSession.sharedInstance().setActive(
                    false,
                    options: .notifyOthersOnDeactivation)
            } catch {
                self.listener?.onError(message: "Could not deactivate audio session: \(error.localizedDescription)")
            }
            self.listener = nil
        }
    }

    // MARK: VLCMediaPlayerDelegate

    func mediaPlayerStateChanged(_ aNotification: Notification) {
        onMain {
            guard !self.released else { return }
            switch self.player.state {
            case .opening:
                self.report(.opening)
            case .buffering, .esAdded:
                // MobileVLCKit keeps sending these while it plays; only a stall counts as buffering.
                self.report(self.player.isPlaying ? .playing : .buffering)
            case .playing:
                self.report(.playing)
            case .paused:
                self.report(.paused)
            case .ended:
                self.releaseFolderAccess()
                self.report(.ended)
            case .stopped:
                // VLCKit sometimes jumps straight from .playing to .stopped at the end of a
                // stream without ever emitting .ended. Treat that as a natural end so the
                // playlist still advances. Stops we initiated ourselves are excluded.
                if self.lastReportedState == .ended { break }
                if !self.stopInitiated && self.lastReportedState == .playing {
                    self.releaseFolderAccess()
                    self.report(.ended)
                } else {
                    self.report(.idle)
                }
            case .error:
                self.releaseFolderAccess()
                // Kotlin owns recovery (skip to the next track). Reporting IDLE here briefly
                // strands the UI in a stopped state and was the "song died by itself" symptom.
                self.listener?.onError(message: "VLC could not play this media")
            default:
                break
            }
        }
    }

    private func releaseFolderAccess() {
        scopedFolder?.stopAccessingSecurityScopedResource()
        scopedFolder = nil
    }

    func mediaPlayerTimeChanged(_ aNotification: Notification) {
        onMain {
            guard !self.released else { return }
            // Time only advances while playing, whatever the last state notification said.
            if self.player.isPlaying { self.report(.playing) }
            self.reportDuration()
            if let ms = self.player.time.value?.int64Value, ms >= 0 {
                self.listener?.onTime(positionMs: ms)
            }
        }
    }

    private func resolveAnalysisUrl(url: String, folderBookmark: String?, relativePath: String?) -> (url: URL, scope: URL?)? {
        if let folderBookmark, let relativePath {
            guard let data = Data(base64Encoded: folderBookmark) else { return nil }
            let components = relativePath.split(separator: "/")
            guard !components.isEmpty, !components.contains(".."), !components.contains(".") else { return nil }
            do {
                var stale = false
                let folder = try URL(resolvingBookmarkData: data, options: [], relativeTo: nil, bookmarkDataIsStale: &stale)
                return (components.reduce(folder) { $0.appendingPathComponent(String($1)) }, folder)
            } catch {
                return nil
            }
        }
        if url.hasPrefix("/") { return (URL(fileURLWithPath: url), nil) }
        if let parsed = URL(string: url) { return (parsed, nil) }
        return nil
    }

    private func bpmFromAsset(_ mediaUrl: URL) -> Float? {
        let asset = AVURLAsset(
            url: mediaUrl,
            options: [AVURLAssetPreferPreciseDurationAndTimingKey: true])
        guard let track = asset.tracks(withMediaType: .audio).first,
              let reader = try? AVAssetReader(asset: asset) else { return nil }
        // 30 s is plenty for onset detection and halves the decoder work during a crossfade.
        let seconds = min(max(asset.duration.seconds, 0), 30)
        guard seconds > 6 else { return nil }
        reader.timeRange = CMTimeRange(start: .zero, duration: CMTime(seconds: seconds, preferredTimescale: 600))

        let settings: [String: Any] = [
            AVFormatIDKey: kAudioFormatLinearPCM,
            AVSampleRateKey: 11_025,
            AVNumberOfChannelsKey: 1,
            AVLinearPCMBitDepthKey: 16,
            AVLinearPCMIsFloatKey: false,
            AVLinearPCMIsBigEndianKey: false,
            AVLinearPCMIsNonInterleaved: false,
        ]
        let output = AVAssetReaderTrackOutput(track: track, outputSettings: settings)
        output.alwaysCopiesSampleData = false
        guard reader.canAdd(output) else { return nil }
        reader.add(output)
        guard reader.startReading() else { return nil }

        let sampleRate: Float = 11_025
        var samples = [Float]()
        let maxSamples = Int(sampleRate * 45)
        while samples.count < maxSamples,
              let buffer = output.copyNextSampleBuffer(),
              let block = CMSampleBufferGetDataBuffer(buffer) {
            let length = CMBlockBufferGetDataLength(block)
            guard length >= 2 else { continue }
            var ints = [Int16](repeating: 0, count: length / 2)
            let status = ints.withUnsafeMutableBytes { raw -> OSStatus in
                guard let base = raw.baseAddress else { return -1 }
                return CMBlockBufferCopyDataBytes(block, atOffset: 0, dataLength: length, destination: base)
            }
            guard status == kCMBlockBufferNoErr else { continue }
            samples.append(contentsOf: ints.map { Float($0) / 32_768 })
        }
        guard samples.count >= Int(sampleRate * 8) else { return nil }
        return estimatedBpm(samples: samples, sampleRate: sampleRate)
    }

    /// Onset-energy autocorrelation over 60..180 BPM. Rough, but enough for a gentle DJ pitch bend.
    private func estimatedBpm(samples: [Float], sampleRate: Float) -> Float? {
        let hop = 512
        let window = 1024
        guard samples.count > window + hop else { return nil }

        var energies = [Float]()
        energies.reserveCapacity(samples.count / hop)
        var index = 0
        while index + window < samples.count {
            var sum: Float = 0
            for offset in 0..<window {
                let sample = samples[index + offset]
                sum += sample * sample
            }
            energies.append(sum / Float(window))
            index += hop
        }
        guard energies.count > 16 else { return nil }

        var onsets = [Float](repeating: 0, count: energies.count)
        for i in 1..<energies.count {
            onsets[i] = max(0, energies[i] - energies[i - 1])
        }
        guard let peak = onsets.max(), peak > 0 else { return nil }
        onsets = onsets.map { $0 / peak }
        let mean = onsets.reduce(0, +) / Float(onsets.count)
        onsets = onsets.map { max(0, $0 - mean * 0.8) }

        let frameSeconds = Float(hop) / sampleRate
        var bestBpm: Float = 0
        var bestScore: Float = -1
        for candidate in 60...180 {
            let lag = Int(round((60.0 / Float(candidate)) / frameSeconds))
            guard lag > 0, lag < onsets.count / 2 else { continue }
            var score: Float = 0
            for i in lag..<onsets.count {
                score += onsets[i] * onsets[i - lag]
            }
            score /= Float(onsets.count - lag)
            // Small preference for the common pop/electronic range avoids octave jumps.
            let distance = abs(Float(candidate) - 120) / 70
            score *= max(0.35, 1 - distance * 0.35)
            if score > bestScore {
                bestScore = score
                bestBpm = Float(candidate)
            }
        }
        return bestScore > 0.0005 ? bestBpm : nil
    }

    // MARK: Internals

    private func startPlayback() {
        do {
            try SharedAudioSession.shared.activate()
        } catch {
            listener?.onError(message: "Could not configure audio session: \(error.localizedDescription)")
            return
        }
        stopInitiated = false
        applyPlaybackSettings()
        player.play()
    }

    /// Sends [state] to Kotlin unless it was the last one sent.
    private func report(_ state: NativePlayerState) {
        guard state != lastReportedState else { return }
        lastReportedState = state
        if state == .playing {
            applyPlaybackSettings()
            reportDuration()
        }
        listener?.onState(state: state)
    }

    private func applyPlaybackSettings() {
        player.audio?.volume = volumePercent
        if player.rate != rate { player.rate = rate }
    }

    /// MobileVLCKit has no length callback, so the length is read from the media as it plays.
    private func reportDuration() {
        guard let ms = player.media?.length.value?.int64Value, ms > 0, ms != lastReportedDurationMs else { return }
        lastReportedDurationMs = ms
        listener?.onDuration(durationMs: ms)
    }

    private func onMain(_ work: @escaping () -> Void) {
        DispatchQueue.main.async(execute: work)
    }
}
