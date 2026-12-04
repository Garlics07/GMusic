package com.gmusic.app.ui.player

import androidx.compose.runtime.Immutable
import androidx.compose.ui.graphics.Color
import androidx.media3.common.Player
import com.gmusic.app.data.lyrics.TrackLyrics
import com.gmusic.app.domain.model.Track

@Immutable
data class PlaybackProgressState(
    val currentPositionMs: Long = 0L,
    val durationMs: Long = 0L
)

@Immutable
data class PlayerUiState(
    val currentTrack: Track? = null,
    val queue: List<Track> = emptyList(),
    val currentQueueIndex: Int = 0,
    val isPlaying: Boolean = false,
    val isBuffering: Boolean = false,
    val shuffleEnabled: Boolean = false,
    val repeatMode: Int = Player.REPEAT_MODE_OFF,
    val isPlaylistContext: Boolean = false,
    val isFullScreenPlayerOpen: Boolean = false,
    val lyrics: TrackLyrics? = null,
    val isQueueSheetOpen: Boolean = false,
    val isLyricsSheetOpen: Boolean = false,
    val adaptiveArtworkColor: Color? = null
)

internal data class PendingPlayRequest(
    val track: Track,
    val queueContext: List<Track>,
    val isArtistPlayback: Boolean = false,
    val artistName: String? = null,
    val artistId: String? = null,
    val isPlaylistContext: Boolean = false,
    val isSearchResult: Boolean = false
)
