package org.spotube.spotube.modules.library.local

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import org.spotube.spotube.core.server.CacheManager

/** One cached stream, in newest-first order, ready to play without a network connection. */
data class OfflineCachedTrack(
    override val path: String,
    override val title: String,
    override val subtitle: String?,
    override val durationLabel: String?,
    override val artwork: ByteArray? = null,
    val trackId: String,
    val sizeBytes: Long,
    val artists: List<String> = emptyList(),
    val album: String? = null,
    val durationMs: Long? = null
) : LocalCollectionTrack

/**
 * Turns the audio cache index into the automatic "Offline" playlist. Playback uses the cached file
 * path directly, so it never needs the metadata plugin, the stream URL or the network.
 */
class OfflinePlaylistRepository(
    private val cacheManager: CacheManager,
    settingsRepository: org.spotube.spotube.modules.settings.SettingsRepository
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    val tracks: StateFlow<List<OfflineCachedTrack>> = combine(
        cacheManager.entries,
        settingsRepository.userSettings
    ) { entries, _ ->
        // The switch controls *new* caching; previously saved songs stay playable offline.
        entries.sortedByDescending { it.createdAtMs }.mapNotNull { entry ->
            val file = cacheManager.resolveCachedPath(entry) ?: return@mapNotNull null
            val metadata = entry.metadata
            val fallbackTitle = entry.filename.substringBeforeLast('.', entry.filename)
            OfflineCachedTrack(
                path = file.toString(),
                title = metadata?.title?.takeIf(String::isNotBlank) ?: fallbackTitle,
                subtitle = metadata?.artists?.filter(String::isNotBlank)?.joinToString(" • ")
                    ?.takeIf(String::isNotBlank),
                durationLabel = formatDuration(metadata?.durationMs),
                trackId = entry.trackId,
                sizeBytes = entry.sizeBytes,
                artists = metadata?.artists?.filter(String::isNotBlank) ?: emptyList(),
                album = metadata?.album,
                durationMs = metadata?.durationMs
            )
        }
    }.stateIn(scope, SharingStarted.WhileSubscribed(5_000), emptyList())

    val totalBytes: StateFlow<Long> = tracks
        .map { list -> list.sumOf { it.sizeBytes } }
        .stateIn(scope, SharingStarted.WhileSubscribed(5_000), 0L)

    suspend fun clear() = cacheManager.clearCache()

    suspend fun remove(trackId: String) = cacheManager.invalidateCacheEntry(trackId)
}

private fun formatDuration(durationMs: Long?): String? {
    val seconds = (durationMs ?: 0L) / 1000
    if (seconds <= 0) return null
    return "${seconds / 60}:${(seconds % 60).toString().padStart(2, '0')}"
}
