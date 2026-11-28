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

package org.spotube.spotube.core.zipline.plugin_apis.lrclib

import org.koin.core.component.inject
import org.koin.core.component.KoinComponent
import org.spotube.spotube.core.network.HttpJson
import org.spotube.spotube.core.network.HttpClientFactory
import org.spotube.plugin_interfaces.plugin_apis.lyrics.LyricsAPI
import org.spotube.plugin_interfaces.plugin_apis.lyrics.LyricsLine
import org.spotube.plugin_interfaces.plugin_apis.lyrics.LyricsResponse
import org.spotube.plugin_interfaces.plugin_apis.lyrics.LyricsWord
import org.spotube.plugin_interfaces.plugin_apis.metadata.track.MetadataTrack
import io.ktor.client.call.body
import io.ktor.client.plugins.contentnegotiation.ContentNegotiation
import io.ktor.client.plugins.defaultRequest
import io.ktor.client.plugins.logging.LogLevel
import io.ktor.client.plugins.logging.Logger
import io.ktor.client.plugins.logging.Logging
import io.ktor.client.plugins.logging.SIMPLE
import io.ktor.client.request.get
import io.ktor.http.userAgent
import io.ktor.serialization.kotlinx.json.json
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.IO
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable

@Serializable
data class LRCLibResponse(
    val id: Long,
    val trackName: String,
    val artistName: String,
    val albumName: String,
    val plainLyrics: String?,
    val syncedLyrics: String?)

class RealLRCLibLyricsAPI : LyricsAPI, KoinComponent {
    private val httpClientFactory: HttpClientFactory by inject()
    private val httpClient by lazy {
        httpClientFactory.create {
            install(Logging) {
                level = LogLevel.ALL
                logger = Logger.SIMPLE
            }
            install(ContentNegotiation) {
                json(HttpJson)
            }
            defaultRequest {
                url("https://lrclib.net/api/get")
                // TODO: Add the actual version of Spotube instead of hardcoding it
                userAgent("Spotube/v6.0.0 LRCLib Lyric Plugin")
            }
        }
    }

    private suspend fun getLRCLibLyrics(track: MetadataTrack): LRCLibResponse? =
        withContext(Dispatchers.IO) {
            try {
                httpClient.get {
                    url {
                        parameters.append("track_name", track.title)
                        track.artists.firstOrNull()
                            ?.let { parameters.append("artist_name", it.name) }
                        track.album?.let { parameters.append("album_name", it.title) }
                        if (track.durationMs > 0) parameters.append(
                            "duration",
                            (track.durationMs / 1000).toString()
                        ) // Convert ms to seconds
                    }
                }.body<LRCLibResponse>()
            } catch (e: Exception) {
                null
            }
        }

    override suspend fun getLyrics(track: MetadataTrack): LyricsResponse? {
        val response = getLRCLibLyrics(track) ?: return null
        return LyricsResponse(
            syncedLyrics = response.syncedLyrics?.let(::parseLrc),
            plainLyrics = response.plainLyrics)
    }

    /**
     * Parses both plain LRC (`[mm:ss.xx]text`) and enhanced LRC (additional `<mm:ss.xx>` tags
     * before each word). Enhanced timing is what enables Apple Music style karaoke highlighting;
     * lines without word tags simply keep the old line-level behaviour.
     */
    private fun parseLrc(source: String): List<LyricsLine> {
        val lineTag = Regex("\\[(\\d{1,3}):(\\d{1,2}(?:\\.\\d{1,3})?)]")
        val wordTag = Regex("<(\\d{1,3}):(\\d{1,2}(?:\\.\\d{1,3})?)>")
        val parsed = source.lines().mapNotNull { raw ->
            val match = lineTag.find(raw) ?: return@mapNotNull null
            val lineTime = lrcTime(match) ?: return@mapNotNull null
            var body = raw.substring(match.range.last + 1)
            // A repeated [mm:ss.xx] tag on the same line belongs to the next lyric; ignore it.
            lineTag.find(body)?.let { body = body.substring(0, it.range.first) }
            val tags = wordTag.findAll(body).toList()
            if (tags.isEmpty()) {
                LyricsLine(time = lineTime, text = body.trim())
            } else {
                val words = mutableListOf<LyricsWord>()
                tags.forEachIndexed { index, tag ->
                    val wordTime = lrcTime(tag) ?: return@forEachIndexed
                    val from = tag.range.last + 1
                    val to = tags.getOrNull(index + 1)?.range?.first ?: body.length
                    words += LyricsWord(time = wordTime, text = body.substring(from, to).trim())
                }
                // Strip tags while keeping the original spacing between words.
                LyricsLine(
                    time = lineTime,
                    text = body.replace(wordTag, "").trim(),
                    words = words)
            }
        }
        // The final word of a line lasts until the next word/line begins.
        return parsed.mapIndexed { lineIndex, line ->
            if (line.words.isEmpty()) return@mapIndexed line
            line.copy(words = line.words.mapIndexed { wordIndex, word ->
                val end = line.words.getOrNull(wordIndex + 1)?.time
                    ?: parsed.getOrNull(lineIndex + 1)?.time
                    ?: (line.time + 2_000L)
                word.copy(duration = (end - word.time).coerceIn(0L, 5_000L))
            })
        }
    }

    private fun lrcTime(match: MatchResult): Long? {
        val minutes = match.groupValues[1].toLongOrNull() ?: return null
        val seconds = match.groupValues[2].toDoubleOrNull() ?: return null
        return (minutes * 60_000L + seconds * 1_000.0).toLong()
    }
}