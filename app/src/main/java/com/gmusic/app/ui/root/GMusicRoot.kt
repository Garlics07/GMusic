package com.gmusic.app.ui.root

import android.content.Context
import android.content.res.Configuration
import android.os.Build
import android.view.Surface as AndroidSurface
import android.view.WindowManager
import androidx.activity.compose.BackHandler
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.ExperimentalSharedTransitionApi
import androidx.compose.animation.SharedTransitionLayout
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Surface
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.navigation.compose.currentBackStackEntryAsState
import androidx.navigation.compose.rememberNavController
import com.gmusic.app.R
import com.gmusic.app.playback.service.PlaybackUiEvent
import com.gmusic.app.ui.player.FullScreenPlayerSheet
import com.gmusic.app.ui.player.PlayerViewModel
import com.gmusic.app.ui.settings.SettingsModalBottomSheet

@OptIn(ExperimentalSharedTransitionApi::class)
@Composable
fun GMusicRoot(
    playerViewModel: PlayerViewModel = hiltViewModel()
) {
    val navController = rememberNavController()
    val snackbarHostState = remember { SnackbarHostState() }
    val navBackStackEntry by navController.currentBackStackEntryAsState()
    val currentRoute = navBackStackEntry?.destination?.route
    val playerState by playerViewModel.uiState.collectAsStateWithLifecycle()
    val context = LocalContext.current
    val configuration = LocalConfiguration.current
    val isLandscape = configuration.orientation == Configuration.ORIENTATION_LANDSCAPE
    val displayRotation = remember(configuration) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            try {
                context.display?.rotation ?: AndroidSurface.ROTATION_0
            } catch (_: Throwable) {
                AndroidSurface.ROTATION_0
            }
        } else {
            @Suppress("DEPRECATION")
            (context.getSystemService(Context.WINDOW_SERVICE) as? WindowManager)?.defaultDisplay?.rotation ?: AndroidSurface.ROTATION_0
        }
    }
    val dockAlignment = when {
        !isLandscape -> Alignment.BottomCenter
        displayRotation == AndroidSurface.ROTATION_270 -> Alignment.CenterStart
        displayRotation == AndroidSurface.ROTATION_90 -> Alignment.CenterEnd
        else -> Alignment.BottomCenter
    }
    val contentStartPadding = when {
        !isLandscape -> 16.dp
        dockAlignment == Alignment.CenterStart -> 88.dp
        else -> 32.dp
    }
    val contentEndPadding = when {
        !isLandscape -> 16.dp
        dockAlignment == Alignment.CenterEnd -> 88.dp
        else -> 32.dp
    }
    var showSettingsModal by remember { mutableStateOf(false) }
    val onOpenSettings = remember { { showSettingsModal = true } }

    val onSelectTab: (TopLevelDestination) -> Unit = remember(navController) {
        { destination -> navigateToTopLevelTab(navController, destination) }
    }

    LaunchedEffect(Unit) {
        playerViewModel.uiEvents.collect { event ->
            when (event) {
                is PlaybackUiEvent.StreamErrorSkipped -> {
                    snackbarHostState.showSnackbar(
                        message = context.getString(R.string.error_stream_resolved_skip)
                    )
                }
            }
        }
    }

    val isFullPlayerOpen = playerState.isFullScreenPlayerOpen && playerState.currentTrack != null

    Surface(
        modifier = Modifier.fillMaxSize(),
        color = MaterialTheme.colorScheme.background
    ) {
        SharedTransitionLayout {
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .background(MaterialTheme.colorScheme.background)
            ) {
                // Keep GMusicNavHost permanently alive in composition so scroll positions and screen states
                // are never disposed or refetched when opening/closing the full-screen player.
                Scaffold(
                    modifier = Modifier.fillMaxSize(),
                    containerColor = Color.Transparent,
                    contentWindowInsets = WindowInsets(0, 0, 0, 0),
                    snackbarHost = { SnackbarHost(snackbarHostState) }
                ) { _ ->
                    GMusicNavHost(
                        navController = navController,
                        playerViewModel = playerViewModel,
                        isLandscape = isLandscape,
                        contentStartPadding = contentStartPadding,
                        contentEndPadding = contentEndPadding,
                        onOpenSettings = onOpenSettings
                    )
                }

                AnimatedVisibility(
                    visible = !isFullPlayerOpen,
                    enter = fadeIn(animationSpec = tween(220)),
                    exit = fadeOut(animationSpec = tween(180)),
                    modifier = Modifier.fillMaxSize()
                ) {
                    Box(modifier = Modifier.fillMaxSize()) {
                        GMusicNavigationChrome(
                            playerState = playerState,
                            progressStateFlow = playerViewModel.progressState,
                            currentRoute = currentRoute,
                            dockAlignment = dockAlignment,
                            isLandscape = isLandscape,
                            contentStartPadding = contentStartPadding,
                            contentEndPadding = contentEndPadding,
                            onSelectDestination = onSelectTab,
                            onTogglePlayPause = playerViewModel::togglePlayPause,
                            onToggleLike = playerViewModel::toggleCurrentTrackLike,
                            onSkipNext = playerViewModel::skipNext,
                            onSkipPrevious = playerViewModel::skipPrevious,
                            onDismissStop = playerViewModel::stopAndDismiss,
                            onOpenFullPlayer = playerViewModel::openFullScreenPlayer,
                            sharedTransitionScope = this@SharedTransitionLayout,
                            animatedVisibilityScope = this@AnimatedVisibility
                        )
                    }
                }

                if (showSettingsModal) {
                    SettingsModalBottomSheet(
                        onDismiss = { showSettingsModal = false },
                        onOpenWebLogin = {
                            showSettingsModal = false
                            navController.navigate("web_login")
                        }
                    )
                }

                AnimatedVisibility(
                    visible = isFullPlayerOpen,
                    enter = slideInVertically(
                        animationSpec = tween(280),
                        initialOffsetY = { it / 6 }
                    ) + fadeIn(animationSpec = tween(220)),
                    exit = slideOutVertically(
                        animationSpec = tween(240),
                        targetOffsetY = { it / 6 }
                    ) + fadeOut(animationSpec = tween(180)),
                    modifier = Modifier.fillMaxSize()
                ) {
                    val localPlaylists by playerViewModel.localPlaylists.collectAsStateWithLifecycle()
                    BackHandler {
                        playerViewModel.closeFullScreenPlayer()
                    }
                    FullScreenPlayerSheet(
                        state = playerState,
                        progressStateFlow = playerViewModel.progressState,
                        activeDownloadsFlow = playerViewModel.activeDownloads,
                        playlists = localPlaylists,
                        onClose = playerViewModel::closeFullScreenPlayer,
                        onTogglePlayPause = playerViewModel::togglePlayPause,
                        onSeekTo = playerViewModel::seekTo,
                        onSkipNext = playerViewModel::skipNext,
                        onSkipPrevious = playerViewModel::skipPrevious,
                        onToggleShuffle = playerViewModel::toggleShuffle,
                        onCycleRepeat = playerViewModel::cycleRepeatMode,
                        onToggleLike = playerViewModel::toggleCurrentTrackLike,
                        onOpenQueue = { playerViewModel.setQueueSheetOpen(true) },
                        onCloseQueue = { playerViewModel.setQueueSheetOpen(false) },
                        onPlayQueueIndex = playerViewModel::playQueueIndex,
                        onMoveQueueItem = playerViewModel::moveQueueItem,
                        onRemoveQueueItem = playerViewModel::removeQueueItem,
                        onOpenLyrics = { playerViewModel.setLyricsSheetOpen(true) },
                        onCloseLyrics = { playerViewModel.setLyricsSheetOpen(false) },
                        onAddCurrentToPlaylist = playerViewModel::addCurrentTrackToPlaylist,
                        onCreatePlaylistAndAddCurrent = playerViewModel::createPlaylistAndAddCurrent,
                        onDownloadCurrentTrack = playerViewModel::downloadCurrentTrack,
                        sharedTransitionScope = this@SharedTransitionLayout,
                        animatedVisibilityScope = this@AnimatedVisibility
                    )
                }
            }
        }
    }
}
