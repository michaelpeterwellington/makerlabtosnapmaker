package com.u1bridge.app.local

import java.io.File
import java.util.Base64

/**
 * Port of backend/app/thumbnails.py. Previews: the slicer doesn't render thumbnails, so we build
 * them ourselves from the 3MF's own Metadata/plate_1.png, or, if that is missing or blank (files
 * from MakerWorld's Parametric Model Maker), a top-down view of the mesh, faces coloured by filament.
 */
object Thumbnails {
    val SIZES = listOf(48 to 48, 300 to 300)

    private val OBJ_EXT_RE = Regex(
        "<object id=\"(\\d+)\">\\s*<metadata key=\"name\"[^>]*/>\\s*<metadata key=\"extruder\" value=\"(\\d+)\""
    )

    fun isBlank(codec: PngCodec, png: ByteArray): Boolean {
        val im = codec.decode(png) ?: return true
        return im.distinctRgb(1 shl 16) <= 2
    }

    private fun firstState(s: String): Int {
        for (i in s.indices.reversed()) {
            val n = Character.digit(s[i], 16)
            if (n and 0b11 != 0) continue
            val st = n shr 2
            return if (st != 3) st else 0
        }
        return 0
    }

    private class Tris(capacity: Int) {
        var n = 0
        var zt = FloatArray(capacity); var co = FloatArray(capacity * 6); var fil = IntArray(capacity)
        fun add(z: Double, ax: Double, ay: Double, bx: Double, by: Double, cx: Double, cy: Double, f: Int) {
            if (n == zt.size) {
                zt = zt.copyOf(n * 2); co = co.copyOf(n * 12); fil = fil.copyOf(n * 2)
            }
            zt[n] = z.toFloat(); fil[n] = f
            val o = n * 6
            co[o] = ax.toFloat(); co[o + 1] = ay.toFloat(); co[o + 2] = bx.toFloat(); co[o + 3] = by.toFloat(); co[o + 4] = cx.toFloat(); co[o + 5] = cy.toFloat()
            n++
        }
    }

    fun renderTop(file: File, colours: List<String>, size: Int = 300, maxFaces: Int = 400_000): Raster =
        Zip(file).use { renderTop(it, colours, size, maxFaces) }

    internal fun renderTop(z: Zip, colours: List<String>, size: Int = 300, maxFaces: Int = 400_000): Raster {
        val model = z.text("3D/3dmodel.model")
        val ms = if (z.has("Metadata/model_settings.config")) z.text("Metadata/model_settings.config") else ""
        val objExt = OBJ_EXT_RE.findAll(ms).associate { it.groupValues[1] to it.groupValues[2].toInt() }
        val objs = ThreeMfProject.objectFiles(model)
        val tris = Tris(4096)
        val t1 = DoubleArray(3)
        for ((oid, it) in ThreeMfProject.buildItems(model)) {
            val base = objExt[oid] ?: 1
            for ((path, ct) in objs[oid].orEmpty()) {
                val sub = z.read(path.substringBefore('#'))
                val raw = XmlBytes.vertices(sub)
                val v = DoubleArray(raw.size)
                var i = 0
                while (i < raw.size) {
                    ThreeMfProject.affine(ct, raw[i], raw[i + 1], raw[i + 2], t1)
                    val p = ThreeMfProject.affine(it, t1[0], t1[1], t1[2])
                    v[i] = p[0]; v[i + 1] = p[1]; v[i + 2] = p[2]
                    i += 3
                }
                XmlBytes.triangles(sub) { ia, ib, ic, g4s, g4e ->
                    val a = ia * 3; val b = ib * 3; val c = ic * 3
                    if ((v[b] - v[a]) * (v[c + 1] - v[a + 1]) - (v[b + 1] - v[a + 1]) * (v[c] - v[a]) <= 0) return@triangles true
                    val pc = XmlBytes.firstPaintColor(sub, g4s, g4e)
                    val st = if (pc != null) firstState(pc) else 0
                    tris.add(maxOf(v[a + 2], v[b + 2], v[c + 2]), v[a], v[a + 1], v[b], v[b + 1], v[c], v[c + 1], if (st != 0) st else base)
                    tris.n < maxFaces
                }
            }
        }
        val im = Raster(size, size)
        if (tris.n == 0) return im
        var x0 = Double.MAX_VALUE; var x1 = -Double.MAX_VALUE; var y0 = Double.MAX_VALUE; var y1 = -Double.MAX_VALUE
        for (k in 0 until tris.n * 6 step 2) {
            val x = tris.co[k].toDouble(); val y = tris.co[k + 1].toDouble()
            if (x < x0) x0 = x; if (x > x1) x1 = x; if (y < y0) y0 = y; if (y > y1) y1 = y
        }
        val sc = size * 0.9 / maxOf(x1 - x0, y1 - y0, 1e-6)
        val ox = (size - (x1 - x0) * sc) / 2
        val oy = (size - (y1 - y0) * sc) / 2
        var zmax = 0.0
        for (k in 0 until tris.n) if (tris.zt[k] > zmax) zmax = tris.zt[k].toDouble()
        if (zmax == 0.0) zmax = 1.0
        val order = (0 until tris.n).sortedBy { tris.zt[it] }
        val xs = DoubleArray(3); val ys = DoubleArray(3)
        for (k in order) {
            val fil = tris.fil[k]
            val col = if (colours.isNotEmpty()) colours[Math.floorMod(fil - 1, colours.size)].removePrefix("#") else "808080"
            val r = col.substring(0, 2).toInt(16); val g = col.substring(2, 4).toInt(16); val bl = col.substring(4, 6).toInt(16)
            val shade = 0.7 + 0.3 * (tris.zt[k] / zmax)
            for (p in 0 until 3) {
                xs[p] = ox + (tris.co[k * 6 + p * 2] - x0) * sc
                ys[p] = size - (oy + (tris.co[k * 6 + p * 2 + 1] - y0) * sc)
            }
            val argb = (255 shl 24) or ((r * shade).toInt() shl 16) or ((g * shade).toInt() shl 8) or (bl * shade).toInt()
            im.fillPolygon(xs, ys, argb)
        }
        return im
    }

    /** 300x300 RGBA preview. Uses the plate image unless it's missing or blank. */
    fun makePreview(codec: PngCodec, src3mf: File, renderFrom: File, colours: List<String>): Raster =
        fromPlateImage(codec, src3mf, 1) ?: finish(renderTop(renderFrom, colours))

    /**
     * Preview from the project's own Metadata/plate_<n>.png (cropped and centred as in
     * [makePreview]), or null when that image is missing or blank and the mesh must be drawn.
     * Reading the PNG directly avoids building a per-plate sub-project just to rename it.
     */
    fun fromPlateImage(codec: PngCodec, src3mf: File, plate: Int): Raster? {
        val name = "Metadata/plate_$plate.png"
        val png = Zip(src3mf).use { z -> if (z.has(name)) z.read(name) else null } ?: return null
        if (isBlank(codec, png)) return null
        return makePreviewFrom(codec, png)
    }

    private fun makePreviewFrom(codec: PngCodec, png: ByteArray): Raster? {
        var img: Raster = codec.decode(png) ?: return null
        // Bambu plate images show the whole plate with the model small in the middle: crop to the
        // model (non-transparent pixels) plus a margin so the preview is readable at 48 px.
        val bbox = img.alphaBBox(8)
        if (bbox != null && !(bbox[0] == 0 && bbox[1] == 0 && bbox[2] == img.width && bbox[3] == img.height)) {
            val (x0, y0, x1, y1) = bbox.toList()
            val m = (maxOf(x1 - x0, y1 - y0) * 0.08).toInt()
            img = img.crop(maxOf(0, x0 - m), maxOf(0, y0 - m), minOf(img.width, x1 + m), minOf(img.height, y1 + m))
            if (maxOf(img.width, img.height) < 300) {
                val s = 300.0 / maxOf(img.width, img.height)
                img = img.resize(maxOf(1, Py.roundInt(img.width * s).toInt()), maxOf(1, Py.roundInt(img.height * s).toInt()))
            }
        }
        return finish(img)
    }

    /** Fit into a transparent 300x300 square, centred. */
    private fun finish(src: Raster): Raster {
        val img = src.thumbnail(300, 300)
        val canvas = Raster(300, 300)
        canvas.paste(img, (300 - img.width) / 2, (300 - img.height) / 2)
        return canvas
    }

    /**
     * Previews of several plates side by side (for a combined print, whose final arrangement the
     * slicer decides), in a grid that fills a size x size square.
     */
    fun collage(codec: PngCodec, paths: List<File>, size: Int = 300): Raster {
        val imgs = paths.mapNotNull { codec.decode(it.readBytes()) }.ifEmpty { listOf(Raster(size, size)) }
        val cols = if (imgs.size == 1) 1 else if (imgs.size <= 4) 2 else 3
        val rows = (imgs.size + cols - 1) / cols
        val cell = size / maxOf(cols, rows)
        val canvas = Raster(size, size)
        val ox = (size - cols * cell) / 2
        val oy = (size - rows * cell) / 2
        imgs.forEachIndexed { i, src ->
            val im = src.thumbnail(cell - 6, cell - 6)
            val r = i / cols; val c = i % cols
            canvas.paste(im, ox + c * cell + (cell - im.width) / 2, oy + r * cell + (cell - im.height) / 2, masked = true)
        }
        return canvas
    }

    private fun block(png: ByteArray, w: Int, h: Int): String {
        val b64 = Base64.getEncoder().encodeToString(png)
        val lines = mutableListOf("; thumbnail begin ${w}x$h ${b64.length}")
        var i = 0
        while (i < b64.length) { lines.add("; " + b64.substring(i, minOf(b64.length, i + 78))); i += 78 }
        return lines.joinToString("\n") + "\n; thumbnail end\n;\n"
    }

    fun thumbnailBlock(codec: PngCodec, preview: Raster): String {
        val sb = StringBuilder()
        for ((w, h) in SIZES) {
            val im = preview.thumbnail(w, h)
            val canvas = Raster(w, h)
            canvas.paste(im, (w - im.width) / 2, (h - im.height) / 2)
            sb.append(block(codec.encode(canvas), w, h))
        }
        return "\n; THUMBNAIL_BLOCK_START\n$sb; THUMBNAIL_BLOCK_END\n"
    }

    /** Insert PNG thumbnail blocks after '; HEADER_BLOCK_END' (streamed; G-code can be 40 MB). */
    fun inject(codec: PngCodec, gcode: File, preview: Raster) {
        val thumbs = thumbnailBlock(codec, preview)
        val tmp = File(gcode.parentFile, gcode.nameWithoutExtension + ".tmp")
        var done = false
        gcode.bufferedReader(Charsets.UTF_8).use { src ->
            tmp.bufferedWriter(Charsets.UTF_8).use { dst ->
                while (true) {
                    val line = src.readLine() ?: break
                    dst.write(line); dst.write("\n")
                    if (!done && line.startsWith("; HEADER_BLOCK_END")) { dst.write(thumbs); done = true }
                }
            }
        }
        if (!done) {
            val content = tmp.readText(Charsets.UTF_8)
            tmp.writeText(thumbs + content, Charsets.UTF_8)
        }
        if (!tmp.renameTo(gcode)) { tmp.copyTo(gcode, overwrite = true); tmp.delete() }
    }
}
