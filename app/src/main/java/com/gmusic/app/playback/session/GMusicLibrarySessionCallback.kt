package com.gmusic.app.playback.session

import android.content.Context
import android.os.Bundle
import android.util.Log
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.Player
import androidx.media3.session.LibraryResult
import androidx.media3.session.MediaLibraryService.LibraryParams
import androidx.media3.session.MediaLibraryService.MediaLibrarySession
import androidx.media3.session.MediaSession
import androidx.media3.session.SessionCommand
import androidx.media3.session.SessionResult
import com.gmusic.app.data.repository.MusicRepository
import com.gmusic.app.playback.auto.AndroidAutoBrowseTree
import com.gmusic.app.playback.auto.AutoMediaItemFactory
import com.gmusic.app.playback.auto.AutoSearchAndVoiceHandler
import com.gmusic.app.playback.queue.AutoplayController
import com.gmusic.app.playback.queue.QueueResolutionManager
import com.gmusic.app.playback.queue.TrackMediaItemMapper
import com.google.common.collect.ImmutableList
import com.google.common.util.concurrent.Futures
import com.google.common.util.concurrent.ListenableFuture
import kotlin.math.abs
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.guava.future
import kotlinx.coroutines.withContext

/**
 * [MediaLibrarySession.Callback] delegating browse tree, search/voice handling,
 * fast queue resolution, custom session commands, and playback resumption.
 */
class GMusicLibrarySessionCallback(
    private val context: Context,
    private val player: Player,
    private val serviceScope: CoroutineScope,
    private val musicRepository: MusicRepository,
    private val sessionControlsManager: SessionControlsManager,
    private val browseTree: AndroidAutoBrowseTree,
    private val searchAndVoiceHandler: AutoSearchAndVoiceHandler,
    private val queueResolutionManager: QueueResolutionManager,
    private val autoplayController: AutoplayController,
    private val itemFactory: AutoMediaItemFactory
) : MediaLibrarySession.Callback {

    override fun onConnect(
        session: MediaSession,
        controller: MediaSession.ControllerInfo
    ): MediaSession.ConnectionResult {
        val defaultResult = super.onConnect(session, controller)
        val sessionCommands = defaultResult.availableSessionCommands
            .buildUpon()
            .add(SessionCommand(SessionControlsManager.ACTION_TOGGLE_LIKE, Bundle.EMPTY))
            .add(SessionCommand(SessionControlsManager.ACTION_TOGGLE_SHUFFLE, Bundle.EMPTY))
            .add(SessionCommand(SessionControlsManager.ACTION_CYCLE_REPEAT, Bundle.EMPTY))
            .build()
        return MediaSession.ConnectionResult.accept(
            sessionCommands,
            defaultResult.availablePlayerCommands
        )
    }

    override fun onPostConnect(session: MediaSession, controller: MediaSession.ControllerInfo) {
        super.onPostConnect(session, controller)
        sessionControlsManager.updateSessionCustomLayout()
    }

    override fun onCustomCommand(
        session: MediaSession,
        controller: MediaSession.ControllerInfo,
        customCommand: SessionCommand,
        args: Bundle
    ): ListenableFuture<SessionResult> {
        when (customCommand.customAction) {
            SessionControlsManager.ACTION_TOGGLE_LIKE -> {
                sessionControlsManager.toggleCurrentTrackLikeFromSession()
                return Futures.immediateFuture(SessionResult(SessionResult.RESULT_SUCCESS))
            }
            SessionControlsManager.ACTION_TOGGLE_SHUFFLE -> {
                sessionControlsManager.toggleShuffleFromSession()
                return Futures.immediateFuture(SessionResult(SessionResult.RESULT_SUCCESS))
            }
            SessionControlsManager.ACTION_CYCLE_REPEAT -> {
                sessionControlsManager.cycleRepeatFromSession()
                return Futures.immediateFuture(SessionResult(SessionResult.RESULT_SUCCESS))
            }
        }
        return super.onCustomCommand(session, controller, customCommand, args)
    }

    override fun onGetLibraryRoot(
        session: MediaLibrarySession,
        browser: MediaSession.ControllerInfo,
        params: LibraryParams?
    ): ListenableFuture<LibraryResult<MediaItem>> =
        Futures.immediateFuture(browseTree.getLibraryRoot(params))

    override fun onGetChildren(
        session: MediaLibrarySession,
        browser: MediaSession.ControllerInfo,
        parentId: String,
        page: Int,
        pageSize: Int,
        params: LibraryParams?
    ): ListenableFuture<LibraryResult<ImmutableList<MediaItem>>> = serviceScope.future {
        browseTree.getChildren(parentId, page, pageSize, params, player)
    }

    override fun onSearch(
        session: MediaLibrarySession,
        browser: MediaSession.ControllerInfo,
        query: String,
        params: LibraryParams?
    ): ListenableFuture<LibraryResult<Void>> = serviceScope.future {
        searchAndVoiceHandler.handleOnSearch(session, browser, query, params)
    }

    override fun onGetSearchResult(
        session: MediaLibrarySession,
        browser: MediaSession.ControllerInfo,
        query: String,
        page: Int,
        pageSize: Int,
        params: LibraryParams?
    ): ListenableFuture<LibraryResult<ImmutableList<MediaItem>>> = serviceScope.future {
        searchAndVoiceHandler.handleGetSearchResult(query, page, pageSize, params)
    }

    override fun onGetItem(
        session: MediaLibrarySession,
        browser: MediaSession.ControllerInfo,
        mediaId: String
    ): ListenableFuture<LibraryResult<MediaItem>> = serviceScope.future {
        browseTree.getItem(mediaId)
    }

    override fun onPlaybackResumption(
        mediaSession: MediaSession,
        controller: MediaSession.ControllerInfo
    ): ListenableFuture<MediaSession.MediaItemsWithStartPosition> = serviceScope.future {
        if (player.mediaItemCount > 0) {
            val currentItems = (0 until player.mediaItemCount).map { player.getMediaItemAt(it) }
            val startIdx = player.currentMediaItemIndex.coerceIn(0, currentItems.lastIndex)
            val startPos = player.currentPosition.coerceAtLeast(0L)
            return@future MediaSession.MediaItemsWithStartPosition(currentItems, startIdx, startPos)
        }
        val resumed = queueResolutionManager.loadResumptionQueue()
        val firstIsPlaylist = TrackMediaItemMapper.isPlaylistContext(resumed.mediaItems.firstOrNull())
        queueResolutionManager.ensureValidRepeatModeForContext(player, firstIsPlaylist)
        autoplayController.updateContextForQueue(resumed.mediaItems)
        resumed
    }

    override fun onSetMediaItems(
        mediaSession: MediaSession,
        controller: MediaSession.ControllerInfo,
        mediaItems: MutableList<MediaItem>,
        startIndex: Int,
        startPositionMs: Long
    ): ListenableFuture<MediaSession.MediaItemsWithStartPosition> = serviceScope.future {
        searchAndVoiceHandler.parseVoiceRequest(mediaItems)?.let { voiceRequest ->
            return@future searchAndVoiceHandler.resolveVoicePlayback(voiceRequest, player)
        }

        if (mediaItems.size == 1) {
            val clickedItem = mediaItems[0]
            val clickedId = clickedItem.mediaId
            val isExternalController = controller.packageName != context.packageName

            // Guard against redundant resume / re-selection of the already active & prepared track
            // (e.g. Android Auto Recent card click or controller reconnect) which would otherwise
            // force ExoPlayer to tear down and re-prepare the active MediaSource.
            if (isRedundantActiveTrackSelection(clickedItem, clickedId, startPositionMs)) {
                Log.d(TAG, "onSetMediaItems: brano $clickedId già attivo (state=${player.playbackState}); evito re-prepare")
                if (!player.playWhenReady) {
                    player.play()
                }
                throw CancellationException("Track $clickedId already active; skipping redundant setMediaItems")
            }

            resolveSingleMediaItemSelection(
                clickedItem = clickedItem,
                isExternalController = isExternalController,
                startPositionMs = startPositionMs
            )?.let { return@future it }
        }

        val firstIsPlaylist = TrackMediaItemMapper.isPlaylistContext(mediaItems.firstOrNull())
        queueResolutionManager.ensureValidRepeatModeForContext(player, firstIsPlaylist)
        autoplayController.updateContextForQueue(mediaItems)

        val resolvedItems = coroutineScope {
            mediaItems.map { item ->
                async { queueResolutionManager.resolveMediaItemFast(item) }
            }.awaitAll()
        }
        val safeIndex = if (startIndex == C.INDEX_UNSET) 0 else startIndex.coerceIn(0, (resolvedItems.size - 1).coerceAtLeast(0))
        val safePos = if (startPositionMs == C.TIME_UNSET) 0L else startPositionMs.coerceAtLeast(0L)
        MediaSession.MediaItemsWithStartPosition(resolvedItems, safeIndex, safePos)
    }

    override fun onAddMediaItems(
        mediaSession: MediaSession,
        controller: MediaSession.ControllerInfo,
        mediaItems: MutableList<MediaItem>
    ): ListenableFuture<MutableList<MediaItem>> = serviceScope.future {
        searchAndVoiceHandler.parseVoiceRequest(mediaItems)?.let { voiceRequest ->
            return@future searchAndVoiceHandler.resolveVoicePlayback(voiceRequest, player)
                .mediaItems
                .toMutableList()
        }

        coroutineScope {
            mediaItems.map { item ->
                async { queueResolutionManager.resolveMediaItemFast(item) }
            }.awaitAll().toMutableList()
        }
    }

    private fun isRedundantActiveTrackSelection(
        clickedItem: MediaItem,
        clickedId: String,
        startPositionMs: Long
    ): Boolean {
        if (clickedId.isBlank()) return false
        if (clickedId.startsWith(AndroidAutoBrowseTree.PREFIX_ARTIST) ||
            clickedId.startsWith(AndroidAutoBrowseTree.PREFIX_ACTION_SHUFFLE)
        ) {
            return false
        }
        if (player.playbackState == Player.STATE_IDLE || player.mediaItemCount == 0) {
            return false
        }
        if (player.currentMediaItem?.mediaId != clickedId) {
            return false
        }
        // If user explicitly picked from a freshly browsed different playlist/album, allow switching queues
        val contextTracks = queueResolutionManager.lastBrowsedTracks
        if (contextTracks.size > 1 && contextTracks.any { it.id == clickedId }) {
            val currentIds = (0 until player.mediaItemCount).map { player.getMediaItemAt(it).mediaId }
            val browsedIds = contextTracks.map { it.id }
            if (currentIds != browsedIds) {
                return false
            }
        }
        // If explicitly from a search result, only treat as redundant if not requesting a fresh radio
        if (TrackMediaItemMapper.isSearchResult(clickedItem)) {
            return false
        }
        return startPositionMs == C.TIME_UNSET ||
            startPositionMs == 0L ||
            abs(startPositionMs - player.currentPosition) < 1_500L
    }

    private suspend fun resolveSingleMediaItemSelection(
        clickedItem: MediaItem,
        isExternalController: Boolean,
        startPositionMs: Long
    ): MediaSession.MediaItemsWithStartPosition? {
        val clickedId = clickedItem.mediaId

        // 1. Direct artist playback (shuffled discography)
        if (clickedId.startsWith(AndroidAutoBrowseTree.PREFIX_ARTIST)) {
            val artId = clickedId.removePrefix(AndroidAutoBrowseTree.PREFIX_ARTIST)
            val nameHint = queueResolutionManager.artistNameHints[artId] ?: artId
            val discography = withContext(Dispatchers.IO) {
                musicRepository.fetchArtistDiscography(artId, nameHint).ifEmpty {
                    musicRepository.fetchArtistDetail(artId, nameHint).popularTracks
                }
            }
            if (discography.isNotEmpty()) {
                autoplayController.setArtistContext(nameHint, artId)
                player.shuffleModeEnabled = true
                val shuffled = discography.shuffled()
                val fullQueue = itemFactory.toMediaItemsFast(
                    tracks = shuffled,
                    limit = 100,
                    artistContextName = nameHint,
                    artistContextId = artId,
                    isPlaylistContext = true
                )
                return MediaSession.MediaItemsWithStartPosition(fullQueue, 0, 0L)
            }
        }

        // 2. Shuffle action inside a browsed container
        if (clickedId.startsWith(AndroidAutoBrowseTree.PREFIX_ACTION_SHUFFLE)) {
            val containerKey = clickedId.removePrefix(AndroidAutoBrowseTree.PREFIX_ACTION_SHUFFLE)
            val isArtist = containerKey.startsWith(AndroidAutoBrowseTree.PREFIX_ARTIST)
            val artId = if (isArtist) containerKey.removePrefix(AndroidAutoBrowseTree.PREFIX_ARTIST) else null
            val nameHint = artId?.let { queueResolutionManager.artistNameHints[it] ?: it }
            val isPlaylist = queueResolutionManager.containerIsPlaylistMap[containerKey]
                ?: !containerKey.startsWith(AndroidAutoBrowseTree.PREFIX_MOOD)
            val tracks = (queueResolutionManager.containerTracksCache[containerKey]
                ?: queueResolutionManager.lastBrowsedTracks).shuffled()

            if (tracks.isNotEmpty()) {
                if (isArtist && nameHint != null) {
                    autoplayController.setArtistContext(nameHint, artId)
                } else {
                    autoplayController.clearArtistContext()
                }
                queueResolutionManager.ensureValidRepeatModeForContext(player, isPlaylist)
                player.shuffleModeEnabled = true
                val fullQueue = itemFactory.toMediaItemsFast(
                    tracks = tracks,
                    limit = 100,
                    artistContextName = nameHint,
                    artistContextId = artId,
                    isPlaylistContext = isPlaylist
                )
                return MediaSession.MediaItemsWithStartPosition(fullQueue, 0, 0L)
            }
        }

        // 3. Playback from Search (Mobile or Android Auto) -> build related radio queue
        val isFromSearch = TrackMediaItemMapper.isSearchResult(clickedItem) ||
            (clickedItem.localConfiguration == null && clickedId in queueResolutionManager.lastSearchTrackIds)
        if (isFromSearch) {
            autoplayController.clearArtistContext()
            queueResolutionManager.ensureValidRepeatModeForContext(player, isPlaylistContext = false)
            val seedTrack = queueResolutionManager.resolveTrackMetadata(clickedItem)
            val relatedQueue = queueResolutionManager.buildRelatedQueueMediaItems(seedTrack)
            return MediaSession.MediaItemsWithStartPosition(relatedQueue, 0, 0L)
        }

        // 4. Browsed item on Android Auto (playlist, album, mix, liked, downloads, trending, or Home song)
        if (isExternalController || clickedItem.localConfiguration == null) {
            val contextTracks = queueResolutionManager.lastBrowsedTracks
            val contextIndex = contextTracks.indexOfFirst { it.id == clickedId }
            if (contextIndex >= 0 && contextTracks.size > 1) {
                val isPlaylist = queueResolutionManager.lastBrowsedIsPlaylistContext
                val artName = queueResolutionManager.lastBrowsedArtistName
                val artId = queueResolutionManager.lastBrowsedArtistId
                if (!artName.isNullOrBlank()) {
                    autoplayController.setArtistContext(artName, artId)
                } else {
                    autoplayController.clearArtistContext()
                }
                queueResolutionManager.ensureValidRepeatModeForContext(player, isPlaylist)
                val fullQueue = itemFactory.toMediaItemsFast(
                    tracks = contextTracks,
                    artistContextName = artName,
                    artistContextId = artId,
                    isPlaylistContext = isPlaylist
                )
                val safePos = if (startPositionMs == C.TIME_UNSET) 0L else startPositionMs.coerceAtLeast(0L)
                return MediaSession.MediaItemsWithStartPosition(fullQueue, contextIndex, safePos)
            }

            // Recent card click: resume existing/saved queue if matching the active track
            if (isExternalController) {
                if (player.mediaItemCount > 0 && player.currentMediaItem?.mediaId == clickedId) {
                    if (player.playbackState != Player.STATE_IDLE) {
                        if (!player.playWhenReady) {
                            player.play()
                        }
                        throw CancellationException("Track $clickedId already active; avoiding re-prepare")
                    }
                    val currentItems = (0 until player.mediaItemCount).map { player.getMediaItemAt(it) }
                    return MediaSession.MediaItemsWithStartPosition(
                        currentItems,
                        player.currentMediaItemIndex.coerceIn(0, currentItems.lastIndex),
                        player.currentPosition.coerceAtLeast(0L)
                    )
                }
                if (player.mediaItemCount == 0) {
                    val resumed = queueResolutionManager.loadResumptionQueue()
                    val matchedIdx = resumed.mediaItems.indexOfFirst { it.mediaId == clickedId }
                    if (matchedIdx >= 0 && resumed.mediaItems.size > 1) {
                        val isPlaylist = TrackMediaItemMapper.isPlaylistContext(resumed.mediaItems[matchedIdx])
                        queueResolutionManager.ensureValidRepeatModeForContext(player, isPlaylist)
                        autoplayController.updateContextForQueue(resumed.mediaItems)
                        val resumePos = if (matchedIdx == resumed.startIndex) resumed.startPositionMs else 0L
                        return MediaSession.MediaItemsWithStartPosition(resumed.mediaItems, matchedIdx, resumePos)
                    }
                }

                // Standalone song from AA Home -> build related queue
                autoplayController.clearArtistContext()
                queueResolutionManager.ensureValidRepeatModeForContext(player, isPlaylistContext = false)
                val seedTrack = queueResolutionManager.resolveTrackMetadata(clickedItem)
                val relatedQueue = queueResolutionManager.buildRelatedQueueMediaItems(seedTrack)
                return MediaSession.MediaItemsWithStartPosition(relatedQueue, 0, 0L)
            }
        }

        return null
    }

    companion object {
        private const val TAG = "GMusicAudio"
    }
}
