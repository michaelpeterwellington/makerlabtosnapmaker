package com.u1bridge.app.local

import com.u1bridge.app.backend.Job
import com.u1bridge.app.local.engine.FakeSlicerEngine
import com.u1bridge.app.local.engine.SlicerEngine
import kotlinx.coroutines.delay
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.awt.image.BufferedImage
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import javax.imageio.ImageIO

/** PNG codec for JVM tests (the app uses android.graphics). */
object ImageIoPngCodec : PngCodec {
    override fun decode(bytes: ByteArray): Raster? {
        val img = runCatching { ImageIO.read(ByteArrayInputStream(bytes)) }.getOrNull() ?: return null
        val px = IntArray(img.width * img.height)
        val argb = BufferedImage(img.width, img.height, BufferedImage.TYPE_INT_ARGB)
        argb.createGraphics().apply { drawImage(img, 0, 0, null); dispose() }
        argb.getRGB(0, 0, img.width, img.height, px, 0, img.width)
        return Raster(img.width, img.height, px)
    }

    override fun encode(raster: Raster): ByteArray {
        val img = BufferedImage(raster.width, raster.height, BufferedImage.TYPE_INT_ARGB)
        img.setRGB(0, 0, raster.width, raster.height, raster.px, 0, raster.width)
        return ByteArrayOutputStream().also { ImageIO.write(img, "png", it) }.toByteArray()
    }
}

/** One object of the synthetic project (conftest.make_3mf `objects` entries). */
data class Obj(
    val size: List<Double> = listOf(20.0, 20.0, 20.0),
    val extruder: Int = 1,
    val paint: Map<Int, String> = emptyMap(),
    val offset: Pair<Double, Double>? = null,
)

/** A toolhead as conftest.printer_state takes it: (vendor, type, sub, 'RRGGBB', exist, nozzle). */
data class H(val vendor: String, val type: String, val sub: String, val rgb: String, val exist: Boolean, val nozzle: Double = 0.4)

object LocalFixtures {
    /** The bundled vendor profiles (unit tests run with the module directory as working directory). */
    // Fetched by engine/scripts/fetch_profiles.sh (not in the repo).
    val PROFILES_DIR = File("src/main/assets/engine/resources/profiles/Snapmaker")
    val profiles: ProfileSource get() = DirProfileSource(PROFILES_DIR)

    val DEFAULT_HEADS = listOf(
        H("Snapmaker", "PLA", "Basic", "F2F2EE", true), H("Snapmaker", "PLA", "Matte", "C3322A", true),
        H("Snapmaker", "PLA", "Basic", "1C1C1C", true), H("Generic", "PLA", "NONE", "2E5F35", true),
    )

    fun printerState(heads: List<H>): JsonObject = buildJsonObject {
        put("print_task_config", buildJsonObject {
            put("filament_vendor", JsonArray(heads.map { JsonPrimitive(it.vendor) }))
            put("filament_type", JsonArray(heads.map { JsonPrimitive(it.type) }))
            put("filament_sub_type", JsonArray(heads.map { JsonPrimitive(it.sub) }))
            put("filament_color_rgba", JsonArray(heads.map { JsonPrimitive(it.rgb + "FF") }))
            put("filament_exist", JsonArray(heads.map { JsonPrimitive(it.exist) }))
        })
        put("extruders", JsonArray(heads.map { buildJsonObject { put("nozzle_diameter", it.nozzle); put("nozzle_volume_type", "standard") } }))
    }

    private fun cube(s: List<Double>): Pair<List<List<Double>>, List<List<Int>>> {
        val (sx, sy, sz) = s
        val v = mutableListOf<List<Double>>()
        for (z in listOf(0.0, sz)) for (y in listOf(0.0, sy)) for (x in listOf(0.0, sx)) v.add(listOf(x, y, z))
        // 12 triangles, outward-facing (top face = indices 4..7)
        val t = listOf(
            listOf(0, 2, 1), listOf(1, 2, 3), listOf(4, 5, 6), listOf(5, 7, 6), listOf(0, 1, 4), listOf(1, 5, 4),
            listOf(2, 6, 3), listOf(3, 6, 7), listOf(0, 4, 2), listOf(2, 4, 6), listOf(1, 3, 5), listOf(3, 7, 5),
        )
        return v to t
    }

    private fun n(x: Double) = Py.repr(x)

    /** Port of conftest.make_3mf: a small Bambu-style project 3MF. */
    fun make3mf(
        path: File,
        colours: List<String> = listOf("#FFFFFF", "#C12E1F"),
        types: List<String>? = null,
        objects: List<Obj> = listOf(Obj()),
        plates: List<List<Int>>? = null,
        printable: List<String> = listOf("0x0", "256x0", "256x256", "0x256"),
        layerHeight: String = "0.2",
        platePng: Boolean = true,
        blankPng: Boolean = false,
    ): File {
        val ty = types ?: List(colours.size) { "PLA" }
        val pl = plates ?: listOf((1..objects.size).toList())
        ZipOutputStream(path.outputStream()).use { z ->
            fun entry(name: String, data: ByteArray) { z.putNextEntry(ZipEntry(name)); z.write(data); z.closeEntry() }
            fun entry(name: String, text: String) = entry(name, text.toByteArray())
            entry("[Content_Types].xml", "<Types/>")
            val res = StringBuilder(); val build = StringBuilder()
            objects.forEachIndexed { k, o ->
                val i = k + 1
                val (v, t) = cube(o.size)
                val tri = t.mapIndexed { idx, (a, b, c) ->
                    "<triangle v1=\"$a\" v2=\"$b\" v3=\"$c\"" + (o.paint[idx]?.let { " paint_color=\"$it\"" } ?: "") + "/>"
                }.joinToString("")
                val vert = v.joinToString("") { (x, y, zz) -> "<vertex x=\"${n(x)}\" y=\"${n(y)}\" z=\"${n(zz)}\"/>" }
                entry("3D/Objects/object_$i.model",
                    "<?xml version=\"1.0\"?><model unit=\"millimeter\"><resources><object id=\"$i\" type=\"model\"><mesh>" +
                        "<vertices>$vert</vertices><triangles>$tri</triangles></mesh></object></resources></model>")
                val (ox, oy) = o.offset ?: ((128 - o.size[0] / 2) to (128 - o.size[1] / 2))
                val oid = 100 + i
                res.append("<object id=\"$oid\" type=\"model\"><components><component p:path=\"/3D/Objects/object_$i.model\" " +
                    "objectid=\"$i\" transform=\"1 0 0 0 1 0 0 0 1 ${n(ox)} ${n(oy)} 0\"/></components></object>")
                build.append("<item objectid=\"$oid\" transform=\"1 0 0 0 1 0 0 0 1 0 0 0\" printable=\"1\"/>")
            }
            entry("3D/3dmodel.model",
                "<?xml version=\"1.0\"?><model unit=\"millimeter\" xmlns:p=\"http://schemas.microsoft.com/3dmanufacturing/production/2015/06\">" +
                    "<metadata name=\"Title\">Test model</metadata><resources>$res</resources><build>$build</build></model>")
            val cnt = colours.size
            fun arr(xs: List<String>) = JsonArray(xs.map { JsonPrimitive(it) })
            val proj = buildJsonObject {
                put("printer_model", "Bambu Lab P1S"); put("printer_settings_id", "Bambu Lab P1S 0.4 nozzle")
                put("print_settings_id", "0.20mm Standard @BBL X1C"); put("layer_height", layerHeight)
                put("filament_colour", arr(colours)); put("filament_type", arr(ty))
                put("filament_settings_id", arr(List(cnt) { "Bambu PLA Basic @BBL X1C" })); put("nozzle_temperature", arr(List(cnt) { "220" }))
                put("filament_adhesiveness_category", arr(List(cnt) { "100" }))
                put("printable_area", arr(printable)); put("wall_filament", "0"); put("sparse_infill_filament", "0")
                put("solid_infill_filament", "0"); put("enable_support", "1"); put("support_type", "tree(auto)")
                put("sparse_infill_density", "10%"); put("support_filament", "0"); put("upward_compatible_machine", arr(listOf("Bambu Lab X1")))
                put("different_settings_to_system", arr(listOf("", "", "")))
            }
            entry("Metadata/project_settings.config", proj.toString())
            val objXml = objects.mapIndexed { k, o ->
                val i = k + 1
                "<object id=\"${100 + i}\"><metadata key=\"name\" value=\"obj$i\"/>" +
                    "<metadata key=\"extruder\" value=\"${o.extruder}\"/><part id=\"$i\" subtype=\"normal_part\">" +
                    "<metadata key=\"name\" value=\"obj$i\"/></part></object>"
            }.joinToString("")
            val plateXml = pl.mapIndexed { pi, objs ->
                val inst = objs.joinToString("") { o ->
                    "<model_instance><metadata key=\"object_id\" value=\"${100 + o}\"/><metadata key=\"instance_id\" value=\"0\"/></model_instance>"
                }
                "<plate><metadata key=\"plater_id\" value=\"${pi + 1}\"/><metadata key=\"filament_maps\" value=\"${List(cnt) { "1" }.joinToString(" ")}\"/>$inst</plate>"
            }.joinToString("")
            entry("Metadata/model_settings.config", "<?xml version=\"1.0\"?><config>$objXml$plateXml</config>")
            entry("Metadata/plate_1.gcode", "; cached bambu gcode")
            if (platePng) {
                val im = BufferedImage(64, 64, BufferedImage.TYPE_INT_RGB)
                for (x in 0 until 64) for (y in 0 until 64) im.setRGB(x, y, 0xFFFFFF)
                if (!blankPng) for (x in 16 until 48) for (y in 16 until 48) im.setRGB(x, y, (200 shl 16) or (40 shl 8) or 30)
                entry("Metadata/plate_1.png", ByteArrayOutputStream().also { ImageIO.write(im, "png", it) }.toByteArray())
            }
        }
        return path
    }

    fun store(root: File, engine: SlicerEngine = FakeSlicerEngine(delayMs = 0), clock: () -> Long = System::currentTimeMillis,
              config: LocalConfig = LocalConfig()) =
        LocalJobStore(root, profiles, { engine }, ImageIoPngCodec, config = config, clock = clock)

    /** conftest's wait(): poll until the job reaches one of [states]. */
    suspend fun LocalJobStore.waitFor(id: String, vararg states: String, timeoutMs: Long = 20_000): Job = withTimeout(timeoutMs) {
        while (true) {
            val j = get(id) ?: error("job $id vanished")
            if (j.state in states) return@withTimeout j
            delay(20)
        }
        @Suppress("UNREACHABLE_CODE") error("unreachable")
    }
}
