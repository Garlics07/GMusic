package com.gmusic.app.ui.player

import com.gmusic.app.data.local.SettingsDataStore
import com.gmusic.app.domain.model.Track
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withContext
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json

data class RestoredPlaybackState(
    val queue: List<Track>,
    val index: Int,
    val positionMs: Long,
    val isPlaylistContext: Boolean
)

/**
 * Persists and restores the last active playback queue and position in SettingsDataStore.
 */
@Singleton
class PlayerStatePersistence @Inject constructor(
    private val settingsDataStore: SettingsDataStore
) {
    private val json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
    }

    suspend fun restoreSavedState(): RestoredPlaybackState? = withContext(Dispatchers.IO) {
        val saved = settingsDataStore.settingsFlow.first()
        if (saved.lastQueueJson.isBlank()) return@withContext null
        val restoredQueue = try {
            json.decodeFromString<List<Track>>(saved.lastQueueJson)
        } catch (_: Exception) {
            emptyList()
        }
        if (restoredQueue.isEmpty()) return@withContext null
        RestoredPlaybackState(
            queue = restoredQueue,
            index = saved.lastQueueIndex.coerceIn(0, restoredQueue.lastIndex),
            positionMs = saved.lastPositionMs.coerceAtLeast(0L),
            isPlaylistContext = saved.lastIsPlaylistContext
        )
    }

    suspend fun saveState(
        queue: List<Track>,
        index: Int,
        positionMs: Long,
        isPlaylistContext: Boolean
    ) {
        if (queue.isEmpty()) return
        withContext(Dispatchers.IO) {
            try {
                val encoded = json.encodeToString(queue)
                settingsDataStore.savePlaybackState(
                    queueJson = encoded,
                    queueIndex = index.coerceAtLeast(0),
                    positionMs = positionMs.coerceAtLeast(0L),
                    isPlaylistContext = isPlaylistContext
                )
            } catch (_: Exception) {
            }
        }
    }

    suspend fun clearState() {
        withContext(Dispatchers.IO) {
            try {
                settingsDataStore.savePlaybackState("", 0, 0L)
            } catch (_: Exception) {
            }
        }
    }
}
