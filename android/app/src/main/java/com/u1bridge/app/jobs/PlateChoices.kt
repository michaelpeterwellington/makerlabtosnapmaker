package com.u1bridge.app.jobs

import com.u1bridge.app.backend.Answers
import com.u1bridge.app.backend.Estimates
import com.u1bridge.app.backend.Question
import kotlin.math.roundToLong

/** What the user picked on the "Choose what to print" card. */
sealed interface PlateChoice {
    data class One(val plate: Int) : PlateChoice
    data object Queue : PlateChoice
    data object Combine : PlateChoice
    data object Group : PlateChoice

    /** Stable string form, for rememberSaveable. */
    val key: String
        get() = when (this) {
            is One -> "one:$plate"
            Queue -> "queue"
            Combine -> "combine"
            Group -> "group"
        }

    companion object {
        fun fromKey(k: String?): PlateChoice? = when {
            k == null -> null
            k.startsWith("one:") -> k.removePrefix("one:").toIntOrNull()?.let(::One)
            k == "queue" -> Queue
            k == "combine" -> Combine
            k == "group" -> Group
            else -> null
        }
    }
}

/** An extra job to create from the same 3MF (queue / group by colour). */
data class ExtraJob(val plates: List<Int>, val combine: Boolean?)

/** How a choice is carried out (docs/API.md §1.3 "Multi-plate projects"). */
data class ChoicePlan(val answer: Answers, val thisPlates: List<Int>, val thisCombine: Boolean?, val extras: List<ExtraJob>)

data class EstimateSum(val seconds: Long, val grams: Double)

object PlateChoices {
    fun allPlates(q: Question): List<Int> = q.plates.map { it.plate }.sorted()

    /** Prints in order: each group (or plate) becomes one job; the first is answered on this job. */
    private fun planFor(batches: List<List<Int>>): ChoicePlan {
        val first = batches.first()
        val firstCombine = if (first.size > 1) true else null
        return ChoicePlan(
            answer = Answers(plates = first, combine = firstCombine),
            thisPlates = first,
            thisCombine = firstCombine,
            extras = batches.drop(1).map { ExtraJob(it, if (it.size > 1) true else null) },
        )
    }

    fun plan(choice: PlateChoice, q: Question): ChoicePlan = when (choice) {
        is PlateChoice.One -> ChoicePlan(Answers(plates = listOf(choice.plate)), listOf(choice.plate), null, emptyList())
        PlateChoice.Queue -> planFor(allPlates(q).map { listOf(it) })
        PlateChoice.Combine -> allPlates(q).let { ChoicePlan(Answers(plates = it, combine = true), it, true, emptyList()) }
        PlateChoice.Group -> planFor(q.groups.orEmpty().filter { it.isNotEmpty() }.ifEmpty { allPlates(q).map { listOf(it) } })
    }

    /** Sum of per-plate estimates; null until estimates are ready or if a plate is missing. */
    fun sum(estimates: Estimates?, plates: List<Int>): EstimateSum? {
        if (estimates == null || !estimates.ready) return null
        var s = 0L
        var g = 0.0
        for (p in plates) {
            val e = estimates.plates[p.toString()] ?: return null
            s += e.estimateS ?: return null
            g += e.filamentG ?: 0.0
        }
        return EstimateSum(s, g)
    }

    /** 23564 s → "6h 33m"; 2742 s → "46m" (nearest minute). */
    fun formatDuration(seconds: Long): String {
        val minutes = (seconds / 60.0).roundToLong()
        val h = minutes / 60
        val m = minutes % 60
        return if (h > 0) "${h}h %02dm".format(m) else "${m}m"
    }

    fun formatGrams(g: Double): String = "${g.roundToLong()} g"

    private fun prints(n: Int) = if (n == 1) "1 print" else "$n prints"

    private const val PENDING = "working out times…"

    private fun timesOrPending(e: Estimates?, sum: EstimateSum?): String? = when {
        sum != null -> "${formatDuration(sum.seconds)} · ${formatGrams(sum.grams)}"
        e == null || e.state == "pending" -> PENDING
        else -> null // estimates failed: leave times out
    }

    /** "3 prints · 6h 33m · 239 g" */
    fun queueSummary(q: Question): String {
        val plates = allPlates(q)
        return listOfNotNull(prints(plates.size), timesOrPending(q.estimates, sum(q.estimates, plates))).joinToString(" · ")
    }

    /** "1 print · 9h 03m · 281 g · 501 colour changes" */
    fun combineSummary(q: Question): String {
        val e = q.estimates
        val c = e?.combined
        val times = when {
            e != null && e.ready && c?.estimateS != null -> buildString {
                append(c.estimateText ?: formatDuration(c.estimateS))
                c.filamentG?.let { append(" · ").append(formatGrams(it)) }
                c.toolChanges?.let { append(" · $it colour changes") }
            }
            e == null || e.state == "pending" -> PENDING
            else -> null
        }
        return listOfNotNull("1 print", times).joinToString(" · ")
    }

    fun plateLabel(plates: List<Int>): String =
        if (plates.size == 1) "plate ${plates[0]}" else "plates " + plates.joinToString(" + ")

    /** "2 prints: plates 1 + 3 (grey), then plate 2 (orange) · 6h 33m · 239 g" */
    fun groupSummary(q: Question, colourName: (String) -> String): String {
        val groups = q.groups.orEmpty().filter { it.isNotEmpty() }
        val parts = groups.joinToString(", then ") { g ->
            val colours = q.plates.firstOrNull { it.plate == g.first() }?.colours.orEmpty()
            val names = colours.map { colourName(it).lowercase() }.distinct().joinToString(", ")
            plateLabel(g) + if (names.isNotEmpty()) " ($names)" else ""
        }
        val times = timesOrPending(q.estimates, sum(q.estimates, groups.flatten()))
        return listOfNotNull("${prints(groups.size)}: $parts", times).joinToString(" · ")
    }

    /** Estimate text for one plate, or null. */
    fun plateEstimate(q: Question, plate: Int): String? {
        val e = q.estimates ?: return null
        if (!e.ready) return null
        val p = e.plates[plate.toString()] ?: return null
        val t = p.estimateText ?: p.estimateS?.let(::formatDuration)
        return listOfNotNull(t, p.filamentG?.let(::formatGrams)).joinToString(" · ").ifEmpty { null }
    }

    /** Row title inside a sibling group, where the header already names the model: "Plate 2" / "Plates 1 + 3". */
    fun rowTitle(job: LocalJob): String {
        val p = job.plates.orEmpty()
        return if (p.isEmpty()) job.name else plateLabel(p).replaceFirstChar { it.uppercase() }
    }

    /** "Mini Rotatable Skadis Organizer · plate 2" / "… · plates 1+3". */
    fun siblingName(base: String, plates: List<Int>): String = when {
        plates.isEmpty() -> base
        plates.size == 1 -> "$base · plate ${plates[0]}"
        else -> "$base · plates ${plates.joinToString("+")}"
    }

    /** Jobs of the same project, in plate order. */
    fun siblings(job: LocalJob, all: List<LocalJob>): List<LocalJob> {
        val g = job.groupId ?: return listOf(job)
        return all.filter { it.groupId == g }.sortedWith(compareBy({ it.plates?.firstOrNull() ?: Int.MAX_VALUE }, { it.createdAt }))
    }

    private fun shortLabel(j: LocalJob): String {
        val p = j.plates.orEmpty()
        return if (p.size == 1) "plate ${p[0]}" else "plates " + p.joinToString("+")
    }

    private fun whatNext(j: LocalJob): String = when (j.display) {
        DisplayState.READY -> "is ready to send"
        DisplayState.ON_PRINTER -> "is on the printer, waiting for you"
        DisplayState.NEEDS -> "needs your input"
        DisplayState.SLICING, DisplayState.SUBMITTING -> "is slicing"
        DisplayState.UPLOADING -> "is being sent"
        DisplayState.PRINTING, DisplayState.STARTING -> "is printing"
        else -> "needs a look"
    }

    /**
     * Body of the "print finished" notification when the job has siblings, e.g.
     * "Plate 2 of 3 done · next: plate 3 is ready to send". Null for a lone job.
     */
    fun finishedText(job: LocalJob, all: List<LocalJob>): String? {
        val sibs = siblings(job, all)
        if (sibs.size < 2) return null
        val idx = sibs.indexOfFirst { it.localId == job.localId }
        if (idx < 0) return null
        val head = if (sibs.all { it.plates?.size == 1 } && job.plates?.size == 1) {
            "Plate ${job.plates[0]} of ${sibs.size} done"
        } else {
            "${shortLabel(job).replaceFirstChar { it.uppercase() }} done (${idx + 1} of ${sibs.size})"
        }
        val finished = setOf(DisplayState.DONE, DisplayState.CANCELLED, DisplayState.PRINT_FAILED)
        val next = (sibs.drop(idx + 1) + sibs.take(idx)).firstOrNull { it.display !in finished }
        return if (next == null) "$head · all plates printed" else "$head · next: ${shortLabel(next)} ${whatNext(next)}"
    }
}

/** A Jobs-list entry: a header for a multi-plate project, or a job row. */
sealed interface ListEntry {
    data class Header(val groupId: String, val title: String, val count: Int) : ListEntry
    data class Row(val job: LocalJob, val inGroup: Boolean) : ListEntry
}

/** Sorted list with siblings kept together (in plate order) under a header, at their best-ranked member's place. */
fun groupForList(jobs: List<LocalJob>): List<ListEntry> {
    val out = mutableListOf<ListEntry>()
    val seen = mutableSetOf<String>()
    for (j in sortForList(jobs)) {
        val g = j.groupId
        if (g == null) { out += ListEntry.Row(j, false); continue }
        if (!seen.add(g)) continue
        val sibs = PlateChoices.siblings(j, jobs)
        if (sibs.size < 2) { out += ListEntry.Row(j, false); continue }
        out += ListEntry.Header(g, sibs.first().baseName ?: j.baseName ?: j.name, sibs.size)
        sibs.forEach { out += ListEntry.Row(it, true) }
    }
    return out
}
