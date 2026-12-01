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
    private var lyricsAndPaletteJob: Job? = null
    private var mixLoadJob: Job? = null
    private var lastProcessedTrackId: String? = null

    private val controllerBridge = PlayerControllerBridge(
        context = context,
        onControllerSnapshot = ::applyControllerSnapshot,
        onNeedRestoredQueueFallback = { _ ->
            val state = _uiState.value
            val progress = _progressState.value
            prepareRestoredQueueInController(
                queue = state.queue,
                index = state.currentQueueIndex,
                positionMs = progress.currentPositionMs,
                isPlaylistContext = state.isPlaylistContext
            )
        }
    )

    init {
        restoreSavedStateFromSettings()
        controllerBridge.connect()
        startProgressTicker()
    }

    private fun prepareRestoredQueueInController(
        queue: List<Track>,
        index: Int,
        positionMs: Long,
        isPlaylistContext: Boolean
    ): Boolean = controllerBridge.prepareRestoredQueueIfEmpty(
        queue = queue,
        index = index,
        positionMs = positionMs,
        isPlaylistContext = isPlaylistContext
    )

    private fun restoreSavedStateFromSettings() {
        viewModelScope.launch {
            val restored = statePersistence.restoreSavedState() ?: return@launch
            if (_uiState.value.currentTrack != null) return@launch
            val track = restored.queue[restored.index]
            val initialDurationMs = (track.durationSeconds * 1000L).coerceAtLeast(0L)
            _uiState.update { state ->
                if (state.currentTrack == null) {
                    state.copy(
                        currentTrack = track,
                        queue = restored.queue,
                        currentQueueIndex = restored.index,
                        isPlaylistContext = restored.isPlaylistContext
                    )
                } else state
            }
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
            prepareRestoredQueueInController(
                queue = restored.queue,
                index = restored.index,
                positionMs = restored.positionMs,
                isPlaylistContext = restored.isPlaylistContext
            )
        }
    }

    private fun persistStateToSettings(
        queue: List<Track>,
        index: Int,
        positionMs: Long,
        isPlaylistContext: Boolean = _uiState.value.isPlaylistContext
    ) {
        if (queue.isEmpty()) return
        viewModelScope.launch {
            statePersistence.saveState(queue, index, positionMs, isPlaylistContext)
        }
    }

    private fun applyControllerSnapshot(snapshot: ControllerSnapshot) {
        val track = snapshot.currentTrack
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
            var tickCount = 0
            while (isActive) {
                val polled = controllerBridge.pollProgressIfPlaying()
                if (polled != null) {
                    val (pos, rawDur) = polled
                    val dur = if (rawDur > 0L) rawDur else _progressState.value.durationMs
                    _progressState.value = PlaybackProgressState(
                        currentPositionMs = pos,
                        durationMs = dur.coerceAtLeast(0L)
                    )
                    tickCount++
                    if (tickCount % 16 == 0) {
                        val state = _uiState.value
                        persistStateToSettings(state.queue, state.currentQueueIndex, pos, state.isPlaylistContext)
                    }
                }
                delay(300L)
            }
        }
    }

    fun playTrackFromSearch(track: Track) {
        mixLoadJob?.cancel()
        persistStateToSettings(listOf(track), 0, 0L, isPlaylistContext = false)
        controllerBridge.playTrackFromSearch(track)
    }

    fun playMix(item: HomeShelfItem) {
        if (item.tracks.isNotEmpty()) {
            mixLoadJob?.cancel()
            playTrack(
                track = item.tracks.first(),
                queueContext = item.tracks,
                isPlaylistContext = true
            )
            return
        }
        if (item.id.isBlank()) return
        mixLoadJob?.cancel()
        mixLoadJob = viewModelScope.launch {
            val detail = withContext(Dispatchers.IO) {
                try {
                    musicRepository.fetchAlbumOrPlaylistDetail(item.id, item.title)
                } catch (_: Exception) {
                    null
                }
            }
            val tracks = detail?.tracks.orEmpty()
            if (tracks.isNotEmpty()) {
                playTrack(
                    track = tracks.first(),
                    queueContext = tracks,
                    isPlaylistContext = true
                )
            }
        }
    }

    fun playFromSearchQuery(query: String) {
        viewModelScope.launch {
            val direct = withContext(Dispatchers.IO) {
                musicRepository.searchSongs(query)
            }
            if (direct.isNotEmpty()) {
                playTrackFromSearch(direct.first())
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
                    playTrack(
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
                playTrackFromSearch(full.songs.first())
            }
        }
    }

    fun playFromVideoId(videoId: String) {
        viewModelScope.launch {
            val initialTrack = withContext(Dispatchers.IO) {
                musicRepository.resolveTrackById(videoId)
            } ?: Track(
                id = videoId,
                title = "YouTube Music",
                artistName = "...",
                thumbnailUrl = "https://i.ytimg.com/vi/$videoId/hqdefault.jpg"
            )
            playTrack(initialTrack, isPlaylistContext = false)
            _uiState.update { it.copy(isFullScreenPlayerOpen = true) }

            if (initialTrack.title == "YouTube Music" || initialTrack.artistName == "...") {
                val resolved = withContext(Dispatchers.IO) {
                    musicRepository.resolveTrackById(videoId)
                }
                if (resolved != null) {
                    _uiState.update { current ->
                        if (current.currentTrack?.id == videoId) {
                            current.copy(currentTrack = resolved)
                        } else current
                    }
                }
            }
        }
    }

    fun playFromPlaylistId(playlistId: String) {
        viewModelScope.launch {
            val detail = withContext(Dispatchers.IO) {
                musicRepository.fetchAlbumOrPlaylistDetail(playlistId, "Playlist")
            }
            if (detail.tracks.isNotEmpty()) {
                playTrack(
                    track = detail.tracks.first(),
                    queueContext = detail.tracks,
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
        val items = queueContext.ifEmpty { listOf(track) }
        val startIndex = items.indexOfFirst { it.id == track.id }.coerceAtLeast(0)
        persistStateToSettings(items, startIndex, 0L, isPlaylistContext = isPlaylistContext)
        controllerBridge.playTrack(
            track = track,
            queueContext = items,
            isArtistPlayback = isArtistPlayback,
            artistName = artistName,
            artistId = artistId,
            isPlaylistContext = isPlaylistContext
        )
    }

    fun playQueueIndex(index: Int) = controllerBridge.playQueueIndex(index)

    fun moveQueueItem(fromIndex: Int, toIndex: Int) = controllerBridge.moveQueueItem(fromIndex, toIndex)

    fun removeQueueItem(index: Int) = controllerBridge.removeQueueItem(index)

    fun togglePlayPause() = controllerBridge.togglePlayPause()

    fun seekTo(positionMs: Long) {
        val clamped = positionMs.coerceAtLeast(0L)
        controllerBridge.seekTo(clamped)
        _progressState.update { it.copy(currentPositionMs = clamped) }
    }

    fun skipNext() = controllerBridge.skipNext()

    fun skipPrevious() = controllerBridge.skipPrevious()

    fun stopAndDismiss() {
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
