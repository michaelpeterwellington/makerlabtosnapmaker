package com.u1bridge.app.ui

import android.app.Application
import android.net.Uri
import android.provider.OpenableColumns
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.u1bridge.app.U1App
import com.u1bridge.app.backend.Answers
import com.u1bridge.app.capture.ThreeMf
import com.u1bridge.app.data.AppSettings
import com.u1bridge.app.jobs.StartCheck
import com.u1bridge.app.printer.PrintStatus
import com.u1bridge.app.printer.ServerInfo
import com.u1bridge.app.printer.Spool
import com.u1bridge.app.printer.StartToggles
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File

enum class Tab(val title: String) { JOBS("Jobs"), BROWSE("MakerWorld"), PRINTER("Printer"), SETTINGS("Settings") }

data class PrinterUi(
    val loading: Boolean = false,
    val info: ServerInfo? = null,
    val spools: List<Spool> = emptyList(),
    val status: PrintStatus? = null,
    val error: String? = null,
    val readAt: Long? = null,
)

class MainViewModel(app: Application) : AndroidViewModel(app) {
    private val graph = (app as U1App).graph
    val repo = graph.repo
    val jobs = repo.jobs
    val settings: StateFlow<AppSettings> = graph.settings.settings

    var tab by mutableStateOf(Tab.JOBS)
    var openJobId by mutableStateOf<String?>(null)
        private set
    var pollError by mutableStateOf<String?>(null)
        private set

    private val _printer = MutableStateFlow(PrinterUi())
    val printer: StateFlow<PrinterUi> = _printer.asStateFlow()

    private val _messages = Channel<String>(Channel.BUFFERED)
    val messages = _messages.receiveAsFlow()

    fun toast(msg: String) { _messages.trySend(msg) }

    fun openJob(localId: String) {
        tab = Tab.JOBS
        openJobId = localId
        pollError = null
    }

    fun closeJob() { openJobId = null }

    /** Deep link u1bridge://job/<id>: the id may be the backend id or the local id. */
    fun openJobByAnyId(id: String) {
        val j = repo.find(id)
        if (j != null) openJob(j.localId) else { tab = Tab.JOBS; toast("That job isn't on this phone.") }
    }

    private fun launchAction(failPrefix: String = "", block: suspend () -> Unit) {
        viewModelScope.launch {
            try { block() } catch (e: Exception) { toast(failPrefix + (e.message ?: "Something went wrong.")) }
        }
    }

    // ------------------------------------------------------------ jobs

    suspend fun refreshJob(localId: String) {
        try {
            repo.refresh(localId)
            pollError = null
        } catch (e: Exception) {
            pollError = e.message
        }
    }

    fun refreshAll() = launchAction {
        jobs.value.filter { it.needsBackend || it.backend?.state == "needs_input" }.forEach { repo.refresh(it.localId) }
        if (jobs.value.any { it.localState == com.u1bridge.app.jobs.LocalState.PRINTING }) repo.pollPrintStatus()
        toast("Up to date")
    }

    fun answer(localId: String, answers: Answers, onDone: () -> Unit = {}) {
        viewModelScope.launch {
            try { repo.answer(localId, answers) } catch (e: Exception) { toast(e.message ?: "Couldn't send the answers.") } finally { onDone() }
        }
    }

    fun answerWithNewPrinterState(localId: String) = launchAction {
        repo.answerWithNewPrinterState(localId)
        toast("Read the toolheads again")
    }

    fun send(localId: String) = repo.sendToPrinter(localId)

    suspend fun checkStart(localId: String): StartCheck = repo.checkStart(localId)

    /** Throws on failure so the confirm sheet can show why. */
    suspend fun start(localId: String, toggles: StartToggles) {
        repo.startPrint(localId, toggles)
        toast("Print started")
    }

    suspend fun pollPrint() {
        val st = repo.pollPrintStatus()
        _printer.value = _printer.value.copy(status = st, error = null)
    }

    fun pause() = launchAction { repo.pause(); pollPrint() }
    fun resume() = launchAction { repo.resume(); pollPrint() }

    fun cancelPrint(localId: String?) = launchAction {
        if (localId != null) repo.cancelPrint(localId) else graph.printer.cancel()
        toast("Print cancelled")
        runCatching { pollPrint() }
    }

    fun sliceAgain(localId: String) = repo.sliceAgain(localId)

    fun cancelJob(localId: String) {
        repo.cancelJob(localId)
        toast("Job cancelled")
    }

    fun deleteJob(localId: String) {
        repo.deleteJob(localId)
        if (openJobId == localId) openJobId = null
        toast("Job deleted")
    }

    suspend fun log(localId: String): String = repo.log(localId)

    suspend fun platePreview(localId: String, plate: Int): String? = runCatching { repo.platePreview(localId, plate) }.getOrNull()

    fun choosePlates(localId: String, q: com.u1bridge.app.backend.Question, choice: com.u1bridge.app.jobs.PlateChoice, onDone: () -> Unit) {
        viewModelScope.launch {
            try {
                repo.choosePlates(localId, q, choice)
                val extra = com.u1bridge.app.jobs.PlateChoices.plan(choice, q).extras.size
                if (extra > 0) toast("Added $extra more job${if (extra > 1) "s" else ""} for the other plates")
            } catch (e: Exception) {
                toast(e.message ?: "Couldn't send your choice.")
            } finally { onDone() }
        }
    }

    // ------------------------------------------------------------ printer

    fun refreshPrinter(announce: Boolean = false) {
        viewModelScope.launch {
            _printer.value = _printer.value.copy(loading = true)
            try {
                val info = graph.printer.serverInfo()
                val spools = graph.printer.readSpools().spools
                val status = runCatching { repo.pollPrintStatus() }.getOrNull()
                _printer.value = PrinterUi(false, info, spools, status, null, System.currentTimeMillis())
                if (announce) toast("Read ${spools.size} toolheads from the printer")
            } catch (e: Exception) {
                _printer.value = _printer.value.copy(loading = false, error = e.message)
            }
        }
    }

    // ------------------------------------------------------------ settings

    fun updateSettings(transform: (AppSettings) -> AppSettings) = graph.settings.update(transform)

    /**
     * Local: is the built-in slicer engine there, and do the profiles load? Remote: /v1/health has no
     * auth, so also make one authenticated call (404 means the secret was accepted).
     */
    fun testServer() {
        viewModelScope.launch {
            try {
                if (settings.value.sliceLocally) {
                    val h = graph.slicer.local.health()
                    toast(
                        if (h.ok) "Slicer on this phone: ${h.slicer} · profiles ${h.profiles ?: "missing"}"
                        else "This build has no slicer engine yet (profiles ${h.profiles ?: "missing"}). Use the remote backend for now."
                    )
                } else {
                    val h = graph.slicer.remote.health()
                    graph.slicer.remote.checkSecret()
                    toast("Server OK${h.slicer?.let { " · $it" } ?: ""} · secret accepted")
                }
            } catch (e: Exception) {
                toast("Server: ${e.message}")
            }
        }
    }

    fun testPrinter() = launchAction("Printer: ") {
        val info = graph.printer.serverInfo()
        toast(if (info.ready) "Printer OK · Klipper ready" else "Printer reachable · Klipper is ${info.klippyState}")
    }

    // ------------------------------------------------------------ share / open-with

    fun importUri(uri: Uri) {
        viewModelScope.launch {
            val ctx = getApplication<Application>()
            try {
                val (tmp, name) = withContext(Dispatchers.IO) {
                    val name = ctx.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)
                        ?.use { c -> if (c.moveToFirst()) c.getString(0) else null }
                        ?: uri.lastPathSegment?.substringAfterLast('/')
                        ?: "model.3mf"
                    val tmp = File(ctx.cacheDir, "shared-${System.currentTimeMillis()}.tmp")
                    ctx.contentResolver.openInputStream(uri)?.use { input ->
                        tmp.outputStream().use { input.copyTo(it) }
                    } ?: throw IllegalStateException("Couldn't open the shared file.")
                    tmp to name
                }
                val result = withContext(Dispatchers.IO) { ThreeMf.validate(tmp) }
                if (result != ThreeMf.Result.Ok) {
                    tmp.delete()
                    toast(ThreeMf.message(result))
                    return@launch
                }
                val localId = repo.importFile(tmp, name, source = "Shared from Files")
                openJob(localId)
            } catch (e: Exception) {
                toast(e.message ?: "Couldn't read the shared file.")
            }
        }
    }
}
