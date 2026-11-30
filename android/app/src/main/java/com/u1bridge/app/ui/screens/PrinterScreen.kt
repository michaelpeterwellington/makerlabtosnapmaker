package com.u1bridge.app.ui.screens

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.u1bridge.app.data.AppSettings
import com.u1bridge.app.jobs.LocalJob
import com.u1bridge.app.jobs.LocalState
import com.u1bridge.app.jobs.Tone
import com.u1bridge.app.printer.Spool
import com.u1bridge.app.ui.MainViewModel
import com.u1bridge.app.ui.PrinterUi
import com.u1bridge.app.ui.components.Bar
import com.u1bridge.app.ui.components.ColourNames
import com.u1bridge.app.ui.components.Label
import com.u1bridge.app.ui.components.Mono
import com.u1bridge.app.ui.components.Note
import com.u1bridge.app.ui.components.PollWhileVisible
import com.u1bridge.app.ui.components.SectionCard
import com.u1bridge.app.ui.components.StatusChip
import com.u1bridge.app.ui.components.Swatch

@Composable
fun PrinterScreen(vm: MainViewModel, ui: PrinterUi, settings: AppSettings, jobs: List<LocalJob>, padding: PaddingValues) {
    LaunchedEffect(settings.printerHost, settings.printerPort) { vm.refreshPrinter() }
    val status = ui.status
    PollWhileVisible("printer-status", 3000, enabled = status?.isBusy == true) { vm.pollPrint() }
    var confirmCancel by remember { mutableStateOf(false) }

    Column(
        Modifier.verticalScroll(rememberScrollState()).padding(padding).padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        if (ui.loading) LinearProgressIndicator(Modifier.fillMaxWidth())
        SectionCard {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Text("Snapmaker U1", fontWeight = FontWeight.SemiBold)
                    val addr = settings.printerAddress?.display
                    Note(
                        when {
                            addr == null -> "Set the printer address in Settings."
                            ui.error != null -> "Not reachable · $addr"
                            ui.info != null -> "Connected · $addr"
                            else -> addr
                        }
                    )
                }
                val (label, tone) = when {
                    ui.error != null -> "Offline" to Tone.BAD
                    ui.info != null && !ui.info.ready -> "Klipper ${ui.info.klippyState}" to Tone.WARN
                    status?.state == "printing" -> "Printing" to Tone.INFO
                    status?.state == "paused" -> "Paused" to Tone.WARN
                    status?.state == "error" -> "Error" to Tone.BAD
                    ui.info != null -> "Idle" to Tone.OK
                    else -> "…" to Tone.IDLE
                }
                StatusChip(label, tone)
            }
            ui.error?.let { Text(it, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall) }
        }

        if (status != null && status.isBusy) {
            val job = jobs.firstOrNull { it.localState == LocalState.PRINTING && it.uploadedFilename == status.filename }
            SectionCard {
                Label("Current print")
                Text(job?.name ?: status.filename ?: "Unknown file", fontWeight = FontWeight.SemiBold)
                Row {
                    Text(
                        if (status.currentLayer != null && status.totalLayer != null) "Layer ${status.currentLayer} / ${status.totalLayer}" else status.state,
                        Modifier.weight(1f), fontFamily = Mono,
                    )
                    Text("${status.percent}%", fontFamily = Mono)
                }
                Bar(status.percent / 100f)
                Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    OutlinedButton(onClick = { if (status.state == "paused") vm.resume() else vm.pause() }, Modifier.weight(1f)) {
                        Text(if (status.state == "paused") "Resume" else "Pause")
                    }
                    Button(
                        onClick = { confirmCancel = true }, Modifier.weight(1f),
                        colors = ButtonDefaults.buttonColors(containerColor = MaterialTheme.colorScheme.error, contentColor = MaterialTheme.colorScheme.onError),
                    ) { Text("Cancel print") }
                }
            }
            if (confirmCancel) CancelPrintSheet(
                onConfirm = { vm.cancelPrint(job?.localId); confirmCancel = false },
                onDismiss = { confirmCancel = false },
            )
        }

        Label("Toolheads")
        val spools = ui.spools.ifEmpty { (0 until 4).map { Spool(it) } }
        spools.chunked(2).forEach { row ->
            Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                row.forEach { s -> ToolheadCard(s, known = ui.spools.isNotEmpty(), modifier = Modifier.weight(1f)) }
            }
        }
        Note("Read from the printer each time you start a job, and again just before a print starts.")
    }
}

@Composable
private fun ToolheadCard(s: Spool, known: Boolean, modifier: Modifier) {
    SectionCard(modifier) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Swatch(if (known && s.exists) s.colour else null, 28.dp)
            Text("T${s.toolhead}", fontFamily = Mono, fontWeight = FontWeight.SemiBold)
        }
        when {
            !known -> Note("Unknown")
            !s.exists -> { Text("Empty", fontWeight = FontWeight.SemiBold); Note("No filament loaded") }
            else -> {
                Text(ColourNames.of(s.colour), fontWeight = FontWeight.SemiBold)
                Note(s.description.ifBlank { s.type })
                Note(s.colour, Modifier)
            }
        }
        if (known) {
            Text(
                listOfNotNull(s.nozzleDiameter?.let { "$it mm" }, s.nozzleVolumeType).joinToString(" · ").ifBlank { "Nozzle unknown" },
                fontFamily = Mono, style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}
