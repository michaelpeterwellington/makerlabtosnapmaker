package com.u1bridge.app.work

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.net.Uri
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.work.BackoffPolicy
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingWorkPolicy
import androidx.work.ForegroundInfo
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.OutOfQuotaPolicy
import androidx.work.WorkInfo
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import androidx.work.workDataOf
import com.u1bridge.app.MainActivity
import com.u1bridge.app.R
import com.u1bridge.app.U1App
import com.u1bridge.app.jobs.LocalState
import java.util.concurrent.TimeUnit

object Notifications {
    const val CHANNEL_TRANSFER = "transfer"
    const val CHANNEL_JOBS = "jobs"
    const val CHANNEL_PRINT = "print"

    fun createChannels(context: Context) {
        val nm = context.getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(
            NotificationChannel(CHANNEL_TRANSFER, "Sending to printer", NotificationManager.IMPORTANCE_LOW)
        )
        nm.createNotificationChannel(
            NotificationChannel(CHANNEL_JOBS, "Job updates", NotificationManager.IMPORTANCE_DEFAULT)
        )
        nm.createNotificationChannel(
            NotificationChannel(CHANNEL_PRINT, "Print progress", NotificationManager.IMPORTANCE_LOW)
        )
    }

    fun openJobIntent(context: Context, jobId: String): PendingIntent {
        val intent = Intent(Intent.ACTION_VIEW, Uri.parse("u1bridge://job/$jobId"), context, MainActivity::class.java)
        return PendingIntent.getActivity(
            context, jobId.hashCode(), intent, PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
    }

    fun notifyJob(context: Context, jobId: String, title: String, text: String) {
        val n = NotificationCompat.Builder(context, CHANNEL_JOBS)
            .setSmallIcon(R.drawable.ic_stat_print)
            .setContentTitle(title)
            .setContentText(text)
            .setContentIntent(openJobIntent(context, jobId))
            .setAutoCancel(true)
            .build()
        runCatching { NotificationManagerCompat.from(context).notify(jobId.hashCode(), n) } // no permission → silently skip
    }

    /** Remove a job's notification, e.g. "confirm the bed is clear" once the print has started. */
    fun clearJob(context: Context, jobId: String) {
        runCatching { NotificationManagerCompat.from(context).cancel(jobId.hashCode()) }
    }
}

/** Background poll of one backend job, with exponential backoff, until it leaves analysing/queued/slicing. */
class PollWorker(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {
    override suspend fun doWork(): Result {
        val id = inputData.getString(KEY_ID) ?: return Result.failure()
        if (runAttemptCount > MAX_ATTEMPTS) return Result.success()
        val repo = (applicationContext as U1App).graph.repo
        val job = try {
            repo.refresh(id)
        } catch (e: Exception) {
            return Result.retry()
        }
        return if (job?.needsBackend == true) Result.retry() else Result.success()
    }

    companion object {
        private const val KEY_ID = "local_id"
        private const val MAX_ATTEMPTS = 30

        /** [network] = false for jobs sliced on the phone: they progress without a connection. */
        fun enqueue(context: Context, localId: String, network: Boolean = true) {
            val req = OneTimeWorkRequestBuilder<PollWorker>()
                .setInputData(workDataOf(KEY_ID to localId))
                .setConstraints(Constraints.Builder().setRequiredNetworkType(if (network) NetworkType.CONNECTED else NetworkType.NOT_REQUIRED).build())
                .setInitialDelay(5, TimeUnit.SECONDS)
                .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, 10, TimeUnit.SECONDS)
                .build()
            WorkManager.getInstance(context).enqueueUniqueWork("poll-$localId", ExistingWorkPolicy.KEEP, req)
        }

        fun cancel(context: Context, localId: String) {
            WorkManager.getInstance(context).cancelUniqueWork("poll-$localId")
        }
    }
}

/** Expedited, foreground: download the G-code from the backend and upload it to the printer. */
class UploadWorker(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {
    private val localId get() = inputData.getString(KEY_ID).orEmpty()

    private fun info(text: String, percent: Int): ForegroundInfo {
        val name = (applicationContext as U1App).graph.repo.get(localId)?.name ?: "Print job"
        val n = NotificationCompat.Builder(applicationContext, Notifications.CHANNEL_TRANSFER)
            .setSmallIcon(R.drawable.ic_stat_print)
            .setContentTitle(name)
            .setContentText(text)
            .setOnlyAlertOnce(true)
            .setOngoing(true)
            .setProgress(100, percent, percent <= 0)
            .setContentIntent(Notifications.openJobIntent(applicationContext, localId))
            .build()
        return ForegroundInfo(NOTIFICATION_ID, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
    }

    override suspend fun getForegroundInfo(): ForegroundInfo = info("Preparing…", 0)

    override suspend fun doWork(): Result {
        val repo = (applicationContext as U1App).graph.repo
        runCatching { setForeground(info("Sending to printer…", 0)) }
        return try {
            repo.performUpload(localId) { phase, pct ->
                val text = if (phase == "download") "Downloading G-code… $pct%" else "Sending to printer… $pct%"
                if (pct % 5 == 0) setForegroundAsync(info(text, pct))
            }
            val j = repo.get(localId)
            if (j != null) {
                val text = when (j.localState) {
                    LocalState.PRINTING -> "Printing started."
                    else -> j.message ?: "On printer: confirm the bed is clear, then start."
                }
                Notifications.notifyJob(applicationContext, localId, j.name, text)
            }
            Result.success()
        } catch (e: Exception) {
            repo.get(localId)?.let { Notifications.notifyJob(applicationContext, localId, it.name, "Sending failed: ${e.message}") }
            Result.failure()
        }
    }

    companion object {
        private const val KEY_ID = "local_id"
        private const val NOTIFICATION_ID = 4242

        private fun name(localId: String) = "upload-$localId"

        fun enqueue(context: Context, localId: String) {
            val req = OneTimeWorkRequestBuilder<UploadWorker>()
                .setInputData(workDataOf(KEY_ID to localId))
                .setExpedited(OutOfQuotaPolicy.RUN_AS_NON_EXPEDITED_WORK_REQUEST)
                .setConstraints(Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build())
                .build()
            WorkManager.getInstance(context).enqueueUniqueWork(name(localId), ExistingWorkPolicy.REPLACE, req)
        }

        fun cancel(context: Context, localId: String) {
            WorkManager.getInstance(context).cancelUniqueWork(name(localId))
        }

        fun isActive(context: Context, localId: String): Boolean = runCatching {
            WorkManager.getInstance(context).getWorkInfosForUniqueWork(name(localId)).get()
                .any { it.state == WorkInfo.State.RUNNING || it.state == WorkInfo.State.ENQUEUED }
        }.getOrDefault(false)
    }
}
