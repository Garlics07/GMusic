package com.gmusic.app.data.innertube

import com.gmusic.app.domain.model.AlbumDetail
import com.gmusic.app.domain.model.AlbumSummary
import com.gmusic.app.domain.model.ArtistDetail
import com.gmusic.app.domain.model.ArtistSummary
import com.gmusic.app.domain.model.HomeShelfItem
import com.gmusic.app.domain.model.PlaylistSummary
import com.gmusic.app.domain.model.Track
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Facade pubblico @Singleton per InnerTube YouTube Music.
 * Delega ai data source modulari sotto `data/innertube/`.
 */
@Singleton
class InnerTubeClient @Inject constructor(
    private val streamResolver: InnerTubeStreamResolver,
    private val searchDataSource: InnerTubeSearchDataSource,
    private val browseDataSource: InnerTubeBrowseDataSource,
    private val accountDataSource: InnerTubeAccountDataSource
) {
    suspend fun resolveAudioStream(
        videoId: String,
        requireAuthenticated: Boolean = false
    ): ResolvedAudioFormat? = streamResolver.resolveAudioStream(videoId, requireAuthenticated)

    suspend fun getSearchSuggestions(input: String): List<String> =
        searchDataSource.getSearchSuggestions(input)

    suspend fun searchSongs(query: String): List<Track> =
        searchDataSource.searchSongs(query)

    suspend fun searchArtists(query: String): List<ArtistSummary> =
        searchDataSource.searchArtists(query)

    suspend fun searchAlbums(query: String): List<AlbumSummary> =
        searchDataSource.searchAlbums(query)

    suspend fun searchPlaylists(query: String): List<PlaylistSummary> =
        searchDataSource.searchPlaylists(query)

    suspend fun fetchAccountLikedTracks(): List<Track> =
        accountDataSource.fetchAccountLikedTracks()

    suspend fun fetchAccountPlaylists(): List<PlaylistSummary> =
        accountDataSource.fetchAccountPlaylists()

    suspend fun fetchAccountHistoryTracks(): List<Track> =
        accountDataSource.fetchAccountHistoryTracks()

    suspend fun fetchAccountSavedAlbums(): List<AlbumSummary> =
        accountDataSource.fetchAccountSavedAlbums()

    suspend fun fetchAccountSavedArtists(): List<ArtistSummary> =
        accountDataSource.fetchAccountSavedArtists()

    suspend fun fetchAccountInfo(): UserAccountInfo =
        accountDataSource.fetchAccountInfo()

    suspend fun fetchTrackMetadata(videoId: String): Track? =
        browseDataSource.fetchTrackMetadata(videoId)

    suspend fun syncArtistSubscription(artistId: String, subscribe: Boolean): Boolean =
        accountDataSource.syncArtistSubscription(artistId, subscribe)

    suspend fun fetchAlbumOrPlaylistBrowse(id: String, fallbackTitle: String): AlbumDetail? =
        browseDataSource.fetchAlbumOrPlaylistBrowse(id, fallbackTitle)

    suspend fun fetchArtistBrowse(artistId: String, nameHint: String): ArtistDetail? =
        browseDataSource.fetchArtistBrowse(artistId, nameHint)

    suspend fun fetchRadioTracks(videoId: String): List<Track> =
        browseDataSource.fetchRadioTracks(videoId)

    suspend fun fetchHomeFeed(forceRefresh: Boolean = false): HomeFeedData =
        browseDataSource.fetchHomeFeed(forceRefresh)

    suspend fun fetchHomeTracks(): List<Track> =
        browseDataSource.fetchHomeTracks()

    suspend fun fetchExploreNewReleases(): List<AlbumSummary> =
        browseDataSource.fetchExploreNewReleases()

    suspend fun fetchItalyExploreData(): Pair<List<Track>, List<AlbumSummary>> =
        browseDataSource.fetchItalyExploreData()

    suspend fun fetchYouTubeMusicMixes(): List<HomeShelfItem> =
        browseDataSource.fetchYouTubeMusicMixes()

    suspend fun fetchTrendingTracks(): List<Track> =
        browseDataSource.fetchTrendingTracks()

    @Throws(PermanentAuthException::class)
    suspend fun syncLikeStatus(videoId: String, liked: Boolean): Boolean =
        accountDataSource.syncLikeStatus(videoId, liked)

    suspend fun createRemotePlaylist(title: String): String? =
        accountDataSource.createRemotePlaylist(title)

    suspend fun renameRemotePlaylist(remotePlaylistId: String, newTitle: String): Boolean =
        accountDataSource.renameRemotePlaylist(remotePlaylistId, newTitle)

    suspend fun deleteRemotePlaylist(remotePlaylistId: String): Boolean =
        accountDataSource.deleteRemotePlaylist(remotePlaylistId)

    suspend fun addTrackToRemotePlaylist(remotePlaylistId: String, videoId: String): Boolean =
        accountDataSource.addTrackToRemotePlaylist(remotePlaylistId, videoId)

    suspend fun removeTrackFromRemotePlaylist(remotePlaylistId: String, videoId: String): Boolean =
        accountDataSource.removeTrackFromRemotePlaylist(remotePlaylistId, videoId)

    suspend fun reportPlayback(videoId: String): Boolean =
        accountDataSource.reportPlayback(videoId)

    companion object {
        val ALLOWED_AUDIO_ITAGS = InnerTubeTrackParsers.ALLOWED_AUDIO_ITAGS

        fun isAudiobookOrPodcast(text: String?): Boolean =
            InnerTubeTrackParsers.isAudiobookOrPodcast(text)

        fun formatPriority(itag: Int, mimeType: String): Int =
            InnerTubeTrackParsers.formatPriority(itag, mimeType)
    }
}
