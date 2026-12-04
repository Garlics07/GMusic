package com.gmusic.app.data.local

import android.content.Context
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.intPreferencesKey
import androidx.datastore.preferences.core.longPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import com.gmusic.app.R
import dagger.hilt.android.qualifiers.ApplicationContext
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map

private val Context.dataStore by preferencesDataStore(name = "gmusic_settings")
private val Context.playbackStateDataStore by preferencesDataStore(name = "gmusic_playback_state")

data class EqualizerPreset(
    val id: String,
    val bandsDb: List<Int> // 60 Hz, 230 Hz, 910 Hz, 3.6 kHz, 14 kHz (-15..+15 dB)
) {
    val nameRes: Int
        get() = when (id) {
            "bass_boost" -> R.string.eq_preset_bass_boost
            "rock" -> R.string.eq_preset_rock
            "pop" -> R.string.eq_preset_pop
            "jazz" -> R.string.eq_preset_jazz
            "vocale" -> R.string.eq_preset_vocal
            else -> R.string.eq_preset_normal
        }

    companion object {
        val ALL_PRESETS = listOf(
            EqualizerPreset("normale", listOf(0, 0, 0, 0, 0)),
            EqualizerPreset("bass_boost", listOf(6, 4, 0, 0, 0)),
            EqualizerPreset("rock", listOf(4, 2, -2, 3, 5)),
            EqualizerPreset("pop", listOf(-1, 2, 4, 2, -1)),
            EqualizerPreset("jazz", listOf(3, 1, -2, 2, 4)),
            EqualizerPreset("vocale", listOf(-2, 0, 4, 3, 0))
        )
    }
}

data class SavedPlaybackState(
    val queueJson: String = "",
    val queueIndex: Int = 0,
    val positionMs: Long = 0L,
    val isPlaylistContext: Boolean = false
) {
    val lastQueueJson: String get() = queueJson
    val lastQueueIndex: Int get() = queueIndex
    val lastPositionMs: Long get() = positionMs
    val lastIsPlaylistContext: Boolean get() = isPlaylistContext
}

data class UserSettings(
    val crossfadeSeconds: Int = 0,
    val highAudioQuality: Boolean = true,
    val queuePreCacheCount: Int = 5,
    val eqEnabled: Boolean = false,
    val eqPresetId: String = "normale",
    val eqBandsDb: List<Int> = listOf(0, 0, 0, 0, 0),
    val bassBoostPercent: Int = 0,
    val virtualizerPercent: Int = 0,
    val pipedInstancesCsv: String = DEFAULT_PIPED_INSTANCES.joinToString(","),
    val invidiousInstancesCsv: String = DEFAULT_INVIDIOUS_INSTANCES.joinToString(","),
    val syncPlaybackToYouTube: Boolean = false,
    val lastQueueJson: String = "",
    val lastQueueIndex: Int = 0,
    val lastPositionMs: Long = 0L,
    val lastIsPlaylistContext: Boolean = false
) {
    val pipedInstances: List<String>
        get() = pipedInstancesCsv.split(",").map { it.trim().trimEnd('/') }.filter { it.isNotEmpty() }

    val invidiousInstances: List<String>
        get() = invidiousInstancesCsv.split(",").map { it.trim().trimEnd('/') }.filter { it.isNotEmpty() }

    companion object {
        val DEFAULT_PIPED_INSTANCES = listOf(
            "https://pipedapi.kavin.rocks",
            "https://pipedapi.tokhmi.xyz",
            "https://pipedapi.drgns.space"
        )
        val DEFAULT_INVIDIOUS_INSTANCES = listOf(
            "https://inv.nadeko.net",
            "https://invidious.nerdvpn.de",
            "https://invidious.privacyredirect.com"
        )
    }
}

@Singleton
class SettingsDataStore @Inject constructor(
    @ApplicationContext private val context: Context
) {
    private object Keys {
        val CROSSFADE_SEC = intPreferencesKey("crossfade_seconds")
        val HIGH_AUDIO_QUALITY = booleanPreferencesKey("high_audio_quality")
        val QUEUE_PRECACHE_COUNT = intPreferencesKey("queue_precache_count")
        val EQ_ENABLED = booleanPreferencesKey("eq_enabled")
        val EQ_PRESET_ID = stringPreferencesKey("eq_preset_id")
        val EQ_BANDS_CSV = stringPreferencesKey("eq_bands_csv")
        val BASS_BOOST_PCT = intPreferencesKey("bass_boost_pct")
        val VIRTUALIZER_PCT = intPreferencesKey("virtualizer_pct")
        val PIPED_INSTANCES = stringPreferencesKey("piped_instances_csv")
        val INVIDIOUS_INSTANCES = stringPreferencesKey("invidious_instances_csv")
        val SYNC_PLAYBACK_TO_YT = booleanPreferencesKey("sync_playback_to_yt")

        // Chiavi legacy lette una sola volta per migrazione da gmusic_settings -> gmusic_playback_state
        val LEGACY_LAST_QUEUE_JSON = stringPreferencesKey("last_queue_json")
        val LEGACY_LAST_QUEUE_INDEX = intPreferencesKey("last_queue_index")
        val LEGACY_LAST_POSITION_MS = longPreferencesKey("last_position_ms")
        val LEGACY_LAST_IS_PLAYLIST_CONTEXT = booleanPreferencesKey("last_is_playlist_context")
    }

    private object PlaybackKeys {
        val LAST_QUEUE_JSON = stringPreferencesKey("last_queue_json")
        val LAST_QUEUE_INDEX = intPreferencesKey("last_queue_index")
        val LAST_POSITION_MS = longPreferencesKey("last_position_ms")
        val LAST_IS_PLAYLIST_CONTEXT = booleanPreferencesKey("last_is_playlist_context")
    }

    val settingsFlow: Flow<UserSettings> = context.dataStore.data.map { prefs ->
        val bands = prefs[Keys.EQ_BANDS_CSV]
            ?.split(",")
            ?.mapNotNull { it.trim().toIntOrNull()?.coerceIn(-15, 15) }
            ?.takeIf { it.size == 5 }
            ?: listOf(0, 0, 0, 0, 0)

        UserSettings(
            crossfadeSeconds = prefs[Keys.CROSSFADE_SEC] ?: 0,
            highAudioQuality = prefs[Keys.HIGH_AUDIO_QUALITY] ?: true,
            queuePreCacheCount = sanitizePreCacheCount(prefs[Keys.QUEUE_PRECACHE_COUNT] ?: 5),
            eqEnabled = prefs[Keys.EQ_ENABLED] ?: false,
            eqPresetId = prefs[Keys.EQ_PRESET_ID] ?: "normale",
            eqBandsDb = bands,
            bassBoostPercent = (prefs[Keys.BASS_BOOST_PCT] ?: 0).coerceIn(0, 100),
            virtualizerPercent = (prefs[Keys.VIRTUALIZER_PCT] ?: 0).coerceIn(0, 100),
            pipedInstancesCsv = prefs[Keys.PIPED_INSTANCES]
                ?: UserSettings.DEFAULT_PIPED_INSTANCES.joinToString(","),
            invidiousInstancesCsv = prefs[Keys.INVIDIOUS_INSTANCES]
                ?: UserSettings.DEFAULT_INVIDIOUS_INSTANCES.joinToString(","),
            syncPlaybackToYouTube = prefs[Keys.SYNC_PLAYBACK_TO_YT] ?: false
        )
    }

    suspend fun setCrossfadeSeconds(seconds: Int) {
        context.dataStore.edit { it[Keys.CROSSFADE_SEC] = seconds.coerceIn(0, 12) }
    }

    suspend fun setHighAudioQuality(high: Boolean) {
        context.dataStore.edit { it[Keys.HIGH_AUDIO_QUALITY] = high }
    }

    suspend fun setQueuePreCacheCount(count: Int) {
        context.dataStore.edit { it[Keys.QUEUE_PRECACHE_COUNT] = sanitizePreCacheCount(count) }
    }

    suspend fun setEqEnabled(enabled: Boolean) {
        context.dataStore.edit { it[Keys.EQ_ENABLED] = enabled }
    }

    suspend fun applyEqPreset(preset: EqualizerPreset) {
        context.dataStore.edit {
            it[Keys.EQ_PRESET_ID] = preset.id
            it[Keys.EQ_BANDS_CSV] = preset.bandsDb.joinToString(",")
        }
    }

    suspend fun setEqBandDb(bandIndex: Int, dbValue: Int, currentBands: List<Int>) {
        val mutable = currentBands.toMutableList()
        if (bandIndex in 0 until 5) {
            mutable[bandIndex] = dbValue.coerceIn(-15, 15)
        }
        context.dataStore.edit {
            it[Keys.EQ_PRESET_ID] = "custom"
            it[Keys.EQ_BANDS_CSV] = mutable.joinToString(",")
        }
    }

    suspend fun setBassBoostPercent(percent: Int) {
        context.dataStore.edit { it[Keys.BASS_BOOST_PCT] = percent.coerceIn(0, 100) }
    }

    suspend fun setVirtualizerPercent(percent: Int) {
        context.dataStore.edit { it[Keys.VIRTUALIZER_PCT] = percent.coerceIn(0, 100) }
    }

    suspend fun setPipedInstancesCsv(csv: String) {
        context.dataStore.edit { it[Keys.PIPED_INSTANCES] = csv }
    }

    suspend fun setInvidiousInstancesCsv(csv: String) {
        context.dataStore.edit { it[Keys.INVIDIOUS_INSTANCES] = csv }
    }

    suspend fun setSyncPlaybackToYouTube(enabled: Boolean) {
        context.dataStore.edit { it[Keys.SYNC_PLAYBACK_TO_YT] = enabled }
    }

    suspend fun savePlaybackState(
        queueJson: String,
        queueIndex: Int,
        positionMs: Long,
        isPlaylistContext: Boolean = false
    ) {
        context.playbackStateDataStore.edit {
            it[PlaybackKeys.LAST_QUEUE_JSON] = queueJson
            it[PlaybackKeys.LAST_QUEUE_INDEX] = queueIndex.coerceAtLeast(0)
            it[PlaybackKeys.LAST_POSITION_MS] = positionMs.coerceAtLeast(0L)
            it[PlaybackKeys.LAST_IS_PLAYLIST_CONTEXT] = isPlaylistContext
        }
    }

    suspend fun loadPlaybackState(): SavedPlaybackState {
        val playbackPrefs = context.playbackStateDataStore.data.first()
        val storedJson = playbackPrefs[PlaybackKeys.LAST_QUEUE_JSON]
        if (storedJson != null) {
            return SavedPlaybackState(
                queueJson = storedJson,
                queueIndex = (playbackPrefs[PlaybackKeys.LAST_QUEUE_INDEX] ?: 0).coerceAtLeast(0),
                positionMs = (playbackPrefs[PlaybackKeys.LAST_POSITION_MS] ?: 0L).coerceAtLeast(0L),
                isPlaylistContext = playbackPrefs[PlaybackKeys.LAST_IS_PLAYLIST_CONTEXT] ?: false
            )
        }

        // Fallback una tantum dallo store legacy per preservare la coda degli utenti esistenti
        val legacyPrefs = context.dataStore.data.first()
        val legacyJson = legacyPrefs[Keys.LEGACY_LAST_QUEUE_JSON] ?: ""
        val legacyState = SavedPlaybackState(
            queueJson = legacyJson,
            queueIndex = (legacyPrefs[Keys.LEGACY_LAST_QUEUE_INDEX] ?: 0).coerceAtLeast(0),
            positionMs = (legacyPrefs[Keys.LEGACY_LAST_POSITION_MS] ?: 0L).coerceAtLeast(0L),
            isPlaylistContext = legacyPrefs[Keys.LEGACY_LAST_IS_PLAYLIST_CONTEXT] ?: false
        )
        if (legacyJson.isNotBlank()) {
            savePlaybackState(
                queueJson = legacyState.queueJson,
                queueIndex = legacyState.queueIndex,
                positionMs = legacyState.positionMs,
                isPlaylistContext = legacyState.isPlaylistContext
            )
        }
        return legacyState
    }

    suspend fun clearPlaybackState() {
        savePlaybackState(
            queueJson = "",
            queueIndex = 0,
            positionMs = 0L,
            isPlaylistContext = false
        )
    }

    private fun sanitizePreCacheCount(count: Int): Int = when (count) {
        3, 5, 8 -> count
        else -> when {
            count <= 3 -> 3
            count >= 8 -> 8
            else -> 5
        }
    }
}
