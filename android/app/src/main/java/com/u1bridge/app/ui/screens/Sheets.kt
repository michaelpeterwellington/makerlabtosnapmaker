package com.u1bridge.app.ui.screens

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Checkbox
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.u1bridge.app.data.AppSettings
import com.u1bridge.app.jobs.LocalJob
import com.u1bridge.app.jobs.StartBlockedException
import com.u1bridge.app.jobs.StartCheck
import com.u1bridge.app.jobs.Tone
import com.u1bridge.app.printer.StartPrint
import com.u1bridge.app.printer.StartToggles
import com.u1bridge.app.ui.MainViewModel
import com.u1bridge.app.ui.components.ColourNames
import com.u1bridge.app.ui.components.IssueCard
import com.u1bridge.app.ui.components.Note
import com.u1bridge.app.ui.components.StatusChip
import com.u1bridge.app.ui.components.Swatch
import com.u1bridge.app.ui.theme.LocalStatusColors
import kotlinx.coroutines.launch

/**
 * Confirm start: re-reads the printer (busy? spools changed?), "The bed is clear" gates the Start
 * button, and the three toggles override the backend's start_options.
 */
@OptIn(ExperimentalMaterial3Api::class, androidx.compose.foundation.layout.ExperimentalLayoutApi::class)
@Composable
fun ConfirmStartSheet(vm: MainViewModel, job: LocalJob, settings: AppSettings, onDismiss: () -> Unit) {
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    val scope = rememberCoroutineScope()
    var check by remember { mutableStateOf<StartCheck?>(null) }
    var recheck by remember { mutableIntStateOf(0) }
    var clear by remember { mutableStateOf(false) }
    var starting by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    val defaults = remember { StartPrint.defaultToggles(job.backend?.result?.startOptions, settings.bedLevelDefault) }
    var bedLevel by remember { mutableStateOf(defaults.bedLevel) }
    var flow by remember { mutableStateOf(defaults.flowCalibrate) }
    var timelapse by remember { mutableStateOf(defaults.timeLapse) }

    LaunchedEffect(recheck) {
        check = null
        check = vm.checkStart(job.localId)
    }

    ModalBottomSheet(onDismissRequest = onDismiss, sheetState = sheetState) {
        Column(
            Modifier
                .padding(horizontal = 20.dp)
                .padding(bottom = 24.dp)
                .verticalScroll(rememberScrollState()),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Text("Start ${job.name}?", style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.SemiBold)
            val c = check
            when {
                c == null -> {
                    Note("Checking the printer…")
                    LinearProgressIndicator(Modifier.fillMaxWidth())
                }
                c.error != null -> IssueCard(Tone.BAD, "Can't read the printer") {
                    Text(c.error)
                    OutlinedButton(onClick = { recheck++ }) { Text("Check again") }
                }
                else -> {
                    if (c.busy) IssueCard(Tone.BAD, "The printer is busy") {
                        Text("Wait for the current print to finish.")
                        OutlinedButton(onClick = { recheck++ }) { Text("Check again") }
                    }
                    if (c.changes.isNotEmpty()) IssueCard(Tone.BAD, "The loaded filaments changed") {
                        Text("This plan was made for different spools. Slice again with what's loaded now.")
                        c.changes.forEach { Note(it.describe()) }
                        Button(onClick = { vm.sliceAgain(job.localId); onDismiss() }) { Text("Slice again") }
                    }
                }
            }

            val used = job.backend?.result?.toolheadsUsed.orEmpty()
            val snapshot = job.backend?.plan?.toolheadsSnapshot.orEmpty().filter { used.isEmpty() || it.toolhead in used }
            if (snapshot.isNotEmpty()) {
                FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    snapshot.forEach { s ->
                        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                            Swatch(s.colour, 14.dp)
                            StatusChip("T${s.toolhead} ${ColourNames.of(s.colour)}", Tone.IDLE)
                        }
                    }
                }
            }

            Row(
                Modifier.fillMaxWidth().clickable { clear = !clear },
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Checkbox(checked = clear, onCheckedChange = { clear = it })
                Text("The bed is clear and the build plate is on")
            }
            ToggleRow("Bed levelling", bedLevel) { bedLevel = it }
            ToggleRow("Flow calibration", flow) { flow = it }
            ToggleRow("Timelapse", timelapse) { timelapse = it }

            error?.let { Text(it, color = LocalStatusColors.current.bad) }
            Button(
                enabled = clear && c?.ok == true && !starting,
                onClick = {
                    starting = true
                    error = null
                    scope.launch {
                        try {
                            vm.start(job.localId, StartToggles(bedLevel, flow, timelapse))
                            onDismiss()
                        } catch (e: StartBlockedException) {
                            check = e.check
                            error = e.message
                        } catch (e: Exception) {
                            error = e.message ?: "The print didn't start."
                        } finally {
                            starting = false
                        }
                    }
                },
                modifier = Modifier.fillMaxWidth(),
            ) { Text(if (starting) "Starting…" else "Start print") }
        }
    }
}

@Composable
private fun ToggleRow(label: String, checked: Boolean, onChange: (Boolean) -> Unit) {
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        Text(label, Modifier.weight(1f))
        Switch(checked = checked, onCheckedChange = onChange)
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun CancelPrintSheet(onConfirm: () -> Unit, onDismiss: () -> Unit) {
    ModalBottomSheet(onDismissRequest = onDismiss) {
        Column(Modifier.padding(horizontal = 20.dp).padding(bottom = 24.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Text("Cancel this print?", style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.SemiBold)
            Text("The printer stops, lifts the nozzle and parks. You can't resume.", color = MaterialTheme.colorScheme.onSurfaceVariant)
            Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                Button(
                    onClick = onConfirm, Modifier.weight(1f),
                    colors = ButtonDefaults.buttonColors(containerColor = MaterialTheme.colorScheme.error, contentColor = MaterialTheme.colorScheme.onError),
                ) { Text("Cancel print") }
                OutlinedButton(onClick = onDismiss, Modifier.weight(1f)) { Text("Keep printing") }
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun LogSheet(vm: MainViewModel, job: LocalJob, onDismiss: () -> Unit) {
    ModalBottomSheet(onDismissRequest = onDismiss, sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)) {
        Column(Modifier.padding(horizontal = 16.dp).padding(bottom = 24.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Text("Details", style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.SemiBold)
            Note("Server job ${job.backendId ?: "—"} · ${job.display.label}")
            job.message?.let { Note(it) }
            LogCard(vm, job, extra = job.backend?.error?.detail)
        }
    }
}
