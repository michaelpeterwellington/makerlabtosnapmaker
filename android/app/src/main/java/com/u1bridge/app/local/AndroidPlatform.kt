package com.u1bridge.app.local

import android.content.res.AssetManager
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import java.io.ByteArrayOutputStream

/** [PngCodec] on android.graphics. Bitmap.getPixels returns non-premultiplied ARGB, as [Raster] wants. */
object AndroidPngCodec : PngCodec {
    override fun decode(bytes: ByteArray): Raster? {
        val opts = BitmapFactory.Options().apply { inPreferredConfig = Bitmap.Config.ARGB_8888 }
        val bmp = BitmapFactory.decodeByteArray(bytes, 0, bytes.size, opts) ?: return null
        return try {
            val px = IntArray(bmp.width * bmp.height)
            bmp.getPixels(px, 0, bmp.width, 0, 0, bmp.width, bmp.height)
            Raster(bmp.width, bmp.height, px)
        } finally {
            bmp.recycle()
        }
    }

    override fun encode(raster: Raster): ByteArray {
        val bmp = Bitmap.createBitmap(raster.px, raster.width, raster.height, Bitmap.Config.ARGB_8888)
        return try {
            ByteArrayOutputStream().also { bmp.compress(Bitmap.CompressFormat.PNG, 100, it) }.toByteArray()
        } finally {
            bmp.recycle()
        }
    }
}

/** Snapmaker's U1 profiles, fetched into assets by engine/scripts/fetch_profiles.sh (shared with the engine). */
class AssetProfileSource(private val assets: AssetManager, private val base: String = "engine/resources/profiles/Snapmaker") : ProfileSource {
    override fun list(sub: String): List<String> {
        val out = mutableListOf<String>()
        fun walk(rel: String) {
            val names = assets.list("$base/$rel") ?: return
            for (n in names) {
                val child = "$rel/$n"
                if (n.endsWith(".json")) out.add(child) else walk(child)
            }
        }
        walk(sub)
        return out
    }

    override fun read(path: String): ByteArray = assets.open("$base/$path").use { it.readBytes() }
}
