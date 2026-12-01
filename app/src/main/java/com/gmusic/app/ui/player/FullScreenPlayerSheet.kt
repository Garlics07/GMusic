package com.gmusic.app.ui.player

import android.content.res.Configuration
import androidx.compose.animation.AnimatedVisibilityScope
import androidx.compose.animation.ExperimentalSharedTransitionApi
import androidx.compose.animation.SharedTransitionScope
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.displayCutoutPadding
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.gmusic.app.core.designsystem.GMusicShapes
import com.gmusic.app.core.designsystem.GMusicTypography
import com.gmusic.app.core.designsystem.rememberHarmonizedPlayerColorScheme
import com.gmusic.app.domain.model.PlaylistSummary
import com.gmusic.app.ui.components.AddToPlaylistDialog
import com.gmusic.app.ui.player.components.PlayerLandscapeLayout
import com.gmusic.app.ui.player.components.PlayerPortraitLayout
import com.gmusic.app.ui.player.components.QueueBottomSheetContent
import com.gmusic.app.ui.player.components.SyncedLyricsSheetContent
import kotlinx.coroutines.flow.StateFlow

@OptIn(ExperimentalMaterial3Api::class, ExperimentalSharedTransitionApi::class)
@Composable
fun FullScreenPlayerSheet(
    state: PlayerUiState,
    progressStateFlow: StateFlow<PlaybackProgressState>,
    activeDownloadsFlow: StateFlow<Map<String, Float>>,
    playlists: List<PlaylistSummary>,
    onClose: () -> Unit,
    onTogglePlayPause: () -> Unit,
    onSeekTo: (Long) -> Unit,
    onSkipNext: () -> Unit,
    onSkipPrevious: () -> Unit,
    onToggleShuffle: () -> Unit,
    onCycleRepeat: () -> Unit,
    onToggleLike: () -> Unit,
    onOpenQueue: () -> Unit,
    onCloseQueue: () -> Unit,
    onPlayQueueIndex: (Int) -> Unit,
    onMoveQueueItem: (Int, Int) -> Unit,
    onRemoveQueueItem: (Int) -> Unit,
    onOpenLyrics: () -> Unit,
    onCloseLyrics: () -> Unit,
    onAddCurrentToPlaylist: (String) -> Unit,
    onCreatePlaylistAndAddCurrent: (String) -> Unit,
    onDownloadCurrentTrack: (() -> Unit)? = null,
    sharedTransitionScope: SharedTransitionScope? = null,
    animatedVisibilityScope: AnimatedVisibilityScope? = null
) {
    val track = state.currentTrack ?: return
    val activeDownloads by activeDownloadsFlow.collectAsStateWithLifecycle()
    val isDownloadingCurrentTrack = activeDownloads.containsKey(track.id)
    val downloadProgressCurrentTrack = activeDownloads[track.id] ?: 0f

    var showAddToPlaylistDialog by remember { mutableStateOf(false) }

    val playerColorScheme = rememberHarmonizedPlayerColorScheme(
        seedColor = state.adaptiveArtworkColor
    )

    val configuration = LocalConfiguration.current
    val isLandscape = configuration.orientation == Configuration.ORIENTATION_LANDSCAPE

    MaterialTheme(
        colorScheme = playerColorScheme,
        typography = GMusicTypography,
        shapes = GMusicShapes
    ) {
        if (showAddToPlaylistDialog) {
            AddToPlaylistDialog(
                track = track,
                playlists = playlists,
                onSelectPlaylist = { plId, _ -> onAddCurrentToPlaylist(plId) },
                onCreateAndAdd = { title, _ -> onCreatePlaylistAndAddCurrent(title) },
                onDismiss = { showAddToPlaylistDialog = false }
            )
        }

        if (!isLandscape && state.isQueueSheetOpen) {
            ModalBottomSheet(
                onDismissRequest = onCloseQueue,
                sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true),
                containerColor = MaterialTheme.colorScheme.surface
            ) {
                QueueBottomSheetContent(
                    queue = state.queue,
                    currentIndex = state.currentQueueIndex,
                    accentColor = MaterialTheme.colorScheme.primary,
                    onPlayIndex = onPlayQueueIndex,
                    onMoveItem = onMoveQueueItem,
                    onRemoveItem = onRemoveQueueItem
                )
            }
        }

        if (!isLandscape && state.isLyricsSheetOpen && state.lyrics != null) {
            ModalBottomSheet(
                onDismissRequest = onCloseLyrics,
                sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true),
                containerColor = MaterialTheme.colorScheme.surface
            ) {
                val progressState = progressStateFlow.collectAsStateWithLifecycle()
                SyncedLyricsSheetContent(
                    lyrics = state.lyrics,
                    positionProvider = { progressState.value.currentPositionMs },
                    accentColor = MaterialTheme.colorScheme.primary,
                    onSeekTo = onSeekTo
                )
            }
        }

        val containerModifier = if (sharedTransitionScope != null && animatedVisibilityScope != null) {
            with(sharedTransitionScope) {
                Modifier.sharedBounds(
                    sharedContentState = rememberSharedContentState(key = "player_container"),
                    animatedVisibilityScope = animatedVisibilityScope
                )
            }
        } else Modifier

        Box(
            modifier = containerModifier
                .fillMaxSize()
                .background(
                    Brush.verticalGradient(
                        colors = listOf(
                            MaterialTheme.colorScheme.surfaceContainerHigh,
                            MaterialTheme.colorScheme.surface,
                            MaterialTheme.colorScheme.surfaceContainerLowest
                        )
                    )
                )
                .statusBarsPadding()
                .navigationBarsPadding()
                .displayCutoutPadding()
                .padding(
                    horizontal = if (isLandscape) 20.dp else 24.dp,
                    vertical = if (isLandscape) 8.dp else 14.dp
                )
        ) {
            if (isLandscape) {
                PlayerLandscapeLayout(
                    state = state,
                    track = track,
                    progressStateFlow = progressStateFlow,
                    onClose = onClose,
                    onOpenAddToPlaylist = { showAddToPlaylistDialog = true },
                    onTogglePlayPause = onTogglePlayPause,
                    onSeekTo = onSeekTo,
                    onSkipNext = onSkipNext,
                    onSkipPrevious = onSkipPrevious,
                    onToggleShuffle = onToggleShuffle,
                    onCycleRepeat = onCycleRepeat,
                    onToggleLike = onToggleLike,
                    onPlayQueueIndex = onPlayQueueIndex,
                    onMoveQueueItem = onMoveQueueItem,
                    onRemoveQueueItem = onRemoveQueueItem,
                    onDownloadCurrentTrack = onDownloadCurrentTrack,
                    isDownloadingCurrentTrack = isDownloadingCurrentTrack,
                    downloadProgressCurrentTrack = downloadProgressCurrentTrack,
                    sharedTransitionScope = sharedTransitionScope,
                    animatedVisibilityScope = animatedVisibilityScope
                )
            } else {
                PlayerPortraitLayout(
                    state = state,
                    track = track,
                    progressStateFlow = progressStateFlow,
                    onClose = onClose,
                    onOpenAddToPlaylist = { showAddToPlaylistDialog = true },
                    onTogglePlayPause = onTogglePlayPause,
                    onSeekTo = onSeekTo,
                    onSkipNext = onSkipNext,
                    onSkipPrevious = onSkipPrevious,
                    onToggleShuffle = onToggleShuffle,
                    onCycleRepeat = onCycleRepeat,
                    onToggleLike = onToggleLike,
                    onOpenQueue = onOpenQueue,
                    onOpenLyrics = onOpenLyrics,
                    onDownloadCurrentTrack = onDownloadCurrentTrack,
                    isDownloadingCurrentTrack = isDownloadingCurrentTrack,
                    downloadProgressCurrentTrack = downloadProgressCurrentTrack,
                    sharedTransitionScope = sharedTransitionScope,
                    animatedVisibilityScope = animatedVisibilityScope
                )
            }
        }
    }
}
