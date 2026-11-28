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

package org.spotube.plugin_interfaces.plugin_apis.lyrics

import kotlinx.serialization.Serializable

/** One word (or syllable) of an enhanced-LRC line. Times are absolute, in milliseconds. */
@Serializable
data class LyricsWord(
    val time: Long,
    val text: String,
    val duration: Long = 0L
)

@Serializable
data class LyricsLine(
    val time: Long, // Time in milliseconds
    val text: String,
    /** Empty for plain LRC; populated from enhanced-LRC `<mm:ss.xx>` tags when available. */
    val words: List<LyricsWord> = emptyList()
)

@Serializable
data class LyricsResponse(
    val syncedLyrics: List<LyricsLine>?,
    val plainLyrics: String?,
)