package com.u1bridge.app.local

import java.io.OutputStream

/**
 * Byte-level scanners equivalent to the backend's regexes over mesh files
 * (`_VERTEX_RE`, `_PAINT_RE`, the triangle regex in thumbnails.py, `data.count(b"<triangle ")`).
 * Mesh files reach ~90 MB uncompressed (the village model), so they are scanned as bytes instead
 * of being turned into strings first.
 */
internal object XmlBytes {
    private val VERTEX = "<vertex x=\"".toByteArray()
    private val Y = "\" y=\"".toByteArray()
    private val Z = "\" z=\"".toByteArray()
    private val TRIANGLE_SP = "<triangle ".toByteArray()
    private val TRI = "<triangle v1=\"".toByteArray()
    private val V2 = "\" v2=\"".toByteArray()
    private val V3 = "\" v3=\"".toByteArray()
    val PAINT_COLOR = "paint_color=\"".toByteArray()
    val MMU_SEG = "slic3rpe:mmu_segmentation=\"".toByteArray()
    private const val QUOTE = '"'.code.toByte()

    fun indexOf(data: ByteArray, pat: ByteArray, from: Int, to: Int = data.size): Int {
        if (pat.isEmpty()) return from
        val first = pat[0]
        var i = from
        val last = to - pat.size
        outer@ while (i <= last) {
            if (data[i] != first) { i++; continue }
            for (k in 1 until pat.size) if (data[i + k] != pat[k]) { i++; continue@outer }
            return i
        }
        return -1
    }

    private fun startsWith(data: ByteArray, at: Int, pat: ByteArray): Boolean {
        if (at < 0 || at + pat.size > data.size) return false
        for (k in pat.indices) if (data[at + k] != pat[k]) return false
        return true
    }

    /** Non-overlapping count, like bytes.count. */
    fun count(data: ByteArray, pat: ByteArray): Int {
        var n = 0
        var i = indexOf(data, pat, 0)
        while (i >= 0) { n++; i = indexOf(data, pat, i + pat.size) }
        return n
    }

    private fun quoteEnd(data: ByteArray, from: Int): Int {
        var i = from
        while (i < data.size && data[i] != QUOTE) i++
        return if (i < data.size) i else -1
    }

    private fun str(data: ByteArray, from: Int, to: Int) = String(data, from, to - from, Charsets.ISO_8859_1)

    /** All `<vertex x="…" y="…" z="…"` as a flat [x0, y0, z0, x1, …] array. */
    fun vertices(data: ByteArray): DoubleArray {
        var out = DoubleArray(3 * 1024)
        var n = 0
        var i = indexOf(data, VERTEX, 0)
        while (i >= 0) {
            val xs = i + VERTEX.size
            val xe = quoteEnd(data, xs)
            var ok = xe > xs && startsWith(data, xe, Y)
            var ye = -1; var ze = -1
            val ys = xe + Y.size
            if (ok) { ye = quoteEnd(data, ys); ok = ye > ys && startsWith(data, ye, Z) }
            val zs = ye + Z.size
            if (ok) { ze = quoteEnd(data, zs); ok = ze > zs }
            if (ok) {
                if (n + 3 > out.size) out = out.copyOf(out.size * 2)
                out[n++] = parseDouble(data, xs, xe)
                out[n++] = parseDouble(data, ys, ye)
                out[n++] = parseDouble(data, zs, ze)
                i = indexOf(data, VERTEX, ze + 1)
            } else {
                i = indexOf(data, VERTEX, i + 1)
            }
        }
        return out.copyOf(n)
    }

    fun countTriangles(data: ByteArray): Int = count(data, TRIANGLE_SP)

    private val POW10 = DoubleArray(23) { Math.pow(10.0, it.toDouble()) }

    /**
     * Decimal number in data[from, to), without creating a String. Uses the exact fast path
     * (≤15 significant digits, |exponent| ≤ 22: one correctly rounded multiply/divide, the same
     * result as String.toDouble) and falls back to String.toDouble for anything else.
     */
    fun parseDouble(data: ByteArray, from: Int, to: Int): Double {
        var i = from
        var neg = false
        if (i < to && (data[i] == '-'.code.toByte() || data[i] == '+'.code.toByte())) { neg = data[i] == '-'.code.toByte(); i++ }
        var mant = 0L
        var digits = 0
        var exp10 = 0
        var sawDigit = false
        while (i < to && data[i] in 0x30..0x39) {
            sawDigit = true
            if (digits > 0 || data[i] != 0x30.toByte()) { mant = mant * 10 + (data[i] - 0x30); digits++ }
            i++
        }
        if (i < to && data[i] == '.'.code.toByte()) {
            i++
            while (i < to && data[i] in 0x30..0x39) {
                sawDigit = true
                if (digits > 0 || data[i] != 0x30.toByte()) { mant = mant * 10 + (data[i] - 0x30); digits++ }
                exp10--
                i++
            }
        }
        if (i < to && (data[i] == 'e'.code.toByte() || data[i] == 'E'.code.toByte())) {
            i++
            var eneg = false
            if (i < to && (data[i] == '-'.code.toByte() || data[i] == '+'.code.toByte())) { eneg = data[i] == '-'.code.toByte(); i++ }
            var e = 0
            val es = i
            while (i < to && data[i] in 0x30..0x39 && e < 10000) { e = e * 10 + (data[i] - 0x30); i++ }
            if (i == es) return str(data, from, to).toDouble()
            exp10 += if (eneg) -e else e
        }
        if (!sawDigit || i != to || digits > 15 || exp10 < -22 || exp10 > 22) return str(data, from, to).toDouble()
        var v = mant.toDouble()
        v = if (exp10 >= 0) v * POW10[exp10] else v / POW10[-exp10]
        return if (neg) -v else v
    }

    private fun isHex(b: Byte): Boolean {
        val c = b.toInt().toChar()
        return c in '0'..'9' || c in 'a'..'f' || c in 'A'..'F'
    }

    /** A paint attribute: value range [start, end) and the whole match [mStart, mEnd). */
    class Match(val mStart: Int, val start: Int, val end: Int, val mEnd: Int)

    /** `(?:paint_color|slic3rpe:mmu_segmentation)="([0-9A-Fa-f]+)"`, left to right, non-overlapping. */
    fun paintMatches(data: ByteArray, from: Int = 0, to: Int = data.size, each: (Match) -> Unit) {
        var pos = from
        var a = indexOf(data, PAINT_COLOR, pos, to)
        var b = indexOf(data, MMU_SEG, pos, to)
        while (pos < to) {
            if (a in 0 until pos) a = indexOf(data, PAINT_COLOR, pos, to)
            if (b in 0 until pos) b = indexOf(data, MMU_SEG, pos, to)
            val at: Int
            val pat: ByteArray
            if (a < 0 && b < 0) return
            if (b < 0 || (a in 0 until b)) { at = a; pat = PAINT_COLOR } else { at = b; pat = MMU_SEG }
            val vs = at + pat.size
            var ve = vs
            while (ve < to && isHex(data[ve])) ve++
            if (ve > vs && ve < to && data[ve] == QUOTE) {
                each(Match(at, vs, ve, ve + 1))
                pos = ve + 1
            } else {
                pos = at + 1
            }
        }
    }

    fun paintValues(data: ByteArray): List<String> {
        val out = mutableListOf<String>()
        paintMatches(data) { out.add(str(data, it.start, it.end)) }
        return out
    }

    /**
     * Writes [data] with every paint value remapped (fast path of [rewritePaint]).
     *
     * Output goes through a 1 MB buffer: on Android each write into the zip stream crosses into
     * native zlib/CRC code, which can copy the whole source array per call. Millions of tiny
     * writes that are slices of a 100 MB mesh array took minutes on a phone; big buffered writes
     * take well under a second. [onProgress] gets the number of input bytes done so far.
     */
    fun rewritePaint(data: ByteArray, out: OutputStream, remapper: Paint.Remapper, onProgress: ((Int) -> Unit)? = null) {
        val buf = java.io.BufferedOutputStream(NonClosing(out), 1 shl 20)
        var last = 0
        var reported = 0
        paintMatches(data) { m ->
            buf.write(data, last, m.start - last)
            val n = remapper.remap(data, m.start, m.end)
            buf.write(remapper.out, 0, n)
            last = m.end
            if (onProgress != null && last - reported > (4 shl 20)) { reported = last; onProgress(last) }
        }
        buf.write(data, last, data.size - last)
        buf.flush()
        onProgress?.invoke(data.size)
    }

    /** Lets a BufferedOutputStream sit on the zip stream without closing it. */
    private class NonClosing(private val out: OutputStream) : java.io.FilterOutputStream(out) {
        override fun write(b: ByteArray, off: Int, len: Int) = out.write(b, off, len)
        override fun close() = flush()
    }

    /** Writes [data] with every paint value replaced by [transform] (the remap in preprocess.py). */
    fun rewritePaint(data: ByteArray, out: OutputStream, transform: (String) -> String) {
        var last = 0
        paintMatches(data) { m ->
            out.write(data, last, m.start - last)
            out.write(transform(str(data, m.start, m.end)).toByteArray(Charsets.ISO_8859_1))
            last = m.end
        }
        out.write(data, last, data.size - last)
    }

    /**
     * `<triangle v1="(\d+)" v2="(\d+)" v3="(\d+)"([^>]*)/>`: calls [each] with the three indices and the
     * byte range of group 4 (the rest of the attributes).
     */
    fun triangles(data: ByteArray, each: (Int, Int, Int, Int, Int) -> Boolean) {
        var i = indexOf(data, TRI, 0)
        while (i >= 0) {
            var p = i + TRI.size
            fun digits(): Int {
                var v = 0; val s = p
                while (p < data.size && data[p] in 0x30..0x39) { v = v * 10 + (data[p] - 0x30); p++ }
                return if (p > s) v else -1
            }
            var next = i + 1
            val a = digits()
            if (a >= 0 && startsWith(data, p, V2)) {
                p += V2.size
                val b = digits()
                if (b >= 0 && startsWith(data, p, V3)) {
                    p += V3.size
                    val c = digits()
                    if (c >= 0 && p < data.size && data[p] == QUOTE) {
                        val g4 = p + 1
                        var gt = g4
                        while (gt < data.size && data[gt] != '>'.code.toByte()) gt++
                        if (gt < data.size && gt > g4 - 1 && data[gt - 1] == '/'.code.toByte() && gt - 1 >= g4) {
                            if (!each(a, b, c, g4, gt - 1)) return
                            next = gt + 1
                        }
                    }
                }
            }
            i = indexOf(data, TRI, next)
        }
    }

    /** First `paint_color="([0-9A-Fa-f]+)"` inside [from, to), or null. */
    fun firstPaintColor(data: ByteArray, from: Int, to: Int): String? {
        var pos = from
        while (true) {
            val at = indexOf(data, PAINT_COLOR, pos, to)
            if (at < 0) return null
            val vs = at + PAINT_COLOR.size
            var ve = vs
            while (ve < to && isHex(data[ve])) ve++
            if (ve > vs && ve < to && data[ve] == QUOTE) return str(data, vs, ve)
            pos = at + 1
        }
    }
}
