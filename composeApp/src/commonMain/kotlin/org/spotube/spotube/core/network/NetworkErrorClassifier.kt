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

package org.spotube.spotube.core.network

object NetworkErrorClassifier {
    private val offlineMarkers = listOf(
        "NSURLErrorDomain Code=-1009",
        "The Internet connection appears to be offline",
        "internet connection appears to be offline",
        "not connected to the internet",
        "DarwinHttpRequestException",
        "Unable to resolve host",
        "UnknownHostException",
        "No address associated with hostname",
        "Network is unreachable",
        "failed to connect",
        "Connection refused",
        "Software caused connection abort",
        "timeout",
        "ConnectTimeoutException",
        "SocketTimeoutException",
        "HttpRequestTimeoutException"
    )

    fun isOffline(error: Throwable?): Boolean {
        if (error == null) return false
        return generateSequence(error) { it.cause }
            .any { throwable ->
                val text = buildString {
                    append(throwable::class.simpleName.orEmpty())
                    append('\n')
                    append(throwable.message.orEmpty())
                    append('\n')
                    runCatching { append(throwable.stackTraceToString()) }
                }
                offlineMarkers.any { marker -> text.contains(marker, ignoreCase = true) }
            }
    }
}