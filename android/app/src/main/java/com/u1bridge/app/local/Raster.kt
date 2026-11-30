package com.u1bridge.app.local

import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/** PNG bytes ⇄ [Raster]. Android: Bitmap; JVM tests: ImageIO. Nothing else touches the platform. */
interface PngCodec {
    /** Null when the bytes aren't a readable image. */
    fun decode(bytes: ByteArray): Raster?
    fun encode(raster: Raster): ByteArray
}

/**
 * A small RGBA image (non-premultiplied ARGB ints) with the few Pillow operations the backend uses:
 * crop, resize, thumbnail, paste (with or without mask), polygon fill.
 */
class Raster(val width: Int, val height: Int, val px: IntArray = IntArray(width * height)) {
    init { require(px.size == width * height) }

    operator fun get(x: Int, y: Int) = px[y * width + x]
    operator fun set(x: Int, y: Int, v: Int) { px[y * width + x] = v }

    fun copy() = Raster(width, height, px.copyOf())

    /** Pillow `crop((x0, y0, x1, y1))`, right/bottom exclusive. */
    fun crop(x0: Int, y0: Int, x1: Int, y1: Int): Raster {
        val w = x1 - x0; val h = y1 - y0
        val out = Raster(w, h)
        for (y in 0 until h) for (x in 0 until w) {
            val sx = x + x0; val sy = y + y0
            out[x, y] = if (sx in 0 until width && sy in 0 until height) this[sx, sy] else 0
        }
        return out
    }

    /** Pillow `getchannel("A").point(lambda a: 255 if a > threshold else 0).getbbox()`. */
    fun alphaBBox(threshold: Int = 8): IntArray? {
        var x0 = width; var y0 = height; var x1 = -1; var y1 = -1
        for (y in 0 until height) for (x in 0 until width) {
            if ((this[x, y] ushr 24) > threshold) {
                if (x < x0) x0 = x; if (x > x1) x1 = x
                if (y < y0) y0 = y; if (y > y1) y1 = y
            }
        }
        return if (x1 < 0) null else intArrayOf(x0, y0, x1 + 1, y1 + 1)
    }

    /** Number of distinct RGB colours (alpha ignored, as Pillow's convert("RGB").getcolors). */
    fun distinctRgb(limit: Int): Int {
        val seen = HashSet<Int>()
        for (p in px) { seen.add(p and 0xFFFFFF); if (seen.size > limit) return seen.size }
        return seen.size
    }

    /**
     * Resize with premultiplied alpha: area averaging when shrinking, bilinear when growing
     * (Pillow uses bicubic/Lanczos; pixels differ slightly, the picture doesn't).
     */
    fun resize(w: Int, h: Int): Raster {
        if (w == width && h == height) return copy()
        val out = Raster(w, h)
        val sx = width.toDouble() / w
        val sy = height.toDouble() / h
        for (y in 0 until h) for (x in 0 until w) {
            var a = 0.0; var r = 0.0; var g = 0.0; var b = 0.0; var wt = 0.0
            if (sx > 1.0 || sy > 1.0) {
                val fx0 = x * sx; val fx1 = (x + 1) * sx
                val fy0 = y * sy; val fy1 = (y + 1) * sy
                var yy = floor(fy0).toInt()
                while (yy < ceil(fy1).toInt() && yy < height) {
                    val wy = min(fy1, yy + 1.0) - max(fy0, yy.toDouble())
                    var xx = floor(fx0).toInt()
                    while (xx < ceil(fx1).toInt() && xx < width) {
                        val wx = min(fx1, xx + 1.0) - max(fx0, xx.toDouble())
                        val k = wx * wy
                        if (k > 0) {
                            val p = this[xx, yy]
                            val pa = (p ushr 24) / 255.0
                            a += pa * k; r += ((p shr 16) and 255) * pa * k; g += ((p shr 8) and 255) * pa * k; b += (p and 255) * pa * k
                            wt += k
                        }
                        xx++
                    }
                    yy++
                }
            } else {
                val fx = (x + 0.5) * sx - 0.5
                val fy = (y + 0.5) * sy - 0.5
                val x0 = floor(fx).toInt().coerceIn(0, width - 1); val x1 = (x0 + 1).coerceAtMost(width - 1)
                val y0 = floor(fy).toInt().coerceIn(0, height - 1); val y1 = (y0 + 1).coerceAtMost(height - 1)
                val tx = (fx - floor(fx)).coerceIn(0.0, 1.0); val ty = (fy - floor(fy)).coerceIn(0.0, 1.0)
                for ((xx, yy, k) in listOf(Triple(x0, y0, (1 - tx) * (1 - ty)), Triple(x1, y0, tx * (1 - ty)),
                    Triple(x0, y1, (1 - tx) * ty), Triple(x1, y1, tx * ty))) {
                    val p = this[xx, yy]
                    val pa = (p ushr 24) / 255.0
                    a += pa * k; r += ((p shr 16) and 255) * pa * k; g += ((p shr 8) and 255) * pa * k; b += (p and 255) * pa * k
                    wt += k
                }
            }
            if (wt > 0 && a > 0) {
                val oa = a / wt
                out[x, y] = (clamp(oa * 255) shl 24) or (clamp(r / a) shl 16) or (clamp(g / a) shl 8) or clamp(b / a)
            }
        }
        return out
    }

    /** Pillow `thumbnail((w, h))`: shrink (never grow) keeping the aspect ratio. */
    fun thumbnail(maxW: Int, maxH: Int): Raster {
        val size = thumbnailSize(width, height, maxW, maxH) ?: return this
        return resize(size.first, size.second)
    }

    /** Pillow `paste(im, (x, y))` (no mask: pixels replaced) or with `mask = im` (alpha-weighted, per band). */
    fun paste(im: Raster, x: Int, y: Int, masked: Boolean = false) {
        for (yy in 0 until im.height) {
            val ty = y + yy
            if (ty !in 0 until height) continue
            for (xx in 0 until im.width) {
                val tx = x + xx
                if (tx !in 0 until width) continue
                val s = im[xx, yy]
                if (!masked) { this[tx, ty] = s; continue }
                val m = (s ushr 24) / 255.0
                val d = this[tx, ty]
                fun band(shift: Int) = clamp(((s ushr shift) and 255) * m + ((d ushr shift) and 255) * (1 - m))
                this[tx, ty] = (band(24) shl 24) or (band(16) shl 16) or (band(8) shl 8) or band(0)
            }
        }
    }

    /** Fills a triangle/polygon (no anti-aliasing, edges included), like ImageDraw.polygon(fill=…). */
    fun fillPolygon(xs: DoubleArray, ys: DoubleArray, argb: Int) {
        val n = xs.size
        val minY = max(0, floor(ys.min()).toInt())
        val maxY = min(height - 1, ceil(ys.max()).toInt())
        val cross = DoubleArray(2 * n)
        for (row in minY..maxY) {
            val yc = (row + 0.5).coerceIn(ys.min(), ys.max())
            var k = 0
            for (i in 0 until n) {
                val j = (i + 1) % n
                val ya = ys[i]; val yb = ys[j]
                if ((ya <= yc && yb >= yc) || (yb <= yc && ya >= yc)) {
                    cross[k++] = if (ya == yb) xs[i] else xs[i] + (yc - ya) * (xs[j] - xs[i]) / (yb - ya)
                    if (ya == yb) cross[k++] = xs[j]
                }
            }
            if (k < 2) continue
            val lo = cross.copyOf(k).min(); val hi = cross.copyOf(k).max()
            val x0 = max(0, lo.roundToInt()); val x1 = min(width - 1, hi.roundToInt())
            for (x in x0..x1) this[x, row] = argb
        }
    }

    companion object {
        private fun clamp(v: Double) = v.roundToInt().coerceIn(0, 255)

        /** Pillow's thumbnail size rule (preserve_aspect_ratio), or null when the image already fits. */
        fun thumbnailSize(width: Int, height: Int, maxW: Int, maxH: Int): Pair<Int, Int>? {
            var x = maxW; var y = maxH
            if (x >= width && y >= height) return null
            val aspect = width.toDouble() / height
            fun roundAspect(number: Double, key: (Int) -> Double): Int {
                val f = floor(number).toInt(); val c = ceil(number).toInt()
                return max(if (key(c) < key(f)) c else f, 1)
            }
            if (x.toDouble() / y >= aspect) {
                x = roundAspect(y * aspect) { n -> kotlin.math.abs(aspect - n.toDouble() / y) }
            } else {
                val xx = x
                y = roundAspect(x / aspect) { n -> if (n == 0) 0.0 else kotlin.math.abs(aspect - xx.toDouble() / n) }
            }
            return x to y
        }
    }
}
