package org.spotube.spotube.core.ui.component

import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.compose.ui.Modifier
import org.jetbrains.compose.resources.stringResource
import org.koin.compose.koinInject
import org.koin.compose.viewmodel.koinViewModel
import org.spotube.spotube.core.navigation.NavigationCommands
import org.spotube.spotube.core.navigation.Routes
import org.spotube.spotube.core.ui.component.cards.PlayableCard
import org.spotube.spotube.modules.library.local.OfflinePlaylistViewModel
import org.spotube.spotube.modules.library.local.formatCacheSize
import org.spotube.spotube.resources.iconsax.Iconsax
import org.spotube.spotube.resources.iconsax.IconsaxDocumentDownload
import spotube.composeapp.generated.resources.Res
import spotube.composeapp.generated.resources.library_offline_subtitle
import spotube.composeapp.generated.resources.library_offline_title

/** Library card for the automatic Offline playlist; always visible so the feature is discoverable. */
@Composable
fun OfflinePlaylistCard(
    modifier: Modifier = Modifier,
    listMode: Boolean = false,
    viewModel: OfflinePlaylistViewModel = koinViewModel(),
    navigationCommands: NavigationCommands = koinInject()
) {
    val state by viewModel.uiState.collectAsStateWithLifecycle()
    val title = stringResource(Res.string.library_offline_title)
    val subtitle = stringResource(
        Res.string.library_offline_subtitle,
        state.tracks.size,
        formatCacheSize(state.totalBytes)
    )

    PlayableCard(
        title = title,
        subtitle = subtitle,
        isPlaying = state.isPlaying,
        onClick = { navigationCommands.navigateTo(Routes.OfflinePlaylist) },
        onPlay = viewModel::play,
        onAddToQueue = viewModel::addToQueue,
        modifier = modifier,
        sharedElementKey = "offline_playlist_art",
        listMode = listMode,
        placeholderIcon = Iconsax.IconsaxDocumentDownload
    )
}
