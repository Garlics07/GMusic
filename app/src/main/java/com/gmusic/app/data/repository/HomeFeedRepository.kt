package com.gmusic.app.data.repository

import com.gmusic.app.data.innertube.HomeFeedData
import com.gmusic.app.data.innertube.InnerTubeClient
import com.gmusic.app.data.local.GMusicDao
import com.gmusic.app.domain.model.AlbumSummary
import com.gmusic.app.domain.model.HomeItemType
import com.gmusic.app.domain.model.HomeSection
import com.gmusic.app.domain.model.HomeShelfItem
import com.gmusic.app.domain.model.Track
import com.gmusic.app.domain.model.toSongShelfItem
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withContext

@Singleton
class HomeFeedRepository @Inject constructor(
    private val dao: GMusicDao,
    private val innerTubeClient: InnerTubeClient,
    private val libraryRepository: LibraryRepository
) {
    /**
     * Genera i caroselli Home usando una chiamata condivisa `FEmusic_home`,
     * `FEmusic_explore` diretto per le nuove uscite e Mix reali (`RD...` / `RDAMVM...`).
     */
    suspend fun buildHomeFeedSections(page: Int = 0): List<HomeSection> = withContext(Dispatchers.IO) {
        val sections = mutableListOf<HomeSection>()

        if (page == 0) {
            val (recentHistory, likedTracks, downloadedTracks, activePlaylists, savedArtists) = coroutineScope {
                val recentDef = async { dao.observeRecentDistinctTracks(16).first().map { it.toDomain() } }
                val likedDef = async { dao.observeLikedTracks().first().map { it.toDomain() } }
                val downloadedDef = async { dao.observeDownloadedTracks().first().map { it.toDomain() } }
                val playlistsDef = async { libraryRepository.observeActivePlaylists().first() }
                val artistsDef = async { dao.observeSavedArtists().first().map { it.toDomain() } }
                LocalHomeSnapshot(
                    recentHistory = recentDef.await(),
                    likedTracks = likedDef.await(),
                    downloadedTracks = downloadedDef.await(),
                    activePlaylists = playlistsDef.await(),
                    savedArtists = artistsDef.await()
                )
            }

            val initialThemes = listOf(
                "Relax" to "Musica Relax Chill Italia",
                "Allenamento" to "Musica Allenamento Carica"
            )

            val (homeFeed, exploreAlbums, radioSeed1, radioSeed2, themeSections) = coroutineScope {
                val homeFeedDef = async {
                    try {
                        val feed = innerTubeClient.fetchHomeFeed()
                        if (feed.tracks.isNotEmpty() || feed.mixes.isNotEmpty()) {
                            feed
                        } else {
                            HomeFeedData(tracks = innerTubeClient.searchSongs("Top Brani Italia"))
                        }
                    } catch (e: CancellationException) {
                        throw e
                    } catch (_: Exception) {
                        HomeFeedData()
                    }
                }
                val albumsDef = async {
                    try {
                        innerTubeClient.fetchExploreNewReleases().ifEmpty {
                            innerTubeClient.searchAlbums("Nuove uscite Italia")
                        }
                    } catch (e: CancellationException) {
                        throw e
                    } catch (_: Exception) {
                        emptyList()
                    }
                }
                val seed1 = recentHistory.getOrNull(0) ?: likedTracks.getOrNull(0)
                val seed2 = recentHistory.getOrNull(1) ?: likedTracks.getOrNull(1)
                val radio1Def = async {
                    if (seed1 != null) {
                        try {
                            innerTubeClient.fetchRadioTracks(seed1.id).ifEmpty {
                                innerTubeClient.searchSongs(seed1.artistName)
                            }
                        } catch (e: CancellationException) {
                            throw e
                        } catch (_: Exception) {
                            emptyList()
                        }
                    } else emptyList()
                }
                val radio2Def = async {
                    if (seed2 != null) {
                        try {
                            innerTubeClient.fetchRadioTracks(seed2.id).ifEmpty {
                                innerTubeClient.searchSongs(seed2.artistName)
                            }
                        } catch (e: CancellationException) {
                            throw e
                        } catch (_: Exception) {
                            emptyList()
                        }
                    } else emptyList()
                }
                val themeDefs = initialThemes.map { (themeTitle, query) ->
                    async {
                        val tracks = try {
                            libraryRepository.hydrateTrackFlags(
                                innerTubeClient.searchSongs(query).take(12)
                            )
                        } catch (e: CancellationException) {
                            throw e
                        } catch (_: Exception) {
                            emptyList()
                        }
                        if (tracks.isNotEmpty()) {
                            HomeSection(
                                id = "shelf_theme_${themeTitle.lowercase()}",
                                title = themeTitle,
                                isSongShelf = true,
                                items = tracks.map { it.toSongShelfItem() },
                                tracks = tracks
                            )
                        } else null
                    }
                }

                HomeLoadResult(
                    homeFeed = homeFeedDef.await(),
                    exploreAlbums = albumsDef.await(),
                    radioSeed1 = radio1Def.await(),
                    radioSeed2 = radio2Def.await(),
                    themeSections = themeDefs.mapNotNull { it.await() }
                )
            }

            val feedTracks = libraryRepository.hydrateTrackFlags(homeFeed.tracks)
            val ytmMixes = homeFeed.mixes
            val hydratedRadio1 = libraryRepository.hydrateTrackFlags(radioSeed1)
            val hydratedRadio2 = libraryRepository.hydrateTrackFlags(radioSeed2)

            val isOfflineFallback = feedTracks.isEmpty() &&
                hydratedRadio1.isEmpty() &&
                exploreAlbums.isEmpty() &&
                ytmMixes.isEmpty() &&
                themeSections.isEmpty()

            if (isOfflineFallback) {
                if (downloadedTracks.isNotEmpty()) {
                    sections.add(
                        HomeSection(
                            id = "offline_downloads",
                            title = "Scaricati",
                            subtitle = "ASCOLTO OFFLINE",
                            isSongShelf = true,
                            items = downloadedTracks.map { it.toSongShelfItem() },
                            tracks = downloadedTracks
                        )
                    )
                }
                if (recentHistory.isNotEmpty()) {
                    sections.add(
                        HomeSection(
                            id = "offline_recent",
                            title = "Riproduzioni recenti",
                            isSongShelf = true,
                            items = recentHistory.map { it.toSongShelfItem() },
                            tracks = recentHistory
                        )
                    )
                }
                if (likedTracks.isNotEmpty()) {
                    sections.add(
                        HomeSection(
                            id = "offline_liked",
                            title = "Canzoni preferite",
                            isSongShelf = true,
                            items = likedTracks.take(15).map { it.toSongShelfItem() },
                            tracks = likedTracks.take(15)
                        )
                    )
                }
                return@withContext sections
            }

            // 1. "I tuoi mix": usa i mix reali da YouTube Music e, se mancano (< 6), completa con radio reali RDAMVM<seed.id>
            val finalMixes = mutableListOf<HomeShelfItem>()
            finalMixes.addAll(ytmMixes)

            if (finalMixes.size < 6) {
                val existingIds = finalMixes.map { it.id }.toMutableSet()
                val seedPool = (recentHistory + likedTracks + hydratedRadio1 + hydratedRadio2 + feedTracks)
                    .distinctBy { it.id }
                val distinctArtistSeeds = seedPool.distinctBy { it.artistName.trim().lowercase() }
                val orderedSeeds = (distinctArtistSeeds + seedPool).distinctBy { it.id }

                val backupPools = listOf(
                    hydratedRadio1.ifEmpty { feedTracks.take(12) },
                    hydratedRadio2.ifEmpty { feedTracks.drop(6).take(12) },
                    (likedTracks + feedTracks).distinctBy { it.id }.take(12),
                    (recentHistory + hydratedRadio1.reversed()).distinctBy { it.id }.take(12),
                    feedTracks.takeLast(12),
                    (hydratedRadio2 + likedTracks).distinctBy { it.id }.take(12)
                )

                var seedCursor = 0
                while (finalMixes.size < 6 && seedCursor < orderedSeeds.size) {
                    val seed = orderedSeeds[seedCursor++]
                    val mixId = "RDAMVM${seed.id}"
                    if (!existingIds.add(mixId)) continue

                    val poolIdx = finalMixes.size
                    val pool = backupPools.getOrElse(poolIdx) { listOf(seed) }
                        .let { base -> (listOf(seed) + base).distinctBy { it.id }.take(12) }
                    val artistNames = pool.map { it.artistName }.distinct().take(3).joinToString(", ")

                    finalMixes.add(
                        HomeShelfItem(
                            id = mixId,
                            title = if (seed.artistName.isNotBlank() && seed.artistName != "Artista") {
                                "Mix ${seed.artistName}"
                            } else {
                                "Mix ${poolIdx + 1}"
                            },
                            subtitle = artistNames.ifBlank { seed.artistName },
                            thumbnailUrl = seed.mediumArtworkUrl,
                            type = HomeItemType.MIX,
                            track = seed,
                            tracks = pool
                        )
                    )
                }
            }

            if (finalMixes.isNotEmpty()) {
                sections.add(
                    HomeSection(
                        id = "shelf_made_for_you",
                        title = "I tuoi mix",
                        subtitle = null,
                        isSongShelf = true,
                        items = finalMixes.take(6),
                        tracks = finalMixes.flatMap { it.tracks }.distinctBy { it.id }
                    )
                )
            }

            // 2. "Riproduzioni recenti"
            if (recentHistory.isNotEmpty()) {
                val recentSlice = recentHistory.take(10)
                sections.add(
                    HomeSection(
                        id = "shelf_recent_carousel",
                        title = "Riproduzioni recenti",
                        isSongShelf = true,
                        items = recentSlice.map { it.toSongShelfItem() },
                        tracks = recentSlice
                    )
                )
            }

            // 3. "Consigliati per te"
            val recommendedSongs = (hydratedRadio1 + feedTracks).distinctBy { it.id }.take(14)
            if (recommendedSongs.isNotEmpty()) {
                sections.add(
                    HomeSection(
                        id = "shelf_recommended",
                        title = "Consigliati per te",
                        isSongShelf = true,
                        items = recommendedSongs.map { it.toSongShelfItem() },
                        tracks = recommendedSongs
                    )
                )
            }

            // 4. "I tuoi artisti preferiti"
            val savedArtistItems = savedArtists.map { art ->
                HomeShelfItem(
                    id = art.id,
                    title = art.name,
                    subtitle = "Artista",
                    thumbnailUrl = art.thumbnailUrl,
                    type = HomeItemType.ARTIST
                )
            }.take(16)
            if (savedArtistItems.isNotEmpty()) {
                sections.add(
                    HomeSection(
                        id = "shelf_favorite_artists",
                        title = "I tuoi artisti preferiti",
                        isSongShelf = false,
                        items = savedArtistItems
                    )
                )
            }

            // 5. "Le tue playlist"
            val playlistItems = activePlaylists.take(12).map { pl ->
                HomeShelfItem(
                    id = pl.id,
                    title = pl.title,
                    subtitle = "Playlist • ${pl.author}",
                    thumbnailUrl = pl.thumbnailUrls.firstOrNull() ?: "",
                    type = HomeItemType.PLAYLIST
                )
            }
            if (playlistItems.isNotEmpty()) {
                sections.add(
                    HomeSection(
                        id = "shelf_playlists",
                        title = "Le tue playlist",
                        isSongShelf = false,
                        items = playlistItems
                    )
                )
            }

            // 6. "Nuove uscite"
            val newReleaseItems = if (exploreAlbums.isNotEmpty()) {
                exploreAlbums.take(12).map { alb ->
                    HomeShelfItem(
                        id = alb.id,
                        title = alb.title,
                        subtitle = "Album • ${alb.artistName}",
                        thumbnailUrl = alb.mediumArtworkUrl,
                        type = HomeItemType.ALBUM
                    )
                }
            } else {
                feedTracks.takeLast(8).map { it.toSongShelfItem() }
            }
            if (newReleaseItems.isNotEmpty()) {
                sections.add(
                    HomeSection(
                        id = "shelf_new_releases",
                        title = "Nuove uscite",
                        isSongShelf = false,
                        items = newReleaseItems,
                        albums = exploreAlbums.take(12)
                    )
                )
            }

            // 7. Scaffali tematici iniziali (già caricati in parallelo)
            sections.addAll(themeSections)
        } else {
            val pagedThemes = listOf(
                "Focus" to "Lo-Fi Focus Studio Strumentale",
                "Pop Italiano" to "Hit Pop Italiano",
                "Rap & Urban" to "Rap Trap Italia Brani",
                "Energia" to "Musica Energia Motivazione",
                "Indie Italia" to "Indie Italiano Brani",
                "Anni 90 & 2000" to "Successi Anni 90 2000 Italia",
                "Elettronica & Dance" to "Dance Electronic Hits",
                "Rock Classico" to "Rock Leggende Brani",
                "Serata & Festa" to "Party Hits Italia",
                "Acustico & Unplugged" to "Brani Acustici Chitarra"
            )
            val startIdx = (page - 1) * 3
            if (startIdx >= pagedThemes.size) {
                return@withContext emptyList()
            }
            val selectedThemes = pagedThemes.drop(startIdx).take(3)
            coroutineScope {
                selectedThemes.mapIndexed { idx, (themeTitle, query) ->
                    async {
                        val tracks = try {
                            libraryRepository.hydrateTrackFlags(
                                innerTubeClient.searchSongs(query).take(12)
                            )
                        } catch (e: CancellationException) {
                            throw e
                        } catch (_: Exception) {
                            emptyList()
                        }
                        if (tracks.isNotEmpty()) {
                            HomeSection(
                                id = "shelf_paged_${page}_${idx}_$themeTitle",
                                title = themeTitle,
                                isSongShelf = true,
                                items = tracks.map { it.toSongShelfItem() },
                                tracks = tracks
                            )
                        } else null
                    }
                }.mapNotNull { it.await() }.forEach { sections.add(it) }
            }
        }

        sections
            .filterNot {
                InnerTubeClient.isAudiobookOrPodcast(it.title) ||
                    InnerTubeClient.isAudiobookOrPodcast(it.subtitle)
            }
            .map { sec ->
                sec.copy(
                    items = sec.items.filterNot {
                        InnerTubeClient.isAudiobookOrPodcast(it.title) ||
                            InnerTubeClient.isAudiobookOrPodcast(it.subtitle)
                    },
                    tracks = sec.tracks.filterNot {
                        InnerTubeClient.isAudiobookOrPodcast(it.title) ||
                            InnerTubeClient.isAudiobookOrPodcast(it.artistName)
                    }
                )
            }
            .filter { it.items.isNotEmpty() || it.tracks.isNotEmpty() }
    }

    private data class LocalHomeSnapshot(
        val recentHistory: List<Track>,
        val likedTracks: List<Track>,
        val downloadedTracks: List<Track>,
        val activePlaylists: List<com.gmusic.app.domain.model.PlaylistSummary>,
        val savedArtists: List<com.gmusic.app.domain.model.ArtistSummary>
    )

    private data class HomeLoadResult(
        val homeFeed: HomeFeedData,
        val exploreAlbums: List<AlbumSummary>,
        val radioSeed1: List<Track>,
        val radioSeed2: List<Track>,
        val themeSections: List<HomeSection>
    )
}
