package com.gmusic.app.di

import android.content.Context
import androidx.annotation.OptIn
import androidx.media3.common.util.UnstableApi
import androidx.media3.database.StandaloneDatabaseProvider
import androidx.media3.datasource.cache.SimpleCache
import androidx.room.Room
import androidx.room.migration.Migration
import androidx.sqlite.db.SupportSQLiteDatabase
import com.gmusic.app.data.local.GMusicDao
import com.gmusic.app.data.local.GMusicDatabase
import com.gmusic.app.data.stream.ChainedStreamResolver
import com.gmusic.app.data.stream.StreamResolver
import dagger.Binds
import dagger.Module
import dagger.Provides
import dagger.hilt.InstallIn
import dagger.hilt.android.qualifiers.ApplicationContext
import dagger.hilt.components.SingletonComponent
import com.gmusic.app.playback.cache.HistoryProtectedCacheEvictor
import java.io.File
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import java.util.concurrent.TimeUnit
import javax.inject.Qualifier
import javax.inject.Singleton
import kotlinx.serialization.json.Json
import okhttp3.OkHttpClient

@Qualifier
@Retention(AnnotationRetention.BINARY)
annotation class ResolutionHttpClient

@Module
@InstallIn(SingletonComponent::class)
abstract class StreamBindingModule {
    @Binds
    @Singleton
    abstract fun bindStreamResolver(impl: ChainedStreamResolver): StreamResolver
}

@Module
@InstallIn(SingletonComponent::class)
object AppModule {

    @Provides
    @Singleton
    fun provideJson(): Json = Json {
        ignoreUnknownKeys = true
        isLenient = true
        coerceInputValues = true
    }

    @Provides
    @Singleton
    fun provideOkHttpClient(): OkHttpClient = OkHttpClient.Builder()
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(25, TimeUnit.SECONDS)
        .followRedirects(true)
        .build()

    @Provides
    @Singleton
    @ResolutionHttpClient
    fun provideResolutionOkHttpClient(baseClient: OkHttpClient): OkHttpClient =
        baseClient.newBuilder()
            .connectTimeout(5, TimeUnit.SECONDS)
            .readTimeout(8, TimeUnit.SECONDS)
            .callTimeout(10, TimeUnit.SECONDS)
            .followRedirects(true)
            .build()

    private val MIGRATION_2_3 = object : Migration(2, 3) {
        override fun migrate(db: SupportSQLiteDatabase) {
            db.execSQL(
                "CREATE TABLE IF NOT EXISTS `saved_artists` (`id` TEXT NOT NULL, `name` TEXT NOT NULL, `subscribersText` TEXT, `thumbnailUrl` TEXT NOT NULL, `savedAt` INTEGER NOT NULL, PRIMARY KEY(`id`))"
            )
        }
    }

    private val MIGRATION_3_4 = object : Migration(3, 4) {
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

    @Provides
    @Singleton
    fun provideDatabase(@ApplicationContext context: Context): GMusicDatabase =
        Room.databaseBuilder(
            context,
            GMusicDatabase::class.java,
            "gmusic_db"
        )
            .addMigrations(MIGRATION_2_3, MIGRATION_3_4)
            .fallbackToDestructiveMigration()
            .build()

    @Provides
    fun provideDao(db: GMusicDatabase): GMusicDao = db.dao()

    @OptIn(UnstableApi::class)
    @Provides
    @Singleton
    fun provideCacheEvictor(dao: GMusicDao): HistoryProtectedCacheEvictor {
        val evictor = HistoryProtectedCacheEvictor(1024L * 1024L * 1024L) // 1 GB, cronologia 24h protetta
        runCatching {
            runBlocking(Dispatchers.IO) {
                val since = System.currentTimeMillis() - HistoryProtectedCacheEvictor.HISTORY_PROTECTION_MS
                val history = dao.getRecentPlayedTrackTimes(since).associate { it.trackId to it.lastPlayedAt }
                evictor.loadInitialState(history, dao.getDownloadedTrackIds())
            }
        }
        return evictor
    }

    @OptIn(UnstableApi::class)
    @Provides
    @Singleton
    fun provideSimpleCache(
        @ApplicationContext context: Context,
        evictor: HistoryProtectedCacheEvictor
    ): SimpleCache {
        val cacheDir = File(context.cacheDir, "gmusic_audio_cache")
        val dbProvider = StandaloneDatabaseProvider(context)
        return SimpleCache(cacheDir, evictor, dbProvider)
    }
}
