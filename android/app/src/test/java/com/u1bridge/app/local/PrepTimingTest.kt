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
}
