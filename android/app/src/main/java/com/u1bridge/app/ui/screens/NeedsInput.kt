package com.u1bridge.app.ui.screens

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Button
import androidx.compose.material3.Checkbox
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.u1bridge.app.backend.Answers
import com.u1bridge.app.backend.Question
import com.u1bridge.app.data.AppSettings
import com.u1bridge.app.data.asStringOrNull
import com.u1bridge.app.jobs.LocalJob
import com.u1bridge.app.jobs.Tone
import com.u1bridge.app.printer.Spool
import com.u1bridge.app.ui.MainViewModel
import com.u1bridge.app.ui.components.ColourNames
import com.u1bridge.app.ui.components.IssueCard
import com.u1bridge.app.ui.components.Label
import com.u1bridge.app.ui.components.Mono
import com.u1bridge.app.ui.components.Note
import com.u1bridge.app.ui.components.SectionCard
import com.u1bridge.app.ui.components.StatusChip
import com.u1bridge.app.ui.components.Swatch

/** The user's answers while they work through the questions; sent in one POST. */
private class Draft {
    val accepted = mutableStateMapOf<Int, Boolean>()
    val mapping = mutableStateMapOf<Int, Int>()
    var scale by mutableStateOf(false)
    var mergeAck by mutableStateOf(false)
    var keepCreator by mutableStateOf(true)
}

private fun f0(d: Double?) = d?.let { "%.0f".format(it) } ?: "?"

@Composable
fun NeedsInputSection(vm: MainViewModel, job: LocalJob, settings: AppSettings) {
    val backend = job.backend ?: return
    val questions = backend.questions
    val analysis = backend.analysis
    val plan = backend.plan
    val spools = job.spoolsAtSubmit
    // Asked alone, before any colour questions.
    questions.firstOrNull { it.kind == Question.CHOOSE_PLATES }?.let { q ->
        ChoosePlatesCard(vm, job, q)
        return
    }
    val draft = remember(backend.id, questions.map { it.id }) {
        Draft().apply { keepCreator = plan?.keepCreatorSettings ?: settings.keepCreatorSettings }
    }
    fun filamentColour(i: Int?) = analysis?.filaments?.firstOrNull { it.index == i }?.colour
    fun filamentType(i: Int?) = analysis?.filaments?.firstOrNull { it.index == i }?.type.orEmpty()
    fun name(hex: String?) = ColourNames.of(hex)
    fun spool(t: Int?): Spool? = spools.firstOrNull { it.toolhead == t }
    var busy by remember { mutableStateOf(false) }

    fun resolved(q: Question): Boolean = when (q.kind) {
        Question.CLOSE_MATCH, Question.NO_MATCH -> draft.accepted[q.filament] == true || draft.mapping.containsKey(q.filament)
        Question.MATERIAL_MISSING -> draft.mapping.containsKey(q.filament)
        Question.TOO_MANY_COLOURS -> draft.mergeAck &&
            analysis?.filaments.orEmpty().all { f -> draft.mapping.containsKey(f.index) || plan?.assignments?.any { it.filament == f.index } == true }
        Question.TOO_BIG -> draft.scale
        Question.NOZZLE_MISMATCH -> false
        else -> true
    }

    questions.forEach { q ->
        when (q.kind) {
            Question.TOO_BIG -> {
                val bed = q.bedSize()
                val pct = ((q.scale ?: 1.0) * 100).toInt()
                val s = q.sizeMm.ifEmpty { analysis?.sizeMm.orEmpty() }
                IssueCard(Tone.BAD, "Too big for the U1 bed") {
                    if (s.size >= 2) Text("The model is ${f0(s[0])} × ${f0(s[1])} mm. The bed is ${f0(bed.getOrNull(0))} × ${f0(bed.getOrNull(1))} mm, and it doesn't fit.")
                    if (s.size >= 3 && q.scale != null) {
                        val k = q.scale
                        Text("Scale to $pct%: ${f0(s[0] * k)} × ${f0(s[1] * k)} × ${"%.1f".format(s[2] * k)} mm. Everything shrinks, including thickness.", fontFamily = Mono)
                    }
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        if (draft.scale) OutlinedButton(onClick = { draft.scale = false }) { Text("✓ Scaled to $pct%") }
                        else Button(onClick = { draft.scale = true }) { Text("Scale to $pct%") }
                        OutlinedButton(onClick = { vm.cancelJob(job.localId) }) { Text("Cancel job") }
                    }
                }
            }
            Question.CLOSE_MATCH -> {
                val want = filamentColour(q.filament)
                val have = spool(q.toolhead)
                IssueCard(Tone.WARN, "${name(want)} is only a close match") {
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Swatch(want, 30.dp); Text("→"); Swatch(have?.colour, 30.dp)
                        Note("Model wants ${name(want)}. Closest loaded is ${name(have?.colour)} on T${q.toolhead} (ΔE ${f0(q.deltaE)}).", Modifier.weight(1f))
                    }
                    CheckRow(
                        checked = draft.accepted[q.filament] == true,
                        text = "Print ${name(want).lowercase()} parts in ${name(have?.colour).lowercase()}",
                    ) { c -> q.filament?.let { draft.accepted[it] = c } }
                }
            }
            Question.NO_MATCH -> {
                val want = filamentColour(q.filament)
                val best = spool(q.toolhead)
                val accepted = draft.accepted[q.filament] == true
                IssueCard(Tone.BAD, "${name(want)} isn't loaded") {
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Swatch(want, 30.dp)
                        Note(
                            "Nothing loaded is close (best: ${name(best?.colour)}, ΔE ${f0(q.deltaE)}). Load ${name(want).lowercase()} " +
                                "${filamentType(q.filament)} into a toolhead and refresh, or print those parts in another colour.",
                            Modifier.weight(1f),
                        )
                    }
                    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        OutlinedButton(onClick = { q.filament?.let { draft.accepted[it] = !accepted } }) {
                            Text((if (accepted) "✓ " else "") + "Use ${name(best?.colour).lowercase()} on T${q.toolhead}")
                        }
                        OutlinedButton(onClick = { vm.answerWithNewPrinterState(job.localId) }) { Text("I loaded it · refresh") }
                    }
                }
            }
            Question.MATERIAL_MISSING -> {
                IssueCard(Tone.BAD, "Model wants ${q.material ?: filamentType(q.filament)}; nothing loaded has it") {
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Swatch(filamentColour(q.filament), 30.dp)
                        Note("Load ${q.material ?: "it"} into a toolhead and refresh, or pick a toolhead for it in the table below.", Modifier.weight(1f))
                    }
                    OutlinedButton(onClick = { vm.answerWithNewPrinterState(job.localId) }) { Text("I loaded it · refresh") }
                }
            }
            Question.TOO_MANY_COLOURS -> {
                IssueCard(Tone.WARN, "This model uses ${q.count ?: analysis?.filaments?.size} colours; the U1 has 4") {
                    Text("Merge the closest colours. Colours that share a toolhead print in the same filament.")
                    q.suggestions.forEach { pair ->
                        if (pair.size == 2) Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            Swatch(filamentColour(pair[0])); Text("→"); Swatch(filamentColour(pair[1]))
                            Note("Merge ${name(filamentColour(pair[0]))} into ${name(filamentColour(pair[1]))}")
                        }
                    }
                    CheckRow(draft.mergeAck, "Use these merges (change any in the table below)") { c ->
                        draft.mergeAck = c
                        if (c) {
                            // Start from the planner's choices, then send each "from" to its "into" toolhead.
                            plan?.assignments?.forEach { a -> draft.mapping.putIfAbsent(a.filament, a.toolhead) }
                            q.suggestions.filter { it.size == 2 }.forEach { (from, into) ->
                                val target = draft.mapping[into] ?: plan?.assignments?.firstOrNull { it.filament == into }?.toolhead
                                if (target != null) draft.mapping[from] = target
                            }
                            analysis?.filaments?.forEach { f -> draft.mapping.putIfAbsent(f.index, 0) }
                        }
                    }
                }
            }
            Question.NOZZLE_MISMATCH -> {
                IssueCard(Tone.BAD, "T${q.toolhead} has a ${q.nozzleDiameter} mm nozzle") {
                    Text("U1 Bridge only supports 0.4 mm nozzles. Fit a 0.4 mm nozzle, then refresh.")
                    OutlinedButton(onClick = { vm.answerWithNewPrinterState(job.localId) }) { Text("I changed it · refresh") }
                }
            }
            else -> IssueCard(Tone.WARN, q.kind.replace('_', ' ').replaceFirstChar { it.uppercase() }) {
                q.message?.let { Text(it) }
            }
        }
    }

    // Colours → toolheads
    val filaments = analysis?.filaments.orEmpty()
    if (filaments.isNotEmpty()) {
        SectionCard {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text("Colours → toolheads", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold, modifier = Modifier.weight(1f))
                Label("${filaments.size} of 4")
            }
            filaments.forEach { f ->
                val a = plan?.assignments?.firstOrNull { it.filament == f.index }
                val chosen = draft.mapping[f.index] ?: a?.toolhead
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Swatch(f.colour, 26.dp)
                    ToolheadPicker(spools, chosen, Modifier.weight(1f)) { t -> draft.mapping[f.index] = t }
                    when {
                        draft.mapping.containsKey(f.index) && draft.mapping[f.index] != a?.toolhead -> StatusChip("your choice", Tone.INFO)
                        a != null -> LevelChip(a.level, a.deltaE)
                    }
                }
            }
        }
    }

    // Print settings
    SectionCard {
        Text("Print settings", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
        KeyValue("Profile", plan?.processPreset ?: "Chosen when slicing")
        KeyValue("From the creator", creatorSummary(analysis?.creatorSettings.orEmpty()))
        Row(verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text("Keep the creator's settings")
                Note("Supports, brim, walls and infill")
            }
            Switch(checked = draft.keepCreator, onCheckedChange = { draft.keepCreator = it })
        }
    }

    val left = questions.count { !resolved(it) }
    Button(
        enabled = left == 0 && !busy,
        onClick = {
            busy = true
            vm.answer(
                job.localId,
                Answers(
                    accept = draft.accepted.filterValues { it }.keys.sorted().ifEmpty { null },
                    mapping = draft.mapping.mapKeys { it.key.toString() }.ifEmpty { null },
                    scale = if (draft.scale) true else null,
                    keepCreatorSettings = draft.keepCreator,
                ),
                onDone = { busy = false },
            )
        },
        modifier = Modifier.fillMaxWidth(),
    ) { Text(if (left > 0) "Answer $left question${if (left > 1) "s" else ""} to slice" else "Slice") }
}

@Composable
private fun CheckRow(checked: Boolean, text: String, onChange: (Boolean) -> Unit) {
    Row(
        Modifier.fillMaxWidth().clickable { onChange(!checked) },
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Checkbox(checked = checked, onCheckedChange = onChange)
        Text(text)
    }
}

@Composable
fun KeyValue(k: String, v: String) {
    Row {
        Text(k, Modifier.weight(0.4f), color = MaterialTheme.colorScheme.onSurfaceVariant, style = MaterialTheme.typography.bodyMedium)
        Text(v, Modifier.weight(0.6f), style = MaterialTheme.typography.bodyMedium)
    }
}

@Composable
private fun LevelChip(level: String, deltaE: Double?) {
    val d = deltaE?.let { "ΔE ${f0(it)} · " } ?: ""
    when (level) {
        "ok" -> StatusChip("${d}match", Tone.OK)
        "close" -> StatusChip("${d}close", Tone.WARN)
        "none" -> StatusChip("${d}no match", Tone.BAD)
        "material" -> StatusChip("wrong material", Tone.BAD)
        "merged" -> StatusChip("merged", Tone.INFO)
        "empty" -> StatusChip("empty", Tone.BAD)
        else -> StatusChip(level, Tone.IDLE)
    }
}

@Composable
private fun ToolheadPicker(spools: List<Spool>, selected: Int?, modifier: Modifier, onPick: (Int) -> Unit) {
    var open by remember { mutableStateOf(false) }
    fun label(t: Int?): String {
        val s = spools.firstOrNull { it.toolhead == t } ?: return t?.let { "T$it" } ?: "Pick a toolhead"
        return if (!s.exists) "T${s.toolhead} · empty" else "T${s.toolhead} · ${ColourNames.of(s.colour)} ${s.type}".trim()
    }
    Box(modifier) {
        OutlinedButton(onClick = { open = true }, Modifier.fillMaxWidth()) {
            Swatch(spools.firstOrNull { it.toolhead == selected }?.colour, 14.dp)
            Text(" ${label(selected)}", maxLines = 1, modifier = Modifier.padding(start = 4.dp))
        }
        DropdownMenu(expanded = open, onDismissRequest = { open = false }) {
            (0 until 4).forEach { t ->
                DropdownMenuItem(
                    text = { Text(label(t)) },
                    leadingIcon = { Swatch(spools.firstOrNull { it.toolhead == t }?.colour, 16.dp) },
                    onClick = { open = false; onPick(t) },
                )
            }
        }
    }
}

private fun creatorSummary(s: Map<String, kotlinx.serialization.json.JsonElement>): String {
    if (s.isEmpty()) return "Nothing carried over"
    val parts = mutableListOf<String>()
    val support = s["enable_support"].asStringOrNull()
    if (support == "1" || support == "true") {
        val type = s["support_type"].asStringOrNull()?.substringBefore('(')?.trim()
        parts += "${type ?: ""} supports".trim()
    } else if (support != null) parts += "no supports"
    s["brim_type"].asStringOrNull()?.let { if (it != "no_brim") parts += it.replace('_', ' ').replace("brim", "").trim().let { b -> "$b brim".trim() } }
    s["sparse_infill_density"].asStringOrNull()?.let { parts += "$it infill" }
    s["wall_loops"].asStringOrNull()?.let { parts += "$it walls" }
    return parts.ifEmpty { listOf("${s.size} settings") }.joinToString(" · ")
}
