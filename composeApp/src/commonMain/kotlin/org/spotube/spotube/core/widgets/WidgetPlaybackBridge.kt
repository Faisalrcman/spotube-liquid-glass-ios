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

import org.koin.core.component.KoinComponent
import org.koin.core.component.get
import org.spotube.spotube.core.shortcuts.AppShortcuts
import org.spotube.spotube.core.shortcuts.ShortcutAction

/** Executes widget button taps inside the app process. */
internal object WidgetPlaybackBridge : KoinComponent {
    fun perform(action: String) {
        val shortcut = when (action.trim().lowercase()) {
            "toggle", "play_pause", "playpause" -> ShortcutAction.PlayPause
            "next" -> ShortcutAction.Next
            "previous", "prev" -> ShortcutAction.Previous
            else -> return
        }
        runCatching { get<AppShortcuts>().perform(shortcut) }
    }
}
