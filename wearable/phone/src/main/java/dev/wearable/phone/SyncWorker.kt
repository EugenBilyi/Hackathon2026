package dev.wearable.phone

import android.content.Context
import androidx.work.BackoffPolicy
import androidx.work.Constraints
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequest
import androidx.work.WorkManager
import androidx.work.Worker
import androidx.work.WorkerParameters
import java.io.IOException
import java.util.concurrent.TimeUnit

/** Uploads ready sessions and fetches results whenever the network is available. */
internal class SyncWorker(context: Context, parameters: WorkerParameters) : Worker(context, parameters) {
    override fun doWork(): Result {
        val config = ServerConfigStore(applicationContext).get() ?: return Result.success()
        val store = PhoneQueueStore(applicationContext)
        try {
            val sync = BackendSync(store, HttpsJobsApi(config.server, config.token, SpeechLanguageStore(applicationContext).get()))
            var pending = false
            var summaryPending = false
            var unreachable = false
            var reached = false
            for (sessionId in store.pendingSync()) {
                if (isStopped) return Result.retry()
                try {
                    if (sync.sync(sessionId) == null) {
                        // Transcript already shown; only the summary is missing: check back soon.
                        if (store.enrichment(sessionId)?.first == BackendSync.PENDING) summaryPending = true else pending = true
                    }
                    reached = true
                } catch (_: UnauthorizedException) {
                    PhoneEvents.serverResult(applicationContext, ServerHealth.Rejected)
                    PhoneEvents.sessionsChanged()
                    return Result.failure()
                } catch (_: IOException) {
                    pending = true
                    unreachable = true
                }
            }
            if (reached || unreachable) {
                PhoneEvents.serverResult(applicationContext, if (unreachable && !reached) ServerHealth.Unreachable else ServerHealth.Ok)
            }
            PhoneEvents.sessionsChanged()
            PhoneLinkService.active()?.notifyTranscriptsReady()
            if (summaryPending && !pending) {
                schedule(applicationContext, SUMMARY_POLL_SECONDS)
                return Result.success()
            }
            return if (pending || summaryPending) Result.retry() else Result.success()
        } finally {
            store.close()
        }
    }

    companion object {
        private const val NAME = "backend-sync"

        private const val SUMMARY_POLL_SECONDS = 8L

        fun schedule(context: Context, delaySeconds: Long = 0) {
            val request = OneTimeWorkRequest.Builder(SyncWorker::class.java)
                .setInitialDelay(delaySeconds, TimeUnit.SECONDS)
                .setConstraints(Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build())
                .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, 30, TimeUnit.SECONDS)
                .build()
            WorkManager.getInstance(context).enqueueUniqueWork(NAME, ExistingWorkPolicy.APPEND_OR_REPLACE, request)
        }
    }
}
