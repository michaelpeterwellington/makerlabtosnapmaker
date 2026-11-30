package com.u1bridge.app.local

import com.u1bridge.app.backend.ToolheadSnapshot
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.longOrNull

/** Port of backend/app/printer.py: the printer state the app reads (raw Moonraker objects) → toolheads. */
data class Head(
    val index: Int,              // physical toolhead 0..3
    val present: Boolean,
    val vendor: String,
    val type: String,            // main type as the printer reports it, e.g. PLA, PETG
    val subType: String,         // e.g. Basic, Matte, HF; "" when none
    val colour: String,          // #RRGGBB
    val nozzle: Double,
    val material: String,        // normalised for matching, e.g. PLA, PETG, PLA-CF
) {
    fun label(): String =
        listOf(if (vendor.isNotEmpty() && vendor != "Generic") vendor else "", type, subType)
            .filter { it.isNotEmpty() }.joinToString(" ").ifEmpty { "empty" }
}

object PrinterHeads {
    private val WS = Regex("\\s+")
    private val SPLIT = Regex("[-\\s]")

    /**
     * Normalise filament type names from Bambu projects and the U1 to comparable materials.
     * 'PLA', 'PLA Basic', 'PLA+' -> PLA; 'PETG-HF', 'PETG HF' -> PETG; 'PLA-CF' stays PLA-CF;
     * Bambu 'PLA-S' / 'Support For PLA' -> SUPPORT-PLA.
     */
    fun normMaterial(t: String?, sub: String? = null): String {
        var s = (if (t.isNullOrEmpty()) "PLA" else t).uppercase().replace("_", "-").trim()
        val subU = (sub ?: "").uppercase()
        if ("SUPPORT" in s || s == "PLA-S" || s == "S-PLA" || subU == "SUPPORT") {
            return "SUPPORT-" + if ("PETG" in s) "PETG" else "PLA"
        }
        s = WS.replace(s, "-")
        s = s.replace("PLA+", "PLA")
        var fibre = ""
        for (f in listOf("-CF", "-GF")) {
            if (f in s || (subU.isNotEmpty() && f.substring(1) in subU)) fibre = f
        }
        var base = s.split(SPLIT)[0]
        if (base.startsWith("PETG") || base.startsWith("PCTG")) base = base.substring(0, 4)
        if (base.startsWith("TPU") || base.startsWith("TPE") || base.startsWith("PEBA")) base = "TPU"
        return base + fibre
    }

    private fun arr(d: JsonObject, key: String, n: Int): List<JsonElement?> {
        val v = d[key] as? JsonArray ?: return List(n) { null }
        return (v.toList() + List(n) { null }).take(n)
    }

    /** `str(x or default)` for one array element. */
    private fun strOr(e: JsonElement?, default: String): String = if (Py.truthy(e)) Py.str(e) else default

    fun parsePrinter(state: JsonObject?): List<Head> {
        val ptc = state?.get("print_task_config") as? JsonObject ?: JsonObject(emptyMap())
        val ex = state?.get("extruders") as? JsonArray ?: JsonArray(emptyList())
        val vendors = arr(ptc, "filament_vendor", 4).map { it ?: JsonPrimitive("NONE") }
        val types = arr(ptc, "filament_type", 4).map { it ?: JsonPrimitive("NONE") }
        val subs = arr(ptc, "filament_sub_type", 4).map { it ?: JsonPrimitive("NONE") }
        val rgba = arr(ptc, "filament_color_rgba", 4)
        val legacy = arr(ptc, "filament_color", 4)
        val exist = ptc["filament_exist"]
        return (0 until 4).map { i ->
            val t = strOr(types[i], "NONE")
            val present = (if (exist is JsonArray && i < exist.size) Py.truthy(exist[i]) else t != "NONE") && t != "NONE"
            val legacyInt = (legacy[i] as? JsonPrimitive)?.takeIf { !it.isString && it !is JsonNull }?.longOrNull
            val colour = when {
                Py.truthy(rgba[i]) -> Colour.normHex(Py.str(rgba[i]).take(6))
                legacyInt != null -> "#%06X".format(legacyInt and 0xFFFFFF)
                else -> "#FFFFFF"
            }
            var sub = strOr(subs[i], "")
            if (sub.uppercase() == "NONE") sub = ""
            var vendor = strOr(vendors[i], "")
            if (vendor.uppercase() == "NONE") vendor = ""
            val e = ex.getOrNull(i) as? JsonObject ?: JsonObject(emptyMap())
            val nozzle = when (val nd = e["nozzle_diameter"]) {
                null -> 0.4
                is JsonPrimitive -> if (nd is JsonNull) 0.4 else nd.doubleOrNull ?: nd.content.trim().toDoubleOrNull() ?: 0.4
                else -> 0.4
            }
            Head(i, present, vendor, if (present) t else "", if (present) sub else "", colour, nozzle,
                if (present) normMaterial(t, sub) else "")
        }
    }

    fun snapshot(heads: List<Head>, used: List<Int>): List<ToolheadSnapshot> =
        heads.filter { it.index in used }.map { ToolheadSnapshot(it.index, it.type, it.colour) }
}
