package com.gmusic.app.data.local

import androidx.room.ColumnInfo
import androidx.room.Dao
import androidx.room.Database
import androidx.room.Entity
import androidx.room.Index
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.PrimaryKey
import androidx.room.Query
import androidx.room.RoomDatabase
import androidx.room.Transaction
import androidx.room.migration.Migration
import androidx.sqlite.db.SupportSQLiteDatabase
import com.gmusic.app.domain.model.AlbumSummary
import com.gmusic.app.domain.model.ArtistSummary
import com.gmusic.app.domain.model.Track
import kotlinx.coroutines.flow.Flow

@Entity(
    tableName = "tracks",
    indices = [
        Index(value = ["isLiked", "likedTimestamp"]),
        Index(value = ["isDownloaded", "title"])
    ]
)
data class TrackEntity(
    @PrimaryKey val id: String,
    val title: String,
    val artistName: String,
    val artistId: String? = null,
    val albumTitle: String? = null,
    val albumId: String? = null,
    val thumbnailUrl: String,
    val durationSeconds: Long = 0L,
    val isLiked: Boolean = false,
    val likedTimestamp: Long? = null,
    val isDownloaded: Boolean = false,
    val localFilePath: String? = null
) {
    fun toDomain(): Track = Track(
        id = id,
        title = title,
        artistName = artistName,
        artistId = artistId,
        albumTitle = albumTitle,
        albumId = albumId,
        thumbnailUrl = thumbnailUrl,
        durationSeconds = durationSeconds,
        isLiked = isLiked,
        isDownloaded = isDownloaded
    )

    companion object {
        fun fromDomain(track: Track): TrackEntity = TrackEntity(
            id = track.id,
            title = track.title,
            artistName = track.artistName,
            artistId = track.artistId,
            albumTitle = track.albumTitle,
            albumId = track.albumId,
            thumbnailUrl = track.thumbnailUrl,
            durationSeconds = track.durationSeconds,
            isLiked = track.isLiked,
            isDownloaded = track.isDownloaded
        )
    }
}

@Entity(
    tableName = "play_history",
    indices = [
        Index(value = ["playedAt"]),
        Index(value = ["trackId", "playedAt"])
    ]
)
data class PlayHistoryEntity(
    @PrimaryKey(autoGenerate = true) val historyId: Long = 0,
    val trackId: String,
    val playedAt: Long = System.currentTimeMillis(),
    @ColumnInfo(defaultValue = "1") val isLocalPlayback: Boolean = true
)

@Entity(
    tableName = "stream_url_cache",
    indices = [Index(value = ["expiresAtMillis"])]
)
data class StreamUrlCacheEntity(
    @PrimaryKey val videoId: String,
    val streamUrl: String,
    val itag: Int,
    val mimeType: String,
    val bitrate: Int,
    val expiresAtMillis: Long,
    val resolverSource: String
)

@Entity(
    tableName = "playlists",
    indices = [Index(value = ["createdAt"])]
)
data class PlaylistEntity(
    @PrimaryKey val id: String,
    val title: String,
    val createdAt: Long = System.currentTimeMillis(),
    val remoteYtPlaylistId: String? = null
)

@Entity(
    tableName = "playlist_tracks",
    primaryKeys = ["playlistId", "trackId"],
    indices = [
        Index(value = ["trackId"]),
        Index(value = ["playlistId", "position"])
    ]
)
data class PlaylistTrackCrossRef(
    val playlistId: String,
    val trackId: String,
    val position: Int,
    val addedAt: Long = System.currentTimeMillis()
)

@Entity(
    tableName = "saved_albums",
    indices = [Index(value = ["savedAt"])]
)
data class SavedAlbumEntity(
    @PrimaryKey val id: String,
    val title: String,
    val artistName: String,
    val artistId: String? = null,
    val year: String? = null,
    val thumbnailUrl: String,
    val savedAt: Long = System.currentTimeMillis()
) {
    fun toDomain(): AlbumSummary = AlbumSummary(
        id = id,
        title = title,
        artistName = artistName,
        artistId = artistId,
        year = year,
        thumbnailUrl = thumbnailUrl
    )
}

@Entity(
    tableName = "saved_artists",
    indices = [Index(value = ["savedAt"])]
)
data class SavedArtistEntity(
    @PrimaryKey val id: String,
    val name: String,
    val subscribersText: String? = null,
    val thumbnailUrl: String,
    val savedAt: Long = System.currentTimeMillis()
) {
    fun toDomain(): ArtistSummary = ArtistSummary(
        id = id,
        name = name,
        subscribersText = subscribersText,
        thumbnailUrl = thumbnailUrl
    )
}

@Entity(
    tableName = "search_history",
    indices = [Index(value = ["searchedAt"])]
)
data class SearchHistoryEntity(
    @PrimaryKey val query: String,
    val searchedAt: Long = System.currentTimeMillis()
)

@Entity(tableName = "lyrics_cache")
data class LyricsCacheEntity(
    @PrimaryKey val trackId: String,
    val syncedLrc: String?,
    val plainLyrics: String?,
    val hasLyrics: Boolean,
    val cachedAt: Long = System.currentTimeMillis()
)

data class PlaylistTrackRow(
    val playlistId: String,
    val playlistTitle: String,
    val createdAt: Long,
    val trackId: String?,
    val trackThumbnailUrl: String?
)

data class TrackFlagProjection(
    val id: String,
    val isLiked: Boolean,
    val isDownloaded: Boolean
)

@Dao
interface GMusicDao {
    @Insert(onConflict = OnConflictStrategy.IGNORE)
    suspend fun insertTrackIgnore(track: TrackEntity): Long

    @Insert(onConflict = OnConflictStrategy.IGNORE)
    suspend fun insertTracksIgnore(tracks: List<TrackEntity>): List<Long>

    @Query(
        """
        UPDATE tracks SET 
            title = CASE WHEN :title != 'Brano sconosciuto' AND :title != '' THEN :title ELSE title END,
            artistName = CASE WHEN :artistName != 'Artista sconosciuto' AND :artistName != 'Artista' AND :artistName != '' THEN :artistName ELSE artistName END,
            artistId = COALESCE(:artistId, artistId),
            albumTitle = COALESCE(:albumTitle, albumTitle),
            albumId = COALESCE(:albumId, albumId),
            thumbnailUrl = CASE WHEN :thumbnailUrl != '' THEN :thumbnailUrl ELSE thumbnailUrl END,
            durationSeconds = CASE WHEN :durationSeconds > 0 THEN :durationSeconds ELSE durationSeconds END
        WHERE id = :id
        """
    )
    suspend fun updateTrackMetadata(
        id: String,
        title: String,
        artistName: String,
        artistId: String?,
        albumTitle: String?,
        albumId: String?,
        thumbnailUrl: String,
        durationSeconds: Long
    )

    @Query("SELECT * FROM tracks WHERE title = 'Brano sconosciuto' OR artistName = 'Artista sconosciuto' OR artistName = 'Artista'")
    suspend fun getTracksWithPlaceholderMetadata(): List<TrackEntity>

    @Query("DELETE FROM play_history WHERE trackId = :trackId")
    suspend fun deleteHistoryByTrackId(trackId: String)

    @Query("DELETE FROM play_history")
    suspend fun clearPlayHistory()

    @Query("DELETE FROM tracks WHERE id = :trackId AND isLiked = 0 AND isDownloaded = 0")
    suspend fun deleteOrphanTrackById(trackId: String)

    @Transaction
    suspend fun upsertTrackPreservingFlags(track: Track) {
        val rowId = insertTrackIgnore(TrackEntity.fromDomain(track))
        if (rowId == -1L) {
            updateTrackMetadata(
                id = track.id,
                title = track.title,
                artistName = track.artistName,
                artistId = track.artistId,
                albumTitle = track.albumTitle,
                albumId = track.albumId,
                thumbnailUrl = track.thumbnailUrl,
                durationSeconds = track.durationSeconds
            )
        }
    }

    @Transaction
    suspend fun upsertTracksPreservingFlags(tracks: List<Track>) {
        if (tracks.isEmpty()) return
        val entities = tracks.map { TrackEntity.fromDomain(it) }
        val rowIds = insertTracksIgnore(entities)
        for (i in tracks.indices) {
            if (rowIds.getOrNull(i) == -1L) {
                val track = tracks[i]
                updateTrackMetadata(
                    id = track.id,
                    title = track.title,
                    artistName = track.artistName,
                    artistId = track.artistId,
                    albumTitle = track.albumTitle,
                    albumId = track.albumId,
                    thumbnailUrl = track.thumbnailUrl,
                    durationSeconds = track.durationSeconds
                )
            }
        }
    }

    @Query("SELECT * FROM tracks WHERE id = :id LIMIT 1")
    suspend fun getTrackById(id: String): TrackEntity?

    @Query("SELECT * FROM tracks WHERE id = :id LIMIT 1")
    fun observeTrackById(id: String): Flow<TrackEntity?>

    @Query("SELECT id, isLiked, isDownloaded FROM tracks WHERE id IN (:ids)")
    suspend fun getTrackFlagsByIds(ids: List<String>): List<TrackFlagProjection>

    @Query("UPDATE tracks SET isLiked = :liked, likedTimestamp = :timestamp WHERE id = :trackId")
    suspend fun setTrackLiked(trackId: String, liked: Boolean, timestamp: Long?)

    @Transaction
    suspend fun toggleTrackLike(track: Track, timestamp: Long = System.currentTimeMillis()): Boolean {
        upsertTrackPreservingFlags(track)
        val current = getTrackById(track.id)?.isLiked ?: false
        val newLiked = !current
        setTrackLiked(
            trackId = track.id,
            liked = newLiked,
            timestamp = if (newLiked) timestamp else null
        )
        return newLiked
    }

    @Query("SELECT * FROM tracks WHERE isLiked = 1 ORDER BY likedTimestamp DESC")
    fun observeLikedTracks(): Flow<List<TrackEntity>>

    @Query("UPDATE tracks SET isDownloaded = :downloaded WHERE id = :trackId")
    suspend fun setTrackDownloaded(trackId: String, downloaded: Boolean)

    @Query("UPDATE tracks SET isDownloaded = 0")
    suspend fun clearAllDownloadedFlags()

    @Query("SELECT * FROM tracks WHERE isDownloaded = 1 ORDER BY title ASC")
    fun observeDownloadedTracks(): Flow<List<TrackEntity>>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insertPlayHistory(entry: PlayHistoryEntity)

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insertPlayHistoryBatch(entries: List<PlayHistoryEntity>)

    @Query("SELECT trackId FROM play_history WHERE playedAt >= :sinceTimestamp ORDER BY playedAt DESC")
    suspend fun getRecentPlayedTrackIds(sinceTimestamp: Long): List<String>

    @Query("SELECT DISTINCT trackId FROM play_history WHERE isLocalPlayback = 1 AND playedAt >= :sinceTimestamp")
    suspend fun getLocalHistoryTrackIdsSince(sinceTimestamp: Long): List<String>

    @Query("SELECT * FROM play_history WHERE isLocalPlayback = 1 AND playedAt >= :sinceTimestamp ORDER BY playedAt DESC")
    suspend fun getLocalPlayHistorySince(sinceTimestamp: Long): List<PlayHistoryEntity>

    @Query(
        """
        DELETE FROM play_history
        WHERE historyId NOT IN (
            SELECT historyId FROM play_history ORDER BY playedAt DESC LIMIT :keepCount
        )
        """
    )
    suspend fun pruneOldPlayHistory(keepCount: Int = 500)

    @Transaction
    suspend fun syncRemotePlayHistory(remoteTracks: List<Track>, baseTime: Long) {
        if (remoteTracks.isEmpty()) return

        val cutoff24h = baseTime - 24L * 60L * 60L * 1000L
        val recentLocalPlays = getLocalPlayHistorySince(cutoff24h)

        clearPlayHistory()

        // Preserva tutti gli ascolti locali delle ultime 24 ore con i loro timestamp reali
        if (recentLocalPlays.isNotEmpty()) {
            insertPlayHistoryBatch(
                recentLocalPlays.map { entry ->
                    PlayHistoryEntity(
                        trackId = entry.trackId,
                        playedAt = entry.playedAt,
                        isLocalPlayback = true
                    )
                }
            )
        }

        // Inserisci i brani remoti strettamente PRIMA della finestra locale di 24 ore
        upsertTracksPreservingFlags(remoteTracks)
        val remoteStartTime = cutoff24h - 60_000L
        insertPlayHistoryBatch(
            remoteTracks.mapIndexed { index, track ->
                PlayHistoryEntity(
                    trackId = track.id,
                    playedAt = remoteStartTime - (index * 1000L),
                    isLocalPlayback = false
                )
            }
        )
    }

    @Transaction
    suspend fun syncRemoteLibraryData(
        remoteLikes: List<Track>?,
        remoteHistory: List<Track>?,
        remoteAlbums: List<AlbumSummary>?,
        remoteArtists: List<ArtistSummary>?,
        baseTime: Long
    ) {
        if (!remoteLikes.isNullOrEmpty()) {
            upsertTracksPreservingFlags(remoteLikes)
            val existingFlags = remoteLikes.map { it.id }
                .distinct()
                .chunked(500)
                .flatMap { chunk -> getTrackFlagsByIds(chunk) }
                .associateBy { it.id }

            remoteLikes.forEachIndexed { index, track ->
                val existing = existingFlags[track.id]
                if (existing == null || !existing.isLiked) {
                    setTrackLiked(
                        trackId = track.id,
                        liked = true,
                        timestamp = baseTime - (index * 1000L)
                    )
                }
            }
        }

        if (!remoteHistory.isNullOrEmpty()) {
            syncRemotePlayHistory(remoteHistory, baseTime)
        }

        if (!remoteAlbums.isNullOrEmpty()) {
            upsertSavedAlbums(
                remoteAlbums.mapIndexed { index, alb ->
                    SavedAlbumEntity(
                        id = alb.id,
                        title = alb.title,
                        artistName = alb.artistName,
                        artistId = alb.artistId,
                        year = alb.year,
                        thumbnailUrl = alb.thumbnailUrl,
                        savedAt = baseTime - (index * 1000L)
                    )
                }
            )
        }

        if (remoteArtists != null) {
            clearSavedArtists()
            if (remoteArtists.isNotEmpty()) {
                upsertSavedArtists(
                    remoteArtists.mapIndexed { index, art ->
                        SavedArtistEntity(
                            id = art.id,
                            name = art.name,
                            subscribersText = art.subscribersText,
                            thumbnailUrl = art.thumbnailUrl,
                            savedAt = baseTime - (index * 1000L)
                        )
                    }
                )
            }
        }
    }

    @Query(
        """
        SELECT t.* FROM tracks t
        INNER JOIN (
            SELECT trackId, MAX(playedAt) as maxPlayedAt
            FROM play_history
            GROUP BY trackId
            ORDER BY maxPlayedAt DESC
            LIMIT :limit
        ) h ON t.id = h.trackId
        ORDER BY h.maxPlayedAt DESC
        """
    )
    fun observeRecentDistinctTracks(limit: Int = 20): Flow<List<TrackEntity>>

    // Playlists
    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insertPlaylist(playlist: PlaylistEntity)

    @Query("UPDATE playlists SET title = :newTitle WHERE id = :playlistId")
    suspend fun renamePlaylist(playlistId: String, newTitle: String)

    @Query("DELETE FROM playlists WHERE id = :playlistId")
    suspend fun deletePlaylistById(playlistId: String)

    @Query("DELETE FROM playlist_tracks WHERE playlistId = :playlistId")
    suspend fun deleteAllTracksFromPlaylist(playlistId: String)

    @Transaction
    suspend fun deletePlaylistComplete(playlistId: String) {
        deleteAllTracksFromPlaylist(playlistId)
        deletePlaylistById(playlistId)
    }

    @Query(
        """
        SELECT p.id AS playlistId,
               p.title AS playlistTitle,
               p.createdAt AS createdAt,
               pt.trackId AS trackId,
               t.thumbnailUrl AS trackThumbnailUrl
        FROM playlists p
        LEFT JOIN playlist_tracks pt ON p.id = pt.playlistId
        LEFT JOIN tracks t ON pt.trackId = t.id
        ORDER BY p.createdAt DESC, pt.position ASC
        """
    )
    fun observePlaylistsWithThumbnails(): Flow<List<PlaylistTrackRow>>

    @Query("SELECT * FROM playlists WHERE id = :playlistId LIMIT 1")
    fun observePlaylistById(playlistId: String): Flow<PlaylistEntity?>

    @Query(
        """
        SELECT t.* FROM tracks t
        INNER JOIN playlist_tracks pt ON t.id = pt.trackId
        WHERE pt.playlistId = :playlistId
        ORDER BY pt.position ASC
        """
    )
    fun observePlaylistTracks(playlistId: String): Flow<List<TrackEntity>>

    @Query("SELECT COALESCE(MAX(position), -1) + 1 FROM playlist_tracks WHERE playlistId = :playlistId")
    suspend fun getNextPlaylistPosition(playlistId: String): Int

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insertPlaylistTrackCrossRef(ref: PlaylistTrackCrossRef)

    @Transaction
    suspend fun addTrackToPlaylist(playlistId: String, track: Track) {
        upsertTrackPreservingFlags(track)
        val nextPos = getNextPlaylistPosition(playlistId)
        insertPlaylistTrackCrossRef(
            PlaylistTrackCrossRef(
                playlistId = playlistId,
                trackId = track.id,
                position = nextPos
            )
        )
    }

    @Query("DELETE FROM playlist_tracks WHERE playlistId = :playlistId AND trackId = :trackId")
    suspend fun removeTrackFromPlaylist(playlistId: String, trackId: String)

    // Saved Albums
    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertSavedAlbum(album: SavedAlbumEntity)

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertSavedAlbums(albums: List<SavedAlbumEntity>)

    @Query("DELETE FROM saved_albums WHERE id = :albumId")
    suspend fun deleteSavedAlbum(albumId: String)

    @Query("SELECT EXISTS(SELECT 1 FROM saved_albums WHERE id = :albumId)")
    fun observeIsAlbumSaved(albumId: String): Flow<Boolean>

    @Query("SELECT * FROM saved_albums ORDER BY savedAt DESC")
    fun observeSavedAlbums(): Flow<List<SavedAlbumEntity>>

    // Saved Artists
    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertSavedArtist(artist: SavedArtistEntity)

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertSavedArtists(artists: List<SavedArtistEntity>)

    @Query("DELETE FROM saved_artists WHERE id = :artistId")
    suspend fun deleteSavedArtist(artistId: String)

    @Query("DELETE FROM saved_artists")
    suspend fun clearSavedArtists()

    @Query("SELECT EXISTS(SELECT 1 FROM saved_artists WHERE id = :artistId)")
    fun observeIsArtistSaved(artistId: String): Flow<Boolean>

    @Query("SELECT * FROM saved_artists ORDER BY savedAt DESC")
    fun observeSavedArtists(): Flow<List<SavedArtistEntity>>

    // Stream cache
    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertStreamCache(cache: StreamUrlCacheEntity)

    @Query("SELECT * FROM stream_url_cache WHERE videoId = :videoId AND expiresAtMillis > :nowMillis LIMIT 1")
    suspend fun getValidStreamCache(videoId: String, nowMillis: Long = System.currentTimeMillis()): StreamUrlCacheEntity?

    @Query("DELETE FROM stream_url_cache WHERE videoId = :videoId")
    suspend fun invalidateStreamCache(videoId: String)

    @Query("DELETE FROM stream_url_cache")
    suspend fun clearAllStreamUrlCache()

    @Query("DELETE FROM stream_url_cache WHERE expiresAtMillis <= :nowMillis")
    suspend fun pruneExpiredStreamCache(nowMillis: Long = System.currentTimeMillis())

    // Search history
    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insertSearchHistory(item: SearchHistoryEntity)

    @Query("SELECT * FROM search_history ORDER BY searchedAt DESC LIMIT 15")
    fun observeSearchHistory(): Flow<List<SearchHistoryEntity>>

    @Query("DELETE FROM search_history")
    suspend fun clearSearchHistory()

    // Lyrics cache
    @Query("SELECT * FROM lyrics_cache WHERE trackId = :trackId LIMIT 1")
    suspend fun getLyricsCache(trackId: String): LyricsCacheEntity?

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertLyricsCache(cache: LyricsCacheEntity)

    @Query("DELETE FROM lyrics_cache WHERE hasLyrics = 0 AND cachedAt < :cutoffMs")
    suspend fun pruneExpiredNegativeLyrics(cutoffMs: Long)
}

@Database(
    entities = [
        TrackEntity::class,
        PlayHistoryEntity::class,
        StreamUrlCacheEntity::class,
        PlaylistEntity::class,
        PlaylistTrackCrossRef::class,
        SavedAlbumEntity::class,
        SavedArtistEntity::class,
        SearchHistoryEntity::class,
        LyricsCacheEntity::class
    ],
    version = 5,
    exportSchema = true
)
abstract class GMusicDatabase : RoomDatabase() {
    abstract fun dao(): GMusicDao

    companion object {
        val MIGRATION_1_2 = object : Migration(1, 2) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL(
                    "CREATE TABLE IF NOT EXISTS `saved_albums` (`id` TEXT NOT NULL, `title` TEXT NOT NULL, `artistName` TEXT NOT NULL, `artistId` TEXT, `year` TEXT, `thumbnailUrl` TEXT NOT NULL, `savedAt` INTEGER NOT NULL, PRIMARY KEY(`id`))"
                )
            }
        }

        val MIGRATION_2_3 = object : Migration(2, 3) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL(
                    "CREATE TABLE IF NOT EXISTS `saved_artists` (`id` TEXT NOT NULL, `name` TEXT NOT NULL, `subscribersText` TEXT, `thumbnailUrl` TEXT NOT NULL, `savedAt` INTEGER NOT NULL, PRIMARY KEY(`id`))"
                )
            }
        }

        val MIGRATION_3_4 = object : Migration(3, 4) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL(
                    "CREATE INDEX IF NOT EXISTS `index_tracks_isLiked_likedTimestamp` ON `tracks` (`isLiked`, `likedTimestamp`)"
                )
                db.execSQL(
                    "CREATE INDEX IF NOT EXISTS `index_tracks_isDownloaded_title` ON `tracks` (`isDownloaded`, `title`)"
                )
                db.execSQL(
                    "CREATE INDEX IF NOT EXISTS `index_play_history_trackId_playedAt` ON `play_history` (`trackId`, `playedAt`)"
                )
                db.execSQL(
                    "CREATE INDEX IF NOT EXISTS `index_playlist_tracks_playlistId_position` ON `playlist_tracks` (`playlistId`, `position`)"
                )
                db.execSQL(
                    "CREATE INDEX IF NOT EXISTS `index_saved_albums_savedAt` ON `saved_albums` (`savedAt`)"
                )
                db.execSQL(
                    "CREATE INDEX IF NOT EXISTS `index_saved_artists_savedAt` ON `saved_artists` (`savedAt`)"
                )
                db.execSQL(
                    "CREATE INDEX IF NOT EXISTS `index_search_history_searchedAt` ON `search_history` (`searchedAt`)"
                )
            }
        }

        val MIGRATION_4_5 = object : Migration(4, 5) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL(
                    "ALTER TABLE `play_history` ADD COLUMN `isLocalPlayback` INTEGER NOT NULL DEFAULT 1"
                )
                db.execSQL(
                    "DROP INDEX IF EXISTS `index_play_history_trackId`"
                )
                db.execSQL(
                    "DROP INDEX IF EXISTS `index_playlist_tracks_playlistId`"
                )
                db.execSQL(
                    "CREATE INDEX IF NOT EXISTS `index_stream_url_cache_expiresAtMillis` ON `stream_url_cache` (`expiresAtMillis`)"
                )
                db.execSQL(
                    "CREATE INDEX IF NOT EXISTS `index_playlists_createdAt` ON `playlists` (`createdAt`)"
                )
            }
        }
    }
}
