package com.gmusic.app.domain.model

import androidx.compose.runtime.Immutable
import kotlinx.serialization.Serializable

private val THUMB_WH_REGEX = Regex("=w\\d+-h\\d+[^&]*")
private val THUMB_S_REGEX = Regex("=s\\d+[^&]*")

@Immutable
@Serializable
data class Track(
    val id: String,
    val title: String,
    val artistName: String,
    val artistId: String? = null,
    val albumTitle: String? = null,
    val albumId: String? = null,
    val thumbnailUrl: String,
    val durationSeconds: Long = 0L,
    val isLiked: Boolean = false,
    val isDownloaded: Boolean = false
) {
    /**
     * Restituisce l'URL della copertina in alta definizione per il Player (w800-h800 / hqdefault).
     */
    val hdArtworkUrl: String
        get() = upgradeThumbnailUrl(thumbnailUrl)

    /**
     * Restituisce l'URL della copertina a risoluzione media per liste e caroselli (w400-h400).
     */
    val mediumArtworkUrl: String
        get() = mediumThumbnailUrl(thumbnailUrl)

    companion object {
        private const val HD_SIZE_SUFFIX = "=w800-h800-l90-rj"
        private const val MEDIUM_SIZE_SUFFIX = "=w400-h400-l90-rj"

        fun upgradeThumbnailUrl(raw: String): String = resizeThumbnailUrl(raw, HD_SIZE_SUFFIX)

        fun mediumThumbnailUrl(raw: String): String = resizeThumbnailUrl(raw, MEDIUM_SIZE_SUFFIX)

        private fun resizeThumbnailUrl(raw: String, sizeSuffix: String): String = when {
            raw.contains("=w") -> raw.replace(THUMB_WH_REGEX, sizeSuffix)
            raw.contains("=s") -> raw.replace(THUMB_S_REGEX, sizeSuffix)
            raw.contains("/default.jpg") -> raw.replace("/default.jpg", "/hqdefault.jpg")
            raw.contains("/mqdefault.jpg") -> raw.replace("/mqdefault.jpg", "/hqdefault.jpg")
            else -> raw
        }
    }
}

@Immutable
@Serializable
data class AlbumSummary(
    val id: String,
    val title: String,
    val artistName: String,
    val artistId: String? = null,
    val year: String? = null,
    val thumbnailUrl: String
) {
    val hdArtworkUrl: String get() = Track.upgradeThumbnailUrl(thumbnailUrl)
    val mediumArtworkUrl: String get() = Track.mediumThumbnailUrl(thumbnailUrl)
}

@Immutable
@Serializable
data class ArtistSummary(
    val id: String,
    val name: String,
    val subscribersText: String? = null,
    val thumbnailUrl: String
) {
    val hdArtworkUrl: String get() = Track.upgradeThumbnailUrl(thumbnailUrl)
    val mediumArtworkUrl: String get() = Track.mediumThumbnailUrl(thumbnailUrl)
}

@Immutable
@Serializable
data class PlaylistSummary(
    val id: String,
    val title: String,
    val author: String? = null,
    val trackCount: Int = 0,
    val thumbnailUrls: List<String> = emptyList(),
    val isLocal: Boolean = true
)

@Immutable
@Serializable
data class AlbumDetail(
    val id: String,
    val title: String,
    val artistName: String,
    val artistId: String? = null,
    val year: String? = null,
    val thumbnailUrl: String,
    val tracks: List<Track> = emptyList()
) {
    val hdArtworkUrl: String get() = Track.upgradeThumbnailUrl(thumbnailUrl)
    val mediumArtworkUrl: String get() = Track.mediumThumbnailUrl(thumbnailUrl)
}

@Immutable
@Serializable
data class ArtistDetail(
    val id: String,
    val name: String,
    val description: String? = null,
    val thumbnailUrl: String,
    val popularTracks: List<Track> = emptyList(),
    val albums: List<AlbumSummary> = emptyList(),
    val singles: List<AlbumSummary> = emptyList(),
    val similarArtists: List<ArtistSummary> = emptyList(),
    val discography: List<Track> = emptyList()
) {
    val hdArtworkUrl: String get() = Track.upgradeThumbnailUrl(thumbnailUrl)
    val mediumArtworkUrl: String get() = Track.mediumThumbnailUrl(thumbnailUrl)
}

@Serializable
enum class HomeItemType {
    SONG,
    MIX,
    ALBUM,
    PLAYLIST,
    ARTIST
}

@Immutable
@Serializable
data class HomeShelfItem(
    val id: String,
    val title: String,
    val subtitle: String,
    val thumbnailUrl: String,
    val type: HomeItemType,
    val track: Track? = null,
    val tracks: List<Track> = emptyList()
) {
    val hdArtworkUrl: String get() = Track.upgradeThumbnailUrl(thumbnailUrl)
    val mediumArtworkUrl: String get() = Track.mediumThumbnailUrl(thumbnailUrl)
}

fun Track.toSongShelfItem(): HomeShelfItem = HomeShelfItem(
    id = id,
    title = title,
    subtitle = artistName,
    thumbnailUrl = mediumArtworkUrl,
    type = HomeItemType.SONG,
    track = this,
    tracks = listOf(this)
)

@Immutable
@Serializable
data class HomeSection(
    val id: String = "",
    val title: String,
    val subtitle: String? = null,
    val isSongShelf: Boolean = true,
    val items: List<HomeShelfItem> = emptyList(),
    val tracks: List<Track> = emptyList(),
    val albums: List<AlbumSummary> = emptyList()
)

@Immutable
@Serializable
data class MoodGenreChip(
    val title: String,
    val query: String,
    val colorHex: Long
)
