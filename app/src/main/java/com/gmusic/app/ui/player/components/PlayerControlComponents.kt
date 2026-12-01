package com.gmusic.app.ui.player.components

import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.spring
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.size
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.ArrowDownward
import androidx.compose.material.icons.filled.Download
import androidx.compose.material.icons.filled.DownloadDone
import androidx.compose.material.icons.filled.Repeat
import androidx.compose.material.icons.filled.RepeatOne
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.media3.common.Player
import com.gmusic.app.R
import com.gmusic.app.ui.player.PlaybackProgressState
import java.util.Locale
import kotlinx.coroutines.flow.StateFlow

@Composable
fun PlayerSeekbarSection(
    progressStateFlow: StateFlow<PlaybackProgressState>,
    isPlaying: Boolean,
    onSeekTo: (Long) -> Unit,
    timestampStyle: TextStyle,
    modifier: Modifier = Modifier
) {
    val progressState by progressStateFlow.collectAsStateWithLifecycle()
    var sliderDragging by remember { mutableStateOf(false) }
    var sliderValue by remember { mutableFloatStateOf(0f) }

    val durationMs = progressState.durationMs.coerceAtLeast(1L)
    val currentPosFraction = (progressState.currentPositionMs.toFloat() / durationMs.toFloat()).coerceIn(0f, 1f)

    Column(modifier = modifier.fillMaxWidth()) {
        WavySlider(
            value = if (sliderDragging) sliderValue else currentPosFraction,
            onValueChange = {
                sliderDragging = true
                sliderValue = it
            },
            onValueChangeFinished = {
                val targetMs = (sliderValue * durationMs).toLong()
                sliderDragging = false
                onSeekTo(targetMs)
            },
            isPlaying = isPlaying,
            activeColor = MaterialTheme.colorScheme.primary,
            inactiveColor = MaterialTheme.colorScheme.surfaceVariant
        )
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween
        ) {
            Text(
                text = formatDurationMs(progressState.currentPositionMs),
                style = timestampStyle,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
            Text(
                text = formatDurationMs(progressState.durationMs),
                style = timestampStyle,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
    }
}

@Composable
fun RepeatModeIconButton(
    repeatMode: Int,
    isPlaylistContext: Boolean,
    onClick: () -> Unit,
    iconModifier: Modifier = Modifier
) {
    val icon = if (!isPlaylistContext || repeatMode == Player.REPEAT_MODE_ONE) {
        Icons.Filled.RepeatOne
    } else {
        Icons.Filled.Repeat
    }
    val tint = if (repeatMode != Player.REPEAT_MODE_OFF) {
        MaterialTheme.colorScheme.primary
    } else {
        MaterialTheme.colorScheme.onSurfaceVariant
    }
    val descRes = when {
        !isPlaylistContext -> R.string.player_repeat_one
        repeatMode == Player.REPEAT_MODE_ALL -> R.string.player_repeat_all
        repeatMode == Player.REPEAT_MODE_ONE -> R.string.player_repeat_one
        else -> R.string.player_repeat
    }
    IconButton(onClick = onClick) {
        Icon(
            imageVector = icon,
            contentDescription = stringResource(descRes),
            tint = tint,
            modifier = iconModifier
        )
    }
}

@Composable
fun DownloadTrackButton(
    isDownloaded: Boolean,
    isDownloading: Boolean,
    downloadProgress: Float,
    onClick: () -> Unit,
    compact: Boolean = false
) {
    if (compact) {
        if (isDownloading) {
            Box(
                contentAlignment = Alignment.Center,
                modifier = Modifier.size(36.dp)
            ) {
                CircularProgressIndicator(
                    progress = { downloadProgress },
                    modifier = Modifier.size(20.dp),
                    strokeWidth = 2.dp,
                    color = MaterialTheme.colorScheme.primary
                )
                Icon(
                    imageVector = Icons.Filled.ArrowDownward,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.primary,
                    modifier = Modifier.size(12.dp)
                )
            }
        } else {
            IconButton(onClick = onClick, modifier = Modifier.size(36.dp)) {
                Icon(
                    imageVector = if (isDownloaded) Icons.Filled.DownloadDone else Icons.Filled.Download,
                    contentDescription = stringResource(R.string.player_download),
                    tint = if (isDownloaded) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.size(22.dp)
                )
            }
        }
        return
    }

    var isClickAnimating by remember { mutableStateOf(false) }
    val buttonScale by animateFloatAsState(
        targetValue = if (isClickAnimating) 1.35f else 1.0f,
        animationSpec = spring(
            dampingRatio = Spring.DampingRatioMediumBouncy,
            stiffness = Spring.StiffnessLow
        ),
        finishedListener = { isClickAnimating = false },
        label = "downloadButtonScale"
    )

    if (isDownloading) {
        Box(
            contentAlignment = Alignment.Center,
            modifier = Modifier.size(48.dp)
        ) {
            CircularProgressIndicator(
                progress = { downloadProgress },
                modifier = Modifier.size(26.dp),
                strokeWidth = 2.5.dp,
                color = MaterialTheme.colorScheme.primary,
                trackColor = MaterialTheme.colorScheme.primary.copy(alpha = 0.2f)
            )
            Icon(
                imageVector = Icons.Filled.ArrowDownward,
                contentDescription = stringResource(R.string.downloading_in_progress),
                tint = MaterialTheme.colorScheme.primary,
                modifier = Modifier.size(16.dp)
            )
        }
    } else {
        IconButton(
            onClick = {
                if (!isDownloaded) {
                    isClickAnimating = true
                }
                onClick()
            },
            modifier = Modifier.graphicsLayer {
                scaleX = buttonScale
                scaleY = buttonScale
            }
        ) {
            Icon(
                imageVector = if (isDownloaded) Icons.Filled.DownloadDone else Icons.Filled.Download,
                contentDescription = stringResource(R.string.player_download),
                tint = if (isDownloaded) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
    }
}

fun formatDurationMs(ms: Long): String {
    val totalSec = (ms / 1000L).coerceAtLeast(0L)
    val min = totalSec / 60L
    val sec = totalSec % 60L
    return String.format(Locale.ITALY, "%d:%02d", min, sec)
}
