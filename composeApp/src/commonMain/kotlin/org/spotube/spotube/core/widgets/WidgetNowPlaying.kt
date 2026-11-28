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

import kotlin.time.Clock
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

/**
 * A tiny app-wide snapshot for WidgetKit.
 *
 * Widgets live in a separate process and cannot read the Compose player state, so the app
 * publishes a JSON snapshot over a loopback-only HTTP server. This keeps the widget free of
 * App Group entitlements, which are unreliable with a free Apple ID.
 */
@Serializable
data class WidgetNowPlayingSnapshot(
    /** Bumped when the widget field set changes; older app processes must be ignored. */
    val schema: Int = 2,
    val title: String = "",
    val artist: String = "",
    val album: String = "",
    val coverUrl: String = "",
    /** Small downscaled JPEG (base64) so WidgetKit can render the cover without a second network fetch. */
    val coverData: String = "",
    val isPlaying: Boolean = false,
    val positionMs: Long = 0L,
    val durationMs: Long = 0L,
    val lyrics: List<String> = emptyList(),
    val currentLyricIndex: Int = -1,
    val updatedAtMs: Long = 0L)

object WidgetNowPlayingRepository {
    private val json = Json { ignoreUnknownKeys = true }
    private val _snapshot = MutableStateFlow(WidgetNowPlayingSnapshot())
    val snapshot: StateFlow<WidgetNowPlayingSnapshot> = _snapshot.asStateFlow()

    fun updatePlayback(
        title: String,
        artist: String,
        album: String,
        coverUrl: String,
        isPlaying: Boolean,
        positionMs: Long,
        durationMs: Long
    ) {
        _snapshot.update { previous ->
            previous.copy(
                title = title,
                artist = artist,
                album = album,
                coverUrl = coverUrl,
                // A new track must never show the previous track's cover while its art loads.
                coverData = if (previous.coverUrl == coverUrl) previous.coverData else "",
                isPlaying = isPlaying,
                positionMs = positionMs.coerceAtLeast(0L),
                durationMs = durationMs.coerceAtLeast(0L),
                updatedAtMs = Clock.System.now().toEpochMilliseconds())
        }
    }

    fun updateLyrics(lines: List<String>, currentIndex: Int) {
        _snapshot.update { previous ->
            previous.copy(
                lyrics = lines,
                currentLyricIndex = if (lines.isEmpty()) -1 else currentIndex.coerceIn(0, lines.lastIndex))
        }
    }

    /** Called once the artwork bytes are ready; ignored if the queue already moved on. */
    fun updateCover(coverKey: String, base64Jpeg: String) {
        if (base64Jpeg.isBlank()) return
        _snapshot.update { previous ->
            if (previous.coverUrl != coverKey) previous
            else previous.copy(coverData = base64Jpeg)
        }
    }

    fun clear() {
        _snapshot.value = WidgetNowPlayingSnapshot()
    }

    fun toJson(): String = json.encodeToString(WidgetNowPlayingSnapshot.serializer(), snapshot.value)
}
