package com.gmusic.app.playback.player

import android.util.Log
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.Timeline
import androidx.media3.exoplayer.ExoPlayer
import com.gmusic.app.data.repository.MusicRepository
import com.gmusic.app.data.stream.StreamResolver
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
    private val autoplayController: AutoplayController
) {
    private val retriedTrackIds = ConcurrentHashMap.newKeySet<String>()

    fun attach() {
        player.addListener(object : Player.Listener {
            override fun onAudioSessionIdChanged(audioSessionId: Int) {
                equalizerManager.onAudioSessionIdChanged(audioSessionId)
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
                retriedTrackIds.remove(currentTrack.id)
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

                if (retriedTrackIds.add(videoId)) {
                    Log.w(TAG, "Tentativo di ri-risoluzione e retry automatico per $videoId")
                    val currentPos = player.currentPosition.coerceAtLeast(0L)
                    serviceScope.launch {
                        val refreshed = withContext(Dispatchers.IO) {
                            try {
                                streamResolver.resolveStreamUrl(videoId, forceRefresh = true)
                                true
                            } catch (e: Exception) {
                                Log.e(TAG, "Ri-risoluzione fallita per $videoId: ${e.message}")
                                false
                            }
                        }
                        // Guard against the user switching tracks while forceRefresh was running
                        if (player.currentMediaItem?.mediaId != videoId) {
                            Log.d(TAG, "Retry ignorato: il brano attivo è cambiato rispetto a $videoId")
                            return@launch
                        }
                        if (refreshed) {
                            player.seekTo(player.currentMediaItemIndex, currentPos)
                            player.prepare()
                            player.play()
                        } else {
                            skipAfterFailure(videoId, title)
                        }
                    }
                } else {
                    retriedTrackIds.remove(videoId)
                    skipAfterFailure(videoId, title)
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
    }
}
