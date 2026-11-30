package com.u1bridge.app.local

/**
 * Port of backend/app/paint.py: codec for colour painting in 3MF files (`paint_color` /
 * `slic3rpe:mmu_segmentation`).
 *
 * The value is a TriangleSelector tree serialised as hex and read from the END of the string.
 * Each node is one nibble: the low 2 bits are the number of split sides (0 = leaf). A split node
 * with n sides has n + 1 children, written after it. A leaf's state is nibble >> 2; if that is 3,
 * the next nibble + 3 is the state. State 0 = unpainted (the object's own filament), state k =
 * filament k (1-based).
 */
object Paint {
    private fun nibbles(s: String): IntArray {
        val t = s.trim()
        return IntArray(t.length) { i -> Character.digit(t[t.length - 1 - i], 16) }
    }

    /** All leaf states in a paint string. */
    fun states(s: String): Set<Int> {
        val nib = nibbles(s)
        val n = nib.size
        var pos = 0
        val out = linkedSetOf<Int>()
        while (pos < n) {
            var stack = 1
            while (stack > 0 && pos < n) {
                val code = nib[pos]
                pos += 1
                stack -= 1
                val sides = code and 0b11
                if (sides != 0) {
                    stack += sides + 1
                } else {
                    var st = code shr 2
                    if (st == 3) {
                        st = if (pos < n) nib[pos] + 3 else 3
                        pos += 1
                    }
                    out.add(st)
                }
            }
        }
        return out
    }

    /** Like [states] but reads the hex value straight from data[from, to) into [out]. */
    fun addStates(data: ByteArray, from: Int, to: Int, out: MutableSet<Int>) {
        val n = to - from
        fun nib(k: Int): Int {                     // k-th nibble from the END of the value
            val c = data[to - 1 - k].toInt()
            return when (c) { in 0x30..0x39 -> c - 0x30; in 0x41..0x46 -> c - 0x37; in 0x61..0x66 -> c - 0x57; else -> 0 }
        }
        var pos = 0
        while (pos < n) {
            var stack = 1
            while (stack > 0 && pos < n) {
                val code = nib(pos)
                pos += 1
                stack -= 1
                val sides = code and 0b11
                if (sides != 0) {
                    stack += sides + 1
                } else {
                    var st = code shr 2
                    if (st == 3) {
                        st = if (pos < n) nib(pos) + 3 else 3
                        pos += 1
                    }
                    out.add(st)
                }
            }
        }
    }

    /** Rewrite leaf states with mapping (state -> state). State 0 is never changed. */
    fun remap(s: String, mapping: Map<Int, Int>): String {
        val src = s.trim().toByteArray(Charsets.ISO_8859_1)
        val r = Remapper(mapping)
        val n = r.remap(src, 0, src.size)
        return String(r.out, 0, n, Charsets.ISO_8859_1)
    }

    /**
     * Allocation-free remapper for mesh files with millions of painted triangles: reads the hex
     * value straight from the file bytes and writes the result into a reused buffer [out].
     * Same output as the String version (upper-case hex).
     */
    class Remapper(mapping: Map<Int, Int>) {
        private val map = IntArray(64) { it }.also { m -> for ((k, v) in mapping) if (k in 1 until 64) m[k] = v }
        private var nib = IntArray(256)       // input nibbles, read from the END of the value
        private var res = IntArray(512)       // output nibbles in the same (reversed) order
        var out = ByteArray(512)
            private set

        /** Remaps data[from, to) (hex digits); returns the length of the result in [out]. */
        fun remap(data: ByteArray, from: Int, to: Int): Int {
            val n = to - from
            if (nib.size < n) nib = IntArray(n * 2)
            for (i in 0 until n) nib[i] = hexVal(data[to - 1 - i])
            if (res.size < 2 * n + 8) res = IntArray(2 * n + 8)
            var r = 0
            var pos = 0
            while (pos < n) {
                var stack = 1
                while (stack > 0 && pos < n) {
                    val code = nib[pos]
                    pos += 1
                    stack -= 1
                    val sides = code and 0b11
                    if (sides != 0) {
                        res[r++] = code
                        stack += sides + 1
                    } else {
                        var st = code shr 2
                        if (st == 3) {
                            st = if (pos < n) nib[pos] + 3 else 3
                            pos += 1
                        }
                        val m = if (st != 0) (if (st < map.size) map[st] else st) else 0
                        if (m < 3) res[r++] = m shl 2 else { res[r++] = 0b1100; res[r++] = m - 3 }
                    }
                }
            }
            if (out.size < r) out = ByteArray(r * 2)
            for (i in 0 until r) out[i] = HEX[res[r - 1 - i]]
            return r
        }

        private fun hexVal(b: Byte): Int {
            val c = b.toInt()
            return when (c) {
                in 0x30..0x39 -> c - 0x30
                in 0x41..0x46 -> c - 0x41 + 10
                in 0x61..0x66 -> c - 0x61 + 10
                else -> 0
            }
        }
    }

    private val HEX = "0123456789ABCDEF".toByteArray(Charsets.ISO_8859_1)
}
