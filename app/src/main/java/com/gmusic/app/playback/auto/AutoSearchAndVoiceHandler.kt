package com.gmusic.app.playback.auto

import android.app.SearchManager
import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.provider.MediaStore
import android.util.Log
import androidx.media3.common.MediaItem
import androidx.media3.common.MediaMetadata
import androidx.media3.common.Player
import androidx.media3.session.LibraryResult
import androidx.media3.session.MediaLibraryService.LibraryParams
import androidx.media3.session.MediaSession
import com.gmusic.app.R
import com.gmusic.app.data.repository.MusicRepository
import com.gmusic.app.domain.model.Track
import com.gmusic.app.playback.queue.AutoplayController
import com.gmusic.app.playback.queue.QueueResolutionManager
import com.gmusic.app.playback.queue.TrackMediaItemMapper
import com.google.common.collect.ImmutableList
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withContext

/**
 * Handles Android Auto text/voice search ([handleOnSearch], [handleGetSearchResult]) and
 * structured Google Assistant / MediaStore voice playback requests without blocking on artwork downloads.
 */
class AutoSearchAndVoiceHandler(
    private val context: Context,
    private val musicRepository: MusicRepository,
    private val queueResolutionManager: QueueResolutionManager,
    private val autoplayController: AutoplayController,
    private val autoArtworkCache: AutoArtworkCache,
    private val itemFactory: AutoMediaItemFactory
) {
    @Volatile private var lastSearchQuery: String? = null
    @Volatile private var lastEffectiveSearchQuery: String? = null
    @Volatile private var lastSearchResults: List<MediaItem> = emptyList()

    enum class VoiceFocus {
        EMPTY,
        ARTIST,
        ALBUM,
        PLAYLIST,
        AUDIO,
        GENRE,
        GENERAL
    }

    data class VoiceSearchRequest(
        val focus: VoiceFocus,
        val primaryQuery: String,
        val title: String?,
        val artist: String?,
        val album: String?,
        val playlist: String?
    )

    suspend fun handleOnSearch(
        session: androidx.media3.session.MediaLibraryService.MediaLibrarySession,
        browser: MediaSession.ControllerInfo,
        query: String,
        params: LibraryParams?
    ): LibraryResult<Void> {
        val effectiveQuery = extractQueryFromExtras(query, params?.extras)
        Log.i(TAG, "Android Auto onSearch: query='$query', effective='$effectiveQuery'")

        val groupedItems = if (effectiveQuery.isNotBlank()) {
            try {
                executeGroupedAutoSearch(effectiveQuery)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.w(TAG, "Android Auto search failed: ${e.message}")
                emptyList()
            }
        } else {
            emptyList()
        }
        lastSearchQuery = query
        lastEffectiveSearchQuery = effectiveQuery
        lastSearchResults = groupedItems

        // Notify using the exact original query string requested by the controller
        session.notifySearchResultChanged(browser, query, groupedItems.size, params)
        return LibraryResult.ofVoid(params)
    }

    suspend fun handleGetSearchResult(
        query: String,
        page: Int,
        pageSize: Int,
        params: LibraryParams?
    ): LibraryResult<ImmutableList<MediaItem>> {
        val effectiveQuery = extractQueryFromExtras(query, params?.extras)
        val cacheMatches = (
            query == lastSearchQuery ||
                (effectiveQuery.isNotBlank() && effectiveQuery == lastEffectiveSearchQuery)
            )
        val results = if (cacheMatches) {
            lastSearchResults
        } else if (effectiveQuery.isNotBlank()) {
            try {
                executeGroupedAutoSearch(effectiveQuery).also {
                    lastSearchQuery = query
                    lastEffectiveSearchQuery = effectiveQuery
                    lastSearchResults = it
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.w(TAG, "Android Auto getSearchResult failed: ${e.message}")
                emptyList()
            }
        } else {
            emptyList()
        }

        val safePage = page.coerceAtLeast(0)
        val safePageSize = pageSize.coerceIn(1, AndroidAutoBrowseTree.MAX_PAGE_SIZE)
        val fromIndex = (safePage * safePageSize).coerceAtMost(results.size)
        val toIndex = (fromIndex + safePageSize).coerceAtMost(results.size)
        val paged = if (pageSize <= 0 || pageSize == Int.MAX_VALUE) {
            results.take(AndroidAutoBrowseTree.MAX_UNPAGED_ITEMS)
        } else {
            results.subList(fromIndex, toIndex)
        }
        return LibraryResult.ofItemList(paged, params)
    }

    fun parseVoiceRequest(mediaItems: List<MediaItem>): VoiceSearchRequest? {
        val firstItem = mediaItems.firstOrNull() ?: return null
        val extras = firstItem.requestMetadata.extras
        val rawSearchQuery = firstItem.requestMetadata.searchQuery
        val hasExplicitUri = firstItem.requestMetadata.mediaUri != null || firstItem.localConfiguration != null
        val hasVoiceMetadata = rawSearchQuery != null ||
            (firstItem.mediaId.isBlank() && !hasExplicitUri) ||
            hasVoiceExtras(extras)

        if (!hasVoiceMetadata) return null
        return buildVoiceRequest(rawSearchQuery, extras)
    }

    fun parseVoiceIntent(intent: Intent): VoiceSearchRequest? {
        if (intent.action != MediaStore.INTENT_ACTION_MEDIA_PLAY_FROM_SEARCH &&
            intent.action != ACTION_MEDIA_PLAY_FROM_SEARCH
        ) {
            return null
        }
        return buildVoiceRequest(null, intent.extras)
    }

    suspend fun resolveVoicePlayback(
        request: VoiceSearchRequest,
        player: Player
    ): MediaSession.MediaItemsWithStartPosition {
        Log.i(TAG, "Risoluzione comando vocale: focus=${request.focus}, query='${request.primaryQuery}'")
        return try {
            when (request.focus) {
                VoiceFocus.EMPTY -> resolveEmptyVoiceQuery(player)
                VoiceFocus.ARTIST -> resolveArtistVoiceQuery(request, player)
                VoiceFocus.ALBUM -> resolveAlbumVoiceQuery(request, player)
                VoiceFocus.PLAYLIST -> resolvePlaylistVoiceQuery(request, player)
                VoiceFocus.AUDIO, VoiceFocus.GENRE, VoiceFocus.GENERAL -> resolveAudioOrGeneralVoiceQuery(request, player)
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.w(TAG, "Voice playback resolution failed, falling back to local/saved queue: ${e.message}")
            resolveOfflineOrSavedFallback(request.primaryQuery, player)
        }
    }

    private suspend fun resolveEmptyVoiceQuery(player: Player): MediaSession.MediaItemsWithStartPosition {
        if (player.mediaItemCount > 0) {
            val currentItems = (0 until player.mediaItemCount).map { player.getMediaItemAt(it) }
            val startIdx = player.currentMediaItemIndex.coerceIn(0, currentItems.lastIndex)
            val startPos = player.currentPosition.coerceAtLeast(0L)
            return MediaSession.MediaItemsWithStartPosition(currentItems, startIdx, startPos)
        }
        val resumed = try {
            queueResolutionManager.loadResumptionQueue()
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            MediaSession.MediaItemsWithStartPosition(emptyList(), 0, 0L)
        }
        val firstIsPlaylist = TrackMediaItemMapper.isPlaylistContext(resumed.mediaItems.firstOrNull())
        queueResolutionManager.ensureValidRepeatModeForContext(player, firstIsPlaylist)
        autoplayController.updateContextForQueue(resumed.mediaItems)
        return resumed
    }

    private suspend fun resolveArtistVoiceQuery(
        request: VoiceSearchRequest,
        player: Player
    ): MediaSession.MediaItemsWithStartPosition {
        val artistQuery = request.artist?.takeIf { it.isNotBlank() } ?: request.primaryQuery
        if (artistQuery.isBlank()) return resolveEmptyVoiceQuery(player)

        val full = try {
            withContext(Dispatchers.IO) {
                musicRepository.searchAllCategories(artistQuery, "artists")
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.w(TAG, "Artist voice search failed: ${e.message}")
            null
        }
        val art = full?.artists?.firstOrNull()
        if (art != null) {
            val tracks = try {
                withContext(Dispatchers.IO) {
                    musicRepository.fetchArtistDiscography(art.id, art.name).ifEmpty {
                        musicRepository.fetchArtistDetail(art.id, art.name).popularTracks
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.w(TAG, "Artist discography voice fetch failed: ${e.message}")
                emptyList()
            }
            if (tracks.isNotEmpty()) {
                autoplayController.setArtistContext(art.name, art.id)
                val queue = itemFactory.toMediaItemsFast(
                    tracks = tracks,
                    limit = 100,
                    isPlaylistContext = true,
                    artistContextName = art.name,
                    artistContextId = art.id
                )
                return MediaSession.MediaItemsWithStartPosition(queue, 0, 0L)
            }
        }
        return resolveAudioOrGeneralVoiceQuery(request, player)
    }

    private suspend fun resolveAlbumVoiceQuery(
        request: VoiceSearchRequest,
        player: Player
    ): MediaSession.MediaItemsWithStartPosition {
        val albumPart = request.album?.takeIf { it.isNotBlank() }
        val artistPart = request.artist?.takeIf { it.isNotBlank() }
        val albumQuery = listOfNotNull(albumPart, artistPart).joinToString(" ").ifBlank { request.primaryQuery }
        if (albumQuery.isBlank()) return resolveEmptyVoiceQuery(player)

        val full = try {
            withContext(Dispatchers.IO) {
                musicRepository.searchAllCategories(albumQuery, "albums")
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.w(TAG, "Album voice search failed: ${e.message}")
            null
        }
        val album = full?.albums?.firstOrNull()
        if (album != null) {
            val tracks = try {
                withContext(Dispatchers.IO) {
                    musicRepository.fetchAlbumOrPlaylistDetail(album.id, album.title).tracks
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.w(TAG, "Album detail voice fetch failed: ${e.message}")
                emptyList()
            }
            if (tracks.isNotEmpty()) {
                autoplayController.clearArtistContext()
                val queue = itemFactory.toMediaItemsFast(
                    tracks = tracks,
                    limit = 100,
                    isPlaylistContext = true
                )
                return MediaSession.MediaItemsWithStartPosition(queue, 0, 0L)
            }
        }
        return resolveAudioOrGeneralVoiceQuery(request, player)
    }

    private suspend fun resolvePlaylistVoiceQuery(
        request: VoiceSearchRequest,
        player: Player
    ): MediaSession.MediaItemsWithStartPosition {
        val plQuery = request.playlist?.takeIf { it.isNotBlank() }
            ?: request.title?.takeIf { it.isNotBlank() }
            ?: request.primaryQuery
        if (plQuery.isBlank()) return resolveEmptyVoiceQuery(player)

        val localOrActive = withContext(Dispatchers.IO) {
            musicRepository.observeActivePlaylists().first()
        }
        val matchedOwn = localOrActive.firstOrNull {
            it.title.equals(plQuery, ignoreCase = true) || it.title.contains(plQuery, ignoreCase = true)
        }
        if (matchedOwn != null) {
            val tracks = try {
                withContext(Dispatchers.IO) {
                    if (matchedOwn.id.startsWith("local_pl_")) {
                        musicRepository.observePlaylistDetail(matchedOwn.id).first().second
                    } else {
                        musicRepository.fetchAlbumOrPlaylistDetail(matchedOwn.id, matchedOwn.title).tracks
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.w(TAG, "Own playlist voice fetch failed: ${e.message}")
                emptyList()
            }
            if (tracks.isNotEmpty()) {
                autoplayController.clearArtistContext()
                val queue = itemFactory.toMediaItemsFast(
                    tracks = tracks,
                    limit = 100,
                    isPlaylistContext = true
                )
                return MediaSession.MediaItemsWithStartPosition(queue, 0, 0L)
            }
        }

        val full = try {
            withContext(Dispatchers.IO) {
                musicRepository.searchAllCategories(plQuery, "playlists")
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.w(TAG, "Remote playlist voice search failed: ${e.message}")
            null
        }
        val remotePl = full?.playlists?.firstOrNull()
        if (remotePl != null) {
            val tracks = try {
                withContext(Dispatchers.IO) {
                    musicRepository.fetchAlbumOrPlaylistDetail(remotePl.id, remotePl.title).tracks
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.w(TAG, "Remote playlist detail voice fetch failed: ${e.message}")
                emptyList()
            }
            if (tracks.isNotEmpty()) {
                autoplayController.clearArtistContext()
                val queue = itemFactory.toMediaItemsFast(
                    tracks = tracks,
                    limit = 100,
                    isPlaylistContext = true
                )
                return MediaSession.MediaItemsWithStartPosition(queue, 0, 0L)
            }
        }
        return resolveAudioOrGeneralVoiceQuery(request, player)
    }

    private suspend fun resolveAudioOrGeneralVoiceQuery(
        request: VoiceSearchRequest,
        player: Player
    ): MediaSession.MediaItemsWithStartPosition {
        val combinedTitleArtist = listOfNotNull(
            request.title?.takeIf { it.isNotBlank() },
            request.artist?.takeIf { it.isNotBlank() }
        ).joinToString(" ")
        val query = combinedTitleArtist.ifBlank { request.primaryQuery }.trim()
        if (query.isBlank()) return resolveEmptyVoiceQuery(player)

        val directSongs = try {
            withContext(Dispatchers.IO) {
                musicRepository.searchSongs(query)
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.w(TAG, "Direct song voice search failed: ${e.message}")
            emptyList()
        }
        if (directSongs.isNotEmpty()) {
            autoplayController.clearArtistContext()
            queueResolutionManager.ensureValidRepeatModeForContext(player, isPlaylistContext = false)
            val queue = try {
                queueResolutionManager.buildRelatedQueueMediaItems(directSongs.first())
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                itemFactory.toMediaItemsFast(tracks = directSongs, limit = 30, isPlaylistContext = false)
            }
            return MediaSession.MediaItemsWithStartPosition(queue, 0, 0L)
        }

        val full = try {
            withContext(Dispatchers.IO) {
                musicRepository.searchAllCategories(query, "all")
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.w(TAG, "General voice search failed: ${e.message}")
            null
        }
        if (full != null && full.artists.isNotEmpty()) {
            val art = full.artists.first()
            val artistTracks = try {
                withContext(Dispatchers.IO) {
                    musicRepository.fetchArtistDiscography(art.id, art.name).ifEmpty {
                        musicRepository.fetchArtistDetail(art.id, art.name).popularTracks
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                emptyList()
            }
            if (artistTracks.isNotEmpty()) {
                autoplayController.setArtistContext(art.name, art.id)
                val queue = itemFactory.toMediaItemsFast(
                    tracks = artistTracks,
                    limit = 100,
                    isPlaylistContext = true,
                    artistContextName = art.name,
                    artistContextId = art.id
                )
                return MediaSession.MediaItemsWithStartPosition(queue, 0, 0L)
            }
        }
        if (full != null && full.songs.isNotEmpty()) {
            autoplayController.clearArtistContext()
            queueResolutionManager.ensureValidRepeatModeForContext(player, isPlaylistContext = false)
            val queue = try {
                queueResolutionManager.buildRelatedQueueMediaItems(full.songs.first())
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                itemFactory.toMediaItemsFast(tracks = full.songs, limit = 30, isPlaylistContext = false)
            }
            return MediaSession.MediaItemsWithStartPosition(queue, 0, 0L)
        }

        return resolveOfflineOrSavedFallback(query, player)
    }

    private suspend fun resolveOfflineOrSavedFallback(
        query: String,
        player: Player
    ): MediaSession.MediaItemsWithStartPosition {
        if (query.isNotBlank()) {
            val localMatches = findLocalOfflineTracks(query)
            if (localMatches.isNotEmpty()) {
                autoplayController.clearArtistContext()
                queueResolutionManager.ensureValidRepeatModeForContext(player, isPlaylistContext = true)
                val queue = itemFactory.toMediaItemsFast(
                    tracks = localMatches,
                    limit = 50,
                    isPlaylistContext = true
                )
                return MediaSession.MediaItemsWithStartPosition(queue, 0, 0L)
            }
        }
        return resolveEmptyVoiceQuery(player)
    }

    private suspend fun findLocalOfflineTracks(query: String): List<Track> = withContext(Dispatchers.IO) {
        val needle = query.trim()
        if (needle.isBlank()) return@withContext emptyList()
        val combined = LinkedHashMap<String, Track>()
        try {
            musicRepository.observeDownloadedTracks().first().forEach { combined.putIfAbsent(it.id, it) }
            musicRepository.observeLikedTracks().first().forEach { combined.putIfAbsent(it.id, it) }
            musicRepository.observeRecentHistory(50).first().forEach { combined.putIfAbsent(it.id, it) }
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
        }
        val knownSnapshot = synchronized(queueResolutionManager.knownTracks) {
            queueResolutionManager.knownTracks.values.toList()
        }
        knownSnapshot.forEach { combined.putIfAbsent(it.id, it) }

        combined.values.filter { track ->
            track.title.contains(needle, ignoreCase = true) ||
                track.artistName.contains(needle, ignoreCase = true) ||
                track.albumTitle?.contains(needle, ignoreCase = true) == true
        }
    }

    private suspend fun executeGroupedAutoSearch(query: String): List<MediaItem> = withContext(Dispatchers.IO) {
        val full = try {
            musicRepository.searchAllCategories(query, "all")
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.w(TAG, "Grouped Auto search failed, falling back to local tracks: ${e.message}")
            null
        }

        if (full == null) {
            val localMatches = findLocalOfflineTracks(query).take(15)
            if (localMatches.isEmpty()) {
                queueResolutionManager.lastSearchTrackIds = emptySet()
                return@withContext emptyList()
            }
            queueResolutionManager.lastSearchTrackIds = localMatches.map { it.id }.toSet()
            return@withContext itemFactory.toMediaItemsFast(
                tracks = localMatches,
                groupTitle = context.getString(R.string.filter_songs),
                isPlaylistContext = false,
                isSearchResult = true,
                playableHint = TrackMediaItemMapper.CONTENT_STYLE_LIST_ITEM_HINT_VALUE
            )
        }

        val results = mutableListOf<MediaItem>()

        if (full.songs.isNotEmpty()) {
            val topSongs = full.songs.take(15)
            queueResolutionManager.lastSearchTrackIds = topSongs.map { it.id }.toSet()
            val songsHeader = context.getString(R.string.filter_songs)
            results.addAll(
                itemFactory.toMediaItemsFast(
                    tracks = topSongs,
                    groupTitle = songsHeader,
                    isPlaylistContext = false,
                    isSearchResult = true,
                    playableHint = TrackMediaItemMapper.CONTENT_STYLE_LIST_ITEM_HINT_VALUE
                )
            )
        } else {
            queueResolutionManager.lastSearchTrackIds = emptySet()
        }

        if (full.artists.isNotEmpty()) {
            val artistsHeader = context.getString(R.string.filter_artists)
            val artistItems = full.artists.take(8).map { artist ->
                queueResolutionManager.artistNameHints[artist.id] = artist.name
                val art = autoArtworkCache.getCached(artist.id, circular = true)
                itemFactory.playableArtistItem(
                    id = "${AndroidAutoBrowseTree.PREFIX_ARTIST}${artist.id}",
                    title = artist.name,
                    artworkUri = artist.hdArtworkUrl,
                    artworkBytes = art,
                    groupTitle = artistsHeader
                )
            }
            results.addAll(artistItems)
        }

        if (full.albums.isNotEmpty()) {
            val albumsHeader = context.getString(R.string.filter_albums)
            val albumItems = full.albums.take(8).map { album ->
                queueResolutionManager.albumTitleHints[album.id] = album.title
                val art = autoArtworkCache.getCached(album.id)
                itemFactory.browsableContainerItem(
                    id = "${AndroidAutoBrowseTree.PREFIX_ALBUM}${album.id}",
                    title = album.title,
                    subtitle = album.artistName,
                    mediaType = MediaMetadata.MEDIA_TYPE_ALBUM,
                    childrenBrowsableHint = TrackMediaItemMapper.CONTENT_STYLE_GRID_ITEM_HINT_VALUE,
                    artworkUri = album.hdArtworkUrl,
                    artworkBytes = art,
                    groupTitle = albumsHeader
                )
            }
            results.addAll(albumItems)
        }

        if (full.playlists.isNotEmpty()) {
            val playlistsHeader = context.getString(R.string.filter_playlists)
            val plItems = full.playlists.take(8).map { pl ->
                queueResolutionManager.albumTitleHints[pl.id] = pl.title
                val cover = pl.thumbnailUrls.firstOrNull().orEmpty()
                val art = autoArtworkCache.getCached(pl.id)
                itemFactory.browsableContainerItem(
                    id = "${AndroidAutoBrowseTree.PREFIX_REMOTE_PLAYLIST}${pl.id}",
                    title = pl.title,
                    subtitle = pl.author ?: context.getString(R.string.playlist_item_type),
                    mediaType = MediaMetadata.MEDIA_TYPE_PLAYLIST,
                    childrenBrowsableHint = TrackMediaItemMapper.CONTENT_STYLE_GRID_ITEM_HINT_VALUE,
                    artworkUri = cover,
                    artworkBytes = art,
                    groupTitle = playlistsHeader
                )
            }
            results.addAll(plItems)
        }

        results.take(AndroidAutoBrowseTree.MAX_PAGE_SIZE)
    }

    private fun buildVoiceRequest(rawSearchQuery: String?, extras: Bundle?): VoiceSearchRequest {
        val focusStr = extras?.getString(MediaStore.EXTRA_MEDIA_FOCUS)
        val title = extras?.getString(MediaStore.EXTRA_MEDIA_TITLE)?.trim()?.takeIf { it.isNotBlank() }
        val artist = extras?.getString(MediaStore.EXTRA_MEDIA_ARTIST)?.trim()?.takeIf { it.isNotBlank() }
        val album = extras?.getString(MediaStore.EXTRA_MEDIA_ALBUM)?.trim()?.takeIf { it.isNotBlank() }
        val playlist = extras?.getString(EXTRA_MEDIA_PLAYLIST)?.trim()?.takeIf { it.isNotBlank() }
        val genre = extras?.getString(EXTRA_MEDIA_GENRE)?.trim()?.takeIf { it.isNotBlank() }
        val queryExtra = extras?.getString(SearchManager.QUERY)?.trim()?.takeIf { it.isNotBlank() }
            ?: extras?.getString(EXTRA_LEGACY_QUERY)?.trim()?.takeIf { it.isNotBlank() }
        val primaryQuery = rawSearchQuery?.trim()?.takeIf { it.isNotBlank() }
            ?: queryExtra
            ?: listOfNotNull(title, artist).joinToString(" ").takeIf { it.isNotBlank() }
            ?: album
            ?: playlist
            ?: genre
            ?: ""

        val focus = when {
            primaryQuery.isBlank() && title == null && artist == null && album == null && playlist == null && genre == null ->
                VoiceFocus.EMPTY
            focusStr == MediaStore.Audio.Artists.ENTRY_CONTENT_TYPE -> VoiceFocus.ARTIST
            focusStr == MediaStore.Audio.Albums.ENTRY_CONTENT_TYPE -> VoiceFocus.ALBUM
            focusStr == MediaStore.Audio.Playlists.ENTRY_CONTENT_TYPE -> VoiceFocus.PLAYLIST
            focusStr == MediaStore.Audio.Genres.ENTRY_CONTENT_TYPE -> VoiceFocus.GENRE
            focusStr == MediaStore.Audio.Media.ENTRY_CONTENT_TYPE -> VoiceFocus.AUDIO
            else -> VoiceFocus.GENERAL
        }

        return VoiceSearchRequest(
            focus = focus,
            primaryQuery = primaryQuery,
            title = title,
            artist = artist,
            album = album,
            playlist = playlist
        )
    }

    private fun hasVoiceExtras(extras: Bundle?): Boolean {
        if (extras == null) return false
        return extras.containsKey(MediaStore.EXTRA_MEDIA_FOCUS) ||
            extras.containsKey(SearchManager.QUERY) ||
            extras.containsKey(MediaStore.EXTRA_MEDIA_TITLE) ||
            extras.containsKey(MediaStore.EXTRA_MEDIA_ARTIST) ||
            extras.containsKey(MediaStore.EXTRA_MEDIA_ALBUM) ||
            extras.containsKey(EXTRA_MEDIA_PLAYLIST) ||
            extras.containsKey(EXTRA_MEDIA_GENRE) ||
            extras.containsKey(EXTRA_LEGACY_QUERY)
    }

    private fun extractQueryFromExtras(query: String, extras: Bundle?): String =
        query.ifBlank {
            extras?.getString(SearchManager.QUERY)
                ?: extras?.getString(MediaStore.EXTRA_MEDIA_TITLE)
                ?: extras?.getString(MediaStore.EXTRA_MEDIA_ARTIST)
                ?: extras?.getString(MediaStore.EXTRA_MEDIA_ALBUM)
                ?: extras?.getString(EXTRA_LEGACY_QUERY)
                ?: ""
        }.trim()

    companion object {
        private const val TAG = "GMusicAudio"
        private const val ACTION_MEDIA_PLAY_FROM_SEARCH = "android.media.action.MEDIA_PLAY_FROM_SEARCH"
        private const val EXTRA_LEGACY_QUERY = "android.intent.extra.query"
        private const val EXTRA_MEDIA_PLAYLIST = "android.intent.extra.playlist"
        private const val EXTRA_MEDIA_GENRE = "android.intent.extra.genre"
    }
}
