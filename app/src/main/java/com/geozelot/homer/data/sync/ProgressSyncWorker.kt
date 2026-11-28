package com.geozelot.homer.data.sync

import android.content.Context
import androidx.hilt.work.HiltWorker
import androidx.work.BackoffPolicy
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import dagger.assisted.Assisted
import dagger.assisted.AssistedInject
import java.util.concurrent.TimeUnit

/**
 * Delivers listening progress that could not be sent when it happened.
 *
 * Every push used to be a single attempt. Listening in airplane mode skipped it ("offline"), a
 * server error swallowed it, and nothing asked again until the next pause or the next time Homer
 * went to the background — so a book finished on a flight reached the other devices only if Homer
 * happened to be used again afterwards, and a pause during a server outage never reached them.
 *
 * This is the "asked again": scheduled whenever a push could not happen while there was something
 * to push, it waits for a connection, survives Homer being closed, and retries with growing pauses
 * until the server takes it.
 */
@HiltWorker
class ProgressSyncWorker @AssistedInject constructor(
    @Assisted appContext: Context,
    @Assisted params: WorkerParameters,
    private val homerSync: HomerSyncRepository,
) : CoroutineWorker(appContext, params) {

    override suspend fun doWork(): Result = when (homerSync.sync(force = true)) {
        HomerSyncRepository.SyncOutcome.OFFLINE,
        HomerSyncRepository.SyncOutcome.FAILED,
        -> Result.retry()

        else -> Result.success()
    }

    companion object {
        private const val WORK_NAME = "progress-sync"

        /** Queues a delivery for when there is a connection. One at a time; a queued one is kept. */
        fun schedule(context: Context) {
            val request = OneTimeWorkRequestBuilder<ProgressSyncWorker>()
                .setConstraints(Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build())
                .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, BACKOFF_SECONDS, TimeUnit.SECONDS)
                .build()
            WorkManager.getInstance(context).enqueueUniqueWork(WORK_NAME, ExistingWorkPolicy.KEEP, request)
        }

        /** WorkManager's floor is 10 s; half a minute first, then doubling, for a server that is down. */
        private const val BACKOFF_SECONDS = 30L
    }
}
