// SPDX-License-Identifier: Apache-2.0
package fi.opendefence.atak.voice.core.session

import fi.opendefence.atak.voice.core.Refusal
import fi.opendefence.atak.voice.core.audits
import fi.opendefence.atak.voice.core.fixtures.FakeMurmur
import fi.opendefence.atak.voice.core.fixtures.LoopbackServer
import fi.opendefence.atak.voice.core.fixtures.TestCa
import fi.opendefence.atak.voice.core.logged
import fi.opendefence.atak.voice.core.reject
import fi.opendefence.atak.voice.core.sync
import fi.opendefence.atak.voice.core.userRemove
import fi.opendefence.atak.voice.core.wire.Mumble
import fi.opendefence.atak.voice.core.wire.MumbleMessageType
import java.security.KeyStore
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * How a session ends (plan §5.3, §11.4, §11.6), over the S4 fixtures on SunJSSE: the refusal it posts and the
 * AUDIT lines it writes. S8 repeats the TLS cases on a device.
 */
class MumbleSessionRefusalTest {
    private val rig = SessionRig()

    @AfterTest
    fun close() = rig.close()

    // A session against a server presenting [identity], to its end; returns the end and the AUDIT lines.
    private fun endAgainst(
        identity: KeyStore.PrivateKeyEntry,
        protocols: List<String> = listOf("TLSv1.3"),
    ): Pair<Event.Ended, List<String>> {
        val server = rig.using(FakeMurmur.start(identity, setOf(rig.ca.cert), protocols))
        lateinit var ended: Event.Ended
        val records =
            logged {
                rig.session(server.port).start()
                ended = assertIs<Event.Ended>(rig.next())
            }
        return ended to audits(records)
    }

    @Test
    fun `a server from another CA is a TLS refusal for the anchor`() {
        val (ended, audit) = endAgainst(TestCa.root("Public CA").server(HOST))
        assertEquals(Refusal.TLS, ended.refusal)
        assertEquals(listOf("tls_rejected reason=anchor"), audit)
        rig.assertQuiet()
    }

    @Test
    fun `an expired server certificate is a TLS refusal for the anchor`() {
        val expired = rig.ca.server(HOST, TestCa.hoursFromNow(-48), TestCa.hoursFromNow(-24))
        assertEquals(Refusal.TLS to listOf("tls_rejected reason=anchor"), endAgainst(expired).let { it.first.refusal to it.second })
    }

    @Test
    fun `a certificate for another host is a TLS refusal for the host`() {
        val (ended, audit) = endAgainst(rig.ca.server("127.0.0.2"))
        assertEquals(Refusal.TLS, ended.refusal)
        assertEquals(listOf("tls_rejected reason=host"), audit)
    }

    @Test
    fun `a server that offers only TLS 1_2 is a TLS refusal for the protocol`() {
        val (ended, audit) = endAgainst(rig.ca.server(HOST), protocols = listOf("TLSv1.2"))
        assertEquals(Refusal.TLS, ended.refusal)
        assertEquals(listOf("tls_rejected reason=protocol"), audit)
    }

    @Test
    fun `a close mid-handshake is a lost link, with no audit line`() {
        val server = rig.using(LoopbackServer.closingMidHandshake())
        lateinit var ended: Event.Ended
        val records =
            logged {
                rig.session(server.port).start()
                ended = assertIs<Event.Ended>(rig.next())
            }
        assertEquals(Refusal.LINK_LOST, ended.refusal)
        assertEquals(emptyList(), audits(records))
    }

    @Test
    fun `a reject ends the session with its refusal and the cleaned reason, and closes the socket`() {
        val (session, peer) = rig.secured()
        lateinit var ended: Event.Ended
        val records =
            logged {
                peer.send(MumbleMessageType.REJECT, reject(Mumble.Reject.RejectType.WrongUserPW, "revoked\u0007"))
                ended = assertIs<Event.Ended>(rig.next())
            }
        assertEquals(Refusal.WRONG_USER_PW, ended.refusal)
        assertEquals("revoked\\u0007", ended.serverText)
        assertEquals(listOf("server_refused type=WrongUserPW"), audits(records))
        rig.assertClosedBeforeEnded()
        assertTrue(peer.awaitGone(), "the socket stayed open")
        rig.assertExits(session)
    }

    @Test
    fun `a reject without a reason has no server text`() {
        val (_, peer) = rig.secured()
        peer.send(MumbleMessageType.REJECT, reject(Mumble.Reject.RejectType.ServerFull))
        val ended = assertIs<Event.Ended>(rig.next())
        assertEquals(Refusal.SERVER_FULL, ended.refusal)
        assertNull(ended.serverText)
    }

    @Test
    fun `our own removal is a kick with the server's reason for the user only, and another user's is a message`() {
        val (_, peer) = rig.secured()
        peer.send(MumbleMessageType.USER_REMOVE, userRemove(5, "before sync")) // our session is not known yet
        assertEquals(5, rig.message<Mumble.UserRemove>().session)
        peer.send(MumbleMessageType.SERVER_SYNC, sync(5))
        assertIs<Event.Synced>(rig.next())
        peer.send(MumbleMessageType.USER_REMOVE, userRemove(6))
        assertEquals(6, rig.message<Mumble.UserRemove>().session)
        lateinit var ended: Event.Ended
        val records =
            logged {
                peer.send(MumbleMessageType.USER_REMOVE, userRemove(5, "username 'Alpha' does not match certificate CN 'Bravo'"))
                ended = assertIs<Event.Ended>(rig.next())
            }
        assertEquals(Refusal.KICKED, ended.refusal)
        assertEquals("username 'Alpha' does not match certificate CN 'Bravo'", ended.serverText)
        assertEquals(listOf("kicked"), audits(records), "the server's text names the user")
        rig.assertClosedBeforeEnded()
        assertTrue(peer.awaitGone())
    }

    @Test
    fun `a kick without a reason has no server text`() {
        val (_, peer) = rig.secured()
        peer.send(MumbleMessageType.SERVER_SYNC, sync(9))
        assertIs<Event.Synced>(rig.next())
        peer.send(MumbleMessageType.USER_REMOVE, userRemove(9))
        val ended = assertIs<Event.Ended>(rig.next())
        assertEquals(Refusal.KICKED, ended.refusal)
        assertNull(ended.serverText)
    }

    @Test
    fun `a session closed by its owner classifies nothing and writes no line`() {
        val (session, _) = rig.secured()
        val records =
            logged {
                session.close()
                rig.assertExits(session)
            }
        assertEquals(emptyList(), records.map { it.message })
        rig.assertQuiet()
    }
}
