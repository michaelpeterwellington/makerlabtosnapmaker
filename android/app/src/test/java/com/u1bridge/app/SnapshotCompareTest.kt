package com.u1bridge.app

import com.u1bridge.app.backend.ToolheadSnapshot
import com.u1bridge.app.printer.Moonraker
import com.u1bridge.app.printer.SnapshotCompare
import com.u1bridge.app.printer.Spool
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class SnapshotCompareTest {
    private val spools = Moonraker.parseSpools(Fixtures.SPOOLS_RESPONSE).spools
    private val snapshot = listOf(
        ToolheadSnapshot(0, "PLA", "#F2F2EE"),
        ToolheadSnapshot(3, "PLA", "#2E5F35"),
    )

    @Test
    fun unchangedSpoolsGiveNoChanges() {
        assertTrue(SnapshotCompare.compare(snapshot, spools, listOf(0, 3)).isEmpty())
    }

    @Test
    fun colourComparisonIgnoresCaseAndHash() {
        val snap = listOf(ToolheadSnapshot(0, "pla", "f2f2ee"))
        assertTrue(SnapshotCompare.compare(snap, spools).isEmpty())
    }

    @Test
    fun detectsColourChange() {
        val changed = spools.map { if (it.toolhead == 3) it.copy(colour = "#F2802A") else it }
        val c = SnapshotCompare.compare(snapshot, changed, listOf(0, 3))
        assertEquals(1, c.size)
        assertEquals(3, c[0].toolhead)
        assertEquals("#2E5F35", c[0].expectedColour)
        assertEquals("#F2802A", c[0].actualColour)
    }

    @Test
    fun detectsMaterialChangeAndEmptyToolhead() {
        val changed = spools.map {
            when (it.toolhead) {
                0 -> it.copy(type = "PETG")
                3 -> it.copy(exists = false)
                else -> it
            }
        }
        val c = SnapshotCompare.compare(snapshot, changed)
        assertEquals(listOf(0, 3), c.map { it.toolhead })
        assertEquals("PETG", c[0].actualType)
        assertTrue(c[1].empty)
    }

    @Test
    fun unusedToolheadsAreIgnored() {
        val changed = spools.map { if (it.toolhead == 3) it.copy(colour = "#000000") else it }
        assertTrue(SnapshotCompare.compare(snapshot, changed, toolheadsUsed = listOf(0)).isEmpty())
    }

    @Test
    fun missingToolheadCountsAsEmpty() {
        val c = SnapshotCompare.compare(snapshot, listOf(Spool(0, type = "PLA", colour = "#F2F2EE", exists = true)))
        assertEquals(1, c.size)
        assertTrue(c[0].empty)
    }
}
