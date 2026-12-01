package com.gmusic.app.ui.root

import android.net.Uri
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.navigation.NavHostController
import androidx.navigation.NavType
import androidx.navigation.compose.NavHost
import androidx.navigation.compose.composable
import androidx.navigation.navArgument
import com.gmusic.app.R
import com.gmusic.app.ui.album.AlbumScreen
import com.gmusic.app.ui.artist.ArtistScreen
import com.gmusic.app.ui.auth.WebLoginScreen
import com.gmusic.app.ui.home.HomeScreen
import com.gmusic.app.ui.library.DownloadedSongsScreen
import com.gmusic.app.ui.library.HistoryScreen
import com.gmusic.app.ui.library.LibraryAlbumsScreen
import com.gmusic.app.ui.library.LibraryArtistsScreen
import com.gmusic.app.ui.library.LibraryPlaylistsScreen
import com.gmusic.app.ui.library.LibraryScreen
import com.gmusic.app.ui.library.LikedSongsScreen
import com.gmusic.app.ui.library.PlaylistDetailScreen
import com.gmusic.app.ui.player.PlayerViewModel
import com.gmusic.app.ui.search.SearchScreen
import com.gmusic.app.ui.settings.SettingsViewModel

@Composable
fun GMusicNavHost(
    navController: NavHostController,
    playerViewModel: PlayerViewModel,
    isLandscape: Boolean,
    contentStartPadding: Dp,
    contentEndPadding: Dp,
    onOpenSettings: () -> Unit,
    modifier: Modifier = Modifier
) {
    val navigateToAlbum: (String, String) -> Unit = remember(navController) {
        { id, title ->
            navController.navigate("album/${Uri.encode(id)}?title=${Uri.encode(title)}")
        }
    }
    val navigateToArtist: (String, String) -> Unit = remember(navController) {
        { id, name ->
            navController.navigate("artist/${Uri.encode(id)}?name=${Uri.encode(name)}")
        }
    }
    var lastNavTime by remember { mutableLongStateOf(0L) }
    val navigateFromLibrary: (String) -> Unit = remember(navController) {
        { route ->
            val now = System.currentTimeMillis()
            if (now - lastNavTime > 300L) {
                lastNavTime = now
                navController.navigate(route) {
                    popUpTo(TopLevelDestination.LIBRARY.route) {
                        inclusive = false
                    }
                    launchSingleTop = true
                }
            }
        }
    }

    val subScreenModifier = Modifier
        .statusBarsPadding()
        .padding(
            start = if (isLandscape) contentStartPadding else 0.dp,
            end = if (isLandscape) contentEndPadding else 0.dp
        )

    NavHost(
        navController = navController,
        startDestination = TopLevelDestination.HOME.route,
        modifier = modifier.fillMaxSize(),
        enterTransition = { fadeIn(animationSpec = tween(150)) },
        exitTransition = { fadeOut(animationSpec = tween(150)) },
        popEnterTransition = { fadeIn(animationSpec = tween(150)) },
        popExitTransition = { fadeOut(animationSpec = tween(150)) }
    ) {
        composable(TopLevelDestination.HOME.route) {
            HomeScreen(
                onOpenSettings = onOpenSettings,
                onOpenLikedSongs = { navController.navigate("liked_songs") },
                onOpenPlaylist = { playlistId ->
                    navController.navigate("playlist/${Uri.encode(playlistId)}")
                },
                onPlaySeedTrack = playerViewModel::playTrackFromSearch,
                onPlayMixItem = playerViewModel::playMix,
                onNavigateToArtist = navigateToArtist,
                onNavigateToAlbum = navigateToAlbum,
                contentStartPadding = contentStartPadding,
                contentEndPadding = contentEndPadding
            )
        }
        composable(TopLevelDestination.SEARCH.route) {
            SearchScreen(
                onPlayTrack = { track, queue ->
                    playerViewModel.playTrack(track, queue, isPlaylistContext = false)
                },
                onPlaySearchTrack = playerViewModel::playTrackFromSearch,
                onNavigateToArtist = navigateToArtist,
                onNavigateToAlbum = navigateToAlbum,
                modifier = subScreenModifier
            )
        }
        composable(TopLevelDestination.LIBRARY.route) {
            LibraryScreen(
                onOpenLikedSongs = { navigateFromLibrary("liked_songs") },
                onOpenPlaylists = { navigateFromLibrary("library_playlists") },
                onOpenArtists = { navigateFromLibrary("library_artists") },
                onOpenAlbums = { navigateFromLibrary("library_albums") },
                onOpenDownloadedSongs = { navigateFromLibrary("downloaded_songs") },
                onOpenPlaylist = { playlistId ->
                    navigateFromLibrary("playlist/${Uri.encode(playlistId)}")
                },
                onOpenAlbum = navigateToAlbum,
                onPlayTrack = { track, queue ->
                    playerViewModel.playTrack(track, queue, isPlaylistContext = true)
                },
                onOpenArtist = navigateToArtist,
                onOpenHistory = { navigateFromLibrary("history") },
                modifier = subScreenModifier
            )
        }
        composable("library_playlists") {
            LibraryPlaylistsScreen(
                onBack = { navController.popBackStack() },
                onOpenPlaylist = { playlistId ->
                    navController.navigate("playlist/${Uri.encode(playlistId)}")
                },
                modifier = subScreenModifier
            )
        }
        composable("library_artists") {
            LibraryArtistsScreen(
                onBack = { navController.popBackStack() },
                onOpenArtist = navigateToArtist,
                modifier = subScreenModifier
            )
        }
        composable("library_albums") {
            LibraryAlbumsScreen(
                onBack = { navController.popBackStack() },
                onOpenAlbum = navigateToAlbum,
                modifier = subScreenModifier
            )
        }
        composable("history") {
            HistoryScreen(
                onBack = { navController.popBackStack() },
                onPlayTrack = { track, queue ->
                    playerViewModel.playTrack(track, queue, isPlaylistContext = false)
                },
                onNavigateToArtist = navigateToArtist,
                onNavigateToAlbum = navigateToAlbum,
                modifier = subScreenModifier
            )
        }
        composable("liked_songs") {
            LikedSongsScreen(
                onBack = { navController.popBackStack() },
                onPlayTrack = { track, queue ->
                    playerViewModel.playTrack(track, queue, isPlaylistContext = true)
                },
                onNavigateToArtist = navigateToArtist,
                onNavigateToAlbum = navigateToAlbum,
                modifier = subScreenModifier
            )
        }
        composable("downloaded_songs") {
            DownloadedSongsScreen(
                onBack = { navController.popBackStack() },
                onPlayTrack = { track, queue ->
                    playerViewModel.playTrack(track, queue, isPlaylistContext = true)
                },
                onNavigateToArtist = navigateToArtist,
                onNavigateToAlbum = navigateToAlbum,
                modifier = subScreenModifier
            )
        }
        composable(
            route = "playlist/{playlistId}",
            arguments = listOf(navArgument("playlistId") { type = NavType.StringType })
        ) { backStackEntry ->
            val plId = backStackEntry.arguments?.getString("playlistId") ?: return@composable
            PlaylistDetailScreen(
                playlistId = plId,
                onBack = { navController.popBackStack() },
                onPlayTrack = { track, queue ->
                    playerViewModel.playTrack(track, queue, isPlaylistContext = true)
                },
                onNavigateToArtist = navigateToArtist,
                onNavigateToAlbum = navigateToAlbum,
                modifier = subScreenModifier
            )
        }
        composable(
            route = "album/{albumId}?title={title}",
            arguments = listOf(
                navArgument("albumId") { type = NavType.StringType },
                navArgument("title") { type = NavType.StringType; defaultValue = "Album" }
            )
        ) { backStackEntry ->
            val albId = backStackEntry.arguments?.getString("albumId") ?: return@composable
            val defaultAlbum = stringResource(R.string.filter_albums)
            val title = backStackEntry.arguments?.getString("title")?.takeIf { it.isNotBlank() } ?: defaultAlbum
            AlbumScreen(
                albumId = albId,
                titleHint = title,
                onBack = { navController.popBackStack() },
                onPlayTrack = { track, queue ->
                    playerViewModel.playTrack(track, queue, isPlaylistContext = true)
                },
                onNavigateToArtist = navigateToArtist,
                modifier = subScreenModifier
            )
        }
        composable(
            route = "artist/{artistId}?name={name}",
            arguments = listOf(
                navArgument("artistId") { type = NavType.StringType },
                navArgument("name") { type = NavType.StringType; defaultValue = "" }
            )
        ) { backStackEntry ->
            val artId = backStackEntry.arguments?.getString("artistId") ?: return@composable
            val defaultArtist = stringResource(R.string.filter_artists)
            val name = backStackEntry.arguments?.getString("name")?.takeIf { it.isNotBlank() } ?: defaultArtist
            ArtistScreen(
                artistId = artId,
                nameHint = name,
                onBack = { navController.popBackStack() },
                onPlayTrack = { track, queue ->
                    playerViewModel.playTrack(
                        track = track,
                        queueContext = queue,
                        isArtistPlayback = true,
                        artistName = name,
                        artistId = artId,
                        isPlaylistContext = true
                    )
                },
                onPlaySingleTrack = playerViewModel::playTrackFromSearch,
                onNavigateToAlbum = navigateToAlbum,
                onNavigateToArtist = navigateToArtist,
                modifier = subScreenModifier
            )
        }
        composable("web_login") {
            val settingsVm: SettingsViewModel = hiltViewModel()
            WebLoginScreen(
                onCookiesExtracted = { cookies, visitor ->
                    settingsVm.saveManualCookie(cookies, visitor)
                    navController.popBackStack()
                },
                onBack = { navController.popBackStack() },
                modifier = subScreenModifier
            )
        }
    }
}
