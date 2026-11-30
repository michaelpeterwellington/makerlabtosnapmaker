package com.u1bridge.app.printer

import com.u1bridge.app.data.AppJson
import com.u1bridge.app.data.asArray
import com.u1bridge.app.data.asDoubleOrNull
import com.u1bridge.app.data.asIntOrNull
import com.u1bridge.app.data.asLooseBoolean
import com.u1bridge.app.data.asObject
import com.u1bridge.app.data.asStringOrNull
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject

/** One physical toolhead as read from the printer. [colour] is `#RRGGBB` upper case. */
@Serializable
data class Spool(
    val toolhead: Int,
    val vendor: String = "",
    val type: String = "",
    val subType: String = "",
    val colour: String = "#808080",
    val exists: Boolean = false,
    val nozzleDiameter: Double? = null,
    val nozzleVolumeType: String? = null,
) {
    /** "Snapmaker PLA Matte", leaving out empty / "NONE" parts. */
    val description: String
        get() = listOf(vendor, type, subType)
            .filter { it.isNotBlank() && !it.equals("NONE", ignoreCase = true) }
            .joinToString(" ")
}

/** What the app gets from one spools query: parsed spools for the UI and the raw JSON for the backend (§1.1). */
data class SpoolsReading(val spools: List<Spool>, val printerState: JsonObject)

data class PrintStatus(
    val state: String,
    val filename: String?,
    val progress: Double,
    val currentLayer: Int?,
    val totalLayer: Int?,
    val printDurationS: Double?,
    val message: String?,
) {
    val isBusy: Boolean get() = state == "printing" || state == "paused"
    val percent: Int get() = (progress.coerceIn(0.0, 1.0) * 100).toInt()
}

data class ServerInfo(val klippyState: String) {
    val ready: Boolean get() = klippyState == "ready"
}

class MoonrakerFormatException(message: String) : Exception(message)

/** Pure parsing and building for the Moonraker subset in docs/API.md §2. No I/O here. */
object Moonraker {
    const val TOOLHEADS = 4
    val EXTRUDER_OBJECTS = listOf("extruder", "extruder1", "extruder2", "extruder3")

    val SPOOLS_QUERY: String = buildString {
        append("print_task_config=filament_vendor,filament_type,filament_sub_type,filament_color_rgba,filament_exist")
        EXTRUDER_OBJECTS.forEach { append("&").append(it).append("=nozzle_diameter,nozzle_volume_type") }
    }

    const val STATUS_QUERY = "print_stats&virtual_sdcard&display_status"

    /** `result.status` of a `/printer/objects/query` response. */
    fun statusObject(response: String): JsonObject {
        val root = runCatching { AppJson.parseToJsonElement(response).asObject() }.getOrNull()
            ?: throw MoonrakerFormatException("The printer sent something that isn't JSON.")
        return root["result"].asObject()?.get("status").asObject()
            ?: throw MoonrakerFormatException("The printer's reply has no result.status.")
    }

    fun parseSpools(response: String): SpoolsReading {
        val status = statusObject(response)
        val ptc = status["print_task_config"].asObject()
            ?: throw MoonrakerFormatException("The printer didn't report print_task_config (is this a Snapmaker U1?).")
        return SpoolsReading(spoolsFromStatus(status, ptc), buildPrinterState(status))
    }

    /** The printer JSON the backend wants (§1.1): print_task_config as-is plus the four extruders in order. */
    fun buildPrinterState(status: JsonObject): JsonObject = buildJsonObject {
        put("print_task_config", status["print_task_config"].asObject() ?: JsonObject(emptyMap()))
        put("extruders", JsonArray(EXTRUDER_OBJECTS.map { status[it].asObject() ?: JsonObject(emptyMap()) }))
    }

    private fun spoolsFromStatus(status: JsonObject, ptc: JsonObject): List<Spool> {
        fun strings(key: String) = ptc[key].asArray()?.map { it.asStringOrNull().orEmpty() } ?: emptyList()
        val vendors = strings("filament_vendor")
        val types = strings("filament_type")
        val subTypes = strings("filament_sub_type")
        val colours = strings("filament_color_rgba")
        val exist = ptc["filament_exist"].asArray()?.map { it.asLooseBoolean() ?: false } ?: emptyList()
        return (0 until TOOLHEADS).map { t ->
            val ex = status[EXTRUDER_OBJECTS[t]].asObject()
            Spool(
                toolhead = t,
                vendor = vendors.getOrElse(t) { "" },
                type = types.getOrElse(t) { "" },
                subType = subTypes.getOrElse(t) { "" },
                colour = colourFromRgba(colours.getOrNull(t)),
                exists = exist.getOrElse(t) { false },
                nozzleDiameter = ex?.get("nozzle_diameter").asDoubleOrNull(),
                nozzleVolumeType = ex?.get("nozzle_volume_type").asStringOrNull(),
            )
        }
    }

    /** `"c3322aff"` → `"#C3322A"`. Anything unreadable becomes mid grey. */
    fun colourFromRgba(rgba: String?): String {
        val hex = rgba?.trim()?.removePrefix("#").orEmpty()
        if (hex.length < 6 || !hex.take(6).all { it.isDigit() || it.lowercaseChar() in 'a'..'f' }) return "#808080"
        return "#" + hex.take(6).uppercase()
    }

    fun parseStatus(response: String): PrintStatus {
        val status = statusObject(response)
        val ps = status["print_stats"].asObject() ?: JsonObject(emptyMap())
        val info = ps["info"].asObject()
        val vsd = status["virtual_sdcard"].asObject()
        val display = status["display_status"].asObject()
        val progress = vsd?.get("progress").asDoubleOrNull() ?: display?.get("progress").asDoubleOrNull() ?: 0.0
        return PrintStatus(
            state = ps["state"].asStringOrNull() ?: "standby",
            filename = ps["filename"].asStringOrNull()?.takeIf { it.isNotBlank() },
            progress = progress,
            currentLayer = info?.get("current_layer").asIntOrNull(),
            totalLayer = info?.get("total_layer").asIntOrNull(),
            printDurationS = ps["print_duration"].asDoubleOrNull(),
            message = ps["message"].asStringOrNull()?.takeIf { it.isNotBlank() },
        )
    }

    fun parseServerInfo(response: String): ServerInfo {
        val root = runCatching { AppJson.parseToJsonElement(response).asObject() }.getOrNull()
            ?: throw MoonrakerFormatException("The printer sent something that isn't JSON.")
        val result = root["result"].asObject() ?: root
        return ServerInfo(result["klippy_state"].asStringOrNull() ?: "unknown")
    }

    /** `201 {"result": {"item": {"path": "x.gcode"}}}` → `x.gcode`. */
    fun parseUploadPath(response: String, fallback: String): String {
        val root = runCatching { AppJson.parseToJsonElement(response).asObject() }.getOrNull() ?: return fallback
        val result = root["result"].asObject() ?: root
        return result["item"].asObject()?.get("path").asStringOrNull()?.takeIf { it.isNotBlank() } ?: fallback
    }
}
