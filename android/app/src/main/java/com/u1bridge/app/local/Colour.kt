package com.u1bridge.app.local

import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.hypot
import kotlin.math.pow
import kotlin.math.sin
import kotlin.math.sqrt

/** Port of backend/app/colour.py: hex parsing and CIEDE2000 colour difference. */
object Colour {
    private val HEX = Regex("^#?([0-9a-fA-F]{6})([0-9a-fA-F]{2})?$")

    /** '#a1b2c3ff', 'A1B2C3', 'a1b2c3FF' -> '#A1B2C3'. Anything unparseable -> default. */
    fun normHex(value: String?, default: String = "#FFFFFF"): String {
        if (value.isNullOrEmpty()) return default
        val m = HEX.find(value.trim()) ?: return default
        return "#" + m.groupValues[1].uppercase()
    }

    private fun lab(hex: String): DoubleArray {
        val h = normHex(hex)
        var r = h.substring(1, 3).toInt(16) / 255.0
        var g = h.substring(3, 5).toInt(16) / 255.0
        var b = h.substring(5, 7).toInt(16) / 255.0
        fun lin(c: Double) = if (c <= 0.04045) c / 12.92 else ((c + 0.055) / 1.055).pow(2.4)
        r = lin(r); g = lin(g); b = lin(b)
        var x = (r * 0.4124 + g * 0.3576 + b * 0.1805) / 0.95047
        var y = r * 0.2126 + g * 0.7152 + b * 0.0722
        var z = (r * 0.0193 + g * 0.1192 + b * 0.9505) / 1.08883
        fun f(t: Double) = if (t > 0.008856) t.pow(1.0 / 3) else 7.787 * t + 16.0 / 116
        x = f(x); y = f(y); z = f(z)
        return doubleArrayOf(116 * y - 16, 500 * (x - y), 200 * (y - z))
    }

    /** CIEDE2000 difference between two hex colours (alpha ignored). */
    fun deltaE(a: String, b: String): Double {
        val (l1, a1, b1) = lab(a).let { Triple(it[0], it[1], it[2]) }
        val (l2, a2, b2) = lab(b).let { Triple(it[0], it[1], it[2]) }
        val rad = PI / 180
        val c1 = hypot(a1, b1)
        val c2 = hypot(a2, b2)
        val cb = (c1 + c2) / 2
        val g = 0.5 * (1 - sqrt(cb.pow(7) / (cb.pow(7) + 25.0.pow(7))))
        val a1p = a1 * (1 + g)
        val a2p = a2 * (1 + g)
        val c1p = hypot(a1p, b1)
        val c2p = hypot(a2p, b2)
        fun hp(x: Double, y: Double): Double {
            if (x == 0.0 && y == 0.0) return 0.0
            val h = Math.toDegrees(atan2(y, x))
            return if (h < 0) h + 360 else h
        }
        val h1p = hp(a1p, b1)
        val h2p = hp(a2p, b2)
        val dL = l2 - l1
        val dC = c2p - c1p
        var dh = 0.0
        if (c1p * c2p != 0.0) {
            dh = h2p - h1p
            if (dh > 180) dh -= 360 else if (dh < -180) dh += 360
        }
        val dH = 2 * sqrt(c1p * c2p) * sin(dh * rad / 2)
        val lb = (l1 + l2) / 2
        val cbp = (c1p + c2p) / 2
        var hb = h1p + h2p
        if (c1p * c2p != 0.0) {
            if (abs(h1p - h2p) > 180) hb += if ((h1p + h2p) < 360) 360.0 else -360.0
            hb /= 2
        }
        val t = (1 - 0.17 * cos((hb - 30) * rad) + 0.24 * cos(2 * hb * rad) +
            0.32 * cos((3 * hb + 6) * rad) - 0.20 * cos((4 * hb - 63) * rad))
        val sl = 1 + 0.015 * (lb - 50).pow(2) / sqrt(20 + (lb - 50).pow(2))
        val sc = 1 + 0.045 * cbp
        val sh = 1 + 0.015 * cbp * t
        val rt = -2 * sqrt(cbp.pow(7) / (cbp.pow(7) + 25.0.pow(7))) * sin(60 * exp(-(((hb - 275) / 25).pow(2))) * rad)
        return sqrt((dL / sl).pow(2) + (dC / sc).pow(2) + (dH / sh).pow(2) + rt * (dC / sc) * (dH / sh))
    }

    // Filament-style colour names, the same table as backend/app/colour.py.
    private val NAMES = listOf(
        "#FFFFFF" to "White", "#F2F2EE" to "Off-white", "#C8C8C8" to "Light grey", "#B8BCC0" to "Silver",
        "#808080" to "Grey", "#404040" to "Dark grey", "#111111" to "Black", "#C8302A" to "Red",
        "#7A1A16" to "Dark red", "#F08CB4" to "Pink", "#C2307E" to "Magenta", "#F4852A" to "Orange",
        "#F2C230" to "Yellow", "#C9A23A" to "Gold", "#D9C7A0" to "Beige", "#6B4423" to "Brown",
        "#A8D88A" to "Light green", "#9ACD32" to "Lime", "#3F8E43" to "Green", "#2E5F35" to "Dark green",
        "#6B7F3A" to "Olive", "#1F8A86" to "Teal", "#40E0D0" to "Turquoise", "#00B7EB" to "Cyan",
        "#7DB7E8" to "Light blue", "#2557B5" to "Blue", "#1B2A5A" to "Navy", "#6E3FA3" to "Purple",
    )

    /** A rough human name for a colour, for messages ('Green', 'Dark green'). */
    fun colourName(hex: String): String = NAMES.minByOrNull { deltaE(hex, it.first) }!!.second
}
