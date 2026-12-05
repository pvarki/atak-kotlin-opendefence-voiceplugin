package fi.opendefence.atak.voice

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** Which TAK server's voice is used, from ATAK's servers and the stored choice, and when a server is an import. */
class ServerChoiceTest {
    private val a = AtakServer(TakServer("tak.a.fi", 8089), "A", true)
    private val b = AtakServer(TakServer("tak.b.fi", 8089), "B", true)
    private val plain = AtakServer(TakServer("10.0.0.5", 8089), "Plain", true)

    private fun AtakServer.off() = copy(connected = false)

    @Test
    fun `nothing configured is no server`() {
        assertEquals(Pick.NoServer, pickServer(emptyList(), null))
    }

    @Test
    fun `only a server that is not connected is no server`() {
        assertEquals(Pick.NoServer, pickServer(listOf(plain.off()), null))
        assertEquals(Pick.NoServer, pickServer(listOf(a.off(), b.off()), null))
        assertEquals(Pick.NoServer, pickServer(listOf(a.off(), b.off(), plain.off()), a.server))
    }

    @Test
    fun `only a connected server without tak in its name is no voice`() {
        assertEquals(Pick.NoVoice, pickServer(listOf(plain), null))
    }

    @Test
    fun `a Deploy App server not connected beside a connected other kind is no voice`() {
        assertEquals(Pick.NoVoice, pickServer(listOf(a.off(), plain), null))
        assertEquals(Pick.NoVoice, pickServer(listOf(plain, a.off()), a.server))
    }

    @Test
    fun `one connected Deploy App server is used, beside another kind or not`() {
        assertEquals(Pick.Use(a), pickServer(listOf(a), null))
        assertEquals(Pick.Use(a), pickServer(listOf(plain, a), null))
        assertEquals(Pick.Use(a), pickServer(listOf(a, plain), null))
        assertEquals(Pick.Use(a), pickServer(listOf(a, b.off()), null))
    }

    @Test
    fun `two connected and no choice use the first in ATAK's order`() {
        assertEquals(Pick.Use(a), pickServer(listOf(a, b), null))
        assertEquals(Pick.Use(b), pickServer(listOf(b, a), null))
        assertEquals(Pick.Use(a), pickServer(listOf(plain, a, b), null))
    }

    @Test
    fun `a chosen server is used while connected`() {
        assertEquals(Pick.Use(b), pickServer(listOf(a, b), b.server))
        assertEquals(Pick.Use(a), pickServer(listOf(a, b), a.server))
    }

    @Test
    fun `a chosen server that is not connected is not waited for, another connected one is used`() {
        assertEquals(Pick.Use(a), pickServer(listOf(a, b.off()), b.server))
        assertEquals(Pick.Use(a), pickServer(listOf(b.off(), a), b.server))
    }

    @Test
    fun `a choice ATAK no longer has is as if none, and the first connected one is used`() {
        assertEquals(Pick.Use(a), pickServer(listOf(a, b), TakServer("tak.c.fi", 8089)))
        assertEquals(Pick.Use(a), pickServer(listOf(a), TakServer("tak.c.fi", 8089)))
    }

    @Test
    fun `a choice with the same host and another port is not matched`() {
        assertEquals(Pick.Use(a), pickServer(listOf(a, b), TakServer("tak.b.fi", 8443)))
    }

    @Test
    fun `a choice that is not a Deploy App server is not matched`() {
        assertEquals(Pick.Use(a), pickServer(listOf(plain, a), plain.server))
    }

    @Test
    fun `the server can be changed with two or more Deploy App servers connected`() {
        assertTrue(serverChoosable(listOf(a, b)))
        assertTrue(serverChoosable(listOf(plain, a, b)))
        assertTrue(serverChoosable(listOf(a, b, plain.off())))
    }

    @Test
    fun `the server cannot be changed with fewer than two Deploy App servers connected`() {
        assertFalse(serverChoosable(emptyList()))
        assertFalse(serverChoosable(listOf(a)))
        assertFalse(serverChoosable(listOf(plain, a)))
        assertFalse(serverChoosable(listOf(a, b.off())), "two configured, one connected")
        assertFalse(serverChoosable(listOf(a.off(), b.off())))
    }

    @Test
    fun `the question offers only connected Deploy App servers`() {
        assertEquals(listOf(a, b.off()), deployServers(listOf(plain, a, b.off())))
        assertEquals(listOf(a), offeredServers(listOf(plain, a, b.off())))
    }

    @Test
    fun `a server's key is its host in lower case and its port`() {
        assertEquals("tak.a.fi:8089", serverKey(TakServer("TAK.A.fi", 8089)))
        assertEquals("tak.a.fi:8443", serverKey(TakServer("tak.a.fi", 8443)))
    }

    @Test
    fun `the first servers a device shows are no import`() {
        assertEquals(emptySet(), importedKeys(emptySet(), listOf(a, b)))
        assertEquals(emptySet(), importedKeys(emptySet(), emptyList()))
    }

    @Test
    fun `servers all known are no import`() {
        assertEquals(emptySet(), importedKeys(setOf(serverKey(a.server), serverKey(b.server)), listOf(a, b)))
        assertEquals(emptySet(), importedKeys(setOf(serverKey(a.server), serverKey(b.server)), listOf(a)), "one fewer")
        assertEquals(emptySet(), importedKeys(setOf(serverKey(a.server)), listOf(a.off())), "known and not connected")
    }

    @Test
    fun `a new Deploy App server is an import, connected or not`() {
        assertEquals(setOf(serverKey(b.server)), importedKeys(setOf(serverKey(a.server)), listOf(a, b)))
        assertEquals(setOf(serverKey(b.server)), importedKeys(setOf(serverKey(a.server)), listOf(a, b.off())))
    }

    @Test
    fun `a new server of another kind is no import`() {
        assertEquals(emptySet(), importedKeys(setOf(serverKey(a.server)), listOf(a, plain)))
    }

    @Test
    fun `a known host on a new port is an import`() {
        val moved = AtakServer(TakServer("tak.a.fi", 8443), "A", true)
        assertEquals(setOf("tak.a.fi:8443"), importedKeys(setOf(serverKey(a.server)), listOf(a, moved)))
        assertEquals(setOf("tak.a.fi:8443"), importedKeys(setOf(serverKey(a.server)), listOf(moved)))
    }

    @Test
    fun `a known host in another case is no import`() {
        val upper = AtakServer(TakServer("TAK.A.FI", 8089), "A", true)
        assertEquals(emptySet(), importedKeys(setOf(serverKey(a.server)), listOf(upper)))
    }

    @Test
    fun `the question shows by itself only once the import and another Deploy App server are connected`() {
        val c = AtakServer(TakServer("tak.c.fi", 8089), "C", true)
        val askFor = setOf(serverKey(c.server))
        assertFalse(askNow(askFor, listOf(a, b, c.off())), "the import is still connecting")
        assertTrue(askNow(askFor, listOf(a, b, c)))
        assertTrue(askNow(askFor, listOf(a.off(), b, c)), "one other connected is a choice")
        assertFalse(askNow(askFor, listOf(a.off(), b.off(), c)), "the import alone is no choice")
        assertFalse(askNow(emptySet(), listOf(a, b, c)), "no import, no question")
    }

    @Test
    fun `a choice and a server match whatever the case of the host`() {
        val upper = TakServer("TAK.B.FI", 8089)
        assertTrue(sameServer(upper, b.server))
        assertFalse(sameServer(TakServer("tak.b.fi", 8443), b.server))
        assertEquals(Pick.Use(b), pickServer(listOf(a, b), upper))
    }
}
