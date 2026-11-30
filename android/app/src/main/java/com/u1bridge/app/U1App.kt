package com.u1bridge.app

import android.app.Application
import com.u1bridge.app.backend.BackendClient
import com.u1bridge.app.data.SettingsRepository
import com.u1bridge.app.jobs.JobRepository
import com.u1bridge.app.jobs.JobStore
import com.u1bridge.app.local.AndroidPngCodec
import com.u1bridge.app.local.AssetProfileSource
import com.u1bridge.app.local.LocalJobStore
import com.u1bridge.app.local.LocalSliceService
import com.u1bridge.app.local.engine.SlicerEngines
import com.u1bridge.app.slice.RemoteSliceService
import com.u1bridge.app.slice.SwitchingSliceService
import java.io.File
import com.u1bridge.app.printer.PrinterClient
import com.u1bridge.app.work.Notifications
import com.u1bridge.app.work.SlicingService
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import okhttp3.OkHttpClient

/** Hand-wired singletons; small enough not to need a DI framework. */
class AppGraph(app: Application) {
    val appScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    val http: OkHttpClient = OkHttpClient.Builder().build()
    val settings = SettingsRepository(app)
    private val store = JobStore(app.filesDir)
    val backend = BackendClient(http) { settings.current.backendConfig }
    val printer = PrinterClient(http) { settings.current.printerConfig }
    val engines = SlicerEngines(app) { settings.current.useFakeSlicer }

    /** The on-phone slicer; created on first use (reloads unfinished jobs from files/slicer). */
    val localSlicer: LocalSliceService by lazy {
        val store = LocalJobStore(
            root = File(app.filesDir, "slicer"),
            profileSource = AssetProfileSource(app.assets),
            engineProvider = engines::current,
            codec = AndroidPngCodec,
            onEvent = { job -> onLocalJobEvent(app, job) },
        )
        // Foreground service while the slicer works, so it survives the app going to the background.
        appScope.launch {
            store.activity.map { it.isNotEmpty() }.distinctUntilChanged().collect { busy ->
                if (busy) SlicingService.start(app)
            }
        }
        LocalSliceService(store)
    }
    val slicer = SwitchingSliceService(RemoteSliceService(backend), { localSlicer }, settings)
    val repo = JobRepository(app, store, settings, slicer, printer, appScope)

    /** What ntfy did for the backend: a notification when a local job needs you, is sliced or failed. */
    private fun onLocalJobEvent(app: Application, job: com.u1bridge.app.backend.Job) {
        val text = LocalJobStore.notificationText(job) ?: return
        val local = repo.find(job.id) ?: return
        Notifications.notifyJob(app, local.localId, local.name, text)
    }
}

class U1App : Application() {
    lateinit var graph: AppGraph
        private set

    override fun onCreate() {
        super.onCreate()
        graph = AppGraph(this)
        Notifications.createChannels(this)
        graph.repo.reconcileOnStartup()
    }
}
