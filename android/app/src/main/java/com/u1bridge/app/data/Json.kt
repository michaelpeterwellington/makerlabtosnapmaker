package com.u1bridge.app.data

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.intOrNull

/** One JSON configuration for the whole app: lenient on input, no nulls on output. */
val AppJson: Json = Json {
    ignoreUnknownKeys = true
    explicitNulls = false
    encodeDefaults = true
    isLenient = true
    coerceInputValues = true
}

internal fun JsonElement?.asObject(): JsonObject? = this as? JsonObject
internal fun JsonElement?.asArray(): JsonArray? = this as? JsonArray

internal fun JsonElement?.asStringOrNull(): String? {
    val p = this as? JsonPrimitive ?: return null
    if (p is JsonNull) return null
    return p.content
}

internal fun JsonElement?.asDoubleOrNull(): Double? {
    val p = this as? JsonPrimitive ?: return null
    if (p is JsonNull) return null
    return p.doubleOrNull
}

internal fun JsonElement?.asIntOrNull(): Int? {
    val p = this as? JsonPrimitive ?: return null
    if (p is JsonNull) return null
    return p.intOrNull ?: p.doubleOrNull?.toInt()
}

/** Moonraker sometimes reports booleans as true/false, sometimes as 0/1 or "true". */
internal fun JsonElement?.asLooseBoolean(): Boolean? {
    val p = this as? JsonPrimitive ?: return null
    if (p is JsonNull) return null
    p.booleanOrNull?.let { return it }
    p.intOrNull?.let { return it != 0 }
    return when (p.content.lowercase()) {
        "true", "yes" -> true
        "false", "no" -> false
        else -> null
    }
}
