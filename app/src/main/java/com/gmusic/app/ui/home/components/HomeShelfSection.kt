package com.gmusic.app.ui.home.components

import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import coil3.compose.AsyncImage
import com.gmusic.app.R
import com.gmusic.app.domain.model.HomeItemType
import com.gmusic.app.domain.model.HomeSection
import com.gmusic.app.domain.model.HomeShelfItem
import com.gmusic.app.domain.model.Track
import com.gmusic.app.domain.model.toSongShelfItem

private val ShelfCardShape = RoundedCornerShape(8.dp)

@Composable
fun HomeShelfSection(
    section: HomeSection,
    contentStartPadding: Dp = 16.dp,
    contentEndPadding: Dp = 16.dp,
    onItemClick: (HomeShelfItem) -> Unit,
    onSongLongClick: ((Track) -> Unit)? = null
) {
    val shelfItems = remember(section) {
        if (section.items.isNotEmpty()) {
            section.items
        } else {
            section.tracks.map { it.toSongShelfItem() }
        }
    }

    Column(
        modifier = Modifier.fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        Column(modifier = Modifier.padding(start = contentStartPadding, end = contentEndPadding)) {
            val localizedSubtitle = when (section.subtitle?.trim()) {
                "FATTO PER TE", "MADE FOR YOU", "CONÇU POUR VOUS", "HECHO PARA TI" -> stringResource(R.string.home_made_for_you_label)
                "ASCOLTO OFFLINE", "OFFLINE LISTENING", "ÉCOUTE HORS CONNEXION", "ESCUCHA SIN CONEXIÓN" -> stringResource(R.string.library_downloads)
                else -> section.subtitle
            }
            if (!localizedSubtitle.isNullOrBlank()) {
                Text(
                    text = localizedSubtitle,
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                Spacer(modifier = Modifier.height(2.dp))
            }
            val localizedTitle = when (section.id) {
                "shelf_made_for_you" -> stringResource(R.string.home_your_mixes)
                "shelf_recent_carousel", "offline_recent" -> stringResource(R.string.home_recent_plays)
                "shelf_recommended" -> stringResource(R.string.home_recommended)
                "shelf_favorite_artists" -> stringResource(R.string.home_favorite_artists)
                "shelf_playlists" -> stringResource(R.string.home_your_playlists)
                "shelf_new_releases" -> stringResource(R.string.home_new_releases)
                "offline_downloads" -> stringResource(R.string.library_downloads)
                "offline_liked" -> stringResource(R.string.library_liked_songs)
                else -> when (section.title.trim()) {
                    "I tuoi mix", "Your Mixes", "Vos mix", "Tus mixes" -> stringResource(R.string.home_your_mixes)
                    "Riproduzioni recenti", "Recent Plays", "Écoutés récemment", "Reproducciones recientes" -> stringResource(R.string.home_recent_plays)
                    "Consigliati per te", "Recommended for You", "Recommandé pour vous", "Recomendado para ti" -> stringResource(R.string.home_recommended)
                    "I tuoi artisti preferiti", "Your Favorite Artists", "Vos artistes préférés", "Tus artistas favoritos" -> stringResource(R.string.home_favorite_artists)
                    "Le tue playlist", "Your Playlists", "Vos playlists", "Tus listas" -> stringResource(R.string.home_your_playlists)
                    "Nuove uscite", "New Releases", "Nouveautés", "Novedades" -> stringResource(R.string.home_new_releases)
                    "Canzoni preferite", "Liked Songs", "Titres likés", "Canciones favoritas" -> stringResource(R.string.library_liked_songs)
                    "Scaricati", "Downloads", "Téléchargements", "Descargas" -> stringResource(R.string.library_downloads)
                    else -> section.title
                }
            }
            Text(
                text = localizedTitle,
                style = MaterialTheme.typography.titleLarge.copy(
                    fontSize = 22.sp,
                    fontWeight = FontWeight.Bold
                ),
                color = MaterialTheme.colorScheme.onBackground
            )
        }

        LazyRow(
            contentPadding = PaddingValues(start = contentStartPadding, end = contentEndPadding),
            horizontalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            itemsIndexed(
                items = shelfItems,
                key = { index, item -> "${section.id}_${item.type}_${item.id}_$index" }
            ) { _, item ->
                HomeShelfCard(
                    item = item,
                    onClick = { onItemClick(item) },
                    onSongLongClick = onSongLongClick
                )
            }
        }
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun HomeShelfCard(
    item: HomeShelfItem,
    onClick: () -> Unit,
    onSongLongClick: ((Track) -> Unit)? = null
) {
    val isArtist = item.type == HomeItemType.ARTIST
    val coverShape = if (isArtist) CircleShape else ShelfCardShape

    val isSong = item.type == HomeItemType.SONG
    val songTrack = item.track

    val columnModifier = if (isSong && songTrack != null && onSongLongClick != null) {
        Modifier
            .width(150.dp)
            .clip(ShelfCardShape)
            .combinedClickable(
                onClick = onClick,
                onLongClick = { onSongLongClick(songTrack) }
            )
    } else {
        Modifier
            .width(150.dp)
            .clip(ShelfCardShape)
            .clickable(onClick = onClick)
    }

    Column(
        modifier = columnModifier,
        horizontalAlignment = if (isArtist) Alignment.CenterHorizontally else Alignment.Start
    ) {
        AsyncImage(
            model = item.mediumArtworkUrl,
            contentDescription = item.title,
            contentScale = ContentScale.Crop,
            modifier = Modifier
                .size(150.dp)
                .clip(coverShape)
                .background(MaterialTheme.colorScheme.surfaceContainerHigh)
        )
        Spacer(modifier = Modifier.height(8.dp))
        Text(
            text = item.title,
            style = MaterialTheme.typography.bodyMedium.copy(fontWeight = FontWeight.Bold),
            color = MaterialTheme.colorScheme.onBackground,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis
        )
        Spacer(modifier = Modifier.height(2.dp))
        val displayedSubtitle = when {
            item.subtitle.equals("Artista", ignoreCase = true) ||
                item.subtitle.equals("Artist", ignoreCase = true) ||
                item.subtitle.equals("Artiste", ignoreCase = true) -> stringResource(R.string.filter_artists)
            item.subtitle.startsWith("Playlist • ", ignoreCase = true) ||
                item.subtitle.startsWith("Lista • ", ignoreCase = true) -> "${stringResource(R.string.filter_playlists)} • ${item.subtitle.substringAfter(" • ")}"
            item.subtitle.startsWith("Album • ", ignoreCase = true) ||
                item.subtitle.startsWith("Álbum • ", ignoreCase = true) -> "${stringResource(R.string.filter_albums)} • ${item.subtitle.substringAfter(" • ")}"
            else -> item.subtitle
        }
        Text(
            text = displayedSubtitle,
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            maxLines = 2,
            overflow = TextOverflow.Ellipsis
        )
    }
}
