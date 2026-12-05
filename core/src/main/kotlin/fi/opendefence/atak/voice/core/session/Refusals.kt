package fi.opendefence.atak.voice.core.session

import fi.opendefence.atak.voice.core.Audit
import fi.opendefence.atak.voice.core.Refusal
import fi.opendefence.atak.voice.core.log
import fi.opendefence.atak.voice.core.tls.BadServerName
import fi.opendefence.atak.voice.core.tls.NotTls13
import fi.opendefence.atak.voice.core.wire.Mumble
import java.io.IOException
import java.security.cert.CertPathBuilderException
import java.security.cert.CertPathValidatorException
import java.security.cert.CertificateException
import java.util.Locale
import javax.net.ssl.SSLHandshakeException

/**
 * The one place a failure becomes a [Refusal] (plan §5.3, §11.2, §11.6), and the one place that writes its
 * AUDIT line. The exception is `tls_rejected reason=no_anchor`, which `Tls.socketFactory` writes before it
 * throws. AUDIT lines name the kind of failure only: never a username, a callsign or key material.
 */
internal object Refusals {
    /** The longest server text kept, after escaping (plan §11.7). */
    const val SERVER_TEXT_MAX = 200

    // SunJSSE: "Received fatal alert: protocol_version"; BoringSSL (Conscrypt): "TLSV1_ALERT_PROTOCOL_VERSION".
    private val PROTOCOL_VERSION = Regex("(?i)protocol[_ ]version")

    /** A Reject from the server; AUDIT `server_refused type=<type>`. */
    fun of(reject: Mumble.Reject.RejectType): Refusal {
        log.log(Audit, "server_refused type=${reject.name}")
        return when (reject) {
            Mumble.Reject.RejectType.WrongUserPW -> Refusal.WRONG_USER_PW
            Mumble.Reject.RejectType.AuthenticatorFail -> Refusal.AUTHENTICATOR_FAIL
            Mumble.Reject.RejectType.WrongServerPW -> Refusal.WRONG_SERVER_PW
            Mumble.Reject.RejectType.ServerFull -> Refusal.SERVER_FULL
            Mumble.Reject.RejectType.NoCertificate -> Refusal.NO_IDENTITY
            else -> Refusal.OTHER_REJECT // None, WrongVersion, InvalidUsername, UsernameInUse
        }
    }

    /**
     * A failed dial, handshake or read, in this order:
     * - [NoServer] in the cause chain: the TCP connect failed; NO_SERVER, with a WARNING and no AUDIT line;
     * - a CertPathValidatorException or CertPathBuilderException in the cause chain: the chain reaches no
     *   anchor, or is expired; TLS, AUDIT `tls_rejected reason=anchor`;
     * - a handshake ended by a protocol_version alert: the server offers no TLS 1.3; TLS, reason=protocol;
     * - another CertificateException: the chain reaches an anchor but names another host or use; TLS,
     *   reason=host;
     * - [NotTls13]: a completed handshake that is not TLS 1.3; TLS, reason=protocol;
     * - [BadServerName]: a host that cannot be a TLS server name; TLS, reason=host;
     * - anything else (I/O error, EOF, timeout, oversized frame, any other SSLException): LINK_LOST, with a
     *   WARNING and no AUDIT line.
     */
    fun classify(e: IOException): Refusal {
        val chain = generateSequence<Throwable>(e) { it.cause }.take(MAX_CAUSES).toList()
        chain.firstOrNull { it is NoServer }?.let {
            log.warning("no voice server: ${it.cause?.javaClass?.simpleName}")
            return Refusal.NO_SERVER
        }
        val reason =
            when {
                chain.any { it is CertPathValidatorException || it is CertPathBuilderException } -> "anchor"
                chain.any { it is SSLHandshakeException && PROTOCOL_VERSION.containsMatchIn(it.message.orEmpty()) } -> "protocol"
                chain.any { it is CertificateException } -> "host"
                chain.any { it is NotTls13 } -> "protocol"
                chain.any { it is BadServerName } -> "host"
                else -> null
            }
        if (reason == null) {
            log.warning("link lost: ${e.javaClass.simpleName}: ${e.message}")
            return Refusal.LINK_LOST
        }
        log.log(Audit, "tls_rejected reason=$reason")
        return Refusal.TLS
    }

    /**
     * UserRemove for our own session; AUDIT `kicked`. The server's reason goes only to the user, cleaned: it is
     * free text and can name the username or callsign (PV identity.py at 841f2da), so no AUDIT line carries it.
     */
    fun kicked(): Refusal {
        log.log(Audit, "kicked")
        return Refusal.KICKED
    }

    /**
     * The `dial` supplier or `Tls.socketFactory` threw: no p12, no valid key, a refused CN, a blank device UID
     * or no anchor. A WARNING names the exception's type only, never its message; `Tls` wrote any `no_anchor`
     * AUDIT line itself.
     */
    fun identity(e: Exception): Refusal {
        log.warning("no voice identity: ${e.javaClass.simpleName}")
        return Refusal.NO_IDENTITY
    }

    /**
     * Server text made safe to show and log: control, format, separator and lone surrogate characters become
     * `\uXXXX`, and the result is cut to [SERVER_TEXT_MAX] characters, ending in "…" when cut.
     */
    fun clean(text: String): String {
        val out = StringBuilder()
        var kept = 0 // the length before the last code point, whose escape may be the one that overflows
        var i = 0
        while (i < text.length && out.length <= SERVER_TEXT_MAX) {
            kept = out.length
            val cp = text.codePointAt(i)
            if (unsafe(cp)) out.append("\\u%04x".format(Locale.ROOT, cp)) else out.appendCodePoint(cp)
            i += Character.charCount(cp)
        }
        if (out.length <= SERVER_TEXT_MAX) return out.toString()
        val cut = minOf(kept, SERVER_TEXT_MAX - 1) // drop an overflowing escape whole; keep a place for the ellipsis
        out.setLength(if (Character.isHighSurrogate(out[cut - 1])) cut - 1 else cut) // never half a pair
        return out.append('…').toString()
    }

    private fun unsafe(cp: Int): Boolean =
        when (Character.getType(cp).toByte()) {
            Character.CONTROL,
            Character.FORMAT, // includes the bidirectional overrides
            Character.LINE_SEPARATOR,
            Character.PARAGRAPH_SEPARATOR,
            Character.SURROGATE, // a lone half of a pair
            -> true

            else -> false
        }

    private const val MAX_CAUSES = 16 // a cause chain is short; this bounds a cyclic one
}
