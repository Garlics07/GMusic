package com.gmusic.app.data.repository

import android.util.Log
import com.gmusic.app.data.innertube.InnerTubeClient
import com.gmusic.app.data.stream.NewPipeOkHttpDownloader
import com.gmusic.app.domain.model.Track
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withContext
import org.schabi.newpipe.extractor.ServiceList
import org.schabi.newpipe.extractor.stream.StreamInfoItem

@Singleton
class SearchRepository @Inject constructor(
    private val innerTubeClient: InnerTubeClient,
    private val newPipeDownloader: NewPipeOkHttpDownloader,
    private val libraryRepository: LibraryRepository
) {
    suspend fun getSearchSuggestions(input: String): List<String> = withContext(Dispatchers.IO) {
        val itSuggestions = innerTubeClient.getSearchSuggestions(input)
        if (itSuggestions.isNotEmpty()) return@withContext itSuggestions
        try {
            newPipeDownloader.ensureInitialized()
            ServiceList.YouTube.suggestionExtractor.suggestionList(input).take(8)
        } catch (_: Exception) {
            emptyList()
        }
    }

    /**
     * Cerca esclusivamente brani musicali da YouTube Music (idratando i flag locali isLiked/isDownloaded).
     */
    suspend fun searchSongs(query: String): List<Track> = withContext(Dispatchers.IO) {
        val clean = query.trim()
        if (clean.isEmpty()) return@withContext emptyList()

        try {
            val ytMusicSongs = innerTubeClient.searchSongs(clean)
            if (ytMusicSongs.isNotEmpty()) {
                return@withContext libraryRepository.hydrateTrackFlags(ytMusicSongs)
            }
        } catch (e: Exception) {
            Log.w(TAG, "InnerTube searchSongs fallback per '$clean': ${e.message}")
        }

        try {
            newPipeDownloader.ensureInitialized()
            val extractor = ServiceList.YouTube.getSearchExtractor(
                clean,
                listOf(YoutubeMusicSearchFilter.MUSIC_SONGS),
                ""
            )
            extractor.fetchPage()
            val mapped = extractor.initialPage.items
                .filterIsInstance<StreamInfoItem>()
                .mapNotNull { mapStreamInfoItemToTrack(it) }
            libraryRepository.hydrateTrackFlags(mapped)
        } catch (e: Exception) {
            Log.e(TAG, "Ricerca brani YouTube Music fallita per '$clean'", e)
            emptyList()
        }
    }

    suspend fun searchAllCategories(query: String, filter: String = "all"): SearchFullResult =
        withContext(Dispatchers.IO) {
            val clean = query.trim()
            if (clean.isEmpty()) return@withContext SearchFullResult()

            coroutineScope {
                val songsDeferred = async {
                    if (filter == "all" || filter == "songs") searchSongs(clean) else emptyList()
                }
                val artistsDeferred = async {
                    if (filter == "all" || filter == "artists") innerTubeClient.searchArtists(clean) else emptyList()
                }
                val albumsDeferred = async {
                    if (filter == "all" || filter == "albums") innerTubeClient.searchAlbums(clean) else emptyList()
                }
                val playlistsDeferred = async {
                    if (filter == "all" || filter == "playlists") innerTubeClient.searchPlaylists(clean) else emptyList()
                }

                SearchFullResult(
                    songs = songsDeferred.await(),
                    artists = artistsDeferred.await(),
                    albums = albumsDeferred.await(),
                    playlists = playlistsDeferred.await()
                )
            }
        }

    fun mapStreamInfoItemToTrack(item: StreamInfoItem): Track? {
        val videoId = extractVideoId(item.url) ?: return null
        val title = item.name ?: return null
        val lowerTitle = title.lowercase()
        if (lowerTitle.contains("official video") ||
            lowerTitle.contains("official music video") ||
            lowerTitle.contains("video ufficiale")
        ) {
            return null
        }
        val cleanArtist = (item.uploaderName ?: "Artista").removeSuffix(" - Topic").trim()
        if (InnerTubeClient.isAudiobookOrPodcast(title) || InnerTubeClient.isAudiobookOrPodcast(cleanArtist)) {
            return null
        }
        val thumb = item.thumbnails.maxByOrNull { it.width }?.url
            ?: "https://i.ytimg.com/vi/$videoId/hqdefault.jpg"
        return Track(
            id = videoId,
            title = title,
            artistName = cleanArtist,
            artistId = extractChannelId(item.uploaderUrl),
            thumbnailUrl = thumb,
            durationSeconds = item.duration.coerceAtLeast(0L)
        )
    }

    private fun extractVideoId(url: String?): String? {
        if (url.isNullOrBlank()) return null
        Regex("[?&]v=([a-zA-Z0-9_-]{11})").find(url)?.groupValues?.getOrNull(1)?.let { return it }
        Regex("youtu\\.be/([a-zA-Z0-9_-]{11})").find(url)?.groupValues?.getOrNull(1)?.let { return it }
        return null
    }

    private fun extractChannelId(url: String?): String? {
        if (url.isNullOrBlank()) return null
        return Regex("channel/(UC[a-zA-Z0-9_-]+)").find(url)?.groupValues?.getOrNull(1)
    }

    private object YoutubeMusicSearchFilter {
        const val MUSIC_SONGS = "music_songs"
    }

    companion object {
        private const val TAG = "GMusicAudio"
    }
}
