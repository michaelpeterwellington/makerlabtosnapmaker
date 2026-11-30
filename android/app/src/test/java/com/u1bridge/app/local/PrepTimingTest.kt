package com.u1bridge.app.local

import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.File

/** Manual timing check: U1_PREP_FILE=/path/selected.3mf ./gradlew testDebugUnitTest --tests '*PrepTimingTest*' */
class PrepTimingTest {
    @Test fun timePreprocess() {
        val path = System.getenv("U1_PREP_FILE") ?: System.getProperty("u1.prep")
        assumeTrue(path != null && File(path).exists())
        val src = File(path!!)
        val dst = File.createTempFile("prep", ".3mf")
        val t0 = System.nanoTime()
        var lastPct = -1
        Preprocess.preprocess(src, dst, mapOf(1 to 3, 2 to 2, 3 to 0, 4 to 1), listOf("#F2F2EE", "#C3322A", "#1C1C1C", "#2E5F35"),
            listOf("A", "B", "C", "D")) { f -> val p = (f * 100).toInt(); if (p != lastPct) { lastPct = p; println("progress $p% at ${(System.nanoTime() - t0) / 1_000_000} ms") } }
        println("PREP TOTAL ${(System.nanoTime() - t0) / 1_000_000} ms, out ${dst.length() / 1_000_000} MB")
        dst.delete()
    }

    @Test fun timeAnalyse() {
        val path = System.getenv("U1_ANALYSE_FILE") ?: return
        val src = File(path)
        for (k in 1..2) {
            val t0 = System.nanoTime()
            val a = ThreeMfProject.analyse(src, "x")
            println("ANALYSE run $k: ${(System.nanoTime() - t0) / 1_000_000} ms, plates=${a.plates}")
        }
    }

    /** The single-pass analysis must give exactly what the old per-plate re-reads gave. U1_PARITY_FILES=a.3mf:b.3mf */
    @Test fun singlePassMatchesSlowPath() {
        val files = (System.getenv("U1_PARITY_FILES") ?: return).split(':').map(::File).filter { it.exists() }
        for (f in files) {
            val a = ThreeMfProject.analyse(f, "x")
            Zip(f).use { z ->
                val xml = z.text("3D/3dmodel.model")
                val fp = ThreeMfProject.footprint(z, xml)
                org.junit.Assert.assertEquals(f.name, listOf(fp[1] - fp[0], fp[3] - fp[2], fp[5] - fp[4]), a.sizeMm)
                for (d in a.plateDetails) {
                    val p = ThreeMfProject.footprint(z, xml, d.objects.toSet())
                    if (a.plates > 1) org.junit.Assert.assertEquals("${f.name} plate ${d.plate}", listOf(p[1] - p[0], p[3] - p[2], p[5] - p[4]), d.sizeMm)
                }
                var n = 0
                for (name in z.names) if (name.startsWith("3D/") && name.endsWith(".model")) {
                    val data = z.read(name)
                    XmlBytes.paintMatches(data) { m ->
                        val fast = HashSet<Int>(); Paint.addStates(data, m.start, m.end, fast)
                        org.junit.Assert.assertEquals(Paint.states(String(data, m.start, m.end - m.start, Charsets.ISO_8859_1)), fast); n++
                    }
                    val v = XmlBytes.vertices(data)
                    // exact parser check against String.toDouble on every coordinate
                    val slow = Regex("<vertex x=\"([^\"]+)\" y=\"([^\"]+)\" z=\"([^\"]+)\"").findAll(String(data, Charsets.ISO_8859_1))
                        .flatMap { it.groupValues.drop(1).map(String::toDouble) }.toList().toDoubleArray()
                    org.junit.Assert.assertArrayEquals(name, slow, v, 0.0)
                }
                println("PARITY ${f.name}: ok, ${a.plates} plates, $n paint values checked")
            }
        }
    }
}
