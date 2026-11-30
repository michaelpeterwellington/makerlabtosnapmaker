package com.u1bridge.app.local

import com.u1bridge.app.backend.Answers
import com.u1bridge.app.backend.BackendException
import com.u1bridge.app.backend.Job
import com.u1bridge.app.backend.JobOptions
import com.u1bridge.app.backend.ToolheadSnapshot
import com.u1bridge.app.local.LocalFixtures.DEFAULT_HEADS
import com.u1bridge.app.local.LocalFixtures.make3mf
import com.u1bridge.app.local.LocalFixtures.printerState
import com.u1bridge.app.local.LocalFixtures.waitFor
import com.u1bridge.app.local.engine.EngineRequest
import com.u1bridge.app.local.engine.EngineResult
import com.u1bridge.app.local.engine.FakeSlicerEngine
import com.u1bridge.app.local.engine.SlicerEngine
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonPrimitive
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

/** Port of backend/tests/test_api.py against the on-phone store (LocalSliceService = the HTTP layer). */
class LocalApiTest {
    @get:Rule val tmp = TemporaryFolder()
    private val stores = mutableListOf<LocalJobStore>()

    private fun service(engine: SlicerEngine = FakeSlicerEngine(delayMs = 0), root: File = tmp.newFolder()): LocalSliceService {
        val s = LocalFixtures.store(root, engine)
        stores += s
        return LocalSliceService(s)
    }

    @After fun close() = stores.forEach { it.close() }

    private suspend fun LocalSliceService.post(path: File, heads: List<H> = DEFAULT_HEADS, name: String = "Snoopy.3mf",
                                               plates: List<Int>? = null, combine: Boolean? = null): Job =
        createJob(path, name, printerState(heads), JobOptions(keepCreatorSettings = true, plates = plates, combine = combine))

    private suspend fun expectCode(code: Int, block: suspend () -> Unit) {
        try { block(); fail("expected HTTP $code") } catch (e: BackendException) { assertEquals(e.message, code, e.httpCode) }
    }

    private fun f(name: String) = File(tmp.root, name)

    @Test fun healthAndBadFile() = runBlocking {
        val svc = service()
        val h = svc.health()
        assertTrue(h.ok); assertEquals("fake", h.slicer); assertEquals("faebdc6cdd9a", h.profiles); assertEquals(0, h.queue)
        val bad = f("x.3mf").apply { writeText("not a zip") }
        expectCode(400) { svc.post(bad) }
        val p = make3mf(f("p.3mf"))
        expectCode(400) { svc.post(p, plates = emptyList()) }
        expectCode(404) { svc.getJob("jp_nothere") }
    }

    @Test fun fullFlowCloseMatch() = runBlocking {
        val svc = service()
        val st = svc.store
        val p = make3mf(f("snoopy.3mf"), colours = listOf("#FFFFFF", "#C12E1F", "#000000", "#3F8E43"),
            objects = listOf(Obj(size = listOf(34.0, 55.0, 80.0), paint = mapOf(0 to "8", 1 to "0C", 2 to "1C"))))
        val created = svc.post(p)
        assertTrue(created.id.startsWith("jp_")); assertEquals("Snoopy", created.name)
        var j = st.waitFor(created.id, Job.NEEDS_INPUT, Job.QUEUED, Job.SLICING, Job.SLICED, Job.FAILED)
        assertEquals(Job.NEEDS_INPUT, j.state)
        assertEquals(listOf("close_match"), j.questions.map { it.kind })
        assertEquals(ToolheadSnapshot(0, "PLA", "#F2F2EE"), j.plan!!.toolheadsSnapshot[0])
        assertEquals("0.20mm Standard @Snapmaker U1 (0.4 nozzle)", j.plan!!.processPreset)
        expectCode(409) { svc.downloadGcode(j.id, f("early.gcode")) { _, _ -> } }
        j = svc.answer(j.id, Answers(accept = listOf(4)))
        assertTrue(j.state in setOf(Job.QUEUED, Job.SLICING, Job.SLICED))
        j = st.waitFor(j.id, Job.SLICED, Job.FAILED)
        assertEquals(j.error?.toString(), Job.SLICED, j.state)
        val res = j.result!!
        assertEquals(listOf(0, 1, 2, 3), res.toolheadsUsed)
        assertEquals(JsonArray((0 until 4).map { JsonArray(listOf(JsonPrimitive(it), JsonPrimitive(it))) }), res.startOptions!!["map_table"])
        assertEquals("1h 02m", res.estimateText); assertEquals(3723L, res.estimateS); assertEquals(10, res.layerCount)
        assertTrue(res.gcodeName.startsWith("Snoopy_jp"))
        val dest = f("dl/out.gcode")
        var progress = 0L
        svc.downloadGcode(j.id, dest) { d, _ -> progress = d }
        val g = dest.readText()
        assertTrue("; thumbnail begin 300x300" in g && "; thumbnail begin 48x48" in g)
        assertEquals(dest.length(), progress); assertEquals(res.gcodeBytes, dest.length())
        assertTrue(svc.thumbnail(j.id)!!.copyOfRange(0, 4).contentEquals(byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47)))
        val log = svc.log(j.id)
        assertTrue("filament map" in log && "sliced" in log)
        assertTrue("creator settings: enable_support=1" in log)
        expectCode(409) { svc.answer(j.id, Answers()) }
    }

    @Test fun activityCoversReadingAndSlicing() = runBlocking {
        // A slow fake engine so the slice is observable; activity drives the foreground service.
        val svc = service(FakeSlicerEngine(delayMs = 400))
        val st = svc.store
        val seen = java.util.Collections.synchronizedSet(mutableSetOf<String>())
        val watcher = launch(kotlinx.coroutines.Dispatchers.Default) {
            st.activity.collect { list -> list.forEach { seen += it.what } }
        }
        assertTrue(st.activity.value.isEmpty())
        val p = make3mf(f("plain-act.3mf"), colours = listOf("#000000"), objects = listOf(Obj()))
        val created = svc.post(p, name = "Cap holder.3mf")
        val j = st.waitFor(created.id, Job.SLICED, Job.FAILED, Job.NEEDS_INPUT)
        assertEquals(Job.SLICED, j.state)
        val t0 = System.currentTimeMillis()
        while (st.activity.value.isNotEmpty() && System.currentTimeMillis() - t0 < 5000) kotlinx.coroutines.delay(20)
        watcher.cancel()
        assertTrue("activity should be empty once sliced", st.activity.value.isEmpty())
        assertTrue("saw $seen", LocalJobStore.WORK_READING in seen && LocalJobStore.WORK_SLICING in seen)
    }

    @Test fun autoSlicesWhenEverythingMatches() = runBlocking {
        val svc = service()
        val p = make3mf(f("plain.3mf"), colours = listOf("#000000"), objects = listOf(Obj()))
        val id = svc.post(p, name = "Cap holder.3mf").id
        val j = svc.store.waitFor(id, Job.SLICED, Job.FAILED, Job.NEEDS_INPUT)
        assertEquals(j.error?.toString(), Job.SLICED, j.state)
        assertEquals(2, j.plan!!.assignments[0].toolhead)
        assertEquals(listOf(2), j.result!!.toolheadsUsed)
        assertEquals("Cap holder", j.name)
    }

    // plate 1: grey part, plate 2: orange parts, plate 3: grey part -> groups [[1, 3], [2]]
    private fun skadisLike(name: String = "mp.3mf") = make3mf(f(name), colours = listOf("#CCCCCC", "#FD8008"),
        objects = listOf(Obj(extruder = 1, size = listOf(60.0, 60.0, 80.0)),
            Obj(extruder = 2, size = listOf(40.0, 40.0, 20.0), offset = 300.0 to 20.0),
            Obj(extruder = 2, size = listOf(30.0, 30.0, 10.0), offset = 360.0 to 20.0),
            Obj(extruder = 1, size = listOf(50.0, 20.0, 10.0), offset = 20.0 to -200.0)),
        plates = listOf(listOf(1), listOf(2, 3), listOf(4)))

    @Test fun largeProjectEstimatesOnePlateAtATime() = runBlocking {
        // Force the large-project path: each plate cut out and sliced alone, no all-on-one-bed estimate.
        val s = LocalFixtures.store(tmp.newFolder(), config = LocalConfig(estimateMaxMeshBytes = 0)).also { stores += it }
        val svc = LocalSliceService(s)
        val id = svc.post(skadisLike()).id
        svc.store.waitFor(id, Job.NEEDS_INPUT)
        var q = svc.getJob(id).questions[0]
        withTimeout(20_000) { while (q.estimates!!.state == "pending") { delay(50); q = svc.getJob(id).questions[0] } }
        assertEquals("ready", q.estimates!!.state)
        assertEquals(setOf("1", "2", "3"), q.estimates!!.plates.keys)
        assertNull(q.estimates!!.combined)
        assertTrue(svc.log(id).contains("one plate at a time"))
    }

    @Test fun analysisIsCachedNextToTheFile() {
        val src = make3mf(f("cached.3mf"), colours = listOf("#000000"), objects = listOf(Obj()))
        val a = ThreeMfProject.analyseCached(src, "First")
        assertTrue(File(tmp.root, ".cached.3mf.analysis.json").isFile)
        val b = ThreeMfProject.analyseCached(src, "Second")
        assertEquals(a.copy(name = "Second"), b)
    }

    @Test fun multiPlateChooseQuestion() = runBlocking {
        val svc = service()
        val id = svc.post(skadisLike()).id
        var j = svc.store.waitFor(id, Job.NEEDS_INPUT, Job.REJECTED, Job.FAILED, Job.SLICED)
        assertEquals(Job.NEEDS_INPUT, j.state)
        var q = j.questions[0]
        assertEquals(1, j.questions.size); assertEquals("choose_plates", q.kind)
        assertEquals(listOf(1, 2, 3), q.plates.map { it.plate })
        assertEquals(2, q.plates[1].instances); assertEquals(listOf("#FD8008"), q.plates[1].colours)
        assertEquals(true, q.combine!!.possible); assertEquals(listOf(listOf(1, 3), listOf(2)), q.groups)
        assertEquals(3, j.analysis!!.plateList.size); assertEquals(emptyList<Double>(), j.analysis!!.sizeMm)
        withTimeout(20_000) {
            while (q.estimates!!.state == "pending") { delay(50); q = svc.getJob(id).questions[0] }
        }
        assertEquals("ready", q.estimates!!.state)
        assertEquals(setOf("1", "2", "3"), q.estimates!!.plates.keys)
        assertNotNull(q.estimates!!.combined)
        assertEquals(5.0, q.estimates!!.plates["2"]!!.filamentG!!, 0.0)
        val png = svc.platePreview(id, 2)!!
        assertTrue(png.copyOfRange(1, 4).contentEquals("PNG".toByteArray()))
        assertNull(svc.platePreview(id, 9))
        expectCode(400) { svc.answer(id, Answers(plates = listOf(7))) }
        expectCode(400) { svc.answer(id, Answers(accept = listOf(1))) }
        j = svc.getJob(id)
        assertEquals(Job.NEEDS_INPUT, j.state)
    }

    @Test fun multiPlateSinglePlate() = runBlocking {
        val svc = service()
        val id = svc.post(skadisLike()).id
        svc.store.waitFor(id, Job.NEEDS_INPUT)
        svc.answer(id, Answers(plates = listOf(2)))
        var j = svc.store.waitFor(id, Job.SLICED, Job.FAILED, Job.NEEDS_INPUT)
        if (j.state == Job.NEEDS_INPUT) {          // orange has no close spool loaded -> accept and go
            svc.answer(id, Answers(accept = listOf(2)))
            j = svc.store.waitFor(id, Job.SLICED, Job.FAILED)
        }
        assertEquals(j.error?.toString(), Job.SLICED, j.state)
        assertEquals(listOf(2), j.plan!!.plates); assertEquals(false, j.plan!!.combine)
        assertEquals(listOf(2), j.analysis!!.filaments.map { it.index })
        assertEquals(3, j.analysis!!.plates)
        assertTrue("selected plate(s) [2] (2 parts)" in svc.log(id))
    }

    @Test fun multiPlateCombineGroup() = runBlocking {
        val svc = service()
        val id = svc.post(skadisLike()).id
        svc.store.waitFor(id, Job.NEEDS_INPUT)
        svc.answer(id, Answers(plates = listOf(1, 3), combine = true))
        val j = svc.store.waitFor(id, Job.SLICED, Job.FAILED, Job.NEEDS_INPUT)
        assertEquals(j.error?.toString() + j.questions, Job.SLICED, j.state)
        assertEquals(listOf(1, 3), j.plan!!.plates); assertEquals(true, j.plan!!.combine)
        assertTrue("to be arranged on one bed" in svc.log(id))
        assertNotNull(svc.thumbnail(id))      // collage of the plate previews
    }

    @Test fun multiPlatePreselectedOption() = runBlocking {
        val svc = service()
        val p = skadisLike()
        val id = svc.post(p, name = "x.3mf", plates = listOf(3)).id
        val j = svc.store.waitFor(id, Job.SLICED, Job.FAILED, Job.NEEDS_INPUT)
        assertEquals(Job.SLICED, j.state); assertEquals(listOf(3), j.plan!!.plates)
    }

    @Test fun tooBigThenScaleAndBlankPreview() = runBlocking {
        val svc = service()
        val p = make3mf(f("plate.3mf"), colours = listOf("#F4F4EF"), objects = listOf(Obj(size = listOf(305.0, 152.0, 2.8))), blankPng = true)
        val id = svc.post(p, name = "matricula.3mf").id
        var j = svc.store.waitFor(id, Job.NEEDS_INPUT, Job.SLICED, Job.FAILED)
        assertEquals(listOf("too_big"), j.questions.map { it.kind })
        svc.answer(id, Answers(scale = true))
        j = svc.store.waitFor(id, Job.SLICED, Job.FAILED)
        assertEquals(Job.SLICED, j.state); assertEquals(0.852, j.plan!!.scale!!, 0.001)
        val im = ImageIoPngCodec.decode(svc.thumbnail(id)!!)!!
        // rendered from the mesh (the plate image was blank): opaque model pixels on a transparent canvas
        assertEquals(300, im.width); assertEquals(300, im.height)
        val alphas = im.px.map { it ushr 24 }
        assertEquals(0, alphas.min()); assertEquals(255, alphas.max())
        assertTrue(im.px.any { (it and 0xFFFFFF) == 0xF2F2EE })    // shaded off-white top face
        assertTrue("scaled to 85.2% and centred" in svc.log(id))
    }

    @Test fun newPrinterStateReplans() = runBlocking {
        val svc = service()
        val p = make3mf(f("o.3mf"), colours = listOf("#F4852A"), objects = listOf(Obj()))
        val id = svc.post(p).id
        var j = svc.store.waitFor(id, Job.NEEDS_INPUT, Job.SLICED)
        assertEquals("no_match", j.questions[0].kind)
        assertEquals("Orange isn't loaded. The closest is Red on T1 (ΔE 28). Load orange PLA and refresh, or print it in red.", j.questions[0].message)
        val heads = DEFAULT_HEADS.toMutableList().also { it[1] = H("Snapmaker", "PLA", "Basic", "F2802A", true) }
        svc.answer(id, Answers(printer = printerState(heads)))
        j = svc.store.waitFor(id, Job.SLICED, Job.FAILED)
        assertEquals(1, j.plan!!.assignments[0].toolhead); assertEquals(Job.SLICED, j.state)
    }

    @Test fun listAndDelete() = runBlocking {
        val root = tmp.newFolder()
        val svc = service(root = root)
        val p = make3mf(f("d.3mf"), colours = listOf("#000000"))
        val id = svc.post(p).id
        assertTrue(svc.store.list().any { it.id == id })
        svc.delete(id)
        expectCode(404) { svc.getJob(id) }
        delay(200)
        assertFalse(File(root, "jobs/$id").exists())
    }

    @Test fun notAProjectIsRejected() = runBlocking {
        val svc = service()
        val bad = f("bad.3mf")
        java.util.zip.ZipOutputStream(bad.outputStream()).use { z -> z.putNextEntry(java.util.zip.ZipEntry("3D/3dmodel.model")); z.write("<model/>".toByteArray()); z.closeEntry() }
        val j = svc.store.waitFor(svc.post(bad).id, Job.REJECTED, Job.FAILED)
        assertEquals(Job.REJECTED, j.state); assertEquals("not_a_project", j.error!!.code)
    }

    /** jobs.py _slice: invalid creator keys are dropped and the slice retried (at most 3 attempts). */
    @Test fun creatorSettingsRetryLoop() = runBlocking {
        val calls = mutableListOf<String>()
        val engine = object : SlicerEngine {
            val fake = FakeSlicerEngine(0)
            override val version = "scripted"
            override fun available() = true
            override suspend fun slice(req: EngineRequest): EngineResult {
                val proc = req.process.readText()
                calls += proc
                return if ("\"enable_support\"" in proc && calls.size == 1) {
                    EngineResult(255, null, "invalid params", listOf("enable_support"), "Param values in 3mf/config error:\nenable_support: invalid")
                } else fake.slice(req)
            }
        }
        val svc = service(engine)
        val p = make3mf(f("c.3mf"), colours = listOf("#000000"))
        val j = svc.store.waitFor(svc.post(p).id, Job.SLICED, Job.FAILED)
        assertEquals(j.error?.toString(), Job.SLICED, j.state)
        assertEquals(2, calls.size)
        assertTrue("slicer rejected creator settings ['enable_support']; dropped them (U1 defaults used) and retrying" in svc.log(j.id))
        assertEquals("1", com.u1bridge.app.data.AppJson.parseToJsonElement(calls[0]).let { (it as JsonObject)["enable_support"]!!.jsonPrimitive.content })
    }

    /** A failed estimate run is logged and skipped; the other estimates still come back. */
    @Test fun estimateFailureIsLogged() = runBlocking {
        val engine = object : SlicerEngine {
            val fake = FakeSlicerEngine(0)
            override val version = "half"
            override fun available() = true
            override suspend fun slice(req: EngineRequest): EngineResult =
                if (req.arrange) EngineResult(-50, null, "nothing on the bed", emptyList(), "") else fake.slice(req)
        }
        val svc = service(engine)
        val id = svc.post(skadisLike()).id
        var q = svc.store.waitFor(id, Job.NEEDS_INPUT).questions[0]
        withTimeout(20_000) { while (q.estimates!!.state == "pending") { delay(50); q = svc.getJob(id).questions[0] } }
        assertEquals("ready", q.estimates!!.state); assertEquals(3, q.estimates!!.plates.size); assertNull(q.estimates!!.combined)
        assertTrue("estimate slice failed (combined): ${SlicerOutput.KNOWN[-50]}" in svc.log(id))
    }

    @Test fun crashAndUnavailableEngine() = runBlocking {
        val crash = object : SlicerEngine {
            override val version = "crashy"
            override fun available() = true
            override suspend fun slice(req: EngineRequest) = EngineResult(139, null, "", emptyList(), "Segmentation fault")
        }
        var svc = service(crash)
        var j = svc.store.waitFor(svc.post(make3mf(f("a.3mf"), colours = listOf("#000000"))).id, Job.SLICED, Job.FAILED)
        assertEquals("slicer_crashed", j.error!!.code)
        svc = service(com.u1bridge.app.local.engine.UnavailableSlicerEngine)
        assertFalse(svc.health().ok)
        j = svc.store.waitFor(svc.post(make3mf(f("b.3mf"), colours = listOf("#000000"))).id, Job.SLICED, Job.FAILED)
        assertEquals("slicer_unavailable", j.error!!.code)
    }

    /** jobs.py's parts_missing check: fewer EXCLUDE_OBJECT_DEFINE labels than instances fails the job. */
    @Test fun partsMissing() = runBlocking {
        val engine = object : SlicerEngine {
            override val version = "lossy"
            override fun available() = true
            override suspend fun slice(req: EngineRequest): EngineResult {
                req.outDir.mkdirs()
                val g = File(req.outDir, "plate_1.gcode")
                g.writeText("; HEADER_BLOCK_END\nEXCLUDE_OBJECT_DEFINE NAME=a\n" + FakeSlicerEngine.gcode(listOf(0)))
                return EngineResult(0, g, "", emptyList(), "ok")
            }
        }
        val svc = service(engine)
        val p = make3mf(f("two.3mf"), colours = listOf("#F2F2EE"), objects = listOf(Obj(), Obj(offset = 10.0 to 10.0)))
        val j = svc.store.waitFor(svc.post(p).id, Job.SLICED, Job.FAILED)
        assertEquals("parts_missing", j.error!!.code)
        assertTrue(j.error!!.message.startsWith("The slicer left out 1 of 2 parts"))
    }

    /** Not in the backend (in-memory): jobs survive an app restart. */
    @Test fun jobsSurviveRestart() = runBlocking {
        val root = tmp.newFolder()
        var svc = service(root = root)
        val sliced = svc.post(make3mf(f("s.3mf"), colours = listOf("#000000"))).id
        svc.store.waitFor(sliced, Job.SLICED)
        val waiting = svc.post(make3mf(f("w.3mf"), colours = listOf("#F4852A"))).id
        svc.store.waitFor(waiting, Job.NEEDS_INPUT)
        svc.store.close()
        svc = service(root = root)
        assertEquals(Job.SLICED, svc.getJob(sliced).state)
        assertNotNull(svc.thumbnail(sliced))
        val j = svc.store.waitFor(waiting, Job.NEEDS_INPUT)
        assertEquals("no_match", j.questions[0].kind)
        svc.answer(waiting, Answers(accept = listOf(1)))
        assertEquals(Job.SLICED, svc.store.waitFor(waiting, Job.SLICED, Job.FAILED).state)
    }

    @Test fun ttlCleanup() = runBlocking {
        var now = System.currentTimeMillis()
        val root = tmp.newFolder()
        val s1 = LocalFixtures.store(root, clock = { now }).also { stores += it }
        val id = LocalSliceService(s1).post(make3mf(f("t.3mf"), colours = listOf("#000000"))).id
        s1.waitFor(id, Job.SLICED)
        s1.close()
        now += 181 * 60_000L
        val s2 = LocalFixtures.store(root, clock = { now }).also { stores += it }
        assertNull(s2.get(id))
        assertFalse(File(root, "jobs/$id").exists())
    }
}
