package com.gmusic.app.playback.player

import android.content.Context
import android.os.PowerManager
import android.util.Log
import androidx.annotation.OptIn
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.Timeline
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.cache.SimpleCache
import androidx.media3.exoplayer.ExoPlayer
import com.gmusic.app.data.network.NetworkChangeMonitor
import com.gmusic.app.data.repository.MusicRepository
import com.gmusic.app.data.stream.StreamResolver
import com.gmusic.app.playback.cache.GMusicRetentionCacheEvictor
import com.gmusic.app.playback.cache.QueueMemoryBuffer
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
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Coordinates [ExoPlayer] callbacks across equalizer, session layout/widget updates,
 * debounced state persistence, proactive full-track pre-caching, 24h cache retention,
 * infinite autoplay, and tunnel/Doze-resilient error recovery.
 */
@OptIn(UnstableApi::class)
class PlayerEventCoordinator(
    private val context: Context,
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
    private val retentionEvictor: GMusicRetentionCacheEvictor,
    private val networkChangeMonitor: NetworkChangeMonitor,
    private val playbackCache: SimpleCache,
    private val queueMemoryBuffer: QueueMemoryBuffer
) {
    private val retryCounts = ConcurrentHashMap<String, Int>()
    private val pendingRecoveryPositions = ConcurrentHashMap<String, Long>()
    private var timelinePreCacheJob: Job? = null
    private var stablePlaybackResetJob: Job? = null
    private var errorRecoveryJob: Job? = null
    private var playerListener: Player.Listener? = null

    fun attach() {
        val listener = object : Player.Listener {
            override fun onAudioSessionIdChanged(audioSessionId: Int) {
                equalizerManager.onAudioSessionIdChanged(audioSessionId)
            }

            override fun onPlaybackStateChanged(playbackState: Int) {
                Log.d(
                    TAG,
                    "onPlaybackStateChanged: state=${playbackStateName(playbackState)}, mediaId=${player.currentMediaItem?.mediaId}"
                )
            }

            override fun onPlayWhenReadyChanged(playWhenReady: Boolean, reason: Int) {
                Log.d(
                    TAG,
                    "onPlayWhenReadyChanged: playWhenReady=$playWhenReady, reason=$reason"
                )
            }

            override fun onPlaybackSuppressionReasonChanged(playbackSuppressionReason: Int) {
                Log.d(
                    TAG,
                    "onPlaybackSuppressionReasonChanged: reason=$playbackSuppressionReason"
                )
            }

            override fun onIsPlayingChanged(isPlaying: Boolean) {
                sessionControlsManager.syncWidgetAndCustomLayout()
                persistenceManager.schedulePersist(player)

                stablePlaybackResetJob?.cancel()
                if (isPlaying) {
                    val activeId = player.currentMediaItem?.mediaId
                    if (!activeId.isNullOrBlank()) {
                        stablePlaybackResetJob = serviceScope.launch {
                            delay(STABLE_PLAYBACK_RESET_MS)
                            if (player.isPlaying && player.currentMediaItem?.mediaId == activeId) {
                                retryCounts.remove(activeId)
                                pendingRecoveryPositions.remove(activeId)
                            }
                        }
                    }
                }
            }

            override fun onTimelineChanged(timeline: Timeline, reason: Int) {
                persistenceManager.schedulePersist(player)
                if (reason == Player.TIMELINE_CHANGE_REASON_PLAYLIST_CHANGED) {
                    timelinePreCacheJob?.cancel()
                    timelinePreCacheJob = serviceScope.launch {
                        delay(TIMELINE_PRECACHE_DEBOUNCE_MS)
                        preCacheManager.schedulePreCache(player)
                    }
                }
            }

            override fun onShuffleModeEnabledChanged(shuffleModeEnabled: Boolean) {
                sessionControlsManager.updateSessionCustomLayout()
                preCacheManager.schedulePreCache(player)
            }

            override fun onRepeatModeChanged(repeatMode: Int) {
                if (repeatMode == Player.REPEAT_MODE_ALL &&
                    !TrackMediaItemMapper.isPlaylistContext(player.currentMediaItem)
                ) {
                    player.repeatMode = Player.REPEAT_MODE_OFF
                    return
                }
                sessionControlsManager.updateSessionCustomLayout()
                preCacheManager.schedulePreCache(player)
            }

            override fun onMediaItemTransition(mediaItem: MediaItem?, reason: Int) {
                errorRecoveryJob?.cancel()
                stablePlaybackResetJob?.cancel()

                if (mediaItem == null) {
                    sessionControlsManager.syncWidgetAndCustomLayout()
                    return
                }
                val currentTrack = TrackMediaItemMapper.fromMediaItem(mediaItem)
                val isPlaylistCtx = TrackMediaItemMapper.isPlaylistContext(mediaItem)
                queueResolutionManager.knownTracks[currentTrack.id] = currentTrack
                retryCounts.remove(currentTrack.id)
                pendingRecoveryPositions.clear()
                Log.i(TAG, "In riproduzione: ${currentTrack.title} - ${currentTrack.artistName} (${currentTrack.id})")

                queueResolutionManager.ensureValidRepeatModeForContext(player, isPlaylistCtx)
                autoplayController.updateContextOnTransition(mediaItem, currentTrack, player)

                sessionControlsManager.updateSessionCustomLayout()
                persistenceManager.schedulePersist(player)
                sessionControlsManager.observeCurrentTrackLike(currentTrack.id)

                // Avoid false play-history writes, YouTube reporting, and background pre-caching
                // during silent cold-start state restoration before the user presses Play.
                val isSilentColdRestore =
                    reason == Player.MEDIA_ITEM_TRANSITION_REASON_PLAYLIST_CHANGED &&
                        !player.playWhenReady &&
                        player.playbackState == Player.STATE_IDLE
                if (isSilentColdRestore) {
                    return
                }

                retentionEvictor.addHistory24hKey(currentTrack.id)
                serviceScope.launch {
                    musicRepository.recordTrackPlayed(currentTrack)
                }

                preCacheManager.schedulePreCache(player)

                autoplayController.maybeFetchAutoplay(
                    player = player,
                    currentTrack = currentTrack,
                    isPlaylistContext = isPlaylistCtx,
                    scope = serviceScope,
                    onItemsAdded = {
                        persistenceManager.schedulePersist(player)
                        preCacheManager.schedulePreCache(player)
                    }
                )
            }

            override fun onPlayerError(error: PlaybackException) {
                val currentItem = player.currentMediaItem ?: return
                val videoId = currentItem.mediaId
                val title = currentItem.mediaMetadata.title?.toString() ?: videoId
                val shouldResume = player.playWhenReady
                val rawPos = player.currentPosition.coerceAtLeast(0L)
                val currentPos = if (rawPos > 0L) {
                    pendingRecoveryPositions[videoId] = rawPos
                    rawPos
                } else {
                    pendingRecoveryPositions[videoId] ?: 0L
                }

                Log.e(
                    TAG,
                    "onPlayerError: track=$title ($videoId), code=${error.errorCodeName}, pos=${currentPos}ms, shouldResume=$shouldResume",
                    error
                )

                val isCacheOrParseError =
                    error.errorCode == PlaybackException.ERROR_CODE_PARSING_CONTAINER_MALFORMED ||
                        error.errorCode == PlaybackException.ERROR_CODE_PARSING_CONTAINER_UNSUPPORTED ||
                        error.errorCode == PlaybackException.ERROR_CODE_IO_READ_POSITION_OUT_OF_RANGE

                errorRecoveryJob?.cancel()
                errorRecoveryJob = serviceScope.launch {
                    var wakeLock = acquireRecoveryWakeLock()
                    try {
                        if (isCacheOrParseError) {
                            Log.w(TAG, "Errore cache/parser (${error.errorCodeName}) per $videoId: svuoto cache locale del brano")
                            queueMemoryBuffer.remove(videoId)
                            withContext(Dispatchers.IO) {
                                runCatching { playbackCache.removeResource(videoId) }
                            }
                        }
                        // In tunnels / dead zones: wait for network return BEFORE consuming retries or skipping
                        if (!networkChangeMonitor.isCurrentlyOnline()) {
                            Log.w(TAG, "Offline durante errore per $videoId: attendo ritorno rete fino a ${OFFLINE_WAIT_TIMEOUT_MS / 1000}s")
                            val backOnline = networkChangeMonitor.awaitOnline(OFFLINE_WAIT_TIMEOUT_MS)
                            if (player.currentMediaItem?.mediaId != videoId) {
                                Log.d(TAG, "Recovery ignorata: brano attivo cambiato durante attesa rete")
                                return@launch
                            }
                            if (!backOnline) {
                                // Long tunnel (>45s): release WakeLock while parked offline and wait for network return
                                Log.w(TAG, "Rete ancora assente dopo ${OFFLINE_WAIT_TIMEOUT_MS / 1000}s per $videoId: resto in attesa passiva del ritorno rete")
                                releaseWakeLockSafely(wakeLock)
                                wakeLock = null
                                networkChangeMonitor.isOnline.first { it }
                                if (player.currentMediaItem?.mediaId != videoId) {
                                    Log.d(TAG, "Recovery post-galleria ignorata: brano attivo cambiato")
                                    return@launch
                                }
                                wakeLock = acquireRecoveryWakeLock()
                            }
                            Log.i(TAG, "Rete tornata disponibile: riprendo recovery per $videoId")
                        }

                        val resumeAfterRecovery = shouldResume && player.playWhenReady

                        val attempt = retryCounts.compute(videoId) { _, count -> (count ?: 0) + 1 } ?: 1
                        if (attempt > MAX_RETRIES_PER_TRACK) {
                            retryCounts.remove(videoId)
                            skipAfterFailure(videoId, title, shouldResume)
                            return@launch
                        }

                        Log.w(TAG, "Recovery tentativo $attempt/$MAX_RETRIES_PER_TRACK per $videoId (forceRefresh=true)")
                        val refreshed = withContext(Dispatchers.IO) {
                            try {
                                streamResolver.resolveStreamUrl(videoId, forceRefresh = true)
                                true
                            } catch (e: CancellationException) {
                                throw e
                            } catch (e: Exception) {
                                Log.e(TAG, "Ri-risoluzione fallita per $videoId (tentativo $attempt): ${e.message}")
                                false
                            }
                        }

                        // Guard against user switching tracks while forceRefresh was running
                        if (player.currentMediaItem?.mediaId != videoId) {
                            Log.d(TAG, "Retry ignorato: il brano attivo è cambiato rispetto a $videoId")
                            return@launch
                        }

                        if (refreshed) {
                            player.seekTo(player.currentMediaItemIndex, currentPos)
                            player.prepare()
                            if (resumeAfterRecovery) {
                                player.play()
                            }
                        } else if (attempt >= MAX_RETRIES_PER_TRACK) {
                            retryCounts.remove(videoId)
                            skipAfterFailure(videoId, title, resumeAfterRecovery)
                        } else {
                            delay(RETRY_FALLBACK_DELAY_MS * attempt)
                            if (player.currentMediaItem?.mediaId == videoId) {
                                player.seekTo(player.currentMediaItemIndex, currentPos)
                                player.prepare()
                                if (resumeAfterRecovery) {
                                    player.play()
                                }
                            }
                        }
                    } finally {
                        releaseWakeLockSafely(wakeLock)
                    }
                }
            }
        }
        playerListener = listener
        player.addListener(listener)
    }

    fun release() {
        playerListener?.let { player.removeListener(it) }
        playerListener = null
        timelinePreCacheJob?.cancel()
        stablePlaybackResetJob?.cancel()
        errorRecoveryJob?.cancel()
    }

    private fun acquireRecoveryWakeLock(): PowerManager.WakeLock? {
        return try {
            val pm = context.getSystemService(Context.POWER_SERVICE) as? PowerManager ?: return null
            pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, WAKE_LOCK_TAG).apply {
                setReferenceCounted(false)
                acquire(RECOVERY_WAKE_LOCK_TIMEOUT_MS)
            }
        } catch (e: Exception) {
            Log.w(TAG, "Impossibile acquisire WakeLock recovery: ${e.message}")
            null
        }
    }

    private fun releaseWakeLockSafely(wakeLock: PowerManager.WakeLock?) {
        try {
            if (wakeLock?.isHeld == true) {
                wakeLock.release()
            }
        } catch (_: Exception) {
        }
    }

    private fun skipAfterFailure(expectedVideoId: String, failedTitle: String, shouldResume: Boolean) {
        if (player.currentMediaItem?.mediaId != expectedVideoId) return
        playbackEventBus.tryEmit(PlaybackUiEvent.StreamErrorSkipped(failedTitle))
        if (player.hasNextMediaItem()) {
            player.seekToNextMediaItem()
            player.prepare()
            if (shouldResume) {
                player.play()
            }
        } else {
            player.stop()
        }
    }

    private fun playbackStateName(state: Int): String = when (state) {
        Player.STATE_IDLE -> "IDLE"
        Player.STATE_BUFFERING -> "BUFFERING"
        Player.STATE_READY -> "READY"
        Player.STATE_ENDED -> "ENDED"
        else -> "UNKNOWN($state)"
    }

    companion object {
        private const val TAG = "GMusicAudio"
        private const val WAKE_LOCK_TAG = "GMusic:ErrorRecovery"
        private const val RECOVERY_WAKE_LOCK_TIMEOUT_MS = 60_000L
        private const val OFFLINE_WAIT_TIMEOUT_MS = 45_000L
        private const val STABLE_PLAYBACK_RESET_MS = 15_000L
        private const val TIMELINE_PRECACHE_DEBOUNCE_MS = 300L
        private const val RETRY_FALLBACK_DELAY_MS = 1_000L
        private const val MAX_RETRIES_PER_TRACK = 4
    }
}
