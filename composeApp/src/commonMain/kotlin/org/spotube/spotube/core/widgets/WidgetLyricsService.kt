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

package org.spotube.spotube.core.widgets

import org.spotube.plugin_interfaces.plugin_apis.lyrics.LyricsLine
import org.spotube.spotube.core.audioplayer.AudioPlayerInterface
import org.spotube.spotube.core.audioplayer.AudioPlayerQueue
import org.spotube.spotube.core.audioplayer.QueueEntry
import org.spotube.spotube.modules.plugin.PluginManager
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.IO
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.launch

/**
 * App-scoped lyrics publisher for WidgetKit.
 *
 * A lyrics screen ViewModel is cleared as soon as that screen leaves the back stack, so it cannot
 * keep the widget's lyric lines current. This service is created at app startup and lives for the
 * whole process, following the active queue entry and playback position instead.
 */
class WidgetLyricsService(
    private val pluginManager: PluginManager,
    private val audioPlayer: AudioPlayerInterface,
    private val audioPlayerQueue: AudioPlayerQueue,
    private val scope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)) {

    private var activeTrackId: String? = null
    private var syncedLyrics: List<LyricsLine>? = null
    private var plainLyrics: String? = null

    init {
        scope.launch {
            audioPlayerQueue.currentQueueEntryFlow.collect { entry ->
                val track = (entry as? QueueEntry.StreamingTrack)?.track
                if (track == null) {
                    clearLyrics()
                    return@collect
                }
                if (track.id == activeTrackId) return@collect

                clearLyrics()
                activeTrackId = track.id
                val response = runCatching {
                    pluginManager.selectedLyricsPlugin.value?.use { lyricsAPI.getLyrics(track) }
                }.getOrNull()
                // The queue may have moved on while the lyrics request was in flight.
                if (activeTrackId != track.id) return@collect
                syncedLyrics = response?.syncedLyrics
                plainLyrics = response?.plainLyrics
                publish(audioPlayer.positionFlow.value.inWholeMilliseconds)
            }
        }
        scope.launch {
            audioPlayer.positionFlow.collect { position ->
                publish(position.inWholeMilliseconds)
            }
        }
    }

    private fun clearLyrics() {
        activeTrackId = null
        syncedLyrics = null
        plainLyrics = null
        WidgetNowPlayingRepository.updateLyrics(emptyList(), -1)
    }

    private fun publish(positionMs: Long) {
        val synced = syncedLyrics
        val lines = when {
            !synced.isNullOrEmpty() -> synced.map { it.text }
            !plainLyrics.isNullOrBlank() -> plainLyrics.orEmpty()
                .lineSequence()
                .map { it.trim() }
                .filter { it.isNotEmpty() }
                .toList()
            else -> emptyList()
        }
        val index = if (synced.isNullOrEmpty() || lines.isEmpty()) {
            -1
        } else {
            synced.indexOfLast { it.time <= positionMs }.coerceAtLeast(0)
        }
        WidgetNowPlayingRepository.updateLyrics(lines, index)
    }
}
