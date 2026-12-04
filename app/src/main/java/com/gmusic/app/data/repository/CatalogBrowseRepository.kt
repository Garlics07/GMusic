package com.gmusic.app.data.repository

import android.util.Log
import android.util.LruCache
import com.gmusic.app.data.innertube.InnerTubeClient
import com.gmusic.app.data.stream.NewPipeOkHttpDownloader
import com.gmusic.app.domain.model.AlbumDetail
import com.gmusic.app.domain.model.AlbumSummary
import com.gmusic.app.domain.model.ArtistDetail
import com.gmusic.app.domain.model.MoodGenreChip
import com.gmusic.app.domain.model.Track
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withContext
import org.schabi.newpipe.extractor.ServiceList
import org.schabi.newpipe.extractor.playlist.PlaylistInfo
import org.schabi.newpipe.extractor.stream.StreamInfoItem

@Singleton
class CatalogBrowseRepository @Inject constructor(
    private val innerTubeClient: InnerTubeClient,
    private val newPipeDownloader: NewPipeOkHttpDownloader,
    private val searchRepository: SearchRepository,
    private val libraryRepository: LibraryRepository
) {
    private data class TimedCache<T>(
        val data: T,
        val timestampMs: Long
    )

    private val artistDiscographyCache = LruCache<String, TimedCache<List<Track>>>(MAX_DISCOGRAPHY_CACHE_ENTRIES)

    @Volatile
    private var trendingCache: TimedCache<List<Track>>? = null

    @Volatile
    private var exploreNewReleasesCache: TimedCache<List<AlbumSummary>>? = null

    suspend fun fetchTrendingTracks(): List<Track> = withContext(Dispatchers.IO) {
        val now = System.currentTimeMillis()
        trendingCache?.takeIf { (now - it.timestampMs) < BROWSE_CACHE_TTL_MS && it.data.isNotEmpty() }?.let { cached ->
            return@withContext libraryRepository.hydrateTrackFlags(cached.data)
        }

        val raw = try {
            val trending = innerTubeClient.fetchTrendingTracks()
            if (trending.isNotEmpty()) trending else searchRepository.searchSongs("Tendenze Italia")
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            searchRepository.searchSongs("Tendenze Italia")
        }

        if (raw.isNotEmpty()) {
            trendingCache = TimedCache(raw, System.currentTimeMillis())
        }
        libraryRepository.hydrateTrackFlags(raw)
    }

    private suspend fun fetchExploreNewReleasesCached(): List<AlbumSummary> {
        val now = System.currentTimeMillis()
        exploreNewReleasesCache?.takeIf {
            (now - it.timestampMs) < BROWSE_CACHE_TTL_MS && it.data.isNotEmpty()
        }?.let { return it.data }

        val albums = try {
            innerTubeClient.fetchExploreNewReleases().ifEmpty {
                innerTubeClient.searchAlbums("Nuove uscite Italia")
            }
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            emptyList()
        }
        if (albums.isNotEmpty()) {
            exploreNewReleasesCache = TimedCache(albums, System.currentTimeMillis())
        }
        return albums
    }

    suspend fun loadExploreItalyData(): Triple<List<Track>, List<AlbumSummary>, List<MoodGenreChip>> =
        withContext(Dispatchers.IO) {
            val (trendingTracks, newReleases) = coroutineScope {
                val trendingDef = async { fetchTrendingTracks().take(30) }
                val albumsDef = async { fetchExploreNewReleasesCached().take(20) }
                trendingDef.await() to albumsDef.await()
            }
            Triple(trendingTracks, newReleases, DEFAULT_MOODS)
        }

    suspend fun fetchAlbumOrPlaylistDetail(id: String, fallbackTitle: String = "Album"): AlbumDetail =
        withContext(Dispatchers.IO) {
            val browseDetail = innerTubeClient.fetchAlbumOrPlaylistBrowse(id, fallbackTitle)
            if (browseDetail != null && browseDetail.tracks.isNotEmpty()) {
                return@withContext browseDetail.copy(
                    tracks = libraryRepository.hydrateTrackFlags(browseDetail.tracks)
                )
            }

            val cleanPlId = id.removePrefix("VL")
            if (!cleanPlId.startsWith("RD")) {
                try {
                    newPipeDownloader.ensureInitialized()
                    val url = if (id.startsWith("http")) id else "https://www.youtube.com/playlist?list=$cleanPlId"
                    val info = PlaylistInfo.getInfo(ServiceList.YouTube, url)
                    val tracks = info.relatedItems
                        .filterIsInstance<StreamInfoItem>()
                        .mapNotNull { searchRepository.mapStreamInfoItemToTrack(it) }
                    if (tracks.isNotEmpty()) {
                        val hydrated = libraryRepository.hydrateTrackFlags(tracks)
                        val thumb = info.thumbnails.maxByOrNull { it.width }?.url
                            ?: hydrated.firstOrNull()?.thumbnailUrl
                            ?: ""
                        return@withContext AlbumDetail(
                            id = id,
                            title = info.name ?: fallbackTitle,
                            artistName = info.uploaderName ?: hydrated.firstOrNull()?.artistName ?: "Artista",
                            thumbnailUrl = thumb,
                            tracks = hydrated
                        )
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Exception) {
                }
            }

            val tracks = searchRepository.searchSongs(fallbackTitle)
            AlbumDetail(
                id = id,
                title = fallbackTitle,
                artistName = tracks.firstOrNull()?.artistName ?: "Artista",
                thumbnailUrl = tracks.firstOrNull()?.thumbnailUrl ?: "",
                tracks = tracks
            )
        }

    suspend fun fetchArtistDetail(artistId: String, artistNameHint: String = "Artista"): ArtistDetail =
        withContext(Dispatchers.IO) {
            val browseArtist = innerTubeClient.fetchArtistBrowse(artistId, artistNameHint)
            if (browseArtist != null && (browseArtist.popularTracks.isNotEmpty() || browseArtist.albums.isNotEmpty())) {
                val (popTracks, albums) = coroutineScope {
                    val tracksDef = async {
                        if (browseArtist.popularTracks.isNotEmpty()) {
                            libraryRepository.hydrateTrackFlags(browseArtist.popularTracks)
                        } else {
                            searchRepository.searchSongs(browseArtist.name).take(12)
                        }
                    }
                    val albumsDef = async {
                        browseArtist.albums.ifEmpty {
                            innerTubeClient.searchAlbums(browseArtist.name).take(8)
                        }
                    }
                    tracksDef.await() to albumsDef.await()
                }
                val hydratedDiscography = libraryRepository.hydrateTrackFlags(
                    (browseArtist.discography + popTracks).distinctBy { it.id }
                )
                return@withContext browseArtist.copy(
                    popularTracks = popTracks,
                    albums = albums,
                    discography = hydratedDiscography
                )
            }

            coroutineScope {
                val tracksDef = async { searchRepository.searchSongs(artistNameHint).take(12) }
                val albumsDef = async { innerTubeClient.searchAlbums(artistNameHint).take(8) }
                val similarDef = async {
                    innerTubeClient.searchArtists(artistNameHint)
                        .filter { !it.name.equals(artistNameHint, ignoreCase = true) }
                        .take(6)
                }

                val popularTracks = tracksDef.await()
                val avatarUrl = popularTracks.firstOrNull()?.hdArtworkUrl ?: ""
                val albums = albumsDef.await()
                val singles = popularTracks.take(6).map {
                    AlbumSummary(
                        id = it.albumId ?: it.id,
                        title = it.title,
                        artistName = it.artistName,
                        thumbnailUrl = it.thumbnailUrl
                    )
                }

                ArtistDetail(
                    id = artistId,
                    name = artistNameHint,
                    description = null,
                    thumbnailUrl = avatarUrl,
                    popularTracks = popularTracks,
                    albums = albums,
                    singles = singles,
                    similarArtists = similarDef.await(),
                    discography = popularTracks
                )
            }
        }

    suspend fun fetchArtistDiscography(artistId: String, artistNameHint: String = "Artista"): List<Track> =
        withContext(Dispatchers.IO) {
            val cacheKey = if (artistId.isNotBlank()) artistId else artistNameHint.trim().lowercase()
            val now = System.currentTimeMillis()
            artistDiscographyCache.get(cacheKey)?.let { cached ->
                if ((now - cached.timestampMs) < DISCOGRAPHY_CACHE_TTL_MS && cached.data.isNotEmpty()) {
                    return@withContext libraryRepository.hydrateTrackFlags(cached.data)
                }
            }

            val artistDetail = fetchArtistDetail(artistId, artistNameHint)
            val resolvedName = artistDetail.name.ifBlank { artistNameHint }.trim()
            val allTracks = mutableListOf<Track>()
            allTracks.addAll(artistDetail.discography)
            allTracks.addAll(artistDetail.popularTracks)

            val albumsToScan = (artistDetail.albums + artistDetail.singles).distinctBy { it.id }.take(6)
            coroutineScope {
                val searchDef = async {
                    try {
                        searchRepository.searchSongs(resolvedName).filter { track ->
                            isTrackByArtist(track, resolvedName, artistId)
                        }
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        Log.w(TAG, "Errore ricerca brani discografia per $resolvedName: ${e.message}")
                        emptyList()
                    }
                }
                val albumScanDefs = albumsToScan.map { alb ->
                    async {
                        try {
                            val albumData = fetchAlbumOrPlaylistDetail(alb.id, alb.title)
                            albumData.tracks.filter { track ->
                                isTrackByArtist(track, resolvedName, artistId) ||
                                    albumData.artistName.contains(resolvedName, ignoreCase = true)
                            }
                        } catch (e: CancellationException) {
                            throw e
                        } catch (e: Exception) {
                            Log.w(TAG, "Errore scansione tracce album ${alb.title}: ${e.message}")
                            emptyList()
                        }
                    }
                }

                allTracks.addAll(searchDef.await())
                albumScanDefs.awaitAll().forEach { allTracks.addAll(it) }
            }

            val filtered = allTracks.filter { track ->
                isTrackByArtist(track, resolvedName, artistId)
            }

            val finalDiscography = (if (filtered.isNotEmpty()) filtered else allTracks)
                .distinctBy { it.id }
                .distinctBy { it.title.trim().lowercase() }
                .ifEmpty { artistDetail.popularTracks }

            val hydrated = libraryRepository.hydrateTrackFlags(finalDiscography)
            if (hydrated.isNotEmpty()) {
                val entry = TimedCache(hydrated, System.currentTimeMillis())
                artistDiscographyCache.put(cacheKey, entry)
                if (artistId.isNotBlank()) {
                    artistDiscographyCache.put(resolvedName.lowercase(), entry)
                }
            }
            hydrated
        }

    suspend fun fetchArtistAutoplayAddition(
        artistId: String,
        artistName: String,
        existingQueueIds: Set<String>
    ): List<Track> = withContext(Dispatchers.IO) {
        val discography = fetchArtistDiscography(artistId, artistName)
        if (discography.isEmpty()) return@withContext emptyList()

        val unqueued = discography.filter { it.id !in existingQueueIds }
        if (unqueued.isNotEmpty()) {
            return@withContext unqueued.shuffled().take(10)
        }
        discography.shuffled().take(10)
    }

    private fun isTrackByArtist(track: Track, targetArtistName: String, targetArtistId: String?): Boolean {
        if (!targetArtistId.isNullOrBlank() && track.artistId == targetArtistId) return true
        val cleanTarget = targetArtistName.trim().lowercase()
        val cleanTrackArtist = track.artistName.trim().lowercase()
        if (cleanTrackArtist == cleanTarget) return true
        if (cleanTrackArtist.startsWith("$cleanTarget ") ||
            cleanTrackArtist.startsWith("$cleanTarget,") ||
            cleanTrackArtist.startsWith("$cleanTarget &") ||
            cleanTrackArtist.startsWith("$cleanTarget feat") ||
            cleanTrackArtist.startsWith("$cleanTarget with")
        ) return true
        if (cleanTarget.contains(cleanTrackArtist) || cleanTrackArtist.contains(cleanTarget)) return true
        return false
    }

    companion object {
        private const val TAG = "GMusicAudio"
        private const val BROWSE_CACHE_TTL_MS = 5L * 60L * 1000L
        private const val DISCOGRAPHY_CACHE_TTL_MS = 30L * 60L * 1000L
        private const val MAX_DISCOGRAPHY_CACHE_ENTRIES = 50

        private val DEFAULT_MOODS = listOf(
            MoodGenreChip("Pop Italia", "Pop Italiano", 0xFFE91E63),
            MoodGenreChip("Rock", "Rock Italiano", 0xFFFF5722),
            MoodGenreChip("Hip-Hop", "Hip Hop Rap Italiano", 0xFF9C27B0),
            MoodGenreChip("Indie", "Indie Italia", 0xFF00BCD4),
            MoodGenreChip("Elettronica", "Musica Elettronica Dance", 0xFF009688),
            MoodGenreChip("Jazz", "Jazz Italiano", 0xFF3F51B5),
            MoodGenreChip("R&B", "R&B Soul", 0xFFFF9800),
            MoodGenreChip("Relax", "Musica Relax Chill", 0xFF4CAF50)
        )
    }
}
