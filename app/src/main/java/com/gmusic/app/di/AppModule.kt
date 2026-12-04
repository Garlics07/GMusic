package com.gmusic.app.di

import android.content.Context
import androidx.annotation.OptIn
import androidx.media3.common.PriorityTaskManager
import androidx.media3.common.util.UnstableApi
import androidx.media3.database.DatabaseProvider
import androidx.media3.database.StandaloneDatabaseProvider
import androidx.media3.datasource.cache.NoOpCacheEvictor
import androidx.media3.datasource.cache.SimpleCache
import androidx.room.Room
import com.gmusic.app.data.local.GMusicDao
import com.gmusic.app.data.local.GMusicDatabase
import com.gmusic.app.data.stream.ChainedStreamResolver
import com.gmusic.app.data.stream.StreamResolver
import com.gmusic.app.playback.cache.GMusicRetentionCacheEvictor
import dagger.Binds
import dagger.Module
import dagger.Provides
import dagger.hilt.InstallIn
import dagger.hilt.android.qualifiers.ApplicationContext
import dagger.hilt.components.SingletonComponent
import java.io.File
import java.util.concurrent.TimeUnit
import javax.inject.Qualifier
import javax.inject.Singleton
import kotlinx.serialization.json.Json
import okhttp3.ConnectionPool
import okhttp3.Dispatcher
import okhttp3.OkHttpClient

@Qualifier
@Retention(AnnotationRetention.BINARY)
annotation class ResolutionHttpClient

@Qualifier
@Retention(AnnotationRetention.BINARY)
annotation class StreamingHttpClient

@Qualifier
@Retention(AnnotationRetention.BINARY)
annotation class PlaybackCache

@Qualifier
@Retention(AnnotationRetention.BINARY)
annotation class DownloadCache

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
        .readTimeout(20, TimeUnit.SECONDS)
        .writeTimeout(15, TimeUnit.SECONDS)
        .retryOnConnectionFailure(true)
        .pingInterval(30, TimeUnit.SECONDS)
        .followRedirects(true)
        .build()

    @Provides
    @Singleton
    @ResolutionHttpClient
    fun provideResolutionOkHttpClient(): OkHttpClient = OkHttpClient.Builder()
        .connectionPool(ConnectionPool(10, 60, TimeUnit.SECONDS))
        .dispatcher(
            Dispatcher().apply {
                maxRequests = 64
                maxRequestsPerHost = 12
            }
        )
        .connectTimeout(5, TimeUnit.SECONDS)
        .readTimeout(8, TimeUnit.SECONDS)
        .writeTimeout(5, TimeUnit.SECONDS)
        .callTimeout(10, TimeUnit.SECONDS)
        .retryOnConnectionFailure(true)
        .followRedirects(true)
        .build()

    @Provides
    @Singleton
    @StreamingHttpClient
    fun provideStreamingOkHttpClient(): OkHttpClient = OkHttpClient.Builder()
        .connectionPool(ConnectionPool(8, 60, TimeUnit.SECONDS))
        .dispatcher(
            Dispatcher().apply {
                maxRequests = 32
                maxRequestsPerHost = 8
            }
        )
        .connectTimeout(10, TimeUnit.SECONDS)
        .readTimeout(12, TimeUnit.SECONDS)
        .writeTimeout(10, TimeUnit.SECONDS)
        .retryOnConnectionFailure(true)
        .pingInterval(30, TimeUnit.SECONDS)
        .followRedirects(true)
        .build()

    @Provides
    @Singleton
    fun provideDatabase(@ApplicationContext context: Context): GMusicDatabase =
        Room.databaseBuilder(
            context,
            GMusicDatabase::class.java,
            "gmusic_db"
        )
            .addMigrations(
                GMusicDatabase.MIGRATION_1_2,
                GMusicDatabase.MIGRATION_2_3,
                GMusicDatabase.MIGRATION_3_4,
                GMusicDatabase.MIGRATION_4_5
            )
            .fallbackToDestructiveMigrationOnDowngrade()
            .build()

    @Provides
    fun provideDao(db: GMusicDatabase): GMusicDao = db.dao()

    @OptIn(UnstableApi::class)
    @Provides
    @Singleton
    fun provideDatabaseProvider(@ApplicationContext context: Context): DatabaseProvider =
        StandaloneDatabaseProvider(context)

    @OptIn(UnstableApi::class)
    @Provides
    @Singleton
    fun providePriorityTaskManager(): PriorityTaskManager = PriorityTaskManager()

    @OptIn(UnstableApi::class)
    @Provides
    @Singleton
    @PlaybackCache
    fun providePlaybackCache(
        @ApplicationContext context: Context,
        evictor: GMusicRetentionCacheEvictor,
        databaseProvider: DatabaseProvider
    ): SimpleCache {
        val cacheDir = File(context.cacheDir, "gmusic_audio_cache")
        return SimpleCache(cacheDir, evictor, databaseProvider)
    }

    @OptIn(UnstableApi::class)
    @Provides
    @Singleton
    @DownloadCache
    fun provideDownloadCache(
        @ApplicationContext context: Context,
        databaseProvider: DatabaseProvider
    ): SimpleCache {
        val downloadDir = File(context.filesDir, "gmusic_downloads")
        return SimpleCache(downloadDir, NoOpCacheEvictor(), databaseProvider)
    }
}
