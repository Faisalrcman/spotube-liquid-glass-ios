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

package org.spotube.spotube.core.audioplayer

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.sin
import okio.Path.Companion.toPath
import org.koin.core.component.KoinComponent
import org.koin.core.component.inject
import org.spotube.spotube.modules.settings.DjCrossfadeMode
import org.spotube.spotube.modules.settings.SettingsRepository
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds

/**
 * iOS player. Playback is done by MobileVLCKit through [NativePlayerEngine]; AVPlayer misreports the
 * duration of some fragmented MP4 streams (doubling it, which leaves the second half silent).
 * The engine plays a single URL, so the playlist, loop, shuffle and auto-advance live here.
 */
@Suppress("EXPECT_ACTUAL_CLASSIFIERS_ARE_IN_BETA_WARNING")
actual class AudioPlayer actual constructor(context: Any) : AudioPlayerInterface, KoinComponent {

    actual val context: Any = context

    private val engineFactory = checkNotNull(NativePlayerRegistry.factory) {
        "NativePlayerRegistry.factory must be set from Swift before the first AudioPlayer is created"
    }
    private var engine: NativePlayerEngine = engineFactory.create()
    /** Second VLC engine used only while crossfading into the next track. */
    private var nextEngine: NativePlayerEngine? = null
    private var crossfadeJob: Job? = null
    private var crossfadeToken = 0
    private var crossfadeTargetIndex = -1
    private var crossfadeTargetUrl: String? = null
    private var crossfadeProgress = 0f
    /** URL -> estimated BPM; a null value means analysis ran but found no reliable beat. */
    private val bpmCache = mutableMapOf<String, Float?>()
    private var currentBpm: Float? = null
    private var nextBpm: Float? = null
    /** Repeating onTime callbacks must not restart a cancelled/failed fade for the same track. */
    private var crossfadeStartedForIndex = -1
    /** VLC can emit several error notifications for one bad stream; recover from it only once. */
    private var recoveredErrorUrl: String? = null
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val lock = Mutex()
    private val mediaSession = IosMediaSession()
    private val settings: SettingsRepository by inject()

    private var disposed = false

    private val originalPlaylist = mutableListOf<MediaItem>()
    private val currentPlaylist = mutableListOf<MediaItem>()
    private var currentIndex = -1
    private var shuffleEnabled = false
    /** Unplayed positions in the current shuffle cycle; refilled as a new bag when exhausted. */
    private val shuffleBag = ArrayDeque<Int>()
    /** Played positions, so the Previous button walks back through the actual shuffle order. */
    private val shuffleHistory = ArrayDeque<Int>()

    // The engine holds media only after the first play(); until then a requested start position
    // is kept here and handed over with the media.
    private var engineHasMedia = false
    private var pendingStartMs = 0L

    private val _playerState = MutableStateFlow(PlayerState.IDLE)
    private val _currentMediaItem = MutableStateFlow<MediaItem?>(null)
    private val _playlist = MutableStateFlow<List<MediaItem>>(emptyList())
    private val _duration = MutableStateFlow(Duration.ZERO)
    private val _position = MutableStateFlow(Duration.ZERO)
    private val _bufferingPosition = MutableStateFlow(Duration.ZERO)
    private val _loopState = MutableStateFlow(LoopState.NONE)
    private val _shuffleMode = MutableStateFlow(false)
    private val _playbackSpeed = MutableStateFlow(1.0f)
    private val _volume = MutableStateFlow(1.0f)
    private val _completion = MutableSharedFlow<Unit>(extraBufferCapacity = 1)
    private val _error = MutableSharedFlow<Throwable>(extraBufferCapacity = 1)

    actual override val playerStateFlow: StateFlow<PlayerState> = _playerState.asStateFlow()
    actual override val currentMediaItemFlow: StateFlow<MediaItem?> = _currentMediaItem.asStateFlow()
    actual override val playlistFlow: StateFlow<List<MediaItem>> = _playlist.asStateFlow()
    actual override val durationFlow: StateFlow<Duration> = _duration.asStateFlow()
    actual override val positionFlow: StateFlow<Duration> = _position.asStateFlow()
    actual override val bufferingPositionFlow: StateFlow<Duration> = _bufferingPosition.asStateFlow()
    actual override val loopStateFlow: StateFlow<LoopState> = _loopState.asStateFlow()
    actual override val shuffleModeFlow: StateFlow<Boolean> = _shuffleMode.asStateFlow()
    actual override val playbackSpeedFlow: StateFlow<Float> = _playbackSpeed.asStateFlow()
    actual override val volumeFlow: StateFlow<Float> = _volume.asStateFlow()
    actual override val completionFlow: Flow<Unit> = _completion.asSharedFlow()
    actual override val errorFlow: Flow<Throwable> = _error.asSharedFlow()

    private val engineListener = object : NativePlayerListener {
        override fun onState(state: NativePlayerState) {
            if (disposed) return
            when (state) {
                NativePlayerState.IDLE -> _playerState.tryEmit(PlayerState.IDLE)
                NativePlayerState.OPENING,
                NativePlayerState.BUFFERING -> _playerState.tryEmit(PlayerState.BUFFERING)
                NativePlayerState.PLAYING -> {
                    _playerState.tryEmit(PlayerState.PLAYING)
                    mediaSession.update(
                        _currentMediaItem.value,
                        _position.value.inWholeMilliseconds / 1000.0,
                        _duration.value.inWholeMilliseconds / 1000.0,
                        true)
                }
                NativePlayerState.PAUSED -> {
                    _playerState.tryEmit(PlayerState.PAUSED)
                    mediaSession.update(
                        _currentMediaItem.value,
                        _position.value.inWholeMilliseconds / 1000.0,
                        _duration.value.inWholeMilliseconds / 1000.0,
                        false)
                }
                NativePlayerState.ENDED -> scope.launch {
                    lock.withLock {
                        // During a fade the old player reaching its end is expected; finish the handoff
                        // instead of letting it skip an extra track.
                        if (crossfadeJob?.isActive == true && nextEngine != null) finishCrossfadeLocked()
                        else onMediaEndedLocked()
                    }
                }
            }
        }

        override fun onTime(positionMs: Long) {
            if (disposed || positionMs < 0) return
            val durationMs = _duration.value.inWholeMilliseconds
            val settingsValue = settings.userSettings.value
            val mode = DjCrossfadeMode.fromLegacy(
                settingsValue.crossfadeDurationMs,
                settingsValue.crossfadeAdaptive,
                settingsValue.crossfadeBpmSync)
            val configured = settingsValue.crossfadeDurationMs.coerceIn(0, 30_000)
            val earlyProbeMs = when (mode) {
                DjCrossfadeMode.OFF -> 0L
                DjCrossfadeMode.BPM_MATCH -> 30_000L
                DjCrossfadeMode.AGGRESSIVE -> 45_000L
                DjCrossfadeMode.BOTH_ON -> 60_000L
            }
            val probeMs = if (mode == DjCrossfadeMode.OFF) 0L else maxOf(configured.toLong(), earlyProbeMs)
            if (probeMs >= 1_000L && durationMs > 0 && positionMs > 0 &&
                durationMs - positionMs <= probeMs + 200L &&
                _playerState.value == PlayerState.PLAYING &&
                crossfadeJob?.isActive != true
            ) {
                scope.launch {
                    lock.withLock { startCrossfadeIfNeededLocked(positionMs, durationMs) }
                }
            }
            _position.tryEmit(positionMs.milliseconds)
            mediaSession.update(
                _currentMediaItem.value,
                positionMs / 1000.0,
                durationMs / 1000.0,
                _playerState.value == PlayerState.PLAYING)
        }

        override fun onDuration(durationMs: Long) {
            if (disposed || durationMs <= 0) return
            _duration.tryEmit(durationMs.milliseconds)
        }

        override fun onError(message: String) {
            if (disposed) return
            val failedUrl = _currentMediaItem.value?.url
            if (failedUrl != null && failedUrl == recoveredErrorUrl) return
            recoveredErrorUrl = failedUrl
            _error.tryEmit(IllegalStateException("VLC playback error: $message"))
            // A bad/stalled track must not strand the queue: VLC reports an error and goes IDLE,
            // which previously left the app silent until it was killed and reopened.
            scope.launch {
                delay(500)
                lock.withLock {
                    if (disposed || crossfadeJob?.isActive == true) return@withLock
                    val next = nextIndexLocked()
                    if (next != null) playIndexLocked(next)
                    else _playerState.tryEmit(PlayerState.IDLE)
                }
            }
        }

        override fun onBpm(url: String, bpm: Float?) {
            if (disposed) return
            scope.launch {
                lock.withLock {
                    bpmCache[url] = bpm
                    if (url == _currentMediaItem.value?.url) currentBpm = bpm
                    if (url == crossfadeTargetUrl) nextBpm = bpm
                    applyBpmSyncLocked()
                }
            }
        }
    }

    /** The incoming crossfade engine is silent in the UI until it is promoted to [engine]. */
    private val incomingEngineListener = object : NativePlayerListener {
        override fun onState(state: NativePlayerState) {
            if (disposed) return
            if (state == NativePlayerState.ENDED) {
                // The next song ended before the handoff (e.g. a very short track): fall through
                // to the normal queue advance so playback never gets stuck.
                scope.launch { lock.withLock { finishCrossfadeLocked() } }
            }
        }

        override fun onTime(positionMs: Long) = Unit

        override fun onDuration(durationMs: Long) = Unit

        override fun onError(message: String) {
            if (disposed) return
            _error.tryEmit(IllegalStateException("VLC crossfade error: $message"))
            scope.launch { lock.withLock { cancelCrossfadeLocked() } }
        }

        override fun onBpm(url: String, bpm: Float?) {
            if (disposed) return
            scope.launch {
                lock.withLock {
                    bpmCache[url] = bpm
                    if (url == crossfadeTargetUrl) nextBpm = bpm
                    applyBpmSyncLocked()
                }
            }
        }
    }

    init {
        engine.setListener(engineListener)
        mediaSession.configure(
            onPlay = { scope.launch { play() } },
            onPause = { scope.launch { pause() } },
            onSeek = { seconds -> scope.launch { seekTo(seconds.milliseconds) } },
            onNext = { scope.launch { skipToNext() } },
            onPrevious = { scope.launch { skipToPrevious() } })
        AppLifecycleRegistry.listener = AppActiveListener {
            scope.launch { mediaSession.onAppActive() }
        }
    }

    /** Loads [currentPlaylist] at [currentIndex] into the engine. Caller holds [lock]. */
    private fun loadCurrentIntoEngineLocked(autoPlay: Boolean) {
        val item = currentPlaylist.getOrNull(currentIndex) ?: return
        val startMs = pendingStartMs
        pendingStartMs = 0L
        engineHasMedia = true
        recoveredErrorUrl = null
        _position.tryEmit(startMs.milliseconds)
        _bufferingPosition.tryEmit(Duration.ZERO)
        _duration.tryEmit(item.duration)
        val bookmark = folderBookmarkFor(item.url)
        engine.load(item.url, autoPlay, startMs, folderBookmark = bookmark?.first, relativePath = bookmark?.second)
        currentBpm = bpmCache[item.url]
        val crossfadeSettings = settings.userSettings.value
        val djMode = DjCrossfadeMode.fromLegacy(
            crossfadeSettings.crossfadeDurationMs,
            crossfadeSettings.crossfadeAdaptive,
            crossfadeSettings.crossfadeBpmSync)
        if (djMode != DjCrossfadeMode.OFF) {
            requestBpmForLocked(engine, item.url)
            nextIndexLocked()?.let { idx ->
                currentPlaylist.getOrNull(idx)?.url?.let { nextUrl ->
                    requestBpmForLocked(engine, nextUrl)
                }
            }
        }
    }

    private fun folderBookmarkFor(url: String): Pair<String, String>? {
        if (!url.startsWith('/')) return null
        val path = url.toPath(normalize = true)
        val segments = path.segments
        return settings.userSettings.value.localMediaFolderBookmarks.entries
            .mapNotNull { (rootPath, bookmark) ->
                val root = rootPath.toPath(normalize = true)
                val prefix = root.segments
                if (!root.isAbsolute || segments.size <= prefix.size || segments.take(prefix.size) != prefix) null
                else Triple(prefix.size, bookmark, segments.drop(prefix.size).joinToString("/"))
            }
            .maxByOrNull { it.first }?.let { it.second to it.third }
    }

    /** Kicks off native BPM analysis once per URL. Caller holds [lock]. */
    private fun requestBpmForLocked(engine: NativePlayerEngine, url: String) {
        if (bpmCache.containsKey(url)) return
        val bookmark = folderBookmarkFor(url)
        engine.estimateBpm(url, bookmark?.first, bookmark?.second)
    }

    private fun djModeLocked(): DjCrossfadeMode {
        val s = settings.userSettings.value
        return DjCrossfadeMode.fromLegacy(s.crossfadeDurationMs, s.crossfadeAdaptive, s.crossfadeBpmSync)
    }

    private fun bpmRatioLocked(nextUrl: String?): Float? {
        val current = currentBpm ?: return null
        val next = nextUrl?.let { bpmCache[it] } ?: return null
        if (current <= 0f || next <= 0f) return null
        val ratio = next / current
        return ratio.takeIf { it in 0.85f..1.15f }
    }

    private fun isBpmMatchLocked(nextUrl: String?, aggressive: Boolean): Boolean {
        val ratio = bpmRatioLocked(nextUrl) ?: return false
        val tight = ratio in 0.94f..1.06f
        return if (aggressive) true else tight
    }

    /**
     * Actual overlap duration for the volume ramp. Early DJ modes may start earlier, but the ramp
     * itself stays musical and bounded. Caller holds [lock].
     */
    private fun crossfadeOverlapMsLocked(nextUrl: String?): Long {
        val configured = settings.userSettings.value.crossfadeDurationMs
            .coerceIn(0, 30_000).toLong()
        if (configured <= 0L) return 0L
        val mode = djModeLocked()
        val aggressive = mode == DjCrossfadeMode.AGGRESSIVE || mode == DjCrossfadeMode.BOTH_ON
        val bpmMatch = isBpmMatchLocked(nextUrl, aggressive = aggressive)
        if (mode == DjCrossfadeMode.OFF || !bpmMatch) return configured

        val tempos = listOfNotNull(currentBpm, nextUrl?.let { bpmCache[it] })
        val avgBpm = tempos.takeIf { it.isNotEmpty() }?.average()?.toFloat()
        val beatWindow = avgBpm?.takeIf { it in 1f..400f }
            ?.let { ((60_000f / it) * 16f).toLong().coerceIn(4_000L, 30_000L) }
            ?: configured

        return when (mode) {
            DjCrossfadeMode.BPM_MATCH -> maxOf(configured, beatWindow).coerceIn(4_000L, 30_000L)
            DjCrossfadeMode.AGGRESSIVE -> maxOf(configured, beatWindow).coerceIn(6_000L, 30_000L)
            DjCrossfadeMode.BOTH_ON -> maxOf(configured, beatWindow).coerceIn(6_000L, 30_000L)
            DjCrossfadeMode.OFF -> configured
        }
    }

    /**
     * How early we may start a transition. Early start requires BPM guard pass.
     * Caller holds [lock].
     */
    private fun crossfadeStartWindowMsLocked(nextUrl: String?): Long {
        val configured = settings.userSettings.value.crossfadeDurationMs
            .coerceIn(0, 30_000).toLong()
        if (configured <= 0L) return 0L
        val mode = djModeLocked()
        val aggressive = mode == DjCrossfadeMode.AGGRESSIVE || mode == DjCrossfadeMode.BOTH_ON
        val bpmMatch = isBpmMatchLocked(nextUrl, aggressive = aggressive)
        if (mode == DjCrossfadeMode.OFF || !bpmMatch) return configured
        return when (mode) {
            DjCrossfadeMode.BPM_MATCH -> maxOf(configured, 20_000L).coerceIn(4_000L, 30_000L)
            DjCrossfadeMode.AGGRESSIVE -> maxOf(configured, 35_000L).coerceIn(4_000L, 45_000L)
            DjCrossfadeMode.BOTH_ON -> maxOf(configured, 45_000L).coerceIn(4_000L, 60_000L)
            DjCrossfadeMode.OFF -> configured
        }
    }

    /**
     * DJ beat sync: pitch-bend the *outgoing* engine so its estimated tempo matches the incoming
     * track while they overlap. The incoming track keeps the user's playback speed, so the song
     * the listener stays on is never pitch-shifted. Caller holds [lock].
     */
    private fun applyBpmSyncLocked() {
        val incoming = nextEngine
        val mode = djModeLocked()
        val bpmSyncEnabled = mode != DjCrossfadeMode.OFF
        if (incoming == null || crossfadeJob?.isActive != true || !bpmSyncEnabled) {
            engine.setRate(_playbackSpeed.value)
            incoming?.setRate(_playbackSpeed.value)
            return
        }
        val current = currentBpm
        val next = nextBpm
        if (current == null || next == null || current <= 0f || next <= 0f) {
            engine.setRate(_playbackSpeed.value)
            incoming.setRate(_playbackSpeed.value)
            return
        }
        val ratio = (next / current).coerceIn(0.85f, 1.15f)
        val aggressive = mode == DjCrossfadeMode.AGGRESSIVE || mode == DjCrossfadeMode.BOTH_ON
        val allowed = ratio in 0.94f..1.06f || aggressive
        if (!allowed) {
            engine.setRate(_playbackSpeed.value)
            incoming.setRate(_playbackSpeed.value)
            return
        }
        engine.setRate(_playbackSpeed.value * ratio)
        incoming.setRate(_playbackSpeed.value)
    }

    /** Records that [index] is being played next; keeps the shuffle bag and back-history in sync. */
    private fun recordShuffleAdvanceLocked(index: Int) {
        if (!shuffleEnabled || currentIndex < 0 || index == currentIndex) return
        shuffleHistory.addLast(currentIndex)
        shuffleBag.remove(index)
    }

    /** Switches to [index] and starts it. Caller holds [lock]. */
    private fun playIndexLocked(index: Int, recordAdvance: Boolean = true) {
        if (recordAdvance) recordShuffleAdvanceLocked(index)
        currentIndex = index
        crossfadeStartedForIndex = -1
        _currentMediaItem.tryEmit(currentPlaylist[index])
        pendingStartMs = 0L
        loadCurrentIntoEngineLocked(autoPlay = true)
    }

    /** A fresh cycle never starts with the song that just finished. Caller holds [lock]. */
    private fun refillShuffleBagLocked() {
        shuffleBag.clear()
        shuffleBag.addAll(currentPlaylist.indices.filter { it != currentIndex }.shuffled())
    }

    private fun onMediaEndedLocked() {
        if (disposed || currentPlaylist.isEmpty()) return
        _completion.tryEmit(Unit)
        if (_loopState.value == LoopState.ONE) {
            playIndexLocked(currentIndex.coerceAtLeast(0))
            return
        }
        val next = nextIndexLocked()
        if (next != null) {
            playIndexLocked(next)
        } else {
            _playerState.tryEmit(PlayerState.COMPLETED)
            engineHasMedia = false
        }
    }

    /** Next position for natural advance/crossfade. Peeks only; the advance is recorded when played. */
    private fun nextIndexLocked(): Int? {
        if (_loopState.value == LoopState.ONE || currentPlaylist.isEmpty()) return null
        if (!shuffleEnabled) {
            return if (currentIndex < currentPlaylist.lastIndex) currentIndex + 1
            else if (_loopState.value == LoopState.ALL) 0
            else null
        }
        if (shuffleBag.isEmpty()) {
            if (_loopState.value != LoopState.ALL) return null
            if (currentPlaylist.size == 1) return currentIndex
            refillShuffleBagLocked()
        }
        return shuffleBag.firstOrNull()
    }

    /**
     * Apple Music style handoff: when the current track is [fadeMs] away from its end, load the next
     * track into a second engine at volume 0 and ramp both engines. Caller holds [lock].
     */
    private fun startCrossfadeIfNeededLocked(positionMs: Long, durationMs: Long) {
        val targetIndex = nextIndexLocked()
        val nextUrl = targetIndex?.let { currentPlaylist.getOrNull(it)?.url }
        val startWindowMs = crossfadeStartWindowMsLocked(nextUrl)
        val overlapMs = crossfadeOverlapMsLocked(nextUrl)
        if (disposed || overlapMs < 1_000L || crossfadeJob?.isActive == true || nextEngine != null) return
        if (crossfadeStartedForIndex == currentIndex) return

        val remaining = durationMs - positionMs
        if (durationMs <= 0 || remaining <= 0 || remaining > startWindowMs + 200L) return
        // Never start so early that the handoff would consume most of the current song.
        if (remaining > overlapMs + 30_000L) return
        val fadeWindowMs = minOf(overlapMs, remaining)

        if (targetIndex == null) {
            crossfadeStartedForIndex = currentIndex
            return
        }

        val incoming = engineFactory.create()
        val item = currentPlaylist[targetIndex]
        crossfadeStartedForIndex = currentIndex
        crossfadeTargetIndex = targetIndex
        crossfadeTargetUrl = item.url
        nextBpm = bpmCache[item.url]
        crossfadeProgress = 0f
        val token = ++crossfadeToken
        incoming.setListener(incomingEngineListener)
        incoming.setVolume(0f)
        incoming.setRate(_playbackSpeed.value)
        val bookmark = folderBookmarkFor(item.url)
        incoming.load(
            item.url,
            autoPlay = true,
            startPositionMs = 0L,
            folderBookmark = bookmark?.first,
            relativePath = bookmark?.second)
        nextEngine = incoming
        requestBpmForLocked(incoming, item.url)
        applyBpmSyncLocked()

        crossfadeJob = scope.launch {
            val tickMs = 20L
            var elapsed = 0L
            while (isActive && elapsed < fadeWindowMs) {
                delay(tickMs)
                elapsed += tickMs
                val progress = (elapsed.toFloat() / fadeWindowMs).coerceIn(0f, 1f)
                lock.withLock {
                    if (token == crossfadeToken && !disposed) {
                        crossfadeProgress = progress
                        applyCrossfadeVolumesLocked()
                    }
                }
            }
            lock.withLock {
                if (token == crossfadeToken && !disposed) finishCrossfadeLocked()
            }
        }
    }

    /**
     * Equal-power (sin/cos) handoff: perceived loudness stays roughly constant instead of dipping
     * in the middle like a linear ramp. Caller holds [lock].
     */
    private fun applyCrossfadeVolumesLocked() {
        val incoming = nextEngine ?: return
        val master = _volume.value
        val angle = (crossfadeProgress.coerceIn(0f, 1f) * (PI / 2.0).toFloat())
        engine.setVolume(master * cos(angle))
        incoming.setVolume(master * sin(angle))
    }

    /** Cancels an in-flight fade and restores the current engine's volume. Caller holds [lock]. */
    private fun cancelCrossfadeLocked() {
        crossfadeToken++
        crossfadeJob?.cancel()
        crossfadeJob = null
        crossfadeTargetIndex = -1
        crossfadeTargetUrl = null
        crossfadeProgress = 0f
        nextBpm = null
        nextEngine?.setListener(null)
        nextEngine?.releasePlayer()
        nextEngine = null
        if (!disposed) {
            engine.setVolume(_volume.value)
            engine.setRate(_playbackSpeed.value)
        }
    }

    /** Promotes the incoming engine, retires the old one and marks the next track as current. Caller holds [lock]. */
    private fun finishCrossfadeLocked() {
        val incoming = nextEngine
        if (disposed || incoming == null) return
        val targetIndex = crossfadeTargetIndex
        if (targetIndex !in currentPlaylist.indices) {
            cancelCrossfadeLocked()
            return
        }

        crossfadeToken++
        crossfadeJob?.cancel()
        crossfadeJob = null

        val outgoing = engine
        outgoing.setListener(null)
        outgoing.setVolume(0f)
        outgoing.releasePlayer()

        incoming.setVolume(_volume.value)
        incoming.setRate(_playbackSpeed.value)
        incoming.setListener(engineListener)
        engine = incoming
        nextEngine = null
        crossfadeTargetIndex = -1
        crossfadeTargetUrl = null
        crossfadeProgress = 0f
        nextBpm = null

        recordShuffleAdvanceLocked(targetIndex)
        currentIndex = targetIndex
        // This marker belongs to the finished track; the promoted one must be eligible for its
        // own crossfade (otherwise looping back to the old index silently skips it).
        crossfadeStartedForIndex = -1
        val item = currentPlaylist[targetIndex]
        currentBpm = bpmCache[item.url]
        _currentMediaItem.tryEmit(item)
        _duration.tryEmit(item.duration)
        _position.tryEmit(Duration.ZERO)
        _bufferingPosition.tryEmit(Duration.ZERO)
        _completion.tryEmit(Unit)
        mediaSession.update(item, 0.0, item.duration.inWholeMilliseconds / 1000.0, true)
    }

    actual override suspend fun play() {
        lock.withLock {
            if (disposed || currentPlaylist.isEmpty()) return
            if (crossfadeJob?.isActive == true) cancelCrossfadeLocked()
            mediaSession.activate()
            if (currentIndex !in currentPlaylist.indices) {
                currentIndex = 0
                _currentMediaItem.tryEmit(currentPlaylist[0])
            }
            if (engineHasMedia) engine.play() else loadCurrentIntoEngineLocked(autoPlay = true)
        }
    }

    actual override suspend fun pause() {
        lock.withLock {
            if (disposed) return
            if (crossfadeJob?.isActive == true) cancelCrossfadeLocked()
            engine.pause()
        }
    }

    actual override suspend fun stop() {
        lock.withLock {
            if (disposed) return
            if (crossfadeJob?.isActive == true) cancelCrossfadeLocked()
            engine.stop()
            mediaSession.deactivate()
            mediaSession.update(
                _currentMediaItem.value,
                0.0,
                _duration.value.inWholeMilliseconds / 1000.0,
                false)
            engineHasMedia = false
            pendingStartMs = 0L
            _position.tryEmit(Duration.ZERO)
            _playerState.tryEmit(PlayerState.IDLE)
        }
    }

    actual override suspend fun seekTo(position: Duration) {
        lock.withLock {
            if (disposed) return
            if (crossfadeJob?.isActive == true) cancelCrossfadeLocked()
            crossfadeStartedForIndex = -1
            val maxMs = _duration.value.inWholeMilliseconds
            val targetMs = if (maxMs > 0) {
                position.inWholeMilliseconds.coerceIn(0, maxMs)
            } else {
                position.inWholeMilliseconds.coerceAtLeast(0)
            }
            if (engineHasMedia) engine.seekTo(targetMs) else pendingStartMs = targetMs
            _position.tryEmit(targetMs.milliseconds)
        }
    }

    actual override suspend fun loop(state: LoopState) {
        lock.withLock {
            if (disposed) return
            if (crossfadeJob?.isActive == true) cancelCrossfadeLocked()
            crossfadeStartedForIndex = -1
            _loopState.tryEmit(state)
        }
    }

    actual override suspend fun shuffle(enabled: Boolean) {
        lock.withLock {
            if (disposed || currentPlaylist.isEmpty() || shuffleEnabled == enabled) return
            if (crossfadeJob?.isActive == true) cancelCrossfadeLocked()
            crossfadeStartedForIndex = -1

            val currentItem = _currentMediaItem.value
            val rebuilt = if (enabled) {
                if (currentItem != null) {
                    listOf(currentItem) + originalPlaylist.filterNot { it.url == currentItem.url }.shuffled()
                } else {
                    originalPlaylist.shuffled()
                }
            } else {
                originalPlaylist.toList()
            }

            currentPlaylist.clear()
            currentPlaylist.addAll(rebuilt)
            shuffleEnabled = enabled
            shuffleBag.clear()
            shuffleHistory.clear()
            if (enabled && currentPlaylist.size > 1) {
                shuffleBag.addAll((1 until currentPlaylist.size).shuffled())
            }
            _shuffleMode.tryEmit(enabled)
            _playlist.tryEmit(currentPlaylist.toList())

            currentIndex = if (currentItem == null) 0 else {
                currentPlaylist.indexOfFirst { it.url == currentItem.url }.takeIf { it >= 0 } ?: 0
            }
            _currentMediaItem.tryEmit(currentPlaylist.getOrNull(currentIndex))
        }
    }

    actual override suspend fun load(
        playlist: List<MediaItem>,
        autoPlay: Boolean,
        startPosition: Int,
        preserveShuffle: Boolean
    ) {
        lock.withLock {
            if (disposed) return
            if (crossfadeJob?.isActive == true) cancelCrossfadeLocked()
            crossfadeStartedForIndex = -1

            originalPlaylist.clear()
            originalPlaylist.addAll(playlist)
            currentPlaylist.clear()
            currentPlaylist.addAll(playlist)

            if (!preserveShuffle) {
                shuffleEnabled = false
                shuffleBag.clear()
                shuffleHistory.clear()
                _shuffleMode.tryEmit(false)
            } else if (shuffleEnabled) {
                // Restore keeps the persisted (possibly shuffled) queue order; rebuild bag/history deterministically.
                shuffleBag.clear()
                shuffleHistory.clear()
                val safeStart = startPosition.coerceIn(0, currentPlaylist.lastIndex.coerceAtLeast(0))
                if (currentPlaylist.size > 1) {
                    shuffleBag.addAll((0 until currentPlaylist.size).filter { it != safeStart })
                }
                _shuffleMode.tryEmit(true)
            } else {
                shuffleBag.clear()
                shuffleHistory.clear()
                _shuffleMode.tryEmit(false)
            }
            _playlist.tryEmit(currentPlaylist.toList())

            engine.stop()
            engineHasMedia = false
            pendingStartMs = 0L
            _position.tryEmit(Duration.ZERO)
            _bufferingPosition.tryEmit(Duration.ZERO)

            if (currentPlaylist.isEmpty()) {
                currentIndex = -1
                _currentMediaItem.tryEmit(null)
                _playerState.tryEmit(PlayerState.IDLE)
                _duration.tryEmit(Duration.ZERO)
                return
            }

            currentIndex = startPosition.coerceIn(0, currentPlaylist.lastIndex)
            _currentMediaItem.tryEmit(currentPlaylist[currentIndex])
            _duration.tryEmit(currentPlaylist[currentIndex].duration)
            mediaSession.update(
                _currentMediaItem.value,
                0.0,
                _duration.value.inWholeMilliseconds / 1000.0,
                false)

            if (autoPlay) {
                loadCurrentIntoEngineLocked(autoPlay = true)
            } else {
                _playerState.tryEmit(PlayerState.PAUSED)
            }
        }
    }

    actual override suspend fun addMediaItem(mediaItem: MediaItem) {
        lock.withLock {
            if (disposed) return
            originalPlaylist.add(mediaItem)
            currentPlaylist.add(mediaItem)
            _playlist.tryEmit(currentPlaylist.toList())
            if (currentIndex == -1) {
                currentIndex = 0
                _currentMediaItem.tryEmit(currentPlaylist.firstOrNull())
            }
        }
    }

    actual override suspend fun insertMediaItemAtNextIndex(mediaItem: MediaItem) {
        lock.withLock {
            if (disposed) return
            val insertIndex = if (currentIndex >= 0) currentIndex + 1 else 0
            originalPlaylist.add(insertIndex.coerceAtMost(originalPlaylist.size), mediaItem)
            currentPlaylist.add(insertIndex, mediaItem)
            _playlist.tryEmit(currentPlaylist.toList())
            if (currentIndex == -1) {
                currentIndex = 0
                _currentMediaItem.tryEmit(currentPlaylist.firstOrNull())
            }
        }
    }

    actual override suspend fun removeMediaItem(mediaItem: MediaItem) {
        lock.withLock {
            if (disposed || currentPlaylist.isEmpty()) return
            if (crossfadeJob?.isActive == true) cancelCrossfadeLocked()
            crossfadeStartedForIndex = -1

            originalPlaylist.removeAll { it.url == mediaItem.url }
            val currentUrl = _currentMediaItem.value?.url
            val removedCurrent = currentUrl == mediaItem.url
            val removalIndices = currentPlaylist.withIndex()
                .filter { it.value.url == mediaItem.url }
                .map { it.index }
            if (removalIndices.isEmpty()) return

            // Items before the playing one shift it down, so keep the index on the same item.
            val removedBefore = removalIndices.count { it < currentIndex }
            removalIndices.asReversed().forEach { currentPlaylist.removeAt(it) }

            if (currentPlaylist.isEmpty()) {
                currentIndex = -1
                _currentMediaItem.tryEmit(null)
                engine.stop()
                engineHasMedia = false
                _playerState.tryEmit(PlayerState.IDLE)
            } else if (removedCurrent) {
                currentIndex = currentIndex.coerceIn(0, currentPlaylist.lastIndex)
                _currentMediaItem.tryEmit(currentPlaylist[currentIndex])
                engine.stop()
                engineHasMedia = false
            } else {
                currentIndex = (currentIndex - removedBefore).coerceIn(0, currentPlaylist.lastIndex)
            }

            _playlist.tryEmit(currentPlaylist.toList())
        }
    }

    actual override suspend fun moveMediaItem(fromIndex: Int, toIndex: Int) {
        lock.withLock {
            if (disposed) return
            if (fromIndex !in currentPlaylist.indices || toIndex !in currentPlaylist.indices || fromIndex == toIndex) return

            val item = currentPlaylist.removeAt(fromIndex)
            currentPlaylist.add(toIndex, item)

            if (!shuffleEnabled && fromIndex in originalPlaylist.indices && toIndex in originalPlaylist.indices) {
                originalPlaylist.add(toIndex, originalPlaylist.removeAt(fromIndex))
            }

            val currentUrl = _currentMediaItem.value?.url
            currentIndex = currentUrl?.let { url ->
                currentPlaylist.indexOfFirst { it.url == url }.takeIf { it >= 0 }
            } ?: currentIndex.coerceIn(0, currentPlaylist.lastIndex)

            _playlist.tryEmit(currentPlaylist.toList())
            _currentMediaItem.tryEmit(currentPlaylist.getOrNull(currentIndex))
        }
    }

    actual override suspend fun skipToNext() {
        lock.withLock {
            if (disposed || currentPlaylist.isEmpty()) return
            if (crossfadeJob?.isActive == true) cancelCrossfadeLocked()
            val target = if (shuffleEnabled) {
                nextIndexLocked()
            } else {
                (currentIndex + 1).coerceAtMost(currentPlaylist.lastIndex)
            }
            if (target != null) playIndexLocked(target)
        }
    }

    actual override suspend fun skipToPrevious() {
        lock.withLock {
            if (disposed || currentPlaylist.isEmpty()) return
            if (crossfadeJob?.isActive == true) cancelCrossfadeLocked()
            if (shuffleEnabled) {
                val previous = shuffleHistory.removeLastOrNull()
                if (previous != null && previous in currentPlaylist.indices) {
                    playIndexLocked(previous, recordAdvance = false)
                }
            } else {
                playIndexLocked((currentIndex - 1).coerceAtLeast(0))
            }
        }
    }

    actual override suspend fun jumpTo(index: Int) {
        lock.withLock {
            if (disposed || index !in currentPlaylist.indices) return
            if (crossfadeJob?.isActive == true) cancelCrossfadeLocked()
            playIndexLocked(index)
        }
    }

    actual override suspend fun setVolume(volume: Float) {
        lock.withLock {
            if (disposed) return
            val clamped = volume.coerceIn(0f, 1f)
            _volume.tryEmit(clamped)
            if (crossfadeJob?.isActive == true && nextEngine != null) applyCrossfadeVolumesLocked()
            else engine.setVolume(clamped)
        }
    }

    actual override suspend fun setPlaybackSpeed(speed: Float) {
        lock.withLock {
            if (disposed) return
            val clamped = speed.coerceIn(0.25f, 4f)
            _playbackSpeed.tryEmit(clamped)
            if (crossfadeJob?.isActive == true) applyBpmSyncLocked()
            else engine.setRate(clamped)
        }
    }

    actual override fun isDisposed(): Boolean = disposed

    actual override fun dispose() {
        if (disposed) return
        cancelCrossfadeLocked()
        disposed = true
        engine.setListener(null)
        engine.destroy()
        mediaSession.deactivate()
        mediaSession.clear()
        AppLifecycleRegistry.listener = null
        scope.cancel()

        originalPlaylist.clear()
        currentPlaylist.clear()
        currentIndex = -1
        engineHasMedia = false

        _playerState.tryEmit(PlayerState.IDLE)
        _currentMediaItem.tryEmit(null)
        _playlist.tryEmit(emptyList())
        _duration.tryEmit(Duration.ZERO)
        _position.tryEmit(Duration.ZERO)
        _bufferingPosition.tryEmit(Duration.ZERO)
    }
}
