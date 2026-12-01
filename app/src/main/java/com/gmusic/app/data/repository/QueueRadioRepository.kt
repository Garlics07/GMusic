package com.gmusic.app.data.repository

import com.gmusic.app.data.innertube.InnerTubeClient
import com.gmusic.app.data.local.GMusicDao
import com.gmusic.app.domain.model.Track
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withContext

@Singleton
class QueueRadioRepository @Inject constructor(
    private val dao: GMusicDao,
    private val innerTubeClient: InnerTubeClient,
    private val searchRepository: SearchRepository,
    private val libraryRepository: LibraryRepository
) {
    /**
     * Costruisce una coda iniziale partendo dal brano riprodotto seguito dai brani correlati
     * dalla radio YouTube Music (paginata con continuation) e idratata con i flag Room.
     */
    suspend fun fetchRelatedQueueForTrack(
        track: Track,
        limit: Int = 20
    ): List<Track> = withContext(Dispatchers.IO) {
        val candidates = try {
            innerTubeClient.fetchRadioTracks(track.id).ifEmpty {
                searchRepository.searchSongs("${track.artistName} brani")
            }
        } catch (_: Exception) {
            emptyList()
        }
        val related = candidates
            .asSequence()
            .filter { it.id != track.id }
            .filterNot {
                InnerTubeClient.isAudiobookOrPodcast(it.title) ||
                    InnerTubeClient.isAudiobookOrPodcast(it.artistName)
            }
            .distinctBy { it.id }
            .take(limit)
            .toList()
        libraryRepository.hydrateTrackFlags(listOf(track) + related)
    }

    /**
     * Infinite Autoplay: recupera fino a 10 brani dalla radio YT Music del brano corrente,
     * escludendo i brani già in coda o nella cronologia recente, idratando i flag Room.
     */
    suspend fun fetchAutoplayRadioAddition(
        currentTrack: Track,
        existingQueueIds: Set<String>
    ): List<Track> = withContext(Dispatchers.IO) {
        val recentIds = dao.observeRecentDistinctTracks(30).first().map { it.id }.toSet()
        val excluded = existingQueueIds + recentIds + currentTrack.id
        val candidates = try {
            innerTubeClient.fetchRadioTracks(currentTrack.id).ifEmpty {
                searchRepository.searchSongs("${currentTrack.artistName} brani")
            }
        } catch (_: Exception) {
            emptyList()
        }
        val filtered = candidates
            .asSequence()
            .filter { it.id !in excluded }
            .filterNot {
                InnerTubeClient.isAudiobookOrPodcast(it.title) ||
                    InnerTubeClient.isAudiobookOrPodcast(it.artistName)
            }
            .distinctBy { it.id }
            .take(10)
            .toList()
        libraryRepository.hydrateTrackFlags(filtered)
    }
}
