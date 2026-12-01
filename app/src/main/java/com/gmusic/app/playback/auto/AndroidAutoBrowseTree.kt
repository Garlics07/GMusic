package com.gmusic.app.playback.auto

import android.content.Context
import android.os.Bundle
import androidx.media3.common.MediaItem
import androidx.media3.common.MediaMetadata
import androidx.media3.common.Player
import androidx.media3.session.LibraryResult
import androidx.media3.session.MediaLibraryService.LibraryParams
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
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withContext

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
        val safePageSize = pageSize.coerceIn(1, MAX_PAGE_SIZE)
        val allItems: List<MediaItem> = when {
            parentId == NODE_ROOT -> buildRootTabs()

            parentId == NODE_RECENT -> buildRecentRootItems(player)

            parentId == NODE_TAB_HOME -> buildAndroidAutoHomeTabItems()

            parentId == NODE_TAB_LIBRARY -> buildLibraryRootItems()

            parentId == NODE_TAB_SEARCH -> buildAndroidAutoSearchTabItems()

            parentId == NODE_LIB_LIKED -> {
                val liked = withContext(Dispatchers.IO) {
                    musicRepository.observeLikedTracks().first().take(MAX_PAGE_SIZE)
                }
                buildContainerChildrenWithShuffle(NODE_LIB_LIKED, liked)
            }

            parentId == NODE_LIB_DOWNLOADS -> {
                val downloaded = withContext(Dispatchers.IO) {
                    musicRepository.observeDownloadedTracks().first().take(MAX_PAGE_SIZE)
                }
                buildContainerChildrenWithShuffle(NODE_LIB_DOWNLOADS, downloaded)
            }

            parentId == NODE_LIB_PLAYLISTS -> buildPlaylistsChildren()

            parentId == NODE_LIB_ALBUMS -> buildAlbumsChildren()

            parentId == NODE_LIB_ARTISTS -> buildArtistsChildren()

            parentId.startsWith(PREFIX_PLAYLIST) -> {
                val plId = parentId.removePrefix(PREFIX_PLAYLIST)
                val tracks = withContext(Dispatchers.IO) {
                    musicRepository.observePlaylistDetail(plId).first().second
                }
                buildContainerChildrenWithShuffle(parentId, tracks)
            }

            parentId.startsWith(PREFIX_REMOTE_PLAYLIST) -> {
                val plId = parentId.removePrefix(PREFIX_REMOTE_PLAYLIST)
                val titleHint = queueResolutionManager.albumTitleHints[plId]
                    ?: context.getString(R.string.playlist_item_type)
                val tracks = withContext(Dispatchers.IO) {
                    musicRepository.fetchAlbumOrPlaylistDetail(plId, titleHint).tracks
                }
                buildContainerChildrenWithShuffle(parentId, tracks)
            }

            parentId.startsWith(PREFIX_ALBUM) -> {
                val albId = parentId.removePrefix(PREFIX_ALBUM)
                val titleHint = queueResolutionManager.albumTitleHints[albId]
                    ?: context.getString(R.string.auto_lib_albums)
                val tracks = withContext(Dispatchers.IO) {
                    musicRepository.fetchAlbumOrPlaylistDetail(albId, titleHint).tracks
                }
                buildContainerChildrenWithShuffle(parentId, tracks)
            }

            parentId.startsWith(PREFIX_ARTIST) -> {
                val artId = parentId.removePrefix(PREFIX_ARTIST)
                val nameHint = queueResolutionManager.artistNameHints[artId] ?: artId
                val tracks = withContext(Dispatchers.IO) {
                    musicRepository.fetchArtistDiscography(artId, nameHint).ifEmpty {
                        musicRepository.fetchArtistDetail(artId, nameHint).popularTracks
                    }
                }
                buildContainerChildrenWithShuffle(parentId, tracks)
            }

            parentId.startsWith(PREFIX_MIX) -> buildMixChildren(parentId)

            parentId.startsWith(PREFIX_MOOD) -> {
                val query = parentId.removePrefix(PREFIX_MOOD)
                val tracks = withContext(Dispatchers.IO) {
                    musicRepository.searchSongs(query)
                }
                buildContainerChildrenWithShuffle(parentId, tracks)
            }

            else -> emptyList()
        }

        val fromIndex = (page * safePageSize).coerceAtMost(allItems.size)
        val toIndex = (fromIndex + safePageSize).coerceAtMost(allItems.size)
        val paged = if (pageSize <= 0 || pageSize == Int.MAX_VALUE) {
            allItems.take(MAX_PAGE_SIZE)
        } else {
            allItems.subList(fromIndex, toIndex)
        }
        return LibraryResult.ofItemList(paged, params)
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
        val resolved = queueResolutionManager.resolveFullMediaItem(dummy)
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
                    artworkBytes = autoArtworkCache.getCached(track.id),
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

    private suspend fun buildAndroidAutoHomeTabItems(): List<MediaItem> = withContext(Dispatchers.IO) {
        queueResolutionManager.lastSearchTrackIds = emptySet()
        // Clear lastBrowsedTracks so tapping any standalone song in Home builds a related queue
        queueResolutionManager.lastBrowsedTracks = emptyList()

        val result = mutableListOf<MediaItem>()
        var recentTracks = musicRepository.observeRecentHistory(10).first()
        if (recentTracks.isEmpty() && musicRepository.isLoggedIn.value) {
            musicRepository.syncRemoteLibraryIfLoggedIn()
            recentTracks = musicRepository.observeRecentHistory(10).first()
        }
        val activePlaylists = musicRepository.observeActivePlaylists().first()
        val savedArtists = musicRepository.observeSavedArtists().first()

        // 1. Quick 3x2 grid: Slot 1 Liked Songs, Slots 2-6 randomized mix (Playlists, Artists, Recent)
        val quickGridItems = mutableListOf<MediaItem>()
        quickGridItems.add(
            itemFactory.browsableContainerItem(
                id = NODE_LIB_LIKED,
                title = context.getString(R.string.auto_root_liked),
                subtitle = context.getString(R.string.library_liked_songs),
                mediaType = MediaMetadata.MEDIA_TYPE_PLAYLIST,
                childrenPlayableHint = CONTENT_STYLE_LIST_ITEM_HINT_VALUE,
                iconRes = R.drawable.ic_aa_heart
            )
        )

        val candidates = mutableListOf<suspend () -> MediaItem>()
        activePlaylists.take(6).forEach { pl ->
            candidates.add {
                queueResolutionManager.albumTitleHints[pl.id] = pl.title
                val art = autoArtworkCache.fetchOrGetCachedArtwork(pl.id, pl.thumbnailUrls.firstOrNull().orEmpty())
                itemFactory.browsableContainerItem(
                    id = if (pl.id.startsWith("local_pl_")) "$PREFIX_PLAYLIST${pl.id}" else "$PREFIX_REMOTE_PLAYLIST${pl.id}",
                    title = pl.title,
                    subtitle = pl.author?.takeIf { it.isNotBlank() }?.let {
                        "${context.getString(R.string.playlist_item_type)} • $it"
                    } ?: context.getString(R.string.playlist_item_type),
                    mediaType = MediaMetadata.MEDIA_TYPE_PLAYLIST,
                    childrenBrowsableHint = CONTENT_STYLE_GRID_ITEM_HINT_VALUE,
                    artworkBytes = art
                )
            }
        }
        savedArtists.take(6).forEach { artSummary ->
            candidates.add {
                queueResolutionManager.artistNameHints[artSummary.id] = artSummary.name
                val art = autoArtworkCache.fetchOrGetCachedArtwork(artSummary.id, artSummary.thumbnailUrl)
                itemFactory.playableArtistItem(
                    id = "$PREFIX_ARTIST${artSummary.id}",
                    title = artSummary.name,
                    artworkUri = artSummary.thumbnailUrl,
                    artworkBytes = art
                )
            }
        }
        recentTracks.take(6).forEach { track ->
            candidates.add {
                queueResolutionManager.knownTracks[track.id] = track
                val art = autoArtworkCache.fetchOrGetCachedArtwork(track.id, track.thumbnailUrl)
                TrackMediaItemMapper.toMediaItem(
                    track = track,
                    artworkBytes = art,
                    groupTitle = null,
                    playableHint = CONTENT_STYLE_GRID_ITEM_HINT_VALUE
                )
            }
        }

        val shuffledCandidates = candidates.shuffled(Random(System.currentTimeMillis() / 60_000L))
        for (cand in shuffledCandidates) {
            if (quickGridItems.size >= 6) break
            quickGridItems.add(cand())
        }
        result.addAll(quickGridItems)

        val sections = try {
            musicRepository.buildHomeFeedSections(page = 0)
        } catch (_: Exception) {
            emptyList()
        }

        for (section in sections) {
            val groupTitle = section.title
            if (section.id == "shelf_recent_carousel") {
                if (recentTracks.isNotEmpty()) {
                    result.addAll(
                        itemFactory.toMediaItemsWithArtwork(
                            tracks = recentTracks.take(5),
                            groupTitle = groupTitle,
                            updateLastBrowsed = false,
                            playableHint = CONTENT_STYLE_GRID_ITEM_HINT_VALUE
                        )
                    )
                }
                continue
            }

            val shelfItems = section.items.take(8)
            if (shelfItems.isNotEmpty()) {
                val mapped = coroutineScope {
                    shelfItems.map { shelfItem ->
                        async { mapShelfItemToAutoMediaItem(shelfItem, groupTitle) }
                    }.awaitAll()
                }
                result.addAll(mapped)
            } else if (section.tracks.isNotEmpty()) {
                result.addAll(
                    itemFactory.toMediaItemsWithArtwork(
                        tracks = section.tracks.take(8),
                        groupTitle = groupTitle,
                        updateLastBrowsed = false,
                        playableHint = CONTENT_STYLE_GRID_ITEM_HINT_VALUE
                    )
                )
            }
        }

        if (result.isEmpty()) {
            val fallbackTracks = musicRepository.searchSongs(FALLBACK_HOME_QUERY).take(15)
            result.addAll(
                itemFactory.toMediaItemsWithArtwork(
                    tracks = fallbackTracks,
                    groupTitle = context.getString(R.string.home_recommended),
                    updateLastBrowsed = false,
                    playableHint = CONTENT_STYLE_GRID_ITEM_HINT_VALUE
                )
            )
        }
        result.take(MAX_PAGE_SIZE)
    }

    private suspend fun mapShelfItemToAutoMediaItem(
        item: HomeShelfItem,
        groupTitle: String
    ): MediaItem {
        return when (item.type) {
            HomeItemType.SONG -> {
                val track = item.track ?: Track(
                    id = item.id,
                    title = item.title,
                    artistName = item.subtitle,
                    thumbnailUrl = item.thumbnailUrl
                )
                queueResolutionManager.knownTracks[track.id] = track
                val art = autoArtworkCache.fetchOrGetCachedArtwork(track.id, track.thumbnailUrl)
                TrackMediaItemMapper.toMediaItem(
                    track = track,
                    artworkBytes = art,
                    groupTitle = groupTitle,
                    playableHint = CONTENT_STYLE_GRID_ITEM_HINT_VALUE
                )
            }
            HomeItemType.MIX -> {
                val mixKey = "$PREFIX_MIX${item.id}"
                queueResolutionManager.albumTitleHints[item.id] = item.title
                if (item.tracks.isNotEmpty()) {
                    queueResolutionManager.containerTracksCache[mixKey] = item.tracks
                    item.tracks.forEach { queueResolutionManager.knownTracks[it.id] = it }
                }
                val art = autoArtworkCache.fetchOrGetCachedArtwork(item.id, item.hdArtworkUrl)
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
            HomeItemType.ALBUM -> {
                queueResolutionManager.albumTitleHints[item.id] = item.title
                val art = autoArtworkCache.fetchOrGetCachedArtwork(item.id, item.hdArtworkUrl)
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
            HomeItemType.PLAYLIST -> {
                val isLocal = item.id.startsWith("local_pl_")
                val nodeId = if (isLocal) "$PREFIX_PLAYLIST${item.id}" else "$PREFIX_REMOTE_PLAYLIST${item.id}"
                queueResolutionManager.albumTitleHints[item.id] = item.title
                val art = autoArtworkCache.fetchOrGetCachedArtwork(item.id, item.hdArtworkUrl)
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
            HomeItemType.ARTIST -> {
                queueResolutionManager.artistNameHints[item.id] = item.title
                val art = autoArtworkCache.fetchOrGetCachedArtwork(item.id, item.hdArtworkUrl, circular = true)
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

    private suspend fun buildAndroidAutoSearchTabItems(): List<MediaItem> = withContext(Dispatchers.IO) {
        queueResolutionManager.lastSearchTrackIds = emptySet()
        val (charts, _, moods) = musicRepository.loadExploreItalyData()
        val items = mutableListOf<MediaItem>()

        val moodGroup = context.getString(R.string.explore_moods_genres)
        moods.take(6).forEach { mood ->
            val tileBytes = autoArtworkCache.generateMoodTileBytes(mood.title, mood.colorHex)
            items.add(
                itemFactory.browsableContainerItem(
                    id = "$PREFIX_MOOD${mood.query}",
                    title = mood.title,
                    subtitle = moodGroup,
                    mediaType = MediaMetadata.MEDIA_TYPE_FOLDER_MIXED,
                    childrenBrowsableHint = CONTENT_STYLE_GRID_ITEM_HINT_VALUE,
                    artworkBytes = tileBytes,
                    groupTitle = moodGroup
                )
            )
        }

        val trendingGroup = context.getString(R.string.search_trending)
        items.addAll(
            itemFactory.toMediaItemsWithArtwork(
                tracks = charts.take(20),
                groupTitle = trendingGroup,
                updateLastBrowsed = true,
                playableHint = CONTENT_STYLE_LIST_ITEM_HINT_VALUE
            )
        )
        items.take(MAX_PAGE_SIZE)
    }

    private suspend fun buildPlaylistsChildren(): List<MediaItem> = withContext(Dispatchers.IO) {
        val isLoggedIn = musicRepository.isLoggedIn.value
        if (isLoggedIn) {
            if (musicRepository.remotePlaylists.value.isEmpty()) {
                musicRepository.syncRemoteLibraryIfLoggedIn()
            }
            val remotePlaylists = musicRepository.remotePlaylists.value
            coroutineScope {
                remotePlaylists.map { pl ->
                    async {
                        queueResolutionManager.albumTitleHints[pl.id] = pl.title
                        val coverUrl = pl.thumbnailUrls.firstOrNull().orEmpty()
                        val art = if (coverUrl.isNotBlank()) autoArtworkCache.fetchOrGetCachedArtwork(pl.id, coverUrl) else null
                        itemFactory.browsableContainerItem(
                            id = "$PREFIX_REMOTE_PLAYLIST${pl.id}",
                            title = pl.title,
                            mediaType = MediaMetadata.MEDIA_TYPE_PLAYLIST,
                            childrenBrowsableHint = CONTENT_STYLE_GRID_ITEM_HINT_VALUE,
                            artworkUri = coverUrl,
                            artworkBytes = art,
                            groupTitle = context.getString(R.string.library_yt_playlists)
                        )
                    }
                }.awaitAll()
            }
        } else {
            val localPlaylists = musicRepository.observeLocalPlaylists().first()
            coroutineScope {
                localPlaylists.map { pl ->
                    async {
                        queueResolutionManager.albumTitleHints[pl.id] = pl.title
                        val coverUrl = pl.thumbnailUrls.firstOrNull().orEmpty()
                        val art = if (coverUrl.isNotBlank()) autoArtworkCache.fetchOrGetCachedArtwork(pl.id, coverUrl) else null
                        itemFactory.browsableContainerItem(
                            id = "$PREFIX_PLAYLIST${pl.id}",
                            title = pl.title,
                            mediaType = MediaMetadata.MEDIA_TYPE_PLAYLIST,
                            childrenBrowsableHint = CONTENT_STYLE_GRID_ITEM_HINT_VALUE,
                            artworkUri = coverUrl,
                            artworkBytes = art,
                            groupTitle = context.getString(R.string.library_playlists)
                        )
                    }
                }.awaitAll()
            }
        }
    }

    private suspend fun buildAlbumsChildren(): List<MediaItem> = withContext(Dispatchers.IO) {
        val savedAlbums = musicRepository.observeSavedAlbums().first()
        val albums = if (savedAlbums.isNotEmpty()) {
            savedAlbums
        } else {
            musicRepository.loadExploreItalyData().second.take(12)
        }
        coroutineScope {
            albums.map { alb ->
                async {
                    queueResolutionManager.albumTitleHints[alb.id] = alb.title
                    val art = autoArtworkCache.fetchOrGetCachedArtwork(alb.id, alb.hdArtworkUrl)
                    itemFactory.browsableContainerItem(
                        id = "$PREFIX_ALBUM${alb.id}",
                        title = alb.title,
                        mediaType = MediaMetadata.MEDIA_TYPE_ALBUM,
                        childrenBrowsableHint = CONTENT_STYLE_GRID_ITEM_HINT_VALUE,
                        artworkUri = alb.hdArtworkUrl,
                        artworkBytes = art
                    )
                }
            }.awaitAll()
        }
    }

    private suspend fun buildArtistsChildren(): List<MediaItem> = withContext(Dispatchers.IO) {
        val savedArtists = musicRepository.observeSavedArtists().first()
        coroutineScope {
            savedArtists.take(24).map { artist ->
                async {
                    queueResolutionManager.artistNameHints[artist.id] = artist.name
                    val art = autoArtworkCache.fetchOrGetCachedArtwork(artist.id, artist.thumbnailUrl, circular = true)
                    itemFactory.playableArtistItem(
                        id = "$PREFIX_ARTIST${artist.id}",
                        title = artist.name,
                        artworkUri = artist.thumbnailUrl,
                        artworkBytes = art
                    )
                }
            }.awaitAll()
        }
    }

    private suspend fun buildMixChildren(parentId: String): List<MediaItem> {
        val mixId = parentId.removePrefix(PREFIX_MIX)
        val cached = queueResolutionManager.containerTracksCache[parentId].orEmpty()
        val tracks = if (cached.isNotEmpty()) {
            cached
        } else {
            val titleHint = queueResolutionManager.albumTitleHints[mixId]
                ?: context.getString(R.string.home_your_mixes)
            val resolvedTracks = withContext(Dispatchers.IO) {
                runCatching {
                    musicRepository.fetchAlbumOrPlaylistDetail(mixId, titleHint).tracks
                }.getOrDefault(emptyList())
            }
            if (resolvedTracks.isNotEmpty()) {
                resolvedTracks
            } else {
                // Fallback to related radio on a known/recent track only if mix resolution returned nothing
                withContext(Dispatchers.IO) {
                    val seedTrack = queueResolutionManager.knownTracks[mixId]
                        ?: musicRepository.observeRecentHistory(1).first().firstOrNull()
                    if (seedTrack != null) {
                        musicRepository.fetchRelatedQueueForTrack(seedTrack)
                    } else {
                        emptyList()
                    }
                }
            }
        }
        return buildContainerChildrenWithShuffle(parentId, tracks)
    }

    private suspend fun buildContainerChildrenWithShuffle(
        containerKey: String,
        tracks: List<Track>
    ): List<MediaItem> {
        if (tracks.isEmpty()) return emptyList()
        queueResolutionManager.lastSearchTrackIds = emptySet()
        val isPlaylistContainer = !containerKey.startsWith(PREFIX_MOOD)
        val isArtist = containerKey.startsWith(PREFIX_ARTIST)
        val artId = if (isArtist) containerKey.removePrefix(PREFIX_ARTIST) else null
        val artName = artId?.let { queueResolutionManager.artistNameHints[it] ?: it }
        queueResolutionManager.containerTracksCache[containerKey] = tracks
        queueResolutionManager.containerIsPlaylistMap[containerKey] = isPlaylistContainer
        tracks.forEach { queueResolutionManager.knownTracks[it.id] = it }

        val shuffleItem = itemFactory.actionPlayableItem(
            mediaId = "$PREFIX_ACTION_SHUFFLE$containerKey",
            title = context.getString(R.string.action_shuffle_play),
            iconRes = R.drawable.ic_aa_shuffle
        )
        val trackItems = itemFactory.toMediaItemsWithArtwork(
            tracks = tracks,
            artistContextName = artName,
            artistContextId = artId,
            isPlaylistContext = isPlaylistContainer,
            playableHint = CONTENT_STYLE_LIST_ITEM_HINT_VALUE
        )
        return listOf(shuffleItem) + trackItems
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
        const val MAX_PAGE_SIZE = 50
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
