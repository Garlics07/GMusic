package com.gmusic.app.ui.player

import android.content.ComponentName
import android.content.Context
import androidx.core.content.ContextCompat
import androidx.media3.common.MediaItem
import androidx.media3.common.Player
import androidx.media3.session.MediaController
import androidx.media3.session.SessionToken
import com.gmusic.app.domain.model.Track
import com.gmusic.app.playback.queue.TrackMediaItemMapper
import com.gmusic.app.playback.service.GMusicMediaLibraryService
import com.google.common.util.concurrent.ListenableFuture

internal data class ControllerSnapshot(
    val currentTrack: Track?,
    val queue: List<Track>,
    val currentQueueIndex: Int,
    val isPlaying: Boolean,
    val isBuffering: Boolean,
    val currentPositionMs: Long,
    val durationMs: Long,
    val shuffleEnabled: Boolean,
    val repeatMode: Int,
    val isPlaylistContext: Boolean
)

/**
 * Bridges Media3 MediaController lifecycle, listeners, and transport commands on the main thread.
 */
internal class PlayerControllerBridge(
    private val context: Context,
    private val onControllerSnapshot: (ControllerSnapshot) -> Unit,
    private val onNeedRestoredQueueFallback: (MediaController) -> Boolean
) {
    private var controllerFuture: ListenableFuture<MediaController>? = null
    private var mediaController: MediaController? = null
    private var pendingPlayRequest: PendingPlayRequest? = null

    fun connect() {
        val sessionToken = SessionToken(
            context,
            ComponentName(context, GMusicMediaLibraryService::class.java)
        )
        val future = MediaController.Builder(context, sessionToken).buildAsync()
        controllerFuture = future
        future.addListener(
            {
                try {
                    val controller = future.get()
                    mediaController = controller
                    attachControllerListener(controller)
                    syncFromController(controller)
                    pendingPlayRequest?.let { pending ->
                        pendingPlayRequest = null
                        if (pending.isSearchResult) {
                            playTrackFromSearch(pending.track)
                        } else {
                            playTrack(
                                track = pending.track,
                                queueContext = pending.queueContext,
                                isArtistPlayback = pending.isArtistPlayback,
                                artistName = pending.artistName,
                                artistId = pending.artistId,
                                isPlaylistContext = pending.isPlaylistContext
                            )
                        }
                    }
                } catch (_: Exception) {
                }
            },
            ContextCompat.getMainExecutor(context)
        )
    }

    private fun attachControllerListener(controller: MediaController) {
        controller.addListener(object : Player.Listener {
            override fun onEvents(player: Player, events: Player.Events) {
                syncFromController(controller)
            }

            override fun onMediaItemTransition(mediaItem: MediaItem?, reason: Int) {
                syncFromController(controller)
            }
        })
    }

    private fun syncFromController(controller: MediaController) {
        if (controller.mediaItemCount == 0 && onNeedRestoredQueueFallback(controller)) {
            return
        }
        val currentItem = controller.currentMediaItem
        val track = currentItem?.let { TrackMediaItemMapper.fromMediaItem(it) }
        val isPlaylist = TrackMediaItemMapper.isPlaylistContext(currentItem)
        val queueList = (0 until controller.mediaItemCount).map { idx ->
            TrackMediaItemMapper.fromMediaItem(controller.getMediaItemAt(idx))
        }
        val duration = controller.duration.takeIf { it > 0 }
            ?: ((track?.durationSeconds ?: 0L) * 1000L)

        onControllerSnapshot(
            ControllerSnapshot(
                currentTrack = track,
                queue = queueList,
                currentQueueIndex = controller.currentMediaItemIndex.coerceAtLeast(0),
                isPlaying = controller.isPlaying,
                isBuffering = controller.playbackState == Player.STATE_BUFFERING,
                currentPositionMs = controller.currentPosition.coerceAtLeast(0L),
                durationMs = duration.coerceAtLeast(0L),
                shuffleEnabled = controller.shuffleModeEnabled,
                repeatMode = controller.repeatMode,
                isPlaylistContext = isPlaylist
            )
        )
    }

    fun prepareRestoredQueueIfEmpty(
        queue: List<Track>,
        index: Int,
        positionMs: Long,
        isPlaylistContext: Boolean
    ): Boolean {
        val controller = mediaController ?: return false
        if (controller.mediaItemCount != 0 || queue.isEmpty()) return false
        val safeIdx = index.coerceIn(0, queue.lastIndex)
        val mediaItems = queue.map {
            TrackMediaItemMapper.toMediaItem(it, isPlaylistContext = isPlaylistContext)
        }
        controller.setMediaItems(mediaItems, safeIdx, positionMs.coerceAtLeast(0L))
        controller.playWhenReady = false
        controller.prepare()
        return true
    }

    fun playTrackFromSearch(track: Track) {
        val controller = mediaController
        if (controller == null) {
            pendingPlayRequest = PendingPlayRequest(
                track = track,
                queueContext = listOf(track),
                isPlaylistContext = false,
                isSearchResult = true
            )
            return
        }
        if (controller.repeatMode == Player.REPEAT_MODE_ALL) {
            controller.repeatMode = Player.REPEAT_MODE_OFF
        }
        val searchItem = TrackMediaItemMapper.toMediaItem(
            track = track,
            isPlaylistContext = false,
            isSearchResult = true
        )
        controller.setMediaItems(listOf(searchItem), 0, 0L)
        controller.prepare()
        controller.play()
    }

    fun playTrack(
        track: Track,
        queueContext: List<Track>,
        isArtistPlayback: Boolean,
        artistName: String?,
        artistId: String?,
        isPlaylistContext: Boolean
    ) {
        val items = queueContext.ifEmpty { listOf(track) }
        val startIndex = items.indexOfFirst { it.id == track.id }.coerceAtLeast(0)
        val controller = mediaController
        if (controller == null) {
            pendingPlayRequest = PendingPlayRequest(
                track = track,
                queueContext = queueContext,
                isArtistPlayback = isArtistPlayback,
                artistName = artistName,
                artistId = artistId,
                isPlaylistContext = isPlaylistContext
            )
            return
        }
        if (!isPlaylistContext && controller.repeatMode == Player.REPEAT_MODE_ALL) {
            controller.repeatMode = Player.REPEAT_MODE_OFF
        }
        val mediaItems = items.map {
            TrackMediaItemMapper.toMediaItem(
                track = it,
                artistContextName = if (isArtistPlayback) (artistName ?: track.artistName) else null,
                artistContextId = if (isArtistPlayback) (artistId ?: track.artistId) else null,
                isPlaylistContext = isPlaylistContext
            )
        }
        controller.setMediaItems(mediaItems, startIndex, 0L)
        controller.prepare()
        controller.play()
    }

    fun playQueueIndex(index: Int) {
        val controller = mediaController ?: return
        if (index in 0 until controller.mediaItemCount) {
            controller.seekToDefaultPosition(index)
            controller.play()
        }
    }

    fun moveQueueItem(fromIndex: Int, toIndex: Int) {
        val controller = mediaController ?: return
        if (fromIndex in 0 until controller.mediaItemCount && toIndex in 0 until controller.mediaItemCount) {
            controller.moveMediaItem(fromIndex, toIndex)
            syncFromController(controller)
        }
    }

    fun removeQueueItem(index: Int) {
        val controller = mediaController ?: return
        if (index in 0 until controller.mediaItemCount && controller.mediaItemCount > 1) {
            controller.removeMediaItem(index)
            syncFromController(controller)
        }
    }

    fun togglePlayPause() {
        val controller = mediaController ?: return
        if (controller.isPlaying) {
            controller.pause()
        } else {
            if (controller.playbackState == Player.STATE_IDLE) {
                controller.prepare()
            }
            controller.play()
        }
    }

    fun seekTo(positionMs: Long) {
        mediaController?.seekTo(positionMs.coerceAtLeast(0L))
    }

    fun skipNext() {
        val controller = mediaController ?: return
        if (controller.hasNextMediaItem()) {
            controller.seekToNextMediaItem()
        } else {
            controller.seekTo(0L)
        }
    }

    fun skipPrevious() {
        val controller = mediaController ?: return
        if (controller.currentPosition > 3_500L || !controller.hasPreviousMediaItem()) {
            controller.seekTo(0L)
        } else {
            controller.seekToPreviousMediaItem()
        }
    }

    fun stopAndDismiss() {
        val controller = mediaController ?: return
        controller.stop()
        controller.clearMediaItems()
    }

    fun toggleShuffle() {
        val controller = mediaController ?: return
        controller.shuffleModeEnabled = !controller.shuffleModeEnabled
    }

    fun cycleRepeatMode(isPlaylistContext: Boolean) {
        val controller = mediaController ?: return
        controller.repeatMode = if (isPlaylistContext) {
            when (controller.repeatMode) {
                Player.REPEAT_MODE_OFF -> Player.REPEAT_MODE_ALL
                Player.REPEAT_MODE_ALL -> Player.REPEAT_MODE_ONE
                else -> Player.REPEAT_MODE_OFF
            }
        } else {
            when (controller.repeatMode) {
                Player.REPEAT_MODE_OFF -> Player.REPEAT_MODE_ONE
                else -> Player.REPEAT_MODE_OFF
            }
        }
    }

    fun pollProgressIfPlaying(): Pair<Long, Long>? {
        val controller = mediaController ?: return null
        if (!controller.isPlaying) return null
        val pos = controller.currentPosition.coerceAtLeast(0L)
        val dur = controller.duration.takeIf { it > 0 } ?: -1L
        return pos to dur
    }

    fun release() {
        controllerFuture?.let { MediaController.releaseFuture(it) }
        controllerFuture = null
        mediaController = null
    }
}
