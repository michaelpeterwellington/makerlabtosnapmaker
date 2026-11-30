package com.u1bridge.app.local

import com.u1bridge.app.data.AppJson
import com.u1bridge.app.local.engine.EngineResult
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.intOrNull
import java.io.File
import java.io.RandomAccessFile

/** A failed slice, with the code/message the app shows (job.error). Port of slicer.SliceError. */
class SliceError(
    val code: String,
    override val message: String,
    val detail: String = "",
    /** Config keys the slicer's validator rejected (drives the creator-settings retry in the job store). */
    val invalidKeys: List<String> = emptyList(),
) : Exception(message)

/** Port of slicer.SliceOutput. */
data class SliceOutput(
    val gcode: File,
    val estimateS: Int,
    val estimateText: String,
    val filamentG: List<Double>,
    val layerCount: Int,
    val logTail: String = "",
    val command: List<String> = emptyList(),
)

/** Port of the output-reading helpers of backend/app/slicer.py, plus the engine error mapping. */
object SlicerOutput {
    /** filament_colour of a prepared 3MF (one entry per toolhead), as slicer.project_colours. */
    fun projectColours(model: File): List<String> = runCatching {
        Zip(model).use { z ->
            val cfg = AppJson.parseToJsonElement(z.text("Metadata/project_settings.config")) as? JsonObject
            (cfg?.get("filament_colour") as? kotlinx.serialization.json.JsonArray)
                ?.mapNotNull { (it as? JsonPrimitive)?.takeIf { p -> p.isString }?.content } ?: emptyList()
        }
    }.getOrDefault(emptyList())

    /** Plain-English versions of the slicer's result codes we've seen. */
    val KNOWN = mapOf(
        -50 to "Nothing fits inside the U1's print area. The model may be too big or off the bed.",
        -17 to "The U1 printer and process presets didn't match (internal profile problem).",
        -24 to "The slicer refused the file version.",
    )

    private val INVALID_RE = Regex("^([a-z0-9_]+): .*(?:not in range|invalid|not valid)", RegexOption.MULTILINE)
    private val DURATION_RE = Regex("(\\d+)\\s*([dhms])")
    private val EST_RE = Regex("^; estimated printing time \\(normal mode\\) = (.+)$", RegexOption.MULTILINE)
    private val GRAMS_RE = Regex("^; filament used \\[g\\] = (.+)$", RegexOption.MULTILINE)
    private val LAYERS_TAIL_RE = Regex("^; total layers count = (\\d+)", RegexOption.MULTILINE)
    private val LAYERS_HEAD_RE = Regex("^; total layer number: (\\d+)", RegexOption.MULTILINE)
    private val CHANGES_RE = Regex("^; total filament change = (\\d+)", RegexOption.MULTILINE)

    /** Keys the slicer's validator rejected ('Param values in 3mf/config error:' block of its log). */
    fun invalidKeys(log: String): List<String> {
        val marker = "Param values in 3mf/config error"
        val at = log.indexOf(marker)
        if (at < 0) return emptyList()
        return INVALID_RE.findAll(log.substring(at + marker.length)).map { it.groupValues[1] }.toList()
    }

    fun parseDuration(text: String): Int {
        var total = 0
        for (m in DURATION_RE.findAll(text)) {
            total += m.groupValues[1].toInt() * when (m.groupValues[2]) { "d" -> 86400; "h" -> 3600; "m" -> 60; else -> 1 }
        }
        return total
    }

    fun shortDuration(seconds: Int): String {
        val mins = Py.roundInt(seconds / 60.0)
        val h = Math.floorDiv(mins, 60L)
        val m = Math.floorMod(mins, 60L)
        return if (h != 0L) "${h}h ${m.toString().padStart(2, '0')}m" else "${m}m"
    }

    private fun headTail(gcode: File): Pair<String, String> = RandomAccessFile(gcode, "r").use { f ->
        val size = f.length()
        val head = ByteArray(minOf(4096L, size).toInt()).also { f.readFully(it) }
        val start = maxOf(0L, size - 300_000)
        f.seek(start)
        val tail = ByteArray((size - start).toInt()).also { f.readFully(it) }
        String(head, Charsets.UTF_8) to String(tail, Charsets.UTF_8)
    }

    /** (estimate seconds, grams per tool padded to 4, layer count) from the G-code footer/header. */
    fun parseFooter(gcode: File): Triple<Int, List<Double>, Int> {
        val (head, tail) = headTail(gcode)
        val est = EST_RE.find(tail)
        val grams = GRAMS_RE.find(tail)
        val layers = LAYERS_TAIL_RE.find(tail) ?: LAYERS_HEAD_RE.find(head)
        val g = grams?.groupValues?.get(1)?.split(",")?.map { it.trim().toDouble() } ?: emptyList()
        val g4 = (g + List(4) { 0.0 }).take(4)
        return Triple(est?.let { parseDuration(it.groupValues[1]) } ?: 0, g4, layers?.groupValues?.get(1)?.toInt() ?: 0)
    }

    fun toolChanges(gcode: File): Int {
        val (_, tail) = headTail(gcode)
        return CHANGES_RE.find(tail)?.groupValues?.get(1)?.toInt() ?: 0
    }

    /** `plate_*.gcode` in [dir], in Python's sorted() order. */
    fun plateGcodes(dir: File): List<File> =
        dir.listFiles { f -> f.isFile && f.name.startsWith("plate_") && f.name.endsWith(".gcode") }?.sortedBy { it.name } ?: emptyList()

    /**
     * What run_orca did after the process exited, for an engine result: write slicer.log, map errors
     * to [SliceError] exactly like slicer.py, and read the footer of the first plate's G-code.
     *
     * The engine may also write the CLI's `result.json` ({return_code, error_string}) into the output
     * directory; when present it is preferred over exitCode/message, as in run_orca.
     */
    fun fromEngine(res: EngineResult, outDir: File, command: List<String>): SliceOutput {
        outDir.mkdirs()
        File(outDir, "slicer.log").writeText(res.log)
        val tail = res.log.lines().let { if (it.lastOrNull() == "") it.dropLast(1) else it }.takeLast(40).joinToString("\n")
        val result: JsonObject? = File(outDir, "result.json").takeIf { it.exists() }?.let {
            runCatching { AppJson.parseToJsonElement(it.readText()) as? JsonObject }.getOrNull()
        }
        val hasResult = result != null || res.message.isNotBlank()
        val gcodes = plateGcodes(outDir).ifEmpty { listOfNotNull(res.gcode?.takeIf { it.exists() }) }
        if (res.exitCode == 139 || res.exitCode == -11 || (res.exitCode != 0 && !hasResult)) {
            throw SliceError("slicer_crashed", "The slicer crashed on this model. It's a slicer bug, not something you did.",
                "exit ${res.exitCode}\n$tail")
        }
        if (res.exitCode != 0 || gcodes.isEmpty()) {
            val rc: Int? = (result?.get("return_code") as? JsonPrimitive)?.intOrNull ?: res.exitCode.takeIf { it != 0 }
            val errorString = (result?.get("error_string") as? JsonPrimitive)?.content ?: res.message.ifBlank { null }
            val msg = rc?.let { KNOWN[it] } ?: errorString?.takeIf { it.isNotEmpty() } ?: "The slicer reported an error."
            throw SliceError("slicer_error", msg, "exit ${res.exitCode}, return_code ${rc ?: "None"}: ${errorString ?: "None"}\n$tail")
        }
        val (est, grams, layers) = parseFooter(gcodes[0])
        return SliceOutput(gcodes[0], est, shortDuration(est), grams, layers, tail, command)
    }
}
