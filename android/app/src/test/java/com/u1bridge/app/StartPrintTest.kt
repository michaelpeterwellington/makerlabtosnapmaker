package com.u1bridge.app

import com.u1bridge.app.backend.Job
import com.u1bridge.app.data.AppJson
import com.u1bridge.app.printer.StartPrint
import com.u1bridge.app.printer.StartResponse
import com.u1bridge.app.printer.StartToggles
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class StartPrintTest {
    private val startOptions = Job.parse(Fixtures.JOB_SLICED).result!!.startOptions

    @Test
    fun buildsRequestExactlyAsApiDoc() {
        val req = StartPrint.buildRequest("x.gcode", startOptions, StartToggles(bedLevel = true, flowCalibrate = false, timeLapse = false))
        val expected = """{"jsonrpc":"2.0","method":"server.files.start_local_print","params":{"path":"x.gcode","options":{"map_table":[[0,0],[1,1],[2,2],[3,3]],"bed_level":1,"flow_calibrate":0,"time_lapse_camera":0}},"id":1}"""
        assertEquals(AppJson.parseToJsonElement(expected), AppJson.parseToJsonElement(req))
    }

    @Test
    fun togglesOverrideBackendOptionsAsZeroOrOne() {
        val req = StartPrint.buildRequest("y.gcode", startOptions, StartToggles(bedLevel = false, flowCalibrate = true, timeLapse = true), id = 7)
        val expected = """{"jsonrpc":"2.0","method":"server.files.start_local_print","params":{"path":"y.gcode","options":{"map_table":[[0,0],[1,1],[2,2],[3,3]],"bed_level":0,"flow_calibrate":1,"time_lapse_camera":1}},"id":7}"""
        assertEquals(AppJson.parseToJsonElement(expected), AppJson.parseToJsonElement(req))
    }

    @Test
    fun keepsUnknownStartOptionsAndDefaultsMapTable() {
        val custom = AppJson.parseToJsonElement("""{"map_table":[[0,2]],"bed_level":1,"extra":"keep"}""") as kotlinx.serialization.json.JsonObject
        val opts = StartPrint.options(custom, StartToggles(true, false, false))
        assertEquals("\"keep\"", opts["extra"].toString())
        assertEquals("[[0,2]]", opts["map_table"].toString())
        val fallback = StartPrint.options(null, StartToggles(true, false, false))
        assertEquals("[[0,0],[1,1],[2,2],[3,3]]", fallback["map_table"].toString())
    }

    @Test
    fun defaultTogglesComeFromStartOptionsAndSettings() {
        assertEquals(StartToggles(true, false, false), StartPrint.defaultToggles(startOptions, bedLevelDefault = true))
        assertEquals(StartToggles(false, false, false), StartPrint.defaultToggles(startOptions, bedLevelDefault = false))
        val withFlow = AppJson.parseToJsonElement("""{"flow_calibrate":1,"time_lapse_camera":1}""") as kotlinx.serialization.json.JsonObject
        assertEquals(StartToggles(true, true, true), StartPrint.defaultToggles(withFlow, true))
    }

    @Test
    fun parsesResponses() {
        val ok = StartPrint.parseResponse("""{"jsonrpc":"2.0","result":{"state":"success","message":"Print started","filename":"x.gcode"},"id":1}""")
        assertEquals(StartResponse.Success("Print started", "x.gcode"), ok)
        val refused = StartPrint.parseResponse("""{"jsonrpc":"2.0","result":{"state":"error","message":"Printer busy"},"id":1}""")
        assertEquals(StartResponse.Failure("Printer busy"), refused)
        val rpcError = StartPrint.parseResponse("""{"jsonrpc":"2.0","error":{"code":-32601,"message":"Method not found"},"id":1}""")
        assertEquals(StartResponse.Failure("Method not found"), rpcError)
        // Notifications and replies to other ids are not ours.
        assertNull(StartPrint.parseResponse("""{"jsonrpc":"2.0","method":"notify_status_update","params":[{}]}"""))
        assertNull(StartPrint.parseResponse("""{"jsonrpc":"2.0","result":{"state":"success"},"id":2}"""))
        assertNull(StartPrint.parseResponse("garbage"))
        assertTrue(StartPrint.parseResponse("""{"result":{"state":"success"},"id":1}""") is StartResponse.Success)
        assertFalse(StartPrint.parseResponse("""{"result":{},"id":1}""") is StartResponse.Success)
    }
}
