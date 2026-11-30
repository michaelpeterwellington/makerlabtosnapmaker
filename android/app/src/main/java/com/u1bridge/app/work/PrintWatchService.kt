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
import com.u1bridge.app.jobs.LocalJob
import com.u1bridge.app.jobs.LocalState
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/**
 * Follows a running print in the background: an ongoing "Printing <name> · 42%" notification,
 * polling print_stats + virtual_sdcard every 30 s. When the print completes, is cancelled or fails,
 * it posts a normal notification that opens the job and stops. Gives up (and says so) after
 * 10 minutes without reaching the printer.
 */
class PrintWatchService : Service() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private var loop: Job? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val repo = (application as U1App).graph.repo
        val first = repo.jobs.value.firstOrNull { it.localState == LocalState.PRINTING }
        try {
            ServiceCompat.startForeground(this, ONGOING_ID, ongoing(first), fgsType())
        } catch (e: Exception) {
            Log.w(TAG, "can't run in the foreground", e)
            stopSelf()
            return START_NOT_STICKY
        }
        if (loop?.isActive != true) loop = scope.launch { watch() }
        return START_STICKY
    }

    private fun fgsType(): Int =
        if (Build.VERSION.SDK_INT >= 34) ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE
        else ServiceInfo.FOREGROUND_SERVICE_TYPE_MANIFEST

    private suspend fun watch() {
        val repo = (application as U1App).graph.repo
        var lastContact = System.currentTimeMillis()
        val watched = mutableMapOf<String, String>() // localId → name
        while (true) {
            val printing = repo.jobs.value.filter { it.localState == LocalState.PRINTING }
            printing.forEach { watched[it.localId] = it.name }
            if (printing.isEmpty() && watched.isEmpty()) break

            try {
                repo.pollPrintStatus()
                lastContact = System.currentTimeMillis()
            } catch (e: Exception) {
                if (System.currentTimeMillis() - lastContact > GIVE_UP_MS) {
                    watched.forEach { (id, name) ->
                        Notifications.notifyJob(
                            this, id, "Stopped watching: $name",
                            "Couldn't reach the printer for 10 minutes. Open the app to check the print.",
                        )
                    }
                    break
                }
            }

            // Report jobs that left PRINTING (finished, cancelled, failed).
            val iterator = watched.entries.iterator()
            while (iterator.hasNext()) {
                val (id, name) = iterator.next()
                val j = repo.get(id)
                if (j == null) { iterator.remove(); continue }
                if (j.localState != LocalState.PRINTING) {
                    iterator.remove()
                    finished(j)?.let { (title, text) -> Notifications.notifyJob(this, id, title, text) }
                }
            }

            val current = repo.jobs.value.firstOrNull { it.localState == LocalState.PRINTING }
            if (current == null && watched.isEmpty()) break
            current?.let { runCatching { NotificationManagerCompat.from(this).notify(ONGOING_ID, ongoing(it)) } }
            delay(INTERVAL_MS)
        }
        ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    private fun finished(j: LocalJob): Pair<String, String>? = when (j.localState) {
        LocalState.DONE -> "Print finished: ${j.name}" to
            (com.u1bridge.app.jobs.PlateChoices.finishedText(j, (application as U1App).graph.repo.jobs.value) ?: "Ready to take off the bed.")
        LocalState.CANCELLED -> "Print cancelled: ${j.name}" to "The printer stopped the print."
        LocalState.PRINT_FAILED -> "Print failed: ${j.name}" to (j.message ?: "The printer reported an error.")
        else -> null
    }

    private fun ongoing(j: LocalJob?): Notification {
        val title = j?.let { if (it.printState == "paused") "Paused ${it.name} · ${it.printProgress}%" else "Printing ${it.name} · ${it.printProgress}%" }
            ?: "Watching the printer"
        return NotificationCompat.Builder(this, Notifications.CHANNEL_PRINT)
            .setSmallIcon(R.drawable.ic_stat_print)
            .setContentTitle(title)
            .setContentText(j?.let { layerText(it) } ?: "Checking every 30 seconds")
            .setProgress(100, j?.printProgress ?: 0, j == null)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setCategory(NotificationCompat.CATEGORY_PROGRESS)
            .apply { j?.let { setContentIntent(Notifications.openJobIntent(this@PrintWatchService, it.localId)) } }
            .build()
    }

    private fun layerText(j: LocalJob): String {
        val total = j.printTotalLayers
        return if (j.printLayer != null && total != null) "Layer ${j.printLayer} of $total" else "Checking every 30 seconds"
    }

    override fun onDestroy() {
        scope.cancel()
        super.onDestroy()
    }

    companion object {
        private const val TAG = "PrintWatchService"
        private const val ONGOING_ID = 4343
        private const val INTERVAL_MS = 30_000L
        private const val GIVE_UP_MS = 10 * 60_000L

        /** Starts watching. Fails quietly if Android doesn't allow a foreground start right now. */
        fun start(context: Context) {
            try {
                ContextCompat.startForegroundService(context, Intent(context, PrintWatchService::class.java))
            } catch (e: Exception) {
                Log.w(TAG, "couldn't start the print watcher", e)
            }
        }
    }
}
