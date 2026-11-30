package com.u1bridge.app

import com.u1bridge.app.backend.Answers
import com.u1bridge.app.backend.Job
import com.u1bridge.app.backend.JobOptions
import com.u1bridge.app.backend.Question
import com.u1bridge.app.data.AppJson
import com.u1bridge.app.jobs.ExtraJob
import com.u1bridge.app.jobs.ListEntry
import com.u1bridge.app.jobs.LocalJob
import com.u1bridge.app.jobs.LocalState
import com.u1bridge.app.jobs.PlateChoice
import com.u1bridge.app.jobs.PlateChoices
import com.u1bridge.app.jobs.groupForList
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class MultiPlateTest {
    /** The choose_plates example from docs/API.md §1.3. */
    private val choosePlatesQuestion = """
    {"id": "q_plates", "kind": "choose_plates",
     "message": "This project has 3 plates. Print one, all of them one after another, or combine them.",
     "plates": [
       {"plate": 1, "objects": ["Skadis"], "instances": 1, "filaments": [1], "colours": ["#CCCCCC"], "size_mm": [80, 80, 120]},
       {"plate": 2, "objects": ["Inner Box", "Bottom Plate", "Thread Cap"], "instances": 3, "filaments": [2], "colours": ["#FD8008"], "size_mm": [152, 117, 100]},
       {"plate": 3, "objects": ["Base", "Rollor Plate", "Assembly"], "instances": 3, "filaments": [1], "colours": ["#CCCCCC"], "size_mm": [135, 71, 28]}],
     "combine": {"possible": true, "reason": null},
     "groups": [[1, 3], [2]],
     "estimates": {"state": "ready",
       "plates": {"1": {"estimate_s": 10758, "estimate_text": "2h 59m", "filament_g": 97.1},
                  "2": {"estimate_s": 10064, "estimate_text": "2h 47m", "filament_g": 117.0},
                  "3": {"estimate_s": 2742, "estimate_text": "45m", "filament_g": 24.5}},
       "combined": {"estimate_s": 32605, "estimate_text": "9h 03m", "filament_g": 280.9, "tool_changes": 501}}}
    """.trimIndent()

    private fun job(question: String) = Job.parse(
        """{"id":"j_multi","name":"Mini Rotatable Skadis Organizer","state":"needs_input",
            "analysis":{"plates":3,"plate_list":[{"plate":1,"objects":["Skadis"],"instances":1,"filaments":[1],"colours":["#CCCCCC"],"size_mm":[80,80,120]}]},
            "plan":{"plates":[1],"combine":false},
            "questions":[$question],"error":{"code":"parts_missing","message":"2 parts would be left out."}}"""
    )

    private val q: Question get() = job(choosePlatesQuestion).questions.single()
    private fun colour(hex: String) = if (hex == "#FD8008") "Orange" else "Grey"

    @Test
    fun parsesChoosePlatesExample() {
        val j = job(choosePlatesQuestion)
        assertEquals(1, j.analysis!!.plateList.size)
        assertEquals(listOf(1), j.plan!!.plates)
        assertEquals(false, j.plan.combine)
        assertEquals("parts_missing", j.error!!.code)
        val q = j.questions.single()
        assertEquals(Question.CHOOSE_PLATES, q.kind)
        assertEquals(listOf(1, 2, 3), q.plates.map { it.plate })
        assertEquals(listOf("Inner Box", "Bottom Plate", "Thread Cap"), q.plates[1].objects)
        assertEquals(3, q.plates[1].instances)
        assertEquals(listOf("#FD8008"), q.plates[1].colours)
        assertEquals(listOf(152.0, 117.0, 100.0), q.plates[1].sizeMm)
        assertTrue(q.combine!!.possible)
        assertNull(q.combine.reason)
        assertEquals(listOf(listOf(1, 3), listOf(2)), q.groups)
        val e = q.estimates!!
        assertTrue(e.ready)
        assertEquals(10064L, e.plates["2"]!!.estimateS)
        assertEquals("45m", e.plates["3"]!!.estimateText)
        assertEquals(501, e.combined!!.toolChanges)
        assertEquals(280.9, e.combined.filamentG!!, 1e-9)
    }

    @Test
    fun parsesPendingEstimatesWithoutCombinedOrGroups() {
        val pending = """{"id":"q_plates","kind":"choose_plates","plates":[{"plate":1},{"plate":2}],
            "combine":{"possible":false,"reason":"Together they use 6 colours; the U1 has 4."},
            "estimates":{"state":"pending"}}"""
        val q = job(pending).questions.single()
        assertEquals("pending", q.estimates!!.state)
        assertFalse(q.estimates.ready)
        assertNull(q.estimates.combined)
        assertTrue(q.estimates.plates.isEmpty())
        assertNull(q.groups)
        assertFalse(q.combine!!.possible)
        assertEquals("Together they use 6 colours; the U1 has 4.", q.combine.reason)
        assertEquals("2 prints · working out times…", PlateChoices.queueSummary(q))
        assertEquals("1 print · working out times…", PlateChoices.combineSummary(q))
        assertNull(PlateChoices.plateEstimate(q, 1))
        // Estimates failed: summaries simply leave the times out.
        val failed = q.copy(estimates = q.estimates.copy(state = "failed"))
        assertEquals("2 prints", PlateChoices.queueSummary(failed))
    }

    @Test
    fun summedEstimatesForQueueGroupAndCombine() {
        val sum = PlateChoices.sum(q.estimates, listOf(1, 2, 3))!!
        assertEquals(23564L, sum.seconds)
        assertEquals(238.6, sum.grams, 1e-9)
        assertEquals("6h 33m", PlateChoices.formatDuration(sum.seconds))
        assertEquals("3 prints · 6h 33m · 239 g", PlateChoices.queueSummary(q))
        assertEquals("1 print · 9h 03m · 281 g · 501 colour changes", PlateChoices.combineSummary(q))
        assertEquals(
            "2 prints: plates 1 + 3 (grey), then plate 2 (orange) · 6h 33m · 239 g",
            PlateChoices.groupSummary(q, ::colour),
        )
        assertEquals(13500L, PlateChoices.sum(q.estimates, listOf(1, 3))!!.seconds)
        assertNull(PlateChoices.sum(q.estimates, listOf(1, 4)))
        assertEquals("2h 59m · 97 g", PlateChoices.plateEstimate(q, 1))
        assertEquals("45m", PlateChoices.formatDuration(2700))
    }

    @Test
    fun choicesBecomeAnswersAndExtraJobsAsApiDescribes() {
        val one = PlateChoices.plan(PlateChoice.One(2), q)
        assertEquals(Answers(plates = listOf(2)), one.answer)
        assertTrue(one.extras.isEmpty())

        val queue = PlateChoices.plan(PlateChoice.Queue, q)
        assertEquals(Answers(plates = listOf(1)), queue.answer)
        assertEquals(listOf(ExtraJob(listOf(2), null), ExtraJob(listOf(3), null)), queue.extras)

        val combine = PlateChoices.plan(PlateChoice.Combine, q)
        assertEquals(Answers(plates = listOf(1, 2, 3), combine = true), combine.answer)
        assertTrue(combine.extras.isEmpty())

        val group = PlateChoices.plan(PlateChoice.Group, q)
        assertEquals(Answers(plates = listOf(1, 3), combine = true), group.answer)
        assertEquals(listOf(1, 3), group.thisPlates)
        assertEquals(listOf(ExtraJob(listOf(2), null)), group.extras)

        val grouped = q.copy(groups = listOf(listOf(2), listOf(1, 3)))
        val g2 = PlateChoices.plan(PlateChoice.Group, grouped)
        assertEquals(Answers(plates = listOf(2)), g2.answer)
        assertEquals(listOf(ExtraJob(listOf(1, 3), true)), g2.extras)

        assertEquals(PlateChoice.One(3), PlateChoice.fromKey(PlateChoice.One(3).key))
        assertEquals(PlateChoice.Group, PlateChoice.fromKey("group"))
    }

    @Test
    fun answersAndOptionsLeaveOutNullFields() {
        assertEquals("""{"plates":[2]}""", Answers(plates = listOf(2)).toJson())
        assertEquals("""{"plates":[1,3],"combine":true}""", Answers(plates = listOf(1, 3), combine = true).toJson())
        assertEquals("""{"keep_creator_settings":true}""", JobOptions(true).toJson())
        assertEquals("""{"keep_creator_settings":true,"plates":[2]}""", JobOptions(true, plates = listOf(2)).toJson())
        assertEquals(
            AppJson.parseToJsonElement("""{"keep_creator_settings":false,"plates":[1,3],"combine":true}"""),
            AppJson.parseToJsonElement(JobOptions(false, listOf(1, 3), true).toJson()),
        )
    }

    @Test
    fun siblingNaming() {
        val base = "Mini Rotatable Skadis Organizer"
        assertEquals("Mini Rotatable Skadis Organizer · plate 2", PlateChoices.siblingName(base, listOf(2)))
        assertEquals("Mini Rotatable Skadis Organizer · plates 1+3", PlateChoices.siblingName(base, listOf(1, 3)))
        assertEquals(base, PlateChoices.siblingName(base, emptyList()))
        assertEquals("plates 1 + 3", PlateChoices.plateLabel(listOf(1, 3)))
        assertEquals("Plates 1 + 3", PlateChoices.rowTitle(sib("g13", listOf(1, 3), LocalState.DONE)))
        assertEquals("Plate 2", PlateChoices.rowTitle(sib("g2", listOf(2), LocalState.DONE)))
        assertEquals("Skadis", PlateChoices.rowTitle(sib("g0", listOf(1), LocalState.DONE).copy(plates = null, name = "Skadis")))
    }

    private fun sib(id: String, plates: List<Int>, state: LocalState, backendState: String? = null) = LocalJob(
        localId = id, name = PlateChoices.siblingName("Skadis", plates), baseName = "Skadis", groupId = "g",
        plates = plates, source = "MakerWorld", createdAt = plates.first().toLong(), fileName = "s.3mf",
        localState = state, backend = backendState?.let { Job(state = it) },
    )

    @Test
    fun finishedNotificationMentionsTheNextPlate() {
        val p1 = sib("a", listOf(1), LocalState.DONE)
        val p2 = sib("b", listOf(2), LocalState.DONE)
        val p3 = sib("c", listOf(3), LocalState.NONE, "sliced")
        val all = listOf(p3, p1, p2)
        assertEquals("Plate 2 of 3 done · next: plate 3 is ready to send", PlateChoices.finishedText(p2, all))
        val lone = p1.copy(groupId = null)
        assertNull(PlateChoices.finishedText(lone, listOf(lone)))
        val g1 = sib("x", listOf(1, 3), LocalState.DONE)
        val g2 = sib("y", listOf(2), LocalState.ON_PRINTER)
        assertEquals("Plates 1+3 done (1 of 2) · next: plate 2 is on the printer, waiting for you", PlateChoices.finishedText(g1, listOf(g1, g2)))
        val done2 = g2.copy(localState = LocalState.DONE)
        assertEquals("Plate 2 done (2 of 2) · all plates printed", PlateChoices.finishedText(done2, listOf(g1.copy(localState = LocalState.DONE), done2)))
    }

    @Test
    fun jobsListKeepsSiblingsTogetherInPlateOrder() {
        val other = LocalJob(localId = "o", name = "Snoopy", source = "MakerWorld", createdAt = 100, fileName = "o.3mf", localState = LocalState.DONE)
        val p1 = sib("a", listOf(1), LocalState.DONE)
        val p2 = sib("b", listOf(2), LocalState.ON_PRINTER)
        val p3 = sib("c", listOf(3), LocalState.NONE, "slicing")
        val entries = groupForList(listOf(p3, other, p1, p2))
        assertEquals(ListEntry.Header("g", "Skadis", 3), entries[0])
        assertEquals(listOf("a", "b", "c"), entries.drop(1).take(3).map { (it as ListEntry.Row).job.localId })
        assertEquals("o", (entries[4] as ListEntry.Row).job.localId)
        assertFalse((entries[4] as ListEntry.Row).inGroup)
    }
}
