// SPDX-License-Identifier: Apache-2.0
// Derived from TAK-XVoice app/src/main/java/com/atakmap/android/xv/transport/mumble/MumbleSession.kt at odvoice-port-base (f0209df), Copyright 2026 XV contributors; modified by OpenDefence.
package fi.opendefence.atak.voice.core.session

import com.google.protobuf.InvalidProtocolBufferException
import com.google.protobuf.MessageLite
import fi.opendefence.atak.voice.core.Refusal
import fi.opendefence.atak.voice.core.log
import fi.opendefence.atak.voice.core.tls.Tls
import fi.opendefence.atak.voice.core.wire.Mumble
import fi.opendefence.atak.voice.core.wire.MumbleMessageType
import fi.opendefence.atak.voice.core.wire.MumbleVoicePacket
import java.io.DataInputStream
import java.io.IOException
import java.io.OutputStream
import java.net.InetSocketAddress
import java.net.Socket
import java.util.concurrent.atomic.AtomicBoolean
import javax.net.ssl.SSLSocket
import javax.net.ssl.SSLSocketFactory

/** What a session reports, from its own thread; `VoiceClient` tags each with the session's generation. */
internal sealed class Event {
    /** TLS 1.3 is up, and the server's chain and name are verified. */
    object Secured : Event()

    /** ServerSync: authenticated as [session]. */
    class Synced(
        val session: Int,
    ) : Event()

    /** A channel, user or permission message, parsed. */
    class Message(
        val type: Int,
        val body: MessageLite,
    ) : Event()

    /** A voice packet from another user. */
    class Voice(
        val packet: MumbleVoicePacket.Parsed,
    ) : Event()

    /**
     * The session is over and its socket closed. Posted at most once, and not after [MumbleSession.close] has
     * run, except in a race with it, which the client's generation check drops.
     */
    class Ended(
        val refusal: Refusal,
        val serverText: String?,
    ) : Event()
}

/**
 * One connection to Murmur (plan §11.2, §11.3). Its own `odvoice-session` thread creates the socket unconnected,
 * publishes it, connects within [CONNECT_TIMEOUT_MS], runs the TLS handshake through [Tls], posts [Event.Secured]
 * and reads frames until the link ends. A single read timeout detects a dead link: the client pings every [PING_MS],
 * so a live Murmur always answers within [READ_TIMEOUT_MS]. There is no stale-link watchdog.
 *
 * [send] and [sendVoice] run on the core thread only. [close] works from any thread, is idempotent, and
 * unblocks a stuck connect, read or write by closing the plain socket under the TLS layer.
 *
 * [deliver] hands an event to the client and returns false once nobody takes it (the core scheduler shut down,
 * plan §11.3). The session then closes itself and its thread exits instead of holding the link open.
 */
internal class MumbleSession(
    private val factory: SSLSocketFactory,
    private val host: String,
    private val port: Int,
    private val deliver: (Event) -> Boolean,
    private val readTimeoutMs: Int = READ_TIMEOUT_MS,
) {
    private val closed = AtomicBoolean(false)

    @Volatile
    private var raw: Socket? = null

    @Volatile
    private var out: OutputStream? = null

    /** The session thread; tests join it. */
    internal val thread = Thread(::run, THREAD).apply { isDaemon = true }

    /** Starts the session thread: dial, handshake, [Event.Secured], then the read loop. */
    fun start() = thread.start()

    /** Sends one message. Core thread only; dropped before the handshake. An I/O error ends the session. */
    fun send(
        type: Int,
        body: MessageLite,
    ) = write(type, body.toByteArray())

    /** Sends one voice packet in a UDPTunnel frame. Core thread only; a packet over the voice cap is dropped. */
    fun sendVoice(packet: ByteArray) {
        if (packet.size > MumbleVoicePacket.VOICE_PACKET_MAX) {
            log.warning("dropped a voice packet of ${packet.size} bytes")
            return
        }
        write(MumbleMessageType.UDP_TUNNEL, packet)
    }

    /** Any thread, idempotent. Ends the session without an [Event.Ended]: the caller already moved on. */
    fun close() {
        if (!closed.getAndSet(true)) raw?.closeQuietly()
    }

    /** True once the plain socket is closed; tests check it when [Event.Ended] arrives. */
    internal val socketClosed: Boolean get() = raw?.isClosed == true

    // A rejected event means nobody listens any more: close, which also ends the read loop.
    private fun post(e: Event) {
        if (!deliver(e)) close()
    }

    private fun write(
        type: Int,
        body: ByteArray,
    ) {
        val o = out ?: return
        try {
            o.write(MumbleMessageType.frame(type, body)) // one write, so one frame never interleaves
            o.flush()
        } catch (e: IOException) {
            // The link is broken. Closing the socket wakes the read loop, which ends the session.
            if (!closed.get()) log.warning("write failed: ${e.message}")
            raw?.closeQuietly()
        }
    }

    private fun run() {
        val socket = Socket()
        raw = socket
        if (closed.get()) return socket.closeQuietly() // closed before the socket was published
        val ended =
            try {
                readLoop(connect(socket))
            } catch (e: IOException) {
                lost(e)
            } catch (e: RuntimeException) {
                lost(IOException(e))
            } finally {
                socket.closeQuietly()
            }
        if (!closed.get()) post(ended)
    }

    private fun connect(socket: Socket): SSLSocket {
        socket.connect(InetSocketAddress(host, port), CONNECT_TIMEOUT_MS)
        socket.soTimeout = readTimeoutMs // also bounds the handshake
        socket.tcpNoDelay = true // voice frames are small and latency-bound
        val tls = factory.createSocket(socket, host, port, true) as SSLSocket
        Tls.harden(tls, host)
        tls.startHandshake()
        Tls.requireTls13(tls)
        out = tls.outputStream
        post(Event.Secured)
        return tls
    }

    private fun readLoop(tls: SSLSocket): Nothing {
        val input = DataInputStream(tls.inputStream.buffered())
        val header = ByteArray(MumbleMessageType.HEADER_BYTES)
        while (true) {
            input.readFully(header)
            val h = MumbleMessageType.header(header)
            if (h.length > FRAME_CAP_BYTES) throw FrameTooLarge(h.length)
            val body = ByteArray(h.length.toInt())
            input.readFully(body)
            dispatch(h.type, body)
        }
    }

    private fun dispatch(
        type: Int,
        body: ByteArray,
    ) {
        val message: MessageLite =
            try {
                when (type) {
                    MumbleMessageType.SERVER_SYNC -> return synced(Mumble.ServerSync.parseFrom(body))
                    MumbleMessageType.UDP_TUNNEL -> return voice(body)
                    MumbleMessageType.CHANNEL_STATE -> Mumble.ChannelState.parseFrom(body)
                    MumbleMessageType.CHANNEL_REMOVE -> Mumble.ChannelRemove.parseFrom(body)
                    MumbleMessageType.USER_STATE -> Mumble.UserState.parseFrom(body)
                    MumbleMessageType.USER_REMOVE -> Mumble.UserRemove.parseFrom(body)
                    MumbleMessageType.PERMISSION_QUERY -> Mumble.PermissionQuery.parseFrom(body)
                    MumbleMessageType.PERMISSION_DENIED -> Mumble.PermissionDenied.parseFrom(body)
                    else -> return // Version, Ping replies, CryptSetup, chat and the rest carry nothing v1 uses
                }
            } catch (_: InvalidProtocolBufferException) {
                log.warning("dropped a malformed frame of type $type")
                return
            }
        post(Event.Message(type, message))
    }

    private fun synced(sync: Mumble.ServerSync) {
        // Logged, not obeyed (N14): the encoder runs at a fixed rate, and E1 owns the server's value.
        if (sync.hasMaxBandwidth() && sync.maxBandwidth < MIN_BANDWIDTH) {
            log.warning("server max_bandwidth ${sync.maxBandwidth} is below $MIN_BANDWIDTH")
        }
        post(Event.Synced(sync.session))
    }

    private fun voice(body: ByteArray) {
        MumbleVoicePacket.parse(body)?.let { post(Event.Voice(it)) } // a malformed packet is dropped
    }

    private fun lost(e: IOException): Event.Ended {
        if (!closed.get()) log.warning("link lost: ${e.javaClass.simpleName}: ${e.message}")
        return Event.Ended(Refusal.LINK_LOST, null)
    }

    companion object {
        const val THREAD = "odvoice-session"

        /** Time allowed for the TCP connect. */
        const val CONNECT_TIMEOUT_MS = 10_000

        /** Silence that ends the link; it also bounds the handshake. 2 x [PING_MS] < this <= 3 x [PING_MS]. */
        const val READ_TIMEOUT_MS = 18_000

        /** How often the client pings, from the core scheduler. */
        const val PING_MS = 8_000L

        /** The largest frame body read; a larger one ends the link before anything is allocated. */
        const val FRAME_CAP_BYTES = 256 * 1024

        // N14: the plan's fixed 32 kbps encoder needs about this much with Mumble's overhead.
        private const val MIN_BANDWIDTH = 40_000
    }
}

/** A frame header announcing more than [MumbleSession.FRAME_CAP_BYTES]. */
internal class FrameTooLarge(
    length: Long,
) : IOException("frame of $length bytes over the ${MumbleSession.FRAME_CAP_BYTES}-byte cap")

private fun Socket.closeQuietly() {
    try {
        close()
    } catch (_: IOException) {
        // closing is best effort; the socket is unusable either way
    }
}
