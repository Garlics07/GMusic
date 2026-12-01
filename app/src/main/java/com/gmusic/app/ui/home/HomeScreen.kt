package com.gmusic.app.ui.home

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.pulltorefresh.PullToRefreshBox
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.gmusic.app.domain.model.HomeItemType
import com.gmusic.app.domain.model.HomeShelfItem
import com.gmusic.app.domain.model.Track
import com.gmusic.app.ui.components.AddToPlaylistDialog
import com.gmusic.app.ui.components.TrackOptionsBottomSheet
import com.gmusic.app.ui.home.components.HomeQuickAccessHeader
import com.gmusic.app.ui.home.components.HomeShelfSection
import com.gmusic.app.ui.home.components.ShimmerShelfSkeleton

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun HomeScreen(
    onOpenSettings: () -> Unit,
    onOpenLikedSongs: () -> Unit,
    onOpenPlaylist: (String) -> Unit,
    onPlaySeedTrack: (Track) -> Unit,
    onPlayMixItem: (HomeShelfItem) -> Unit,
    onNavigateToArtist: (String, String) -> Unit,
    onNavigateToAlbum: (String, String) -> Unit,
    contentStartPadding: Dp = 16.dp,
    contentEndPadding: Dp = 16.dp,
    modifier: Modifier = Modifier,
    viewModel: HomeViewModel = hiltViewModel()
) {
    val recentTracks by viewModel.recentTracks.collectAsStateWithLifecycle()
    val likedTracks by viewModel.likedTracks.collectAsStateWithLifecycle()
    val playlists by viewModel.playlists.collectAsStateWithLifecycle()
    val savedArtists by viewModel.savedArtists.collectAsStateWithLifecycle()
    val isLoggedIn by viewModel.isLoggedIn.collectAsStateWithLifecycle()
    val accountAvatarUrl by viewModel.accountAvatarUrl.collectAsStateWithLifecycle()
    val state by viewModel.uiState.collectAsStateWithLifecycle()
    val listState = rememberLazyListState()

    var selectedTrackForMenu by remember { mutableStateOf<Track?>(null) }
    var trackForPlaylistDialog by remember { mutableStateOf<Track?>(null) }

    // Infinite loading quando gli ultimi 3 scaffali diventano visibili
    val shouldLoadMore by remember {
        derivedStateOf {
            val layoutInfo = listState.layoutInfo
            val totalItems = layoutInfo.totalItemsCount
            val lastVisibleIndex = layoutInfo.visibleItemsInfo.lastOrNull()?.index ?: 0
            totalItems > 2 && lastVisibleIndex >= (totalItems - 3)
        }
    }

    LaunchedEffect(shouldLoadMore, state.isLoading, state.isRefreshing, state.canLoadMore) {
        if (shouldLoadMore && !state.isLoading && !state.isRefreshing && state.canLoadMore) {
            viewModel.loadNextPage()
        }
    }

    val backgroundColor = MaterialTheme.colorScheme.background

    PullToRefreshBox(
        isRefreshing = state.isRefreshing,
        onRefresh = viewModel::refresh,
        modifier = modifier.fillMaxSize()
    ) {
        LazyColumn(
            state = listState,
            modifier = Modifier
                .fillMaxSize()
                .background(backgroundColor),
            contentPadding = PaddingValues(bottom = 180.dp),
            verticalArrangement = Arrangement.spacedBy(24.dp)
        ) {
            // 1. Sezione superiore con griglia 3x2 + Top Bar
            item(key = "home_top_header_and_grid") {
                HomeQuickAccessHeader(
                    recentTracks = recentTracks,
                    likedTracks = likedTracks,
                    playlists = playlists,
                    savedArtists = savedArtists,
                    isLoggedIn = isLoggedIn,
                    accountAvatarUrl = accountAvatarUrl,
                    backgroundColor = backgroundColor,
                    contentStartPadding = contentStartPadding,
                    contentEndPadding = contentEndPadding,
                    onOpenSettings = onOpenSettings,
                    onOpenLikedSongs = onOpenLikedSongs,
                    onOpenPlaylist = onOpenPlaylist,
                    onPlaySeedTrack = onPlaySeedTrack,
                    onTrackLongClick = { selectedTrackForMenu = it },
                    onNavigateToArtist = onNavigateToArtist,
                    onNavigateToAlbum = onNavigateToAlbum
                )
            }

            // 2. Scaffali (Shelves) con copertine da 150dp, spaziatura 24dp
            items(
                items = state.sections,
                key = { section -> section.id.ifEmpty { section.title } }
            ) { section ->
                HomeShelfSection(
                    section = section,
                    contentStartPadding = contentStartPadding,
                    contentEndPadding = contentEndPadding,
                    onSongLongClick = { selectedTrackForMenu = it },
                    onItemClick = { item ->
                        when (item.type) {
                            HomeItemType.SONG -> {
                                val targetTrack = item.track ?: section.tracks.firstOrNull { it.id == item.id }
                                if (targetTrack != null) {
                                    onPlaySeedTrack(targetTrack)
                                }
                            }
                            HomeItemType.MIX -> {
                                onPlayMixItem(item)
                            }
                            HomeItemType.ALBUM -> {
                                onNavigateToAlbum(item.id, item.title)
                            }
                            HomeItemType.PLAYLIST -> {
                                if (item.id.startsWith("local_pl_")) {
                                    onOpenPlaylist(item.id)
                                } else {
                                    onNavigateToAlbum(item.id, item.title)
                                }
                            }
                            HomeItemType.ARTIST -> {
                                onNavigateToArtist(item.id, item.title)
                            }
                        }
                    }
                )
            }

            // Skeleton shimmer durante il caricamento iniziale o infinito
            if (state.isLoading) {
                items(count = 2, key = { "shimmer_shelf_$it" }) {
                    ShimmerShelfSkeleton()
                }
            }
        }

        selectedTrackForMenu?.let { track ->
            TrackOptionsBottomSheet(
                track = track,
                onDismiss = { selectedTrackForMenu = null },
                onPlay = {
                    selectedTrackForMenu = null
                    onPlaySeedTrack(track)
                },
                onToggleLike = viewModel::toggleLike,
                onAddToPlaylistRequest = {
                    selectedTrackForMenu = null
                    trackForPlaylistDialog = it
                },
                onDownloadRequest = viewModel::downloadTrack,
                onRemoveDownloadRequest = viewModel::removeDownload,
                onNavigateToArtist = onNavigateToArtist,
                onNavigateToAlbum = onNavigateToAlbum
            )
        }

        trackForPlaylistDialog?.let { selectedTrack ->
            AddToPlaylistDialog(
                track = selectedTrack,
                playlists = playlists,
                onSelectPlaylist = viewModel::addTrackToPlaylist,
                onCreateAndAdd = viewModel::createPlaylistAndAdd,
                onDismiss = { trackForPlaylistDialog = null }
            )
        }
    }
}
