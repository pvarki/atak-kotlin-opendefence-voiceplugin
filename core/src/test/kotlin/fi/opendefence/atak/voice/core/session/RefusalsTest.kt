package fi.opendefence.atak.voice.core.session

import fi.opendefence.atak.voice.core.Refusal
import fi.opendefence.atak.voice.core.Retry
import fi.opendefence.atak.voice.core.audits
import fi.opendefence.atak.voice.core.fixtures.TestCa
import fi.opendefence.atak.voice.core.logging
import fi.opendefence.atak.voice.core.tls.BadServerName
import fi.opendefence.atak.voice.core.tls.Dial
import fi.opendefence.atak.voice.core.tls.NotTls13
import fi.opendefence.atak.voice.core.tls.Tls
import fi.opendefence.atak.voice.core.warnings
import fi.opendefence.atak.voice.core.wire.Mumble.Reject.RejectType
import java.io.EOFException
import java.io.IOException
import java.net.ConnectException
import java.net.SocketException
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import java.security.GeneralSecurityException
import java.security.cert.CertPathBuilderException
import java.security.cert.CertPathValidatorException
import java.security.cert.CertificateException
import java.security.cert.CertificateExpiredException
import javax.net.ssl.SSLException
import javax.net.ssl.SSLHandshakeException
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** Plan §5.3, §11.2 and §11.6: each failure becomes one Refusal, with one tier and at most one AUDIT line. */
class RefusalsTest {
    private fun handshake(
        message: String,
        cause: Throwable? = null,
    ) = SSLHandshakeException(message).apply { cause?.let { initCause(it) } }

    private fun classified(e: IOException): Triple<Refusal, List<String>, List<String>> {
        val (refusal, records) = logging { Refusals.classify(e) }
        return Triple(refusal, audits(records), warnings(records))
    }

    @Test
    fun `every reject type maps to its refusal and tier, with one audit line naming the type`() {
        val expected =
            mapOf(
                RejectType.None to (Refusal.OTHER_REJECT to Retry.NORMAL),
                RejectType.WrongVersion to (Refusal.OTHER_REJECT to Retry.NORMAL),
                RejectType.InvalidUsername to (Refusal.OTHER_REJECT to Retry.NORMAL),
                RejectType.UsernameInUse to (Refusal.OTHER_REJECT to Retry.NORMAL),
                RejectType.WrongUserPW to (Refusal.WRONG_USER_PW to Retry.LONG),
                RejectType.WrongServerPW to (Refusal.WRONG_SERVER_PW to Retry.NORMAL),
                RejectType.ServerFull to (Refusal.SERVER_FULL to Retry.NORMAL),
                RejectType.NoCertificate to (Refusal.NO_IDENTITY to Retry.STOP),
                RejectType.AuthenticatorFail to (Refusal.AUTHENTICATOR_FAIL to Retry.SHORT),
            )
        assertEquals(RejectType.entries.toSet(), expected.keys)
        for ((type, outcome) in expected) {
            val (refusal, records) = logging { Refusals.of(type) }
            assertEquals(outcome, refusal to refusal.retry, type.name)
            assertEquals(listOf("server_refused type=${type.name}"), audits(records))
        }
    }

    @Test
    fun `a chain that reaches no anchor is a TLS refusal for the anchor, whatever else is in the chain`() {
        val validator = CertPathValidatorException("Path does not chain with any of the trust anchors")
        val builder = CertPathBuilderException("unable to find valid certification path")
        for (e in listOf(
            handshake("PKIX path validation failed", CertificateException(validator)),
            handshake("PKIX path building failed", builder),
            SSLException("wrapped", handshake("x", CertificateExpiredException("expired").initCause(validator))),
        )) {
            val (refusal, audit, _) = classified(e)
            assertEquals(Refusal.TLS, refusal)
            assertEquals(listOf("tls_rejected reason=anchor"), audit)
        }
    }

    @Test
    fun `a server that offers no TLS 1_3 is a TLS refusal for the protocol, in the JSSE and BoringSSL forms`() {
        for (message in listOf("Received fatal alert: protocol_version", "error:10000410:SSL routines:TLSV1_ALERT_PROTOCOL_VERSION")) {
            assertEquals(
                Refusal.TLS to listOf("tls_rejected reason=protocol"),
                classified(handshake(message)).let { it.first to it.second },
            )
        }
    }

    @Test
    fun `a protocol_version message outside a handshake failure is a lost link`() {
        val (refusal, audit, _) = classified(SSLException("Received fatal alert: protocol_version"))
        assertEquals(Refusal.LINK_LOST, refusal)
        assertEquals(emptyList(), audit)
    }

    @Test
    fun `another certificate failure is a TLS refusal for the host`() {
        val e = handshake("No subject alternative names matching IP address 127.0.0.1 found", CertificateException("no SAN"))
        val (refusal, audit, _) = classified(e)
        assertEquals(Refusal.TLS, refusal)
        assertEquals(listOf("tls_rejected reason=host"), audit)
    }

    @Test
    fun `a completed session that is not TLS 1_3 is a TLS refusal for the protocol`() {
        assertEquals(Refusal.TLS to listOf("tls_rejected reason=protocol"), classified(NotTls13()).let { it.first to it.second })
    }

    @Test
    fun `a host that cannot be a server name is a TLS refusal for the host`() {
        val e = BadServerName(IllegalArgumentException("bad"))
        assertEquals(Refusal.TLS to listOf("tls_rejected reason=host"), classified(e).let { it.first to it.second })
    }

    @Test
    fun `every other failure is a lost link, with a warning and no audit line`() {
        for (e in listOf(
            SocketException("Connection reset"),
            EOFException(),
            SocketTimeoutException("Read timed out"),
            SSLException("Received fatal alert: certificate_required"), // the client key refused on the first read
            handshake("Remote host terminated the handshake", EOFException()),
            IOException(IllegalStateException("not TLS")),
        )) {
            val (refusal, audit, warning) = classified(e)
            assertEquals(Refusal.LINK_LOST, refusal, "$e")
            assertEquals(emptyList(), audit, "$e")
            assertEquals(1, warning.size, "$e")
        }
    }

    @Test
    fun `a failed TCP connect is no server, with a warning and no audit line`() {
        for (cause in listOf(
            UnknownHostException("mumble.example"),
            ConnectException("refused"),
            SocketTimeoutException("connect timed out"),
        )) {
            val (refusal, audit, warning) = classified(NoServer(cause))
            assertEquals(Refusal.NO_SERVER, refusal, "$cause")
            assertEquals(Retry.NORMAL, refusal.retry)
            assertEquals(emptyList(), audit, "$cause")
            assertEquals(listOf("no voice server: ${cause.javaClass.simpleName}"), warning)
        }
    }

    @Test
    fun `a refused connect that is not wrapped stays a lost link`() {
        val (refusal, audit, warning) = classified(ConnectException("refused"))
        assertEquals(Refusal.LINK_LOST, refusal)
        assertEquals(emptyList(), audit)
        assertEquals(1, warning.size)
    }

    @Test
    fun `an audit line never carries the exception's text`() {
        val e = handshake("CN=Alpha---a3f8b2VS1 refused", CertificateException("CN=Alpha"))
        val (_, audit, _) = classified(e)
        assertTrue(audit.none { "Alpha" in it }, "$audit")
    }

    @Test
    fun `a kick is audited without the server's text`() {
        val (refusal, records) = logging { Refusals.kicked() }
        assertEquals(Refusal.KICKED, refusal)
        assertEquals(Retry.LONG, refusal.retry)
        assertEquals(listOf("kicked"), audits(records))
    }

    @Test
    fun `a throwing dial or socket factory is no identity, with no audit line of its own`() {
        val (refusal, records) = logging { Refusals.identity(IllegalArgumentException("CN ends in -")) }
        assertEquals(Refusal.NO_IDENTITY, refusal)
        assertEquals(Retry.STOP, refusal.retry)
        assertEquals(emptyList(), audits(records))
        assertEquals(listOf("no voice identity: IllegalArgumentException"), warnings(records))
    }

    @Test
    fun `an empty anchor set throws in the socket factory, which Tls alone audits`() {
        val ca = TestCa.root()
        val (refusal, records) =
            logging {
                val e = assertFailsWith<GeneralSecurityException> { Tls.socketFactory(Dial(ca.client("Alpha"), emptySet(), "Alpha---x")) }
                Refusals.identity(e)
            }
        assertEquals(Refusal.NO_IDENTITY, refusal)
        assertEquals(listOf("tls_rejected reason=no_anchor"), audits(records))
    }

    @Test
    fun `clean escapes control, format and separator characters and keeps the rest`() {
        assertEquals("Revoked in Deploy App", Refusals.clean("Revoked in Deploy App"))
        assertEquals("a\\u0000b\\u001bc\\u007fd", Refusals.clean("a\u0000b\u001bc\u007fd"))
        assertEquals("x\\u202ey\\u2028z\\u200bw", Refusals.clean("x\u202ey\u2028z\u200bw"))
        assertEquals("<b>Ääkköset</b> \uD83D\uDCE1", Refusals.clean("<b>Ääkköset</b> \uD83D\uDCE1"))
        assertEquals("lone \\ud83d", Refusals.clean("lone \uD83D"))
    }

    @Test
    fun `clean cuts to the maximum, ending in an ellipsis, and never splits a pair`() {
        val max = Refusals.SERVER_TEXT_MAX
        assertEquals("a".repeat(max), Refusals.clean("a".repeat(max)))
        val cut = Refusals.clean("a".repeat(max + 1))
        assertEquals(max, cut.length)
        assertTrue(cut.endsWith("…"))
        val escapes = Refusals.clean("\u0007".repeat(max))
        assertEquals("\\u0007".repeat(33) + "…", escapes, "the 34th escape would pass $max: left out whole")
        val pairs = Refusals.clean("aa" + "\uD83D\uDCE1".repeat(max))
        assertTrue(pairs.length <= max)
        assertFalse(Character.isHighSurrogate(pairs[pairs.length - 2]), "split a surrogate pair")
    }
}
