package com.example.worker

import android.content.Context
import android.util.Log
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.NetworkType
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import com.example.MonitorApp
import kotlinx.coroutines.CancellationException
import java.util.concurrent.TimeUnit

/**
 * Periodic 24-hour background worker that fetches `data/channels_delta.json`
 * from the GitHub raw URL and inserts only net-new Arabic religious channels
 * into Room using OnConflictStrategy.IGNORE on channelId primary key.
 */
class DeltaSyncWorker(
    appContext: Context,
    workerParams: WorkerParameters
) : CoroutineWorker(appContext, workerParams) {

    override suspend fun doWork(): Result {
        val app = applicationContext as? MonitorApp ?: return Result.retry()
        return try {
            val result = app.repository.syncRemoteDeltaChannels()
            when {
                !result.configured -> {
                    Log.i(TAG, "Delta sync skipped: raw URL is not configured yet.")
                    Result.success()
                }
                result.error != null -> {
                    Log.w(TAG, "Delta sync transient error: ${result.error}")
                    Result.retry()
                }
                result.notModified -> {
                    Log.i(TAG, "Delta sync: remote file unchanged (HTTP 304).")
                    Result.success()
                }
                else -> {
                    Log.i(TAG, "Delta sync complete: added=${result.addedCount}, skipped=${result.skippedCount}")
                    Result.success()
                }
            }
        } catch (ce: CancellationException) {
            throw ce
        } catch (t: Throwable) {
            Log.w(TAG, "Delta sync failed", t)
            Result.retry()
        }
    }

    companion object {
        private const val TAG = "DeltaSyncWorker"
        private const val UNIQUE_WORK_NAME = "yt_monitor_delta_sync_worker"

        fun schedule(context: Context) {
            val constraints = Constraints.Builder()
                .setRequiredNetworkType(NetworkType.CONNECTED)
                .build()

            val request = PeriodicWorkRequestBuilder<DeltaSyncWorker>(24, TimeUnit.HOURS)
                .setConstraints(constraints)
                .build()

            WorkManager.getInstance(context).enqueueUniquePeriodicWork(
                UNIQUE_WORK_NAME,
                ExistingPeriodicWorkPolicy.KEEP,
                request
            )
        }
    }
}
