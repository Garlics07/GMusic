package com.gmusic.app.data.auth

import android.content.Context
import android.util.Log
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.Data
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import com.gmusic.app.data.innertube.InnerTubeClient
import com.gmusic.app.data.innertube.PermanentAuthException
import dagger.hilt.EntryPoint
import dagger.hilt.InstallIn
import dagger.hilt.android.EntryPointAccessors
import dagger.hilt.android.qualifiers.ApplicationContext
import dagger.hilt.components.SingletonComponent
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.CancellationException

/**
 * Coda di sincronizzazione best-effort tramite WorkManager per sincronizzare
 * i Preferiti (like/unlike) con l'account YouTube Music quando l'utente è autenticato.
 */
class YtMusicSyncWorker(
    appContext: Context,
    workerParams: WorkerParameters
) : CoroutineWorker(appContext, workerParams) {

    @EntryPoint
    @InstallIn(SingletonComponent::class)
    interface SyncWorkerEntryPoint {
        fun innerTubeClient(): InnerTubeClient
        fun authCredentialStore(): AuthCredentialStore
    }

    override suspend fun doWork(): Result {
        val entryPoint = EntryPointAccessors.fromApplication(
            applicationContext,
            SyncWorkerEntryPoint::class.java
        )
        if (!entryPoint.authCredentialStore().hasValidCookie()) {
            return Result.success()
        }

        val action = inputData.getString(KEY_ACTION) ?: return Result.success()
        val client = entryPoint.innerTubeClient()

        return try {
            val ok = when (action) {
                ACTION_LIKE -> {
                    val videoId = inputData.getString(KEY_VIDEO_ID) ?: return Result.success()
                    val liked = inputData.getBoolean(KEY_LIKED, true)
                    client.syncLikeStatus(videoId, liked)
                }
                else -> true
            }
            if (ok) {
                Result.success()
            } else if (runAttemptCount >= MAX_RETRY_ATTEMPTS) {
                Log.w(TAG, "Sync YT Music abbandonato dopo $runAttemptCount tentativi")
                Result.failure()
            } else {
                Result.retry()
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: PermanentAuthException) {
            Log.w(TAG, "Sync YT Music fallito definitivamente (HTTP ${e.statusCode}): ${e.message}")
            Result.failure()
        } catch (e: Exception) {
            if (runAttemptCount >= MAX_RETRY_ATTEMPTS) {
                Log.w(TAG, "Sync YT Music fallito dopo $runAttemptCount tentativi: ${e.message}")
                Result.failure()
            } else {
                Log.w(TAG, "Sync YT Music rimandato in coda retry (attempt $runAttemptCount): ${e.message}")
                Result.retry()
            }
        }
    }

    companion object {
        private const val TAG = "GMusicAudio"
        private const val MAX_RETRY_ATTEMPTS = 5

        const val KEY_ACTION = "sync_action"
        const val KEY_VIDEO_ID = "video_id"
        const val KEY_LIKED = "liked"

        const val ACTION_LIKE = "like"
    }
}

@Singleton
class YtMusicSyncScheduler @Inject constructor(
    @ApplicationContext private val context: Context,
    private val authCredentialStore: AuthCredentialStore
) {
    fun enqueueLikeSync(videoId: String, liked: Boolean) {
        if (!authCredentialStore.hasValidCookie()) return
        val data = Data.Builder()
            .putString(YtMusicSyncWorker.KEY_ACTION, YtMusicSyncWorker.ACTION_LIKE)
            .putString(YtMusicSyncWorker.KEY_VIDEO_ID, videoId)
            .putBoolean(YtMusicSyncWorker.KEY_LIKED, liked)
            .build()

        val constraints = Constraints.Builder()
            .setRequiredNetworkType(NetworkType.CONNECTED)
            .build()
        val req = OneTimeWorkRequestBuilder<YtMusicSyncWorker>()
            .setConstraints(constraints)
            .setInputData(data)
            .build()
        WorkManager.getInstance(context).enqueueUniqueWork(
            "yt_like_sync_$videoId",
            ExistingWorkPolicy.REPLACE,
            req
        )
    }
}
