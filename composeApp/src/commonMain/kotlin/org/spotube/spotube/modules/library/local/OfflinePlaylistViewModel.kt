package org.spotube.spotube.modules.library.local

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import org.spotube.spotube.core.audioplayer.AudioPlayerInterface
import org.spotube.spotube.core.audioplayer.AudioPlayerQueue
import org.spotube.spotube.core.audioplayer.PlayerState
import org.spotube.spotube.core.audioplayer.QueueCollectionEntry
import org.spotube.spotube.core.audioplayer.QueueEntry

const val OFFLINE_COLLECTION_ID = "offline_cached_tracks"

data class OfflinePlaylistUiState(
    val tracks: List<OfflineCachedTrack> = emptyList(),
    val totalBytes: Long = 0L,
    val isPlaying: Boolean = false
)

/** Backs the automatic Offline playlist: every track is a cached file, played directly. */
class OfflinePlaylistViewModel(
    private val repository: OfflinePlaylistRepository,
    private val audioPlayerQueue: AudioPlayerQueue,
    private val audioPlayer: AudioPlayerInterface
) : ViewModel() {
    private val playback = combine(
        audioPlayerQueue.currentCollectionEntryFlow,
        audioPlayer.playerStateFlow
    ) { collection, player -> collection to player }

    val uiState: StateFlow<OfflinePlaylistUiState> = combine(
        repository.tracks,
        repository.totalBytes,
        playback
    ) { tracks, totalBytes, playback ->
        OfflinePlaylistUiState(
            tracks = tracks,
            totalBytes = totalBytes,
            isPlaying = (playback.first as? QueueCollectionEntry.Playlist)?.id == OFFLINE_COLLECTION_ID &&
                playback.second == PlayerState.PLAYING
        )
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), OfflinePlaylistUiState())

    private fun OfflineCachedTrack.toQueueEntry() = QueueEntry.LocalTrack(
        name = title,
        artists = artists,
        duration = durationMs ?: 0L,
        album = album,
        url = path
    )

    private fun playTracks(tracks: List<OfflineCachedTrack>, startPosition: Int) {
        if (tracks.isEmpty()) return
        viewModelScope.launch {
            audioPlayerQueue.load(
                entries = tracks.map { it.toQueueEntry() },
                autoPlay = true,
                startPosition = startPosition,
                collectionEntry = QueueCollectionEntry.Playlist(OFFLINE_COLLECTION_ID)
            )
        }
    }

    fun play() {
        if (audioPlayerQueue.isPlaylistPlaying(OFFLINE_COLLECTION_ID)) {
            viewModelScope.launch {
                if (audioPlayer.playerStateFlow.value == PlayerState.PLAYING) audioPlayer.pause()
                else audioPlayer.play()
            }
            return
        }
        playTracks(uiState.value.tracks, 0)
    }

    fun playFrom(path: String) {
        val tracks = uiState.value.tracks
        val index = tracks.indexOfFirst { it.path == path }
        if (index >= 0) playTracks(tracks, index)
    }

    fun shufflePlay() = playTracks(uiState.value.tracks.shuffled(), 0)

    fun addToQueue() {
        val entries = uiState.value.tracks.map { it.toQueueEntry() }
        if (entries.isEmpty()) return
        viewModelScope.launch { audioPlayerQueue.addAllToQueue(entries) }
    }

    fun remove(path: String) {
        val trackId = uiState.value.tracks.firstOrNull { it.path == path }?.trackId ?: return
        viewModelScope.launch { repository.remove(trackId) }
    }
}
