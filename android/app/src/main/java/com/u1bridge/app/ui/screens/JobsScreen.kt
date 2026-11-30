package com.u1bridge.app.ui.screens

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.u1bridge.app.jobs.DisplayState
import com.u1bridge.app.jobs.LocalJob
import com.u1bridge.app.jobs.LocalState
import com.u1bridge.app.jobs.ListEntry
import com.u1bridge.app.jobs.groupForList
import com.u1bridge.app.ui.MainViewModel
import com.u1bridge.app.ui.components.Bar
import com.u1bridge.app.ui.components.JobThumb
import com.u1bridge.app.ui.components.Label
import com.u1bridge.app.ui.components.Mono
import com.u1bridge.app.ui.components.Note
import com.u1bridge.app.ui.components.PollWhileVisible
import com.u1bridge.app.ui.components.SectionCard
import com.u1bridge.app.ui.components.StatusChip
import com.u1bridge.app.ui.components.relativeTime

fun chipText(j: LocalJob): String =
    if (j.display == DisplayState.PRINTING) {
        if (j.printState == "paused") "Paused · ${j.printProgress}%" else "Printing · ${j.printProgress}%"
    } else j.display.label

@Composable
fun JobsScreen(vm: MainViewModel, jobs: List<LocalJob>, padding: PaddingValues) {
    val printing = jobs.firstOrNull { it.localState == LocalState.PRINTING }
    PollWhileVisible("jobs-print", 3000, enabled = printing != null) { vm.pollPrint() }
    val list = groupForList(jobs)
    LazyColumn(
        contentPadding = PaddingValues(
            start = 16.dp, end = 16.dp, top = padding.calculateTopPadding() + 8.dp,
            bottom = padding.calculateBottomPadding() + 16.dp,
        ),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        if (printing != null) {
            item {
                SectionCard(Modifier.clickable { vm.openJob(printing.localId) }) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Column(Modifier.weight(1f)) {
                            Label("Printing now")
                            Text(printing.name, fontWeight = FontWeight.SemiBold)
                        }
                        Text("${printing.printProgress}%", fontFamily = Mono)
                    }
                    Bar(printing.printProgress / 100f)
                }
            }
        }
        items(list, key = { e -> if (e is ListEntry.Header) "group-" + e.groupId else (e as ListEntry.Row).job.localId }) { e ->
            when (e) {
                is ListEntry.Header -> Row(
                    Modifier.fillMaxWidth().padding(top = 6.dp, start = 4.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(e.title, fontWeight = FontWeight.SemiBold, modifier = Modifier.weight(1f), maxLines = 1, overflow = TextOverflow.Ellipsis)
                    Label("${e.count} prints")
                }
                is ListEntry.Row -> Box(if (e.inGroup) Modifier.padding(start = 12.dp) else Modifier) {
                    JobRow(e.job, if (e.inGroup) com.u1bridge.app.jobs.PlateChoices.rowTitle(e.job) else e.job.name) { vm.openJob(e.job.localId) }
                }
            }
        }
        item {
            Note(
                if (list.isEmpty()) "No jobs yet. Tap Browse to find a model, or share a .3mf from Files."
                else "Tap Browse to find a model, or share a .3mf from Files.",
                Modifier.fillMaxWidth().padding(top = 8.dp),
            )
        }
    }
}

@Composable
private fun JobRow(j: LocalJob, title: String, onClick: () -> Unit) {
    Card(
        onClick = onClick,
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(16.dp),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainerLow),
        border = androidx.compose.foundation.BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
    ) {
        Row(Modifier.padding(12.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            JobThumb(j, 52.dp)
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Text(title, fontWeight = FontWeight.SemiBold, maxLines = 1, overflow = TextOverflow.Ellipsis)
                Note("${j.source} · ${relativeTime(j.createdAt)}")
                StatusChip(chipText(j), j.display.tone, Modifier.padding(top = 4.dp))
            }
        }
    }
}

@Composable
fun CenteredNote(text: String) {
    Text(text, textAlign = TextAlign.Center, style = MaterialTheme.typography.bodySmall)
}
