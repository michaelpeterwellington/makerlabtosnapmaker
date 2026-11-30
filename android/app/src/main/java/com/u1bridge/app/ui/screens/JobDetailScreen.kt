package com.u1bridge.app.ui.screens

import android.content.Intent
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.u1bridge.app.backend.Job
import com.u1bridge.app.data.AppSettings
import com.u1bridge.app.jobs.DisplayState
import com.u1bridge.app.jobs.LocalJob
import com.u1bridge.app.jobs.Tone
import com.u1bridge.app.ui.MainViewModel
import com.u1bridge.app.ui.components.Bar
import com.u1bridge.app.ui.components.ColourNames
import com.u1bridge.app.ui.components.IssueCard
import com.u1bridge.app.ui.components.JobThumb
import com.u1bridge.app.ui.components.Label
import com.u1bridge.app.ui.components.Mono
import com.u1bridge.app.ui.components.Note
import com.u1bridge.app.ui.components.PollWhileVisible
import com.u1bridge.app.ui.components.SectionCard
import com.u1bridge.app.ui.components.StatusChip
import com.u1bridge.app.ui.components.Swatch
import com.u1bridge.app.ui.components.hexColor
import com.u1bridge.app.ui.components.rememberFileBitmap
import com.u1bridge.app.ui.theme.LocalStatusColors

/** Which sheet is open on the job screen. */
enum class JobSheet { NONE, CONFIRM, CANCEL_PRINT, LOG }

@Composable
fun JobDetailScreen(
    vm: MainViewModel,
    job: LocalJob,
    settings: AppSettings,
    padding: PaddingValues,
    sheet: JobSheet,
    onSheet: (JobSheet) -> Unit,
) {
    val backendState = job.backend?.state
    PollWhileVisible(
        key = job.localId + job.backendId,
        intervalMs = 2000,
        enabled = job.needsBackend || (job.display == DisplayState.NEEDS),
    ) { vm.refreshJob(job.localId) }
    PollWhileVisible("print-" + job.localId, 3000, enabled = job.display == DisplayState.PRINTING) { vm.pollPrint() }

    Column(
        Modifier
            .verticalScroll(rememberScrollState())
            .padding(padding)
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        HeaderRow(job)
        vm.pollError?.takeIf { job.needsBackend }?.let { Note("Can't reach the server right now: $it") }

        // Phone jobs have ids starting with jp_; before the job exists, go by the setting.
        val onPhone = job.backend?.id?.let { com.u1bridge.app.local.LocalSliceService.ownsId(it) } ?: settings.sliceLocally
        when (job.display) {
            DisplayState.SUBMITTING -> SlicingCard(step = 0, title = if (onPhone) "Opening the model" else "Sending the model to the server")
            DisplayState.SUBMIT_FAILED -> {
                IssueCard(Tone.BAD, "Couldn't start this job") { Text(job.message ?: "Something went wrong.") }
                Button(onClick = { vm.sliceAgain(job.localId) }, Modifier.fillMaxWidth()) { Text("Try again") }
                RemoveButton(vm, job)
            }
            DisplayState.SLICING -> SlicingCard(
                step = when (backendState) { Job.ANALYSING, null -> 0; Job.QUEUED -> 1; else -> 2 },
                title = if (onPhone) "Slicing on this phone" else "Slicing on the server",
                progress = job.backend?.progress,
                progressText = job.backend?.progressText,
                queued = backendState == Job.QUEUED,
            )
            DisplayState.NEEDS -> NeedsInputSection(vm, job, settings)
            DisplayState.READY -> {
                ResultSection(job)
                Button(onClick = { vm.send(job.localId) }, Modifier.fillMaxWidth()) {
                    Text(if (settings.startImmediately) "Send and start" else "Send to printer")
                }
                if (job.gcodePath == null) Note("Saving the G-code to this phone…")
                Note(
                    if (settings.startImmediately) "Immediate start is on: the print begins as soon as the file arrives."
                    else "The printer won't start until you confirm the bed is clear."
                )
            }
            DisplayState.UPLOADING -> {
                ResultSection(job)
                SectionCard {
                    val mb = (job.backend?.result?.gcodeBytes ?: 0) / 1_000_000.0
                    Row {
                        Text(
                            if (job.uploadPhase == "upload") "Sending ${"%.1f".format(mb)} MB to the printer"
                            else "Downloading the G-code from the server",
                            Modifier.weight(1f),
                        )
                        Text("${job.uploadProgress}%", fontFamily = Mono)
                    }
                    Bar(job.uploadProgress / 100f)
                    Note("You can leave the app; this carries on in the background.")
                }
            }
            DisplayState.UPLOAD_FAILED -> {
                ResultSection(job)
                IssueCard(Tone.BAD, "Sending to the printer failed") { Text(job.message ?: "Unknown error.") }
                Button(onClick = { vm.send(job.localId) }, Modifier.fillMaxWidth()) { Text("Try again") }
            }
            DisplayState.ON_PRINTER -> {
                ResultSection(job)
                IssueCard(Tone.WARN, "Waiting for you") {
                    Text("The file is on the printer. Check the bed is clear, then start.")
                    job.message?.let { Text(it, color = LocalStatusColors.current.bad) }
                }
                Button(onClick = { onSheet(JobSheet.CONFIRM) }, Modifier.fillMaxWidth()) { Text("Start print…") }
                OutlinedButton(onClick = { vm.cancelJob(job.localId) }, Modifier.fillMaxWidth()) { Text("Cancel job") }
            }
            DisplayState.STARTING -> {
                ResultSection(job)
                SectionCard {
                    Text("Starting the print…")
                    LinearProgressIndicator(Modifier.fillMaxWidth())
                }
            }
            DisplayState.PRINTING -> {
                ResultSection(job, compact = true)
                PrintingCard(vm, job, onCancel = { onSheet(JobSheet.CANCEL_PRINT) })
            }
            DisplayState.DONE -> {
                ResultSection(job, compact = true)
                SectionCard { Text("Printed.", fontWeight = FontWeight.SemiBold); Note(finishedNote(job)) }
                OutlinedButton(onClick = { vm.sliceAgain(job.localId) }, Modifier.fillMaxWidth()) { Text("Print again") }
            }
            DisplayState.CANCELLED -> {
                SectionCard { Text("Cancelled.", color = MaterialTheme.colorScheme.onSurfaceVariant) }
                OutlinedButton(onClick = { vm.sliceAgain(job.localId) }, Modifier.fillMaxWidth()) { Text("Print again") }
                RemoveButton(vm, job)
            }
            DisplayState.PRINT_FAILED -> {
                IssueCard(Tone.BAD, "The print stopped with an error") { Text(job.message ?: "The printer reported an error.") }
                OutlinedButton(onClick = { vm.sliceAgain(job.localId) }, Modifier.fillMaxWidth()) { Text("Print again") }
            }
            DisplayState.FAILED -> {
                val err = job.backend?.error
                IssueCard(Tone.BAD, failedTitle(err?.code)) {
                    Text(err?.message ?: "Something went wrong.")
                    if (err?.code == "slicer_crashed") {
                        Note("It's a slicer bug, not something you did. The same model usually slices after a slicer update, or re-exported from MakerWorld.")
                    }
                }
                LogCard(vm, job, extra = err?.detail) {
                    Button(onClick = { vm.sliceAgain(job.localId) }) { Text("Try again") }
                }
            }
            DisplayState.REFUSED -> {
                val err = job.backend?.error
                val plates = job.backend?.analysis?.plates
                IssueCard(Tone.BAD, if (err?.code == "multi_plate" && plates != null) "This project has $plates plates" else (err?.message ?: "This file can't be printed")) {
                    if (err?.code == "multi_plate") {
                        Text("U1 Bridge prints single-plate projects only.")
                        Note("On the model page, open the print profile list and pick a profile with one plate, then tap Print on U1 again.")
                    } else {
                        err?.message?.let { Text(it) }
                    }
                }
                RemoveButton(vm, job)
            }
            DisplayState.EXPIRED -> {
                IssueCard(Tone.IDLE, "The server no longer has this job") {
                    Text("Jobs are kept on the server for a couple of hours, and a restart clears them. Your copy of the 3MF is still on this phone.")
                }
                Button(onClick = { vm.sliceAgain(job.localId) }, Modifier.fillMaxWidth()) { Text("Slice again") }
            }
        }
    }

    when (sheet) {
        JobSheet.CONFIRM -> ConfirmStartSheet(vm, job, settings, onDismiss = { onSheet(JobSheet.NONE) })
        JobSheet.CANCEL_PRINT -> CancelPrintSheet(
            onConfirm = { vm.cancelPrint(job.localId); onSheet(JobSheet.NONE) },
            onDismiss = { onSheet(JobSheet.NONE) },
        )
        JobSheet.LOG -> LogSheet(vm, job, onDismiss = { onSheet(JobSheet.NONE) })
        JobSheet.NONE -> Unit
    }
}

private fun failedTitle(code: String?) = when (code) {
    "slicer_crashed" -> "The slicer crashed on this model"
    "slicer_error" -> "The slicer couldn't slice this model"
    "parts_missing" -> "Some parts would be left out"
    "timeout" -> "Slicing took too long"
    "too_many_colours_unresolved" -> "Too many colours"
    "not_a_project" -> "This file isn't a printable project"
    else -> "Slicing failed"
}

private fun finishedNote(j: LocalJob): String {
    val used = j.backend?.result?.toolheadsUsed.orEmpty()
    val heads = used.mapNotNull { t -> j.spoolsAtSubmit.firstOrNull { it.toolhead == t } }
    val on = heads.joinToString(", ") { "T${it.toolhead} (${ColourNames.of(it.colour).lowercase()})" }
    return if (on.isNotEmpty()) "Printed on $on." else "Finished."
}

@Composable
private fun RemoveButton(vm: MainViewModel, job: LocalJob) {
    OutlinedButton(onClick = { vm.deleteJob(job.localId) }, Modifier.fillMaxWidth()) { Text("Remove") }
}

@Composable
private fun HeaderRow(job: LocalJob) {
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
        JobThumb(job, 64.dp)
        Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
            StatusChip(chipText(job), job.display.tone)
            dimensions(job)?.let { Text(it, fontFamily = Mono, style = MaterialTheme.typography.bodySmall) }
            job.backend?.analysis?.sourcePrinter?.let { Note("Made for $it") }
        }
    }
}

private fun dimensions(job: LocalJob): String? {
    val s = job.backend?.analysis?.sizeMm ?: return null
    if (s.size < 3 || s[0] <= 0) return null
    val k = job.backend.plan?.scale ?: 1.0
    fun f(v: Double) = "%.1f".format(v * k).removeSuffix(".0")
    return "${f(s[0])} × ${f(s[1])} × ${f(s[2])} mm"
}

@Composable
private fun SlicingCard(step: Int, title: String, progress: Int? = null, progressText: String? = null, queued: Boolean = false) {
    // Phone slicing reports real progress: preparing 0-15 %, the slicer 15-96 %, preview after that.
    val shown = if (progress != null) when { progress < 15 -> 1; progress < 97 -> 2; else -> 3 } else step
    SectionCard {
        Text(title, style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
        val steps = listOf("Checking colours and size", "Preparing the model for the U1", "Slicing with Snapmaker Orca", "Adding preview")
        steps.forEachIndexed { i, s ->
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                when {
                    i < shown -> Text("✓", color = LocalStatusColors.current.ok)
                    i == shown -> CircularProgressIndicator(Modifier.width(14.dp).aspectRatio(1f), strokeWidth = 2.dp)
                    else -> Text("·", color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
                Text(s, color = if (i <= shown) MaterialTheme.colorScheme.onSurface else MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }
        if (progress != null) {
            Bar(progress / 100f)
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                Text(progressText ?: "", style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.weight(1f))
                Text("$progress%", style = MaterialTheme.typography.bodySmall, fontWeight = FontWeight.SemiBold)
            }
        } else {
            Bar(((shown * 25) + 12) / 100f)
            if (queued) Text("Waiting for the slicer to finish another job…", style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
    }
    Note("You can leave the app. You'll get a notification when it's ready.")
}

@Composable
fun ResultSection(job: LocalJob, compact: Boolean = false) {
    val result = job.backend?.result
    if (!compact) {
        val bmp = rememberFileBitmap(job.thumbnailPath ?: job.platePreviewPath)
        Box(
            Modifier
                .fillMaxWidth()
                .height(240.dp)
                .clip(RoundedCornerShape(16.dp))
                .background(MaterialTheme.colorScheme.surfaceVariant),
            contentAlignment = Alignment.Center,
        ) {
            if (bmp != null) {
                Image(bmp, contentDescription = "Preview of ${job.name}", contentScale = ContentScale.Fit)
            } else {
                Row(horizontalArrangement = Arrangement.spacedBy(14.dp)) {
                    job.backend?.analysis?.filaments?.take(4)?.forEach { Swatch(it.colour, 48.dp) }
                }
            }
        }
    }
    if (result == null) return
    SectionCard {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Label("Print time")
                Text(result.estimateText ?: "—", fontSize = 26.sp, fontWeight = FontWeight.Bold)
            }
            Column(horizontalAlignment = Alignment.End) {
                Label("Filament")
                Text("${"%.0f".format(result.filamentG.sum())} g", fontFamily = Mono, fontSize = 18.sp)
            }
        }
        val used = result.filamentG.withIndex().filter { it.value > 0 }
        val max = used.maxOfOrNull { it.value } ?: 1.0
        used.forEach { (t, g) ->
            val colour = job.backend.plan?.toolheadsSnapshot?.firstOrNull { it.toolhead == t }?.colour
                ?: job.spoolsAtSubmit.firstOrNull { it.toolhead == t }?.colour
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                Text("T$t", fontFamily = Mono, modifier = Modifier.width(28.dp))
                Bar((g / max).toFloat(), Modifier.weight(1f), color = hexColor(colour))
                Text("${"%.1f".format(g)} g", fontFamily = Mono, modifier = Modifier.width(64.dp))
            }
        }
    }
}

@Composable
private fun PrintingCard(vm: MainViewModel, job: LocalJob, onCancel: () -> Unit) {
    val paused = job.printState == "paused"
    SectionCard {
        Row {
            val total = job.printTotalLayers
            Text(
                if (job.printLayer != null && total != null) "Layer ${job.printLayer} / $total" else "Printing",
                Modifier.weight(1f), fontFamily = Mono,
            )
            Text("${job.printProgress}%", fontFamily = Mono)
        }
        Bar(job.printProgress / 100f)
        Note(
            when {
                paused -> "Paused"
                job.printProgress < 3 -> "Loading filament and calibrating flow on the toolheads in use"
                else -> "Printing"
            }
        )
    }
    Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
        OutlinedButton(onClick = { if (paused) vm.resume() else vm.pause() }, Modifier.weight(1f)) {
            Text(if (paused) "Resume" else "Pause")
        }
        Button(
            onClick = onCancel, Modifier.weight(1f),
            colors = ButtonDefaults.buttonColors(containerColor = MaterialTheme.colorScheme.error, contentColor = MaterialTheme.colorScheme.onError),
        ) { Text("Cancel print") }
    }
}

/** Backend log for diagnosis, with "Share log" (Android share sheet). */
@Composable
fun LogCard(vm: MainViewModel, job: LocalJob, extra: String? = null, actions: @Composable () -> Unit = {}) {
    val context = LocalContext.current
    var reload by remember { mutableStateOf(0) }
    val log by produceState<Result<String>?>(null, job.backendId, reload) {
        value = runCatching { vm.log(job.localId) }
    }
    SectionCard {
        Label("Details")
        when (val l = log) {
            null -> LinearProgressIndicator(Modifier.fillMaxWidth())
            else -> {
                val text = buildString {
                    extra?.let { append(it).append("\n\n") }
                    append(l.getOrElse { "Couldn't load the log: ${it.message}" })
                }
                SelectionContainer {
                    Text(
                        text,
                        fontFamily = Mono, fontSize = 11.sp, lineHeight = 15.sp,
                        modifier = Modifier
                            .fillMaxWidth()
                            .heightIn(max = 320.dp)
                            .clip(RoundedCornerShape(8.dp))
                            .background(MaterialTheme.colorScheme.surfaceVariant)
                            .verticalScroll(rememberScrollState())
                            .horizontalScroll(rememberScrollState())
                            .padding(10.dp),
                    )
                }
                Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    OutlinedButton(onClick = {
                        val share = Intent(Intent.ACTION_SEND).apply {
                            type = "text/plain"
                            putExtra(Intent.EXTRA_SUBJECT, "U1 Bridge log: ${job.name}")
                            putExtra(Intent.EXTRA_TEXT, "U1 Bridge · ${job.name} · job ${job.backendId}\n\n" + text.takeLast(90_000))
                        }
                        context.startActivity(Intent.createChooser(share, "Share log"))
                    }) { Text("Share log") }
                    if (l.isFailure) TextButton(onClick = { reload++ }) { Text("Retry") }
                    actions()
                }
            }
        }
    }
}
