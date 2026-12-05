package com.gmusic.app.playback.auto

import android.content.ContentResolver
import android.content.Context
import android.net.Uri
import androidx.annotation.DrawableRes
import androidx.media3.common.MediaItem
import androidx.media3.common.MediaMetadata
import com.gmusic.app.domain.model.Track
import com.gmusic.app.playback.queue.QueueResolutionManager
import com.gmusic.app.playback.queue.TrackMediaItemMapper
import com.gmusic.app.playback.queue.TrackMediaItemMapper.CONTENT_STYLE_BROWSABLE_HINT
import com.gmusic.app.playback.queue.TrackMediaItemMapper.CONTENT_STYLE_GRID_ITEM_HINT_VALUE
import com.gmusic.app.playback.queue.TrackMediaItemMapper.CONTENT_STYLE_GROUP_TITLE_HINT
import com.gmusic.app.playback.queue.TrackMediaItemMapper.CONTENT_STYLE_LIST_ITEM_HINT_VALUE
import com.gmusic.app.playback.queue.TrackMediaItemMapper.CONTENT_STYLE_PLAYABLE_HINT
import com.gmusic.app.playback.queue.TrackMediaItemMapper.CONTENT_STYLE_SUPPORTED
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

/**
 * Factory methods for building Android Auto browsable and playable [MediaItem]s.
 */
class AutoMediaItemFactory(
    private val context: Context,
    private val autoArtworkCache: AutoArtworkCache,
    private val queueResolutionManager: QueueResolutionManager
) {
    fun toMediaItemsFast(
        tracks: List<Track>,
        groupTitle: String? = null,
        limit: Int = AndroidAutoBrowseTree.MAX_PAGE_SIZE,
        isPlaylistContext: Boolean = false,
        isSearchResult: Boolean = false,
        artistContextName: String? = null,
        artistContextId: String? = null,
        playableHint: Int = CONTENT_STYLE_LIST_ITEM_HINT_VALUE
    ): List<MediaItem> {
        val capped = tracks.take(limit)
        capped.forEach { queueResolutionManager.knownTracks[it.id] = it }
        return capped.map { track ->
            TrackMediaItemMapper.toMediaItem(
                track = track,
                artworkUriOverride = autoArtworkCache.getCachedContentUri(track.id),
                groupTitle = groupTitle,
                artistContextName = artistContextName,
                artistContextId = artistContextId,
                isPlaylistContext = isPlaylistContext,
                isSearchResult = isSearchResult,
                playableHint = playableHint
            )
        }
    }

    suspend fun toMediaItemsWithArtwork(
        tracks: List<Track>,
        groupTitle: String? = null,
        limit: Int = AndroidAutoBrowseTree.MAX_PAGE_SIZE,
        artistContextName: String? = null,
        artistContextId: String? = null,
        isPlaylistContext: Boolean = false,
        updateLastBrowsed: Boolean = true,
        playableHint: Int = CONTENT_STYLE_LIST_ITEM_HINT_VALUE
    ): List<MediaItem> = withContext(Dispatchers.IO) {
        val capped = tracks.take(limit)
        capped.forEach { queueResolutionManager.knownTracks[it.id] = it }
        if (updateLastBrowsed && capped.isNotEmpty()) {
            queueResolutionManager.lastBrowsedTracks = capped
            queueResolutionManager.lastBrowsedIsPlaylistContext = isPlaylistContext
            queueResolutionManager.lastBrowsedArtistName = artistContextName
            queueResolutionManager.lastBrowsedArtistId = artistContextId
        }
        val missing = capped.filter { autoArtworkCache.getCachedContentUri(it.id) == null }
        if (missing.isNotEmpty()) {
            val semaphore = Semaphore(MAX_CONCURRENT_ARTWORK_FETCHES)
            withTimeoutOrNull(ARTWORK_BATCH_TIMEOUT_MS) {
                coroutineScope {
                    missing.map { track ->
                        async {
                            semaphore.withPermit {
                                autoArtworkCache.fetchOrGetCachedArtworkUri(track.id, track.thumbnailUrl)
                            }
                        }
                    }.awaitAll()
                }
            }
        }
        capped.map { track ->
            TrackMediaItemMapper.toMediaItem(
                track = track,
                artworkUriOverride = autoArtworkCache.getCachedContentUri(track.id),
                groupTitle = groupTitle,
                artistContextName = artistContextName,
                artistContextId = artistContextId,
                isPlaylistContext = isPlaylistContext,
                playableHint = playableHint
            )
        }
    }

    fun rootTabFolder(
        id: String,
        title: String,
        @DrawableRes iconRes: Int,
        browsableHint: Int,
        playableHint: Int
    ): MediaItem {
        val extras = android.os.Bundle().apply {
            putBoolean(CONTENT_STYLE_SUPPORTED, true)
            putInt(CONTENT_STYLE_BROWSABLE_HINT, browsableHint)
            putInt(CONTENT_STYLE_PLAYABLE_HINT, playableHint)
        }
        return MediaItem.Builder()
            .setMediaId(id)
            .setMediaMetadata(
                MediaMetadata.Builder()
                    .setTitle(title)
                    .setDisplayTitle(title)
                    .setArtworkUri(resourceUri(iconRes))
                    .setIsBrowsable(true)
                    .setIsPlayable(false)
                    .setMediaType(MediaMetadata.MEDIA_TYPE_FOLDER_MIXED)
                    .setExtras(extras)
                    .build()
            )
            .build()
    }

    fun browsableContainerItem(
        id: String,
        title: String,
        subtitle: String? = null,
        mediaType: Int,
        childrenBrowsableHint: Int = CONTENT_STYLE_GRID_ITEM_HINT_VALUE,
        childrenPlayableHint: Int = CONTENT_STYLE_LIST_ITEM_HINT_VALUE,
        artworkUri: String? = null,
        artworkBytes: ByteArray? = null,
        groupTitle: String? = null,
        @DrawableRes iconRes: Int? = null
    ): MediaItem {
        val extras = android.os.Bundle().apply {
            putBoolean(CONTENT_STYLE_SUPPORTED, true)
            putInt(CONTENT_STYLE_BROWSABLE_HINT, childrenBrowsableHint)
            putInt(CONTENT_STYLE_PLAYABLE_HINT, childrenPlayableHint)
            if (!groupTitle.isNullOrBlank()) {
                putString(CONTENT_STYLE_GROUP_TITLE_HINT, groupTitle)
            }
        }
        val metaBuilder = MediaMetadata.Builder()
            .setTitle(title)
            .setDisplayTitle(title)
            .setSubtitle(subtitle)
            .setArtist(subtitle)
            .setIsBrowsable(true)
            .setIsPlayable(false)
            .setMediaType(mediaType)
            .setExtras(extras)

        if (!artworkUri.isNullOrBlank()) {
            metaBuilder.setArtworkUri(Uri.parse(artworkUri))
        } else if (iconRes != null) {
            metaBuilder.setArtworkUri(resourceUri(iconRes))
        }
        if (artworkUri.isNullOrBlank() && artworkBytes != null && artworkBytes.isNotEmpty()) {
            metaBuilder.setArtworkData(artworkBytes, MediaMetadata.PICTURE_TYPE_FRONT_COVER)
        }
        return MediaItem.Builder()
            .setMediaId(id)
            .setMediaMetadata(metaBuilder.build())
            .build()
    }

    fun actionPlayableItem(
        mediaId: String,
        title: String,
        subtitle: String? = null,
        @DrawableRes iconRes: Int
    ): MediaItem {
        val extras = android.os.Bundle().apply {
            putInt(CONTENT_STYLE_PLAYABLE_HINT, CONTENT_STYLE_LIST_ITEM_HINT_VALUE)
        }
        val metaBuilder = MediaMetadata.Builder()
            .setTitle(title)
            .setDisplayTitle(title)
            .setArtworkUri(resourceUri(iconRes))
            .setIsBrowsable(false)
            .setIsPlayable(true)
            .setMediaType(MediaMetadata.MEDIA_TYPE_MUSIC)
            .setExtras(extras)
        if (!subtitle.isNullOrBlank()) {
            metaBuilder.setSubtitle(subtitle).setArtist(subtitle)
        }
        return MediaItem.Builder()
            .setMediaId(mediaId)
            .setUri(Uri.parse("${TrackMediaItemMapper.SCHEME_GMUSIC}://action/$mediaId"))
            .setMediaMetadata(metaBuilder.build())
            .build()
    }

    fun playableArtistItem(
        id: String,
        title: String,
        artworkUri: String? = null,
        artworkBytes: ByteArray? = null,
        groupTitle: String? = null
    ): MediaItem {
        val extras = android.os.Bundle().apply {
            putInt(CONTENT_STYLE_PLAYABLE_HINT, CONTENT_STYLE_GRID_ITEM_HINT_VALUE)
            if (!groupTitle.isNullOrBlank()) {
                putString(CONTENT_STYLE_GROUP_TITLE_HINT, groupTitle)
            }
        }
        val metaBuilder = MediaMetadata.Builder()
            .setTitle(title)
            .setDisplayTitle(title)
            .setIsBrowsable(false)
            .setIsPlayable(true)
            .setMediaType(MediaMetadata.MEDIA_TYPE_ARTIST)
            .setExtras(extras)

        if (!artworkUri.isNullOrBlank()) {
            metaBuilder.setArtworkUri(Uri.parse(artworkUri))
        }
        if (artworkUri.isNullOrBlank() && artworkBytes != null && artworkBytes.isNotEmpty()) {
            metaBuilder.setArtworkData(artworkBytes, MediaMetadata.PICTURE_TYPE_FRONT_COVER)
        }
        return MediaItem.Builder()
            .setMediaId(id)
            .setUri(Uri.parse("${TrackMediaItemMapper.SCHEME_GMUSIC}://artist/$id"))
            .setMediaMetadata(metaBuilder.build())
            .build()
    }

    fun resourceUri(@DrawableRes resId: Int): Uri =
        Uri.Builder()
            .scheme(ContentResolver.SCHEME_ANDROID_RESOURCE)
            .authority(context.packageName)
            .appendPath(resId.toString())
            .build()

    companion object {
        private const val MAX_CONCURRENT_ARTWORK_FETCHES = 4
        private const val ARTWORK_BATCH_TIMEOUT_MS = 2_000L
    }
}
