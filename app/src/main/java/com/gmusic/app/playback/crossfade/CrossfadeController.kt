package com.gmusic.app.playback.crossfade

import androidx.media3.common.MediaItem
import androidx.media3.common.Player
import androidx.media3.exoplayer.ExoPlayer
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

/**
 * Manages smooth volume crossfade ramps (0..12s) on the Main thread without disrupting
 * MediaSession or Android Auto state.
 *
 * - Runs the 200ms monitor loop ONLY while `crossfadeSeconds > 0 && player.isPlaying`.
 * - Restores full volume (`1.0f`) and clears [isFadingOut] whenever position moves back
 *   outside the fade-out window (e.g. seeking backward).
 * - Properly removes its [Player.Listener] in [release].
 */
class CrossfadeController(
    private val player: ExoPlayer,
    private val mainScope: CoroutineScope,
    private val crossfadeSecondsProvider: () -> Int
) {
    private var monitorJob: Job? = null
    private var fadeInJob: Job? = null
    private var playerListener: Player.Listener? = null
    private var isFadingOut = false

    fun start() {
        val listener = object : Player.Listener {
            override fun onMediaItemTransition(mediaItem: MediaItem?, reason: Int) {
                val cfSec = crossfadeSecondsProvider()
                if (cfSec <= 0 || reason != Player.MEDIA_ITEM_TRANSITION_REASON_AUTO) {
                    fadeInJob?.cancel()
                    fadeInJob = null
                    player.volume = 1f
                    isFadingOut = false
                    updateMonitorState()
                    return
                }
                isFadingOut = false
                fadeInJob?.cancel()
                fadeInJob = mainScope.launch {
                    val steps = 20
                    val stepDelay = (cfSec * 1000L / 2L) / steps
                    player.volume = 0.15f
                    for (i in 1..steps) {
                        if (crossfadeSecondsProvider() <= 0) {
                            player.volume = 1f
                            return@launch
                        }
                        val fraction = i.toFloat() / steps.toFloat()
                        player.volume = (0.15f + 0.85f * fraction).coerceIn(0f, 1f)
                        delay(stepDelay.coerceAtLeast(25L))
                    }
                    player.volume = 1f
                }
                updateMonitorState()
            }

            override fun onIsPlayingChanged(isPlaying: Boolean) {
                if (!isPlaying) {
                    fadeInJob?.cancel()
                    fadeInJob = null
                    if (isFadingOut) {
                        isFadingOut = false
                        player.volume = 1f
                    }
                }
                updateMonitorState()
            }

            override fun onPositionDiscontinuity(
                oldPosition: Player.PositionInfo,
                newPosition: Player.PositionInfo,
                reason: Int
            ) {
                if (reason == Player.DISCONTINUITY_REASON_SEEK) {
                    val cfSec = crossfadeSecondsProvider()
                    val duration = player.duration
                    val windowMs = cfSec * 1000L
                    if (cfSec <= 0 || duration <= 0L || newPosition.positionMs < duration - windowMs) {
                        if (isFadingOut) {
                            isFadingOut = false
                            if (fadeInJob?.isActive != true) {
                                player.volume = 1f
                            }
                        }
                    }
                }
            }
        }
        playerListener = listener
        player.addListener(listener)
        updateMonitorState()
    }

    fun onCrossfadeSettingChanged() {
        updateMonitorState()
    }

    private fun updateMonitorState() {
        val cfSec = crossfadeSecondsProvider()
        if (cfSec <= 0) {
            monitorJob?.cancel()
            monitorJob = null
            fadeInJob?.cancel()
            fadeInJob = null
            if (isFadingOut || player.volume < 1f) {
                isFadingOut = false
                player.volume = 1f
            }
            return
        }

        if (!player.isPlaying) {
            monitorJob?.cancel()
            monitorJob = null
            return
        }

        if (monitorJob?.isActive == true) return
        monitorJob = mainScope.launch {
            try {
                while (isActive) {
                    val activeCfSec = crossfadeSecondsProvider()
                    if (activeCfSec <= 0 || !player.isPlaying) {
                        if (activeCfSec <= 0 && (isFadingOut || player.volume < 1f)) {
                            isFadingOut = false
                            player.volume = 1f
                        }
                        break
                    }

                    if (player.hasNextMediaItem()) {
                        val duration = player.duration
                        val pos = player.currentPosition
                        val windowMs = activeCfSec * 1000L
                        if (duration > windowMs * 2 && pos >= duration - windowMs) {
                            isFadingOut = true
                            val remaining = (duration - pos).coerceAtLeast(0L)
                            val ratio = (remaining.toFloat() / windowMs.toFloat()).coerceIn(0.12f, 1f)
                            player.volume = ratio
                        } else if (isFadingOut) {
                            isFadingOut = false
                            if (fadeInJob?.isActive != true) {
                                player.volume = 1f
                            }
                        } else if (fadeInJob?.isActive != true && player.volume != 1f) {
                            player.volume = 1f
                        }
                    } else if (isFadingOut) {
                        isFadingOut = false
                        if (fadeInJob?.isActive != true) {
                            player.volume = 1f
                        }
                    }
                    delay(200L)
                }
            } finally {
                monitorJob = null
            }
        }
    }

    fun release() {
        playerListener?.let { player.removeListener(it) }
        playerListener = null
        monitorJob?.cancel()
        monitorJob = null
        fadeInJob?.cancel()
        fadeInJob = null
        isFadingOut = false
    }
}
