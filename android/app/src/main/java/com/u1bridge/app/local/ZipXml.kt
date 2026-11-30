package com.u1bridge.app.local

import org.w3c.dom.Element
import org.w3c.dom.Node
import java.io.ByteArrayInputStream
import java.io.Closeable
import java.io.File
import java.nio.charset.Charset
import java.util.zip.ZipEntry
import java.util.zip.ZipFile
import javax.xml.parsers.DocumentBuilderFactory

/** A read-only 3MF (ZIP) archive, like Python's zipfile.ZipFile for reading. */
internal class Zip(file: File) : Closeable {
    private val zf: ZipFile = try {
        ZipFile(file, Charsets.UTF_8)
    } catch (e: java.util.zip.ZipException) {
        // Names that aren't UTF-8: the ZIP default code page (zipfile does the same).
        if (e.message?.contains("malformed", ignoreCase = true) == true) ZipFile(file, Charset.forName("IBM437")) else throw e
    }

    /** Entries in archive order (`infolist()`). */
    val entries: List<ZipEntry> = zf.entries().toList()
    val names: Set<String> = entries.mapTo(LinkedHashSet()) { it.name }

    fun has(name: String) = name in names

    fun read(name: String): ByteArray {
        val e = zf.getEntry(name) ?: throw NoSuchElementException("There is no item named '$name' in the archive")
        return zf.getInputStream(e).use { it.readBytes() }
    }

    fun read(e: ZipEntry): ByteArray = zf.getInputStream(e).use { it.readBytes() }

    /** `.decode("utf-8", "replace")`. */
    fun text(name: String): String = String(read(name), Charsets.UTF_8)

    override fun close() = zf.close()
}

/** The few ElementTree operations the backend uses (findall on direct children, iter, get). */
internal object Xml {
    fun parse(text: String): Element {
        val f = DocumentBuilderFactory.newInstance()
        f.isNamespaceAware = false
        runCatching { f.setFeature("http://apache.org/xml/features/disallow-doctype-decl", true) }
        runCatching { f.setFeature("http://xml.org/sax/features/external-general-entities", false) }
        runCatching { f.isExpandEntityReferences = false }
        val b = f.newDocumentBuilder()
        b.setErrorHandler(null)
        return b.parse(ByteArrayInputStream(text.toByteArray(Charsets.UTF_8))).documentElement
    }

    /** `e.findall(tag)`: direct children with that tag. */
    fun children(e: Element, tag: String): List<Element> {
        val out = mutableListOf<Element>()
        var n: Node? = e.firstChild
        while (n != null) {
            if (n is Element && n.tagName == tag) out.add(n)
            n = n.nextSibling
        }
        return out
    }

    /** `e.iter(tag)`: e itself and all descendants with that tag, in document order. */
    fun iter(e: Element, tag: String): List<Element> {
        val out = mutableListOf<Element>()
        fun walk(x: Element) {
            if (x.tagName == tag) out.add(x)
            var n: Node? = x.firstChild
            while (n != null) {
                if (n is Element) walk(n)
                n = n.nextSibling
            }
        }
        walk(e)
        return out
    }

    /** `e.get(name)`: null when the attribute is missing. */
    fun get(e: Element, name: String): String? = e.getAttributeNode(name)?.value
}
