package com.u1bridge.app.local

import com.u1bridge.app.local.engine.NativeSlicerEngine
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class EngineProgressTest {
    @get:Rule val tmp = TemporaryFolder()

    @Test fun readsProgressLinesAcrossPlates() {
        val log = tmp.newFile("engine.log")
        val seen = mutableListOf<Pair<Int, String>>()
        val r = NativeSlicerEngine.ProgressReader(log) { p, t -> seen += p to t }
        log.appendText("[trace] noise\nU1PLATE 1 2\nU1PROGRESS 50 Generating supports\nU1PROG")
        r.poll()
        log.appendText("RESS 80 Generating G-code\nU1PLATE 2 2\nU1PROGRESS 10 Slicing\nU1PROGRESS 5 going back\n")
        r.poll()
        assertEquals(listOf(25 to "Plate 1 of 2: Generating supports", 40 to "Plate 1 of 2: Generating G-code",
            55 to "Plate 2 of 2: Slicing"), seen)
    }

    @Test fun fastRemapMatchesKnownValues() {
        // state 1 -> 3 (one nibble becomes two), state 2 unchanged, split nodes kept
        assertEquals(Paint.remap("8", mapOf(2 to 4)).let { Paint.states(it) }, setOf(4))
        assertEquals(setOf(3), Paint.states(Paint.remap("4", mapOf(1 to 3))))
        assertEquals("0C", Paint.remap("0C", emptyMap()))
    }
}
