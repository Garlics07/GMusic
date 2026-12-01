package com.gmusic.app.data.repository

import android.util.Log
import com.gmusic.app.data.auth.AuthCredentialStore
import com.gmusic.app.data.innertube.InnerTubeClient
import com.gmusic.app.data.local.GMusicDao
import com.gmusic.app.domain.model.PlaylistSummary
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.withContext

@Singleton
class AccountSyncManager @Inject constructor(
    private val dao: GMusicDao,
    private val innerTubeClient: InnerTubeClient,
    private val authCredentialStore: AuthCredentialStore
) {
    private val syncScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    private val _remotePlaylists = MutableStateFlow<List<PlaylistSummary>>(emptyList())
    val remotePlaylists: StateFlow<List<PlaylistSummary>> = _remotePlaylists.asStateFlow()

    private val _accountAvatarUrl = MutableStateFlow<String?>(null)
    val accountAvatarUrl: StateFlow<String?> = _accountAvatarUrl.asStateFlow()

    private val _accountName = MutableStateFlow<String?>(null)
    val accountName: StateFlow<String?> = _accountName.asStateFlow()

    val isLoggedIn: StateFlow<Boolean> = authCredentialStore.isLoggedIn

    @Volatile
    private var lastRemoteSyncTimestamp: Long = 0L
    private val syncRemoteMutex = Mutex()

    init {
        syncScope.launch {
            try {
                dao.pruneExpiredStreamCache()
            } catch (_: Exception) {
            }
            repairPlaceholderTracksInDb()
        }
        syncScope.launch {
            authCredentialStore.isLoggedIn.collectLatest { loggedIn ->
                if (loggedIn) {
                    syncRemoteLibraryIfLoggedIn()
                } else {
                    _remotePlaylists.value = emptyList()
                    _accountAvatarUrl.value = null
                    _accountName.value = null
                }
            }
        }
    }

    fun updateRemotePlaylists(playlists: List<PlaylistSummary>) {
        _remotePlaylists.value = playlists
    }

    fun launchBackgroundSync() {
        syncScope.launch {
            syncRemoteLibraryIfLoggedIn()
        }
    }

    private suspend fun repairPlaceholderTracksInDb() = withContext(Dispatchers.IO) {
        try {
            val placeholders = dao.getTracksWithPlaceholderMetadata()
            for (entity in placeholders) {
                val repaired = innerTubeClient.fetchTrackMetadata(entity.id)
                    ?: innerTubeClient.searchSongs(entity.id).firstOrNull { it.id == entity.id }
                if (repaired != null && repaired.title != "Brano sconosciuto") {
                    dao.upsertTrackPreservingFlags(repaired)
                } else if (entity.title == "Brano sconosciuto") {
                    dao.deleteHistoryByTrackId(entity.id)
                    dao.deleteOrphanTrackById(entity.id)
                }
            }
        } catch (_: Exception) {
        }
    }

    /**
     * Sincronizza Cronologia, Canzoni Preferite, Playlist, Album Preferiti, Artisti Preferiti e Avatar
     * dell'account YouTube Music in una singola transazione Room atomica.
     */
    suspend fun syncRemoteLibraryIfLoggedIn(force: Boolean = false) = withContext(Dispatchers.IO) {
        if (!authCredentialStore.hasValidCookie()) {
            _remotePlaylists.value = emptyList()
            _accountAvatarUrl.value = null
            _accountName.value = null
            return@withContext
        }
        val now = System.currentTimeMillis()
        if (!force && (now - lastRemoteSyncTimestamp < 60_000L)) {
            return@withContext
        }
        if (!syncRemoteMutex.tryLock()) {
            return@withContext
        }
        try {
            lastRemoteSyncTimestamp = now
            coroutineScope {
                val accountInfoDeferred = async { innerTubeClient.fetchAccountInfo() }
                val likesDeferred = async { innerTubeClient.fetchAccountLikedTracks() }
                val playlistsDeferred = async { innerTubeClient.fetchAccountPlaylists() }
                val historyDeferred = async { innerTubeClient.fetchAccountHistoryTracks() }
                val albumsDeferred = async { innerTubeClient.fetchAccountSavedAlbums() }
                val artistsDeferred = async { innerTubeClient.fetchAccountSavedArtists() }

                accountInfoDeferred.await().let { info ->
                    if (!info.photoUrl.isNullOrBlank()) _accountAvatarUrl.value = info.photoUrl
                    if (!info.name.isNullOrBlank()) _accountName.value = info.name
                }

                val remoteLikes = likesDeferred.await()
                val accountPlaylists = playlistsDeferred.await()
                _remotePlaylists.value = accountPlaylists

                val remoteHistory = historyDeferred.await()
                val remoteAlbums = albumsDeferred.await()
                val remoteArtists = artistsDeferred.await()

                val baseTime = System.currentTimeMillis()
                dao.syncRemoteLibraryData(
                    remoteLikes = remoteLikes,
                    remoteHistory = remoteHistory,
                    remoteAlbums = remoteAlbums,
                    remoteArtists = remoteArtists,
                    baseTime = baseTime
                )

                Log.i(
                    TAG,
                    "Sincronizzazione YouTube Music completata: ${remoteLikes.size} preferiti, " +
                        "${accountPlaylists.size} playlist, ${remoteHistory.size} cronologia, " +
                        "${remoteAlbums.size} album, ${remoteArtists.size} artisti"
                )
            }
        } catch (e: Exception) {
            Log.w(TAG, "Errore sincronizzazione libreria YouTube Music: ${e.message}")
        } finally {
            syncRemoteMutex.unlock()
        }
    }

    companion object {
        private const val TAG = "GMusicAudio"
    }
}
