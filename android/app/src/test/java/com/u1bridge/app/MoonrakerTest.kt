package com.u1bridge.app

import com.u1bridge.app.data.AppJson
import com.u1bridge.app.printer.Moonraker
import com.u1bridge.app.printer.MoonrakerFormatException
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class MoonrakerTest {
    @Test
    fun parsesSpoolsFromQueryResponse() {
        val r = Moonraker.parseSpools(Fixtures.SPOOLS_RESPONSE)
        assertEquals(4, r.spools.size)
        val t1 = r.spools[1]
        assertEquals(1, t1.toolhead)
        assertEquals("Snapmaker", t1.vendor)
        assertEquals("PLA", t1.type)
        assertEquals("Matte", t1.subType)
        assertEquals("#C3322A", t1.colour)
        assertTrue(t1.exists)
        assertEquals(0.4, t1.nozzleDiameter!!, 1e-9)
        assertEquals("standard", t1.nozzleVolumeType)
        assertEquals("Generic PLA", r.spools[3].description) // "NONE" sub type is dropped
        assertEquals("#2E5F35", r.spools[3].colour)
    }

    @Test
    fun buildsBackendPrinterStateExactlyAsApiSection11() {
        val state = Moonraker.parseSpools(Fixtures.SPOOLS_RESPONSE).printerState
        val expected = AppJson.parseToJsonElement(
            """
            {
              "print_task_config": {
                "filament_vendor":    ["Snapmaker", "Snapmaker", "Snapmaker", "Generic"],
                "filament_type":      ["PLA", "PLA", "PLA", "PLA"],
                "filament_sub_type":  ["Basic", "Matte", "Basic", "NONE"],
                "filament_color_rgba":["F2F2EEFF", "C3322AFF", "1C1C1CFF", "2E5F35FF"],
                "filament_exist":     [true, true, true, true]
              },
              "extruders": [
                {"nozzle_diameter": 0.4, "nozzle_volume_type": "standard"},
                {"nozzle_diameter": 0.4, "nozzle_volume_type": "standard"},
                {"nozzle_diameter": 0.4, "nozzle_volume_type": "standard"},
                {"nozzle_diameter": 0.4, "nozzle_volume_type": "standard"}
              ]
            }
            """
        )
        assertEquals(expected, state)
        assertEquals(listOf("print_task_config", "extruders"), state.keys.toList())
    }

    @Test
    fun printerStateKeepsExtraFieldsAndFillsMissingExtruders() {
        val resp = """{"result":{"status":{
            "print_task_config":{"filament_type":["PLA"],"filament_official":[true],"filament_exist":[1,0,"true",false]},
            "extruder":{"nozzle_diameter":0.4,"nozzle_volume_type":"standard"}}}}"""
        val r = Moonraker.parseSpools(resp)
        val ptc = r.printerState["print_task_config"]!!.jsonObject
        assertTrue(ptc.containsKey("filament_official"))
        val extruders = r.printerState["extruders"] as JsonArray
        assertEquals(4, extruders.size)
        assertEquals(JsonObject(emptyMap()), extruders[3])
        assertEquals(listOf(true, false, true, false), r.spools.map { it.exists })
        assertEquals("#808080", r.spools[2].colour)
    }

    @Test(expected = MoonrakerFormatException::class)
    fun rejectsResponseWithoutPrintTaskConfig() {
        Moonraker.parseSpools("""{"result":{"status":{"extruder":{}}}}""")
    }

    @Test
    fun colourFromRgba() {
        assertEquals("#F2F2EE", Moonraker.colourFromRgba("F2F2EEFF"))
        assertEquals("#C3322A", Moonraker.colourFromRgba("c3322aff"))
        assertEquals("#C3322A", Moonraker.colourFromRgba("#c3322a"))
        assertEquals("#808080", Moonraker.colourFromRgba("zz"))
        assertEquals("#808080", Moonraker.colourFromRgba(null))
    }

    @Test
    fun parsesPrintStatus() {
        val st = Moonraker.parseStatus(Fixtures.STATUS_PRINTING)
        assertEquals("printing", st.state)
        assertEquals("Snoopy_with_Christmas_Gift_j7f3a2c.gcode", st.filename)
        assertEquals(42, st.currentLayer)
        assertEquals(400, st.totalLayer)
        assertEquals(42, st.percent)
        assertTrue(st.isBusy)
        assertNull(st.message)
    }

    @Test
    fun parsesIdleStatusWithMissingFields() {
        val st = Moonraker.parseStatus("""{"result":{"status":{"print_stats":{"state":"standby","filename":""},"virtual_sdcard":{"progress":0.0}}}}""")
        assertEquals("standby", st.state)
        assertNull(st.filename)
        assertNull(st.currentLayer)
        assertFalse(st.isBusy)
        assertTrue(Moonraker.parseStatus("""{"result":{"status":{"print_stats":{"state":"paused"}}}}""").isBusy)
    }

    @Test
    fun parsesServerInfoAndUpload() {
        assertTrue(Moonraker.parseServerInfo("""{"result":{"klippy_connected":true,"klippy_state":"ready"}}""").ready)
        assertFalse(Moonraker.parseServerInfo("""{"result":{"klippy_state":"startup"}}""").ready)
        assertEquals("x.gcode", Moonraker.parseUploadPath("""{"result":{"item":{"path":"x.gcode","root":"gcodes"},"print_started":false}}""", "fallback.gcode"))
        assertEquals("y.gcode", Moonraker.parseUploadPath("""{"item":{"path":"y.gcode"}}""", "fallback.gcode"))
        assertEquals("fallback.gcode", Moonraker.parseUploadPath("not json", "fallback.gcode"))
    }

    @Test
    fun spoolsQueryMatchesApiDoc() {
        assertEquals(
            "print_task_config=filament_vendor,filament_type,filament_sub_type,filament_color_rgba,filament_exist" +
                "&extruder=nozzle_diameter,nozzle_volume_type&extruder1=nozzle_diameter,nozzle_volume_type" +
                "&extruder2=nozzle_diameter,nozzle_volume_type&extruder3=nozzle_diameter,nozzle_volume_type",
            Moonraker.SPOOLS_QUERY,
        )
        assertEquals("print_stats&virtual_sdcard&display_status", Moonraker.STATUS_QUERY)
    }
}
