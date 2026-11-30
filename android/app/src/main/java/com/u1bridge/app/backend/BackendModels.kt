package com.u1bridge.app.backend

import com.u1bridge.app.data.AppJson
import com.u1bridge.app.data.asArray
import com.u1bridge.app.data.asDoubleOrNull
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject

/** Backend job, docs/API.md §1.3. Every field is optional so an older or newer backend never breaks parsing. */
@Serializable
data class Job(
    val id: String = "",
    val name: String = "",
    val state: String = "",
    @SerialName("created_at") val createdAt: String? = null,
    @SerialName("updated_at") val updatedAt: String? = null,
    val analysis: Analysis? = null,
    val plan: Plan? = null,
    val questions: List<Question> = emptyList(),
    val result: JobResult? = null,
    val error: JobError? = null,
    /** Phone slicing only: overall progress 0-100 and what it's doing ("Generating supports"). */
    val progress: Int? = null,
    @SerialName("progress_text") val progressText: String? = null,
) {
    val isWorking: Boolean get() = state in WORKING_STATES
    val isTerminal: Boolean get() = state in TERMINAL_STATES

    companion object {
        const val ANALYSING = "analysing"
        const val NEEDS_INPUT = "needs_input"
        const val QUEUED = "queued"
        const val SLICING = "slicing"
        const val SLICED = "sliced"
        const val REJECTED = "rejected"
        const val FAILED = "failed"
        val WORKING_STATES = setOf(ANALYSING, QUEUED, SLICING)
        val TERMINAL_STATES = setOf(SLICED, REJECTED, FAILED)

        fun parse(text: String): Job = AppJson.decodeFromString(serializer(), text)
    }
}

@Serializable
data class Analysis(
    val plates: Int? = null,
    @SerialName("size_mm") val sizeMm: List<Double> = emptyList(),
    @SerialName("source_printer") val sourcePrinter: String? = null,
    @SerialName("creator_layer_height") val creatorLayerHeight: Double? = null,
    val filaments: List<Filament> = emptyList(),
    @SerialName("creator_settings") val creatorSettings: Map<String, JsonElement> = emptyMap(),
    @SerialName("plate_list") val plateList: List<PlateInfo> = emptyList(),
)

/** One plate of the original project (analysis.plate_list and the choose_plates question). */
@Serializable
data class PlateInfo(
    val plate: Int,
    val objects: List<String> = emptyList(),
    val instances: Int? = null,
    val filaments: List<Int> = emptyList(),
    val colours: List<String> = emptyList(),
    @SerialName("size_mm") val sizeMm: List<Double> = emptyList(),
)

@Serializable
data class CombineInfo(
    val possible: Boolean = false,
    val reason: String? = null,
)

@Serializable
data class PlateEstimate(
    @SerialName("estimate_s") val estimateS: Long? = null,
    @SerialName("estimate_text") val estimateText: String? = null,
    @SerialName("filament_g") val filamentG: Double? = null,
    @SerialName("tool_changes") val toolChanges: Int? = null,
)

@Serializable
data class Estimates(
    val state: String = "pending",
    val plates: Map<String, PlateEstimate> = emptyMap(),
    val combined: PlateEstimate? = null,
    /** Why estimates failed, when state is "failed". */
    val reason: String? = null,
) {
    val ready: Boolean get() = state == "ready"
}

@Serializable
data class Filament(
    val index: Int,
    val colour: String = "#808080",
    val type: String = "",
)

@Serializable
data class Plan(
    val assignments: List<Assignment> = emptyList(),
    @SerialName("process_preset") val processPreset: String? = null,
    @SerialName("filament_presets") val filamentPresets: List<String> = emptyList(),
    @SerialName("keep_creator_settings") val keepCreatorSettings: Boolean? = null,
    val scale: Double? = null,
    val plates: List<Int>? = null,
    val combine: Boolean? = null,
    @SerialName("toolheads_snapshot") val toolheadsSnapshot: List<ToolheadSnapshot> = emptyList(),
)

@Serializable
data class Assignment(
    val filament: Int,
    val toolhead: Int,
    @SerialName("delta_e") val deltaE: Double? = null,
    val level: String = "",
    val accepted: Boolean = false,
)

@Serializable
data class ToolheadSnapshot(
    val toolhead: Int,
    val type: String = "",
    val colour: String = "",
)

@Serializable
data class Question(
    val id: String = "",
    val kind: String = "",
    val filament: Int? = null,
    val toolhead: Int? = null,
    @SerialName("delta_e") val deltaE: Double? = null,
    val material: String? = null,
    val count: Int? = null,
    val suggestions: List<List<Int>> = emptyList(),
    @SerialName("size_mm") val sizeMm: List<Double> = emptyList(),
    /** Either a number (bed side) or [x, y]; read it with [bedSize]. */
    @SerialName("bed_mm") val bedMm: JsonElement? = null,
    val scale: Double? = null,
    @SerialName("nozzle_diameter") val nozzleDiameter: Double? = null,
    val message: String? = null,
    /** choose_plates only. */
    val plates: List<PlateInfo> = emptyList(),
    val combine: CombineInfo? = null,
    val groups: List<List<Int>>? = null,
    val estimates: Estimates? = null,
) {
    fun bedSize(): List<Double> {
        bedMm.asDoubleOrNull()?.let { return listOf(it, it) }
        return bedMm.asArray()?.mapNotNull { it.asDoubleOrNull() } ?: listOf(270.0, 270.0)
    }

    companion object {
        const val CLOSE_MATCH = "close_match"
        const val NO_MATCH = "no_match"
        const val MATERIAL_MISSING = "material_missing"
        const val TOO_MANY_COLOURS = "too_many_colours"
        const val TOO_BIG = "too_big"
        const val NOZZLE_MISMATCH = "nozzle_mismatch"
        const val CHOOSE_PLATES = "choose_plates"
    }
}

@Serializable
data class JobResult(
    @SerialName("gcode_name") val gcodeName: String = "",
    @SerialName("gcode_bytes") val gcodeBytes: Long? = null,
    @SerialName("estimate_s") val estimateS: Long? = null,
    @SerialName("estimate_text") val estimateText: String? = null,
    @SerialName("filament_g") val filamentG: List<Double> = emptyList(),
    @SerialName("toolheads_used") val toolheadsUsed: List<Int> = emptyList(),
    @SerialName("layer_count") val layerCount: Int? = null,
    @SerialName("start_options") val startOptions: JsonObject? = null,
)

@Serializable
data class JobError(
    val code: String = "internal",
    val message: String = "Something went wrong.",
    val detail: String? = null,
)

/** docs/API.md §1.4. Null fields are left out of the JSON. */
@Serializable
data class Answers(
    val accept: List<Int>? = null,
    val mapping: Map<String, Int>? = null,
    val scale: Boolean? = null,
    val printer: JsonObject? = null,
    val plates: List<Int>? = null,
    val combine: Boolean? = null,
    @SerialName("keep_creator_settings") val keepCreatorSettings: Boolean? = null,
) {
    fun toJson(): String = AppJson.encodeToString(serializer(), this)
}

@Serializable
data class Health(
    val ok: Boolean = false,
    val slicer: String? = null,
    val profiles: String? = null,
    val queue: Int? = null,
)

@Serializable
data class JobOptions(
    @SerialName("keep_creator_settings") val keepCreatorSettings: Boolean,
    /** Pre-selects plates of a multi-plate project (skips choose_plates). */
    val plates: List<Int>? = null,
    val combine: Boolean? = null,
) {
    fun toJson(): String = AppJson.encodeToString(serializer(), this)
}
