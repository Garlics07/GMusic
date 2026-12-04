package com.gmusic.app.playback.queue

import androidx.media3.common.MediaItem
import androidx.media3.common.Player
import androidx.media3.session.MediaSession
import com.gmusic.app.data.local.SettingsDataStore
import com.gmusic.app.data.repository.MusicRepository
import com.gmusic.app.domain.model.Track
import com.gmusic.app.playback.auto.AutoArtworkCache
import java.util.Collections
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json

/**
 * Manages bounded LRU track/container caches, fast metadata resolution, related-queue creation,
 * and playback resumption queue loading.
 */
class QueueResolutionManager(
    private val musicRepository: MusicRepository,
    private val settingsDataStore: SettingsDataStore,
    private val autoArtworkCache: AutoArtworkCache
) {
    val knownTracks: MutableMap<String, Track> = boundedLruMap(MAX_KNOWN_TRACKS)
    val containerTracksCache: MutableMap<String, List<Track>> = boundedLruMap(MAX_CONTAINERS)
    val containerIsPlaylistMap: MutableMap<String, Boolean> = boundedLruMap(MAX_CONTAINERS)
    val artistNameHints: MutableMap<String, String> = boundedLruMap(MAX_HINTS)
    val albumTitleHints: MutableMap<String, String> = boundedLruMap(MAX_HINTS)

    @Volatile var lastSearchTrackIds: Set<String> = emptySet()
    @Volatile var lastBrowsedTracks: List<Track> = emptyList()
    @Volatile var lastBrowsedIsPlaylistContext: Boolean = false
    @Volatile var lastBrowsedArtistName: String? = null
    @Volatile var lastBrowsedArtistId: String? = null

    private val json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
    }

    suspend fun resolveTrackMetadata(item: MediaItem): Track {
        val metaTitle = item.mediaMetadata.title?.toString()
        val metaArtist = item.mediaMetadata.artist?.toString()
        val hasValidMetadata = !metaTitle.isNullOrBlank() &&
            metaTitle != UNKNOWN_TRACK_TITLE &&
            !metaArtist.isNullOrBlank() &&
            metaArtist != UNKNOWN_ARTIST_NAME &&
            metaArtist != GENERIC_ARTIST_NAME

        if (hasValidMetadata) {
            return TrackMediaItemMapper.fromMediaItem(item).also {
                if (it.id.isNotBlank()) knownTracks[it.id] = it
            }
        }

        val cached = knownTracks[item.mediaId]?.takeIf {
            it.title != UNKNOWN_TRACK_TITLE &&
                it.artistName != UNKNOWN_ARTIST_NAME &&
                it.artistName != GENERIC_ARTIST_NAME
        }
        if (cached != null) return cached

        if (item.mediaId.isNotBlank()) {
            val resolved = withContext(Dispatchers.IO) {
                musicRepository.resolveTrackById(item.mediaId)
            }
            if (resolved != null) {
                knownTracks[resolved.id] = resolved
                return resolved
            }
        }
        return TrackMediaItemMapper.fromMediaItem(item)
    }

    suspend fun resolveMediaItemFast(item: MediaItem): MediaItem {
        val isPlaylist = TrackMediaItemMapper.isPlaylistContext(item)
        val isSearch = TrackMediaItemMapper.isSearchResult(item)
        val artistCtxName = item.mediaMetadata.extras?.getString(TrackMediaItemMapper.EXTRA_ARTIST_CONTEXT_NAME)
        val artistCtxId = item.mediaMetadata.extras?.getString(TrackMediaItemMapper.EXTRA_ARTIST_CONTEXT_ID)
        val track = resolveTrackMetadata(item)
        val cachedArtwork = autoArtworkCache.getCached(track.id)
        return TrackMediaItemMapper.toMediaItem(
            track = track,
            artworkBytes = cachedArtwork,
            artistContextName = artistCtxName,
            artistContextId = artistCtxId,
            isPlaylistContext = isPlaylist,
            isSearchResult = isSearch
        )
    }

    suspend fun resolveFullMediaItem(item: MediaItem): MediaItem {
        val isPlaylist = TrackMediaItemMapper.isPlaylistContext(item)
        val isSearch = TrackMediaItemMapper.isSearchResult(item)
        val artistCtxName = item.mediaMetadata.extras?.getString(TrackMediaItemMapper.EXTRA_ARTIST_CONTEXT_NAME)
        val artistCtxId = item.mediaMetadata.extras?.getString(TrackMediaItemMapper.EXTRA_ARTIST_CONTEXT_ID)
        val track = resolveTrackMetadata(item)
        val artworkBytes = autoArtworkCache.getCached(track.id)
            ?: withContext(Dispatchers.IO) {
                autoArtworkCache.fetchOrGetCachedArtwork(track.id, track.thumbnailUrl)
            }
        return TrackMediaItemMapper.toMediaItem(
            track = track,
            artworkBytes = artworkBytes,
            artistContextName = artistCtxName,
            artistContextId = artistCtxId,
            isPlaylistContext = isPlaylist,
            isSearchResult = isSearch
        )
    }

    suspend fun buildRelatedQueueMediaItems(
        track: Track,
        playableHint: Int = TrackMediaItemMapper.CONTENT_STYLE_LIST_ITEM_HINT_VALUE
    ): List<MediaItem> {
        val relatedQueue = withContext(Dispatchers.IO) {
            musicRepository.fetchRelatedQueueForTrack(track)
        }.ifEmpty { listOf(track) }
        relatedQueue.forEach { knownTracks[it.id] = it }
        return relatedQueue.map { item ->
            TrackMediaItemMapper.toMediaItem(
                track = item,
                artworkBytes = autoArtworkCache.getCached(item.id),
                isPlaylistContext = false,
                playableHint = playableHint
            )
        }
    }

    suspend fun loadResumptionQueue(): MediaSession.MediaItemsWithStartPosition {
        val saved = withContext(Dispatchers.IO) {
            settingsDataStore.loadPlaybackState()
        }
        if (saved.queueJson.isNotBlank()) {
            val restoredTracks = withContext(Dispatchers.Default) {
                try {
                    json.decodeFromString<List<Track>>(saved.queueJson)
                } catch (_: Exception) {
                    emptyList()
                }
            }
            if (restoredTracks.isNotEmpty()) {
                restoredTracks.forEach { knownTracks[it.id] = it }
                val isPlaylistCtx = saved.isPlaylistContext
                val mediaItems = restoredTracks.map { track ->
                    TrackMediaItemMapper.toMediaItem(
                        track = track,
                        artworkBytes = autoArtworkCache.getCached(track.id),
                        isPlaylistContext = isPlaylistCtx
                    )
                }
                val safeIndex = saved.queueIndex.coerceIn(0, mediaItems.lastIndex)
                val safePos = saved.positionMs.coerceAtLeast(0L)
                return MediaSession.MediaItemsWithStartPosition(mediaItems, safeIndex, safePos)
            }
        }

        val fallbackTracks = loadFallbackHomeOrRecentTracks()
        fallbackTracks.forEach { knownTracks[it.id] = it }
        val mediaItems = fallbackTracks.map { track ->
            TrackMediaItemMapper.toMediaItem(
                track = track,
                artworkBytes = autoArtworkCache.getCached(track.id),
                isPlaylistContext = false
            )
        }
        return MediaSession.MediaItemsWithStartPosition(mediaItems, 0, 0L)
    }

    suspend fun loadFallbackHomeOrRecentTracks(): List<Track> = withContext(Dispatchers.IO) {
        val recent = musicRepository.observeRecentHistory(15).first()
        if (recent.isNotEmpty()) return@withContext recent

        val liked = musicRepository.observeLikedTracks().first().take(15)
        if (liked.isNotEmpty()) return@withContext liked

        val homeTracks = runCatching {
            musicRepository.buildHomeFeedSections(page = 0)
                .flatMap { section -> section.tracks }
                .distinctBy { it.id }
                .take(15)
        }.getOrDefault(emptyList())
        if (homeTracks.isNotEmpty()) return@withContext homeTracks

        runCatching {
            musicRepository.searchSongs(FALLBACK_HOME_QUERY).take(15)
        }.getOrDefault(emptyList())
    }

    fun ensureValidRepeatModeForContext(player: Player, isPlaylistContext: Boolean) {
        if (!isPlaylistContext && player.repeatMode == Player.REPEAT_MODE_ALL) {
            player.repeatMode = Player.REPEAT_MODE_OFF
        }
    }

    private fun <K, V> boundedLruMap(maxEntries: Int): MutableMap<K, V> =
        Collections.synchronizedMap(
            object : LinkedHashMap<K, V>(maxEntries.coerceAtMost(64), 0.75f, true) {
                override fun removeEldestEntry(eldest: MutableMap.MutableEntry<K, V>?): Boolean =
                    size > maxEntries
            }
        )

    companion object {
        private const val MAX_KNOWN_TRACKS = 300
        private const val MAX_CONTAINERS = 50
        private const val MAX_HINTS = 100
        private const val UNKNOWN_TRACK_TITLE = "Brano sconosciuto"
        private const val UNKNOWN_ARTIST_NAME = "Artista sconosciuto"
        private const val GENERIC_ARTIST_NAME = "Artista"
        private const val FALLBACK_HOME_QUERY = "Top 50 Italia"
    }
}
