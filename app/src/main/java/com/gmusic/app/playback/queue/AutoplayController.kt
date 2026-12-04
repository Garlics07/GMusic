package com.gmusic.app.playback.queue

import android.util.Log
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.Player
import com.gmusic.app.data.repository.MusicRepository
import com.gmusic.app.domain.model.Track
import com.gmusic.app.playback.auto.AutoArtworkCache
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch

/**
 * Tracks artist-playback context and appends infinite autoplay radio/discography tracks
 * when the queue nears the end (respecting Shuffle order via [androidx.media3.common.Timeline])
 * and [Player.REPEAT_MODE_OFF] is active.
 */
class AutoplayController(
    private val musicRepository: MusicRepository,
    private val queueResolutionManager: QueueResolutionManager,
    private val autoArtworkCache: AutoArtworkCache
) {
    @Volatile var activeArtistPlaybackName: String? = null
        private set
    @Volatile var activeArtistPlaybackId: String? = null
        private set
    @Volatile private var isFetchingAutoplay: Boolean = false

    private val queueGeneration = AtomicLong(0L)

    fun setArtistContext(name: String?, id: String?) {
        activeArtistPlaybackName = name?.takeIf { it.isNotBlank() }
        activeArtistPlaybackId = id?.takeIf { it.isNotBlank() }
        queueGeneration.incrementAndGet()
    }

    fun clearArtistContext() {
        activeArtistPlaybackName = null
        activeArtistPlaybackId = null
        queueGeneration.incrementAndGet()
    }

    fun onQueueChanged() {
        queueGeneration.incrementAndGet()
    }

    fun updateContextOnTransition(mediaItem: MediaItem, currentTrack: Track, player: Player) {
        val isPlaylistCtx = TrackMediaItemMapper.isPlaylistContext(mediaItem)
        val artistCtx = mediaItem.mediaMetadata.extras?.getString(TrackMediaItemMapper.EXTRA_ARTIST_CONTEXT_NAME)
        val artistCtxId = mediaItem.mediaMetadata.extras?.getString(TrackMediaItemMapper.EXTRA_ARTIST_CONTEXT_ID)
        if (!artistCtx.isNullOrBlank()) {
            activeArtistPlaybackName = artistCtx
            activeArtistPlaybackId = artistCtxId?.takeIf { it.isNotBlank() }
        } else if (isPlaylistCtx && player.mediaItemCount >= 3) {
            val dominantArtist = currentTrack.artistName
            val matchCount = (0 until player.mediaItemCount.coerceAtMost(8)).count {
                player.getMediaItemAt(it).mediaMetadata.artist?.toString()
                    ?.equals(dominantArtist, ignoreCase = true) == true
            }
            if (matchCount >= 3) {
                activeArtistPlaybackName = dominantArtist
                activeArtistPlaybackId = currentTrack.artistId?.takeIf { it.isNotBlank() }
            }
        } else {
            activeArtistPlaybackName = null
            activeArtistPlaybackId = null
        }
    }

    fun updateContextForQueue(mediaItems: List<MediaItem>) {
        queueGeneration.incrementAndGet()
        val firstItem = mediaItems.firstOrNull()
        val firstIsPlaylist = TrackMediaItemMapper.isPlaylistContext(firstItem)
        val firstArtistContext = firstItem?.mediaMetadata?.extras?.getString(TrackMediaItemMapper.EXTRA_ARTIST_CONTEXT_NAME)
        val firstArtistIdContext = firstItem?.mediaMetadata?.extras?.getString(TrackMediaItemMapper.EXTRA_ARTIST_CONTEXT_ID)
        if (!firstArtistContext.isNullOrBlank()) {
            activeArtistPlaybackName = firstArtistContext
            activeArtistPlaybackId = firstArtistIdContext?.takeIf { it.isNotBlank() }
        } else if (firstIsPlaylist && mediaItems.size >= 3) {
            val firstArtist = firstItem?.mediaMetadata?.artist?.toString()
            if (!firstArtist.isNullOrBlank()) {
                val matchCount = mediaItems.take(8).count {
                    it.mediaMetadata.artist?.toString()?.equals(firstArtist, ignoreCase = true) == true
                }
                if (matchCount >= 3) {
                    activeArtistPlaybackName = firstArtist
                    activeArtistPlaybackId = null
                } else {
                    activeArtistPlaybackName = null
                    activeArtistPlaybackId = null
                }
            }
        } else {
            activeArtistPlaybackName = null
            activeArtistPlaybackId = null
        }
    }

    fun maybeFetchAutoplay(
        player: Player,
        currentTrack: Track,
        isPlaylistContext: Boolean,
        scope: CoroutineScope,
        onItemsAdded: () -> Unit
    ) {
        val remainingInQueue = countRemainingInQueue(player, maxCheck = AUTOPLAY_THRESHOLD + 1)
        if (player.repeatMode != Player.REPEAT_MODE_OFF ||
            remainingInQueue > AUTOPLAY_THRESHOLD ||
            isFetchingAutoplay
        ) {
            return
        }

        isFetchingAutoplay = true
        val expectedGeneration = queueGeneration.get()
        val seedTrackId = currentTrack.id
        val existingIds = (0 until player.mediaItemCount)
            .map { player.getMediaItemAt(it).mediaId }
            .toSet()
        val artistCtxName = activeArtistPlaybackName
        val artistCtxId = activeArtistPlaybackId

        scope.launch {
            try {
                val additions = if (!artistCtxName.isNullOrBlank()) {
                    musicRepository.fetchArtistAutoplayAddition(
                        artistId = artistCtxId ?: "",
                        artistName = artistCtxName,
                        existingQueueIds = existingIds
                    )
                } else {
                    musicRepository.fetchAutoplayRadioAddition(currentTrack, existingIds)
                }

                // Queue-generation guard: drop stale results if a new queue/playlist was started
                if (queueGeneration.get() != expectedGeneration) {
                    Log.d(TAG, "Autoplay scartato: la coda è cambiata durante il fetch")
                    return@launch
                }

                if (additions.isNotEmpty() &&
                    player.repeatMode == Player.REPEAT_MODE_OFF &&
                    player.mediaItemCount > 0
                ) {
                    val currentQueueIds = (0 until player.mediaItemCount)
                        .map { player.getMediaItemAt(it).mediaId }
                        .toHashSet()
                    if (seedTrackId !in currentQueueIds) {
                        Log.d(TAG, "Autoplay scartato: brano seed $seedTrackId non più presente in coda")
                        return@launch
                    }
                    val freshAdditions = additions.filter { it.id !in currentQueueIds }
                    if (freshAdditions.isNotEmpty()) {
                        freshAdditions.forEach { queueResolutionManager.knownTracks[it.id] = it }
                        val mediaItems = freshAdditions.map {
                            TrackMediaItemMapper.toMediaItem(
                                track = it,
                                artworkBytes = autoArtworkCache.getCached(it.id),
                                artistContextName = artistCtxName,
                                artistContextId = artistCtxId,
                                isPlaylistContext = isPlaylistContext
                            )
                        }
                        player.addMediaItems(mediaItems)
                        onItemsAdded()
                        Log.i(
                            TAG,
                            "Autoplay infinito: aggiunti ${mediaItems.size} brani alla coda (artista: $artistCtxName)"
                        )
                    }
                }
            } finally {
                isFetchingAutoplay = false
            }
        }
    }

    private fun countRemainingInQueue(player: Player, maxCheck: Int): Int {
        val timeline = player.currentTimeline
        val currentIndex = player.currentMediaItemIndex
        if (timeline.isEmpty || currentIndex == C.INDEX_UNSET) return 0

        var remaining = 0
        var cursor = currentIndex
        val visited = HashSet<Int>(maxCheck + 1).apply { add(currentIndex) }
        while (remaining < maxCheck) {
            val next = timeline.getNextWindowIndex(
                cursor,
                player.repeatMode,
                player.shuffleModeEnabled
            )
            if (next == C.INDEX_UNSET || !visited.add(next)) break
            remaining++
            cursor = next
        }
        return remaining
    }

    companion object {
        private const val TAG = "GMusicAudio"
        private const val AUTOPLAY_THRESHOLD = 3
    }
}
