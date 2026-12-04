package com.gmusic.app.ui.home

import androidx.compose.runtime.Immutable
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.gmusic.app.data.download.OfflineDownloadController
import com.gmusic.app.data.repository.MusicRepository
import com.gmusic.app.domain.model.ArtistSummary
import com.gmusic.app.domain.model.HomeSection
import com.gmusic.app.domain.model.PlaylistSummary
import com.gmusic.app.domain.model.Track
import com.gmusic.app.domain.model.toSongShelfItem
import dagger.hilt.android.lifecycle.HiltViewModel
import javax.inject.Inject
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

@Immutable
data class HomeUiState(
    val sections: List<HomeSection> = emptyList(),
    val isLoading: Boolean = false,
    val isRefreshing: Boolean = false,
    val currentPage: Int = 0,
    val canLoadMore: Boolean = true
)

@HiltViewModel
class HomeViewModel @Inject constructor(
    private val musicRepository: MusicRepository,
    private val offlineDownloadController: OfflineDownloadController
) : ViewModel() {

    val recentTracks: StateFlow<List<Track>> = musicRepository.observeRecentHistory(limit = 10)
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), emptyList())

    val playlists: StateFlow<List<PlaylistSummary>> = musicRepository.observeActivePlaylists()
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), emptyList())

    val savedArtists: StateFlow<List<ArtistSummary>> = musicRepository.observeSavedArtists()
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), emptyList())

    val isLoggedIn: StateFlow<Boolean> = musicRepository.isLoggedIn

    val accountAvatarUrl: StateFlow<String?> = musicRepository.accountAvatarUrl

    private val _uiState = MutableStateFlow(HomeUiState())
    val uiState: StateFlow<HomeUiState> = _uiState.asStateFlow()

    private var loadJob: Job? = null
    private var paginationJob: Job? = null

    init {
        loadNextPage()
        observeRecentTracksForHomeFeed()
    }

    private fun observeRecentTracksForHomeFeed() {
        viewModelScope.launch {
            recentTracks.collectLatest { recent ->
                if (recent.isNotEmpty()) {
                    _uiState.update { current ->
                        val hasRecentShelf = current.sections.any { it.id == "shelf_recent_carousel" }
                        val updatedSections = if (hasRecentShelf) {
                            current.sections.map { section ->
                                if (section.id == "shelf_recent_carousel") {
                                    section.copy(
                                        items = recent.take(10).map { it.toSongShelfItem() },
                                        tracks = recent.take(10)
                                    )
                                } else section
                            }
                        } else if (current.sections.isNotEmpty()) {
                            val mutable = current.sections.toMutableList()
                            val insertIdx = if (mutable.isNotEmpty() && mutable[0].id == "shelf_made_for_you") 1 else 0
                            mutable.add(
                                insertIdx,
                                HomeSection(
                                    id = "shelf_recent_carousel",
                                    title = "Riproduzioni recenti",
                                    isSongShelf = true,
                                    items = recent.take(10).map { it.toSongShelfItem() },
                                    tracks = recent.take(10)
                                )
                            )
                            mutable
                        } else {
                            current.sections
                        }
                        current.copy(sections = updatedSections)
                    }
                }
            }
        }
    }

    fun refresh() {
        if (_uiState.value.isRefreshing) return
        paginationJob?.cancel()
        paginationJob = null
        loadJob?.cancel()
        _uiState.update { it.copy(isRefreshing = true, isLoading = false) }
        loadJob = viewModelScope.launch {
            try {
                musicRepository.syncRemoteLibraryIfLoggedIn()
                val freshSections = musicRepository.buildHomeFeedSections(page = 0)
                _uiState.update {
                    it.copy(
                        sections = freshSections,
                        currentPage = 1,
                        canLoadMore = freshSections.isNotEmpty()
                    )
                }
            } catch (ce: CancellationException) {
                throw ce
            } catch (_: Exception) {
            } finally {
                _uiState.update {
                    it.copy(
                        isRefreshing = false,
                        isLoading = false
                    )
                }
            }
        }
    }

    fun loadNextPage() {
        val current = _uiState.value
        if (current.isLoading || current.isRefreshing || !current.canLoadMore) return
        val nextPage = current.currentPage
        paginationJob?.cancel()
        _uiState.update { it.copy(isLoading = true) }
        paginationJob = viewModelScope.launch {
            try {
                val newSections = musicRepository.buildHomeFeedSections(page = nextPage)
                _uiState.update { old ->
                    val merged = if (nextPage == 0) {
                        newSections
                    } else {
                        (old.sections + newSections).distinctBy { it.id.ifEmpty { it.title } }
                    }
                    old.copy(
                        sections = merged,
                        currentPage = nextPage + 1,
                        canLoadMore = newSections.isNotEmpty()
                    )
                }
            } catch (ce: CancellationException) {
                throw ce
            } catch (_: Exception) {
            } finally {
                _uiState.update { it.copy(isLoading = false) }
            }
        }
    }

    fun toggleLike(track: Track) {
        viewModelScope.launch {
            musicRepository.toggleLike(track)
        }
    }

    fun addTrackToPlaylist(playlistId: String, track: Track) {
        viewModelScope.launch {
            musicRepository.addTrackToPlaylist(playlistId, track)
        }
    }

    fun createPlaylistAndAdd(title: String, track: Track) {
        viewModelScope.launch {
            val id = musicRepository.createPlaylist(title)
            musicRepository.addTrackToPlaylist(id, track)
        }
    }

    fun downloadTrack(track: Track) {
        offlineDownloadController.downloadTrack(track)
    }

    fun removeDownload(track: Track) {
        offlineDownloadController.removeDownload(track.id)
    }
}
