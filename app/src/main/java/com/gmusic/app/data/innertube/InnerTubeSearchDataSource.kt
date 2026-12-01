package com.gmusic.app.data.innertube

import com.gmusic.app.domain.model.AlbumSummary
import com.gmusic.app.domain.model.ArtistSummary
import com.gmusic.app.domain.model.PlaylistSummary
import com.gmusic.app.domain.model.Track
import java.io.IOException
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.put

@Singleton
class InnerTubeSearchDataSource @Inject constructor(
    private val httpClient: InnerTubeHttpClient
) {
    suspend fun getSearchSuggestions(input: String): List<String> = withContext(Dispatchers.IO) {
        if (input.isBlank()) return@withContext emptyList()
        val payload = httpClient.buildWebRemixPayload {
            put("input", input)
        }
        val root = httpClient.executeWebRemixPost("music/get_search_suggestions", payload, requireAuth = false)
            ?: return@withContext emptyList()
        val suggestions = mutableListOf<String>()
        InnerTubeBrowseParsers.collectSearchSuggestions(root, suggestions)
        suggestions.distinct().take(8)
    }

    suspend fun searchSongs(query: String): List<Track> = withContext(Dispatchers.IO) {
        val payload = httpClient.buildWebRemixPayload {
            put("query", query)
            put("params", PARAMS_SONGS_ONLY)
        }
        val root = httpClient.executeWebRemixPost("search", payload, requireAuth = false)
            ?: throw IOException("InnerTube searchSongs failed")
        val tracks = mutableListOf<Track>()
        InnerTubeTrackParsers.collectMusicResponsiveListItems(root, tracks, onlyAudioSongs = true)
        if (tracks.isEmpty()) {
            val fallbackPayload = httpClient.buildWebRemixPayload { put("query", query) }
            httpClient.executeWebRemixPost("search", fallbackPayload, requireAuth = false)?.let { fbRoot ->
                InnerTubeTrackParsers.collectMusicResponsiveListItems(fbRoot, tracks, onlyAudioSongs = true)
            }
        }
        tracks.distinctBy { it.id }
    }

    suspend fun searchArtists(query: String): List<ArtistSummary> = withContext(Dispatchers.IO) {
        val payload = httpClient.buildWebRemixPayload {
            put("query", query)
            put("params", PARAMS_ARTISTS_ONLY)
        }
        val root = httpClient.executeWebRemixPost("search", payload, requireAuth = false)
            ?: return@withContext emptyList()
        val artists = mutableListOf<ArtistSummary>()
        InnerTubeBrowseParsers.collectArtistItems(root, artists)
        artists.distinctBy { it.id }
    }

    suspend fun searchAlbums(query: String): List<AlbumSummary> = withContext(Dispatchers.IO) {
        val payload = httpClient.buildWebRemixPayload {
            put("query", query)
            put("params", PARAMS_ALBUMS_ONLY)
        }
        val root = httpClient.executeWebRemixPost("search", payload, requireAuth = false)
            ?: return@withContext emptyList()
        val albums = mutableListOf<AlbumSummary>()
        InnerTubeBrowseParsers.collectAlbumItems(root, albums)
        InnerTubeBrowseParsers.collectTwoRowItemAlbums(root, albums)
        albums.distinctBy { it.id }
    }

    suspend fun searchPlaylists(query: String): List<PlaylistSummary> = withContext(Dispatchers.IO) {
        val payload = httpClient.buildWebRemixPayload {
            put("query", query)
            put("params", PARAMS_PLAYLISTS_ONLY)
        }
        val root = httpClient.executeWebRemixPost("search", payload, requireAuth = false)
            ?: return@withContext emptyList()
        val playlists = mutableListOf<PlaylistSummary>()
        InnerTubeBrowseParsers.collectPlaylistItems(root, playlists, isLocal = false)
        InnerTubeBrowseParsers.collectTwoRowItemPlaylists(root, playlists, isLocal = false)
        playlists.distinctBy { it.id }
    }

    companion object {
        // Filtri protobuf ufficiali di YouTube Music (RAW base64, NON URL-encoded)
        private const val PARAMS_SONGS_ONLY = "EgWKAQIIAWoKEAkQBRAKEAMQBA=="
        private const val PARAMS_ALBUMS_ONLY = "EgWKAQIYAWoKEAkQBRAKEAMQBA=="
        private const val PARAMS_ARTISTS_ONLY = "EgWKAQIgAWoKEAkQBRAKEAMQBA=="
        private const val PARAMS_PLAYLISTS_ONLY = "EgWKAQIoAWoKEAkQBRAKEAMQBA=="
    }
}
