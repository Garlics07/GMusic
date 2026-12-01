package com.gmusic.app.ui.player.components

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import com.gmusic.app.R
import com.gmusic.app.data.lyrics.TrackLyrics

private val LyricLineShape = RoundedCornerShape(8.dp)

@Composable
fun SyncedLyricsSheetContent(
    lyrics: TrackLyrics,
    positionProvider: () -> Long,
    accentColor: Color,
    onSeekTo: (Long) -> Unit,
    showTitle: Boolean = true,
    modifier: Modifier = Modifier
        .fillMaxWidth()
        .height(500.dp)
        .padding(horizontal = 20.dp, vertical = 12.dp)
) {
    val listState = rememberLazyListState()
    val activeLineIndex by remember(lyrics) {
        derivedStateOf {
            if (!lyrics.isSynced) {
                0
            } else {
                val posMs = positionProvider()
                lyrics.lines.indexOfLast { it.timeMs <= posMs + 250L }.coerceAtLeast(0)
            }
        }
    }

    LaunchedEffect(activeLineIndex) {
        if (lyrics.isSynced && activeLineIndex in lyrics.lines.indices) {
            listState.animateScrollToItem((activeLineIndex - 2).coerceAtLeast(0))
        }
    }

    Column(modifier = modifier) {
        if (showTitle) {
            Text(
                text = stringResource(R.string.player_lyrics),
                style = MaterialTheme.typography.headlineMedium,
                color = MaterialTheme.colorScheme.onSurface
            )
            Spacer(modifier = Modifier.height(14.dp))
        }
        LazyColumn(
            state = listState,
            modifier = Modifier.fillMaxSize(),
            verticalArrangement = Arrangement.spacedBy(16.dp),
            contentPadding = PaddingValues(bottom = 64.dp)
        ) {
            itemsIndexed(
                items = lyrics.lines,
                key = { idx, line -> "${idx}_${line.timeMs}" }
            ) { idx, line ->
                val isCurrent = lyrics.isSynced && idx == activeLineIndex
                Text(
                    text = line.text,
                    style = if (isCurrent) {
                        MaterialTheme.typography.headlineMedium
                    } else {
                        MaterialTheme.typography.titleLarge
                    },
                    color = if (isCurrent) {
                        accentColor
                    } else {
                        MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.65f)
                    },
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(LyricLineShape)
                        .clickable {
                            if (lyrics.isSynced) {
                                onSeekTo(line.timeMs)
                            }
                        }
                        .padding(vertical = 4.dp)
                )
            }
        }
    }
}
