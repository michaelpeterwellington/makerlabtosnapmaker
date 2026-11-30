package com.u1bridge.app

import com.u1bridge.app.printer.PrinterAddress
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class PrinterAddressTest {
    private fun p(s: String) = PrinterAddress.parse(s)!!

    @Test
    fun bareIpGetsHttpAndPort7125() {
        val a = p("192.168.1.50")
        assertEquals("http://192.168.1.50:7125", a.httpBase)
        assertEquals("ws://192.168.1.50:7125/websocket", a.wsUrl)
        assertEquals("http://100.101.12.7:7125", p(" 100.101.12.7 ").httpBase)
        assertEquals("http://u1:7125", p("u1").httpBase)
    }

    @Test
    fun hostWithPort() {
        val a = p("192.168.1.50:8080")
        assertEquals("http://192.168.1.50:8080", a.httpBase)
        assertEquals("ws://192.168.1.50:8080/websocket", a.wsUrl)
        assertEquals("http://[fd7a:115c::1]:7125", p("[fd7a:115c::1]:7125").httpBase)
    }

    @Test
    fun httpUrl() {
        val a = p("http://192.168.1.50:7125")
        assertEquals("http://192.168.1.50:7125", a.httpBase)
        assertEquals("ws://192.168.1.50:7125/websocket", a.wsUrl)
        assertEquals("http://lava", p("http://lava").httpBase) // URL without port → scheme default (80)
        assertEquals(80, p("http://lava").port)
    }

    @Test
    fun httpsUrl() {
        val a = p("https://fakeu1-production.up.railway.app")
        assertTrue(a.secure)
        assertEquals(443, a.port)
        assertEquals("https://fakeu1-production.up.railway.app", a.httpBase)
        assertEquals("wss://fakeu1-production.up.railway.app/websocket", a.wsUrl)
        assertEquals("wss://fake.example:8443/websocket", p("https://fake.example:8443").wsUrl)
    }

    @Test
    fun trailingSlashAndPathAreDropped() {
        assertEquals("https://fakeu1-production.up.railway.app", p("https://fakeu1-production.up.railway.app/").httpBase)
        assertEquals("http://192.168.1.50:7125", p("http://192.168.1.50:7125/").httpBase)
        assertEquals("http://192.168.1.50:7125", p("192.168.1.50/").httpBase)
        assertEquals("https://x.example", p("HTTPS://X.example/server/info?x=1").httpBase)
    }

    @Test
    fun customDefaultPortAppliesToBareHostsOnly() {
        assertEquals(7200, PrinterAddress.parse("192.168.1.50", 7200)!!.port)
        assertEquals(443, PrinterAddress.parse("https://x.example", 7200)!!.port)
    }

    @Test
    fun rejectsJunk() {
        assertNull(PrinterAddress.parse(""))
        assertNull(PrinterAddress.parse("ftp://printer"))
        assertNull(PrinterAddress.parse("printer:notaport"))
        assertNull(PrinterAddress.parse("printer:99999"))
        assertNull(PrinterAddress.parse("bad host"))
        assertNull(PrinterAddress.parse("https://"))
    }

    @Test
    fun privateHosts() {
        listOf("192.168.1.50", "10.0.0.2", "172.20.1.1", "100.101.12.7", "127.0.0.1", "u1", "lava.local",
            "u1.tail1234.ts.net", "fd7a:115c:a1e0::1").forEach { assertTrue(it, PrinterAddress.isPrivateHost(it)) }
        listOf("8.8.8.8", "100.128.0.1", "172.32.0.1", "fakeu1-production.up.railway.app", "example.com")
            .forEach { assertFalse(it, PrinterAddress.isPrivateHost(it)) }
    }
}
