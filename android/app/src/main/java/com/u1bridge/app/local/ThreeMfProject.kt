package com.u1bridge.app.local

import com.u1bridge.app.backend.Analysis
import com.u1bridge.app.backend.Filament
import com.u1bridge.app.backend.PlateInfo
import com.u1bridge.app.data.AppJson
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import java.io.File

/** The 3MF isn't a project we can read (→ job state "rejected"). */
class NotAProject(message: String) : Exception(message)

data class PlateEntry(
    val plate: Int,
    val objects: List<String>,
    val instances: Int,
    val settings: Map<String, String>,
)

@kotlinx.serialization.Serializable
data class PlateDetail(
    val plate: Int,
    val objects: List<String>,
    val instances: Int,
    val settings: Map<String, String>,
    val names: List<String>,
    val filaments: List<Int>,
    val sizeMm: List<Double>,
)

/** Port of threemf.Analysis. */
@kotlinx.serialization.Serializable
data class ProjectAnalysis(
    val name: String,
    val plates: Int,
    val filamentsUsed: List<Int>,
    val palette: List<PaletteEntry>,
    val sizeMm: List<Double>,                 // plate footprint x, y and height z
    val sourcePrinter: String?,
    val creatorLayerHeight: Double?,
    val creatorSettings: Map<String, String> = emptyMap(),
    val printableAreaCentre: Pair<Double, Double> = 128.0 to 128.0,
    val hasPlateImage: Boolean = false,
    val plateDetails: List<PlateDetail> = emptyList(),   // one per non-empty plate, in plate order (only when > 1)
) {
    fun usedPalette(): List<PaletteEntry> = palette.filter { it.index in filamentsUsed }

    fun toApi(): Analysis = Analysis(
        plates = plates,
        sizeMm = sizeMm.map { Py.round(it, 1) },
        sourcePrinter = sourcePrinter,
        creatorLayerHeight = creatorLayerHeight,
        filaments = usedPalette().map { Filament(it.index, it.colour, it.type) },
        creatorSettings = creatorSettings.mapValues { JsonPrimitive(it.value) },
        plateList = plateDetails.map(::plateApi),
    )

    fun plateApi(p: PlateDetail): PlateInfo {
        val cols = palette.associate { it.index to it.colour }
        return PlateInfo(
            plate = p.plate, objects = p.names, instances = p.instances, filaments = p.filaments,
            colours = p.filaments.map { cols[it] ?: "#808080" }, sizeMm = p.sizeMm.map { Py.round(it, 1) },
        )
    }
}

/** Port of backend/app/threemf.py: palette, plates, filaments actually used, footprint. */
object ThreeMfProject {
    @kotlinx.serialization.Serializable
    private data class CachedAnalysis(val key: String, val analysis: ProjectAnalysis)

    /**
     * [analyse], remembered next to the file (".<name>.analysis.json") and reused while the file's
     * size and modification time are unchanged. Big projects take ~20 s to analyse on a phone; this
     * keeps an app restart from paying that again for every unfinished job.
     */
    fun analyseCached(file: File, fallbackName: String): ProjectAnalysis {
        val cache = File(file.parentFile, ".${file.name}.analysis.json")
        val key = "v1:${file.length()}:${file.lastModified()}"
        runCatching {
            val c = AppJson.decodeFromString(CachedAnalysis.serializer(), cache.readText())
            if (c.key == key) return c.analysis.copy(name = fallbackName)
        }
        val a = analyse(file, fallbackName)
        runCatching { cache.writeText(AppJson.encodeToString(CachedAnalysis.serializer(), CachedAnalysis(key, a))) }
        return a
    }

    val IDENT = doubleArrayOf(1.0, 0.0, 0.0, 0.0, 1.0, 0.0, 0.0, 0.0, 1.0, 0.0, 0.0, 0.0)

    /** Creator settings carried into the U1 process profile (decision: keep the creator's settings). */
    val CREATOR_KEYS_EXACT = setOf(
        "enable_support", "wall_loops", "top_shell_layers", "bottom_shell_layers", "top_shell_thickness",
        "bottom_shell_thickness", "sparse_infill_density", "sparse_infill_pattern", "print_sequence",
        "brim_type", "brim_width", "brim_object_gap", "ironing_type", "only_one_wall_top",
    )
    val CREATOR_PREFIXES = listOf("support_", "tree_support_")
    val CREATOR_EXCLUDE = setOf("support_filament", "support_interface_filament")

    val PLATE_META_IGNORE = setOf(
        "plater_id", "plater_name", "locked", "thumbnail_file", "thumbnail_no_light_file", "top_file",
        "pick_file", "gcode_file", "pattern_bbox_file", "filament_map_mode", "filament_maps",
        "filament_volume_maps", "pattern_file",
    )

    private val OBJECT_RE = Regex("<object id=\"(\\d+)\"[^>]*>(.*?)</object>", RegexOption.DOT_MATCHES_ALL)
    private val COMPONENT_RE = Regex("<component [^>]*/>")
    private val PPATH_RE = Regex("p:path=\"/?([^\"]+)\"")
    private val TRANSFORM_RE = Regex("transform=\"([^\"]+)\"")
    private val ITEM_RE = Regex("<item objectid=\"(\\d+)\"[^>]*transform=\"([^\"]+)\"")
    private val TITLE_RE = Regex("<metadata name=\"Title\">([^<]*)</metadata>")
    private val WS = Regex("\\s+")

    internal fun floats(s: String): DoubleArray = s.trim().split(WS).filter { it.isNotEmpty() }.map { it.toDouble() }.toDoubleArray()

    /** 3MF transforms are 3x4, row-vector convention: p' = p * M + T. */
    fun affine(t: DoubleArray, x: Double, y: Double, z: Double, out: DoubleArray = DoubleArray(3)): DoubleArray {
        out[0] = x * t[0] + y * t[3] + z * t[6] + t[9]
        out[1] = x * t[1] + y * t[4] + z * t[7] + t[10]
        out[2] = x * t[2] + y * t[5] + z * t[8] + t[11]
        return out
    }

    /** object id -> [(mesh path, component transform)]. */
    fun objectFiles(modelXml: String): Map<String, List<Pair<String, DoubleArray>>> {
        val out = LinkedHashMap<String, List<Pair<String, DoubleArray>>>()
        for (m in OBJECT_RE.findAll(modelXml)) {
            val body = m.groupValues[2]
            val comps = mutableListOf<Pair<String, DoubleArray>>()
            for (c in COMPONENT_RE.findAll(body)) {
                val pm = PPATH_RE.find(c.value) ?: continue
                val tm = TRANSFORM_RE.find(c.value)
                comps.add(pm.groupValues[1] to (tm?.let { floats(it.groupValues[1]) } ?: IDENT))
            }
            if (comps.isEmpty() && "<mesh" in body) comps.add("3D/3dmodel.model#" + m.groupValues[1] to IDENT)
            out[m.groupValues[1]] = comps
        }
        return out
    }

    fun buildItems(modelXml: String): List<Pair<String, DoubleArray>> =
        ITEM_RE.findAll(modelXml).map { it.groupValues[1] to floats(it.groupValues[2]) }.toList()

    /** Vertices of every build item (or only those objects) after all transforms, fed to [each]. */
    internal fun forEachVertex(
        z: Zip, modelXml: String, only: Set<String>?, cache: MutableMap<String, DoubleArray> = HashMap(),
        each: (Double, Double, Double) -> Unit,
    ) {
        val objs = objectFiles(modelXml)
        val tmp = DoubleArray(3)
        val tmp2 = DoubleArray(3)
        for ((oid, it) in buildItems(modelXml)) {
            if (only != null && oid !in only) continue
            for ((path, ct) in objs[oid].orEmpty()) {
                val v = cache.getOrPut(path) { XmlBytes.vertices(z.read(path.substringBefore('#'))) }
                var i = 0
                while (i < v.size) {
                    affine(ct, v[i], v[i + 1], v[i + 2], tmp)
                    affine(it, tmp[0], tmp[1], tmp[2], tmp2)
                    each(tmp2[0], tmp2[1], tmp2[2])
                    i += 3
                }
            }
        }
    }

    /** (xmin, xmax, ymin, ymax, zmin, zmax) of every build item (or only those objects), after all transforms. */
    internal fun footprint(z: Zip, modelXml: String? = null, only: Set<String>? = null): DoubleArray {
        val xml = modelXml ?: z.text("3D/3dmodel.model")
        var any = false
        val b = doubleArrayOf(Double.MAX_VALUE, -Double.MAX_VALUE, Double.MAX_VALUE, -Double.MAX_VALUE, Double.MAX_VALUE, -Double.MAX_VALUE)
        forEachVertex(z, xml, only) { x, y, zz ->
            any = true
            if (x < b[0]) b[0] = x; if (x > b[1]) b[1] = x
            if (y < b[2]) b[2] = y; if (y > b[3]) b[3] = y
            if (zz < b[4]) b[4] = zz; if (zz > b[5]) b[5] = zz
        }
        return if (any) b else DoubleArray(6)
    }

    fun footprint(file: File): DoubleArray = Zip(file).use { footprint(it) }

    /** [{plate, objects: [object ids], instances, settings}] for every plate, in file order. */
    fun plateEntries(modelSettings: String): List<PlateEntry> {
        val root = Xml.parse(modelSettings)
        return Xml.children(root, "plate").mapIndexed { idx, p ->
            val meta = LinkedHashMap<String?, String?>()
            for (m in Xml.children(p, "metadata")) meta[Xml.get(m, "key")] = Xml.get(m, "value")
            val objs = mutableListOf<String>()
            for (mi in Xml.children(p, "model_instance")) {
                for (md in Xml.children(mi, "metadata")) {
                    if (Xml.get(md, "key") == "object_id") objs.add(Xml.get(md, "value") ?: "None")
                }
            }
            val pid = meta["plater_id"]
            val settings = LinkedHashMap<String, String>()
            for ((k, v) in meta) if (k != null && k !in PLATE_META_IGNORE && !v.isNullOrEmpty()) settings[k] = v
            PlateEntry(if (pid != null && Py.isDigit(pid)) pid.toInt() else idx + 1, objs, objs.size, settings)
        }
    }

    private fun objectNames(modelSettings: String): Map<String?, String?> {
        val root = Xml.parse(modelSettings)
        val out = HashMap<String?, String?>()
        for (o in Xml.children(root, "object")) {
            for (md in Xml.children(o, "metadata")) {
                if (Xml.get(md, "key") == "name") { out[Xml.get(o, "id")] = Xml.get(md, "value"); break }
            }
        }
        return out
    }

    private fun objectExtruders(modelSettings: String): Map<String?, Set<Int>> {
        val root = Xml.parse(modelSettings)
        val out = HashMap<String?, Set<Int>>()
        for (o in Xml.children(root, "object")) {
            val fils = linkedSetOf<Int>()
            for (md in Xml.iter(o, "metadata")) {
                val v = Xml.get(md, "value").orEmpty()
                if (Xml.get(md, "key") == "extruder" && Py.isDigit(v) && v.toInt() > 0) fils.add(v.toInt())
            }
            out[Xml.get(o, "id")] = fils.ifEmpty { setOf(1) }
        }
        return out
    }

    private fun creatorSettings(proj: JsonObject): Map<String, String> {
        val out = LinkedHashMap<String, String>()
        for ((k, v) in proj) {
            if (k in CREATOR_EXCLUDE) continue
            if (k in CREATOR_KEYS_EXACT || CREATOR_PREFIXES.any { k.startsWith(it) }) {
                if (v is JsonPrimitive && v !is JsonNull) out[k] = Py.str(v)
                else if (v is JsonArray && v.size == 1 && (v[0] as? JsonPrimitive)?.isString == true) out[k] = (v[0] as JsonPrimitive).content
            }
        }
        return out
    }

    private fun prim(e: JsonElement?): String? = (e as? JsonPrimitive)?.takeIf { it !is JsonNull }?.let { Py.str(it) }

    /** `_instances` of jobs.py: instance count of the first non-empty plate, or null. */
    fun instances(file: File): Int? = Zip(file).use { z ->
        if (!z.has("Metadata/model_settings.config")) return null
        plateEntries(z.text("Metadata/model_settings.config")).firstOrNull { it.objects.isNotEmpty() }?.instances
    }

    fun analyse(path: File, fallbackName: String = "model"): ProjectAnalysis {
        val z = try {
            Zip(path)
        } catch (e: java.util.zip.ZipException) {
            throw NotAProject("This file isn't a 3MF (not a ZIP archive).")
        }
        z.use { return analyse(z, fallbackName) }
    }

    private fun analyse(z: Zip, fallbackName: String): ProjectAnalysis {
        val names = z.names
        if ("3D/3dmodel.model" !in names) throw NotAProject("This file isn't a 3MF model (no 3D/3dmodel.model).")
        if ("Metadata/project_settings.config" !in names) {
            throw NotAProject("This 3MF has no project settings. Download the 3MF from MakerWorld, not an STL export.")
        }
        val proj = AppJson.parseToJsonElement(z.text("Metadata/project_settings.config")) as? JsonObject
            ?: throw IllegalArgumentException("project_settings.config isn't a JSON object")
        val modelXml = z.text("3D/3dmodel.model")
        val ms = if ("Metadata/model_settings.config" in names) z.text("Metadata/model_settings.config") else ""

        val colours: List<JsonElement?> = (proj["filament_colour"] as? JsonArray)?.takeIf { it.isNotEmpty() } ?: listOf(JsonPrimitive("#FFFFFF"))
        val types: List<JsonElement?> = (proj["filament_type"] as? JsonArray)?.takeIf { it.isNotEmpty() } ?: List(colours.size) { JsonPrimitive("PLA") }
        val palette = colours.mapIndexed { i, c ->
            PaletteEntry(i + 1, Colour.normHex(prim(c)), if (i < types.size) prim(types[i]) ?: "PLA" else "PLA")
        }

        val buildAll = buildItems(modelXml).map { it.first }
        val plates: List<List<String>> = if (ms.isNotEmpty()) plateEntries(ms).map { it.objects } else listOf(buildAll)
        val platesNonEmpty = plates.filter { it.isNotEmpty() }.ifEmpty { plates }
        val objExt = if (ms.isNotEmpty()) objectExtruders(ms) else emptyMap()
        val objs = objectFiles(modelXml)

        // One pass per mesh file: painted colours, triangle counts and the bounding box of every placed
        // object (build item), so plate and overall sizes don't re-read and re-parse the meshes.
        val items = buildItems(modelXml)
        val uses = LinkedHashMap<String, MutableList<Triple<Int, DoubleArray, DoubleArray>>>()
        for ((idx, item) in items.withIndex()) {
            for ((path, ct) in objs[item.first].orEmpty()) {
                uses.getOrPut(path.substringBefore('#').trimStart('/')) { mutableListOf() }.add(Triple(idx, ct, item.second))
            }
        }
        val boxes = Array(items.size) { doubleArrayOf(Double.MAX_VALUE, -Double.MAX_VALUE, Double.MAX_VALUE, -Double.MAX_VALUE, Double.MAX_VALUE, -Double.MAX_VALUE) }
        val boxed = BooleanArray(items.size)
        val paintByFile = HashMap<String, Set<Int>>()
        val fullyPainted = HashSet<String>()
        val meshFiles = LinkedHashSet<String>()
        for (n in names) if (n.startsWith("3D/") && n.endsWith(".model")) meshFiles.add(n)
        meshFiles.addAll(uses.keys.filter { it in names })
        val t1 = DoubleArray(3); val t2 = DoubleArray(3)
        for (n in meshFiles) {
            val data = z.read(n)
            if (n.startsWith("3D/") && n.endsWith(".model")) {
                var found = 0
                val st = HashSet<Int>()
                XmlBytes.paintMatches(data) { m -> found++; Paint.addStates(data, m.start, m.end, st) }
                if (found > 0) {
                    paintByFile[n] = st - 0
                    val tris = XmlBytes.countTriangles(data)
                    if (tris != 0 && found == tris && 0 !in st) fullyPainted.add(n)
                }
            }
            val u = uses[n] ?: continue
            val v = XmlBytes.vertices(data)
            for ((idx, ct, it) in u) {
                val b = boxes[idx]
                var i = 0
                while (i < v.size) {
                    affine(ct, v[i], v[i + 1], v[i + 2], t1)
                    affine(it, t1[0], t1[1], t1[2], t2)
                    if (t2[0] < b[0]) b[0] = t2[0]; if (t2[0] > b[1]) b[1] = t2[0]
                    if (t2[1] < b[2]) b[2] = t2[1]; if (t2[1] > b[3]) b[3] = t2[1]
                    if (t2[2] < b[4]) b[4] = t2[2]; if (t2[2] > b[5]) b[5] = t2[2]
                    boxed[idx] = true
                    i += 3
                }
            }
        }
        // (xmin, xmax, ymin, ymax, zmin, zmax) over the build items of [only] (all when null), as footprint().
        fun footprintOf(only: Set<String>?): DoubleArray {
            val b = doubleArrayOf(Double.MAX_VALUE, -Double.MAX_VALUE, Double.MAX_VALUE, -Double.MAX_VALUE, Double.MAX_VALUE, -Double.MAX_VALUE)
            var any = false
            for ((idx, item) in items.withIndex()) {
                if (!boxed[idx] || (only != null && item.first !in only)) continue
                any = true
                val x = boxes[idx]
                if (x[0] < b[0]) b[0] = x[0]; if (x[1] > b[1]) b[1] = x[1]
                if (x[2] < b[2]) b[2] = x[2]; if (x[3] > b[3]) b[3] = x[3]
                if (x[4] < b[4]) b[4] = x[4]; if (x[5] > b[5]) b[5] = x[5]
            }
            return if (any) b else DoubleArray(6)
        }

        fun usedFor(oids: List<String>): List<Int> {
            val used = HashSet<Int>()
            for (oid in oids) {
                val files = objs[oid].orEmpty().map { it.first.substringBefore('#') }
                if (files.isEmpty() || !files.all { it in fullyPainted }) used.addAll(objExt[oid] ?: setOf(1))
                for (f in files) used.addAll(paintByFile[f].orEmpty())
            }
            return used.filter { it in 1..palette.size }.toSortedSet().ifEmpty { sortedSetOf(1) }.toList()
        }

        val objNames = if (ms.isNotEmpty()) objectNames(ms) else emptyMap()
        var entries = (if (ms.isNotEmpty()) plateEntries(ms) else emptyList()).filter { it.objects.isNotEmpty() }
        if (entries.isEmpty()) entries = listOf(PlateEntry(1, buildAll, buildAll.size, emptyMap()))
        val details = mutableListOf<PlateDetail>()
        if (entries.size > 1) {
            for (e in entries) {
                val f = footprintOf(e.objects.toSet())
                details.add(PlateDetail(
                    e.plate, e.objects, e.instances, e.settings,
                    e.objects.map { o -> objNames[o] ?: "object $o" }, usedFor(e.objects),
                    listOf(f[1] - f[0], f[3] - f[2], f[5] - f[4]),
                ))
            }
        }
        val used = usedFor(entries[0].objects).toSet()

        val fp = footprintOf(null)
        val area: List<JsonElement?> = (proj["printable_area"] as? JsonArray)?.takeIf { it.isNotEmpty() }
            ?: listOf(JsonPrimitive("0x0"), JsonPrimitive("256x256"))
        val centre = try {
            val pts = area.map { p -> prim(p)!!.split("x").map { it.trim().toDouble() } }
            ((pts.minOf { it[0] } + pts.maxOf { it[0] }) / 2) to ((pts.minOf { it[1] } + pts.maxOf { it[1] }) / 2)
        } catch (e: NumberFormatException) {
            128.0 to 128.0
        }

        val lh = (proj["layer_height"] as? JsonPrimitive)?.takeIf { it !is JsonNull }?.content?.trim()?.toDoubleOrNull()

        var name = fallbackName
        val t = TITLE_RE.find(modelXml)
        if (t != null && t.groupValues[1].isNotBlank()) name = t.groupValues[1].trim()

        val source = prim(proj["printer_model"])?.takeIf { it.isNotEmpty() } ?: prim(proj["printer_settings_id"])?.takeIf { it.isNotEmpty() }

        return ProjectAnalysis(
            name = name,
            plates = platesNonEmpty.size,
            filamentsUsed = used.sorted(),
            palette = palette,
            sizeMm = listOf(fp[1] - fp[0], fp[3] - fp[2], fp[5] - fp[4]),
            sourcePrinter = source,
            creatorLayerHeight = lh,
            creatorSettings = creatorSettings(proj),
            printableAreaCentre = centre,
            hasPlateImage = "Metadata/plate_1.png" in names,
            plateDetails = details,
        )
    }
}
