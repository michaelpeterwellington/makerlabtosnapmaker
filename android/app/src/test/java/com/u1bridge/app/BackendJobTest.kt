package com.u1bridge.app

import com.u1bridge.app.backend.Answers
import com.u1bridge.app.backend.BackendErrors
import com.u1bridge.app.backend.Job
import com.u1bridge.app.backend.JobOptions
import com.u1bridge.app.backend.Question
import com.u1bridge.app.data.AppJson
import com.u1bridge.app.jobs.DisplayState
import com.u1bridge.app.jobs.LocalJob
import com.u1bridge.app.jobs.LocalState
import com.u1bridge.app.jobs.sortForList
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class BackendJobTest {
    @Test
    fun parsesApiExampleJob() {
        val j = Job.parse(Fixtures.JOB_NEEDS_INPUT)
        assertEquals("j_7f3a2c9e", j.id)
        assertEquals(Job.NEEDS_INPUT, j.state)
        assertFalse(j.isWorking)
        assertFalse(j.isTerminal)
        val a = j.analysis!!
        assertEquals(1, a.plates)
        assertEquals(listOf(34.0, 55.0, 80.0), a.sizeMm)
        assertEquals("Bambu Lab P1S", a.sourcePrinter)
        assertEquals("#C12E1F", a.filaments[1].colour)
        assertEquals("tree(auto)", a.creatorSettings["support_type"]!!.jsonPrimitive.content)
        val p = j.plan!!
        assertEquals(2, p.assignments.size)
        assertEquals("close", p.assignments[1].level)
        assertEquals(14.2, p.assignments[1].deltaE!!, 1e-9)
        assertFalse(p.assignments[1].accepted)
        assertEquals("0.20mm Standard @Snapmaker U1 (0.4 nozzle)", p.processPreset)
        assertEquals(listOf(0, 3), p.toolheadsSnapshot.map { it.toolhead })
        assertEquals("#2E5F35", p.toolheadsSnapshot[1].colour)
        val q = j.questions.single()
        assertEquals(Question.CLOSE_MATCH, q.kind)
        assertEquals(4, q.filament)
        assertEquals(3, q.toolhead)
        assertNull(j.result)
        assertNull(j.error)
    }

    @Test
    fun parsesSlicedResultAndIgnoresUnknownFields() {
        val j = Job.parse(Fixtures.JOB_SLICED)
        assertTrue(j.isTerminal)
        val r = j.result!!
        assertEquals("Snoopy_with_Christmas_Gift_j7f3a2c.gcode", r.gcodeName)
        assertEquals(13697712L, r.gcodeBytes)
        assertEquals("3h 54m", r.estimateText)
        assertEquals(listOf(38.1, 9.6, 7.9, 10.4), r.filamentG)
        assertEquals(listOf(0, 1, 2, 3), r.toolheadsUsed)
        assertEquals(400, r.layerCount)
        assertEquals(JsonPrimitive(1), r.startOptions!!["bed_level"])
    }

    @Test
    fun parsesErrorAndOtherQuestionKinds() {
        val j = Job.parse(
            """{"id":"j1","state":"failed","error":{"code":"slicer_crashed","message":"The slicer crashed.","detail":"exit 139"},
               "questions":[
                 {"id":"q1","kind":"too_big","size_mm":[305,152,2.8],"bed_mm":270,"scale":0.852},
                 {"id":"q2","kind":"too_big","bed_mm":[270,260]},
                 {"id":"q3","kind":"too_many_colours","count":6,"suggestions":[[5,2],[6,1]]},
                 {"id":"q4","kind":"material_missing","filament":2,"material":"PETG"},
                 {"id":"q5","kind":"nozzle_mismatch","toolhead":1,"nozzle_diameter":0.6}
               ]}"""
        )
        assertEquals("slicer_crashed", j.error!!.code)
        assertEquals("exit 139", j.error.detail)
        assertEquals(listOf(270.0, 270.0), j.questions[0].bedSize())
        assertEquals(0.852, j.questions[0].scale!!, 1e-9)
        assertEquals(listOf(270.0, 260.0), j.questions[1].bedSize())
        assertEquals(listOf(listOf(5, 2), listOf(6, 1)), j.questions[2].suggestions)
        assertEquals("PETG", j.questions[3].material)
        assertEquals(0.6, j.questions[4].nozzleDiameter!!, 1e-9)
    }

    @Test
    fun answersLeaveOutNullFields() {
        assertEquals("""{"accept":[4]}""", Answers(accept = listOf(4)).toJson())
        val full = AppJson.parseToJsonElement(
            Answers(
                accept = listOf(4), mapping = mapOf("4" to 1), scale = true,
                printer = JsonObject(mapOf("x" to JsonPrimitive(1))), keepCreatorSettings = true,
            ).toJson()
        )
        assertEquals(
            AppJson.parseToJsonElement("""{"accept":[4],"mapping":{"4":1},"scale":true,"printer":{"x":1},"keep_creator_settings":true}"""),
            full,
        )
        assertEquals("""{"keep_creator_settings":false}""", JobOptions(false).toJson())
    }

    @Test
    fun errorMessagesArePlainEnglish() {
        assertEquals("The backend secret is wrong. Check it in Settings.", BackendErrors.message(401, "{}"))
        assertEquals("This project has 3 plates.", BackendErrors.message(400, """{"error":{"code":"multi_plate","message":"This project has 3 plates."}}"""))
        assertEquals("Not a 3MF", BackendErrors.message(400, """{"detail":"Not a 3MF"}"""))
        assertTrue(BackendErrors.message(500, "oops").contains("500"))
    }

    @Test
    fun localDisplayStateAndOrdering() {
        val base = LocalJob(localId = "a", name = "A", source = "MakerWorld", createdAt = 1, fileName = "a.3mf", localState = LocalState.NONE)
        assertEquals(DisplayState.NEEDS, base.copy(backend = Job.parse(Fixtures.JOB_NEEDS_INPUT)).display)
        val sliced = base.copy(backend = Job.parse(Fixtures.JOB_SLICED))
        assertEquals(DisplayState.READY, sliced.display)
        assertTrue(sliced.needsBackend) // G-code not saved locally yet
        assertFalse(sliced.copy(gcodePath = "/x.gcode").needsBackend)
        assertEquals(DisplayState.SLICING, base.copy(backend = Job(state = "queued")).display)
        assertTrue(base.copy(backend = Job(state = "slicing")).backendWorking)
        assertEquals(DisplayState.ON_PRINTER, base.copy(localState = LocalState.ON_PRINTER).display)

        val done = base.copy(localId = "d", localState = LocalState.DONE, createdAt = 5)
        val onPrinter = base.copy(localId = "o", localState = LocalState.ON_PRINTER, createdAt = 2)
        val needs = base.copy(localId = "n", backend = Job.parse(Fixtures.JOB_NEEDS_INPUT), createdAt = 3)
        assertEquals(listOf("n", "o", "d"), sortForList(listOf(done, onPrinter, needs)).map { it.localId })
    }

    @Test
    fun localJobSurvivesJsonRoundTrip() {
        val j = LocalJob(
            localId = "a", backendId = "j_1", name = "A", source = "MakerWorld", createdAt = 1, fileName = "a.3mf",
            backend = Job.parse(Fixtures.JOB_SLICED), localState = LocalState.ON_PRINTER, uploadedFilename = "x.gcode",
            localFilePath = "/data/models/a.3mf", gcodePath = "/data/gcode/a.gcode",
        )
        val text = AppJson.encodeToString(LocalJob.serializer(), j)
        assertEquals(j, AppJson.decodeFromString(LocalJob.serializer(), text))
    }
}
