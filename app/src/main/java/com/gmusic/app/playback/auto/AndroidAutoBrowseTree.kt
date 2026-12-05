package com.gmusic.app.playback.auto

import android.content.Context
import android.os.Bundle
import android.util.Log
import androidx.media3.common.MediaItem
import androidx.media3.common.MediaMetadata
import androidx.media3.common.Player
import androidx.media3.session.LibraryResult
import androidx.media3.session.MediaLibraryService.LibraryParams
import androidx.media3.session.SessionError
import com.gmusic.app.R
import com.gmusic.app.data.repository.MusicRepository
import com.gmusic.app.domain.model.HomeItemType
import com.gmusic.app.domain.model.HomeShelfItem
import com.gmusic.app.domain.model.Track
import com.gmusic.app.playback.queue.QueueResolutionManager
import com.gmusic.app.playback.queue.TrackMediaItemMapper
import com.gmusic.app.playback.queue.TrackMediaItemMapper.CONTENT_STYLE_BROWSABLE_HINT
import com.gmusic.app.playback.queue.TrackMediaItemMapper.CONTENT_STYLE_GRID_ITEM_HINT_VALUE
import com.gmusic.app.playback.queue.TrackMediaItemMapper.CONTENT_STYLE_LIST_ITEM_HINT_VALUE
import com.gmusic.app.playback.queue.TrackMediaItemMapper.CONTENT_STYLE_PLAYABLE_HINT
import com.gmusic.app.playback.queue.TrackMediaItemMapper.CONTENT_STYLE_SUPPORTED
import com.google.common.collect.ImmutableList
import java.util.Random
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

/**
 * Manages the Android Auto browse hierarchy: root, recent root, Home (100% Grid),
 * Search tab, Library, real Mixes ([PREFIX_MIX]), and item lookups.
 */
class AndroidAutoBrowseTree(
    private val context: Context,
    private val musicRepository: MusicRepository,
    private val queueResolutionManager: QueueResolutionManager,
    private val autoArtworkCache: AutoArtworkCache,
    private val itemFactory: AutoMediaItemFactory
) {
    private val sessionShuffleSeed: Long = System.currentTimeMillis()

    fun getLibraryRoot(params: LibraryParams?): LibraryResult<MediaItem> {
        val rootExtras = Bundle().apply {
            putBoolean(CONTENT_STYLE_SUPPORTED, true)
            putBoolean(EXTRA_SEARCH_SUPPORTED, true)
            putInt(CONTENT_STYLE_BROWSABLE_HINT, CONTENT_STYLE_GRID_ITEM_HINT_VALUE)
            putInt(CONTENT_STYLE_PLAYABLE_HINT, CONTENT_STYLE_LIST_ITEM_HINT_VALUE)
        }
        val rootParams = LibraryParams.Builder()
            .setExtras(rootExtras)
            .build()

        val isRecentRoot = params?.isRecent == true
        val rootId = if (isRecentRoot) NODE_RECENT else NODE_ROOT
        val rootTitle = if (isRecentRoot) {
            context.getString(R.string.home_recent_plays)
        } else {
            context.getString(R.string.app_name)
        }

        val rootItem = MediaItem.Builder()
            .setMediaId(rootId)
            .setMediaMetadata(
                MediaMetadata.Builder()
                    .setTitle(rootTitle)
                    .setArtworkUri(itemFactory.resourceUri(R.drawable.ic_aa_logo))
                    .setIsBrowsable(true)
                    .setIsPlayable(false)
                    .setMediaType(MediaMetadata.MEDIA_TYPE_FOLDER_MIXED)
                    .setExtras(rootExtras)
                    .build()
            )
            .build()
        return LibraryResult.ofItem(rootItem, rootParams)
    }

    suspend fun getChildren(
        parentId: String,
        page: Int,
        pageSize: Int,
        params: LibraryParams?,
        player: Player
    ): LibraryResult<ImmutableList<MediaItem>> {
        val isUnpaged = pageSize <= 0 || pageSize == Int.MAX_VALUE
        val effectivePage = if (isUnpaged) 0 else page.coerceAtLeast(0)
        val effectivePageSize = if (isUnpaged) MAX_UNPAGED_ITEMS else pageSize.coerceIn(1, MAX_PAGE_SIZE)
        val fromIndex = effectivePage * effectivePageSize

        val pagedItems: List<MediaItem> = try {
            when {
                parentId == NODE_ROOT -> slicePage(buildRootTabs(), fromIndex, effectivePageSize)

                parentId == NODE_RECENT -> slicePage(buildRecentRootItems(player), fromIndex, effectivePageSize)

                parentId == NODE_TAB_HOME -> buildAndroidAutoHomeTabItems(fromIndex, effectivePageSize)

                parentId == NODE_TAB_LIBRARY -> slicePage(buildLibraryRootItems(), fromIndex, effectivePageSize)

                parentId == NODE_TAB_SEARCH -> buildAndroidAutoSearchTabItems(fromIndex, effectivePageSize)

                parentId == NODE_LIB_LIKED -> {
                    val liked = withContext(Dispatchers.IO) {
                        musicRepository.observeLikedTracks().first().take(MAX_CONTAINER_CACHE_TRACKS)
                    }
                    buildContainerChildrenWithShuffle(NODE_LIB_LIKED, liked, fromIndex, effectivePageSize)
                }

                parentId == NODE_LIB_DOWNLOADS -> {
                    val downloaded = withContext(Dispatchers.IO) {
                        musicRepository.observeDownloadedTracks().first().take(MAX_CONTAINER_CACHE_TRACKS)
                    }
                    buildContainerChildrenWithShuffle(NODE_LIB_DOWNLOADS, downloaded, fromIndex, effectivePageSize)
                }

                parentId == NODE_LIB_PLAYLISTS -> buildPlaylistsChildren(fromIndex, effectivePageSize)

                parentId == NODE_LIB_ALBUMS -> buildAlbumsChildren(fromIndex, effectivePageSize)

                parentId == NODE_LIB_ARTISTS -> buildArtistsChildren(fromIndex, effectivePageSize)

                parentId.startsWith(PREFIX_PLAYLIST) -> {
                    val plId = parentId.removePrefix(PREFIX_PLAYLIST)
                    val tracks = withContext(Dispatchers.IO) {
                        musicRepository.observePlaylistDetail(plId).first().second
                    }
                    buildContainerChildrenWithShuffle(parentId, tracks, fromIndex, effectivePageSize)
                }

                parentId.startsWith(PREFIX_REMOTE_PLAYLIST) -> {
                    val plId = parentId.removePrefix(PREFIX_REMOTE_PLAYLIST)
                    val titleHint = queueResolutionManager.albumTitleHints[plId]
                        ?: context.getString(R.string.playlist_item_type)
                    val tracks = withContext(Dispatchers.IO) {
                        musicRepository.fetchAlbumOrPlaylistDetail(plId, titleHint).tracks
                    }
                    buildContainerChildrenWithShuffle(parentId, tracks, fromIndex, effectivePageSize)
                }

                parentId.startsWith(PREFIX_ALBUM) -> {
                    val albId = parentId.removePrefix(PREFIX_ALBUM)
                    val titleHint = queueResolutionManager.albumTitleHints[albId]
                        ?: context.getString(R.string.auto_lib_albums)
                    val tracks = withContext(Dispatchers.IO) {
                        musicRepository.fetchAlbumOrPlaylistDetail(albId, titleHint).tracks
                    }
                    buildContainerChildrenWithShuffle(parentId, tracks, fromIndex, effectivePageSize)
                }

                parentId.startsWith(PREFIX_ARTIST) -> {
                    val artId = parentId.removePrefix(PREFIX_ARTIST)
                    val nameHint = queueResolutionManager.artistNameHints[artId] ?: artId
                    val tracks = withContext(Dispatchers.IO) {
                        musicRepository.fetchArtistDiscography(artId, nameHint).ifEmpty {
                            musicRepository.fetchArtistDetail(artId, nameHint).popularTracks
                        }
                    }
                    buildContainerChildrenWithShuffle(parentId, tracks, fromIndex, effectivePageSize)
                }

                parentId.startsWith(PREFIX_MIX) -> buildMixChildren(parentId, fromIndex, effectivePageSize)

                parentId.startsWith(PREFIX_MOOD) -> {
                    val query = parentId.removePrefix(PREFIX_MOOD)
                    val tracks = withContext(Dispatchers.IO) {
                        musicRepository.searchSongs(query)
                    }
                    buildContainerChildrenWithShuffle(parentId, tracks, fromIndex, effectivePageSize)
                }

                else -> emptyList()
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.w(TAG, "getChildren($parentId) failed gracefully: ${e.message}")
            emptyList()
        }

        return LibraryResult.ofItemList(pagedItems.take(MAX_UNPAGED_ITEMS), params)
    }

    suspend fun getItem(mediaId: String): LibraryResult<MediaItem> {
        when (mediaId) {
            NODE_ROOT -> {
                val rootItem = MediaItem.Builder()
                    .setMediaId(NODE_ROOT)
                    .setMediaMetadata(
                        MediaMetadata.Builder()
                            .setTitle(context.getString(R.string.app_name))
                            .setArtworkUri(itemFactory.resourceUri(R.drawable.ic_aa_logo))
                            .setIsBrowsable(true)
                            .setIsPlayable(false)
                            .setMediaType(MediaMetadata.MEDIA_TYPE_FOLDER_MIXED)
                            .build()
                    )
                    .build()
                return LibraryResult.ofItem(rootItem, null)
            }
            NODE_RECENT -> {
                val recentItem = MediaItem.Builder()
                    .setMediaId(NODE_RECENT)
                    .setMediaMetadata(
                        MediaMetadata.Builder()
                            .setTitle(context.getString(R.string.home_recent_plays))
                            .setArtworkUri(itemFactory.resourceUri(R.drawable.ic_aa_logo))
                            .setIsBrowsable(true)
                            .setIsPlayable(false)
                            .setMediaType(MediaMetadata.MEDIA_TYPE_FOLDER_MIXED)
                            .build()
                    )
                    .build()
                return LibraryResult.ofItem(recentItem, null)
            }
            NODE_TAB_HOME -> return LibraryResult.ofItem(
                itemFactory.rootTabFolder(
                    id = NODE_TAB_HOME,
                    title = context.getString(R.string.auto_root_home),
                    iconRes = R.drawable.ic_aa_home,
                    browsableHint = CONTENT_STYLE_GRID_ITEM_HINT_VALUE,
                    playableHint = CONTENT_STYLE_GRID_ITEM_HINT_VALUE
                ),
                null
            )
            NODE_TAB_SEARCH -> return LibraryResult.ofItem(
                itemFactory.rootTabFolder(
                    id = NODE_TAB_SEARCH,
                    title = context.getString(R.string.auto_root_search),
                    iconRes = R.drawable.ic_aa_search,
                    browsableHint = CONTENT_STYLE_GRID_ITEM_HINT_VALUE,
                    playableHint = CONTENT_STYLE_LIST_ITEM_HINT_VALUE
                ),
                null
            )
            NODE_TAB_LIBRARY -> return LibraryResult.ofItem(
                itemFactory.rootTabFolder(
                    id = NODE_TAB_LIBRARY,
                    title = context.getString(R.string.auto_root_library),
                    iconRes = R.drawable.ic_aa_library,
                    browsableHint = CONTENT_STYLE_LIST_ITEM_HINT_VALUE,
                    playableHint = CONTENT_STYLE_LIST_ITEM_HINT_VALUE
                ),
                null
            )
            NODE_LIB_LIKED -> return LibraryResult.ofItem(
                itemFactory.browsableContainerItem(
                    id = NODE_LIB_LIKED,
                    title = context.getString(R.string.auto_root_liked),
                    mediaType = MediaMetadata.MEDIA_TYPE_PLAYLIST,
                    iconRes = R.drawable.ic_aa_heart
                ),
                null
            )
            NODE_LIB_PLAYLISTS -> return LibraryResult.ofItem(
                itemFactory.browsableContainerItem(
                    id = NODE_LIB_PLAYLISTS,
                    title = context.getString(R.string.auto_root_playlists),
                    mediaType = MediaMetadata.MEDIA_TYPE_FOLDER_PLAYLISTS,
                    iconRes = R.drawable.ic_aa_library
                ),
                null
            )
            NODE_LIB_ALBUMS -> return LibraryResult.ofItem(
                itemFactory.browsableContainerItem(
                    id = NODE_LIB_ALBUMS,
                    title = context.getString(R.string.auto_lib_albums),
                    mediaType = MediaMetadata.MEDIA_TYPE_FOLDER_ALBUMS,
                    iconRes = R.drawable.ic_aa_album
                ),
                null
            )
            NODE_LIB_ARTISTS -> return LibraryResult.ofItem(
                itemFactory.browsableContainerItem(
                    id = NODE_LIB_ARTISTS,
                    title = context.getString(R.string.auto_lib_artists),
                    mediaType = MediaMetadata.MEDIA_TYPE_FOLDER_ARTISTS,
                    childrenPlayableHint = CONTENT_STYLE_GRID_ITEM_HINT_VALUE,
                    iconRes = R.drawable.ic_aa_artist
                ),
                null
            )
            NODE_LIB_DOWNLOADS -> return LibraryResult.ofItem(
                itemFactory.browsableContainerItem(
                    id = NODE_LIB_DOWNLOADS,
                    title = context.getString(R.string.auto_lib_downloads),
                    mediaType = MediaMetadata.MEDIA_TYPE_FOLDER_MIXED,
                    iconRes = R.drawable.ic_aa_download
                ),
                null
            )
        }

        if (mediaId.startsWith(PREFIX_ARTIST)) {
            val artId = mediaId.removePrefix(PREFIX_ARTIST)
            val name = queueResolutionManager.artistNameHints[artId] ?: artId
            return LibraryResult.ofItem(itemFactory.playableArtistItem(mediaId, name), null)
        }

        val rawContainerId = extractContainerIdOrNull(mediaId)
        if (rawContainerId != null) {
            val defaultTitleRes = when {
                mediaId.startsWith(PREFIX_ALBUM) -> R.string.auto_lib_albums
                mediaId.startsWith(PREFIX_MIX) -> R.string.home_your_mixes
                else -> R.string.playlist_item_type
            }
            val titleHint = queueResolutionManager.albumTitleHints[rawContainerId]
                ?: context.getString(defaultTitleRes)
            val container = itemFactory.browsableContainerItem(
                id = mediaId,
                title = titleHint,
                mediaType = if (mediaId.startsWith(PREFIX_ALBUM)) {
                    MediaMetadata.MEDIA_TYPE_ALBUM
                } else {
                    MediaMetadata.MEDIA_TYPE_PLAYLIST
                },
                iconRes = R.drawable.ic_aa_album
            )
            return LibraryResult.ofItem(container, null)
        }

        val dummy = MediaItem.Builder().setMediaId(mediaId).build()
        val resolved = try {
            queueResolutionManager.resolveFullMediaItem(dummy)
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            null
        }
        if (resolved == null || resolved === dummy) {
            return LibraryResult.ofError(SessionError.ERROR_BAD_VALUE)
        }
        return LibraryResult.ofItem(resolved, null)
    }

    private fun buildRootTabs(): List<MediaItem> = listOf(
        itemFactory.rootTabFolder(
            id = NODE_TAB_HOME,
            title = context.getString(R.string.auto_root_home),
            iconRes = R.drawable.ic_aa_home,
            browsableHint = CONTENT_STYLE_GRID_ITEM_HINT_VALUE,
            playableHint = CONTENT_STYLE_GRID_ITEM_HINT_VALUE
        ),
        itemFactory.rootTabFolder(
            id = NODE_TAB_SEARCH,
            title = context.getString(R.string.auto_root_search),
            iconRes = R.drawable.ic_aa_search,
            browsableHint = CONTENT_STYLE_GRID_ITEM_HINT_VALUE,
            playableHint = CONTENT_STYLE_LIST_ITEM_HINT_VALUE
        ),
        itemFactory.rootTabFolder(
            id = NODE_TAB_LIBRARY,
            title = context.getString(R.string.auto_root_library),
            iconRes = R.drawable.ic_aa_library,
            browsableHint = CONTENT_STYLE_LIST_ITEM_HINT_VALUE,
            playableHint = CONTENT_STYLE_LIST_ITEM_HINT_VALUE
        )
    )

    private suspend fun buildRecentRootItems(player: Player): List<MediaItem> {
        val currentItem = player.currentMediaItem
        if (currentItem != null && currentItem.mediaId.isNotBlank()) {
            val track = TrackMediaItemMapper.fromMediaItem(currentItem)
            val isPlaylist = TrackMediaItemMapper.isPlaylistContext(currentItem)
            return listOf(
                TrackMediaItemMapper.toMediaItem(
                    track = track,
                    artworkUriOverride = autoArtworkCache.getCachedContentUri(track.id),
                    isPlaylistContext = isPlaylist
                )
            )
        }

        val resumption = queueResolutionManager.loadResumptionQueue()
        val items = resumption.mediaItems
        if (items.isNotEmpty()) {
            val activeItem = items.getOrElse(resumption.startIndex) { items.first() }
            return listOf(activeItem)
        }
        return emptyList()
    }

    private fun buildLibraryRootItems(): List<MediaItem> = listOf(
        itemFactory.browsableContainerItem(
            id = NODE_LIB_LIKED,
            title = context.getString(R.string.auto_root_liked),
            mediaType = MediaMetadata.MEDIA_TYPE_PLAYLIST,
            childrenPlayableHint = CONTENT_STYLE_LIST_ITEM_HINT_VALUE,
            iconRes = R.drawable.ic_aa_heart
        ),
        itemFactory.browsableContainerItem(
            id = NODE_LIB_PLAYLISTS,
            title = context.getString(R.string.auto_root_playlists),
            mediaType = MediaMetadata.MEDIA_TYPE_FOLDER_PLAYLISTS,
            childrenBrowsableHint = CONTENT_STYLE_GRID_ITEM_HINT_VALUE,
            iconRes = R.drawable.ic_aa_library
        ),
        itemFactory.browsableContainerItem(
            id = NODE_LIB_ALBUMS,
            title = context.getString(R.string.auto_lib_albums),
            mediaType = MediaMetadata.MEDIA_TYPE_FOLDER_ALBUMS,
            childrenBrowsableHint = CONTENT_STYLE_GRID_ITEM_HINT_VALUE,
            iconRes = R.drawable.ic_aa_album
        ),
        itemFactory.browsableContainerItem(
            id = NODE_LIB_ARTISTS,
            title = context.getString(R.string.auto_lib_artists),
            mediaType = MediaMetadata.MEDIA_TYPE_FOLDER_ARTISTS,
            childrenPlayableHint = CONTENT_STYLE_GRID_ITEM_HINT_VALUE,
            iconRes = R.drawable.ic_aa_artist
        ),
        itemFactory.browsableContainerItem(
            id = NODE_LIB_DOWNLOADS,
            title = context.getString(R.string.auto_lib_downloads),
            mediaType = MediaMetadata.MEDIA_TYPE_FOLDER_MIXED,
            childrenPlayableHint = CONTENT_STYLE_LIST_ITEM_HINT_VALUE,
            iconRes = R.drawable.ic_aa_download
        )
    )

    private data class PendingMediaItem(
        val artworkKey: String?,
        val artworkUrl: String?,
        val circular: Boolean = false,
        val build: (ByteArray?) -> MediaItem
    )

    private suspend fun buildAndroidAutoHomeTabItems(
        fromIndex: Int,
        pageSize: Int
    ): List<MediaItem> = withContext(Dispatchers.IO) {
        if (fromIndex >= MAX_PAGE_SIZE) return@withContext emptyList()
        // Keep lastSearchTrackIds intact during background tab refreshes

        var recentTracks = musicRepository.observeRecentHistory(10).first()
        if (recentTracks.isEmpty() && musicRepository.isLoggedIn.value) {
            try {
                musicRepository.syncRemoteLibraryIfLoggedIn()
                recentTracks = musicRepository.observeRecentHistory(10).first()
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
            }
        }
        val activePlaylists = musicRepository.observeActivePlaylists().first()
        val savedArtists = musicRepository.observeSavedArtists().first()

        val pendingItems = mutableListOf<PendingMediaItem>()

        // 1. Quick 3x2 grid: Slot 1 Liked Songs, Slots 2-6 session-stable shuffled mix
        pendingItems.add(
            PendingMediaItem(artworkKey = null, artworkUrl = null) {
                itemFactory.browsableContainerItem(
                    id = NODE_LIB_LIKED,
                    title = context.getString(R.string.auto_root_liked),
                    subtitle = context.getString(R.string.library_liked_songs),
                    mediaType = MediaMetadata.MEDIA_TYPE_PLAYLIST,
                    childrenPlayableHint = CONTENT_STYLE_LIST_ITEM_HINT_VALUE,
                    iconRes = R.drawable.ic_aa_heart
                )
            }
        )

        val candidates = mutableListOf<PendingMediaItem>()
        activePlaylists.take(6).forEach { pl ->
            queueResolutionManager.albumTitleHints[pl.id] = pl.title
            val coverUrl = pl.thumbnailUrls.firstOrNull().orEmpty()
            candidates.add(
                PendingMediaItem(artworkKey = pl.id, artworkUrl = coverUrl) { art ->
                    itemFactory.browsableContainerItem(
                        id = if (pl.id.startsWith("local_pl_")) "$PREFIX_PLAYLIST${pl.id}" else "$PREFIX_REMOTE_PLAYLIST${pl.id}",
                        title = pl.title,
                        subtitle = pl.author?.takeIf { it.isNotBlank() }?.let {
                            "${context.getString(R.string.playlist_item_type)} • $it"
                        } ?: context.getString(R.string.playlist_item_type),
                        mediaType = MediaMetadata.MEDIA_TYPE_PLAYLIST,
                        childrenBrowsableHint = CONTENT_STYLE_GRID_ITEM_HINT_VALUE,
                        artworkUri = coverUrl.takeIf { it.isNotBlank() },
                        artworkBytes = art
                    )
                }
            )
        }
        savedArtists.take(6).forEach { artSummary ->
            queueResolutionManager.artistNameHints[artSummary.id] = artSummary.name
            candidates.add(
                PendingMediaItem(
                    artworkKey = artSummary.id,
                    artworkUrl = artSummary.thumbnailUrl,
                    circular = true
                ) { art ->
                    itemFactory.playableArtistItem(
                        id = "$PREFIX_ARTIST${artSummary.id}",
                        title = artSummary.name,
                        artworkUri = artSummary.thumbnailUrl,
                        artworkBytes = art
                    )
                }
            )
        }
        recentTracks.take(6).forEach { track ->
            queueResolutionManager.knownTracks[track.id] = track
            candidates.add(
                PendingMediaItem(artworkKey = track.id, artworkUrl = track.thumbnailUrl) { art ->
                    TrackMediaItemMapper.toMediaItem(
                        track = track,
                        artworkBytes = art,
                        groupTitle = null,
                        playableHint = CONTENT_STYLE_GRID_ITEM_HINT_VALUE
                    )
                }
            )
        }

        val shuffledCandidates = candidates.shuffled(Random(sessionShuffleSeed))
        pendingItems.addAll(shuffledCandidates.take(5))

        // 2. Home feed sections (collected as lightweight descriptors, capped at MAX_PAGE_SIZE before fetching art)
        val sections = try {
            musicRepository.buildHomeFeedSections(page = 0)
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            emptyList()
        }

        for (section in sections) {
            val remaining = MAX_PAGE_SIZE - pendingItems.size
            if (remaining <= 0) break
            val groupTitle = section.title
            if (section.id == "shelf_recent_carousel") {
                recentTracks.take(minOf(5, remaining)).forEach { track ->
                    queueResolutionManager.knownTracks[track.id] = track
                    pendingItems.add(
                        PendingMediaItem(artworkKey = track.id, artworkUrl = track.thumbnailUrl) { art ->
                            TrackMediaItemMapper.toMediaItem(
                                track = track,
                                artworkBytes = art,
                                groupTitle = groupTitle,
                                playableHint = CONTENT_STYLE_GRID_ITEM_HINT_VALUE
                            )
                        }
                    )
                }
                continue
            }

            val shelfItems = section.items.take(minOf(8, remaining))
            if (shelfItems.isNotEmpty()) {
                shelfItems.forEach { shelfItem ->
                    pendingItems.add(createPendingShelfItem(shelfItem, groupTitle))
                }
            } else if (section.tracks.isNotEmpty()) {
                section.tracks.take(minOf(8, remaining)).forEach { track ->
                    queueResolutionManager.knownTracks[track.id] = track
                    pendingItems.add(
                        PendingMediaItem(artworkKey = track.id, artworkUrl = track.thumbnailUrl) { art ->
                            TrackMediaItemMapper.toMediaItem(
                                track = track,
                                artworkBytes = art,
                                groupTitle = groupTitle,
                                playableHint = CONTENT_STYLE_GRID_ITEM_HINT_VALUE
                            )
                        }
                    )
                }
            }
        }

        if (pendingItems.size <= 1) {
            val fallbackTracks = try {
                musicRepository.searchSongs(FALLBACK_HOME_QUERY).take(15)
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                emptyList()
            }
            val groupTitle = context.getString(R.string.home_recommended)
            fallbackTracks.take((MAX_PAGE_SIZE - pendingItems.size).coerceAtLeast(0)).forEach { track ->
                queueResolutionManager.knownTracks[track.id] = track
                pendingItems.add(
                    PendingMediaItem(artworkKey = track.id, artworkUrl = track.thumbnailUrl) { art ->
                        TrackMediaItemMapper.toMediaItem(
                            track = track,
                            artworkBytes = art,
                            groupTitle = groupTitle,
                            playableHint = CONTENT_STYLE_GRID_ITEM_HINT_VALUE
                        )
                    }
                )
            }
        }

        // Paginate BEFORE fetching artwork so we only download bytes for the visible slice
        val visibleSlice = slicePage(pendingItems.take(MAX_PAGE_SIZE), fromIndex, pageSize)
        if (visibleSlice.isEmpty()) return@withContext emptyList()

        prefetchArtworkBatch(
            visibleSlice.mapNotNull { item ->
                val key = item.artworkKey ?: return@mapNotNull null
                val url = item.artworkUrl ?: ""
                Triple(key, url, item.circular)
            }
        )

        visibleSlice.map { item ->
            val cachedArt = item.artworkKey?.let { autoArtworkCache.getCached(it, item.circular) }
            item.build(cachedArt)
        }
    }

    private fun createPendingShelfItem(
        item: HomeShelfItem,
        groupTitle: String
    ): PendingMediaItem {
        return when (item.type) {
            HomeItemType.SONG -> {
                val track = item.track ?: Track(
                    id = item.id,
                    title = item.title,
                    artistName = item.subtitle,
                    thumbnailUrl = item.thumbnailUrl
                )
                queueResolutionManager.knownTracks[track.id] = track
                PendingMediaItem(artworkKey = track.id, artworkUrl = track.thumbnailUrl) { art ->
                    TrackMediaItemMapper.toMediaItem(
                        track = track,
                        artworkBytes = art,
                        groupTitle = groupTitle,
                        playableHint = CONTENT_STYLE_GRID_ITEM_HINT_VALUE
                    )
                }
            }
            HomeItemType.MIX -> {
                val mixKey = "$PREFIX_MIX${item.id}"
                queueResolutionManager.albumTitleHints[item.id] = item.title
                if (item.tracks.isNotEmpty()) {
                    queueResolutionManager.containerTracksCache[mixKey] = item.tracks
                    item.tracks.forEach { queueResolutionManager.knownTracks[it.id] = it }
                }
                PendingMediaItem(artworkKey = item.id, artworkUrl = item.hdArtworkUrl) { art ->
                    itemFactory.browsableContainerItem(
                        id = mixKey,
                        title = item.title,
                        subtitle = item.subtitle,
                        mediaType = MediaMetadata.MEDIA_TYPE_PLAYLIST,
                        childrenBrowsableHint = CONTENT_STYLE_GRID_ITEM_HINT_VALUE,
                        artworkUri = item.hdArtworkUrl,
                        artworkBytes = art,
                        groupTitle = groupTitle
                    )
                }
            }
            HomeItemType.ALBUM -> {
                queueResolutionManager.albumTitleHints[item.id] = item.title
                PendingMediaItem(artworkKey = item.id, artworkUrl = item.hdArtworkUrl) { art ->
                    itemFactory.browsableContainerItem(
                        id = "$PREFIX_ALBUM${item.id}",
                        title = item.title,
                        subtitle = item.subtitle,
                        mediaType = MediaMetadata.MEDIA_TYPE_ALBUM,
                        childrenBrowsableHint = CONTENT_STYLE_GRID_ITEM_HINT_VALUE,
                        artworkUri = item.hdArtworkUrl,
                        artworkBytes = art,
                        groupTitle = groupTitle
                    )
                }
            }
            HomeItemType.PLAYLIST -> {
                val isLocal = item.id.startsWith("local_pl_")
                val nodeId = if (isLocal) "$PREFIX_PLAYLIST${item.id}" else "$PREFIX_REMOTE_PLAYLIST${item.id}"
                queueResolutionManager.albumTitleHints[item.id] = item.title
                PendingMediaItem(artworkKey = item.id, artworkUrl = item.hdArtworkUrl) { art ->
                    itemFactory.browsableContainerItem(
                        id = nodeId,
                        title = item.title,
                        subtitle = item.subtitle,
                        mediaType = MediaMetadata.MEDIA_TYPE_PLAYLIST,
                        childrenBrowsableHint = CONTENT_STYLE_GRID_ITEM_HINT_VALUE,
                        artworkUri = item.hdArtworkUrl,
                        artworkBytes = art,
                        groupTitle = groupTitle
                    )
                }
            }
            HomeItemType.ARTIST -> {
                queueResolutionManager.artistNameHints[item.id] = item.title
                PendingMediaItem(
                    artworkKey = item.id,
                    artworkUrl = item.hdArtworkUrl,
                    circular = true
                ) { art ->
                    itemFactory.playableArtistItem(
                        id = "$PREFIX_ARTIST${item.id}",
                        title = item.title,
                        artworkUri = item.hdArtworkUrl,
                        artworkBytes = art,
                        groupTitle = groupTitle
                    )
                }
            }
        }
    }

    private suspend fun buildAndroidAutoSearchTabItems(
        fromIndex: Int,
        pageSize: Int
    ): List<MediaItem> = withContext(Dispatchers.IO) {
        if (fromIndex >= MAX_PAGE_SIZE) return@withContext emptyList()
        // Keep lastSearchTrackIds intact during background tab refreshes

        val (charts, _, moods) = try {
            musicRepository.loadExploreItalyData()
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            Triple(emptyList(), emptyList(), emptyList())
        }

        val cappedMoods = moods.take(6)
        val cappedCharts = charts.take((MAX_PAGE_SIZE - cappedMoods.size).coerceAtLeast(0))
        if (cappedCharts.isNotEmpty()) {
            cappedCharts.forEach { queueResolutionManager.knownTracks[it.id] = it }
            queueResolutionManager.lastBrowsedTracks = cappedCharts
            queueResolutionManager.lastBrowsedIsPlaylistContext = false
            queueResolutionManager.lastBrowsedArtistName = null
            queueResolutionManager.lastBrowsedArtistId = null
        }

        val totalSize = cappedMoods.size + cappedCharts.size
        if (fromIndex >= totalSize) return@withContext emptyList()

        val toIndex = (fromIndex + pageSize).coerceAtMost(totalSize)
        val items = mutableListOf<MediaItem>()
        val moodGroup = context.getString(R.string.explore_moods_genres)

        if (fromIndex < cappedMoods.size) {
            val moodEnd = toIndex.coerceAtMost(cappedMoods.size)
            for (idx in fromIndex until moodEnd) {
                val mood = cappedMoods[idx]
                val tileUri = autoArtworkCache.generateMoodTileUri(mood.title, mood.colorHex).toString()
                items.add(
                    itemFactory.browsableContainerItem(
                        id = "$PREFIX_MOOD${mood.query}",
                        title = mood.title,
                        subtitle = moodGroup,
                        mediaType = MediaMetadata.MEDIA_TYPE_FOLDER_MIXED,
                        childrenBrowsableHint = CONTENT_STYLE_GRID_ITEM_HINT_VALUE,
                        artworkUri = tileUri,
                        groupTitle = moodGroup
                    )
                )
            }
        }

        if (toIndex > cappedMoods.size) {
            val chartStart = (fromIndex - cappedMoods.size).coerceAtLeast(0)
            val chartEnd = (toIndex - cappedMoods.size).coerceAtMost(cappedCharts.size)
            val chartSlice = cappedCharts.subList(chartStart, chartEnd)
            val trendingGroup = context.getString(R.string.search_trending)
            items.addAll(
                itemFactory.toMediaItemsWithArtwork(
                    tracks = chartSlice,
                    groupTitle = trendingGroup,
                    updateLastBrowsed = false,
                    playableHint = CONTENT_STYLE_LIST_ITEM_HINT_VALUE
                )
            )
        }
        items
    }

    private suspend fun buildPlaylistsChildren(
        fromIndex: Int,
        pageSize: Int
    ): List<MediaItem> = withContext(Dispatchers.IO) {
        val isLoggedIn = musicRepository.isLoggedIn.value
        if (isLoggedIn) {
            if (musicRepository.remotePlaylists.value.isEmpty()) {
                try {
                    musicRepository.syncRemoteLibraryIfLoggedIn()
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Exception) {
                }
            }
            val pagePlaylists = slicePage(musicRepository.remotePlaylists.value, fromIndex, pageSize)
            if (pagePlaylists.isEmpty()) return@withContext emptyList()

            pagePlaylists.forEach { queueResolutionManager.albumTitleHints[it.id] = it.title }
            prefetchArtworkBatch(
                pagePlaylists.mapNotNull { pl ->
                    val coverUrl = pl.thumbnailUrls.firstOrNull().orEmpty()
                    if (coverUrl.isNotBlank()) Triple(pl.id, coverUrl, false) else null
                }
            )
            val groupTitle = context.getString(R.string.library_yt_playlists)
            pagePlaylists.map { pl ->
                val coverUrl = pl.thumbnailUrls.firstOrNull().orEmpty()
                itemFactory.browsableContainerItem(
                    id = "$PREFIX_REMOTE_PLAYLIST${pl.id}",
                    title = pl.title,
                    mediaType = MediaMetadata.MEDIA_TYPE_PLAYLIST,
                    childrenBrowsableHint = CONTENT_STYLE_GRID_ITEM_HINT_VALUE,
                    artworkUri = coverUrl,
                    artworkBytes = if (coverUrl.isNotBlank()) autoArtworkCache.getCached(pl.id) else null,
                    groupTitle = groupTitle
                )
            }
        } else {
            val pagePlaylists = slicePage(musicRepository.observeLocalPlaylists().first(), fromIndex, pageSize)
            if (pagePlaylists.isEmpty()) return@withContext emptyList()

            pagePlaylists.forEach { queueResolutionManager.albumTitleHints[it.id] = it.title }
            prefetchArtworkBatch(
                pagePlaylists.mapNotNull { pl ->
                    val coverUrl = pl.thumbnailUrls.firstOrNull().orEmpty()
                    if (coverUrl.isNotBlank()) Triple(pl.id, coverUrl, false) else null
                }
            )
            val groupTitle = context.getString(R.string.library_playlists)
            pagePlaylists.map { pl ->
                val coverUrl = pl.thumbnailUrls.firstOrNull().orEmpty()
                itemFactory.browsableContainerItem(
                    id = "$PREFIX_PLAYLIST${pl.id}",
                    title = pl.title,
                    mediaType = MediaMetadata.MEDIA_TYPE_PLAYLIST,
                    childrenBrowsableHint = CONTENT_STYLE_GRID_ITEM_HINT_VALUE,
                    artworkUri = coverUrl,
                    artworkBytes = if (coverUrl.isNotBlank()) autoArtworkCache.getCached(pl.id) else null,
                    groupTitle = groupTitle
                )
            }
        }
    }

    private suspend fun buildAlbumsChildren(
        fromIndex: Int,
        pageSize: Int
    ): List<MediaItem> = withContext(Dispatchers.IO) {
        val savedAlbums = musicRepository.observeSavedAlbums().first()
        val albums = if (savedAlbums.isNotEmpty()) {
            savedAlbums
        } else {
            try {
                musicRepository.loadExploreItalyData().second.take(12)
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                emptyList()
            }
        }
        val pageAlbums = slicePage(albums, fromIndex, pageSize)
        if (pageAlbums.isEmpty()) return@withContext emptyList()

        pageAlbums.forEach { queueResolutionManager.albumTitleHints[it.id] = it.title }
        prefetchArtworkBatch(
            pageAlbums.map { alb -> Triple(alb.id, alb.hdArtworkUrl, false) }
        )
        pageAlbums.map { alb ->
            itemFactory.browsableContainerItem(
                id = "$PREFIX_ALBUM${alb.id}",
                title = alb.title,
                mediaType = MediaMetadata.MEDIA_TYPE_ALBUM,
                childrenBrowsableHint = CONTENT_STYLE_GRID_ITEM_HINT_VALUE,
                artworkUri = alb.hdArtworkUrl,
                artworkBytes = autoArtworkCache.getCached(alb.id)
            )
        }
    }

    private suspend fun buildArtistsChildren(
        fromIndex: Int,
        pageSize: Int
    ): List<MediaItem> = withContext(Dispatchers.IO) {
        val savedArtists = musicRepository.observeSavedArtists().first()
        val pageArtists = slicePage(savedArtists, fromIndex, pageSize)
        if (pageArtists.isEmpty()) return@withContext emptyList()

        pageArtists.forEach { queueResolutionManager.artistNameHints[it.id] = it.name }
        prefetchArtworkBatch(
            pageArtists.map { artist -> Triple(artist.id, artist.thumbnailUrl, true) }
        )
        pageArtists.map { artist ->
            itemFactory.playableArtistItem(
                id = "$PREFIX_ARTIST${artist.id}",
                title = artist.name,
                artworkUri = artist.thumbnailUrl,
                artworkBytes = autoArtworkCache.getCached(artist.id, circular = true)
            )
        }
    }

    private suspend fun buildMixChildren(
        parentId: String,
        fromIndex: Int,
        pageSize: Int
    ): List<MediaItem> {
        val mixId = parentId.removePrefix(PREFIX_MIX)
        val cached = queueResolutionManager.containerTracksCache[parentId].orEmpty()
        val tracks = if (cached.isNotEmpty()) {
            cached
        } else {
            val titleHint = queueResolutionManager.albumTitleHints[mixId]
                ?: context.getString(R.string.home_your_mixes)
            val resolvedTracks = withContext(Dispatchers.IO) {
                try {
                    musicRepository.fetchAlbumOrPlaylistDetail(mixId, titleHint).tracks
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Exception) {
                    emptyList()
                }
            }
            if (resolvedTracks.isNotEmpty()) {
                resolvedTracks
            } else {
                withContext(Dispatchers.IO) {
                    val seedTrack = queueResolutionManager.knownTracks[mixId]
                        ?: musicRepository.observeRecentHistory(1).first().firstOrNull()
                    if (seedTrack != null) {
                        try {
                            musicRepository.fetchRelatedQueueForTrack(seedTrack)
                        } catch (e: CancellationException) {
                            throw e
                        } catch (_: Exception) {
                            emptyList()
                        }
                    } else {
                        emptyList()
                    }
                }
            }
        }
        return buildContainerChildrenWithShuffle(parentId, tracks, fromIndex, pageSize)
    }

    private suspend fun buildContainerChildrenWithShuffle(
        containerKey: String,
        tracks: List<Track>,
        fromIndex: Int,
        pageSize: Int
    ): List<MediaItem> {
        if (tracks.isEmpty()) return emptyList()
        val boundedTracks = tracks.take(MAX_CONTAINER_CACHE_TRACKS)
        // Keep lastSearchTrackIds intact during background tab refreshes
        val isPlaylistContainer = !containerKey.startsWith(PREFIX_MOOD)
        val isArtist = containerKey.startsWith(PREFIX_ARTIST)
        val artId = if (isArtist) containerKey.removePrefix(PREFIX_ARTIST) else null
        val artName = artId?.let { queueResolutionManager.artistNameHints[it] ?: it }
        queueResolutionManager.containerTracksCache[containerKey] = boundedTracks
        queueResolutionManager.containerIsPlaylistMap[containerKey] = isPlaylistContainer
        boundedTracks.forEach { queueResolutionManager.knownTracks[it.id] = it }

        queueResolutionManager.lastBrowsedTracks = boundedTracks
        queueResolutionManager.lastBrowsedIsPlaylistContext = isPlaylistContainer
        queueResolutionManager.lastBrowsedArtistName = artName
        queueResolutionManager.lastBrowsedArtistId = artId

        val totalItems = 1 + boundedTracks.size
        if (fromIndex >= totalItems) return emptyList()

        val includeShuffle = fromIndex == 0
        val trackStart = (fromIndex - 1).coerceAtLeast(0)
        val trackCount = (pageSize - if (includeShuffle) 1 else 0).coerceAtLeast(0)
        val pageTracks = boundedTracks.drop(trackStart).take(trackCount)

        val result = ArrayList<MediaItem>(pageTracks.size + if (includeShuffle) 1 else 0)
        if (includeShuffle) {
            result.add(
                itemFactory.actionPlayableItem(
                    mediaId = "$PREFIX_ACTION_SHUFFLE$containerKey",
                    title = context.getString(R.string.action_shuffle_play),
                    iconRes = R.drawable.ic_aa_shuffle
                )
            )
        }
        if (pageTracks.isNotEmpty()) {
            result.addAll(
                itemFactory.toMediaItemsWithArtwork(
                    tracks = pageTracks,
                    limit = pageTracks.size,
                    artistContextName = artName,
                    artistContextId = artId,
                    isPlaylistContext = isPlaylistContainer,
                    updateLastBrowsed = false,
                    playableHint = CONTENT_STYLE_LIST_ITEM_HINT_VALUE
                )
            )
        }
        return result
    }

    private suspend fun prefetchArtworkBatch(
        requests: List<Triple<String, String, Boolean>>
    ) {
        val missing = requests.filter { (key, url, circular) ->
            url.isNotBlank() && autoArtworkCache.getCached(key, circular) == null
        }
        if (missing.isEmpty()) return
        val semaphore = Semaphore(MAX_CONCURRENT_ARTWORK_FETCHES)
        withTimeoutOrNull(ARTWORK_BATCH_TIMEOUT_MS) {
            coroutineScope {
                missing.map { (key, url, circular) ->
                    async {
                        semaphore.withPermit {
                            autoArtworkCache.fetchOrGetCachedArtwork(key, url, circular)
                        }
                    }
                }.awaitAll()
            }
        }
    }

    private fun <T> slicePage(items: List<T>, fromIndex: Int, pageSize: Int): List<T> {
        if (items.isEmpty() || fromIndex >= items.size || pageSize <= 0) return emptyList()
        val toIndex = (fromIndex + pageSize).coerceAtMost(items.size)
        return items.subList(fromIndex, toIndex)
    }

    private fun extractContainerIdOrNull(mediaId: String): String? = when {
        mediaId.startsWith(PREFIX_PLAYLIST) -> mediaId.removePrefix(PREFIX_PLAYLIST)
        mediaId.startsWith(PREFIX_REMOTE_PLAYLIST) -> mediaId.removePrefix(PREFIX_REMOTE_PLAYLIST)
        mediaId.startsWith(PREFIX_ALBUM) -> mediaId.removePrefix(PREFIX_ALBUM)
        mediaId.startsWith(PREFIX_MIX) -> mediaId.removePrefix(PREFIX_MIX)
        mediaId.startsWith(PREFIX_MOOD) -> mediaId.removePrefix(PREFIX_MOOD)
        else -> null
    }

    companion object {
        private const val TAG = "GMusicAutoBrowse"
        const val MAX_PAGE_SIZE = 30
        const val MAX_UNPAGED_ITEMS = 100
        private const val MAX_CONTAINER_CACHE_TRACKS = 100
        private const val ARTWORK_BATCH_TIMEOUT_MS = 2_000L
        private const val MAX_CONCURRENT_ARTWORK_FETCHES = 4
        private const val EXTRA_SEARCH_SUPPORTED = "android.media.browse.SEARCH_SUPPORTED"
        private const val FALLBACK_HOME_QUERY = "Top 50 Italia"

        const val NODE_ROOT = "root"
        const val NODE_RECENT = "recent_root"
        const val NODE_TAB_HOME = "tab_home"
        const val NODE_TAB_SEARCH = "tab_search"
        const val NODE_TAB_LIBRARY = "tab_library"

        const val NODE_LIB_LIKED = "lib_liked"
        const val NODE_LIB_PLAYLISTS = "lib_playlists"
        const val NODE_LIB_ALBUMS = "lib_albums"
        const val NODE_LIB_ARTISTS = "lib_artists"
        const val NODE_LIB_DOWNLOADS = "lib_downloads"

        const val PREFIX_PLAYLIST = "playlist_"
        const val PREFIX_REMOTE_PLAYLIST = "remote_playlist_"
        const val PREFIX_ALBUM = "album_"
        const val PREFIX_ARTIST = "artist_"
        const val PREFIX_MIX = "mix_"
        const val PREFIX_MOOD = "mood_"
        const val PREFIX_ACTION_SHUFFLE = "action_shuffle_"
    }
}
