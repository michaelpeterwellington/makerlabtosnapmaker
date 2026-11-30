package com.u1bridge.app.jobs

import android.content.Context
import android.util.Log
import com.u1bridge.app.backend.Answers
import com.u1bridge.app.backend.BackendException
import com.u1bridge.app.backend.Job
import com.u1bridge.app.backend.JobOptions
import com.u1bridge.app.data.SettingsRepository
import com.u1bridge.app.printer.PrintStatus
import com.u1bridge.app.printer.PrinterClient
import com.u1bridge.app.printer.PrinterException
import com.u1bridge.app.printer.SnapshotCompare
import com.u1bridge.app.printer.SpoolChange
import com.u1bridge.app.printer.Spool
import com.u1bridge.app.printer.StartPrint
import com.u1bridge.app.printer.StartResponse
import com.u1bridge.app.printer.StartToggles
import com.u1bridge.app.work.PollWorker
import com.u1bridge.app.work.UploadWorker
import com.u1bridge.app.slice.SliceService
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.util.UUID

/** Result of re-reading the printer just before a start. */
data class StartCheck(
    val status: PrintStatus? = null,
    val spools: List<Spool> = emptyList(),
    val changes: List<SpoolChange> = emptyList(),
    val error: String? = null,
) {
    val busy: Boolean get() = status?.isBusy == true
    val ok: Boolean get() = error == null && !busy && changes.isEmpty()
}

class StartBlockedException(message: String, val check: StartCheck) : Exception(message)

/** Owns the job pipeline: submit → poll → answer → upload → start → follow the print. */
class JobRepository(
    private val context: Context,
    private val store: JobStore,
    private val settings: SettingsRepository,
    private val backend: SliceService,
    private val printer: PrinterClient,
    private val scope: CoroutineScope,
) {
    val jobs = store.jobs
    private val modelsDir = File(context.filesDir, "models").apply { mkdirs() }
    private val thumbsDir = File(context.filesDir, "thumbs").apply { mkdirs() }
    private val gcodeDir = File(context.filesDir, "gcode").apply { mkdirs() }
    private val fetchingPreview = java.util.Collections.synchronizedSet(HashSet<String>())
    private val savingSliced = java.util.Collections.synchronizedSet(mutableSetOf<String>())

    fun get(localId: String) = store.get(localId)
    fun find(id: String) = store.find(id)

    // ---------------------------------------------------------------- create / submit

    /** Takes ownership of a validated 3MF and starts a job for it. Returns the local id. */
    fun importFile(validatedFile: File, fileName: String, source: String, modelUrl: String? = null): String {
        val localId = UUID.randomUUID().toString()
        val dest = File(modelsDir, "$localId.3mf")
        if (!validatedFile.renameTo(dest)) {
            validatedFile.copyTo(dest, overwrite = true)
            validatedFile.delete()
        }
        store.add(
            LocalJob(
                localId = localId,
                name = com.u1bridge.app.capture.ThreeMf.jobName(fileName),
                source = source,
                createdAt = System.currentTimeMillis(),
                fileName = if (fileName.lowercase().endsWith(".3mf")) fileName else "$fileName.3mf",
                localFilePath = dest.absolutePath,
                fileBytes = dest.length(),
                modelUrl = modelUrl,
                localState = LocalState.SUBMITTING,
            )
        )
        scope.launch { submit(localId) }
        return localId
    }

    /** Reads the printer and posts the job (also used by "Slice again" with the same file). */
    suspend fun submit(localId: String) {
        val j = store.get(localId) ?: return
        val file = j.localFilePath?.let(::File)
        if (file == null || !file.exists()) {
            store.update(localId) { it.copy(localState = LocalState.SUBMIT_FAILED, message = "The original 3MF is gone. Download it again.") }
            return
        }
        val oldBackendId = j.backendId
        store.update(localId) { it.copy(localState = LocalState.SUBMITTING, message = null) }
        try {
            val reading = printer.readSpools()
            val job = backend.createJob(file, j.fileName, reading.printerState, JobOptions(settings.current.keepCreatorSettings, plates = j.plates, combine = j.combine))
            j.thumbnailPath?.let { File(it).delete() }
            j.gcodePath?.let { File(it).delete() }
            store.update(localId) {
                it.copy(
                    backendId = job.id, backend = job, localState = LocalState.NONE, message = null,
                    spoolsAtSubmit = reading.spools, uploadedFilename = null, uploadPhase = null, uploadProgress = 0,
                    printState = null, printProgress = 0, printLayer = null, printTotalLayers = null,
                    startedAt = null, finishedAt = null, thumbnailPath = null, gcodePath = null,
                )
            }
            if (oldBackendId != null && oldBackendId != job.id) runCatching { backend.delete(oldBackendId) }
            afterBackendUpdate(localId, job)
        } catch (e: Exception) {
            Log.w(TAG, "submit failed", e)
            store.update(localId) { it.copy(localState = LocalState.SUBMIT_FAILED, message = e.message ?: "Couldn't start the job.") }
        }
    }

    fun sliceAgain(localId: String) {
        scope.launch { submit(localId) }
    }

    // ---------------------------------------------------------------- polling

    /** Fetches the backend job once. Returns the updated local job. */
    suspend fun refresh(localId: String): LocalJob? {
        val j = store.get(localId) ?: return null
        val id = j.backendId ?: return j
        if (j.localState != LocalState.NONE) return j
        // After sliced (with files saved), failed or rejected the backend has nothing more for us.
        if (j.backend != null && !j.needsBackend && j.backend.state != Job.NEEDS_INPUT) return j
        return try {
            val job = backend.getJob(id)
            val changed = job != j.backend
            val updated = if (changed) store.update(localId) { it.copy(backend = job) } else j
            afterBackendUpdate(localId, job)
            updated
        } catch (e: BackendException) {
            if (e.isGone && j.gcodePath != null) {
                j // sliced and saved locally: the backend forgetting the job is fine
            } else if (e.isGone) {
                store.update(localId) {
                    it.copy(localState = LocalState.EXPIRED, message = if (backend.isLocal(id)) "This job expired on the phone. Slice it again to continue." else "The server no longer has this job. Slice it again to continue.")
                }
            } else throw e
        }
    }

    private suspend fun afterBackendUpdate(localId: String, job: Job) {
        if (job.isWorking) PollWorker.enqueue(context, localId, network = !backend.isLocal(job.id))
        var j = store.get(localId) ?: return
        if (j.thumbnailPath == null && job.state == Job.SLICED) {
            runCatching {
                backend.thumbnail(job.id)?.let { bytes ->
                    val f = File(thumbsDir, "$localId-${job.id}.png")
                    withContext(Dispatchers.IO) { f.writeBytes(bytes) }
                    store.update(localId) { it.copy(thumbnailPath = f.absolutePath) }
                }
            }
        }
        j = store.get(localId) ?: return
        // Before plates are chosen, show the first plate's preview as the job's picture.
        val choose = job.questions.firstOrNull { it.kind == com.u1bridge.app.backend.Question.CHOOSE_PLATES }
        val firstPlate = choose?.plates?.minOfOrNull { it.plate }
        if (firstPlate != null && j.platePreviewPath == null) {
            platePreviewOrNull(localId, firstPlate)?.let { p -> store.update(localId) { it.copy(platePreviewPath = p) } }
            j = store.get(localId) ?: return
        }
        // Single-plate projects never ask which plate to print, so fetch their plate picture here
        // (once the project is read); otherwise the job shows colour dots until it is sliced.
        if (firstPlate == null && j.platePreviewPath == null && j.thumbnailPath == null && job.analysis != null &&
            job.state != Job.FAILED && fetchingPreview.add(localId)) {
            val plate = j.plates?.firstOrNull() ?: 1
            scope.launch {
                try {
                    platePreviewOrNull(localId, plate)?.let { p ->
                        store.update(localId) { if (it.platePreviewPath == null) it.copy(platePreviewPath = p) else it }
                    }
                } finally { fetchingPreview.remove(localId) }
            }
        }
        if (job.state == Job.SLICED && j.gcodePath == null) {
            try {
                saveSlicedFiles(localId, job)
            } catch (e: Exception) {
                Log.w(TAG, "couldn't save the G-code yet", e)
                PollWorker.enqueue(context, localId, network = !backend.isLocal(job.id)) // retried with backoff
            }
        }
    }

    /** Downloads the G-code as soon as the job is sliced, so nothing later depends on the backend. */
    private suspend fun saveSlicedFiles(localId: String, job: Job) {
        if (!savingSliced.add(localId)) return
        try {
            val dest = File(gcodeDir, "$localId-${job.id}.gcode")
            backend.downloadGcode(job.id, dest) { _, _ -> }
            store.update(localId) { if (it.backendId == job.id) it.copy(gcodePath = dest.absolutePath) else it }
        } finally {
            savingSliced.remove(localId)
        }
    }

    // ---------------------------------------------------------------- answers

    suspend fun answer(localId: String, answers: Answers) {
        val j = store.get(localId) ?: return
        val id = j.backendId ?: return
        val job = backend.answer(id, answers)
        store.update(localId) { it.copy(backend = job) }
        afterBackendUpdate(localId, job)
    }

    /** "I loaded it · refresh": re-read the spools and re-plan with them. */
    suspend fun answerWithNewPrinterState(localId: String) {
        val reading = printer.readSpools()
        answer(localId, Answers(printer = reading.printerState, keepCreatorSettings = settings.current.keepCreatorSettings))
        store.update(localId) { it.copy(spoolsAtSubmit = reading.spools) }
    }

    // ---------------------------------------------------------------- upload

    fun sendToPrinter(localId: String) {
        store.update(localId) {
            val local = it.gcodePath?.let { p -> File(p).exists() } == true
            it.copy(localState = LocalState.UPLOADING, uploadPhase = if (local) "upload" else "download", uploadProgress = 0, message = null)
        }
        UploadWorker.enqueue(context, localId)
    }

    /** Runs inside [UploadWorker]: download the G-code, upload it with print=false, optionally start. */
    suspend fun performUpload(localId: String, onProgress: (phase: String, percent: Int) -> Unit) {
        val j = store.get(localId) ?: return
        val result = j.backend?.result
        val backendId = j.backendId
        if (result == null || backendId == null) {
            store.update(localId) { it.copy(localState = LocalState.UPLOAD_FAILED, message = "This job has no G-code yet.") }
            return
        }
        val local = j.gcodePath?.let(::File)?.takeIf { it.exists() && it.length() > 0 }
        val dest = local ?: File(gcodeDir, "$localId-$backendId.gcode")
        var lastPct = -1
        fun report(phase: String, done: Long, total: Long) {
            val t = if (total > 0) total else (result.gcodeBytes ?: 0L)
            val pct = if (t > 0) ((done * 100) / t).toInt().coerceIn(0, 100) else 0
            if (pct != lastPct) {
                lastPct = pct
                store.update(localId, persist = false) { it.copy(uploadPhase = phase, uploadProgress = pct) }
                onProgress(phase, pct)
            }
        }
        try {
            if (local == null) {
                backend.downloadGcode(backendId, dest) { d, t -> report("download", d, t) }
                store.update(localId) { it.copy(gcodePath = dest.absolutePath) }
            }
            lastPct = -1
            val path = printer.upload(dest, result.gcodeName) { s, t -> report("upload", s, t) }
            store.update(localId) {
                it.copy(localState = LocalState.ON_PRINTER, uploadedFilename = path, uploadPhase = null, uploadProgress = 100, message = null)
            }
        } catch (e: Exception) {
            Log.w(TAG, "upload failed", e)
            val msg = if (e is BackendException && e.isGone) "The server no longer has the G-code. Slice again." else e.message
            store.update(localId) { it.copy(localState = LocalState.UPLOAD_FAILED, uploadPhase = null, message = msg ?: "Sending failed.") }
            throw e
        } finally {
            File(dest.parentFile, dest.name + ".part").delete()
        }
        // Plates of a multi-plate project each need their own "bed is clear" confirmation.
        if (settings.current.startImmediately && store.get(localId)?.groupId == null) {
            val startOptions = store.get(localId)?.backend?.result?.startOptions
            try {
                startPrint(localId, StartPrint.defaultToggles(startOptions, settings.current.bedLevelDefault))
            } catch (e: Exception) {
                store.update(localId) { it.copy(message = "Not started automatically: ${e.message}") }
            }
        }
    }

    // ---------------------------------------------------------------- start

    /** Re-reads the printer: busy? spools changed since the plan? */
    suspend fun checkStart(localId: String): StartCheck {
        val j = store.get(localId) ?: return StartCheck(error = "Unknown job.")
        return try {
            val status = printer.status()
            val reading = printer.readSpools()
            val plan = j.backend?.plan
            val changes = SnapshotCompare.compare(
                plan?.toolheadsSnapshot.orEmpty(), reading.spools, j.backend?.result?.toolheadsUsed.orEmpty(),
            )
            StartCheck(status = status, spools = reading.spools, changes = changes)
        } catch (e: Exception) {
            StartCheck(error = e.message ?: "Couldn't read the printer.")
        }
    }

    suspend fun startPrint(localId: String, toggles: StartToggles) {
        val j = store.get(localId) ?: return
        val path = j.uploadedFilename ?: throw PrinterException("The file isn't on the printer yet.")
        val check = checkStart(localId)
        when {
            check.error != null -> throw StartBlockedException(check.error, check)
            check.busy -> throw StartBlockedException("The printer is busy.", check)
            check.changes.isNotEmpty() -> throw StartBlockedException("The loaded filaments changed. Slice again.", check)
        }
        store.update(localId) { it.copy(localState = LocalState.STARTING, message = null) }
        val response = try {
            printer.startLocalPrint(path, j.backend?.result?.startOptions, toggles)
        } catch (e: PrinterException) {
            // The request may have arrived even though the reply didn't: check before calling it a failure.
            val st = runCatching { printer.status() }.getOrNull()
            if (st != null && st.isBusy && st.filename == path) StartResponse.Success("Print started", path)
            else {
                store.update(localId) { it.copy(localState = LocalState.ON_PRINTER, message = e.message) }
                throw e
            }
        }
        when (response) {
            is StartResponse.Success -> store.update(localId) {
                it.copy(
                    localState = LocalState.PRINTING, printState = "printing", printProgress = 0, printLayer = null,
                    printTotalLayers = it.backend?.result?.layerCount, startedAt = System.currentTimeMillis(), message = null,
                )
            }.also {
                com.u1bridge.app.work.Notifications.clearJob(context, localId)
                com.u1bridge.app.work.PrintWatchService.start(context)
            }
            is StartResponse.Failure -> {
                store.update(localId) { it.copy(localState = LocalState.ON_PRINTER, message = response.message) }
                throw PrinterException(response.message)
            }
        }
    }

    // ---------------------------------------------------------------- printing

    /** Reads print status once and updates the printing job it belongs to. */
    suspend fun pollPrintStatus(): PrintStatus {
        val st = printer.status()
        val target = store.jobs.value.firstOrNull {
            it.localState == LocalState.PRINTING && it.uploadedFilename != null && it.uploadedFilename == st.filename
        } ?: return st
        val now = System.currentTimeMillis()
        store.update(target.localId, persist = st.state !in setOf("printing", "paused")) {
            when (st.state) {
                "printing", "paused" -> it.copy(
                    printState = st.state, printProgress = st.percent,
                    printLayer = st.currentLayer, printTotalLayers = st.totalLayer ?: it.printTotalLayers,
                )
                "complete" -> it.copy(localState = LocalState.DONE, printProgress = 100, printState = st.state, finishedAt = now)
                "cancelled" -> it.copy(localState = LocalState.CANCELLED, printState = st.state, finishedAt = now)
                "error" -> it.copy(localState = LocalState.PRINT_FAILED, printState = st.state, finishedAt = now,
                    message = st.message ?: "The printer reported an error.")
                else -> it
            }
        }
        return st
    }

    suspend fun pause() = printer.pause()
    suspend fun resume() = printer.resume()

    suspend fun cancelPrint(localId: String) {
        printer.cancel()
        store.update(localId) { it.copy(localState = LocalState.CANCELLED, finishedAt = System.currentTimeMillis()) }
    }

    // ---------------------------------------------------------------- housekeeping

    fun cancelJob(localId: String) {
        UploadWorker.cancel(context, localId)
        PollWorker.cancel(context, localId)
        store.update(localId) { it.copy(localState = LocalState.CANCELLED, uploadPhase = null) }
    }

    fun deleteJob(localId: String) {
        val j = store.get(localId) ?: return
        UploadWorker.cancel(context, localId)
        PollWorker.cancel(context, localId)
        store.remove(localId)
        j.localFilePath?.let { File(it).delete() }
        j.thumbnailPath?.let { File(it).delete() }
        j.gcodePath?.let { File(it).delete() }
        j.platePreviewPath?.let { File(it).delete() }
        thumbsDir.listFiles { f -> f.name.startsWith("$localId-plate-") }?.forEach { it.delete() }
        j.backendId?.let { id -> scope.launch { runCatching { backend.delete(id) } } }
    }

    // ---------------------------------------------------------------- multi-plate projects

    /** Cached preview of plate [plate] of the original project (`/plates/{n}.png`). */
    suspend fun platePreview(localId: String, plate: Int): String? {
        val f = File(thumbsDir, "$localId-plate-$plate.png")
        if (f.exists() && f.length() > 0) return f.absolutePath
        val id = store.get(localId)?.backendId ?: return null
        val bytes = backend.platePreview(id, plate) ?: return null
        withContext(Dispatchers.IO) { f.writeBytes(bytes) }
        return f.absolutePath
    }

    /**
     * Carries out a "Choose what to print" choice: answers this job, and for queue / group by
     * colour creates one more job per remaining plate or group from the same local 3MF.
     */
    suspend fun choosePlates(localId: String, question: com.u1bridge.app.backend.Question, choice: PlateChoice) {
        val j = store.get(localId) ?: return
        val plan = PlateChoices.plan(choice, question)
        answer(localId, plan.answer.copy(keepCreatorSettings = settings.current.keepCreatorSettings))
        val base = j.baseName ?: j.name
        val groupId = if (plan.extras.isNotEmpty()) localId else null
        val preview = platePreviewOrNull(localId, plan.thisPlates.first())
        store.update(localId) {
            it.copy(
                name = PlateChoices.siblingName(base, plan.thisPlates), baseName = base, groupId = groupId,
                plates = plan.thisPlates, combine = plan.thisCombine, platePreviewPath = preview,
            )
        }
        plan.extras.forEach { createSibling(localId, base, groupId!!, it) }
    }

    private suspend fun platePreviewOrNull(localId: String, plate: Int) = runCatching { platePreview(localId, plate) }.getOrNull()

    private suspend fun createSibling(fromId: String, base: String, groupId: String, extra: ExtraJob) {
        val from = store.get(fromId) ?: return
        val src = from.localFilePath?.let(::File)?.takeIf { it.exists() } ?: return
        val localId = UUID.randomUUID().toString()
        val dest = File(modelsDir, "$localId.3mf")
        withContext(Dispatchers.IO) { src.copyTo(dest, overwrite = true) }
        val preview = platePreviewOrNull(fromId, extra.plates.first())?.let { p ->
            val copy = File(thumbsDir, "$localId-plate-${extra.plates.first()}.png")
            withContext(Dispatchers.IO) { File(p).copyTo(copy, overwrite = true) }
            copy.absolutePath
        }
        store.add(
            LocalJob(
                localId = localId,
                name = PlateChoices.siblingName(base, extra.plates),
                baseName = base,
                groupId = groupId,
                plates = extra.plates,
                combine = extra.combine,
                source = from.source,
                createdAt = System.currentTimeMillis(),
                fileName = from.fileName,
                localFilePath = dest.absolutePath,
                fileBytes = dest.length(),
                modelUrl = from.modelUrl,
                platePreviewPath = preview,
                localState = LocalState.SUBMITTING,
            )
        )
        scope.launch { submit(localId) }
    }

    suspend fun log(localId: String): String {
        val j = store.get(localId) ?: return ""
        val id = j.backendId ?: return "No server job yet."
        return backend.log(id)
    }

    /** After a restart: resume polling, and mark work that died with the process. */
    fun reconcileOnStartup() {
        scope.launch {
            for (j in store.jobs.value) {
                when {
                    j.localState == LocalState.SUBMITTING ->
                        store.update(j.localId) { it.copy(localState = LocalState.SUBMIT_FAILED, message = "Interrupted. Try again.") }
                    j.localState == LocalState.UPLOADING && !UploadWorker.isActive(context, j.localId) ->
                        store.update(j.localId) { it.copy(localState = LocalState.UPLOAD_FAILED, uploadPhase = null, message = "Interrupted. Try again.") }
                    j.localState == LocalState.STARTING ->
                        store.update(j.localId) { it.copy(localState = LocalState.ON_PRINTER) }
                    j.needsBackend && j.backendId != null -> PollWorker.enqueue(context, j.localId, network = !backend.isLocal(j.backendId))
                }
            }
            if (store.jobs.value.any { it.localState == LocalState.PRINTING }) {
                com.u1bridge.app.work.PrintWatchService.start(context)
            }
            cleanupOldGcode()
        }
    }

    /** Deletes local G-code of jobs that finished more than 7 days ago, and files no job refers to. */
    fun cleanupOldGcode(now: Long = System.currentTimeMillis()) {
        val cutoff = now - 7L * 24 * 3600 * 1000
        val finished = setOf(LocalState.DONE, LocalState.CANCELLED, LocalState.PRINT_FAILED)
        store.jobs.value.filter { it.gcodePath != null && it.localState in finished && (it.finishedAt ?: it.updatedAt) < cutoff }
            .forEach { j ->
                j.gcodePath?.let { File(it).delete() }
                store.update(j.localId) { it.copy(gcodePath = null) }
            }
        val referenced = store.jobs.value.mapNotNull { it.gcodePath }.toSet()
        gcodeDir.listFiles()?.forEach { f ->
            if (f.absolutePath !in referenced && now - f.lastModified() > 3600_000L) f.delete()
        }
    }

    companion object {
        private const val TAG = "JobRepository"
    }
}
