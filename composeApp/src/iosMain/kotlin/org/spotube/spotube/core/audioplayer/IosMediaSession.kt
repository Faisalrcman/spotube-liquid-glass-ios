/*
 * Copyright (C) 2026 Kingkor Roy Tirtho and Spotube Contributors
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU Affero General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 *
 * This program is distributed in the hope that it will be useful,
 * but WITHOUT ANY WARRANTY; without even the implied warranty of
 * MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the
 * GNU Affero General Public License for more details.
 *
 * You should have received a copy of the GNU Affero General Public License
 * along with this program.  If not, see <https://www.gnu.org/licenses/>.
 */

@file:OptIn(ExperimentalForeignApi::class)

package org.spotube.spotube.core.audioplayer

import io.ktor.client.request.get
import io.ktor.client.statement.readBytes
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.addressOf
import kotlinx.cinterop.usePinned
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.IO
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.launch
import okio.ByteString.Companion.toByteString
import org.spotube.spotube.modules.library.local.encodeLocalCoverThumbnail
import platform.CoreGraphics.CGSizeMake
import platform.AVFAudio.AVAudioSession
import platform.AVFAudio.AVAudioSessionCategoryPlayback
import platform.AVFAudio.AVAudioSessionModeDefault
import platform.AVFAudio.setActive
import platform.Foundation.NSData
import platform.Foundation.NSNotificationCenter
import platform.Foundation.NSNumber
import platform.Foundation.NSOperationQueue
import platform.Foundation.create
import platform.MediaPlayer.MPChangePlaybackPositionCommandEvent
import platform.MediaPlayer.MPMediaItemArtwork
import platform.MediaPlayer.MPMediaItemPropertyAlbumTitle
import platform.MediaPlayer.MPMediaItemPropertyArtist
import platform.MediaPlayer.MPMediaItemPropertyArtwork
import platform.MediaPlayer.MPMediaItemPropertyPlaybackDuration
import platform.MediaPlayer.MPMediaItemPropertyTitle
import platform.MediaPlayer.MPNowPlayingInfoCenter
import platform.MediaPlayer.MPNowPlayingInfoPropertyElapsedPlaybackTime
import platform.MediaPlayer.MPNowPlayingInfoPropertyPlaybackRate
import platform.MediaPlayer.MPRemoteCommand
import platform.MediaPlayer.MPRemoteCommandCenter
import platform.MediaPlayer.MPRemoteCommandHandlerStatusCommandFailed
import platform.MediaPlayer.MPRemoteCommandHandlerStatusSuccess
import platform.UIKit.UIImage
import org.koin.core.component.KoinComponent
import org.koin.core.component.inject
import org.spotube.spotube.core.network.HttpClientFactory
import org.spotube.spotube.core.widgets.WidgetNowPlayingRepository

internal class IosMediaSession : KoinComponent {
    private val httpClientFactory: HttpClientFactory by inject()
    private val artworkScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val audioSession = AVAudioSession.sharedInstance()
    private val nowPlayingInfoCenter = MPNowPlayingInfoCenter.defaultCenter()
    private val remoteCommandCenter = MPRemoteCommandCenter.sharedCommandCenter()

    private var configured = false
    private val notificationCenter = NSNotificationCenter.defaultCenter()
    private val notificationTokens = mutableListOf<Any>()
    private val remoteCommandTokens = mutableListOf<Pair<MPRemoteCommand, Any>>()
    private var onPlay: (() -> Unit)? = null
    private var onPause: (() -> Unit)? = null
    private var onSeek: ((Double) -> Unit)? = null
    private var onNext: (() -> Unit)? = null
    private var onPrevious: (() -> Unit)? = null

    private var lastItem: MediaItem? = null
    private var lastPositionSeconds = 0.0
    private var lastDurationSeconds = 0.0
    private var lastIsPlaying = false
    /** Set when iOS interrupts playback, so returning to the app can resume even without a callback. */
    private var resumeAfterInterruption = false
    /** Lock-screen info only needs whole-second accuracy; publishing every VLC tick costs frames. */
    private var lastPublishedPositionSecond = -1L
    private val artworkCache = mutableMapOf<String, MPMediaItemArtwork>()
    private val loadingArtworkKeys = mutableSetOf<String>()

    init {
        artworkScope.launch {
            var lastKey = ""
            WidgetNowPlayingRepository.snapshot.collect { snapshot ->
                val key = "${snapshot.title}|${snapshot.isPlaying}|" +
                    "${snapshot.currentLyricIndex}|${snapshot.lyrics.size}|${snapshot.coverData.isEmpty()}"
                if (key != lastKey) {
                    lastKey = key
                    WidgetReloadRegistry.requestReload()
                }
            }
        }
    }

    fun configure(
        onPlay: () -> Unit,
        onPause: () -> Unit,
        onSeek: (Double) -> Unit,
        onNext: () -> Unit,
        onPrevious: () -> Unit
    ) {
        this.onPlay = onPlay
        this.onPause = onPause
        this.onSeek = onSeek
        this.onNext = onNext
        this.onPrevious = onPrevious

        if (configured) return
        configured = true

        audioSession.setCategory(
            category = AVAudioSessionCategoryPlayback,
            mode = AVAudioSessionModeDefault,
            options = 0u,
            error = null)
        registerAudioSessionNotifications()
        registerRemoteCommands()
    }

    fun activate() {
        audioSession.setActive(true, error = null)
    }

    fun deactivate() {
        audioSession.setActive(false, error = null)
        resumeAfterInterruption = false
    }

    /** Called when the app returns to the foreground; re-activate the session and resume if needed. */
    fun onAppActive() {
        activate()
        if (resumeAfterInterruption) {
            resumeAfterInterruption = false
            onPlay?.invoke()
        }
    }

    fun update(
        item: MediaItem?,
        positionSeconds: Double,
        durationSeconds: Double,
        isPlaying: Boolean
    ) {
        if (item == null) {
            lastItem = null
            lastPublishedPositionSecond = -1L
            nowPlayingInfoCenter.nowPlayingInfo = null
            WidgetNowPlayingRepository.clear()
            return
        }

        val itemChanged = item != lastItem
        val playChanged = isPlaying != lastIsPlaying
        val durationChanged = kotlin.math.abs(durationSeconds - lastDurationSeconds) > 0.25
        val positionSecond = positionSeconds.toLong()
        val positionChanged = positionSecond != lastPublishedPositionSecond
        lastItem = item
        lastPositionSeconds = positionSeconds
        lastDurationSeconds = durationSeconds
        lastIsPlaying = isPlaying

        WidgetNowPlayingRepository.updatePlayback(
            title = item.title,
            artist = item.artist,
            album = item.album,
            coverUrl = artworkKey(item),
            isPlaying = isPlaying,
            positionMs = (positionSeconds * 1_000).toLong().coerceAtLeast(0L),
            durationMs = (durationSeconds * 1_000).toLong().coerceAtLeast(0L))

        if (itemChanged || playChanged || durationChanged || positionChanged) {
            lastPublishedPositionSecond = positionSecond
            publishNowPlaying()
        }
        ensureArtwork(item)
    }

    private fun publishNowPlaying() {
        val item = lastItem ?: return
        val info = buildMap<Any?, Any?> {
            put(MPMediaItemPropertyTitle, item.title)
            put(MPMediaItemPropertyArtist, item.artist)
            item.album.takeIf { it.isNotBlank() }?.let {
                put(MPMediaItemPropertyAlbumTitle, it)
            }
            if (lastDurationSeconds.isFinite() && lastDurationSeconds > 0) {
                put(MPMediaItemPropertyPlaybackDuration, lastDurationSeconds)
            }
            if (lastPositionSeconds.isFinite() && lastPositionSeconds >= 0) {
                put(MPNowPlayingInfoPropertyElapsedPlaybackTime, lastPositionSeconds)
            }
            put(MPNowPlayingInfoPropertyPlaybackRate, if (lastIsPlaying) 1.0 else 0.0)
            artworkCache[artworkKey(item)]?.let { put(MPMediaItemPropertyArtwork, it) }
        }
        nowPlayingInfoCenter.nowPlayingInfo = info
    }

    private fun artworkKey(item: MediaItem): String = item.coverURL.ifBlank { item.url }

    private fun ensureArtwork(item: MediaItem) {
        val key = artworkKey(item)
        if (key.isBlank() || artworkCache.containsKey(key) || loadingArtworkKeys.contains(key)) return

        val embedded = item.coverBytes?.takeIf { it.isNotEmpty() }
        if (embedded != null) {
            val bytes = embedded
            bytes.usePinned { pinned ->
                val data = NSData.create(bytes = pinned.addressOf(0), length = bytes.size.toULong())
                UIImage(data = data)?.let { image -> cacheArtwork(key, image) }
            }
            publishWidgetCover(key, bytes)
            return
        }

        val coverUrl = item.coverURL
        loadingArtworkKeys += key
        artworkScope.launch {
            val bytes = runCatching {
                httpClientFactory.default.get(coverUrl).readBytes()
            }.getOrNull()
            // Touch Kotlin state and UIKit only on the main thread.
            NSOperationQueue.mainQueue().addOperationWithBlock {
                if (bytes == null) {
                    loadingArtworkKeys -= key
                    return@addOperationWithBlock
                }
                bytes.usePinned { pinned ->
                    val data = NSData.create(
                        bytes = pinned.addressOf(0),
                        length = bytes.size.toULong())
                    UIImage(data = data)?.let { cacheArtwork(key, it) }
                        ?: run { loadingArtworkKeys -= key }
                }
                publishWidgetCover(key, bytes)
            }
        }
    }

    private fun cacheArtwork(key: String, image: UIImage) {
        loadingArtworkKeys -= key
        artworkCache[key] = MPMediaItemArtwork(boundsSize = CGSizeMake(320.0, 320.0)) { _ -> image }
        if (lastItem?.let(::artworkKey) == key) publishNowPlaying()
    }

    /**
     * WidgetKit cannot reliably finish an AsyncImage fetch inside a static snapshot, and there is
     * no App Group for a shared image file on a free Apple ID. Publish a small JPEG in the JSON
     * snapshot instead so the widget renders the cover immediately.
     */
    private fun publishWidgetCover(key: String, bytes: ByteArray) {
        runCatching {
            val thumbnail = encodeLocalCoverThumbnail(bytes) ?: return
            WidgetNowPlayingRepository.updateCover(key, thumbnail.toByteString().base64())
        }
    }

    fun clear() {
        lastItem = null
        resumeAfterInterruption = false
        artworkCache.clear()
        loadingArtworkKeys.clear()
        nowPlayingInfoCenter.nowPlayingInfo = null
        WidgetNowPlayingRepository.clear()
        notificationTokens.forEach { notificationCenter.removeObserver(it) }
        notificationTokens.clear()
        remoteCommandTokens.forEach { (command, token) -> command.removeTarget(token) }
        remoteCommandTokens.clear()
        configured = false
        onPlay = null
        onPause = null
        onSeek = null
        onNext = null
        onPrevious = null
    }

    private fun registerAudioSessionNotifications() {
        notificationCenter.addObserverForName(
            name = platform.AVFAudio.AVAudioSessionInterruptionNotification,
            `object` = audioSession,
            queue = NSOperationQueue.mainQueue()) { notification ->
            val type = notification?.userInfo?.get(
                platform.AVFAudio.AVAudioSessionInterruptionTypeKey) as? NSNumber
            if (type?.unsignedLongValue == platform.AVFAudio.AVAudioSessionInterruptionTypeBegan) {
                // Remember whether this was an automatic interruption, not a user pause.
                resumeAfterInterruption = lastIsPlaying
                onPause?.invoke()
            } else if (type?.unsignedLongValue == platform.AVFAudio.AVAudioSessionInterruptionTypeEnded) {
                activate()
                val options = notification?.userInfo?.get(
                    platform.AVFAudio.AVAudioSessionInterruptionOptionKey) as? NSNumber
                val shouldResume = options?.unsignedLongValue
                    ?.and(platform.AVFAudio.AVAudioSessionInterruptionOptionShouldResume)
                    ?.let { it != 0UL } == true
                // iOS often clears ShouldResume (e.g. after a phone call). The user still expects
                // music to continue when they come back, so honour our own flag as well.
                if (resumeAfterInterruption || shouldResume) {
                    resumeAfterInterruption = false
                    onPlay?.invoke()
                }
            }
        }?.let { notificationTokens += it }
    }

    private fun registerRemoteCommands() {
        fun register(command: MPRemoteCommand, handler: (platform.MediaPlayer.MPRemoteCommandEvent?) -> platform.MediaPlayer.MPRemoteCommandHandlerStatus) {
            command.addTargetWithHandler(handler)?.let {
                remoteCommandTokens += command to it
            }
        }

        register(remoteCommandCenter.playCommand) {
            onPlay?.invoke()
            MPRemoteCommandHandlerStatusSuccess
        }
        register(remoteCommandCenter.pauseCommand) {
            onPause?.invoke()
            MPRemoteCommandHandlerStatusSuccess
        }
        register(remoteCommandCenter.changePlaybackPositionCommand) { event ->
            val position = (event as? MPChangePlaybackPositionCommandEvent)?.positionTime
            if (position != null && position.isFinite() && position >= 0) {
                onSeek?.invoke(position)
                MPRemoteCommandHandlerStatusSuccess
            } else {
                MPRemoteCommandHandlerStatusCommandFailed
            }
        }
        register(remoteCommandCenter.nextTrackCommand) {
            onNext?.invoke()
            MPRemoteCommandHandlerStatusSuccess
        }
        register(remoteCommandCenter.previousTrackCommand) {
            onPrevious?.invoke()
            MPRemoteCommandHandlerStatusSuccess
        }
    }
}
