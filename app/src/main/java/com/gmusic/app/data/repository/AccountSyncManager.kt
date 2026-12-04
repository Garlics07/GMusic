package com.gmusic.app.data.repository

import android.util.Log
import com.gmusic.app.data.auth.AuthCredentialStore
import com.gmusic.app.data.innertube.InnerTubeClient
import com.gmusic.app.data.local.GMusicDao
import com.gmusic.app.data.network.NetworkChangeMonitor
import com.gmusic.app.domain.model.PlaylistSummary
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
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
import kotlinx.coroutines.withContext

@Singleton
class AccountSyncManager @Inject constructor(
    private val dao: GMusicDao,
    private val innerTubeClient: InnerTubeClient,
    private val authCredentialStore: AuthCredentialStore,
    private val networkChangeMonitor: NetworkChangeMonitor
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

    @Volatile
    private var lastMaintenanceTimestamp: Long = 0L

    private val syncLock = Any()
    private var inFlightSync: CompletableDeferred<Unit>? = null

    init {
        syncScope.launch {
            runPeriodicDbMaintenance()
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

    private suspend fun runPeriodicDbMaintenance() {
        val now = System.currentTimeMillis()
        if ((now - lastMaintenanceTimestamp) < MAINTENANCE_INTERVAL_MS) return
        try {
            dao.pruneExpiredStreamCache(now)
            dao.pruneOldPlayHistory(keepCount = MAX_PLAY_HISTORY_ROWS)
            dao.pruneExpiredNegativeLyrics(now - NEGATIVE_LYRICS_TTL_MS)
            lastMaintenanceTimestamp = now
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
        }
    }

    private suspend fun repairPlaceholderTracksInDb() = withContext(Dispatchers.IO) {
        if (!networkChangeMonitor.isCurrentlyOnline()) return@withContext
        try {
            val placeholders = dao.getTracksWithPlaceholderMetadata().take(MAX_PLACEHOLDER_REPAIRS)
            for (entity in placeholders) {
                if (!networkChangeMonitor.isCurrentlyOnline()) break
                val repaired = try {
                    innerTubeClient.fetchTrackMetadata(entity.id)
                        ?: innerTubeClient.searchSongs(entity.id).firstOrNull { it.id == entity.id }
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Exception) {
                    null
                }
                if (repaired != null && repaired.title != "Brano sconosciuto" && repaired.title.isNotBlank()) {
                    dao.upsertTrackPreservingFlags(repaired)
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
        }
    }

    /**
     * Sincronizza Cronologia, Canzoni Preferite, Playlist, Album Preferiti, Artisti Preferiti e Avatar
     * dell'account YouTube Music in una singola transazione Room atomica.
     * Le chiamate concorrenti attendono la sincronizzazione già in corso.
     */
    suspend fun syncRemoteLibraryIfLoggedIn(force: Boolean = false) = withContext(Dispatchers.IO) {
        if (!authCredentialStore.hasValidCookie()) {
            _remotePlaylists.value = emptyList()
            _accountAvatarUrl.value = null
            _accountName.value = null
            return@withContext
        }

        val existingInFlight: CompletableDeferred<Unit>?
        val ownedDeferred: CompletableDeferred<Unit>?
        synchronized(syncLock) {
            val current = inFlightSync
            if (current != null && !current.isCompleted) {
                existingInFlight = current
                ownedDeferred = null
            } else {
                val now = System.currentTimeMillis()
                if (!force && (now - lastRemoteSyncTimestamp < SYNC_MIN_INTERVAL_MS)) {
                    existingInFlight = null
                    ownedDeferred = null
                } else {
                    val created = CompletableDeferred<Unit>()
                    inFlightSync = created
                    existingInFlight = null
                    ownedDeferred = created
                }
            }
        }

        if (existingInFlight != null) {
            existingInFlight.await()
            return@withContext
        }
        val deferred = ownedDeferred ?: return@withContext

        try {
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
                if (accountPlaylists != null) {
                    _remotePlaylists.value = accountPlaylists
                }

                val remoteHistory = historyDeferred.await()
                val remoteAlbums = albumsDeferred.await()
                val remoteArtists = artistsDeferred.await()

                val anySucceeded = remoteLikes != null ||
                    accountPlaylists != null ||
                    remoteHistory != null ||
                    remoteAlbums != null ||
                    remoteArtists != null

                if (anySucceeded) {
                    val baseTime = System.currentTimeMillis()
                    dao.syncRemoteLibraryData(
                        remoteLikes = remoteLikes,
                        remoteHistory = remoteHistory,
                        remoteAlbums = remoteAlbums,
                        remoteArtists = remoteArtists,
                        baseTime = baseTime
                    )
                    lastRemoteSyncTimestamp = baseTime
                    runPeriodicDbMaintenance()

                    Log.i(
                        TAG,
                        "Sincronizzazione YouTube Music completata: " +
                            "${remoteLikes?.size ?: "err"} preferiti, " +
                            "${accountPlaylists?.size ?: "err"} playlist, " +
                            "${remoteHistory?.size ?: "err"} cronologia, " +
                            "${remoteAlbums?.size ?: "err"} album, " +
                            "${remoteArtists?.size ?: "err"} artisti"
                    )
                } else {
                    Log.w(TAG, "Sincronizzazione YouTube Music fallita su tutti gli endpoint: DB locale preservato")
                }
            }
            deferred.complete(Unit)
        } catch (e: CancellationException) {
            deferred.cancel(e)
            throw e
        } catch (e: Exception) {
            Log.w(TAG, "Errore sincronizzazione libreria YouTube Music: ${e.message}")
            deferred.complete(Unit)
        } finally {
            synchronized(syncLock) {
                if (inFlightSync === deferred) {
                    inFlightSync = null
                }
            }
        }
    }

    companion object {
        private const val TAG = "GMusicAudio"
        private const val SYNC_MIN_INTERVAL_MS = 60_000L
        private const val MAINTENANCE_INTERVAL_MS = 6L * 60L * 60L * 1000L
        private const val NEGATIVE_LYRICS_TTL_MS = 7L * 24L * 60L * 60L * 1000L
        private const val MAX_PLAY_HISTORY_ROWS = 500
        private const val MAX_PLACEHOLDER_REPAIRS = 5
    }
}
