package com.u1bridge.app.local

import com.u1bridge.app.backend.Answers
import com.u1bridge.app.backend.Job
import com.u1bridge.app.backend.JobOptions
import com.u1bridge.app.local.LocalFixtures.DEFAULT_HEADS
import com.u1bridge.app.local.LocalFixtures.printerState
import com.u1bridge.app.local.LocalFixtures.waitFor
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

/**
 * Optional: the real MakerWorld models (not in the repo). Set U1_TEST_MODELS (env) or -Du1.models to
 * the directory with cap/snoopy/village/matricula/skadis .3mf; skipped otherwise. Expected values were
 * printed by backend/app/threemf.py on the same files.
 */
class RealModelsTest {
    @get:Rule val tmp = TemporaryFolder()

    private val dir: File? = (System.getenv("U1_TEST_MODELS") ?: System.getProperty("u1.models"))?.let(::File)?.takeIf { it.isDirectory }

    private data class Expect(val name: String, val plates: Int, val used: List<Int>, val size: List<Double>, val source: String,
                              val lh: Double, val centre: Pair<Double, Double>, val creatorCount: Int, val details: List<Triple<Int, Int, List<Int>>> = emptyList())

    private val expected = mapOf(
        "cap" to Expect("Wall Mount Hat Holder", 1, listOf(3), listOf(156.966, 164.224, 64.5), "Bambu Lab P1S", 0.2, 128.0 to 128.0, 50),
        "snoopy" to Expect("Snoopy &amp; Woodstock Christmas Ornaments", 1, listOf(1, 2, 3, 4), listOf(33.907, 55.187, 80.0), "Bambu Lab P1S", 0.2, 128.0 to 128.0, 52),
        "village" to Expect("Ribbon Christmas Village – Snowy Bauble Scene", 1, listOf(1, 2), listOf(97.579, 73.84, 120.0), "Bambu Lab H3C", 0.16, 165.0 to 160.0, 52),
        "matricula" to Expect("matricula", 1, listOf(1, 2, 3, 4), listOf(305.0, 152.0, 2.8), "Bambu Lab A1", 0.2, 128.0 to 128.0, 54),
        "skadis" to Expect("Mini Rotatable Skadis Organizer", 3, listOf(1), listOf(450.5, 400.751, 120.0), "Bambu Lab P2S", 0.2, 128.0 to 128.0, 52,
            listOf(Triple(1, 1, listOf(1)), Triple(2, 3, listOf(2)), Triple(3, 3, listOf(1)))),
    )

    @Test fun analysisMatchesPython() {
        assumeTrue("U1_TEST_MODELS not set", dir != null)
        for ((n, e) in expected) {
            val f = File(dir, "$n.3mf")
            if (!f.exists()) continue
            val a = ThreeMfProject.analyse(f, n)
            assertEquals(n, e.name, a.name)
            assertEquals(n, e.plates, a.plates)
            assertEquals(n, e.used, a.filamentsUsed)
            for (i in 0 until 3) assertEquals("$n size $i", e.size[i], a.sizeMm[i], 0.001)
            assertEquals(n, e.source, a.sourcePrinter)
            assertEquals(n, e.lh, a.creatorLayerHeight!!, 1e-9)
            assertEquals(n, e.centre, a.printableAreaCentre)
            assertEquals(n, e.creatorCount, a.creatorSettings.size)
            assertEquals(n, e.details, a.plateDetails.map { Triple(it.plate, it.instances, it.filaments) })
        }
    }

    /** The whole local pipeline with the fake engine on every real model. */
    @Test fun pipelineOnRealModels() = runBlocking {
        assumeTrue("U1_TEST_MODELS not set", dir != null)
        val store = LocalFixtures.store(tmp.newFolder())
        val svc = LocalSliceService(store)
        try {
            for (n in expected.keys) {
                val f = File(dir, "$n.3mf")
                if (!f.exists()) continue
                val opts = JobOptions(true, plates = if (n == "skadis") listOf(1, 3) else null, combine = if (n == "skadis") true else null)
                var j = svc.createJob(f, "$n.3mf", printerState(DEFAULT_HEADS), opts)
                for (round in 0 until 3) {
                    j = store.waitFor(j.id, Job.NEEDS_INPUT, Job.SLICED, Job.FAILED, Job.REJECTED, timeoutMs = 120_000)
                    if (j.state != Job.NEEDS_INPUT) break
                    // accept everything the planner asks about (merges for >4 colours aren't needed here)
                    j = svc.answer(j.id, Answers(accept = j.plan?.assignments?.map { it.filament }, scale = true))
                }
                assertEquals("$n: ${j.error} ${j.questions.map { it.message }}", Job.SLICED, j.state)
                val thumb = ImageIoPngCodec.decode(svc.thumbnail(j.id)!!)!!
                assertEquals(300, thumb.width)
            }
        } finally {
            store.close()
        }
    }
}
