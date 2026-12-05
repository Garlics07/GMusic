package com.gmusic.app.ui.search

import androidx.compose.runtime.Immutable
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.gmusic.app.data.download.OfflineDownloadController
import com.gmusic.app.data.repository.MusicRepository
import com.gmusic.app.domain.model.AlbumSummary
import com.gmusic.app.domain.model.ArtistSummary
import com.gmusic.app.domain.model.MoodGenreChip
import com.gmusic.app.domain.model.PlaylistSummary
import com.gmusic.app.domain.model.Track
import dagger.hilt.android.lifecycle.HiltViewModel
import javax.inject.Inject
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

enum class SearchFilter(val key: String) {
    ALL("all"),
    SONGS("songs"),
    ARTISTS("artists"),
    ALBUMS("albums"),
    PLAYLISTS("playlists")
}

@Immutable
data class SearchUiState(
    val query: String = "",
    val filter: SearchFilter = SearchFilter.ALL,
    val isLoading: Boolean = false,
    val hasSearched: Boolean = false,
    val suggestions: List<String> = emptyList(),
    val songResults: List<Track> = emptyList(),
    val artistResults: List<ArtistSummary> = emptyList(),
    val albumResults: List<AlbumSummary> = emptyList(),
    val playlistResults: List<PlaylistSummary> = emptyList(),
    val exploreCharts: List<Track> = emptyList(),
    val exploreMoods: List<MoodGenreChip> = emptyList()
)

@HiltViewModel
class SearchViewModel @Inject constructor(
    private val musicRepository: MusicRepository,
    private val offlineDownloadController: OfflineDownloadController
) : ViewModel() {

    private val _uiState = MutableStateFlow(SearchUiState())
    val uiState: StateFlow<SearchUiState> = _uiState.asStateFlow()

    val localPlaylists: StateFlow<List<PlaylistSummary>> = musicRepository.observeActivePlaylists()
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), emptyList())

    private var searchJob: Job? = null
    private var currentSearchSeq: Long = 0L
    private var lastCompletedQuery: String = ""
    private var lastCompletedFilter: SearchFilter? = null

    init {
        loadExploreCategories()
    }

    private fun loadExploreCategories() {
        viewModelScope.launch {
            try {
                val (charts, _, moods) = musicRepository.loadExploreItalyData()
                _uiState.update {
                    it.copy(
                        exploreCharts = charts,
                        exploreMoods = moods
                    )
                }
            } catch (_: Exception) {
            }
        }
    }

    fun onQueryChange(newQuery: String) {
        _uiState.update { it.copy(query = newQuery) }
        searchJob?.cancel()
        val clean = newQuery.trim()
        if (clean.length < 2) {
            currentSearchSeq++
            lastCompletedQuery = ""
            lastCompletedFilter = null
            _uiState.update {
                it.copy(
                    isLoading = false,
                    hasSearched = false,
                    suggestions = emptyList(),
                    songResults = emptyList(),
                    artistResults = emptyList(),
                    albumResults = emptyList(),
                    playlistResults = emptyList()
                )
            }
            return
        }
        val seq = ++currentSearchSeq
        searchJob = viewModelScope.launch {
            delay(280L)
            if (seq != currentSearchSeq) return@launch
            val liveSuggestions = try {
                musicRepository.getSearchSuggestions(clean)
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                emptyList()
            }
            if (seq != currentSearchSeq) return@launch
            _uiState.update { it.copy(suggestions = liveSuggestions) }
            executeSearch(seq, clean, _uiState.value.filter, saveHistory = false)
        }
    }

    fun onFilterChange(newFilter: SearchFilter) {
        if (_uiState.value.filter == newFilter) return
        _uiState.update { it.copy(filter = newFilter) }
        val clean = _uiState.value.query.trim()
        if (clean.length >= 2) {
            searchJob?.cancel()
            val seq = ++currentSearchSeq
            _uiState.update { it.copy(isLoading = true) }
            searchJob = viewModelScope.launch {
                executeSearch(seq, clean, newFilter, saveHistory = false)
            }
        }
    }

    fun onSubmitSearch(query: String = _uiState.value.query) {
        val clean = query.trim()
        if (clean.isEmpty()) return
        val activeFilter = _uiState.value.filter
        val alreadyLoadedSameQuery =
            clean == lastCompletedQuery &&
                activeFilter == lastCompletedFilter &&
                _uiState.value.hasSearched &&
                !_uiState.value.isLoading &&
                (
                    _uiState.value.songResults.isNotEmpty() ||
                        _uiState.value.playlistResults.isNotEmpty() ||
                        _uiState.value.artistResults.isNotEmpty() ||
                        _uiState.value.albumResults.isNotEmpty()
                    )
        if (alreadyLoadedSameQuery) {
            _uiState.update { it.copy(query = clean, suggestions = emptyList()) }
            viewModelScope.launch {
                runCatching { musicRepository.saveSearchQuery(clean) }
            }
            return
        }

        searchJob?.cancel()
        val seq = ++currentSearchSeq
        _uiState.update {
            it.copy(
                query = clean,
                suggestions = emptyList(),
                isLoading = true,
                hasSearched = false
            )
        }
        searchJob = viewModelScope.launch {
            executeSearch(seq, clean, activeFilter, saveHistory = true)
        }
    }

    private suspend fun executeSearch(
        seq: Long,
        cleanQuery: String,
        filter: SearchFilter,
        saveHistory: Boolean
    ) {
        if (seq != currentSearchSeq) return
        _uiState.update { it.copy(isLoading = true) }
        if (saveHistory) {
            runCatching { musicRepository.saveSearchQuery(cleanQuery) }
        }
        try {
            val result = musicRepository.searchAllCategories(cleanQuery, filter.key)
            if (seq != currentSearchSeq) return
            lastCompletedQuery = cleanQuery
            lastCompletedFilter = filter
            _uiState.update {
                it.copy(
                    isLoading = false,
                    hasSearched = true,
                    songResults = result.songs,
                    artistResults = result.artists,
                    albumResults = result.albums,
                    playlistResults = result.playlists
                )
            }
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            if (seq == currentSearchSeq) {
                _uiState.update { it.copy(isLoading = false, hasSearched = true) }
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
