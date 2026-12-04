package com.gmusic.app.ui.settings

import androidx.annotation.OptIn
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.cache.SimpleCache
import com.gmusic.app.data.auth.AuthCredentialStore
import com.gmusic.app.data.download.OfflineDownloadController
import com.gmusic.app.data.local.EqualizerPreset
import com.gmusic.app.data.local.SettingsDataStore
import com.gmusic.app.data.local.UserSettings
import com.gmusic.app.data.repository.MusicRepository
import com.gmusic.app.di.DownloadCache
import com.gmusic.app.di.PlaybackCache
import com.gmusic.app.playback.cache.GMusicRetentionCacheEvictor
import com.gmusic.app.playback.cache.QueueMemoryBuffer
import com.gmusic.app.playback.equalizer.AudioEffectsSupport
import com.gmusic.app.playback.equalizer.GMusicEqualizerManager
import dagger.hilt.android.lifecycle.HiltViewModel
import javax.inject.Inject
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch

@OptIn(UnstableApi::class)
@HiltViewModel
class SettingsViewModel @Inject constructor(
    private val settingsDataStore: SettingsDataStore,
    private val equalizerManager: GMusicEqualizerManager,
    private val offlineDownloadController: OfflineDownloadController,
    private val authCredentialStore: AuthCredentialStore,
    @PlaybackCache private val playbackCache: SimpleCache,
    @DownloadCache private val downloadCache: SimpleCache,
    private val queueMemoryBuffer: QueueMemoryBuffer,
    private val retentionEvictor: GMusicRetentionCacheEvictor,
    musicRepository: MusicRepository
) : ViewModel() {

    val accountAvatarUrl: StateFlow<String?> = musicRepository.accountAvatarUrl
    val accountName: StateFlow<String?> = musicRepository.accountName

    val settings: StateFlow<UserSettings> = settingsDataStore.settingsFlow
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), UserSettings())

    val effectsSupport: StateFlow<AudioEffectsSupport> = equalizerManager.support

    val isLoggedIn: StateFlow<Boolean> = authCredentialStore.isLoggedIn

    private val _playbackCacheSizeMb = MutableStateFlow(0.0)
    val playbackCacheSizeMb: StateFlow<Double> = _playbackCacheSizeMb.asStateFlow()

    private val _downloadCacheSizeMb = MutableStateFlow(0.0)
    val downloadCacheSizeMb: StateFlow<Double> = _downloadCacheSizeMb.asStateFlow()

    private val _ramQueueSizeMb = MutableStateFlow(0.0)
    val ramQueueSizeMb: StateFlow<Double> = _ramQueueSizeMb.asStateFlow()

    private val _ramQueueTrackCount = MutableStateFlow(0)
    val ramQueueTrackCount: StateFlow<Int> = _ramQueueTrackCount.asStateFlow()

    private val _protectedHistoryCount = MutableStateFlow(0)
    val protectedHistoryCount: StateFlow<Int> = _protectedHistoryCount.asStateFlow()

    private val _cacheSizeMb = MutableStateFlow(0L)
    val cacheSizeMb: StateFlow<Long> = _cacheSizeMb.asStateFlow()

    init {
        refreshCacheSize()
    }

    fun refreshCacheSize() {
        viewModelScope.launch(Dispatchers.IO) {
            val playbackBytes = try { playbackCache.cacheSpace } catch (_: Exception) { 0L }
            val downloadBytes = try { downloadCache.cacheSpace } catch (_: Exception) { 0L }
            val ramBytes = try { queueMemoryBuffer.sizeBytes() } catch (_: Exception) { 0L }
            val ramTracks = try { queueMemoryBuffer.trackCount() } catch (_: Exception) { 0 }
            val protectedCount = try { retentionEvictor.getProtectedCount() } catch (_: Exception) { 0 }

            _playbackCacheSizeMb.value = playbackBytes / BYTES_PER_MB
            _downloadCacheSizeMb.value = downloadBytes / BYTES_PER_MB
            _ramQueueSizeMb.value = ramBytes / BYTES_PER_MB
            _ramQueueTrackCount.value = ramTracks
            _protectedHistoryCount.value = protectedCount
            _cacheSizeMb.value = (playbackBytes + downloadBytes) / (1024L * 1024L)
        }
    }

    fun clearAudioCache() {
        viewModelScope.launch(Dispatchers.IO) {
            val keys = try {
                playbackCache.keys.toList()
            } catch (_: Exception) {
                emptyList()
            }
            keys.forEach { key ->
                try {
                    playbackCache.removeResource(key)
                } catch (_: Exception) {
                }
            }
            queueMemoryBuffer.clear()
            refreshCacheSize()
        }
    }

    fun deleteAllDownloads() {
        offlineDownloadController.removeAllDownloads()
        viewModelScope.launch(Dispatchers.IO) {
            repeat(4) {
                delay(400L)
                refreshCacheSize()
                if (_downloadCacheSizeMb.value <= 0.05) return@launch
            }
        }
    }

    fun setQueuePreCacheCount(count: Int) {
        viewModelScope.launch { settingsDataStore.setQueuePreCacheCount(count) }
    }

    fun setCrossfadeSeconds(seconds: Int) {
        viewModelScope.launch { settingsDataStore.setCrossfadeSeconds(seconds) }
    }

    fun setHighAudioQuality(high: Boolean) {
        viewModelScope.launch { settingsDataStore.setHighAudioQuality(high) }
    }

    fun setEqEnabled(enabled: Boolean) {
        viewModelScope.launch { settingsDataStore.setEqEnabled(enabled) }
    }

    fun selectEqPreset(preset: EqualizerPreset) {
        viewModelScope.launch { settingsDataStore.applyEqPreset(preset) }
    }

    fun setEqBandDb(bandIndex: Int, dbValue: Int) {
        val current = settings.value.eqBandsDb
        viewModelScope.launch { settingsDataStore.setEqBandDb(bandIndex, dbValue, current) }
    }

    fun setBassBoostPercent(percent: Int) {
        viewModelScope.launch { settingsDataStore.setBassBoostPercent(percent) }
    }

    fun setVirtualizerPercent(percent: Int) {
        viewModelScope.launch { settingsDataStore.setVirtualizerPercent(percent) }
    }

    fun saveInstances(pipedCsv: String, invidiousCsv: String) {
        viewModelScope.launch {
            settingsDataStore.setPipedInstancesCsv(pipedCsv)
            settingsDataStore.setInvidiousInstancesCsv(invidiousCsv)
        }
    }

    fun saveManualCookie(cookie: String, visitorData: String? = null) {
        authCredentialStore.saveCredentials(cookie, visitorData)
    }

    fun setSyncPlaybackToYouTube(enabled: Boolean) {
        viewModelScope.launch { settingsDataStore.setSyncPlaybackToYouTube(enabled) }
    }

    fun logout() {
        authCredentialStore.clearCredentials()
    }

    private companion object {
        const val BYTES_PER_MB = 1024.0 * 1024.0
    }
}
