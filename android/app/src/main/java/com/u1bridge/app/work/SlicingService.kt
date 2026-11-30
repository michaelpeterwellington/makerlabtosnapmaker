package com.u1bridge.app.work

import android.app.Notification
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import com.u1bridge.app.R
import com.u1bridge.app.U1App
import com.u1bridge.app.local.LocalJobStore
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.FlowPreview
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.debounce
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch

/**
 * Keeps the app alive while the on-phone slicer works (reading a model, working out plate times,
 * slicing), so switching to another app or turning the screen off doesn't get the slice killed.
 * Shows an ongoing "Slicing <name>…" notification and stops itself as soon as the work is done.
 *
 * Started by [AppGraph] whenever [LocalJobStore.activity] becomes non-empty. That always follows
 * something you did in the app (opening a model, answering a question, the app reopening with
 * unfinished jobs), so the start is allowed by Android's background-start rules; if it isn't, the
 * work still runs, just without the protection.
 */
class SlicingService : Service() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var loop: Job? = null

    override fun onBind(intent: Intent?): IBinder? = null

    private val store: LocalJobStore get() = (application as U1App).graph.localSlicer.store

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        try {
            ServiceCompat.startForeground(this, ONGOING_ID, ongoing(store.activity.value), fgsType())
        } catch (e: Exception) {
            Log.w(TAG, "can't run in the foreground", e)
            stopSelf()
            return START_NOT_STICKY
        }
        if (loop?.isActive != true) loop = scope.launch { follow() }
        return START_NOT_STICKY   // after a kill, the app's restart re-runs unfinished jobs and restarts us
    }

    @OptIn(FlowPreview::class)
    private suspend fun follow() {
        // Update the notification as the work changes; stop once nothing has been running for a
        // moment (an analysis is often followed straight away by estimates or a slice).
        scope.launch {
            store.activity.collect { list ->
                if (list.isNotEmpty()) {
                    runCatching { NotificationManagerCompat.from(this@SlicingService).notify(ONGOING_ID, ongoing(list)) }
                }
            }
        }
        store.activity.debounce(IDLE_MS).first { it.isEmpty() }
        ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    private fun fgsType(): Int =
        if (Build.VERSION.SDK_INT >= 34) ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE
        else ServiceInfo.FOREGROUND_SERVICE_TYPE_MANIFEST

    private fun ongoing(list: List<LocalJobStore.Activity>): Notification {
        val top = list.firstOrNull { it.what == LocalJobStore.WORK_SLICING } ?: list.firstOrNull()
        val title = top?.let { "${it.what} ${it.jobName}…" } ?: "Slicing on this phone"
        val text = when {
            list.size > 1 -> "${list.size - 1} more waiting · keep U1 Bridge open or in the background"
            top?.what == LocalJobStore.WORK_SLICING -> "This can take a minute for big models"
            else -> "Preparing the model"
        }
        return NotificationCompat.Builder(this, Notifications.CHANNEL_TRANSFER)
            .setSmallIcon(R.drawable.ic_stat_print)
            .setContentTitle(title)
            .setContentText(text)
            .setProgress(0, 0, true)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setSilent(true)
            .setCategory(NotificationCompat.CATEGORY_PROGRESS)
            .apply { top?.let { setContentIntent(Notifications.openJobIntent(this@SlicingService, it.jobId)) } }
            .build()
    }

    override fun onTimeout(startId: Int, fgsType: Int) {
        // Not expected for specialUse services, but if the system asks, stop cleanly.
        stopSelf()
    }

    override fun onDestroy() {
        scope.cancel()
        super.onDestroy()
    }

    companion object {
        private const val TAG = "SlicingService"
        private const val ONGOING_ID = 4344
        private const val IDLE_MS = 1500L

        fun start(context: Context) {
            try {
                ContextCompat.startForegroundService(context, Intent(context, SlicingService::class.java))
            } catch (e: Exception) {
                // e.g. ForegroundServiceStartNotAllowedException when started from the background.
                Log.w(TAG, "couldn't start the slicing service; slicing continues unprotected", e)
            }
        }
    }
}
