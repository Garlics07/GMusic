package com.gmusic.app.ui.home.components

import android.content.res.Configuration
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Favorite
import androidx.compose.material.icons.filled.Person
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import coil3.compose.AsyncImage
import com.gmusic.app.R
import com.gmusic.app.domain.model.ArtistSummary
import com.gmusic.app.domain.model.PlaylistSummary
import com.gmusic.app.domain.model.Track
import java.util.Calendar
import java.util.Random

private val CardShape = RoundedCornerShape(12.dp)
private val CoverShape = RoundedCornerShape(topStart = 12.dp, bottomStart = 12.dp)

private sealed interface QuickAccessGridEntry {
    data object LikedSongs : QuickAccessGridEntry
    data class RecentTrack(val track: Track) : QuickAccessGridEntry
    data class PlaylistEntry(val playlist: PlaylistSummary) : QuickAccessGridEntry
    data class ArtistEntry(val artist: ArtistSummary) : QuickAccessGridEntry
}

@Composable
fun HomeQuickAccessHeader(
    recentTracks: List<Track>,
    likedTracks: List<Track>,
    playlists: List<PlaylistSummary>,
    savedArtists: List<ArtistSummary>,
    isLoggedIn: Boolean,
    accountAvatarUrl: String?,
    backgroundColor: Color,
    contentStartPadding: Dp,
    contentEndPadding: Dp,
    onOpenSettings: () -> Unit,
    onOpenLikedSongs: () -> Unit,
    onOpenPlaylist: (String) -> Unit,
    onPlaySeedTrack: (Track) -> Unit,
    onTrackLongClick: (Track) -> Unit,
    onNavigateToArtist: (String, String) -> Unit,
    onNavigateToAlbum: (String, String) -> Unit
) {
    // Slot 1: Liked Songs, Slots 2-6: random mix of playlists, artists, and recent tracks
    val gridEntries = remember(recentTracks, likedTracks, playlists, savedArtists) {
        buildList {
            add(QuickAccessGridEntry.LikedSongs)
            val pool = mutableListOf<QuickAccessGridEntry>()
            playlists.take(6).forEach { pool.add(QuickAccessGridEntry.PlaylistEntry(it)) }
            savedArtists.take(6).forEach { pool.add(QuickAccessGridEntry.ArtistEntry(it)) }
            recentTracks.take(6).forEach { pool.add(QuickAccessGridEntry.RecentTrack(it)) }

            val shuffled = pool.shuffled(Random(System.currentTimeMillis() / 60000L))
            for (cand in shuffled) {
                if (size >= 6) break
                add(cand)
            }
            if (size < 6) {
                for (track in recentTracks) {
                    if (size >= 6) break
                    val entry = QuickAccessGridEntry.RecentTrack(track)
                    if (!contains(entry)) add(entry)
                }
            }
        }
    }
    val configuration = LocalConfiguration.current
    val isLandscape = configuration.orientation == Configuration.ORIENTATION_LANDSCAPE
    val gridColumns = if (isLandscape) 3 else 2
    val rowCount = (gridEntries.size + gridColumns - 1) / gridColumns
    val minHeaderHeight = when (rowCount) {
        0 -> 180.dp
        1 -> 240.dp
        2 -> 290.dp
        else -> 360.dp
    }

    Box(
        modifier = Modifier
            .fillMaxWidth()
            .heightIn(min = minHeaderHeight)
            .background(backgroundColor)
            .padding(bottom = 12.dp)
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .statusBarsPadding()
                .padding(top = 12.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp)
        ) {
            // Top bar: Google account avatar on left + greeting
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(start = contentStartPadding, end = contentEndPadding),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                Box(
                    modifier = Modifier
                        .size(36.dp)
                        .clip(CircleShape)
                        .background(
                            if (isLoggedIn) MaterialTheme.colorScheme.primary
                            else MaterialTheme.colorScheme.surfaceVariant
                        )
                        .clickable(onClick = onOpenSettings),
                    contentAlignment = Alignment.Center
                ) {
                    if (!accountAvatarUrl.isNullOrBlank()) {
                        AsyncImage(
                            model = accountAvatarUrl,
                            contentDescription = stringResource(R.string.settings_account),
                            contentScale = ContentScale.Crop,
                            modifier = Modifier
                                .fillMaxSize()
                                .clip(CircleShape)
                        )
                    } else {
                        Icon(
                            imageVector = Icons.Filled.Person,
                            contentDescription = stringResource(R.string.settings_account),
                            tint = if (isLoggedIn) MaterialTheme.colorScheme.onPrimary else MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.size(22.dp)
                        )
                    }
                }

                val hour = remember { Calendar.getInstance().get(Calendar.HOUR_OF_DAY) }
                val greeting = when (hour) {
                    in 5..12 -> stringResource(R.string.greeting_morning)
                    in 13..17 -> stringResource(R.string.greeting_afternoon)
                    else -> stringResource(R.string.greeting_evening)
                }
                Text(
                    text = greeting,
                    style = MaterialTheme.typography.headlineSmall.copy(fontWeight = FontWeight.Bold),
                    color = MaterialTheme.colorScheme.onBackground
                )
            }

            if (gridEntries.isNotEmpty()) {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(start = contentStartPadding, end = contentEndPadding),
                    verticalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    val rows = gridEntries.chunked(gridColumns)
                    for (rowItems in rows) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            for (entry in rowItems) {
                                when (entry) {
                                    is QuickAccessGridEntry.LikedSongs -> {
                                        LikedSongsGridCard(
                                            onClick = onOpenLikedSongs,
                                            modifier = Modifier.weight(1f)
                                        )
                                    }
                                    is QuickAccessGridEntry.RecentTrack -> {
                                        RecentGridCard(
                                            track = entry.track,
                                            onClick = { onPlaySeedTrack(entry.track) },
                                            onLongClick = { onTrackLongClick(entry.track) },
                                            modifier = Modifier.weight(1f)
                                        )
                                    }
                                    is QuickAccessGridEntry.PlaylistEntry -> {
                                        PlaylistGridCard(
                                            playlist = entry.playlist,
                                            onClick = {
                                                if (entry.playlist.id.startsWith("local_pl_")) {
                                                    onOpenPlaylist(entry.playlist.id)
                                                } else {
                                                    onNavigateToAlbum(entry.playlist.id, entry.playlist.title)
                                                }
                                            },
                                            modifier = Modifier.weight(1f)
                                        )
                                    }
                                    is QuickAccessGridEntry.ArtistEntry -> {
                                        ArtistGridCard(
                                            artist = entry.artist,
                                            onClick = { onNavigateToArtist(entry.artist.id, entry.artist.name) },
                                            modifier = Modifier.weight(1f)
                                        )
                                    }
                                }
                            }
                            if (rowItems.size < gridColumns) {
                                repeat(gridColumns - rowItems.size) {
                                    Spacer(modifier = Modifier.weight(1f))
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun RecentGridCard(
    track: Track,
    onClick: () -> Unit,
    onLongClick: () -> Unit,
    modifier: Modifier = Modifier
) {
    Surface(
        modifier = modifier
            .height(56.dp)
            .clip(CardShape)
            .combinedClickable(
                onClick = onClick,
                onLongClick = onLongClick
            ),
        color = MaterialTheme.colorScheme.surfaceContainerHigh,
        shape = CardShape
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            AsyncImage(
                model = track.thumbnailUrl,
                contentDescription = track.title,
                contentScale = ContentScale.Crop,
                modifier = Modifier
                    .size(56.dp)
                    .clip(CoverShape)
            )
            Text(
                text = track.title,
                style = MaterialTheme.typography.bodySmall.copy(fontWeight = FontWeight.Bold),
                color = MaterialTheme.colorScheme.onSurface,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier
                    .weight(1f)
                    .padding(horizontal = 8.dp)
            )
        }
    }
}

@Composable
private fun LikedSongsGridCard(
    onClick: () -> Unit,
    modifier: Modifier = Modifier
) {
    Surface(
        modifier = modifier
            .height(56.dp)
            .clip(CardShape)
            .clickable(onClick = onClick),
        color = MaterialTheme.colorScheme.surfaceContainerHigh,
        shape = CardShape
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Box(
                modifier = Modifier
                    .size(56.dp)
                    .clip(CoverShape)
                    .background(MaterialTheme.colorScheme.primary),
                contentAlignment = Alignment.Center
            ) {
                Icon(
                    imageVector = Icons.Filled.Favorite,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.onPrimary,
                    modifier = Modifier.size(24.dp)
                )
            }
            Text(
                text = stringResource(R.string.library_liked_songs),
                style = MaterialTheme.typography.bodySmall.copy(fontWeight = FontWeight.Bold),
                color = MaterialTheme.colorScheme.onSurface,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier
                    .weight(1f)
                    .padding(horizontal = 8.dp)
            )
        }
    }
}

@Composable
private fun PlaylistGridCard(
    playlist: PlaylistSummary,
    onClick: () -> Unit,
    modifier: Modifier = Modifier
) {
    val coverUrl = playlist.thumbnailUrls.firstOrNull().orEmpty()

    Surface(
        modifier = modifier
            .height(56.dp)
            .clip(CardShape)
            .clickable(onClick = onClick),
        color = MaterialTheme.colorScheme.surfaceContainerHigh,
        shape = CardShape
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            if (coverUrl.isNotBlank()) {
                AsyncImage(
                    model = coverUrl,
                    contentDescription = playlist.title,
                    contentScale = ContentScale.Crop,
                    modifier = Modifier
                        .size(56.dp)
                        .clip(CoverShape)
                )
            } else {
                Box(
                    modifier = Modifier
                        .size(56.dp)
                        .clip(CoverShape)
                        .background(MaterialTheme.colorScheme.secondaryContainer),
                    contentAlignment = Alignment.Center
                ) {
                    Icon(
                        imageVector = Icons.Filled.PlayArrow,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.onSecondaryContainer,
                        modifier = Modifier.size(24.dp)
                    )
                }
            }
            Text(
                text = playlist.title,
                style = MaterialTheme.typography.bodySmall.copy(fontWeight = FontWeight.Bold),
                color = MaterialTheme.colorScheme.onSurface,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier
                    .weight(1f)
                    .padding(horizontal = 8.dp)
            )
        }
    }
}

@Composable
private fun ArtistGridCard(
    artist: ArtistSummary,
    onClick: () -> Unit,
    modifier: Modifier = Modifier
) {
    Surface(
        modifier = modifier
            .height(56.dp)
            .clip(CardShape)
            .clickable(onClick = onClick),
        color = MaterialTheme.colorScheme.surfaceContainerHigh,
        shape = CardShape
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            if (artist.thumbnailUrl.isNotBlank()) {
                AsyncImage(
                    model = artist.thumbnailUrl,
                    contentDescription = artist.name,
                    contentScale = ContentScale.Crop,
                    modifier = Modifier
                        .size(56.dp)
                        .clip(CoverShape)
                )
            } else {
                Box(
                    modifier = Modifier
                        .size(56.dp)
                        .clip(CoverShape)
                        .background(MaterialTheme.colorScheme.tertiaryContainer),
                    contentAlignment = Alignment.Center
                ) {
                    Icon(
                        imageVector = Icons.Filled.Person,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.onTertiaryContainer,
                        modifier = Modifier.size(24.dp)
                    )
                }
            }
            Text(
                text = artist.name,
                style = MaterialTheme.typography.bodySmall.copy(fontWeight = FontWeight.Bold),
                color = MaterialTheme.colorScheme.onSurface,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier
                    .weight(1f)
                    .padding(horizontal = 8.dp)
            )
        }
    }
}
