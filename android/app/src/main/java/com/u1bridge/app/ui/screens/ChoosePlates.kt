package com.u1bridge.app.ui.screens

import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.u1bridge.app.backend.PlateInfo
import com.u1bridge.app.backend.Question
import com.u1bridge.app.jobs.LocalJob
import com.u1bridge.app.jobs.PlateChoice
import com.u1bridge.app.jobs.PlateChoices
import com.u1bridge.app.ui.MainViewModel
import com.u1bridge.app.ui.components.ColourNames
import com.u1bridge.app.ui.components.Mono
import com.u1bridge.app.ui.components.Note
import com.u1bridge.app.ui.components.SectionCard
import com.u1bridge.app.ui.components.Swatch
import com.u1bridge.app.ui.components.rememberFileBitmap

/** "Choose what to print" for a multi-plate project (docs/API.md §1.3, choose_plates). */
@Composable
fun ChoosePlatesCard(vm: MainViewModel, job: LocalJob, q: Question) {
    var selectedKey by rememberSaveable(job.backendId) { mutableStateOf<String?>(null) }
    var busy by remember { mutableStateOf(false) }
    val selected = PlateChoice.fromKey(selectedKey)

    SectionCard {
        Text("Choose what to print", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
        q.message?.let { Note(it) }
        if (q.estimates?.state == "pending") Note("Working out times…")

        q.plates.sortedBy { it.plate }.forEach { p ->
            val choice = PlateChoice.One(p.plate)
            OptionRow(selected == choice, enabled = true, onSelect = { selectedKey = choice.key }) {
                PlateRow(vm, job, q, p)
            }
        }
        OptionRow(selected == PlateChoice.Queue, enabled = true, onSelect = { selectedKey = PlateChoice.Queue.key }) {
            OptionText("All plates, one after another", PlateChoices.queueSummary(q))
        }
        val combine = q.combine
        val canCombine = combine?.possible == true
        OptionRow(selected == PlateChoice.Combine, enabled = canCombine, onSelect = { selectedKey = PlateChoice.Combine.key }) {
            OptionText(
                "All on one bed",
                if (canCombine) PlateChoices.combineSummary(q) else (combine?.reason ?: "Not possible for this project."),
            )
        }
        if (!q.groups.isNullOrEmpty()) {
            OptionRow(selected == PlateChoice.Group, enabled = true, onSelect = { selectedKey = PlateChoice.Group.key }) {
                OptionText("Group by colour", PlateChoices.groupSummary(q) { ColourNames.of(it) })
            }
        }
        if (selected is PlateChoice.Queue || selected is PlateChoice.Group) {
            Note("Each print is its own job: you confirm the bed is clear before every one.")
        }
        Button(
            enabled = selected != null && !busy,
            onClick = {
                val c = selected ?: return@Button
                busy = true
                vm.choosePlates(job.localId, q, c) { busy = false }
            },
            modifier = Modifier.fillMaxWidth(),
        ) { Text("Continue") }
    }
}

@Composable
private fun OptionRow(selected: Boolean, enabled: Boolean, onSelect: () -> Unit, content: @Composable () -> Unit) {
    Row(
        Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(12.dp))
            .selectable(selected = selected, enabled = enabled, role = Role.RadioButton, onClick = onSelect)
            .alpha(if (enabled) 1f else 0.5f)
            .padding(vertical = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        RadioButton(selected = selected, onClick = null, enabled = enabled)
        Box(Modifier.weight(1f).padding(start = 8.dp)) { content() }
    }
}

@Composable
private fun OptionText(title: String, sub: String) {
    Column {
        Text(title, fontWeight = FontWeight.SemiBold)
        Note(sub)
    }
}

@Composable
private fun PlateRow(vm: MainViewModel, job: LocalJob, q: Question, p: PlateInfo) {
    val path by produceState<String?>(null, job.backendId, p.plate) { value = vm.platePreview(job.localId, p.plate) }
    val bmp = rememberFileBitmap(path)
    Row(horizontalArrangement = Arrangement.spacedBy(10.dp), verticalAlignment = Alignment.CenterVertically) {
        Box(
            Modifier.size(64.dp).clip(RoundedCornerShape(10.dp)).background(MaterialTheme.colorScheme.surfaceVariant),
            contentAlignment = Alignment.Center,
        ) {
            if (bmp != null) Image(bmp, contentDescription = "Plate ${p.plate}", contentScale = ContentScale.Fit, modifier = Modifier.fillMaxSize())
            else Text("${p.plate}", style = MaterialTheme.typography.titleMedium)
        }
        Column(verticalArrangement = Arrangement.spacedBy(3.dp)) {
            Text("Only plate ${p.plate}", fontWeight = FontWeight.SemiBold)
            val objects = p.objects.joinToString(", ")
            if (objects.isNotEmpty()) Note(objects + if ((p.instances ?: 0) > p.objects.size) " (${p.instances} parts)" else "")
            Row(horizontalArrangement = Arrangement.spacedBy(4.dp), verticalAlignment = Alignment.CenterVertically) {
                p.colours.forEach { Swatch(it, 14.dp) }
                if (p.sizeMm.size >= 3) {
                    Text(
                        " ${"%.0f".format(p.sizeMm[0])} × ${"%.0f".format(p.sizeMm[1])} × ${"%.0f".format(p.sizeMm[2])} mm",
                        fontFamily = Mono, style = MaterialTheme.typography.bodySmall,
                    )
                }
            }
            PlateChoices.plateEstimate(q, p.plate)?.let { Note(it) }
        }
    }
}
