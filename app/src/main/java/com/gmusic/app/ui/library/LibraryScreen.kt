package com.gmusic.app.ui.library

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.QueueMusic
import androidx.compose.material.icons.filled.Album
import androidx.compose.material.icons.filled.DownloadDone
import androidx.compose.material.icons.filled.Favorite
import androidx.compose.material.icons.filled.History
import androidx.compose.material.icons.filled.Person
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.gmusic.app.R
import com.gmusic.app.domain.model.Track

@Composable
fun LibraryScreen(
    onOpenLikedSongs: () -> Unit,
    onOpenPlaylists: () -> Unit,
    onOpenArtists: () -> Unit,
    onOpenAlbums: () -> Unit,
    onOpenDownloadedSongs: () -> Unit,
    onOpenPlaylist: (String) -> Unit = {},
    onOpenAlbum: (String, String) -> Unit = { _, _ -> },
    onPlayTrack: (Track, List<Track>) -> Unit = { _, _ -> },
    onOpenArtist: (String, String) -> Unit = { _, _ -> },
    onOpenHistory: () -> Unit = {},
    modifier: Modifier = Modifier,
    viewModel: LibraryViewModel = hiltViewModel()
) {
    val likedTracks by viewModel.likedTracks.collectAsStateWithLifecycle()
    val localPlaylists by viewModel.localPlaylists.collectAsStateWithLifecycle()
    val remotePlaylists by viewModel.remotePlaylists.collectAsStateWithLifecycle()
    val isLoggedIn by viewModel.isLoggedIn.collectAsStateWithLifecycle()
    val savedAlbums by viewModel.savedAlbums.collectAsStateWithLifecycle()
    val savedArtists by viewModel.savedArtists.collectAsStateWithLifecycle()
    val downloadedTracks by viewModel.downloadedTracks.collectAsStateWithLifecycle()

    LaunchedEffect(isLoggedIn) {
        if (isLoggedIn) {
            viewModel.syncRemoteLibrary()
        }
    }

    LazyColumn(
        modifier = modifier.fillMaxSize(),
        contentPadding = PaddingValues(start = 16.dp, end = 16.dp, top = 8.dp, bottom = 180.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp)
    ) {
        // Barra azioni in alto a destra (sync YT e cronologia) - Senza titolo "Libreria"
        item(key = "library_top_actions") {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(vertical = 4.dp),
                horizontalArrangement = Arrangement.End,
                verticalAlignment = Alignment.CenterVertically
            ) {
                if (isLoggedIn) {
                    IconButton(onClick = { viewModel.syncRemoteLibrary() }) {
                        Icon(
                            imageVector = Icons.Filled.Refresh,
                            contentDescription = stringResource(R.string.library_sync_yt),
                            tint = MaterialTheme.colorScheme.primary
                        )
                    }
                }
                IconButton(onClick = onOpenHistory) {
                    Icon(
                        imageVector = Icons.Filled.History,
                        contentDescription = stringResource(R.string.library_history_title),
                        tint = MaterialTheme.colorScheme.onBackground
                    )
                }
            }
        }

        // Card 1: Canzoni preferite
        item(key = "hub_liked_songs") {
            LibraryHubCard(
                title = stringResource(R.string.library_liked_songs),
                subtitle = stringResource(R.string.library_liked_subtitle, likedTracks.size),
                icon = Icons.Filled.Favorite,
                containerColor = MaterialTheme.colorScheme.primary,
                iconTint = MaterialTheme.colorScheme.onPrimary,
                onClick = onOpenLikedSongs
            )
        }

        // Card 2: Playlist
        item(key = "hub_playlists") {
            val totalPlaylists = if (isLoggedIn) remotePlaylists.size else localPlaylists.size
            LibraryHubCard(
                title = stringResource(R.string.filter_playlists),
                subtitle = stringResource(R.string.library_hub_playlists_subtitle, totalPlaylists),
                icon = Icons.AutoMirrored.Filled.QueueMusic,
                containerColor = MaterialTheme.colorScheme.primary,
                iconTint = MaterialTheme.colorScheme.onPrimary,
                onClick = onOpenPlaylists
            )
        }

        // Card 3: Artisti
        item(key = "hub_artists") {
            LibraryHubCard(
                title = stringResource(R.string.filter_artists),
                subtitle = stringResource(R.string.library_hub_artists_subtitle, savedArtists.size),
                icon = Icons.Filled.Person,
                containerColor = MaterialTheme.colorScheme.primary,
                iconTint = MaterialTheme.colorScheme.onPrimary,
                onClick = onOpenArtists
            )
        }

        // Card 4: Album
        item(key = "hub_albums") {
            LibraryHubCard(
                title = stringResource(R.string.filter_albums),
                subtitle = stringResource(R.string.library_hub_albums_subtitle, savedAlbums.size),
                icon = Icons.Filled.Album,
                containerColor = MaterialTheme.colorScheme.primary,
                iconTint = MaterialTheme.colorScheme.onPrimary,
                onClick = onOpenAlbums
            )
        }

        // Card 5: Canzoni scaricate
        item(key = "hub_downloads") {
            LibraryHubCard(
                title = stringResource(R.string.library_downloaded_songs),
                subtitle = stringResource(R.string.library_downloads_subtitle, downloadedTracks.size),
                icon = Icons.Filled.DownloadDone,
                containerColor = MaterialTheme.colorScheme.primary,
                iconTint = MaterialTheme.colorScheme.onPrimary,
                onClick = onOpenDownloadedSongs
            )
        }
    }
}
