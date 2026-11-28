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

package org.spotube.spotube.core.server

import io.ktor.http.ContentType
import io.ktor.http.HttpStatusCode
import io.ktor.server.application.Application
import io.ktor.server.engine.EmbeddedServer
import io.ktor.server.request.receiveText
import io.ktor.server.response.respond
import io.ktor.server.response.respondText
import io.ktor.server.routing.get
import io.ktor.server.routing.post
import io.ktor.server.routing.routing
import org.spotube.spotube.core.widgets.WidgetNowPlayingRepository
import org.spotube.spotube.core.widgets.WidgetPlaybackBridge

/**
 * Loopback-only bridge for WidgetKit.
 *
 * A widget cannot see the app's memory and free Apple IDs cannot reliably use App Groups, so
 * the widget polls a tiny JSON endpoint and sends button taps back as HTTP commands.
 */
internal class WidgetBridgeServer {
    private var engine: EmbeddedServer<*, *>? = null

    suspend fun start() {
        if (engine != null) return
        val fallbackPorts = (WIDGET_PORT + 1)..(WIDGET_PORT + WIDGET_PORT_RANGE - 1)
        // The widget only scans WIDGET_PORT..WIDGET_PORT+WIDGET_PORT_RANGE-1. Never bind an
        // OS-assigned port here, or the widget would be permanently disconnected from the app.
        val bound = runCatching {
            startServerWithPortFallback(
                host = HOST,
                preferredPort = WIDGET_PORT,
                additionalFallbackPorts = fallbackPorts.toList(),
                allowEphemeralFallback = false) {
                configureWidgetRoutes()
            }
        }.getOrNull() ?: return
        engine = bound.engine
    }

    fun stop() {
        engine?.let { runCatching { it.stop(gracePeriodMillis = 0, timeoutMillis = 500) } }
        engine = null
    }

    private fun Application.configureWidgetRoutes() {
        routing {
            get("/health") {
                call.respondText("ok")
            }
            get("/now-playing") {
                call.respondText(
                    text = WidgetNowPlayingRepository.toJson(),
                    contentType = ContentType.Application.Json)
            }
            post("/control") {
                val action = call.request.queryParameters["action"]
                    ?: runCatching { call.receiveText() }.getOrDefault("")
                WidgetPlaybackBridge.perform(action)
                call.respond(HttpStatusCode.NoContent)
            }
        }
    }

    private companion object {
        const val HOST = "127.0.0.1"
        const val WIDGET_PORT = 17891
        const val WIDGET_PORT_RANGE = 10
    }
}
