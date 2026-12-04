package com.gmusic.app.playback.player

import android.util.Log
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.Timeline
import androidx.media3.exoplayer.ExoPlayer
import com.gmusic.app.data.repository.MusicRepository
import com.gmusic.app.data.stream.StreamResolver
import com.gmusic.app.playback.cache.HistoryProtectedCacheEvictor
import com.gmusic.app.playback.cache.TrackPreCacheManager
import com.gmusic.app.playback.equalizer.GMusicEqualizerManager
import com.gmusic.app.playback.queue.AutoplayController
import com.gmusic.app.playback.queue.QueueResolutionManager
import com.gmusic.app.playback.queue.TrackMediaItemMapper
import com.gmusic.app.playback.service.PlaybackEventBus
import com.gmusic.app.playback.service.PlaybackUiEvent
import com.gmusic.app.playback.session.SessionControlsManager
import com.gmusic.app.playback.state.PlaybackStatePersistenceManager
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Coordinates [ExoPlayer] callbacks across equalizer, session layout/widget updates,
 * debounced state persistence, proactive pre-caching, infinite autoplay, and safe error recovery.
 */
class PlayerEventCoordinator(
    private val player: ExoPlayer,
    private val serviceScope: CoroutineScope,
    private val musicRepository: MusicRepository,
    private val streamResolver: StreamResolver,
    private val equalizerManager: GMusicEqualizerManager,
    private val playbackEventBus: PlaybackEventBus,
    private val sessionControlsManager: SessionControlsManager,
    private val persistenceManager: PlaybackStatePersistenceManager,
    private val preCacheManager: TrackPreCacheManager,
    private val queueResolutionManager: QueueResolutionManager,
    private val autoplayController: AutoplayController,
    private val cacheEvictor: HistoryProtectedCacheEvictor
) {
    private val retryAttempts = ConcurrentHashMap<String, Int>()

    fun attach() {
        player.addListener(object : Player.Listener {
            override fun onAudioSessionIdChanged(audioSessionId: Int) {
                equalizerManager.onAudioSessionIdChanged(audioSessionId)
            }

            override fun onPlaybackStateChanged(playbackState: Int) {
                if (playbackState == Player.STATE_READY) {
                    player.currentMediaItem?.mediaId?.let { retryAttempts.remove(it) }
                }
            }

            override fun onIsPlayingChanged(isPlaying: Boolean) {
                sessionControlsManager.syncWidgetAndCustomLayout()
                persistenceManager.schedulePersist(player)
            }

            override fun onTimelineChanged(timeline: Timeline, reason: Int) {
                persistenceManager.schedulePersist(player)
            }

            override fun onShuffleModeEnabledChanged(shuffleModeEnabled: Boolean) {
                sessionControlsManager.updateSessionCustomLayout()
            }

            override fun onRepeatModeChanged(repeatMode: Int) {
                if (repeatMode == Player.REPEAT_MODE_ALL &&
                    !TrackMediaItemMapper.isPlaylistContext(player.currentMediaItem)
                ) {
                    player.repeatMode = Player.REPEAT_MODE_OFF
                    return
                }
                sessionControlsManager.updateSessionCustomLayout()
            }

            override fun onMediaItemTransition(mediaItem: MediaItem?, reason: Int) {
                if (mediaItem == null) {
                    sessionControlsManager.syncWidgetAndCustomLayout()
                    return
                }
                val currentTrack = TrackMediaItemMapper.fromMediaItem(mediaItem)
                val isPlaylistCtx = TrackMediaItemMapper.isPlaylistContext(mediaItem)
                queueResolutionManager.knownTracks[currentTrack.id] = currentTrack
                retryAttempts.remove(currentTrack.id)
                cacheEvictor.markPlayed(currentTrack.id)
                Log.i(TAG, "In riproduzione: ${currentTrack.title} - ${currentTrack.artistName} (${currentTrack.id})")

                queueResolutionManager.ensureValidRepeatModeForContext(player, isPlaylistCtx)
                autoplayController.updateContextOnTransition(mediaItem, currentTrack, player)

                sessionControlsManager.updateSessionCustomLayout()
                persistenceManager.schedulePersist(player)

                serviceScope.launch {
                    musicRepository.recordTrackPlayed(currentTrack)
                }

                sessionControlsManager.observeCurrentTrackLike(currentTrack.id)
                preCacheManager.schedulePreCache(player)

                autoplayController.maybeFetchAutoplay(
                    player = player,
                    currentTrack = currentTrack,
                    isPlaylistContext = isPlaylistCtx,
                    scope = serviceScope,
                    onItemsAdded = { persistenceManager.schedulePersist(player) }
                )
            }

            override fun onPlayerError(error: PlaybackException) {
                val currentItem = player.currentMediaItem ?: return
                val videoId = currentItem.mediaId
                val title = currentItem.mediaMetadata.title?.toString() ?: videoId
                Log.e(TAG, "Errore ExoPlayer per $title ($videoId): ${error.errorCodeName}", error)

                val isNetworkError = error.errorCode == PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_FAILED ||
                    error.errorCode == PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_TIMEOUT ||
                    error.errorCode == PlaybackException.ERROR_CODE_IO_UNSPECIFIED
                val attempt = (retryAttempts[videoId] ?: 0) + 1
                val maxAttempts = if (isNetworkError) MAX_NETWORK_ATTEMPTS else MAX_OTHER_ATTEMPTS
                if (attempt > maxAttempts) {
                    retryAttempts.remove(videoId)
                    skipAfterFailure(videoId, title)
                    return
                }
                retryAttempts[videoId] = attempt

                // Errori di rete: backoff 1s,2s,4s,8s... mantenendo la posizione; refresh URL dal 2° tentativo
                // (URL scaduto o legato al vecchio IP dopo cambio rete) e per errori non di rete.
                val refreshUrl = !isNetworkError || attempt >= 2
                val backoffMs = if (isNetworkError) (1_000L shl (attempt - 1).coerceAtMost(3)) else 0L
                val currentPos = player.currentPosition.coerceAtLeast(0L)
                Log.w(TAG, "Retry $attempt/$maxAttempts per $videoId (rete=$isNetworkError, refresh=$refreshUrl, attesa=${backoffMs}ms)")

                serviceScope.launch {
                    if (backoffMs > 0) delay(backoffMs)
                    if (player.currentMediaItem?.mediaId != videoId) return@launch
                    if (refreshUrl) {
                        val refreshed = withContext(Dispatchers.IO) {
                            try {
                                streamResolver.resolveStreamUrl(videoId, forceRefresh = true)
                                true
                            } catch (e: Exception) {
                                Log.e(TAG, "Ri-risoluzione fallita per $videoId: ${e.message}")
                                false
                            }
                        }
                        if (player.currentMediaItem?.mediaId != videoId) return@launch
                        if (!refreshed && !isNetworkError) {
                            skipAfterFailure(videoId, title)
                            return@launch
                        }
                    }
                    player.seekTo(player.currentMediaItemIndex, currentPos)
                    player.prepare()
                    player.play()
                }
            }
        })
    }

    private fun skipAfterFailure(expectedVideoId: String, failedTitle: String) {
        if (player.currentMediaItem?.mediaId != expectedVideoId) return
        playbackEventBus.tryEmit(PlaybackUiEvent.StreamErrorSkipped(failedTitle))
        if (player.hasNextMediaItem()) {
            player.seekToNextMediaItem()
            player.prepare()
            player.play()
        } else {
            player.stop()
        }
    }

    companion object {
        private const val TAG = "GMusicAudio"
        private const val MAX_NETWORK_ATTEMPTS = 12
        private const val MAX_OTHER_ATTEMPTS = 2
    }
}
