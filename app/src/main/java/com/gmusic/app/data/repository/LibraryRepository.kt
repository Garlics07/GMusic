package com.gmusic.app.data.repository

import androidx.room.withTransaction
import com.gmusic.app.data.auth.AuthCredentialStore
import com.gmusic.app.data.auth.YtMusicSyncScheduler
import com.gmusic.app.data.innertube.InnerTubeClient
import com.gmusic.app.data.local.GMusicDao
import com.gmusic.app.data.local.GMusicDatabase
import com.gmusic.app.data.local.PlayHistoryEntity
import com.gmusic.app.data.local.PlaylistEntity
import com.gmusic.app.data.local.PlaylistTrackCrossRef
import com.gmusic.app.data.local.PlaylistTrackRow
import com.gmusic.app.data.local.SavedAlbumEntity
import com.gmusic.app.data.local.SavedArtistEntity
import com.gmusic.app.data.local.SearchHistoryEntity
import com.gmusic.app.data.local.SettingsDataStore
import com.gmusic.app.domain.model.AlbumSummary
import com.gmusic.app.domain.model.ArtistSummary
import com.gmusic.app.domain.model.PlaylistSummary
import com.gmusic.app.domain.model.Track
import com.gmusic.app.playback.cache.GMusicRetentionCacheEvictor
import java.util.UUID
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

@Singleton
class LibraryRepository @Inject constructor(
    private val database: GMusicDatabase,
    private val dao: GMusicDao,
    private val innerTubeClient: InnerTubeClient,
    private val authCredentialStore: AuthCredentialStore,
    private val syncScheduler: YtMusicSyncScheduler,
    private val settingsDataStore: SettingsDataStore,
    private val accountSyncManager: AccountSyncManager,
    private val retentionEvictor: GMusicRetentionCacheEvictor
) {
    private val ioScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    fun observeRecentHistory(limit: Int = 20): Flow<List<Track>> =
        dao.observeRecentDistinctTracks(limit).map { list -> list.map { it.toDomain() } }

    fun observeLikedTracks(): Flow<List<Track>> =
        dao.observeLikedTracks().map { list -> list.map { it.toDomain() } }

    fun observeDownloadedTracks(): Flow<List<Track>> =
        dao.observeDownloadedTracks().map { list -> list.map { it.toDomain() } }

    fun observeSavedAlbums(): Flow<List<AlbumSummary>> =
        dao.observeSavedAlbums().map { list -> list.map { it.toDomain() } }

    fun observeIsAlbumSaved(albumId: String): Flow<Boolean> =
        dao.observeIsAlbumSaved(albumId)

    fun observeSavedArtists(): Flow<List<ArtistSummary>> =
        dao.observeSavedArtists().map { list -> list.map { it.toDomain() } }

    fun observeIsArtistSaved(artistId: String): Flow<Boolean> =
        dao.observeIsArtistSaved(artistId)

    fun observeSearchHistory(): Flow<List<String>> =
        dao.observeSearchHistory().map { list -> list.map { it.query } }

    fun observeTrackById(trackId: String): Flow<Track?> =
        dao.observeTrackById(trackId).map { it?.toDomain() }

    /**
     * Idrata rapidamente i flag `isLiked` e `isDownloaded` da Room su una lista di tracce di rete.
     */
    suspend fun hydrateTrackFlags(tracks: List<Track>): List<Track> = withContext(Dispatchers.IO) {
        if (tracks.isEmpty()) return@withContext tracks
        val ids = tracks.map { it.id }.distinct()
        val flagMap = HashMap<String, Pair<Boolean, Boolean>>(ids.size)
        for (chunk in ids.chunked(500)) {
            dao.getTrackFlagsByIds(chunk).forEach { proj ->
                flagMap[proj.id] = proj.isLiked to proj.isDownloaded
            }
        }
        if (flagMap.isEmpty()) return@withContext tracks
        tracks.map { track ->
            val flags = flagMap[track.id]
            if (flags != null) {
                track.copy(isLiked = flags.first, isDownloaded = flags.second)
            } else {
                track
            }
        }
    }

    suspend fun resolveTrackById(trackId: String): Track? = withContext(Dispatchers.IO) {
        val cleanId = trackId.trim()
        if (!cleanId.matches(Regex("^[a-zA-Z0-9_-]{11}$"))) {
            return@withContext dao.getTrackById(cleanId)?.toDomain()
        }
        val local = dao.getTrackById(cleanId)?.toDomain()
        if (local != null &&
            local.title != "Brano sconosciuto" &&
            local.title.isNotBlank() &&
            local.artistName != "Artista sconosciuto" &&
            local.artistName != "Artista" &&
            !local.albumTitle.isNullOrBlank()
        ) {
            return@withContext local
        }
        val fromMeta = innerTubeClient.fetchTrackMetadata(cleanId)
        if (fromMeta != null) {
            dao.upsertTrackPreservingFlags(fromMeta)
            return@withContext dao.getTrackById(cleanId)?.toDomain() ?: fromMeta
        }
        local?.takeIf { it.title != "Brano sconosciuto" && it.title.isNotBlank() }
    }

    fun observeActivePlaylists(): Flow<List<PlaylistSummary>> =
        combine(
            accountSyncManager.isLoggedIn,
            accountSyncManager.remotePlaylists,
            observeLocalPlaylists()
        ) { loggedIn, remote, local ->
            if (loggedIn) remote else local
        }

    /**
     * Osserva le playlist locali tramite singola query JOIN reattiva (zero N+1),
     * aggiornando conteggio tracce e mosaico 2x2 in tempo reale.
     */
    fun observeLocalPlaylists(): Flow<List<PlaylistSummary>> =
        dao.observePlaylistsWithThumbnails().map { rows ->
            val grouped = LinkedHashMap<String, MutableList<PlaylistTrackRow>>()
            for (row in rows) {
                grouped.getOrPut(row.playlistId) { mutableListOf() }.add(row)
            }
            grouped.values.map { playlistRows ->
                val first = playlistRows.first()
                val trackRows = playlistRows.filter { it.trackId != null }
                PlaylistSummary(
                    id = first.playlistId,
                    title = first.playlistTitle,
                    author = "GMusic",
                    trackCount = trackRows.size,
                    thumbnailUrls = trackRows.mapNotNull { it.trackThumbnailUrl }.take(4),
                    isLocal = true
                )
            }
        }

    fun observePlaylistDetail(playlistId: String): Flow<Pair<PlaylistSummary?, List<Track>>> =
        if (playlistId.startsWith("local_pl_")) {
            combine(
                dao.observePlaylistById(playlistId),
                dao.observePlaylistTracks(playlistId)
            ) { entity, trackEntities ->
                val domainTracks = trackEntities.map { it.toDomain() }
                val summary = entity?.let {
                    PlaylistSummary(
                        id = it.id,
                        title = it.title,
                        author = "GMusic",
                        trackCount = domainTracks.size,
                        thumbnailUrls = domainTracks.take(4).map { t -> t.thumbnailUrl },
                        isLocal = true
                    )
                }
                summary to domainTracks
            }
        } else {
            flow {
                val remoteSummary = accountSyncManager.remotePlaylists.value.firstOrNull { it.id == playlistId }
                val detail = innerTubeClient.fetchAlbumOrPlaylistBrowse(playlistId, "Playlist")
                val tracks = hydrateTrackFlags(detail?.tracks.orEmpty())
                val summary = remoteSummary ?: PlaylistSummary(
                    id = playlistId,
                    title = detail?.title ?: "Playlist",
                    author = detail?.artistName ?: "YouTube Music",
                    trackCount = tracks.size,
                    thumbnailUrls = tracks.take(4).map { it.thumbnailUrl },
                    isLocal = false
                )
                emit(summary to tracks)
            }
        }

    suspend fun getLocalHistoryTrackIdsSince(sinceTimestamp: Long): List<String> =
        withContext(Dispatchers.IO) {
            dao.getLocalHistoryTrackIdsSince(sinceTimestamp)
        }

    suspend fun clearPlayHistory() = withContext(Dispatchers.IO) {
        dao.clearPlayHistory()
        retentionEvictor.clearHistory24hKeys()
    }

    suspend fun createPlaylist(title: String): String = withContext(Dispatchers.IO) {
        val clean = title.trim().ifEmpty { "Nuova playlist" }
        if (authCredentialStore.hasValidCookie()) {
            val remoteId = innerTubeClient.createRemotePlaylist(clean)
            val refreshed = innerTubeClient.fetchAccountPlaylists()
            if (!refreshed.isNullOrEmpty()) {
                accountSyncManager.updateRemotePlaylists(refreshed)
            }
            if (!remoteId.isNullOrBlank()) {
                return@withContext if (remoteId.startsWith("VL")) remoteId else "VL$remoteId"
            }
            return@withContext refreshed?.firstOrNull()?.id ?: ""
        } else {
            val id = "local_pl_${UUID.randomUUID()}"
            dao.insertPlaylist(PlaylistEntity(id = id, title = clean))
            return@withContext id
        }
    }

    suspend fun renamePlaylist(playlistId: String, newTitle: String) = withContext(Dispatchers.IO) {
        val clean = newTitle.trim()
        if (clean.isEmpty()) return@withContext
        if (playlistId.startsWith("local_pl_")) {
            dao.renamePlaylist(playlistId, clean)
        } else if (authCredentialStore.hasValidCookie()) {
            innerTubeClient.renameRemotePlaylist(playlistId, clean)
            innerTubeClient.fetchAccountPlaylists()?.let { accountSyncManager.updateRemotePlaylists(it) }
        }
    }

    suspend fun deletePlaylist(playlistId: String) = withContext(Dispatchers.IO) {
        if (playlistId.startsWith("local_pl_")) {
            dao.deletePlaylistComplete(playlistId)
        } else if (authCredentialStore.hasValidCookie()) {
            innerTubeClient.deleteRemotePlaylist(playlistId)
            innerTubeClient.fetchAccountPlaylists()?.let { accountSyncManager.updateRemotePlaylists(it) }
        }
    }

    suspend fun addTrackToPlaylist(playlistId: String, track: Track) = withContext(Dispatchers.IO) {
        dao.upsertTrackPreservingFlags(track)
        if (playlistId.startsWith("local_pl_")) {
            val nextPos = dao.getNextPlaylistPosition(playlistId)
            dao.insertPlaylistTrackCrossRef(
                PlaylistTrackCrossRef(
                    playlistId = playlistId,
                    trackId = track.id,
                    position = nextPos
                )
            )
        } else if (authCredentialStore.hasValidCookie()) {
            innerTubeClient.addTrackToRemotePlaylist(playlistId, track.id)
        }
    }

    suspend fun removeTrackFromPlaylist(playlistId: String, trackId: String) = withContext(Dispatchers.IO) {
        if (playlistId.startsWith("local_pl_")) {
            dao.removeTrackFromPlaylist(playlistId, trackId)
        } else if (authCredentialStore.hasValidCookie()) {
            innerTubeClient.removeTrackFromRemotePlaylist(playlistId, trackId)
        }
    }

    suspend fun reorderPlaylistTracks(playlistId: String, orderedTracks: List<Track>) =
        withContext(Dispatchers.IO) {
            if (playlistId.startsWith("local_pl_")) {
                database.withTransaction {
                    dao.deleteAllTracksFromPlaylist(playlistId)
                    orderedTracks.forEachIndexed { index, track ->
                        dao.insertPlaylistTrackCrossRef(
                            PlaylistTrackCrossRef(
                                playlistId = playlistId,
                                trackId = track.id,
                                position = index
                            )
                        )
                    }
                }
            }
        }

    suspend fun toggleSaveAlbum(album: AlbumSummary, currentlySaved: Boolean) = withContext(Dispatchers.IO) {
        if (currentlySaved) {
            dao.deleteSavedAlbum(album.id)
        } else {
            dao.upsertSavedAlbum(
                SavedAlbumEntity(
                    id = album.id,
                    title = album.title,
                    artistName = album.artistName,
                    artistId = album.artistId,
                    year = album.year,
                    thumbnailUrl = album.thumbnailUrl
                )
            )
        }
        if (authCredentialStore.hasValidCookie()) {
            accountSyncManager.launchBackgroundSync()
        }
    }

    suspend fun toggleSaveArtist(artist: ArtistSummary, currentlySaved: Boolean) = withContext(Dispatchers.IO) {
        val newSubscribe = !currentlySaved
        if (currentlySaved) {
            dao.deleteSavedArtist(artist.id)
        } else {
            dao.upsertSavedArtist(
                SavedArtistEntity(
                    id = artist.id,
                    name = artist.name,
                    subscribersText = artist.subscribersText,
                    thumbnailUrl = artist.thumbnailUrl
                )
            )
        }
        if (authCredentialStore.hasValidCookie() && artist.id.startsWith("UC")) {
            innerTubeClient.syncArtistSubscription(artist.id, newSubscribe)
        }
    }

    /**
     * Registra la riproduzione in Room (arricchendo eventuali metadati segnaposto)
     * e restituisce il `Track` arricchito con i flag aggiornati.
     */
    suspend fun recordTrackPlayed(track: Track): Track = withContext(Dispatchers.IO) {
        val enriched = if (
            track.title == "Brano sconosciuto" ||
            track.artistName == "Artista sconosciuto" ||
            track.artistName == "Artista" ||
            track.albumTitle.isNullOrBlank()
        ) {
            innerTubeClient.fetchTrackMetadata(track.id)?.copy(
                isLiked = track.isLiked,
                isDownloaded = track.isDownloaded
            ) ?: track
        } else {
            track
        }
        dao.upsertTrackPreservingFlags(enriched)
        dao.insertPlayHistory(PlayHistoryEntity(trackId = enriched.id))
        if (authCredentialStore.hasValidCookie()) {
            ioScope.launch {
                val syncEnabled = settingsDataStore.settingsFlow.first().syncPlaybackToYouTube
                if (syncEnabled) {
                    innerTubeClient.reportPlayback(enriched.id)
                }
            }
        }
        dao.getTrackById(enriched.id)?.toDomain() ?: enriched
    }

    suspend fun toggleLike(track: Track): Boolean = withContext(Dispatchers.IO) {
        dao.upsertTrackPreservingFlags(track)
        val current = dao.getTrackById(track.id)?.isLiked ?: false
        val newLiked = !current
        dao.setTrackLiked(
            trackId = track.id,
            liked = newLiked,
            timestamp = if (newLiked) System.currentTimeMillis() else null
        )
        syncScheduler.enqueueLikeSync(track.id, newLiked)
        newLiked
    }

    suspend fun saveSearchQuery(query: String) = withContext(Dispatchers.IO) {
        val clean = query.trim()
        if (clean.isNotEmpty()) {
            dao.insertSearchHistory(SearchHistoryEntity(query = clean))
        }
    }

    suspend fun clearSearchHistory() = withContext(Dispatchers.IO) {
        dao.clearSearchHistory()
    }
}
