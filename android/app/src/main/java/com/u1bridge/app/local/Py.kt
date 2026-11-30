package com.u1bridge.app.local

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.doubleOrNull
import java.math.BigDecimal
import java.math.MathContext
import java.math.RoundingMode

/**
 * Python formatting and truthiness, so messages, file contents and numbers match the backend.
 * Python rounds the exact binary value half-to-even, which BigDecimal(double) + HALF_EVEN reproduces.
 */
internal object Py {
    /** `round(x, nd)`. */
    fun round(x: Double, nd: Int): Double =
        if (x.isNaN() || x.isInfinite()) x else BigDecimal(x).setScale(nd, RoundingMode.HALF_EVEN).toDouble()

    /** `round(x)` → int (half to even). */
    fun roundInt(x: Double): Long = BigDecimal(x).setScale(0, RoundingMode.HALF_EVEN).toLong()

    /** `f"{x:.{nd}f}"`. */
    fun f(x: Double, nd: Int): String {
        if (x.isNaN()) return "nan"
        if (x.isInfinite()) return if (x > 0) "inf" else "-inf"
        val s = BigDecimal(x).setScale(nd, RoundingMode.HALF_EVEN).toPlainString()
        // Python keeps the sign of values that round to zero ("-0").
        return if (x < 0 && !s.startsWith("-")) "-$s" else s
    }

    /** `f"{x:.{p}g}"`. */
    fun g(x: Double, p: Int = 6): String {
        if (x.isNaN()) return "nan"
        if (x.isInfinite()) return if (x > 0) "inf" else "-inf"
        if (x == 0.0) return if (1.0 / x < 0) "-0" else "0"
        val bd = BigDecimal(x).round(MathContext(p, RoundingMode.HALF_EVEN))
        val exp = bd.precision() - bd.scale() - 1
        return if (exp < -4 || exp >= p) {
            val digits = bd.unscaledValue().abs().toString().trimEnd('0').ifEmpty { "0" }
            val mant = digits.substring(0, 1) + (if (digits.length > 1) "." + digits.substring(1) else "")
            val sign = if (bd.signum() < 0) "-" else ""
            sign + mant + "e" + (if (exp < 0) "-" else "+") + kotlin.math.abs(exp).toString().padStart(2, '0')
        } else {
            val plain = bd.stripTrailingZeros().toPlainString()
            if (plain.contains('.')) plain.trimEnd('0').trimEnd('.') else plain
        }
    }

    /** `repr(float)` for the values we print (nozzle sizes, sizes in the synthetic tests). */
    fun repr(x: Double): String {
        if (x.isNaN()) return "nan"
        if (x.isInfinite()) return if (x > 0) "inf" else "-inf"
        if (x == Math.rint(x) && kotlin.math.abs(x) < 1e16) return BigDecimal(x).toPlainString().let { if (x == 0.0 && 1.0 / x < 0) "-0.0" else "$it.0" }
        val shortest = BigDecimal(x.toString())     // Java's shortest round-trip digits
        val exp = shortest.precision() - shortest.scale() - 1
        return if (exp < -4 || exp >= 16) {
            val digits = shortest.unscaledValue().abs().toString().trimEnd('0').ifEmpty { "0" }
            val mant = digits.substring(0, 1) + (if (digits.length > 1) "." + digits.substring(1) else "")
            (if (x < 0) "-" else "") + mant + "e" + (if (exp < 0) "-" else "+") + kotlin.math.abs(exp).toString().padStart(2, '0')
        } else shortest.toPlainString()
    }

    /** `str(list_of_ints)`: "[1, 3]". */
    fun list(xs: Collection<Int>): String = xs.joinToString(", ", "[", "]")

    /** Python truthiness of a JSON value. */
    fun truthy(e: JsonElement?): Boolean = when (e) {
        null, JsonNull -> false
        is JsonPrimitive -> when {
            e.isString -> e.content.isNotEmpty()
            e.booleanOrNull != null -> e.booleanOrNull!!
            else -> (e.doubleOrNull ?: 0.0) != 0.0
        }
        is JsonArray -> e.isNotEmpty()
        is JsonObject -> e.isNotEmpty()
    }

    /** `str(v)` of a JSON scalar the way Python prints the parsed value. */
    fun str(e: JsonElement?): String = when (e) {
        null, JsonNull -> "None"
        is JsonPrimitive -> when {
            e.isString -> e.content
            e.booleanOrNull != null -> if (e.booleanOrNull!!) "True" else "False"
            e.content.any { it == '.' || it == 'e' || it == 'E' } -> e.doubleOrNull?.let(::repr) ?: e.content
            else -> e.content
        }
        else -> e.toString()
    }

    /** `str(v).isdigit()` for ASCII. */
    fun isDigit(s: String): Boolean = s.isNotEmpty() && s.all { it in '0'..'9' }
}
