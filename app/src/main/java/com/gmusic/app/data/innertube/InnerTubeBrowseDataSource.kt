package com.gmusic.app.data.innertube

import com.gmusic.app.domain.model.AlbumDetail
import com.gmusic.app.domain.model.AlbumSummary
import com.gmusic.app.domain.model.ArtistDetail
import com.gmusic.app.domain.model.HomeShelfItem
import com.gmusic.app.domain.model.Track
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject

data class HomeFeedData(
    val tracks: List<Track> = emptyList(),
    val mixes: List<HomeShelfItem> = emptyList()
)

@Singleton
class InnerTubeBrowseDataSource @Inject constructor(
    private val httpClient: InnerTubeHttpClient,
    private val searchDataSource: InnerTubeSearchDataSource
) {
    private data class CachedHomeFeed(
        val isLoggedIn: Boolean,
        val timestampMs: Long,
        val data: HomeFeedData
    )

    private val homeFeedMutex = Mutex()
    @Volatile
    private var cachedHomeFeed: CachedHomeFeed? = null

    suspend fun fetchTrackMetadata(videoId: String): Track? = withContext(Dispatchers.IO) {
        val nextPayload = httpClient.buildWebRemixPayload {
            put("videoId", videoId)
            put("isAudioOnly", true)
            put("enablePersistentPlaylistPanel", true)
        }
        httpClient.executeWebRemixPost("next", nextPayload)?.let { root ->
            val panelTracks = mutableListOf<Track>()
            InnerTubeTrackParsers.collectPlaylistPanelVideoRenderers(root, panelTracks)
            panelTracks.firstOrNull { it.id == videoId }?.let { return@withContext it }
            panelTracks.firstOrNull()?.let { return@withContext it }
        }

        val playerPayload = httpClient.buildWebRemixPayload {
            put("videoId", videoId)
        }
        httpClient.executeWebRemixPost("player", playerPayload)?.let { root ->
            val details = root["videoDetails"]?.jsonObject ?: return@let
            val title = details["title"]?.jsonPrimitive?.contentOrNull ?: return@let
            val author = (details["author"]?.jsonPrimitive?.contentOrNull ?: "Artista")
                .removeSuffix(" - Topic")
                .trim()
            val channelId = details["channelId"]?.jsonPrimitive?.contentOrNull
            val duration = details["lengthSeconds"]?.jsonPrimitive?.contentOrNull?.toLongOrNull() ?: 0L
            val thumb = details["thumbnail"]?.jsonObject?.get("thumbnails")?.jsonArray
                ?.lastOrNull()?.jsonObject?.get("url")?.jsonPrimitive?.contentOrNull
                ?: "https://i.ytimg.com/vi/$videoId/hqdefault.jpg"
            return@withContext Track(
                id = videoId,
                title = title,
                artistName = author,
                artistId = channelId,
                thumbnailUrl = thumb,
                durationSeconds = duration
            )
        }
        null
    }

    /**
     * Recupera il dettaglio di Album, Playlist o Mix/Radio YouTube Music (`RD...` / `RDTMAK...` / `RDMM`).
     * - `RDCLAK...`: prova prima `browse` ("VL...") e ripiega su `youtubei/v1/next` se vuoto.
     * - `RD...` (inclusi `RDTMAK...`, `RDMM`, `RDAMPL...`, `RDAMVM...`): risolve direttamente tramite `youtubei/v1/next`.
     */
    suspend fun fetchAlbumOrPlaylistBrowse(id: String, fallbackTitle: String): AlbumDetail? =
        withContext(Dispatchers.IO) {
            val cleanId = id.removePrefix("VL")
            if (cleanId.startsWith("RDCLAK")) {
                val browsed = browseAlbumOrPlaylist(
                    originalId = id,
                    browseId = "VL$cleanId",
                    fallbackTitle = fallbackTitle,
                    isAlbum = false
                )
                if (browsed != null && browsed.tracks.isNotEmpty()) {
                    return@withContext browsed
                }
                return@withContext fetchMixViaNext(id, cleanId, fallbackTitle)
            }

            if (cleanId.startsWith("RD")) {
                return@withContext fetchMixViaNext(id, cleanId, fallbackTitle)
            }

            val isAlbum = id.startsWith("MPREb_") || id.startsWith("OLAK5uy_")
            val browseId = when {
                id.startsWith("MPREb_") -> id
                id.startsWith("OLAK5uy_") -> "VL$id"
                id.startsWith("VL") || id.startsWith("FE") -> id
                else -> "VL$id"
            }
            browseAlbumOrPlaylist(id, browseId, fallbackTitle, isAlbum)
        }

    private fun browseAlbumOrPlaylist(
        originalId: String,
        browseId: String,
        fallbackTitle: String,
        isAlbum: Boolean
    ): AlbumDetail? {
        val payload = httpClient.buildWebRemixPayload {
            put("browseId", browseId)
        }
        val root = httpClient.executeWebRemixPost(
            "browse",
            payload,
            requireAuth = !isAlbum && httpClient.isLoggedIn()
        ) ?: return null

        val tracks = mutableListOf<Track>()
        InnerTubeTrackParsers.collectMusicResponsiveListItems(root, tracks, onlyAudioSongs = true)
        if (tracks.isEmpty()) {
            InnerTubeTrackParsers.collectMusicResponsiveListItems(root, tracks, onlyAudioSongs = false)
        }
        if (tracks.isEmpty()) return null

        val headerTitle = InnerTubeBrowseParsers.findFirstHeaderTitle(root) ?: fallbackTitle
        val headerThumb = InnerTubeBrowseParsers.findFirstHeaderThumbnail(root)?.takeIf { it.isNotBlank() }
            ?: tracks.first().hdArtworkUrl
        val artist = tracks.firstOrNull()?.artistName ?: "YouTube Music"

        val cleanTracks = tracks.map { t ->
            val bestThumb = if (headerThumb.isNotBlank() && (isAlbum || !t.thumbnailUrl.contains("googleusercontent.com") || t.thumbnailUrl.contains("ytimg.com/vi/"))) {
                headerThumb
            } else if (t.thumbnailUrl.isBlank() || t.thumbnailUrl.contains("/vi//")) {
                headerThumb
            } else {
                t.thumbnailUrl
            }
            t.copy(
                thumbnailUrl = bestThumb,
                albumTitle = if (isAlbum) headerTitle else t.albumTitle ?: headerTitle,
                albumId = if (isAlbum) originalId else t.albumId ?: originalId
            )
        }

        return AlbumDetail(
            id = originalId,
            title = headerTitle,
            artistName = artist,
            thumbnailUrl = headerThumb,
            tracks = cleanTracks
        )
    }

    private fun fetchMixViaNext(
        originalId: String,
        playlistId: String,
        fallbackTitle: String
    ): AlbumDetail? {
        val seedVideoId = if (playlistId.startsWith("RDAMVM") && playlistId.length > 6) {
            playlistId.removePrefix("RDAMVM")
        } else {
            null
        }
        val payload = httpClient.buildWebRemixPayload {
            put("playlistId", playlistId)
            if (seedVideoId != null) put("videoId", seedVideoId)
            put("isAudioOnly", true)
            put("enablePersistentPlaylistPanel", true)
        }
        val root = httpClient.executeWebRemixPost("next", payload, requireAuth = httpClient.isLoggedIn())
            ?: return null

        val tracks = mutableListOf<Track>()
        InnerTubeTrackParsers.collectPlaylistPanelVideoRenderers(root, tracks)

        if (tracks.size < 15) {
            val continuation = InnerTubeBrowseParsers.findNextContinuationToken(root)
            if (continuation != null) {
                val contPayload = httpClient.buildWebRemixPayload {
                    put("playlistId", playlistId)
                    if (seedVideoId != null) put("videoId", seedVideoId)
                    put("continuation", continuation)
                    put("isAudioOnly", true)
                    put("enablePersistentPlaylistPanel", true)
                }
                httpClient.executeWebRemixPost("next", contPayload, requireAuth = httpClient.isLoggedIn())
                    ?.let { contRoot ->
                        InnerTubeTrackParsers.collectPlaylistPanelVideoRenderers(contRoot, tracks)
                    }
            }
        }

        val distinctTracks = tracks.distinctBy { it.id }
        if (distinctTracks.isEmpty()) return null

        val resolvedThumb = distinctTracks.first().hdArtworkUrl
        return AlbumDetail(
            id = originalId,
            title = fallbackTitle,
            artistName = "YouTube Music",
            thumbnailUrl = resolvedThumb,
            tracks = distinctTracks
        )
    }

    suspend fun fetchArtistBrowse(artistId: String, nameHint: String): ArtistDetail? =
        withContext(Dispatchers.IO) {
            if (!artistId.startsWith("UC")) return@withContext null
            val payload = httpClient.buildWebRemixPayload {
                put("browseId", artistId)
            }
            val root = httpClient.executeWebRemixPost("browse", payload, requireAuth = false)
                ?: return@withContext null
            val name = InnerTubeBrowseParsers.findFirstHeaderTitle(root) ?: nameHint
            val headerThumb = InnerTubeBrowseParsers.findFirstHeaderThumbnail(root) ?: ""
            val songs = mutableListOf<Track>()
            val albums = mutableListOf<AlbumSummary>()
            InnerTubeTrackParsers.collectMusicResponsiveListItems(root, songs, onlyAudioSongs = true)
            InnerTubeBrowseParsers.collectTwoRowItemAlbums(root, albums)

            val moreSongsEndpoint = InnerTubeBrowseParsers.findArtistMoreSongsBrowseEndpoint(root)
            if (moreSongsEndpoint != null) {
                val (moreBrowseId, moreParams) = moreSongsEndpoint
                val morePayload = httpClient.buildWebRemixPayload {
                    put("browseId", moreBrowseId)
                    if (!moreParams.isNullOrBlank()) {
                        put("params", moreParams)
                    }
                }
                httpClient.executeWebRemixPost("browse", morePayload, requireAuth = false)?.let { moreRoot ->
                    InnerTubeTrackParsers.collectMusicResponsiveListItems(moreRoot, songs, onlyAudioSongs = true)
                }
            }

            if (songs.isEmpty() && albums.isEmpty()) return@withContext null
            val distinctSongs = songs.distinctBy { it.id }
            ArtistDetail(
                id = artistId,
                name = name,
                thumbnailUrl = headerThumb.ifBlank { distinctSongs.firstOrNull()?.hdArtworkUrl ?: "" },
                popularTracks = distinctSongs.take(15),
                albums = albums.distinctBy { it.id }.take(15),
                discography = distinctSongs
            )
        }

    /**
     * Radio / Up Next Mix basato su un videoId con paginazione continuation su `youtubei/v1/next`.
     */
    suspend fun fetchRadioTracks(videoId: String, maxPages: Int = 2): List<Track> = withContext(Dispatchers.IO) {
        val tracks = mutableListOf<Track>()
        val payload = httpClient.buildWebRemixPayload {
            put("videoId", videoId)
            put("playlistId", "RDAMVM$videoId")
            put("isAudioOnly", true)
            put("enablePersistentPlaylistPanel", true)
        }
        var currentRoot = httpClient.executeWebRemixPost("next", payload) ?: return@withContext emptyList()
        InnerTubeTrackParsers.collectPlaylistPanelVideoRenderers(currentRoot, tracks)

        var page = 1
        while (page < maxPages && tracks.distinctBy { it.id }.size < 25) {
            val continuation = InnerTubeBrowseParsers.findNextContinuationToken(currentRoot) ?: break
            val contPayload = httpClient.buildWebRemixPayload {
                put("videoId", videoId)
                put("playlistId", "RDAMVM$videoId")
                put("continuation", continuation)
                put("isAudioOnly", true)
                put("enablePersistentPlaylistPanel", true)
            }
            val nextRoot = httpClient.executeWebRemixPost("next", contPayload) ?: break
            val beforeSize = tracks.size
            InnerTubeTrackParsers.collectPlaylistPanelVideoRenderers(nextRoot, tracks)
            if (tracks.size == beforeSize) break
            currentRoot = nextRoot
            page++
        }

        tracks.filter { it.id != videoId }.distinctBy { it.id }
    }

    /**
     * Chiamata unica a `FEmusic_home` che estrae sia i brani che i Mix reali,
     * con cache in memoria (TTL 5 min) per stato `isLoggedIn`.
     */
    suspend fun fetchHomeFeed(forceRefresh: Boolean = false): HomeFeedData = withContext(Dispatchers.IO) {
        val loggedIn = httpClient.isLoggedIn()
        val now = System.currentTimeMillis()
        if (!forceRefresh) {
            cachedHomeFeed?.let { cached ->
                if (cached.isLoggedIn == loggedIn && (now - cached.timestampMs) < HOME_FEED_TTL_MS) {
                    return@withContext cached.data
                }
            }
        }

        homeFeedMutex.withLock {
            val refreshedNow = System.currentTimeMillis()
            val refreshedLoggedIn = httpClient.isLoggedIn()
            if (!forceRefresh) {
                cachedHomeFeed?.let { cached ->
                    if (cached.isLoggedIn == refreshedLoggedIn && (refreshedNow - cached.timestampMs) < HOME_FEED_TTL_MS) {
                        return@withLock cached.data
                    }
                }
            }

            val payload = httpClient.buildWebRemixPayload {
                put("browseId", "FEmusic_home")
            }
            val root = httpClient.executeWebRemixPost("browse", payload)
                ?: return@withLock HomeFeedData()

            val tracks = mutableListOf<Track>()
            InnerTubeTrackParsers.collectMusicResponsiveListItems(root, tracks, onlyAudioSongs = true)
            InnerTubeTrackParsers.collectTwoRowItemTracks(root, tracks)

            val mixes = mutableListOf<HomeShelfItem>()
            InnerTubeBrowseParsers.collectMixShelfItems(root, mixes)

            val feed = HomeFeedData(
                tracks = tracks.distinctBy { it.id },
                mixes = mixes.distinctBy { it.id }.take(6)
            )
            if (feed.tracks.isNotEmpty() || feed.mixes.isNotEmpty()) {
                cachedHomeFeed = CachedHomeFeed(
                    isLoggedIn = refreshedLoggedIn,
                    timestampMs = System.currentTimeMillis(),
                    data = feed
                )
            }
            feed
        }
    }

    suspend fun fetchHomeTracks(): List<Track> = fetchHomeFeed().tracks

    suspend fun fetchYouTubeMusicMixes(): List<HomeShelfItem> = fetchHomeFeed().mixes

    /**
     * Recupera esclusivamente le nuove uscite album da `FEmusic_explore` senza eseguire chiamate alle classifiche.
     */
    suspend fun fetchExploreNewReleases(): List<AlbumSummary> = withContext(Dispatchers.IO) {
        val explorePayload = httpClient.buildWebRemixPayload {
            put("browseId", "FEmusic_explore")
        }
        val newAlbums = mutableListOf<AlbumSummary>()
        httpClient.executeWebRemixPost("browse", explorePayload, requireAuth = false)?.let { root ->
            InnerTubeBrowseParsers.collectTwoRowItemAlbums(root, newAlbums)
        }
        newAlbums.distinctBy { it.id }
    }

    suspend fun fetchItalyExploreData(): Pair<List<Track>, List<AlbumSummary>> = withContext(Dispatchers.IO) {
        val chartsTracks = mutableListOf<Track>()
        val newAlbums = mutableListOf<AlbumSummary>()

        try {
            val officialCharts = fetchAlbumOrPlaylistBrowse("PL4fGSI46T5U59Zc18v5o_5u8mB4v_7t9l", "Top 100 Italia")
            if (officialCharts != null && officialCharts.tracks.isNotEmpty()) {
                chartsTracks.addAll(officialCharts.tracks)
            }
        } catch (_: Exception) {}

        if (chartsTracks.isEmpty()) {
            try {
                val officialHits = fetchAlbumOrPlaylistBrowse("RDCLAK5uy_kfd5De34w92NG56O3MaCdBmQg76Yg6yA4", "Top Hits Italia")
                if (officialHits != null && officialHits.tracks.isNotEmpty()) {
                    chartsTracks.addAll(officialHits.tracks)
                }
            } catch (_: Exception) {}
        }

        if (chartsTracks.isEmpty()) {
            val chartsPayload = httpClient.buildWebRemixPayload {
                put("browseId", "FEmusic_charts")
                putJsonObject("formData") {
                    put("selectedValues", JsonArray(listOf(JsonPrimitive("IT"))))
                }
            }
            httpClient.executeWebRemixPost("browse", chartsPayload, requireAuth = false)?.let { root ->
                InnerTubeTrackParsers.collectMusicResponsiveListItems(root, chartsTracks, onlyAudioSongs = true)
                InnerTubeTrackParsers.collectTwoRowItemTracks(root, chartsTracks)
            }
        }

        val explorePayload = httpClient.buildWebRemixPayload {
            put("browseId", "FEmusic_explore")
        }
        httpClient.executeWebRemixPost("browse", explorePayload, requireAuth = false)?.let { root ->
            InnerTubeTrackParsers.collectMusicResponsiveListItems(root, chartsTracks, onlyAudioSongs = true)
            InnerTubeBrowseParsers.collectTwoRowItemAlbums(root, newAlbums)
        }

        chartsTracks.distinctBy { it.id } to newAlbums.distinctBy { it.id }
    }

    suspend fun fetchTrendingTracks(): List<Track> = withContext(Dispatchers.IO) {
        val trending = mutableListOf<Track>()
        try {
            val officialCharts = fetchAlbumOrPlaylistBrowse("PL4fGSI46T5U59Zc18v5o_5u8mB4v_7t9l", "Tendenze Italia")
            if (officialCharts != null && officialCharts.tracks.isNotEmpty()) {
                trending.addAll(officialCharts.tracks)
            }
        } catch (_: Exception) {}

        if (trending.isEmpty()) {
            try {
                val officialHits = fetchAlbumOrPlaylistBrowse("RDCLAK5uy_kfd5De34w92NG56O3MaCdBmQg76Yg6yA4", "Top Hits Italia")
                if (officialHits != null && officialHits.tracks.isNotEmpty()) {
                    trending.addAll(officialHits.tracks)
                }
            } catch (_: Exception) {}
        }

        if (trending.isEmpty()) {
            val chartsPayload = httpClient.buildWebRemixPayload {
                put("browseId", "FEmusic_charts")
                putJsonObject("formData") {
                    put("selectedValues", JsonArray(listOf(JsonPrimitive("IT"))))
                }
            }
            httpClient.executeWebRemixPost("browse", chartsPayload, requireAuth = false)?.let { root ->
                InnerTubeTrackParsers.collectMusicResponsiveListItems(root, trending, onlyAudioSongs = true)
                InnerTubeTrackParsers.collectTwoRowItemTracks(root, trending)
            }
        }

        if (trending.isEmpty()) {
            trending.addAll(searchDataSource.searchSongs("Tendenze Italia").take(25))
        }

        trending.distinctBy { it.id }
    }

    companion object {
        private const val HOME_FEED_TTL_MS = 5L * 60L * 1000L
    }
}
