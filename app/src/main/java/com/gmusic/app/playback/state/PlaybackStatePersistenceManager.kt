package com.gmusic.app.playback.state

import android.util.Log
import androidx.media3.common.Player
import com.gmusic.app.data.local.SettingsDataStore
import com.gmusic.app.domain.model.Track
import com.gmusic.app.playback.auto.AutoArtworkCache
import com.gmusic.app.playback.queue.QueueResolutionManager
import com.gmusic.app.playback.queue.TrackMediaItemMapper
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json

/**
 * Handles debounced queue/position persistence to [SettingsDataStore]'s dedicated
 * playback-state store and non-blocking queue restoration on service creation.
 */
class PlaybackStatePersistenceManager(
    private val serviceScope: CoroutineScope,
    private val settingsDataStore: SettingsDataStore,
    private val queueResolutionManager: QueueResolutionManager,
    private val autoArtworkCache: AutoArtworkCache
) {
    private val persistScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val persistMutex = Mutex()
    private var debounceJob: Job? = null

    private val json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
    }

    fun schedulePersist(player: Player) {
        if (player.mediaItemCount == 0) return
        debounceJob?.cancel()
        debounceJob = serviceScope.launch {
            delay(PERSIST_DEBOUNCE_MS)
            val snapshot = captureSnapshot(player) ?: return@launch
            writeSnapshot(snapshot)
        }
    }

    fun persistImmediately(player: Player) {
        debounceJob?.cancel()
        val snapshot = captureSnapshot(player) ?: return
        persistScope.launch {
            writeSnapshot(snapshot)
        }
    }

    /**
     * Synchronously flushes the latest playback state with a bounded timeout before
     * service destruction cancels coroutine scopes.
     */
    fun persistBlockingOnDestroy(player: Player) {
        debounceJob?.cancel()
        val snapshot = captureSnapshot(player) ?: return
        try {
            runBlocking(Dispatchers.IO) {
                withTimeoutOrNull(DESTROY_PERSIST_TIMEOUT_MS) {
                    writeSnapshot(snapshot)
                }
            }
        } catch (e: Exception) {
            Log.w(TAG, "Salvataggio stato in onDestroy interrotto: ${e.message}")
        }
    }

    /**
     * Restores the previously saved queue without blocking on network artwork downloads or
     * eagerly calling [Player.prepare], and without overwriting an active playback request.
     */
    suspend fun restoreSavedPlaybackStateIfNeeded(
        player: Player,
        onStateRestored: () -> Unit
    ) {
        if (player.mediaItemCount > 0 || player.playWhenReady) return

        val saved = withContext(Dispatchers.IO) {
            settingsDataStore.loadPlaybackState()
        }
        if (saved.queueJson.isBlank()) return

        val restoredTracks = withContext(Dispatchers.Default) {
            try {
                json.decodeFromString<List<Track>>(saved.queueJson)
            } catch (e: Exception) {
                Log.w(TAG, "Impossibile decodificare la coda salvata: ${e.message}")
                emptyList()
            }
        }
        if (restoredTracks.isEmpty()) return

        // Re-check after suspension in case another controller started playback in the meantime
        if (player.mediaItemCount > 0 || player.playWhenReady) return

        restoredTracks.forEach { queueResolutionManager.knownTracks[it.id] = it }
        val isPlaylistCtx = saved.isPlaylistContext
        val mediaItems = restoredTracks.map { track ->
            TrackMediaItemMapper.toMediaItem(
                track = track,
                artworkBytes = autoArtworkCache.getCached(track.id),
                isPlaylistContext = isPlaylistCtx
            )
        }
        val safeIndex = saved.queueIndex.coerceIn(0, mediaItems.lastIndex)
        val safePos = saved.positionMs.coerceAtLeast(0L)

        player.setMediaItems(mediaItems, safeIndex, safePos)
        player.playWhenReady = false
        if (!isPlaylistCtx && player.repeatMode == Player.REPEAT_MODE_ALL) {
            player.repeatMode = Player.REPEAT_MODE_OFF
        }
        onStateRestored()
        Log.i(
            TAG,
            "Stato player ripristinato (non-blocking): ${restoredTracks.size} brani, indice=$safeIndex, pos=${safePos}ms, playlist=$isPlaylistCtx"
        )
    }

    fun release() {
        debounceJob?.cancel()
        persistScope.cancel()
    }

    private fun captureSnapshot(player: Player): PlaybackSnapshot? {
        val count = player.mediaItemCount
        if (count == 0) return null
        val tracks = (0 until count).map { idx ->
            TrackMediaItemMapper.fromMediaItem(player.getMediaItemAt(idx))
        }
        return PlaybackSnapshot(
            tracks = tracks,
            currentIndex = player.currentMediaItemIndex.coerceAtLeast(0),
            currentPosMs = player.currentPosition.coerceAtLeast(0L),
            isPlaylistContext = TrackMediaItemMapper.isPlaylistContext(player.currentMediaItem)
        )
    }

    private suspend fun writeSnapshot(snapshot: PlaybackSnapshot) {
        persistMutex.withLock {
            try {
                val encoded = json.encodeToString(snapshot.tracks)
                settingsDataStore.savePlaybackState(
                    queueJson = encoded,
                    queueIndex = snapshot.currentIndex,
                    positionMs = snapshot.currentPosMs,
                    isPlaylistContext = snapshot.isPlaylistContext
                )
            } catch (e: Exception) {
                Log.w(TAG, "Errore salvataggio stato player: ${e.message}")
            }
        }
    }

    private data class PlaybackSnapshot(
        val tracks: List<Track>,
        val currentIndex: Int,
        val currentPosMs: Long,
        val isPlaylistContext: Boolean
    )

    companion object {
        private const val TAG = "GMusicAudio"
        private const val PERSIST_DEBOUNCE_MS = 500L
        private const val DESTROY_PERSIST_TIMEOUT_MS = 1_500L
    }
}
