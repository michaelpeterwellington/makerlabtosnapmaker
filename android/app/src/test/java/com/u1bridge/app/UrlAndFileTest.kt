package com.u1bridge.app

import com.u1bridge.app.capture.MakerWorldUrls
import com.u1bridge.app.capture.ThreeMf
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

class MakerWorldUrlsTest {
    @Test
    fun matchesModelPages() {
        assertEquals("1873456", MakerWorldUrls.modelId("https://makerworld.com/en/models/1873456"))
        assertEquals("1873456", MakerWorldUrls.modelId("https://makerworld.com/en/models/1873456-snoopy-with-christmas-gift#profileId-123"))
        assertEquals("42", MakerWorldUrls.modelId("https://makerworld.com/models/42"))
        assertEquals("42", MakerWorldUrls.modelId("https://makerworld.com.cn/zh/models/42?from=search"))
        assertEquals("7", MakerWorldUrls.modelId("https://makerworld.com/zh-hant/models/7"))
    }

    @Test
    fun ignoresOtherPages() {
        assertNull(MakerWorldUrls.modelId("https://makerworld.com/en"))
        assertNull(MakerWorldUrls.modelId("https://makerworld.com/en/collections/models/42"))
        assertNull(MakerWorldUrls.modelId("http://makerworld.com/en/models/42"))
        assertNull(MakerWorldUrls.modelId("https://evil.com/makerworld.com/en/models/42"))
        assertNull(MakerWorldUrls.modelId("https://makerworld.com.evil.com/en/models/42"))
        assertNull(MakerWorldUrls.modelId("https://makerworld.com/en/models/"))
        assertNull(MakerWorldUrls.modelId(null))
    }

    @Test
    fun recognisesMakerWorldHosts() {
        assertTrue(MakerWorldUrls.isMakerWorldHost("makerworld.com"))
        assertTrue(MakerWorldUrls.isMakerWorldHost("www.makerworld.com"))
        assertTrue(MakerWorldUrls.isMakerWorldHost("makerworld.com.cn"))
        assertFalse(MakerWorldUrls.isMakerWorldHost("notmakerworld.com"))
        assertFalse(MakerWorldUrls.isMakerWorldHost(null))
    }
}

class ThreeMfTest {
    private fun zip(vararg entries: String): ByteArray {
        val bos = ByteArrayOutputStream()
        ZipOutputStream(bos).use { z ->
            entries.forEach { z.putNextEntry(ZipEntry(it)); z.write("<model/>".toByteArray()); z.closeEntry() }
        }
        return bos.toByteArray()
    }

    @Test
    fun acceptsA3mf() {
        val bytes = zip("[Content_Types].xml", "_rels/.rels", "3D/3dmodel.model", "Metadata/plate_1.png")
        assertTrue(ThreeMf.hasZipMagic(bytes))
        assertEquals(ThreeMf.Result.Ok, ThreeMf.validate(bytes))
        val f = File.createTempFile("model", ".3mf").apply { writeBytes(bytes); deleteOnExit() }
        assertEquals(ThreeMf.Result.Ok, ThreeMf.validate(f))
    }

    @Test
    fun rejectsZipWithoutModel() {
        val bytes = zip("readme.txt", "3D/other.model")
        assertEquals(ThreeMf.Result.NoModel, ThreeMf.validate(bytes))
        val f = File.createTempFile("archive", ".zip").apply { writeBytes(bytes); deleteOnExit() }
        assertEquals(ThreeMf.Result.NoModel, ThreeMf.validate(f))
    }

    @Test
    fun rejectsNonZipAndEmpty() {
        assertEquals(ThreeMf.Result.NotZip, ThreeMf.validate("solid cube\nendsolid".toByteArray()))
        assertEquals(ThreeMf.Result.NotZip, ThreeMf.validate(byteArrayOf(0x50, 0x4B, 0x05, 0x06)))
        assertEquals(ThreeMf.Result.Empty, ThreeMf.validate(ByteArray(0)))
        val f = File.createTempFile("html", ".3mf").apply { writeText("<html>Cloudflare</html>"); deleteOnExit() }
        assertEquals(ThreeMf.Result.NotZip, ThreeMf.validate(f))
        assertEquals(ThreeMf.Result.Empty, ThreeMf.validate(File("/nonexistent/x.3mf")))
    }

    @Test
    fun namesAndExtensions() {
        assertTrue(ThreeMf.hasThreeMfName("Snoopy.3MF"))
        assertFalse(ThreeMf.hasThreeMfName("Snoopy.stl"))
        assertFalse(ThreeMf.hasThreeMfName(null))
        assertEquals("Snoopy with Christmas Gift", ThreeMf.jobName("Snoopy with Christmas Gift.3mf"))
        assertEquals("plate", ThreeMf.jobName("/storage/emulated/0/Download/plate.3mf"))
        assertEquals("Model", ThreeMf.jobName(""))
    }
}

class DownloadNameTest {
    @Test
    fun rfc5987FilenameStar() {
        val cd = "attachment; filename=\"Peppermint%20Star%20Tree.3mf\"; filename*=utf-8''Peppermint%20Star%20Tree.3mf"
        assertEquals("Peppermint Star Tree.3mf", ThreeMf.fileNameFrom(cd, "https://cdn.example/x/abc.3mf?sig=1"))
    }

    @Test
    fun plainAndQuotedFilename() {
        assertEquals("Cap holder.3mf", ThreeMf.fileNameFrom("attachment; filename=\"Cap holder.3mf\"", null))
        assertEquals("Mini Rotatable Skadis Organizer.3mf", ThreeMf.fileNameFrom("attachment; filename=Mini%20Rotatable%20Skadis%20Organizer.3mf", null))
    }

    @Test
    fun fallsBackToUrlAndCleans() {
        assertEquals("Snoopy (v2).3mf", ThreeMf.fileNameFrom(null, "https://cdn.example/a/Snoopy%20(v2).3mf?Expires=1&Signature=x"))
        assertEquals("Peppermint Star Tree", ThreeMf.jobName("Peppermint%20Star%20Tree.3mf;filename*=utf-8''Pepp"))
        assertEquals("a_b", ThreeMf.cleanName("a/b"))
    }
}

