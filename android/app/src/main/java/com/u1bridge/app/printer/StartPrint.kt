package com.u1bridge.app.printer

import com.u1bridge.app.backend.ToolheadSnapshot
import com.u1bridge.app.data.AppJson
import com.u1bridge.app.data.asIntOrNull
import com.u1bridge.app.data.asObject
import com.u1bridge.app.data.asStringOrNull
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/** Choices from the confirm sheet that override the backend's start_options. */
data class StartToggles(val bedLevel: Boolean, val flowCalibrate: Boolean, val timeLapse: Boolean)

sealed interface StartResponse {
    data class Success(val message: String, val filename: String?) : StartResponse
    data class Failure(val message: String) : StartResponse
}

/** Builds and reads the `server.files.start_local_print` JSON-RPC call (docs/API.md §2). */
object StartPrint {
    const val METHOD = "server.files.start_local_print"

    private fun identityMapTable() = JsonArray((0 until Moonraker.TOOLHEADS).map {
        JsonArray(listOf(JsonPrimitive(it), JsonPrimitive(it)))
    })

    /** The backend's start_options, unchanged except for the three toggles (as 0/1). */
    fun options(startOptions: JsonObject?, toggles: StartToggles): JsonObject {
        val base = startOptions ?: JsonObject(mapOf("map_table" to identityMapTable()))
        return JsonObject(
            base + mapOf(
                "bed_level" to JsonPrimitive(if (toggles.bedLevel) 1 else 0),
                "flow_calibrate" to JsonPrimitive(if (toggles.flowCalibrate) 1 else 0),
                "time_lapse_camera" to JsonPrimitive(if (toggles.timeLapse) 1 else 0),
            )
        )
    }

    fun buildRequest(path: String, startOptions: JsonObject?, toggles: StartToggles, id: Int = 1): String {
        val req = buildJsonObject {
            put("jsonrpc", "2.0")
            put("method", METHOD)
            put("params", buildJsonObject {
                put("path", path)
                put("options", options(startOptions, toggles))
            })
            put("id", id)
        }
        return AppJson.encodeToString(JsonObject.serializer(), req)
    }

    /** Default toggles from start_options (missing → bed levelling per [bedLevelDefault], others off). */
    fun defaultToggles(startOptions: JsonObject?, bedLevelDefault: Boolean): StartToggles {
        fun flag(key: String, default: Boolean) = startOptions?.get(key).asIntOrNull()?.let { it != 0 } ?: default
        return StartToggles(
            bedLevel = bedLevelDefault,
            flowCalibrate = flag("flow_calibrate", false),
            timeLapse = flag("time_lapse_camera", false),
        )
    }

    /**
     * Reads one websocket message. Returns null when it isn't the reply to [id]
     * (Moonraker also pushes notifications on the same socket).
     */
    fun parseResponse(text: String, id: Int = 1): StartResponse? {
        val root = runCatching { AppJson.parseToJsonElement(text).asObject() }.getOrNull() ?: return null
        if (root["id"].asIntOrNull() != id) return null
        root["error"].asObject()?.let { err ->
            return StartResponse.Failure(err["message"].asStringOrNull() ?: "The printer refused to start.")
        }
        val result = root["result"].asObject() ?: return StartResponse.Failure("The printer sent an empty reply.")
        val state = result["state"].asStringOrNull()
        val message = result["message"].asStringOrNull()
        return if (state == "success") {
            StartResponse.Success(message ?: "Print started", result["filename"].asStringOrNull())
        } else {
            StartResponse.Failure(message ?: "The printer refused to start.")
        }
    }
}

/** A used toolhead whose spool is no longer what the plan was made for. */
data class SpoolChange(
    val toolhead: Int,
    val expectedType: String,
    val expectedColour: String,
    val actualType: String?,
    val actualColour: String?,
    val empty: Boolean,
) {
    fun describe(): String = when {
        empty -> "T$toolhead is now empty (was $expectedType $expectedColour)"
        else -> "T$toolhead: planned $expectedType $expectedColour, now $actualType $actualColour"
    }
}

object SnapshotCompare {
    private fun normColour(c: String?): String = c.orEmpty().trim().removePrefix("#").take(6).uppercase()
    private fun normType(t: String?): String = t.orEmpty().trim().uppercase()

    /**
     * Compares the plan's toolhead snapshot with what's loaded now. Only toolheads the print uses
     * are checked ([toolheadsUsed]; empty = every toolhead in the snapshot).
     */
    fun compare(
        snapshot: List<ToolheadSnapshot>,
        current: List<Spool>,
        toolheadsUsed: List<Int> = emptyList(),
    ): List<SpoolChange> = snapshot
        .filter { toolheadsUsed.isEmpty() || it.toolhead in toolheadsUsed }
        .mapNotNull { snap ->
            val now = current.firstOrNull { it.toolhead == snap.toolhead }
            val expectedColour = "#" + normColour(snap.colour)
            when {
                now == null || !now.exists -> SpoolChange(snap.toolhead, snap.type, expectedColour, null, null, empty = true)
                normType(now.type) != normType(snap.type) || normColour(now.colour) != normColour(snap.colour) ->
                    SpoolChange(snap.toolhead, snap.type, expectedColour, now.type, "#" + normColour(now.colour), empty = false)
                else -> null
            }
        }
}
