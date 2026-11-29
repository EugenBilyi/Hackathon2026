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
            val api = HttpsJobsApi(config.server, config.token, SpeechLanguageStore(applicationContext).get())
            val sync = BackendSync(store, api)
            // The server answered but is still transcribing or summarizing: check back in a few seconds.
            var serverWorking = false
            var unreachable = false
            var reached = false
            // Deletions first: a recording removed on the phone must leave server memory too (ADR 0043).
            for (deleted in MemoryDeletes.pending(applicationContext)) {
                if (isStopped) return Result.retry()
                try {
                    api.deleteFromMemory(deleted)
                    MemoryDeletes.done(applicationContext, deleted)
                    reached = true
                } catch (_: UnauthorizedException) {
                    PhoneEvents.serverResult(applicationContext, ServerHealth.Rejected)
                    return Result.failure()
                } catch (_: IOException) {
                    unreachable = true
                }
            }
            for (sessionId in store.pendingSync()) {
                if (isStopped) return Result.retry()
                try {
                    if (sync.sync(sessionId) == null) serverWorking = true
                    reached = true
                } catch (_: UnauthorizedException) {
                    PhoneEvents.serverResult(applicationContext, ServerHealth.Rejected)
                    PhoneEvents.sessionsChanged()
                    return Result.failure()
                } catch (_: IOException) {
                    unreachable = true
                }
            }
            if (reached || unreachable) {
                PhoneEvents.serverResult(applicationContext, if (unreachable && !reached) ServerHealth.Unreachable else ServerHealth.Ok)
            }
            PhoneEvents.sessionsChanged()
            PhoneLinkService.active()?.notifyTranscriptsReady()
            // Network or server down: exponential backoff (30 s, 1 min, 2 min, ...).
            if (unreachable) return Result.retry()
            // Short recordings finish in seconds; a growing backoff would delay the text by minutes.
            if (serverWorking) schedule(applicationContext, POLL_SECONDS)
            return Result.success()
        } finally {
            store.close()
        }
    }

    companion object {
        private const val NAME = "backend-sync"

        /** Poll interval while the server is transcribing or summarizing (ADR 0044). */
        private const val POLL_SECONDS = 8L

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
