package com.u1bridge.app.local

import com.u1bridge.app.backend.Question
import com.u1bridge.app.data.AppJson
import com.u1bridge.app.local.LocalFixtures.DEFAULT_HEADS
import com.u1bridge.app.local.LocalFixtures.make3mf
import com.u1bridge.app.local.LocalFixtures.printerState
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.util.zip.ZipFile
import java.util.zip.ZipOutputStream
import kotlin.random.Random

/** Port of backend/tests/test_core.py, plus cross-checks against values printed by the Python code. */
class LocalCoreTest {
    @get:Rule val tmp = TemporaryFolder()

    private var n = 0
    private fun tmp3mf(
        colours: List<String> = listOf("#FFFFFF", "#C12E1F"), objects: List<Obj> = listOf(Obj()),
        plates: List<List<Int>>? = null, types: List<String>? = null,
    ) = make3mf(File(tmp.root, "m${n++}.3mf"), colours = colours, objects = objects, plates = plates, types = types)

    // ---------- colour ----------
    @Test fun normHex() {
        assertEquals("#F4852A", Colour.normHex("f4852aff"))
        assertEquals("#FFFFFF", Colour.normHex("#abc"))
        assertEquals("#000000", Colour.normHex(null, "#000000"))
    }

    @Test fun deltaEProperties() {
        assertEquals(0.0, Colour.deltaE("#123456", "#123456"), 1e-9)
        assertEquals(100.0, Colour.deltaE("#FFFFFF", "#000000"), 1.0)
        assertEquals(Colour.deltaE("#2E5F35", "#3F8E43"), Colour.deltaE("#3F8E43", "#2E5F35"), 1e-9)
        val snoopy = Colour.deltaE("#3F8E43", "#2E5F35")
        assertTrue(snoopy > 10 && snoopy <= 25)       // a close match, not automatic
        assertTrue(Colour.deltaE("#C12E1F", "#C3322A") < 10)
    }

    @Test fun deltaEMatchesPython() {
        val golden = listOf(
            Triple("#3F8E43", "#2E5F35", 17.046499428543935), Triple("#C12E1F", "#C3322A", 2.319677978666854),
            Triple("#FFFFFF", "#000000", 100.00000085247008), Triple("#F4852A", "#F2802A", 1.6623361150016234),
            Triple("#1C1C1C", "#000000", 6.1498291932975), Triple("#FD8008", "#C3322A", 28.290551256768588),
            Triple("#0000FF", "#00FFFF", 66.46084727007043), Triple("#808080", "#C0C0C0", 19.679102165309864),
        )
        for ((a, b, d) in golden) assertEquals("$a/$b", d, Colour.deltaE(a, b), 1e-9)
        // Generated from backend/app/colour.py colour_name (shared table).
        val names = mapOf("#F4852A" to "Orange", "#1A1A1A" to "Black", "#3F8E43" to "Green", "#FD8008" to "Orange", "#A48A5B" to "Gold", "#CCCCCC" to "Light grey", "#C12E1F" to "Red", "#C2E189" to "Light green", "#F2F2EE" to "Off-white")
        for ((c, name) in names) assertEquals(c, name, Colour.colourName(c))
    }

    @Test fun pythonNumberFormatting() {
        val g = listOf(128.0 to "128", 118.0 to "118", 0.852 to "0.852", 1e-7 to "1e-07", 123456789.0 to "1.23457e+08",
            -3.5 to "-3.5", 1234567.0 to "1.23457e+06", 0.000123456789 to "0.000123457", 259.85999999999996 to "259.86", (0.1 + 0.2) to "0.3")
        for ((v, s) in g) assertEquals(s, Py.g(v))
        assertEquals("0.6", Py.repr(0.6)); assertEquals("270.0", Py.repr(270.0)); assertEquals("1e-07", Py.repr(1e-7))
        assertEquals("2", Py.f(2.5, 0)); assertEquals("4", Py.f(3.5, 0)); assertEquals(0.852, Py.round(0.8524, 3), 0.0)
        assertEquals("1h 02m", SlicerOutput.shortDuration(3723)); assertEquals("2m", SlicerOutput.shortDuration(150))
    }

    // ---------- paint codec ----------
    @Test fun paintSimpleStates() {
        assertEquals(setOf(1), Paint.states("4"))
        assertEquals(setOf(2), Paint.states("8"))
        assertEquals(setOf(3), Paint.states("0C"))
        assertEquals(setOf(4), Paint.states("1C"))
        assertEquals("4", Paint.remap("8", mapOf(2 to 1)))
        assertEquals("1C", Paint.remap("4", mapOf(1 to 4)))
    }

    /** Encode a random TriangleSelector tree the same way the slicers do (list of nibbles, root first). */
    private fun randomTree(rng: Random, depth: Int = 0): List<Int> {
        if (depth < 3 && rng.nextDouble() < 0.4) {
            val sides = rng.nextInt(1, 4)
            val special = rng.nextInt(0, 4)
            val out = mutableListOf((special shl 2) or sides)
            repeat(sides + 1) { out += randomTree(rng, depth + 1) }
            return out
        }
        val st = rng.nextInt(0, 9)
        return if (st < 3) listOf(st shl 2) else listOf(0b1100, st - 3)
    }

    @Test fun paintRoundtripRandom() {
        val rng = Random(1)
        repeat(500) {
            val nib = randomTree(rng)
            val s = nib.reversed().joinToString("") { Integer.toHexString(it).uppercase() }
            assertEquals(s, Paint.remap(s, emptyMap()))
            val sts = Paint.states(s)
            val m = (1..8).associateWith { (it % 4) + 1 }
            val out = Paint.remap(s, m)
            assertEquals(sts.map { if (it != 0) m[it] ?: it else 0 }.toSet(), Paint.states(out))
        }
    }

    // ---------- printer parsing ----------
    @Test fun parsePrinter() {
        val heads = PrinterHeads.parsePrinter(printerState(DEFAULT_HEADS.take(3) + H("NONE", "NONE", "NONE", "FFFFFF", false)))
        assertEquals(listOf(true, true, true, false), heads.map { it.present })
        assertEquals("#C3322A", heads[1].colour); assertEquals("Matte", heads[1].subType); assertEquals("PLA", heads[1].material)
        assertEquals("", heads[3].type)
    }

    @Test fun normMaterial() {
        assertEquals("PETG", PrinterHeads.normMaterial("PETG-HF"))
        assertEquals("PETG", PrinterHeads.normMaterial("PETG", "HF"))
        assertEquals("PLA-CF", PrinterHeads.normMaterial("PLA-CF"))
        assertEquals("PLA-CF", PrinterHeads.normMaterial("PLA", "CF"))
        assertEquals("PLA", PrinterHeads.normMaterial("PLA Basic"))
        assertEquals("SUPPORT-PLA", PrinterHeads.normMaterial("PLA-S"))
        assertEquals("TPU", PrinterHeads.normMaterial("TPU 95A"))
    }

    // ---------- analysis ----------
    @Test fun analysisPaintAndFootprint() {
        val p = tmp3mf(colours = listOf("#FFFFFF", "#C12E1F", "#000000"),
            objects = listOf(Obj(size = listOf(30.0, 20.0, 10.0), paint = mapOf(2 to "0C", 3 to "0C"))))
        val a = ThreeMfProject.analyse(p)
        assertEquals(1, a.plates)
        assertEquals(listOf(1, 3), a.filamentsUsed)            // base filament 1 visible + painted 3
        assertEquals(30.0, a.sizeMm[0], 1e-9); assertEquals(20.0, a.sizeMm[1], 1e-9); assertEquals(10.0, a.sizeMm[2], 1e-9)
        assertEquals("1", a.creatorSettings["enable_support"])
        assertFalse("support_filament" in a.creatorSettings)
        assertEquals("Test model", a.name)
        assertEquals(128.0 to 128.0, a.printableAreaCentre)
    }

    @Test fun analysisFullyPaintedIgnoresBase() {
        val p = tmp3mf(colours = listOf("#A48A5B", "#FFFF00", "#000000"), objects = listOf(Obj(paint = (0 until 12).associateWith { "0C" })))
        assertEquals(listOf(3), ThreeMfProject.analyse(p).filamentsUsed)
    }

    @Test fun analysisMultiPlate() {
        val p = tmp3mf(objects = listOf(Obj(extruder = 1), Obj(extruder = 2, offset = 10.0 to 10.0)), plates = listOf(listOf(1), listOf(2)))
        assertEquals(2, ThreeMfProject.analyse(p).plates)
    }

    @Test fun analysisRejectsNonProject() {
        val bad = File(tmp.root, "x.3mf")
        ZipOutputStream(bad.outputStream()).use { z -> z.putNextEntry(java.util.zip.ZipEntry("3D/3dmodel.model")); z.write("<model/>".toByteArray()); z.closeEntry() }
        try { ThreeMfProject.analyse(bad); fail() } catch (e: NotAProject) { assertTrue(e.message!!.contains("project settings")) }
        val notZip = File(tmp.root, "y.3mf").apply { writeText("not a zip") }
        try { ThreeMfProject.analyse(notZip); fail() } catch (e: NotAProject) { assertTrue(e.message!!.contains("not a ZIP")) }
    }

    // ---------- planner ----------
    private fun pi(fils: List<PaletteEntry>, heads: List<H> = DEFAULT_HEADS, size: List<Double> = listOf(50.0, 50.0, 50.0),
                   overrides: Map<Int, Int> = emptyMap(), accepted: Map<Int, Int> = emptyMap(), scaleAccepted: Boolean = false) =
        PlanInput(fils, PrinterHeads.parsePrinter(printerState(heads)), size, overrides = overrides, accepted = accepted, scaleAccepted = scaleAccepted)

    private val SNOOPY = listOf(PaletteEntry(1, "#FFFFFF", "PLA"), PaletteEntry(2, "#C12E1F", "PLA"),
        PaletteEntry(3, "#000000", "PLA"), PaletteEntry(4, "#3F8E43", "PLA"))

    @Test fun planSnoopyCloseMatchThenAccept() {
        val p = Planner.plan(pi(SNOOPY))
        assertEquals(mapOf(1 to 0, 2 to 1, 3 to 2, 4 to 3), p.mapping())
        assertEquals(listOf("close_match"), p.questions.map { it.kind })
        assertEquals("Green is only a close match for Dark green on T3 (ΔE 17).", p.questions[0].message)
        assertEquals(17.0, p.questions[0].deltaE!!, 0.0)
        assertTrue(Planner.plan(pi(SNOOPY, accepted = mapOf(4 to 3))).questions.isEmpty())
    }

    @Test fun planNoMatchOrange() {
        val fils = SNOOPY.take(3) + PaletteEntry(4, "#F4852A", "PLA")
        val heads = DEFAULT_HEADS.take(1) + H("Snapmaker", "PLA", "Basic", "2E5F35", true) + DEFAULT_HEADS[2] + H("Generic", "PLA", "NONE", "C3322A", true)
        val kinds = Planner.plan(pi(fils, heads)).questions.map { it.kind }.toSet()
        assertTrue("no_match" in kinds || "close_match" in kinds)
    }

    @Test fun planMaterialMissing() {
        val p = Planner.plan(pi(listOf(PaletteEntry(1, "#FFFFFF", "PETG"))))
        assertEquals("material_missing", p.questions[0].kind)
        assertTrue("nothing loaded is PETG" in p.questions[0].message!!)
    }

    @Test fun planTooBigAndScale() {
        val p = Planner.plan(pi(SNOOPY.take(1), size = listOf(305.0, 152.0, 2.8)))
        val q = p.questions.first { it.kind == "too_big" }
        assertEquals(0.852, q.scale!!, 0.001)
        assertEquals("Too big for the U1 bed: 305 × 152 mm (bed 270 × 270 mm). Scale to 85% (260 × 130 mm)? Everything shrinks, including thickness.", q.message)
        assertEquals(listOf(270.0, 270.0), q.bedSize())
        val p2 = Planner.plan(pi(SNOOPY.take(1), size = listOf(305.0, 152.0, 2.8), scaleAccepted = true))
        assertEquals(0.852, p2.scale, 0.001); assertTrue(p2.questions.isEmpty())
    }

    @Test fun planTooManyColoursAndMerge() {
        val fils = SNOOPY + PaletteEntry(5, "#FAFAFA", "PLA")
        val q = Planner.plan(pi(fils)).questions[0]
        assertEquals("too_many_colours", q.kind); assertEquals(listOf(listOf(5, 1)), q.suggestions)
        val p2 = Planner.plan(pi(fils, overrides = mapOf(1 to 0, 5 to 0, 2 to 1, 3 to 2, 4 to 3), accepted = mapOf(4 to 3)))
        val levels = p2.assignments.associate { it.filament to it.level }
        assertEquals("merged", levels[1]); assertEquals("merged", levels[5]); assertTrue(p2.questions.isEmpty())
    }

    @Test fun planEmptyToolheadAndNozzle() {
        val heads = DEFAULT_HEADS.take(3) + H("NONE", "NONE", "NONE", "FFFFFF", false)
        val p = Planner.plan(pi(SNOOPY, heads))
        assertEquals("too_many_colours", p.questions.firstOrNull()?.kind)
        val heads2 = DEFAULT_HEADS.mapIndexed { i, h -> if (i == 0) h.copy(nozzle = 0.6) else h }
        val p2 = Planner.plan(pi(SNOOPY.take(1), heads2))
        val q = p2.questions.first { it.kind == "nozzle_mismatch" }
        assertEquals("T0 has a 0.6 mm nozzle; only 0.4 mm is supported.", q.message)
    }

    // ---------- preprocess ----------
    @Test fun preprocessRemapAndFixes() {
        val src = tmp3mf(colours = listOf("#A48A5B", "#FFFF00", "#000000"), objects = listOf(Obj(paint = (0 until 12).associateWith { "0C" })))
        val dst = File(tmp.root, "out.3mf")
        val report = Preprocess.preprocess(src, dst, mapOf(3 to 0), listOf("#111111", "#222222", "#333333", "#444444"), listOf("A", "B", "C", "D"))
        ZipFile(dst).use { z ->
            val proj = AppJson.parseToJsonElement(z.getInputStream(z.getEntry("Metadata/project_settings.config")).readBytes().decodeToString()).jsonObject
            assertEquals(listOf("#111111", "#222222", "#333333", "#444444"), proj["filament_colour"]!!.jsonArray.map { it.jsonPrimitive.content })
            assertEquals("1", proj["wall_filament"]!!.jsonPrimitive.content)
            assertFalse("upward_compatible_machine" in proj)
            assertEquals(4, proj["nozzle_temperature"]!!.jsonArray.size)
            assertEquals(6, proj["different_settings_to_system"]!!.jsonArray.size)
            val model = z.getInputStream(z.getEntry("3D/Objects/object_1.model")).readBytes().decodeToString()
            assertTrue("paint_color=\"4\"" in model); assertFalse("paint_color=\"0C\"" in model)
            assertNull(z.getEntry("Metadata/plate_1.gcode"))
            val ms = z.getInputStream(z.getEntry("Metadata/model_settings.config")).readBytes().decodeToString()
            assertTrue("<metadata key=\"extruder\" value=\"1\"/>" in ms)
            assertTrue("key=\"filament_maps\" value=\"1 1 1 1\"" in ms)
        }
        assertTrue(report.any { "stripped" in it })
        assertEquals("filament map (project -> toolhead): 3->T0", report[0])
    }

    @Test fun preprocessFitCentresOnSourceBed() {
        val src = tmp3mf(objects = listOf(Obj(size = listOf(305.0, 152.0, 2.8))))
        val dst = File(tmp.root, "fit.3mf")
        val report = Preprocess.preprocess(src, dst, mapOf(1 to 0), List(4) { "#FFFFFF" }, List(4) { "A" }, scale = 0.852, srcCentre = 128.0 to 128.0)
        val f = ThreeMfProject.footprint(dst)
        assertEquals(305 * 0.852, f[1] - f[0], 0.1)
        assertEquals(128.0, (f[0] + f[1]) / 2, 0.1); assertEquals(128.0, (f[2] + f[3]) / 2, 0.1)
        assertTrue("scaled to 85.2% and centred" in report)
    }

    // ---------- profiles (bundled assets; expectations printed by the Python code on the same files) ----------
    @Test fun profilesPickAndWrite() {
        val idx = Profiles.loadIndex(LocalFixtures.profiles, "Snapmaker U1 (0.4 nozzle)")
        assertEquals("faebdc6cdd9a", idx.bundleHash)
        assertEquals(48, idx.filaments.size); assertEquals(8, idx.processes.size)
        assertEquals("Generic ABS @U1 0.4 nozzle", idx.filaments.values.first())
        val heads = PrinterHeads.parsePrinter(printerState(DEFAULT_HEADS))
        assertEquals("Snapmaker PLA Basic @U1 0.4 nozzle", Profiles.pickFilament(idx, heads[0]))
        assertEquals("Snapmaker PLA Matte @U1 0.4 nozzle", Profiles.pickFilament(idx, heads[1]))
        assertEquals("Generic PLA @U1 0.4 nozzle", Profiles.pickFilament(idx, heads[3]))
        val petg = PrinterHeads.parsePrinter(printerState(List(4) { H("Snapmaker", "PETG", "HF", "FFFFFF", true) }))[0]
        assertEquals("Snapmaker PETG HF @U1 0.4 nozzle", Profiles.pickFilament(idx, petg))
        val lhs = listOf(null, 0.08, 0.1, 0.12, 0.16, 0.2, 0.24, 0.28, 0.3)
        val expected = listOf("0.20mm Standard", "0.08mm Standard", "0.10mm Color Mixing", "0.12mm Standard", "0.16mm Standard",
            "0.20mm Standard", "0.24mm Standard", "0.28mm Standard", "0.28mm Standard").map { "$it @Snapmaker U1 (0.4 nozzle)" }
        assertEquals(expected, lhs.map { Profiles.pickProcess(idx, it) })

        val names = heads.map { Profiles.pickFilament(idx, it) }
        val out = File(tmp.root, "profiles")
        val w = Profiles.writeJobProfiles(idx, out, Profiles.pickProcess(idx, 0.2), names, mapOf("enable_support" to "1"), "Textured PEI Plate", arrange = true)
        fun json(f: File) = AppJson.parseToJsonElement(f.readText()).jsonObject
        val proc = json(w.process)
        assertEquals("1", proc["enable_support"]!!.jsonPrimitive.content)
        assertTrue(proc["inherits"]!!.jsonPrimitive.content.startsWith("0.20mm"))
        assertEquals("User", proc["from"]!!.jsonPrimitive.content)
        assertFalse("wipe_tower_filament" in proc); assertFalse("instantiation" in proc)
        assertEquals("Textured PEI Plate", proc["curr_bed_type"]!!.jsonPrimitive.content)
        assertEquals(JsonArray(listOf(JsonPrimitive("235"))), proc["wipe_tower_x"])
        assertEquals(138, proc.size)
        val f2 = json(w.filaments[2])
        assertEquals("Snapmaker PLA Basic @U1 0.4 nozzle T2", f2["name"]!!.jsonPrimitive.content)   // duplicate preset renamed per slot
        assertEquals(listOf(118, 119, 118, 115), w.filaments.map { json(it).size })
        val mach = json(w.machine)
        assertEquals("Snapmaker U1 (0.4 nozzle)", mach["inherits"]!!.jsonPrimitive.content)
        assertEquals("klipper", mach["gcode_flavor"]!!.jsonPrimitive.content)
        assertEquals(88, mach.size)
    }

    @Test fun sanitiseCreator() {
        val s = Profiles.sanitiseCreator(mapOf("tree_support_wall_count" to "-1", "wall_loops" to "-1", "support_air_filtration" to "0",
            "brim_width" to "-1", "enable_support" to "1"))
        assertEquals(mapOf("brim_width" to "-1", "enable_support" to "1"), s)
    }

    @Test fun cleanName() {
        assertEquals("Peppermint Star Tree", LocalJobStore.cleanName("Peppermint%20Star%20Tree.3mf;filename*=utf-8''Pepp"))
        assertEquals("Cap holder", LocalJobStore.cleanName("Cap holder.3mf"))
        assertEquals("x", LocalJobStore.cleanName("/storage/emulated/0/Download/x.3MF"))
        assertEquals("model", LocalJobStore.cleanName(null))
    }

    private fun g0() = File(tmp.root, "not-a-zip.3mf").apply { writeText("nope") }

    @Test fun selectPlatesAndCountParts() {
        val src = tmp3mf(colours = listOf("#CCCCCC", "#FD8008"),
            objects = listOf(Obj(extruder = 1), Obj(extruder = 2, offset = 300.0 to 20.0), Obj(extruder = 2, offset = 340.0 to 20.0)),
            plates = listOf(listOf(1), listOf(2, 3)))
        val full = ThreeMfProject.analyse(src)
        assertEquals(2, full.plates); assertEquals(listOf(listOf(1), listOf(2)), full.plateDetails.map { it.filaments })
        val dst = File(tmp.root, "sel.3mf")
        val (n2, report) = Preprocess.selectPlates(src, dst, listOf(2), 128.0 to 128.0)
        val a = ThreeMfProject.analyse(dst)
        assertEquals(2, n2); assertEquals(1, a.plates); assertEquals(listOf(2), a.filamentsUsed)
        assertEquals(listOf("selected plate(s) [2] (2 parts), left out 1 unused mesh file(s)"), report)
        // Only the meshes of the kept objects remain, and every remaining reference resolves.
        java.util.zip.ZipFile(dst).use { z ->
            val meshes = z.entries().toList().map { it.name }.filter { it.startsWith("3D/Objects/") }.toSet()
            val refs = Preprocess.componentPaths(String(z.getInputStream(z.getEntry("3D/3dmodel.model")).readBytes()))
            assertEquals(refs, meshes); assertEquals(2, meshes.size)
        }
        val f = ThreeMfProject.footprint(dst)
        assertEquals(128.0, (f[0] + f[1]) / 2, 0.1); assertEquals(128.0, (f[2] + f[3]) / 2, 0.1)
        val all = File(tmp.root, "all.3mf")
        val (n3, report3) = Preprocess.selectPlates(src, all, listOf(1, 2), 128.0 to 128.0)
        assertEquals(3, n3); assertEquals(listOf(1, 2), ThreeMfProject.analyse(all).filamentsUsed)
        assertEquals("selected plate(s) [1, 2] (3 parts), to be arranged on one bed", report3[0])
        assertEquals(listOf("#CCCCCC", "#FD8008"), SlicerOutput.projectColours(src))
        assertEquals(emptyList<String>(), SlicerOutput.projectColours(g0()))
        val g = File(tmp.root, "x.gcode")
        g.writeText("; HEADER\nEXCLUDE_OBJECT_DEFINE NAME=a\nEXCLUDE_OBJECT_DEFINE NAME=b\nG1 X1\n")
        assertEquals(2, Preprocess.countParts(g))
        g.writeText("; no labels\nG1 X1\n")
        assertNull(Preprocess.countParts(g))
    }

    // ---------- slicer output helpers ----------
    @Test fun parseFakeFooterAndDurations() {
        val g = File(tmp.root, "plate_1.gcode").apply { writeText(com.u1bridge.app.local.engine.FakeSlicerEngine.gcode(listOf(0, 2))) }
        val (s, grams, layers) = SlicerOutput.parseFooter(g)
        assertEquals(3723, s); assertEquals(listOf(5.0, 0.0, 5.0, 0.0), grams); assertEquals(10, layers)
        assertEquals(0, SlicerOutput.toolChanges(g))
        assertEquals(93784, SlicerOutput.parseDuration("1d 2h 3m 4s"))
        val log = "blah\nParam values in 3mf/config error:\ntree_support_wall_count: -1 not in range [0, 2]\nwall_loops: invalid value\n"
        assertEquals(listOf("tree_support_wall_count", "wall_loops"), SlicerOutput.invalidKeys(log))
        assertEquals(emptyList<String>(), SlicerOutput.invalidKeys("wall_loops: invalid"))
    }

    @Test fun engineErrorMapping() {
        val out = File(tmp.root, "out")
        fun res(code: Int, msg: String = "", gcode: File? = null) = com.u1bridge.app.local.engine.EngineResult(code, gcode, msg, emptyList(), "line1\nline2\n")
        try { SlicerOutput.fromEngine(res(139), out, emptyList()); fail() } catch (e: SliceError) { assertEquals("slicer_crashed", e.code) }
        try { SlicerOutput.fromEngine(res(1), out, emptyList()); fail() } catch (e: SliceError) { assertEquals("slicer_crashed", e.code) }
        try { SlicerOutput.fromEngine(res(-50, "x"), out, emptyList()); fail() } catch (e: SliceError) {
            assertEquals("slicer_error", e.code); assertEquals(SlicerOutput.KNOWN[-50], e.message)
        }
        File(out, "result.json").writeText("{\"return_code\": -17, \"error_string\": \"preset mismatch\"}")
        try { SlicerOutput.fromEngine(res(255), out, emptyList()); fail() } catch (e: SliceError) {
            assertEquals("slicer_error", e.code); assertEquals(SlicerOutput.KNOWN[-17], e.message)
        }
        File(out, "result.json").delete()
        try { SlicerOutput.fromEngine(res(0), out, emptyList()); fail() } catch (e: SliceError) { assertEquals("The slicer reported an error.", e.message) }
        File(out, "plate_1.gcode").writeText(com.u1bridge.app.local.engine.FakeSlicerEngine.gcode(listOf(1)))
        val ok = SlicerOutput.fromEngine(res(0), out, listOf("x"))
        assertEquals("1h 02m", ok.estimateText); assertEquals("line1\nline2", ok.logTail); assertEquals("line1\nline2\n", File(out, "slicer.log").readText())
    }

    // ---------- thumbnails ----------
    @Test fun twoColourPlateImageCountsAsBlank() {
        // Like Pillow's getcolors: <= 2 colours is "blank", so the fixture's white/red image falls back to the mesh.
        val src = tmp3mf(colours = listOf("#F2F2EE"))
        val prev = Thumbnails.makePreview(ImageIoPngCodec, src, src, listOf("#F2F2EE"))
        assertEquals(300, prev.width)
        assertTrue(prev.px.any { (it and 0xFFFFFF) == 0xF2F2EE && (it ushr 24) == 255 })
        assertEquals(0, prev[2, 2])
    }

    @Test fun previewFromPlateImageAndInject() {
        // A 200x100 plate image with a 3-colour model in a transparent area: cropped to the model + 8 % margin.
        val png = Raster(200, 100)
        for (y in 40 until 60) for (x in 90 until 110) png[x, y] = if (x < 95) 0xFFFF0000.toInt() else if (x < 100) 0xFF00FF00.toInt() else 0xFF0000FF.toInt()
        val src = File(tmp.root, "img.3mf")
        ZipOutputStream(src.outputStream()).use { z ->
            z.putNextEntry(java.util.zip.ZipEntry("Metadata/plate_1.png")); z.write(ImageIoPngCodec.encode(png)); z.closeEntry()
        }
        val prev = Thumbnails.makePreview(ImageIoPngCodec, src, src, emptyList())
        assertEquals(300, prev.width); assertEquals(300, prev.height)
        // 20 px model + 1 px margin each side = 22 px, scaled to 300: the model fills the canvas
        assertEquals(255, prev[150, 150] ushr 24)
        assertEquals(0xFF0000, prev[30, 150] and 0xFFFFFF); assertEquals(0x0000FF, prev[270, 150] and 0xFFFFFF)
        val g = File(tmp.root, "t.gcode").apply { writeText("; HEADER_BLOCK_START\n; HEADER_BLOCK_END\nG1 X1\n") }
        Thumbnails.inject(ImageIoPngCodec, g, prev)
        val text = g.readText()
        assertTrue(text.startsWith("; HEADER_BLOCK_START\n; HEADER_BLOCK_END\n\n; THUMBNAIL_BLOCK_START\n; thumbnail begin 48x48 "))
        assertTrue("; thumbnail begin 300x300 " in text); assertTrue(text.endsWith("; THUMBNAIL_BLOCK_END\nG1 X1\n"))
        assertTrue(text.lines().filter { it.startsWith("; ") }.all { it.length <= 80 })
        val g2 = File(tmp.root, "t2.gcode").apply { writeText("G1 X1\n") }
        Thumbnails.inject(ImageIoPngCodec, g2, prev)
        assertTrue(g2.readText().startsWith("\n; THUMBNAIL_BLOCK_START\n") && g2.readText().endsWith("G1 X1\n"))
    }

    @Test fun thumbnailSizeRule() {
        assertNull(Raster.thumbnailSize(64, 64, 300, 300))
        assertEquals(300 to 150, Raster.thumbnailSize(600, 300, 300, 300))
        assertEquals(48 to 24, Raster.thumbnailSize(300, 150, 48, 48))
    }

    @Suppress("unused") private fun unusedQuestionKinds() = Question.CHOOSE_PLATES
    @Suppress("unused") private fun unusedJson(o: JsonObject) = o
}
