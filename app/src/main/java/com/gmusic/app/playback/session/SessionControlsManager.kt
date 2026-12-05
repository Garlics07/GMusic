package com.gmusic.app.playback.session

import android.content.Context
import android.os.Bundle
import androidx.media3.common.Player
import androidx.media3.session.CommandButton
import androidx.media3.session.MediaLibraryService.MediaLibrarySession
import androidx.media3.session.SessionCommand
import com.gmusic.app.R
import com.gmusic.app.data.repository.MusicRepository
import com.gmusic.app.domain.model.Track
import com.gmusic.app.playback.queue.TrackMediaItemMapper
import com.gmusic.app.widget.GMusicGlanceWidget
import com.gmusic.app.widget.WidgetCommandActionCallback
import com.google.common.collect.ImmutableList
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Manages MediaSession custom layout buttons (Like, Shuffle, Repeat),
 * deduplicated Glance widget synchronization, and widget command handling.
 */
class SessionControlsManager(
    private val context: Context,
    private val player: Player,
    private val serviceScope: CoroutineScope,
    private val musicRepository: MusicRepository
) {
    private data class WidgetStateKey(
        val trackId: String?,
        val title: String?,
        val isLiked: Boolean,
        val isPlaying: Boolean
    )

    private var mediaLibrarySession: MediaLibrarySession? = null
    private var currentLikeWatchJob: Job? = null

    @Volatile private var currentTrackLikedState: Boolean = false
    @Volatile private var lastWidgetStateKey: WidgetStateKey? = null

    fun attachSession(session: MediaLibrarySession) {
        mediaLibrarySession = session
        updateSessionCustomLayout()
    }

    fun observeCurrentTrackLike(trackId: String) {
        currentLikeWatchJob?.cancel()
        currentLikeWatchJob = serviceScope.launch {
            musicRepository.observeTrackById(trackId).collectLatest { dbTrack ->
                val isLiked = dbTrack?.isLiked ?: false
                currentTrackLikedState = isLiked
                updateSessionCustomLayout(isLikedOverride = isLiked)
                val currentItem = player.currentMediaItem
                val track = currentItem?.let { TrackMediaItemMapper.fromMediaItem(it).copy(isLiked = isLiked) }
                updateWidgetsIfChanged(track = track, isPlaying = player.isPlaying)
            }
        }
    }

    fun syncWidgetAndCustomLayout() {
        val currentItem = player.currentMediaItem
        val baseTrack = currentItem?.let { TrackMediaItemMapper.fromMediaItem(it) }
        serviceScope.launch {
            val isLiked = if (baseTrack != null) {
                withContext(Dispatchers.IO) {
                    musicRepository.observeTrackById(baseTrack.id).first()?.isLiked ?: false
                }
            } else {
                false
            }
            if (player.currentMediaItem?.mediaId != baseTrack?.id) return@launch
            currentTrackLikedState = isLiked
            updateSessionCustomLayout(isLikedOverride = isLiked)
            updateWidgetsIfChanged(
                track = baseTrack?.copy(isLiked = isLiked),
                isPlaying = player.isPlaying
            )
        }
    }

    fun updateSessionCustomLayout(isLikedOverride: Boolean? = null) {
        val session = mediaLibrarySession ?: return
        val isLiked = isLikedOverride ?: currentTrackLikedState
        val isShuffle = player.shuffleModeEnabled
        val isPlaylist = TrackMediaItemMapper.isPlaylistContext(player.currentMediaItem)
        val repeatMode = player.repeatMode

        val likeButton = CommandButton.Builder(
            if (isLiked) CommandButton.ICON_HEART_FILLED else CommandButton.ICON_HEART_UNFILLED
        )
            .setDisplayName(context.getString(if (isLiked) R.string.player_unlike else R.string.player_like))
            .setSessionCommand(SessionCommand(ACTION_TOGGLE_LIKE, Bundle.EMPTY))
            .build()

        val shuffleButton = CommandButton.Builder(
            if (isShuffle) CommandButton.ICON_SHUFFLE_ON else CommandButton.ICON_SHUFFLE_OFF
        )
            .setDisplayName(
                context.getString(if (isShuffle) R.string.auto_action_shuffle_on else R.string.auto_action_shuffle_off)
            )
            .setSessionCommand(SessionCommand(ACTION_TOGGLE_SHUFFLE, Bundle.EMPTY))
            .build()

        val repeatIcon: Int
        val repeatLabelRes: Int
        if (isPlaylist) {
            when (repeatMode) {
                Player.REPEAT_MODE_ALL -> {
                    repeatIcon = CommandButton.ICON_REPEAT_ALL
                    repeatLabelRes = R.string.player_repeat_all
                }
                Player.REPEAT_MODE_ONE -> {
                    repeatIcon = CommandButton.ICON_REPEAT_ONE
                    repeatLabelRes = R.string.player_repeat_one
                }
                else -> {
                    repeatIcon = CommandButton.ICON_REPEAT_OFF
                    repeatLabelRes = R.string.player_repeat_off
                }
            }
        } else {
            if (repeatMode == Player.REPEAT_MODE_ONE) {
                repeatIcon = CommandButton.ICON_REPEAT_ONE
                repeatLabelRes = R.string.player_repeat_one_on
            } else {
                repeatIcon = CommandButton.ICON_REPEAT_OFF
                repeatLabelRes = R.string.player_repeat_one_off
            }
        }

        val repeatButton = CommandButton.Builder(repeatIcon)
            .setDisplayName(context.getString(repeatLabelRes))
            .setSessionCommand(SessionCommand(ACTION_CYCLE_REPEAT, Bundle.EMPTY))
            .build()

        val buttons = ImmutableList.of(likeButton, shuffleButton, repeatButton)
        session.setMediaButtonPreferences(buttons)
        session.setCustomLayout(buttons)
    }

    fun toggleCurrentTrackLikeFromSession() {
        val currentItem = player.currentMediaItem ?: return
        val track = TrackMediaItemMapper.fromMediaItem(currentItem)
        serviceScope.launch {
            val newLiked = musicRepository.toggleLike(track)
            if (player.currentMediaItem?.mediaId != track.id) return@launch
            currentTrackLikedState = newLiked
            updateSessionCustomLayout(isLikedOverride = newLiked)
            updateWidgetsIfChanged(
                track = track.copy(isLiked = newLiked),
                isPlaying = player.isPlaying
            )
        }
    }

    fun toggleShuffleFromSession() {
        player.shuffleModeEnabled = !player.shuffleModeEnabled
        updateSessionCustomLayout()
    }

    fun cycleRepeatFromSession() {
        val isPlaylist = TrackMediaItemMapper.isPlaylistContext(player.currentMediaItem)
        player.repeatMode = if (isPlaylist) {
            when (player.repeatMode) {
                Player.REPEAT_MODE_OFF -> Player.REPEAT_MODE_ALL
                Player.REPEAT_MODE_ALL -> Player.REPEAT_MODE_ONE
                else -> Player.REPEAT_MODE_OFF
            }
        } else {
            when (player.repeatMode) {
                Player.REPEAT_MODE_OFF -> Player.REPEAT_MODE_ONE
                else -> Player.REPEAT_MODE_OFF
            }
        }
        updateSessionCustomLayout()
    }

    fun handleWidgetCommand(command: String) {
        when (command) {
            WidgetCommandActionCallback.CMD_TOGGLE -> {
                if (player.isPlaying) {
                    player.pause()
                } else if (player.mediaItemCount > 0) {
                    if (player.playbackState == Player.STATE_IDLE) {
                        player.prepare()
                    }
                    player.play()
                }
            }
            WidgetCommandActionCallback.CMD_NEXT -> {
                if (player.hasNextMediaItem()) {
                    player.seekToNextMediaItem()
                    if (player.playbackState == Player.STATE_IDLE) {
                        player.prepare()
                    }
                    player.play()
                }
            }
            WidgetCommandActionCallback.CMD_PREV -> {
                if (player.hasPreviousMediaItem()) {
                    player.seekToPreviousMediaItem()
                } else {
                    player.seekTo(0L)
                }
                if (player.mediaItemCount > 0) {
                    if (player.playbackState == Player.STATE_IDLE) {
                        player.prepare()
                    }
                    player.play()
                }
            }
            WidgetCommandActionCallback.CMD_LIKE -> toggleCurrentTrackLikeFromSession()
        }
    }

    fun release() {
        currentLikeWatchJob?.cancel()
        mediaLibrarySession = null
        lastWidgetStateKey = null
    }

    private suspend fun updateWidgetsIfChanged(track: Track?, isPlaying: Boolean) {
        val key = WidgetStateKey(
            trackId = track?.id,
            title = track?.title,
            isLiked = track?.isLiked ?: false,
            isPlaying = isPlaying
        )
        if (key == lastWidgetStateKey) return
        lastWidgetStateKey = key
        GMusicGlanceWidget.updateAllWidgets(
            context = context,
            track = track,
            isPlaying = isPlaying
        )
    }

    companion object {
        const val ACTION_TOGGLE_LIKE = "com.gmusic.app.ACTION_TOGGLE_LIKE"
        const val ACTION_TOGGLE_SHUFFLE = "com.gmusic.app.ACTION_TOGGLE_SHUFFLE"
        const val ACTION_CYCLE_REPEAT = "com.gmusic.app.ACTION_CYCLE_REPEAT"
    }
}
