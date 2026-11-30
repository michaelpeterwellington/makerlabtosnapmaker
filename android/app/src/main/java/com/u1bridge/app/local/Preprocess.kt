package com.u1bridge.app.local

import com.u1bridge.app.data.AppJson
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import java.io.File
import java.util.zip.Deflater
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/**
 * Port of backend/app/preprocess.py: rewrite a Bambu/MakerWorld project so the Snapmaker Orca slicer
 * slices it for the U1.
 *
 * After this, filament k of the project prints on physical toolhead k-1 (always 4 filaments), so
 * the printer's map_table is the identity.
 */
object Preprocess {
    val FEATURE_KEYS = listOf(
        "wall_filament", "sparse_infill_filament", "solid_infill_filament",
        "support_filament", "support_interface_filament",
    )
    private val STRIP = Regex(
        "^Metadata/(plate_\\d+\\.gcode(\\.md5)?|_rels/.*|process_settings_\\d+\\.config|" +
            "filament_settings_\\d+\\.config|plate_\\d+\\.json)$"
    )
    const val N_TOOLS = 4

    private val PRETTY4 = Json { prettyPrint = true; prettyPrintIndent = "    " }
    private val ITEM_TRANSFORM_RE = Regex("<item objectid=\"(\\d+)\"[^>]*transform=\"([^\"]+)\"")
    private val METADATA_RE = Regex("<metadata key=\"([^\"]+)\" value=\"([^\"]*)\"/>")
    private val FILAMENT_MAPS_RE = Regex("(key=\"filament_maps\" value=\")[^\"]*")

    /**
     * Scale build items about the plate's centre and re-centre on the SOURCE bed centre.
     *
     * When the bed size changes, the CLI itself shifts plates by (new centre - old centre), so
     * centring on the source bed's centre lands the model in the middle of the U1 bed.
     */
    internal fun fitItems(modelXml: String, z: Zip, scale: Double, srcCentre: Pair<Double, Double>): String {
        var x0 = Double.MAX_VALUE; var x1 = -Double.MAX_VALUE
        var y0 = Double.MAX_VALUE; var y1 = -Double.MAX_VALUE
        var any = false
        ThreeMfProject.forEachVertex(z, modelXml, null) { x, y, _ ->
            any = true
            if (x < x0) x0 = x; if (x > x1) x1 = x
            if (y < y0) y0 = y; if (y > y1) y1 = y
        }
        if (!any) return modelXml
        val cx = (x0 + x1) / 2
        val cy = (y0 + y1) / 2
        return ITEM_TRANSFORM_RE.replace(modelXml) { mo ->
            val t = ThreeMfProject.floats(mo.groupValues[2])
            for (i in 0 until 9) t[i] *= scale
            t[9] = (t[9] - cx) * scale + srcCentre.first
            t[10] = (t[10] - cy) * scale + srcCentre.second
            t[11] *= scale
            mo.value.replace(mo.groupValues[2], t.joinToString(" ") { Py.g(it, 6) })
        }
    }

    private fun ZipOutputStream.put(src: ZipEntry, data: ByteArray) {
        putNextEntry(ZipEntry(src.name).apply { if (src.time != -1L) time = src.time; comment = src.comment })
        write(data)
        closeEntry()
    }

    private fun ZipOutputStream.put(name: String, data: ByteArray) {
        putNextEntry(ZipEntry(name))
        write(data)
        closeEntry()
    }

    private fun strOfFeature(v: JsonElement?): String = when (v) {
        null -> "1"
        is JsonPrimitive -> Py.str(v)
        else -> v.toString()
    }

    /**
     * mapping: project filament index (1-based) -> physical toolhead (0-based).
     * Returns a human-readable report of what was changed (for the job log).
     */
    fun preprocess(
        src: File, dst: File, mapping: Map<Int, Int>, headColours: List<String>,
        filamentPresetNames: List<String>, scale: Double = 1.0,
        srcCentre: Pair<Double, Double> = 128.0 to 128.0,
        onProgress: ((Double) -> Unit)? = null,
    ): List<String> {
        val report = mutableListOf<String>()
        Zip(src).use { zin ->
            val proj = LinkedHashMap((AppJson.parseToJsonElement(zin.text("Metadata/project_settings.config")) as JsonObject))
            val nOld = (proj["filament_colour"] as? JsonArray)?.takeIf { it.isNotEmpty() }?.size ?: 1
            val fmap = LinkedHashMap<Int, Int>()                         // old index -> new index (1..4)
            for ((old, t) in mapping) fmap[old] = t + 1
            for (old in 1..nOld) fmap.putIfAbsent(old, 1)                // unused filaments -> T0 (never printed)
            val firstOldForNew = HashMap<Int, Int>()
            for ((old, new) in fmap.entries.sortedBy { it.key }) if (old in mapping) firstOldForNew.putIfAbsent(new, old)
            report.add("filament map (project -> toolhead): " +
                fmap.entries.sortedBy { it.key }.filter { it.key in mapping }.joinToString(", ") { "${it.key}->T${it.value - 1}" })

            for ((k, v) in proj.entries.toList()) {
                if (v is JsonArray && v.size == nOld && k != "different_settings_to_system") {
                    proj[k] = JsonArray((1..N_TOOLS).map { i -> v[(firstOldForNew[i] ?: 1) - 1] })
                }
            }
            fun strs(xs: List<String>) = JsonArray(xs.map { JsonPrimitive(it) })
            proj["filament_colour"] = strs(headColours.take(N_TOOLS))
            proj["filament_multi_colors"] = strs(headColours.take(N_TOOLS))
            proj["filament_colour_mode"] = strs(List(N_TOOLS) { "0" })
            proj["filament_settings_id"] = strs(filamentPresetNames.take(N_TOOLS))
            val cat = (proj["filament_adhesiveness_category"] as? JsonArray)?.toList() ?: emptyList()
            proj["filament_adhesiveness_category"] = JsonArray((cat + List(N_TOOLS) { JsonPrimitive("100") }).take(N_TOOLS))
            for (k in FEATURE_KEYS) {
                val v = strOfFeature(proj[k])
                proj[k] = JsonPrimitive(if (Py.isDigit(v) && v.toInt() > 0) (fmap[v.toInt()] ?: 1).toString() else "1")
            }
            proj.remove("upward_compatible_machine")
            val dsts = (proj["different_settings_to_system"] as? JsonArray)?.toList() ?: emptyList()
            proj["different_settings_to_system"] = JsonArray((dsts + List(N_TOOLS + 2) { JsonPrimitive("") }).take(N_TOOLS + 2))
            report.add("fixed feature-filament keys of 0, padded per-filament arrays to 4, dropped upward_compatible_machine")

            val identity = (1..nOld).all { fmap[it] == it }
            val remapper = Paint.Remapper(fmap)
            val stripped = mutableListOf<String>()
            dst.parentFile?.mkdirs()
            val totalBytes = zin.entries.sumOf { maxOf(0L, it.size) }.coerceAtLeast(1L)
            var doneBytes = 0L
            ZipOutputStream(dst.outputStream().buffered()).apply { setLevel(Deflater.BEST_SPEED) }.use { zout ->
                for (it in zin.entries) {
                    val name = it.name
                    onProgress?.invoke(doneBytes.toDouble() / totalBytes)
                    doneBytes += maxOf(0L, it.size)
                    if (STRIP.matches(name)) { stripped.add(name); continue }
                    var data = zin.read(it)
                    if (name == "Metadata/project_settings.config") {
                        data = PRETTY4.encodeToString(JsonObject.serializer(), JsonObject(proj)).toByteArray()
                    } else if (name == "Metadata/model_settings.config") {
                        var txt = String(data, Charsets.UTF_8)
                        txt = METADATA_RE.replace(txt) { mo ->
                            val key = mo.groupValues[1]
                            var v = mo.groupValues[2]
                            if (key == "extruder" && Py.isDigit(v) && v.toInt() > 0) {
                                v = (fmap[v.toInt()] ?: 1).toString()
                            } else if (key in FEATURE_KEYS && Py.isDigit(v)) {
                                v = if (v.toInt() > 0) (fmap[v.toInt()] ?: 1).toString() else "1"
                            }
                            "<metadata key=\"$key\" value=\"$v\"/>"
                        }
                        txt = FILAMENT_MAPS_RE.replace(txt) { mo -> mo.groupValues[1] + List(N_TOOLS) { "1" }.joinToString(" ") }
                        data = txt.toByteArray(Charsets.UTF_8)
                    } else if (name == "3D/3dmodel.model" && kotlin.math.abs(scale - 1.0) > 1e-6) {
                        data = fitItems(String(data, Charsets.UTF_8), zin, scale, srcCentre).toByteArray(Charsets.UTF_8)
                        report.add("scaled to ${Py.f(scale * 100, 1)}% and centred")
                    }
                    if (name.startsWith("3D/") && name.endsWith(".model") && !identity) {
                        val bytes = data
                        zout.putNextEntry(ZipEntry(name).apply { if (it.time != -1L) time = it.time })
                        val base = doneBytes - maxOf(0L, it.size)
                        XmlBytes.rewritePaint(bytes, zout, remapper) { done ->
                            onProgress?.invoke((base + done).toDouble() / totalBytes)
                        }
                        zout.closeEntry()
                    } else {
                        zout.put(it, data)
                    }
                }
            }
            if (stripped.isNotEmpty()) report.add("stripped cached Bambu files: ${stripped.joinToString(", ")}")
        }
        return report
    }

    private val PLATE_BLOCK_RE = Regex("<plate>.*?</plate>", RegexOption.DOT_MATCHES_ALL)
    private val PLATER_ID_RE = Regex("key=\"plater_id\" value=\"(\\d+)\"")
    private val INSTANCE_RE = Regex("<model_instance>.*?</model_instance>", RegexOption.DOT_MATCHES_ALL)
    private val INSTANCE_WS_RE = Regex("<model_instance>.*?</model_instance>\\s*", RegexOption.DOT_MATCHES_ALL)
    private val OBJECT_ID_RE = Regex("key=\"object_id\" value=\"(\\d+)\"")
    private val PLATER_ID_SET_RE = Regex("(key=\"plater_id\" value=\")\\d+")
    private val PLATE_FILES_RE = Regex("\\s*<metadata key=\"(thumbnail_file|thumbnail_no_light_file|top_file|pick_file|gcode_file|pattern_bbox_file)\" value=\"[^\"]*\"/>")
    private val MS_OBJECT_RE = Regex("<object id=\"(\\d+)\">.*?</object>\\s*", RegexOption.DOT_MATCHES_ALL)
    private val ASSEMBLE_ITEM_RE = Regex("<assemble_item object_id=\"(\\d+)\"[^>]*/>\\s*")
    private val BUILD_ID_RE = Regex("<item objectid=\"(\\d+)\"")
    private val ITEM_RE = Regex("<item objectid=\"(\\d+)\"[^>]*/>\\s*")
    private val MODEL_OBJECT_RE = Regex("<object id=\"(\\d+)\"[^>]*>.*?</object>\\s*", RegexOption.DOT_MATCHES_ALL)
    private val COMPONENT_PATH_RE = Regex("<component [^>]*?p:path=\"([^\"]+)\"")
    private val RELATIONSHIP_RE = Regex("\\s*<Relationship [^>]*Target=\"/?([^\"]+)\"[^>]*/>")

    /** Archive names of the mesh files a 3dmodel.model references (component p:path), without '/'. */
    internal fun componentPaths(model: String): Set<String> =
        COMPONENT_PATH_RE.findAll(model).map { it.groupValues[1].trimStart('/') }.toSet()

    private val PLATE_PNG_RE = Regex("^Metadata/(plate|plate_no_light|top|pick)_\\d+(_small)?\\.png$")

    /**
     * Keep only the objects on `plates`, as a single plate 1. Returns (expected part count, report).
     *
     * One plate: its parts are moved to the middle of the source bed (the CLI then shifts the plate to
     * the middle of the U1 bed). Several plates: positions are left as they are; the slicer must
     * re-arrange them (`--arrange 1`), otherwise parts outside the bed are silently skipped.
     */
    fun selectPlates(src: File, dst: File, plates: List<Int>, srcCentre: Pair<Double, Double>): Pair<Int, List<String>> {
        Zip(src).use { zin ->
            var ms = zin.text("Metadata/model_settings.config")
            val blocks = PLATE_BLOCK_RE.findAll(ms).map { it.value }.toList()
            fun pid(block: String, i: Int): Int = PLATER_ID_RE.find(block)?.groupValues?.get(1)?.toInt() ?: i
            val chosen = blocks.filterIndexed { i, b -> pid(b, i + 1) in plates }
            if (chosen.isEmpty()) throw IllegalArgumentException("plates ${Py.list(plates)} not found")
            val insts = INSTANCE_RE.findAll(chosen.joinToString("")).map { it.value }.toList()
            val keep = OBJECT_ID_RE.findAll(insts.joinToString("")).map { it.groupValues[1] }.toSet()
            val first = chosen[0]
            var merged = INSTANCE_WS_RE.replace(first, "")
            merged = PLATER_ID_SET_RE.replace(merged) { it.groupValues[1] + "1" }
            merged = PLATE_FILES_RE.replace(merged, "")
            merged = merged.replace("</plate>", insts.joinToString("") + "</plate>")
            for (b in blocks) {
                val at = ms.indexOf(b)
                if (at >= 0) ms = ms.substring(0, at) + ms.substring(at + b.length)
            }
            ms = MS_OBJECT_RE.replace(ms) { m -> if (m.groupValues[1] in keep) m.value else "" }
            ms = ASSEMBLE_ITEM_RE.replace(ms) { m -> if (m.groupValues[1] in keep) m.value else "" }
            ms = if ("<assemble>" in ms) ms.replaceFirst("<assemble>", merged + "\n  <assemble>")
            else ms.replace("</config>", merged + "\n</config>")

            var model = zin.text("3D/3dmodel.model")
            val origPaths = componentPaths(model)
            val buildIds = BUILD_ID_RE.findAll(model).map { it.groupValues[1] }.toSet()
            model = ITEM_RE.replace(model) { m -> if (m.groupValues[1] in keep) m.value else "" }
            model = MODEL_OBJECT_RE.replace(model) { m ->
                if (m.groupValues[1] in buildIds && m.groupValues[1] !in keep) "" else m.value
            }
            // Mesh files only the dropped objects used: leave them out (big projects carry hundreds of MB
            // of meshes for other plates, which made every later step slow and the slicer load them).
            val unused = origPaths - componentPaths(model)
            val single = chosen.size == 1
            val report = listOf("selected plate(s) ${Py.list(plates)} (${insts.size} parts)" +
                (if (single) "" else ", to be arranged on one bed") +
                (if (unused.isNotEmpty()) ", left out ${unused.size} unused mesh file(s)" else ""))
            if (single) model = fitItems(model, zin, 1.0, srcCentre)
            val srcPng = "Metadata/plate_${pid(first, 1)}.png"

            dst.parentFile?.mkdirs()
            ZipOutputStream(dst.outputStream().buffered()).apply { setLevel(Deflater.BEST_SPEED) }.use { zout ->
                for (it in zin.entries) {
                    val n = it.name
                    if (PLATE_PNG_RE.matches(n) || n in unused) continue
                    var data = zin.read(it)
                    when (n) {
                        "3D/_rels/3dmodel.model.rels" -> if (unused.isNotEmpty()) {
                            data = RELATIONSHIP_RE.replace(String(data, Charsets.UTF_8)) { m ->
                                if (m.groupValues[1] in unused) "" else m.value
                            }.toByteArray(Charsets.UTF_8)
                        }
                        "Metadata/model_settings.config" -> data = ms.toByteArray(Charsets.UTF_8)
                        "3D/3dmodel.model" -> data = model.toByteArray(Charsets.UTF_8)
                        "Metadata/cut_information.xml" -> {
                            val s = String(data, Charsets.ISO_8859_1)
                            data = MS_OBJECT_RE.replace(s) { m -> if (m.groupValues[1] in keep) m.value else "" }
                                .toByteArray(Charsets.ISO_8859_1)
                        }
                    }
                    zout.put(it, data)
                }
                if (single && zin.has(srcPng)) zout.put("Metadata/plate_1.png", zin.read(srcPng))
            }
            return insts.size to report
        }
    }

    /** Parts the slicer actually printed (EXCLUDE_OBJECT_DEFINE lines); null if the G-code has no labels. */
    fun countParts(gcode: File): Int? {
        var n = 0
        gcode.bufferedReader(Charsets.UTF_8).use { r ->
            var i = 0
            while (true) {
                val line = r.readLine() ?: break
                if (line.startsWith("EXCLUDE_OBJECT_DEFINE")) {
                    n += 1
                } else if (n > 0 && !(line.startsWith(";") || line.isEmpty()) && i > 400) {
                    break
                }
                i++
            }
        }
        return if (n > 0) n else null
    }
}
