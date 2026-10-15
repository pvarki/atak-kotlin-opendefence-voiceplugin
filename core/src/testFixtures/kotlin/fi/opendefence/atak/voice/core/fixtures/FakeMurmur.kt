// SPDX-License-Identifier: Apache-2.0
package fi.opendefence.atak.voice.core.fixtures

import com.google.protobuf.MessageLite
import fi.opendefence.atak.voice.core.wire.MumbleMessageType
import java.io.Closeable
import java.io.DataInputStream
import java.io.IOException
import java.io.OutputStream
import java.nio.ByteBuffer
import java.security.KeyStore
import java.security.cert.X509Certificate
import java.util.concurrent.CountDownLatch
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import javax.net.ssl.SSLSocket

/**
 * A scripted Murmur for tests (plan §11.8): a [LoopbackServer.tls] server that speaks Mumble's TCP framing
 * with the S3 wire layer and the protobuf classes, and nothing else. It has no Murmur logic: each test writes
 * what the server says and reads what the client sent. It serves one client at a time; [accept] hands over the
 * next one after its TLS handshake.
 */
class FakeMurmur private constructor(
    identity: KeyStore.PrivateKeyEntry,
    clientCa: Set<X509Certificate>,
    protocols: List<String>,
) : Closeable {
    /** One frame the client sent. */
    class Frame(
        val type: Int,
        val body: ByteArray,
    )

    /** One connected client, from the server's side. */
    class Peer internal constructor(
        private val socket: SSLSocket,
    ) {
        private val out: OutputStream = socket.outputStream
        private val frames = LinkedBlockingQueue<Frame>()
        private val gone = CountDownLatch(1)

        /** Sends [message] as one frame of [type]. */
        fun send(
            type: Int,
            message: MessageLite,
        ) = sendRaw(type, message.toByteArray())

        /** Sends [body] as one frame of [type], whatever it holds: a voice packet, or garbage. */
        fun sendRaw(
            type: Int,
            body: ByteArray,
        ) = write(MumbleMessageType.frame(type, body))

        /** Sends only a frame header that announces [length] bytes, and no body. */
        fun sendHeader(
            type: Int,
            length: Long,
        ) = write(
            ByteBuffer
                .allocate(Short.SIZE_BYTES + Int.SIZE_BYTES)
                .putShort(type.toShort())
                .putInt(length.toInt())
                .array(),
        )

        @Synchronized
        private fun write(bytes: ByteArray) {
            out.write(bytes)
            out.flush()
        }

        /** The next frame the client sent, waiting at most [timeoutMs]; null on a timeout. */
        fun next(timeoutMs: Long = WAIT_MS): Frame? = frames.poll(timeoutMs, TimeUnit.MILLISECONDS)

        /** The next frame of [type], skipping the client's pings unless [type] is a ping. Fails on a timeout. */
        fun expect(
            type: Int,
            timeoutMs: Long = WAIT_MS,
        ): Frame {
            while (true) {
                val frame = next(timeoutMs) ?: throw AssertionError("no frame of type $type within $timeoutMs ms")
                if (frame.type == MumbleMessageType.PING && type != MumbleMessageType.PING) continue
                check(frame.type == type) { "expected a frame of type $type, got ${frame.type}" }
                return frame
            }
        }

        /**
         * True once the client closed the connection, waiting at most [timeoutMs]. A quiet client is never
         * gone: the fake has no idle timeout, so only the client's close or the test's ends the connection.
         */
        fun awaitGone(timeoutMs: Long = GONE_MS): Boolean = gone.await(timeoutMs, TimeUnit.MILLISECONDS)

        /** Drops the connection without a word. */
        fun close() = socket.close()

        internal fun read() {
            val input = DataInputStream(socket.inputStream.buffered())
            try {
                while (true) {
                    val type = input.readUnsignedShort()
                    val length = input.readInt().toLong() and 0xFFFF_FFFFL
                    check(length <= MAX_FRAME) { "the client sent a frame of $length bytes" }
                    val body = ByteArray(length.toInt())
                    input.readFully(body)
                    frames += Frame(type, body)
                }
            } catch (_: IOException) {
                // the client went away, or the test closed the connection
            } finally {
                gone.countDown()
            }
        }
    }

    private val peers = LinkedBlockingQueue<Peer>()
    private val server =
        LoopbackServer.tls(identity, clientCa, protocols) { socket ->
            socket.soTimeout = 0 // no idle timeout: a quiet client must not look gone
            val peer = Peer(socket)
            peers += peer
            peer.read()
        }

    /** The port to dial on the loopback address. */
    val port: Int = server.port

    /** The next client after its TLS handshake, waiting at most [timeoutMs]. Fails on a timeout. */
    fun accept(timeoutMs: Long = WAIT_MS): Peer =
        peers.poll(timeoutMs, TimeUnit.MILLISECONDS) ?: throw AssertionError("no client within $timeoutMs ms")

    /** What the TLS server saw of the next connection, as [LoopbackServer.nextHandshake]. */
    fun nextHandshake(timeoutMs: Long = WAIT_MS): LoopbackServer.Handshake? = server.nextHandshake(timeoutMs)

    override fun close() = server.close()

    companion object {
        private const val WAIT_MS = 5_000L
        private const val GONE_MS = 2_000L
        private const val MAX_FRAME = 1 shl 20

        /** A fake Murmur presenting [identity], asking for a client certificate under [clientCa]. */
        fun start(
            identity: KeyStore.PrivateKeyEntry,
            clientCa: Set<X509Certificate>,
            protocols: List<String> = listOf("TLSv1.3"),
        ): FakeMurmur = FakeMurmur(identity, clientCa, protocols)
    }
}
