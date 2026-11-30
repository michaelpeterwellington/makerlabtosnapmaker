package com.u1bridge.app.jobs

import com.u1bridge.app.backend.Job
import com.u1bridge.app.printer.Spool
import kotlinx.serialization.Serializable

/** What the app itself is doing with a job, on top of the backend state (PROPOSAL §3.2). */
@Serializable
enum class LocalState {
    /** Backend-driven: analysing … sliced / rejected / failed. */
    NONE,
    SUBMITTING,
    SUBMIT_FAILED,
    EXPIRED,
    UPLOADING,
    UPLOAD_FAILED,
    ON_PRINTER,
    STARTING,
    PRINTING,
    DONE,
    PRINT_FAILED,
    CANCELLED,
}

/** The app's record of one print job. Survives restarts and backend expiry. */
@Serializable
data class LocalJob(
    val localId: String,
    val backendId: String? = null,
    val name: String,
    val source: String,
    val createdAt: Long,
    val fileName: String,
    val localFilePath: String? = null,
    val fileBytes: Long = 0,
    val modelUrl: String? = null,
    val backend: Job? = null,
    val localState: LocalState = LocalState.SUBMITTING,
    val message: String? = null,
    val uploadedFilename: String? = null,
    val uploadPhase: String? = null,
    val uploadProgress: Int = 0,
    val printState: String? = null,
    val printProgress: Int = 0,
    val printLayer: Int? = null,
    val printTotalLayers: Int? = null,
    val startedAt: Long? = null,
    val finishedAt: Long? = null,
    val thumbnailPath: String? = null,
    /** Local copy of the sliced G-code, downloaded as soon as the job is sliced. */
    val gcodePath: String? = null,
    val spoolsAtSubmit: List<Spool> = emptyList(),
    /** Model name without a plate suffix. */
    val baseName: String? = null,
    /** Shared by jobs made from one multi-plate project (queue / group by colour). */
    val groupId: String? = null,
    /** Plates this job prints; sent as options.plates when (re)submitting. */
    val plates: List<Int>? = null,
    val combine: Boolean? = null,
    /** Plate preview from the original project, shown until the sliced thumbnail exists. */
    val platePreviewPath: String? = null,
    val updatedAt: Long = createdAt,
) {
    val display: DisplayState get() = displayStateOf(this)

    /** True while the backend still has work to do (poll it). */
    val backendWorking: Boolean
        get() = localState == LocalState.NONE && (backend == null || backend.isWorking)

    /** True while the app still needs something from the backend: slicing, or the sliced files not yet saved. */
    val needsBackend: Boolean
        get() = backendWorking || (localState == LocalState.NONE && backend?.state == Job.SLICED && gcodePath == null)
}

enum class Tone { OK, WARN, BAD, INFO, IDLE }

enum class DisplayState(val label: String, val tone: Tone) {
    NEEDS("Needs your input", Tone.WARN),
    ON_PRINTER("On printer · confirm to start", Tone.WARN),
    STARTING("Starting…", Tone.INFO),
    PRINTING("Printing", Tone.INFO),
    READY("Ready to send", Tone.OK),
    UPLOADING("Sending to printer…", Tone.INFO),
    SUBMITTING("Sending to the server…", Tone.INFO),
    SLICING("Slicing…", Tone.INFO),
    SUBMIT_FAILED("Couldn't send", Tone.BAD),
    UPLOAD_FAILED("Send failed", Tone.BAD),
    FAILED("Slicing failed", Tone.BAD),
    PRINT_FAILED("Print failed", Tone.BAD),
    REFUSED("Not supported", Tone.BAD),
    EXPIRED("Expired on the server", Tone.IDLE),
    DONE("Printed", Tone.IDLE),
    CANCELLED("Cancelled", Tone.IDLE),
}

fun displayStateOf(j: LocalJob): DisplayState = when (j.localState) {
    LocalState.NONE -> when (j.backend?.state) {
        Job.NEEDS_INPUT -> DisplayState.NEEDS
        Job.SLICED -> DisplayState.READY
        Job.REJECTED -> DisplayState.REFUSED
        Job.FAILED -> DisplayState.FAILED
        else -> DisplayState.SLICING
    }
    LocalState.SUBMITTING -> DisplayState.SUBMITTING
    LocalState.SUBMIT_FAILED -> DisplayState.SUBMIT_FAILED
    LocalState.EXPIRED -> DisplayState.EXPIRED
    LocalState.UPLOADING -> DisplayState.UPLOADING
    LocalState.UPLOAD_FAILED -> DisplayState.UPLOAD_FAILED
    LocalState.ON_PRINTER -> DisplayState.ON_PRINTER
    LocalState.STARTING -> DisplayState.STARTING
    LocalState.PRINTING -> DisplayState.PRINTING
    LocalState.DONE -> DisplayState.DONE
    LocalState.PRINT_FAILED -> DisplayState.PRINT_FAILED
    LocalState.CANCELLED -> DisplayState.CANCELLED
}

/** Jobs list order: things waiting on you first (enum order), newest first within a group. */
fun sortForList(jobs: List<LocalJob>): List<LocalJob> =
    jobs.sortedWith(compareBy<LocalJob> { it.display.ordinal }.thenByDescending { it.createdAt })
