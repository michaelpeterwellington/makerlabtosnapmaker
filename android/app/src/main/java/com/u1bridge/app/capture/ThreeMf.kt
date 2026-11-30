package com.u1bridge.app.capture

import java.io.File
import java.io.InputStream
import java.util.zip.ZipFile
import java.util.zip.ZipInputStream

/** Checks that a file is a 3MF project: a ZIP (`PK\x03\x04`) containing `3D/3dmodel.model`. */
object ThreeMf {
    val ZIP_MAGIC = byteArrayOf(0x50, 0x4B, 0x03, 0x04)
    const val MODEL_ENTRY = "3D/3dmodel.model"

    sealed interface Result {
        data object Ok : Result
        data object Empty : Result
        data object NotZip : Result
        data object NoModel : Result
    }

    fun message(r: Result): String = when (r) {
        Result.Ok -> "OK"
        Result.Empty -> "The file is empty."
        Result.NotZip -> "That isn't a 3MF file (it's not a ZIP archive)."
        Result.NoModel -> "That ZIP isn't a 3MF project (no 3D/3dmodel.model inside)."
    }

    fun hasZipMagic(head: ByteArray): Boolean =
        head.size >= 4 && (0 until 4).all { head[it] == ZIP_MAGIC[it] }

    private fun isModelEntry(name: String): Boolean =
        name.removePrefix("/").equals(MODEL_ENTRY, ignoreCase = true)

    fun validate(file: File): Result {
        if (!file.exists() || file.length() == 0L) return Result.Empty
        val head = ByteArray(4)
        val read = file.inputStream().use { it.read(head) }
        if (read < 4 || !hasZipMagic(head)) return Result.NotZip
        return try {
            ZipFile(file).use { zip ->
                if (zip.entries().asSequence().any { isModelEntry(it.name) }) Result.Ok else Result.NoModel
            }
        } catch (e: Exception) {
            Result.NotZip
        }
    }

    /** Stream variant (used by tests and for in-memory bytes). */
    fun validate(bytes: ByteArray): Result {
        if (bytes.isEmpty()) return Result.Empty
        if (!hasZipMagic(bytes)) return Result.NotZip
        return validateStream(bytes.inputStream())
    }

    private fun validateStream(input: InputStream): Result = try {
        ZipInputStream(input).use { zis ->
            var e = zis.nextEntry
            while (e != null) {
                if (isModelEntry(e.name)) return Result.Ok
                e = zis.nextEntry
            }
            Result.NoModel
        }
    } catch (e: Exception) {
        Result.NotZip
    }

    fun hasThreeMfName(name: String?): Boolean = name?.trim()?.lowercase()?.endsWith(".3mf") == true

    /** "Snoopy with Christmas Gift.3mf" → "Snoopy with Christmas Gift". Also cleans header leftovers. */
    fun jobName(fileName: String?, fallback: String = "Model"): String {
        val n = cleanName(fileName?.substringAfterLast('/'))?.let {
            if (it.lowercase().endsWith(".3mf")) it.dropLast(4) else it
        }?.trim()
        return if (n.isNullOrEmpty()) fallback else n
    }

    /**
     * File name from a download, handling RFC 6266 / 5987 Content-Disposition, which MakerWorld's CDN
     * sends as `attachment; filename="A%20B.3mf"; filename*=utf-8''A%20B.3mf` (Android's
     * URLUtil.guessFileName gets this wrong). Falls back to the URL's last path segment.
     */
    fun fileNameFrom(contentDisposition: String?, url: String?): String? {
        val cd = contentDisposition.orEmpty()
        Regex("""filename\*\s*=\s*([^']*)'[^']*'([^;]+)""", RegexOption.IGNORE_CASE).find(cd)?.let { m ->
            val charset = m.groupValues[1].ifBlank { "UTF-8" }
            val v = runCatching { java.net.URLDecoder.decode(m.groupValues[2].trim().replace("+", "%2B"), charset) }.getOrNull()
            cleanName(v)?.let { return it }
        }
        Regex("""filename\s*=\s*("([^"]*)"|[^;]+)""", RegexOption.IGNORE_CASE).find(cd)?.let { m ->
            val raw = m.groupValues[2].ifEmpty { m.groupValues[1] }
            cleanName(raw)?.let { return it }
        }
        val path = url?.substringBefore('?')?.substringBefore('#')?.substringAfterLast('/')
        return cleanName(path)
    }

    /** Percent-decode if needed, drop anything after ';' or a stray `filename*=` part, trim quotes. */
    fun cleanName(name: String?): String? {
        var n = name?.trim() ?: return null
        n = n.substringBefore(";").trim().trim('"').trim()
        if ("%" in n) n = runCatching { java.net.URLDecoder.decode(n.replace("+", "%2B"), "UTF-8") }.getOrDefault(n)
        n = n.replace(Regex("""[\\/:*?"<>|\u0000-\u001f]"""), "_").trim()
        return n.ifEmpty { null }
    }
}

object MakerWorldUrls {
    /** A MakerWorld model page, e.g. https://makerworld.com/en/models/1873...; group 2 is the model id. */
    val MODEL_PAGE = Regex("^https://makerworld\\.com(\\.cn)?/(?:[a-z-]+/)?models/(\\d+)")

    val ORIGINS = setOf(
        "https://makerworld.com",
        "https://*.makerworld.com",
        "https://makerworld.com.cn",
        "https://*.makerworld.com.cn",
    )

    fun modelId(url: String?): String? = url?.let { MODEL_PAGE.find(it)?.groupValues?.get(2) }

    fun isMakerWorldHost(host: String?): Boolean {
        val h = host?.lowercase() ?: return false
        return h == "makerworld.com" || h.endsWith(".makerworld.com") ||
            h == "makerworld.com.cn" || h.endsWith(".makerworld.com.cn")
    }
}
