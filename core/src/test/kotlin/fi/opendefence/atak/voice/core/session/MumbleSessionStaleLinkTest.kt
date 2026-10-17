// SPDX-License-Identifier: Apache-2.0
// Derived from TAK-XVoice app/src/test/java/com/atakmap/android/xv/transport/mumble/MumbleSessionStaleLinkTest.kt at odvoice-port-base (f0209df), Copyright 2026 XV contributors; modified by OpenDefence.
package fi.opendefence.atak.voice.core.session

import fi.opendefence.atak.voice.core.Refusal
import fi.opendefence.atak.voice.core.fixtures.LoopbackServer
import fi.opendefence.atak.voice.core.sync
import fi.opendefence.atak.voice.core.wire.Mumble
import fi.opendefence.atak.voice.core.wire.MumbleMessageType
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue

/**
 * Dead-link detection. XVoice ran a watchdog thread beside an SO_TIMEOUT; v1 keeps one read timeout (plan §3.1),
 * so this suite is rewritten against a real link with a short timeout instead of a fake clock and test seams.
 */
class MumbleSessionStaleLinkTest {
    private val rig = SessionRig(readTimeoutMs = SHORT_MS)

    @AfterTest
    fun close() = rig.close()

    @Test
    fun `the link timings keep 2 pings inside the read timeout, and at most 3`() {
        assertEquals(18_000, MumbleSession.READ_TIMEOUT_MS)
        assertEquals(8_000L, MumbleSession.PING_MS)
        assertEquals(10_000, MumbleSession.CONNECT_TIMEOUT_MS)
        assertTrue(MumbleSession.READ_TIMEOUT_MS > 2 * MumbleSession.PING_MS, "one missed ping must not end the link")
        assertTrue(MumbleSession.READ_TIMEOUT_MS <= 3 * MumbleSession.PING_MS, "a dead link must end within 3 pings")
    }

    @Test
    fun `a link silent for the read timeout ends as lost`() {
        val started = System.nanoTime()
        val (session, peer) = rig.secured()
        assertEquals(Refusal.LINK_LOST, assertIs<Event.Ended>(rig.next()).refusal)
        val ms = (System.nanoTime() - started) / 1_000_000
        assertTrue(ms >= SHORT_MS - 50, "ended after $ms ms")
        rig.assertExits(session)
        assertTrue(peer.awaitGone())
    }

    @Test
    fun `the read timeout bounds the handshake against a host that never speaks TLS`() {
        val silent = rig.using(LoopbackServer.silent()) // its own idle timeout closes after 5 s
        val started = System.nanoTime()
        val session = rig.session(silent.port).apply { start() }
        assertEquals(Refusal.LINK_LOST, assertIs<Event.Ended>(rig.next(HANDSHAKE_BOUND_MS)).refusal)
        val ms = (System.nanoTime() - started) / 1_000_000
        assertTrue(ms >= SHORT_MS - 50, "ended after $ms ms")
        rig.assertExits(session)
    }

    @Test
    fun `the handshake keeps the default bound, and the sync sets the session's own`() {
        SessionRig(readTimeoutMs = 45_000).use { long ->
            val (session, peer) = long.secured()
            assertEquals(MumbleSession.READ_TIMEOUT_MS, session.socketTimeoutMs, "until ServerSync")
            peer.send(MumbleMessageType.SERVER_SYNC, sync(42))
            assertIs<Event.Synced>(long.next())
            assertEquals(45_000, session.socketTimeoutMs, "from the sync on")
        }
    }

    @Test
    fun `the timeout counts silence, not age, so a link with traffic stays up`() {
        val (_, peer) = rig.secured()
        repeat(7) {
            Thread.sleep(SHORT_MS / 3L)
            peer.send(MumbleMessageType.PING, Mumble.Ping.getDefaultInstance())
        }
        rig.assertQuiet(SHORT_MS / 3L) // over two read timeouts of life
    }

    private companion object {
        const val SHORT_MS = 800 // still above a cold first handshake
        const val HANDSHAKE_BOUND_MS = 3_000L // well before the silent server gives up
    }
}
