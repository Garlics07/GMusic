package com.gmusic.app.data.repository

import com.gmusic.app.domain.model.AlbumDetail
import com.gmusic.app.domain.model.AlbumSummary
import com.gmusic.app.domain.model.ArtistDetail
import com.gmusic.app.domain.model.ArtistSummary
import com.gmusic.app.domain.model.HomeSection
import com.gmusic.app.domain.model.MoodGenreChip
import com.gmusic.app.domain.model.PlaylistSummary
import com.gmusic.app.domain.model.Track
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.StateFlow

data class SearchFullResult(
    val songs: List<Track> = emptyList(),
    val artists: List<ArtistSummary> = emptyList(),
    val albums: List<AlbumSummary> = emptyList(),
    val playlists: List<PlaylistSummary> = emptyList()
)

/**
 * Facade pubblico @Singleton preservato per ViewModels e GMusicMediaLibraryService.
 * Delega in modo pulito ai repository modulari sotto `data/repository/`.
 */
@Singleton
class MusicRepository @Inject constructor(
    private val accountSyncManager: AccountSyncManager,
    private val libraryRepository: LibraryRepository,
    private val homeFeedRepository: HomeFeedRepository,
    private val searchRepository: SearchRepository,
    private val catalogBrowseRepository: CatalogBrowseRepository,
    private val queueRadioRepository: QueueRadioRepository
) {
    val remotePlaylists: StateFlow<List<PlaylistSummary>> = accountSyncManager.remotePlaylists
    val accountAvatarUrl: StateFlow<String?> = accountSyncManager.accountAvatarUrl
    val accountName: StateFlow<String?> = accountSyncManager.accountName
    val isLoggedIn: StateFlow<Boolean> = accountSyncManager.isLoggedIn

    suspend fun syncRemoteLibraryIfLoggedIn(force: Boolean = false) =
        accountSyncManager.syncRemoteLibraryIfLoggedIn(force)

    fun observeRecentHistory(limit: Int = 20): Flow<List<Track>> =
        libraryRepository.observeRecentHistory(limit)

    fun observeLikedTracks(): Flow<List<Track>> =
        libraryRepository.observeLikedTracks()

    fun observeDownloadedTracks(): Flow<List<Track>> =
        libraryRepository.observeDownloadedTracks()

    fun observeSavedAlbums(): Flow<List<AlbumSummary>> =
        libraryRepository.observeSavedAlbums()

    fun observeIsAlbumSaved(albumId: String): Flow<Boolean> =
        libraryRepository.observeIsAlbumSaved(albumId)

    fun observeSavedArtists(): Flow<List<ArtistSummary>> =
        libraryRepository.observeSavedArtists()

    fun observeIsArtistSaved(artistId: String): Flow<Boolean> =
        libraryRepository.observeIsArtistSaved(artistId)

    fun observeSearchHistory(): Flow<List<String>> =
        libraryRepository.observeSearchHistory()

    fun observeTrackById(trackId: String): Flow<Track?> =
        libraryRepository.observeTrackById(trackId)

    suspend fun resolveTrackById(trackId: String): Track? =
        libraryRepository.resolveTrackById(trackId)

    fun observeActivePlaylists(): Flow<List<PlaylistSummary>> =
        libraryRepository.observeActivePlaylists()

    fun observeLocalPlaylists(): Flow<List<PlaylistSummary>> =
        libraryRepository.observeLocalPlaylists()

    fun observePlaylistDetail(playlistId: String): Flow<Pair<PlaylistSummary?, List<Track>>> =
        libraryRepository.observePlaylistDetail(playlistId)

    suspend fun getLocalHistoryTrackIdsSince(sinceTimestamp: Long): List<String> =
        libraryRepository.getLocalHistoryTrackIdsSince(sinceTimestamp)

    suspend fun clearPlayHistory() =
        libraryRepository.clearPlayHistory()

    suspend fun createPlaylist(title: String): String =
        libraryRepository.createPlaylist(title)

    suspend fun renamePlaylist(playlistId: String, newTitle: String) =
        libraryRepository.renamePlaylist(playlistId, newTitle)

    suspend fun deletePlaylist(playlistId: String) =
        libraryRepository.deletePlaylist(playlistId)

    suspend fun addTrackToPlaylist(playlistId: String, track: Track) =
        libraryRepository.addTrackToPlaylist(playlistId, track)

    suspend fun removeTrackFromPlaylist(playlistId: String, trackId: String) =
        libraryRepository.removeTrackFromPlaylist(playlistId, trackId)

    suspend fun reorderPlaylistTracks(playlistId: String, orderedTracks: List<Track>) =
        libraryRepository.reorderPlaylistTracks(playlistId, orderedTracks)

    suspend fun toggleSaveAlbum(album: AlbumSummary, currentlySaved: Boolean) =
        libraryRepository.toggleSaveAlbum(album, currentlySaved)

    suspend fun toggleSaveArtist(artist: ArtistSummary, currentlySaved: Boolean) =
        libraryRepository.toggleSaveArtist(artist, currentlySaved)

    suspend fun recordTrackPlayed(track: Track): Track =
        libraryRepository.recordTrackPlayed(track)

    suspend fun toggleLike(track: Track): Boolean =
        libraryRepository.toggleLike(track)

    suspend fun saveSearchQuery(query: String) =
        libraryRepository.saveSearchQuery(query)

    suspend fun clearSearchHistory() =
        libraryRepository.clearSearchHistory()

    suspend fun fetchRelatedQueueForTrack(track: Track, limit: Int = 20): List<Track> =
        queueRadioRepository.fetchRelatedQueueForTrack(track, limit)

    suspend fun fetchAutoplayRadioAddition(
        currentTrack: Track,
        existingQueueIds: Set<String>
    ): List<Track> = queueRadioRepository.fetchAutoplayRadioAddition(currentTrack, existingQueueIds)

    suspend fun buildHomeFeedSections(page: Int = 0): List<HomeSection> =
        homeFeedRepository.buildHomeFeedSections(page)

    suspend fun fetchTrendingTracks(): List<Track> =
        catalogBrowseRepository.fetchTrendingTracks()

    suspend fun loadExploreItalyData(): Triple<List<Track>, List<AlbumSummary>, List<MoodGenreChip>> =
        catalogBrowseRepository.loadExploreItalyData()

    suspend fun getSearchSuggestions(input: String): List<String> =
        searchRepository.getSearchSuggestions(input)

    suspend fun searchSongs(query: String): List<Track> =
        searchRepository.searchSongs(query)

    suspend fun searchAllCategories(query: String, filter: String = "all"): SearchFullResult =
        searchRepository.searchAllCategories(query, filter)

    suspend fun fetchAlbumOrPlaylistDetail(id: String, fallbackTitle: String = "Album"): AlbumDetail =
        catalogBrowseRepository.fetchAlbumOrPlaylistDetail(id, fallbackTitle)

    suspend fun fetchArtistDetail(artistId: String, artistNameHint: String = "Artista"): ArtistDetail =
        catalogBrowseRepository.fetchArtistDetail(artistId, artistNameHint)

    suspend fun fetchArtistDiscography(artistId: String, artistNameHint: String = "Artista"): List<Track> =
        catalogBrowseRepository.fetchArtistDiscography(artistId, artistNameHint)

    suspend fun fetchArtistAutoplayAddition(
        artistId: String,
        artistName: String,
        existingQueueIds: Set<String>
    ): List<Track> = catalogBrowseRepository.fetchArtistAutoplayAddition(artistId, artistName, existingQueueIds)
}
