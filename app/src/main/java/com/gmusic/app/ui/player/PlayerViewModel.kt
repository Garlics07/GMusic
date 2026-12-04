package com.gmusic.app.ui.player

import android.content.Context
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.gmusic.app.data.download.OfflineDownloadController
import com.gmusic.app.data.lyrics.LyricsRepository
import com.gmusic.app.data.repository.MusicRepository
import com.gmusic.app.domain.model.HomeShelfItem
import com.gmusic.app.domain.model.PlaylistSummary
import com.gmusic.app.domain.model.Track
import com.gmusic.app.playback.service.PlaybackEventBus
import com.gmusic.app.playback.service.PlaybackUiEvent
import dagger.hilt.android.lifecycle.HiltViewModel
import dagger.hilt.android.qualifiers.ApplicationContext
import javax.inject.Inject
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

@HiltViewModel
class PlayerViewModel @Inject constructor(
    @ApplicationContext context: Context,
    private val musicRepository: MusicRepository,
    private val lyricsRepository: LyricsRepository,
    private val offlineDownloadController: OfflineDownloadController,
    private val statePersistence: PlayerStatePersistence,
    private val artworkPaletteExtractor: ArtworkPaletteExtractor,
    playbackEventBus: PlaybackEventBus
) : ViewModel() {

    private val _uiState = MutableStateFlow(PlayerUiState())
    val uiState: StateFlow<PlayerUiState> = _uiState.asStateFlow()

    private val _progressState = MutableStateFlow(PlaybackProgressState())
    val progressState: StateFlow<PlaybackProgressState> = _progressState.asStateFlow()

    val uiEvents: SharedFlow<PlaybackUiEvent> = playbackEventBus.events

    val localPlaylists: StateFlow<List<PlaylistSummary>> = musicRepository.observeActivePlaylists()
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), emptyList())

    val activeDownloads: StateFlow<Map<String, Float>> = offlineDownloadController.downloadProgress

    private var likeObserverJob: Job? = null
    private var observedLikeTrackId: String? = null
    private var lyricsAndPaletteJob: Job? = null
    private var activePlayResolutionJob: Job? = null
    private var lastProcessedTrackId: String? = null
    private var isDismissed: Boolean = false

    private val controllerBridge = PlayerControllerBridge(
        context = context,
        onControllerSnapshot = ::applyControllerSnapshot
    )

    init {
        restoreSavedStateFromSettings()
        controllerBridge.connect()
        startProgressTicker()
    }

    private fun restoreSavedStateFromSettings() {
        viewModelScope.launch {
            val restored = statePersistence.restoreSavedState() ?: return@launch
            if (isDismissed || _uiState.value.currentTrack != null) return@launch
            val track = restored.queue[restored.index]
            val initialDurationMs = (track.durationSeconds * 1000L).coerceAtLeast(0L)
            var applied = false
            _uiState.update { state ->
                if (!isDismissed && state.currentTrack == null) {
                    applied = true
                    state.copy(
                        currentTrack = track,
                        queue = restored.queue,
                        currentQueueIndex = restored.index,
                        isPlaylistContext = restored.isPlaylistContext
                    )
                } else state
            }
            if (!applied) return@launch
            _progressState.update {
                PlaybackProgressState(
                    currentPositionMs = restored.positionMs,
                    durationMs = initialDurationMs
                )
            }
            observeTrackLikeState(track.id)
            if (lastProcessedTrackId != track.id) {
                lastProcessedTrackId = track.id
                loadLyricsAndPalette(track)
            }
        }
    }

    private fun applyControllerSnapshot(snapshot: ControllerSnapshot) {
        val track = snapshot.currentTrack
        if (track != null) {
            isDismissed = false
        }
        _uiState.update { old ->
            old.copy(
                currentTrack = track?.copy(
                    isLiked = old.currentTrack?.takeIf { it.id == track.id }?.isLiked ?: false
                ),
                queue = snapshot.queue,
                currentQueueIndex = snapshot.currentQueueIndex,
                isPlaying = snapshot.isPlaying,
                isBuffering = snapshot.isBuffering,
                shuffleEnabled = snapshot.shuffleEnabled,
                repeatMode = snapshot.repeatMode,
                isPlaylistContext = snapshot.isPlaylistContext
            )
        }
        _progressState.value = PlaybackProgressState(
            currentPositionMs = snapshot.currentPositionMs,
            durationMs = snapshot.durationMs
        )

        if (track != null) {
            observeTrackLikeState(track.id)
            if (lastProcessedTrackId != track.id) {
                lastProcessedTrackId = track.id
                loadLyricsAndPalette(track)
            }
        } else {
            likeObserverJob?.cancel()
            observedLikeTrackId = null
            lyricsAndPaletteJob?.cancel()
            lastProcessedTrackId = null
        }
    }

    private fun loadLyricsAndPalette(track: Track) {
        lyricsAndPaletteJob?.cancel()
        _uiState.update { it.copy(lyrics = null, isLyricsSheetOpen = false) }
        lyricsAndPaletteJob = viewModelScope.launch {
            launch {
                val extractedColor = artworkPaletteExtractor.extractAccessibleColor(track.thumbnailUrl)
                _uiState.update { it.copy(adaptiveArtworkColor = extractedColor) }
            }
            launch {
                val trackLyrics = lyricsRepository.getLyricsForTrack(track)
                _uiState.update { state ->
                    if (state.currentTrack?.id == track.id) {
                        state.copy(lyrics = trackLyrics)
                    } else state
                }
            }
        }
    }

    private fun observeTrackLikeState(trackId: String) {
        if (observedLikeTrackId == trackId) return
        observedLikeTrackId = trackId
        likeObserverJob?.cancel()
        likeObserverJob = viewModelScope.launch {
            val cur = _uiState.value.currentTrack
            if (cur == null ||
                cur.title == "Brano sconosciuto" ||
                cur.artistName == "Artista sconosciuto" ||
                cur.artistName == "Artista" ||
                cur.albumTitle.isNullOrBlank()
            ) {
                launch {
                    musicRepository.resolveTrackById(trackId)
                }
            }
            musicRepository.observeTrackById(trackId).collectLatest { dbTrack ->
                if (dbTrack != null) {
                    _uiState.update { state ->
                        if (state.currentTrack?.id == trackId) {
                            val updatedTrack = state.currentTrack.copy(
                                title = if (dbTrack.title != "Brano sconosciuto" && dbTrack.title.isNotBlank()) dbTrack.title else state.currentTrack.title,
                                artistName = if (dbTrack.artistName != "Artista sconosciuto" && dbTrack.artistName.isNotBlank()) dbTrack.artistName else state.currentTrack.artistName,
                                artistId = dbTrack.artistId ?: state.currentTrack.artistId,
                                albumTitle = dbTrack.albumTitle ?: state.currentTrack.albumTitle,
                                albumId = dbTrack.albumId ?: state.currentTrack.albumId,
                                thumbnailUrl = dbTrack.thumbnailUrl.ifBlank { state.currentTrack.thumbnailUrl },
                                isLiked = dbTrack.isLiked,
                                isDownloaded = dbTrack.isDownloaded
                            )
                            val updatedQueue = state.queue.map { q ->
                                if (q.id == trackId) updatedTrack else q
                            }
                            state.copy(
                                currentTrack = updatedTrack,
                                queue = updatedQueue
                            )
                        } else state
                    }
                }
            }
        }
    }

    private fun startProgressTicker() {
        viewModelScope.launch {
            combine(
                uiState.map { it.isPlaying }.distinctUntilChanged(),
                _progressState.subscriptionCount.map { it > 0 }.distinctUntilChanged()
            ) { isPlaying, hasSubscribers ->
                isPlaying && hasSubscribers
            }
                .distinctUntilChanged()
                .collectLatest { shouldTick ->
                    if (!shouldTick) return@collectLatest
                    while (isActive) {
                        val polled = controllerBridge.pollProgressIfPlaying()
                        if (polled != null) {
                            val (pos, rawDur) = polled
                            val dur = if (rawDur > 0L) rawDur else _progressState.value.durationMs
                            _progressState.value = PlaybackProgressState(
                                currentPositionMs = pos,
                                durationMs = dur.coerceAtLeast(0L)
                            )
                        }
                        delay(300L)
                    }
                }
        }
    }

    fun playTrackFromSearch(track: Track) {
        activePlayResolutionJob?.cancel()
        isDismissed = false
        controllerBridge.playTrackFromSearch(track)
    }

    fun playMix(item: HomeShelfItem) {
        if (item.tracks.isNotEmpty()) {
            activePlayResolutionJob?.cancel()
            playTrack(
                track = item.tracks.first(),
                queueContext = item.tracks,
                isPlaylistContext = true
            )
            return
        }
        if (item.id.isBlank()) return
        activePlayResolutionJob?.cancel()
        activePlayResolutionJob = viewModelScope.launch {
            val detail = withContext(Dispatchers.IO) {
                try {
                    musicRepository.fetchAlbumOrPlaylistDetail(item.id, item.title)
                } catch (_: Exception) {
                    null
                }
            }
            val tracks = detail?.tracks.orEmpty()
            if (tracks.isNotEmpty()) {
                isDismissed = false
                controllerBridge.playTrack(
                    track = tracks.first(),
                    queueContext = tracks,
                    isArtistPlayback = false,
                    artistName = null,
                    artistId = null,
                    isPlaylistContext = true
                )
            }
        }
    }

    fun playFromSearchQuery(query: String) {
        activePlayResolutionJob?.cancel()
        activePlayResolutionJob = viewModelScope.launch {
            val direct = withContext(Dispatchers.IO) {
                musicRepository.searchSongs(query)
            }
            if (direct.isNotEmpty()) {
                isDismissed = false
                controllerBridge.playTrackFromSearch(direct.first())
                return@launch
            }
            val full = withContext(Dispatchers.IO) {
                musicRepository.searchAllCategories(query)
            }
            if (full.artists.isNotEmpty()) {
                val art = full.artists.first()
                val artistTracks = withContext(Dispatchers.IO) {
                    musicRepository.fetchArtistDetail(art.id, art.name).popularTracks
                }
                if (artistTracks.isNotEmpty()) {
                    isDismissed = false
                    controllerBridge.playTrack(
                        track = artistTracks.first(),
                        queueContext = artistTracks,
                        isArtistPlayback = true,
                        artistName = art.name,
                        artistId = art.id,
                        isPlaylistContext = true
                    )
                    return@launch
                }
            }
            if (full.songs.isNotEmpty()) {
                isDismissed = false
                controllerBridge.playTrackFromSearch(full.songs.first())
            }
        }
    }

    fun playFromVideoId(videoId: String) {
        activePlayResolutionJob?.cancel()
        activePlayResolutionJob = viewModelScope.launch {
            val initialTrack = withContext(Dispatchers.IO) {
                musicRepository.resolveTrackById(videoId)
            } ?: Track(
                id = videoId,
                title = "YouTube Music",
                artistName = "...",
                thumbnailUrl = "https://i.ytimg.com/vi/$videoId/hqdefault.jpg"
            )
            isDismissed = false
            controllerBridge.playTrack(
                track = initialTrack,
                queueContext = listOf(initialTrack),
                isArtistPlayback = false,
                artistName = null,
                artistId = null,
                isPlaylistContext = false
            )
            _uiState.update { it.copy(isFullScreenPlayerOpen = true) }
        }
    }

    fun playFromPlaylistId(playlistId: String) {
        activePlayResolutionJob?.cancel()
        activePlayResolutionJob = viewModelScope.launch {
            val detail = withContext(Dispatchers.IO) {
                musicRepository.fetchAlbumOrPlaylistDetail(playlistId, "Playlist")
            }
            if (detail.tracks.isNotEmpty()) {
                isDismissed = false
                controllerBridge.playTrack(
                    track = detail.tracks.first(),
                    queueContext = detail.tracks,
                    isArtistPlayback = false,
                    artistName = null,
                    artistId = null,
                    isPlaylistContext = true
                )
                _uiState.update { it.copy(isFullScreenPlayerOpen = true) }
            }
        }
    }

    fun playTrack(
        track: Track,
        queueContext: List<Track> = listOf(track),
        isArtistPlayback: Boolean = false,
        artistName: String? = null,
        artistId: String? = null,
        isPlaylistContext: Boolean = false
    ) {
        activePlayResolutionJob?.cancel()
        isDismissed = false
        val items = queueContext.ifEmpty { listOf(track) }
        controllerBridge.playTrack(
            track = track,
            queueContext = items,
            isArtistPlayback = isArtistPlayback,
            artistName = artistName,
            artistId = artistId,
            isPlaylistContext = isPlaylistContext
        )
    }

    fun playQueueIndex(index: Int) {
        isDismissed = false
        controllerBridge.playQueueIndex(index)
    }

    fun moveQueueItem(fromIndex: Int, toIndex: Int) = controllerBridge.moveQueueItem(fromIndex, toIndex)

    fun removeQueueItem(index: Int) = controllerBridge.removeQueueItem(index)

    fun togglePlayPause() {
        val state = _uiState.value
        val track = state.currentTrack
        if (!controllerBridge.hasMediaItems() && track != null) {
            playTrack(
                track = track,
                queueContext = state.queue.ifEmpty { listOf(track) },
                isPlaylistContext = state.isPlaylistContext
            )
            return
        }
        controllerBridge.togglePlayPause()
    }

    fun seekTo(positionMs: Long) {
        val clamped = positionMs.coerceAtLeast(0L)
        controllerBridge.seekTo(clamped)
        _progressState.update { it.copy(currentPositionMs = clamped) }
    }

    fun skipNext() = controllerBridge.skipNext()

    fun skipPrevious() = controllerBridge.skipPrevious()

    fun stopAndDismiss() {
        isDismissed = true
        activePlayResolutionJob?.cancel()
        likeObserverJob?.cancel()
        observedLikeTrackId = null
        lyricsAndPaletteJob?.cancel()
        lastProcessedTrackId = null
        _uiState.update {
            it.copy(
                currentTrack = null,
                queue = emptyList(),
                isPlaying = false,
                isFullScreenPlayerOpen = false,
                isQueueSheetOpen = false,
                isLyricsSheetOpen = false
            )
        }
        _progressState.value = PlaybackProgressState()
        viewModelScope.launch {
            statePersistence.clearState()
        }
        controllerBridge.stopAndDismiss()
    }

    fun toggleShuffle() = controllerBridge.toggleShuffle()

    fun cycleRepeatMode() = controllerBridge.cycleRepeatMode(_uiState.value.isPlaylistContext)

    fun toggleCurrentTrackLike() {
        val current = _uiState.value.currentTrack ?: return
        viewModelScope.launch {
            val liked = musicRepository.toggleLike(current)
            _uiState.update { state ->
                state.copy(currentTrack = state.currentTrack?.copy(isLiked = liked))
            }
        }
    }

    fun addCurrentTrackToPlaylist(playlistId: String) {
        val current = _uiState.value.currentTrack ?: return
        viewModelScope.launch {
            musicRepository.addTrackToPlaylist(playlistId, current)
        }
    }

    fun createPlaylistAndAddCurrent(title: String) {
        val current = _uiState.value.currentTrack ?: return
        viewModelScope.launch {
            val id = musicRepository.createPlaylist(title)
            musicRepository.addTrackToPlaylist(id, current)
        }
    }

    fun downloadCurrentTrack() {
        val current = _uiState.value.currentTrack ?: return
        offlineDownloadController.downloadTrack(current)
    }

    fun setQueueSheetOpen(open: Boolean) {
        _uiState.update { it.copy(isQueueSheetOpen = open) }
    }

    fun setLyricsSheetOpen(open: Boolean) {
        _uiState.update { it.copy(isLyricsSheetOpen = open) }
    }

    fun openFullScreenPlayer() {
        if (_uiState.value.currentTrack != null) {
            _uiState.update { it.copy(isFullScreenPlayerOpen = true) }
        }
    }

    fun closeFullScreenPlayer() {
        _uiState.update {
            it.copy(
                isFullScreenPlayerOpen = false,
                isQueueSheetOpen = false,
                isLyricsSheetOpen = false
            )
        }
    }

    override fun onCleared() {
        controllerBridge.release()
        super.onCleared()
    }
}
