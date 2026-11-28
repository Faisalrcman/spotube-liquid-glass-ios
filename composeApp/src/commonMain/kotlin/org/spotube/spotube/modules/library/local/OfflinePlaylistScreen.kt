package org.spotube.spotube.modules.library.local

import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.composeunstyled.Text
import org.jetbrains.compose.resources.stringResource
import org.koin.compose.viewmodel.koinViewModel
import org.spotube.spotube.resources.iconsax.Iconsax
import org.spotube.spotube.resources.iconsax.IconsaxDocumentDownload
import spotube.composeapp.generated.resources.Res
import spotube.composeapp.generated.resources.library_offline_description
import spotube.composeapp.generated.resources.library_offline_empty
import spotube.composeapp.generated.resources.library_offline_size_gb
import spotube.composeapp.generated.resources.library_offline_size_mb
import spotube.composeapp.generated.resources.library_offline_subtitle
import spotube.composeapp.generated.resources.library_offline_title

/** The automatic playlist of previously streamed songs, playable without a network connection. */
@Composable
fun OfflinePlaylistScreen(
    viewModel: OfflinePlaylistViewModel = koinViewModel()
) {
    val state by viewModel.uiState.collectAsStateWithLifecycle()
    val sizeLabel = formatCacheSize(state.totalBytes)

    LocalCollectionScreen(
        title = stringResource(Res.string.library_offline_title),
        description = stringResource(
            Res.string.library_offline_subtitle,
            state.tracks.size,
            sizeLabel
        ) + "\n" + stringResource(Res.string.library_offline_description),
        artwork = null,
        tracks = state.tracks,
        onPlay = viewModel::play,
        onShuffle = viewModel::shufflePlay,
        onAddToQueue = viewModel::addToQueue,
        onTrackClick = viewModel::playFrom,
        isPlaying = state.isPlaying,
        onRemoveTrack = viewModel::remove,
        placeholderIcon = Iconsax.IconsaxDocumentDownload,
        emptyContent = { Text(stringResource(Res.string.library_offline_empty)) }
    )
}

@Composable
internal fun formatCacheSize(bytes: Long): String {
    val gb = 1024L * 1024L * 1024L
    val mb = 1024L * 1024L
    return when {
        bytes >= gb -> stringResource(Res.string.library_offline_size_gb, bytes / gb.toFloat())
        bytes >= mb -> stringResource(Res.string.library_offline_size_mb, bytes / mb)
        else -> stringResource(Res.string.library_offline_size_mb, 0)
    }
}
