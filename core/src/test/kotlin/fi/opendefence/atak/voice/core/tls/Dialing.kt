// SPDX-License-Identifier: Apache-2.0
package fi.opendefence.atak.voice.core.tls

import fi.opendefence.atak.voice.core.fixtures.LoopbackServer
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket
import java.security.cert.CertPathBuilderException
import java.security.cert.CertPathValidatorException
import java.security.cert.CertificateException
import java.util.logging.Handler
import java.util.logging.LogRecord
import java.util.logging.Logger
import javax.net.ssl.SSLSocket
import javax.net.ssl.SSLSocketFactory
import kotlin.test.assertTrue

/** The name the test servers' certificates carry; dials go to the loopback address under this name. */
internal const val HOST = "voice.test"

/** Short: every server is local. */
internal const val TIMEOUT_MS = 2_000

/**
 * Dials [port] on the loopback address as [host], the way the session does (plan §11.4): a plain socket
 * connected with a timeout, then layered TLS under the read timeout, hardened before the handshake and
 * checked for TLS 1.3 after it. Reads the server's greeting, because TLS 1.3 reports a refused client
 * certificate only on the first read.
 */
internal fun dial(
    factory: SSLSocketFactory,
    port: Int,
    host: String = HOST,
    timeoutMs: Int = TIMEOUT_MS,
): SSLSocket {
    val raw = Socket()
    try {
        raw.connect(InetSocketAddress(InetAddress.getLoopbackAddress(), port), timeoutMs)
        raw.soTimeout = timeoutMs
        val socket = factory.createSocket(raw, host, port, true) as SSLSocket
        Tls.harden(socket, host)
        socket.startHandshake()
        Tls.requireTls13(socket)
        check(socket.inputStream.read() == LoopbackServer.GREETING) { "no greeting" }
        return socket
    } catch (e: Exception) {
        raw.close()
        throw e
    }
}

/** The causes of [e], [e] first. */
internal fun causes(e: Throwable): List<Throwable> = generateSequence(e) { it.cause }.toList()

/** Refused because the chain reaches no anchor. */
internal fun assertChainRefused(e: Throwable) {
    assertTrue(
        causes(e).any { it is CertPathValidatorException || it is CertPathBuilderException },
        "not a chain refusal: ${causes(e)}",
    )
}

/** Refused because the chain reaches an anchor but fails the name or use check. */
internal fun assertHostRefused(e: Throwable) {
    val chain = causes(e)
    assertTrue(chain.any { it is CertificateException }, "not a certificate refusal: $chain")
    assertTrue(chain.none { it is CertPathValidatorException || it is CertPathBuilderException }, "a chain refusal: $chain")
}

/** Runs [block] with a handler on the ODVoice logger and returns what it recorded. */
internal fun recordingLog(block: () -> Unit): List<LogRecord> {
    val records = mutableListOf<LogRecord>()
    val handler =
        object : Handler() {
            override fun publish(record: LogRecord) {
                records += record
            }

            override fun flush() = Unit

            override fun close() = Unit
        }
    val logger = Logger.getLogger("ODVoice")
    logger.addHandler(handler)
    try {
        block()
    } finally {
        logger.removeHandler(handler)
    }
    return records
}
