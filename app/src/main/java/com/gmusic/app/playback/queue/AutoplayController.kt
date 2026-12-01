package com.gmusic.app.playback.queue

import android.util.Log
import androidx.media3.common.MediaItem
import androidx.media3.common.Player
import com.gmusic.app.data.repository.MusicRepository
import com.gmusic.app.domain.model.Track
import com.gmusic.app.playback.auto.AutoArtworkCache
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch

/**
 * Tracks artist-playback context and appends infinite autoplay radio/discography tracks
 * when the queue nears the end and [Player.REPEAT_MODE_OFF] is active.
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

    fun setArtistContext(name: String?, id: String?) {
        activeArtistPlaybackName = name?.takeIf { it.isNotBlank() }
        activeArtistPlaybackId = id?.takeIf { it.isNotBlank() }
    }

    fun clearArtistContext() {
        activeArtistPlaybackName = null
        activeArtistPlaybackId = null
    }

    fun updateContextOnTransition(mediaItem: MediaItem, currentTrack: Track, player: Player) {
        val isPlaylistCtx = TrackMediaItemMapper.isPlaylistContext(mediaItem)
        val artistCtx = mediaItem.mediaMetadata.extras?.getString(TrackMediaItemMapper.EXTRA_ARTIST_CONTEXT_NAME)
        val artistCtxId = mediaItem.mediaMetadata.extras?.getString(TrackMediaItemMapper.EXTRA_ARTIST_CONTEXT_ID)
        if (!artistCtx.isNullOrBlank()) {
            setArtistContext(artistCtx, artistCtxId)
        } else if (isPlaylistCtx && player.mediaItemCount >= 3) {
            val dominantArtist = currentTrack.artistName
            val matchCount = (0 until player.mediaItemCount.coerceAtMost(8)).count {
                player.getMediaItemAt(it).mediaMetadata.artist?.toString()
                    ?.equals(dominantArtist, ignoreCase = true) == true
            }
            if (matchCount >= 3) {
                setArtistContext(dominantArtist, currentTrack.artistId)
            }
        } else {
            clearArtistContext()
        }
    }

    fun updateContextForQueue(mediaItems: List<MediaItem>) {
        val firstItem = mediaItems.firstOrNull()
        val firstIsPlaylist = TrackMediaItemMapper.isPlaylistContext(firstItem)
        val firstArtistContext = firstItem?.mediaMetadata?.extras?.getString(TrackMediaItemMapper.EXTRA_ARTIST_CONTEXT_NAME)
        val firstArtistIdContext = firstItem?.mediaMetadata?.extras?.getString(TrackMediaItemMapper.EXTRA_ARTIST_CONTEXT_ID)
        if (!firstArtistContext.isNullOrBlank()) {
            setArtistContext(firstArtistContext, firstArtistIdContext)
        } else if (firstIsPlaylist && mediaItems.size >= 3) {
            val firstArtist = firstItem?.mediaMetadata?.artist?.toString()
            if (!firstArtist.isNullOrBlank()) {
                val matchCount = mediaItems.take(8).count {
                    it.mediaMetadata.artist?.toString()?.equals(firstArtist, ignoreCase = true) == true
                }
                if (matchCount >= 3) {
                    setArtistContext(firstArtist, null)
                } else {
                    clearArtistContext()
                }
            }
        } else {
            clearArtistContext()
        }
    }

    fun maybeFetchAutoplay(
        player: Player,
        currentTrack: Track,
        isPlaylistContext: Boolean,
        scope: CoroutineScope,
        onItemsAdded: () -> Unit
    ) {
        val remainingInQueue = (player.mediaItemCount - 1 - player.currentMediaItemIndex).coerceAtLeast(0)
        if (player.repeatMode != Player.REPEAT_MODE_OFF || remainingInQueue > 3 || isFetchingAutoplay) {
            return
        }

        isFetchingAutoplay = true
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

                if (additions.isNotEmpty() && player.repeatMode == Player.REPEAT_MODE_OFF) {
                    val currentQueueIds = (0 until player.mediaItemCount)
                        .map { player.getMediaItemAt(it).mediaId }
                        .toHashSet()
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

    companion object {
        private const val TAG = "GMusicAudio"
    }
}
