package com.u1bridge.app.local

import com.u1bridge.app.backend.Question
import kotlinx.serialization.json.JsonPrimitive
import kotlin.math.abs
import kotlin.math.max

/** A used palette entry of the project: {index, colour, type}. */
@kotlinx.serialization.Serializable
data class PaletteEntry(val index: Int, val colour: String, val type: String)

data class PlanAssignment(
    val filament: Int,
    val toolhead: Int,
    val deltaE: Double,
    val level: String,        // ok | close | none | material | merged | empty
    val accepted: Boolean,
) {
    fun toApi() = com.u1bridge.app.backend.Assignment(filament, toolhead, Py.round(deltaE, 1), level, accepted)
}

data class PlanResult(
    val assignments: List<PlanAssignment> = emptyList(),
    val questions: List<Question> = emptyList(),
    val scale: Double = 1.0,
) {
    /** filament -> toolhead, in assignment order. */
    fun mapping(): Map<Int, Int> = assignments.associate { it.filament to it.toolhead }
}

data class PlanInput(
    val filaments: List<PaletteEntry>,
    val heads: List<Head>,
    val sizeMm: List<Double>,
    val bedMm: Double = 270.0,
    val marginMm: Double = 5.0,
    val nozzleMm: Double = 0.4,
    val ok: Double = 10.0,
    val close: Double = 25.0,
    val overrides: Map<Int, Int> = emptyMap(),     // filament -> toolhead (user)
    val accepted: Map<Int, Int> = emptyMap(),      // filament -> toolhead it was accepted on
    val scaleAccepted: Boolean = false,
)

/**
 * Port of backend/app/planner.py: which toolhead prints each filament, and what to ask.
 *
 * Material must match; minimise total CIEDE2000 ΔE over all assignments; ΔE ≤ ok auto-accepts,
 * ≤ close asks, above that is "no match"; more than 4 colours, missing materials, wrong nozzles and
 * models too big for the bed stop and ask. Never guess.
 */
object Planner {
    const val MATERIAL_PENALTY = 10_000.0

    private fun cost(f: PaletteEntry, h: Head): Double {
        if (!h.present) return MATERIAL_PENALTY * 2
        val d = Colour.deltaE(f.colour, h.colour)
        return d + if (PrinterHeads.normMaterial(f.type) != h.material) MATERIAL_PENALTY else 0.0
    }

    /** itertools.permutations(items, k), in the same order. */
    private fun <T> permutations(items: List<T>, k: Int, block: (List<T>) -> Unit) {
        val used = BooleanArray(items.size)
        val cur = ArrayList<T>(k)
        fun rec() {
            if (cur.size == k) { block(cur); return }
            for (i in items.indices) {
                if (used[i]) continue
                used[i] = true; cur.add(items[i])
                rec()
                cur.removeAt(cur.size - 1); used[i] = false
            }
        }
        rec()
    }

    /** Assign free filaments to distinct free heads, minimising total cost. */
    private fun bestAssignment(fils: List<PaletteEntry>, heads: List<Head>, fixed: Map<Int, Int>): Map<Int, Int> {
        val freeF = fils.filter { it.index !in fixed }
        val taken = fixed.values.toSet()
        val freeH = heads.filter { it.index !in taken }
        val result = LinkedHashMap(fixed)
        if (freeF.isEmpty()) return result
        var best: List<Head>? = null
        var bestCost: Double? = null
        val k = minOf(freeF.size, freeH.size)
        permutations(freeH, k) { combo ->
            var c = 0.0
            for (i in combo.indices) c += cost(freeF[i], combo[i])
            if (bestCost == null || c < bestCost!!) { best = combo.toList(); bestCost = c }
        }
        best?.forEachIndexed { i, h -> result[freeF[i].index] = h.index }
        return result
    }

    /** Greedy nearest-colour merges (same material first) until at most `target` remain. */
    fun mergeSuggestions(fils: List<PaletteEntry>, target: Int = 4): List<List<Int>> {
        val groups = fils.map { mutableListOf(it) }.toMutableList()
        val out = mutableListOf<List<Int>>()
        while (groups.size > target) {
            var best: Triple<Double, Int, Int>? = null
            for (i in groups.indices) for (j in i + 1 until groups.size) {
                val a = groups[i]; val b = groups[j]
                val pen = if (PrinterHeads.normMaterial(a[0].type) == PrinterHeads.normMaterial(b[0].type)) 0.0 else 1000.0
                val d = pen + Colour.deltaE(a[0].colour, b[0].colour)
                if (best == null || d < best.first) best = Triple(d, i, j)
            }
            val (_, i, j) = best!!
            out.add(listOf(groups[j][0].index, groups[i][0].index))
            groups[i].addAll(groups[j])
            groups.removeAt(j)
        }
        return out
    }

    fun plan(inp: PlanInput): PlanResult {
        val questions = mutableListOf<Question>()
        val assignments = mutableListOf<PlanAssignment>()
        var scale = 1.0
        val fils = inp.filaments
        val heads = inp.heads.associateBy { it.index }
        val present = inp.heads.filter { it.present }

        // --- bed fit -------------------------------------------------------------------------
        val usable = inp.bedMm - 2 * inp.marginMm
        val w = inp.sizeMm[0]
        val d = inp.sizeMm[1]
        if (max(w, d) > usable) {
            val s = Py.round(usable / max(w, d), 3)
            if (inp.scaleAccepted) {
                scale = s
            } else {
                questions.add(Question(
                    id = "q_too_big", kind = Question.TOO_BIG, sizeMm = listOf(Py.round(w, 1), Py.round(d, 1)),
                    bedMm = JsonPrimitive(inp.bedMm), scale = s,
                    message = "Too big for the U1 bed: ${Py.f(w, 0)} × ${Py.f(d, 0)} mm (bed ${Py.f(inp.bedMm, 0)} × ${Py.f(inp.bedMm, 0)} mm). " +
                        "Scale to ${Py.f(s * 100, 0)}% (${Py.f(w * s, 0)} × ${Py.f(d * s, 0)} mm)? Everything shrinks, including thickness.",
                ))
            }
        }

        // --- assignment ------------------------------------------------------------------------
        val overrides = LinkedHashMap<Int, Int>()
        for ((f, t) in inp.overrides) if (fils.any { it.index == f } && t in heads) overrides[f] = t
        val covered = overrides.keys.containsAll(fils.map { it.index })
        if (fils.size > 4 && !covered) {
            questions.add(Question(
                id = "q_too_many", kind = Question.TOO_MANY_COLOURS, count = fils.size,
                suggestions = mergeSuggestions(fils),
                message = "This model uses ${fils.size} colours; the U1 has 4 toolheads. Choose which colours to merge.",
            ))
            return PlanResult(assignments, questions, scale)
        }
        if (fils.size > present.size && !covered) {
            questions.add(Question(
                id = "q_too_many", kind = Question.TOO_MANY_COLOURS, count = fils.size,
                suggestions = mergeSuggestions(fils, max(1, present.size)),
                message = "This model uses ${fils.size} colours but only ${present.size} toolheads have filament.",
            ))
            return PlanResult(assignments, questions, scale)
        }

        val mapping = bestAssignment(fils, heads.keys.sorted().map { heads.getValue(it) }, overrides)
        val counts = HashMap<Int, Int>()
        for (t in mapping.values) counts[t] = (counts[t] ?: 0) + 1

        for (f in fils) {
            val t = mapping[f.index] ?: error("no toolhead for filament ${f.index}")
            val h = heads.getValue(t)
            val de = if (h.present) Colour.deltaE(f.colour, h.colour) else 99.0
            val mat = PrinterHeads.normMaterial(f.type)
            val level = when {
                !h.present -> "empty"
                mat != h.material -> "material"
                (counts[t] ?: 0) > 1 -> "merged"
                de <= inp.ok -> "ok"
                de <= inp.close -> "close"
                else -> "none"
            }
            val accepted = level == "ok" || level == "merged" || inp.accepted[f.index] == t
            assignments.add(PlanAssignment(f.index, t, de, level, accepted))
            val fname = Colour.colourName(f.colour)
            val hname = Colour.colourName(h.colour)
            when {
                level == "empty" -> questions.add(Question(
                    id = "q_material_${f.index}", kind = Question.MATERIAL_MISSING, filament = f.index, material = mat,
                    message = "T$t is empty. Load $mat or pick another toolhead for $fname.",
                ))
                level == "material" -> {
                    val has = present.filter { it.material == mat }
                    val msg = if (has.isEmpty()) "The model wants $mat for $fname; nothing loaded is $mat."
                    else "$fname needs $mat, but T$t has ${h.material}. Pick a $mat toolhead."
                    questions.add(Question(id = "q_material_${f.index}", kind = Question.MATERIAL_MISSING, filament = f.index,
                        material = mat, message = msg))
                }
                level == "close" && !accepted -> questions.add(Question(
                    id = "q_close_${f.index}", kind = Question.CLOSE_MATCH, filament = f.index, toolhead = t,
                    deltaE = Py.round(de, 1),
                    message = "$fname is only a close match for $hname on T$t (ΔE ${Py.f(de, 0)}).",
                ))
                level == "none" && !accepted -> questions.add(Question(
                    id = "q_none_${f.index}", kind = Question.NO_MATCH, filament = f.index, toolhead = t,
                    deltaE = Py.round(de, 1),
                    message = "$fname isn't loaded. The closest is $hname on T$t (ΔE ${Py.f(de, 0)}). " +
                        "Load ${fname.lowercase()} $mat and refresh, or print it in ${hname.lowercase()}.",
                ))
            }
            if (h.present && abs(h.nozzle - inp.nozzleMm) > 1e-3) {
                questions.add(Question(
                    id = "q_nozzle_$t", kind = Question.NOZZLE_MISMATCH, toolhead = t, nozzleDiameter = h.nozzle,
                    message = "T$t has a ${Py.repr(h.nozzle)} mm nozzle; only ${Py.repr(inp.nozzleMm)} mm is supported.",
                ))
            }
        }
        // de-duplicate nozzle questions
        val seen = HashSet<String>()
        val qs = questions.filter { seen.add(it.id) }
        return PlanResult(assignments, qs, scale)
    }
}
