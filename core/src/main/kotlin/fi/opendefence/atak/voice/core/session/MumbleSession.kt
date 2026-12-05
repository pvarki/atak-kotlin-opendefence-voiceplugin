// SPDX-License-Identifier: Apache-2.0
// Derived from TAK-XVoice app/src/main/java/com/atakmap/android/xv/transport/mumble/MumbleSession.kt at odvoice-port-base (f0209df), Copyright 2026 XV contributors; modified by OpenDefence.
package fi.opendefence.atak.voice.core.session

import com.google.protobuf.InvalidProtocolBufferException
import com.google.protobuf.MessageLite
import fi.opendefence.atak.voice.core.Refusal
import fi.opendefence.atak.voice.core.log
import fi.opendefence.atak.voice.core.logTiming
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
 * publishes it, connects within [CONNECT_TIMEOUT_MS], runs the TLS handshake through [Tls.secure], posts
 * [Event.Secured] and reads frames until the link ends. A single read timeout detects a dead link: the client pings
 * every [PING_MS], so a live Murmur always answers within [READ_TIMEOUT_MS]. There is no stale-link watchdog.
 *
 * [send] and [sendVoice] run on the core thread only. [close] works from any thread, is idempotent, and
 * unblocks a stuck connect, read or write by closing the plain socket under the TLS layer.
 *
 * [deliver] hands an event to the client and returns false once nobody takes it (the core scheduler shut down,
 * plan §11.3). The session then closes itself and its thread exits instead of holding the link open.
 *
 * With [timing], each voice packet read logs a TIMING line ([logTiming]) before it is handed on: the packet's index in
 * its speaker's burst (a terminator ends it), its sequence number and whether it ends the burst. The speaker's
 * session number stays out of the line: with Murmur's session-to-name map it would tell who talked when.
 */
internal class MumbleSession(
    private val factory: SSLSocketFactory,
    private val host: String,
    private val port: Int,
    private val deliver: (Event) -> Boolean,
    internal val readTimeoutMs: Int,
    private val timing: Boolean = false,
) {
    private val closed = AtomicBoolean(false)

    // With timing: each speaker's packets read since its last terminator. The session thread's own.
    private val burstIndex = HashMap<Long, Int>()

    @Volatile
    private var raw: Socket? = null

    @Volatile
    private var out: OutputStream? = null

    // Our session id from ServerSync; read and written on the session thread only.
    private var ourSession: Int? = null

    /** The session thread; tests join it. */
    internal val thread = Thread(::run, THREAD).apply { isDaemon = true }

    /** Starts the session thread: dial, handshake, [Event.Secured], then the read loop. */
    fun start() = thread.start()

    /** Sends one message. Core thread only; dropped before the handshake. An I/O error ends the session. */
    fun send(
        type: Int,
        body: MessageLite,
    ) = write(type, body.toByteArray())

    /** Sends one voice packet in a UDPTunnel frame. Core thread only; [MumbleVoicePacket.buildOutbound] capped it. */
    fun sendVoice(packet: ByteArray) = write(MumbleMessageType.UDP_TUNNEL, packet)

    /** Any thread, idempotent. Ends the session without an [Event.Ended]: the caller already moved on. */
    fun close() {
        if (!closed.getAndSet(true)) raw?.closeQuietly()
    }

    /** True once the plain socket is closed; tests check it when [Event.Ended] arrives. */
    internal val socketClosed: Boolean get() = raw?.isClosed == true

    /** The read timeout now on the socket, for the tests. */
    internal val socketTimeoutMs: Int? get() = raw?.soTimeout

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
        if (ended != null && !closed.get()) post(ended)
    }

    private fun connect(socket: Socket): SSLSocket {
        try {
            socket.connect(InetSocketAddress(host, port), CONNECT_TIMEOUT_MS)
        } catch (e: IOException) {
            throw NoServer(e)
        }
        socket.soTimeout = minOf(readTimeoutMs, READ_TIMEOUT_MS) // bounds the handshake and the wait for ServerSync
        socket.tcpNoDelay = true // voice frames are small and latency-bound
        val tls = Tls.secure(factory, socket, host, port)
        out = tls.outputStream
        post(Event.Secured)
        return tls
    }

    // Reads until the server rejects or removes us (the returned end) or the link fails (an exception).
    private fun readLoop(tls: SSLSocket): Event.Ended {
        val input = DataInputStream(tls.inputStream.buffered())
        while (true) {
            val type = input.readUnsignedShort()
            val length = input.readInt().toLong() and 0xFFFF_FFFFL
            if (length > FRAME_CAP_BYTES) throw IOException("frame of $length bytes over the $FRAME_CAP_BYTES-byte cap")
            val body = ByteArray(length.toInt())
            input.readFully(body)
            dispatch(type, body)?.let { return it }
        }
    }

    private fun dispatch(
        type: Int,
        body: ByteArray,
    ): Event.Ended? {
        val message: MessageLite =
            try {
                when (type) {
                    MumbleMessageType.SERVER_SYNC -> return synced(Mumble.ServerSync.parseFrom(body))
                    MumbleMessageType.UDP_TUNNEL -> return voice(body)
                    MumbleMessageType.REJECT -> return rejected(Mumble.Reject.parseFrom(body))
                    MumbleMessageType.USER_REMOVE -> return removed(Mumble.UserRemove.parseFrom(body))
                    MumbleMessageType.CHANNEL_STATE -> Mumble.ChannelState.parseFrom(body)
                    MumbleMessageType.CHANNEL_REMOVE -> Mumble.ChannelRemove.parseFrom(body)
                    MumbleMessageType.USER_STATE -> Mumble.UserState.parseFrom(body)
                    MumbleMessageType.PERMISSION_QUERY -> Mumble.PermissionQuery.parseFrom(body)
                    MumbleMessageType.PERMISSION_DENIED -> Mumble.PermissionDenied.parseFrom(body)
                    else -> return null // Version, Ping replies, CryptSetup, chat and the rest carry nothing v1 uses
                }
            } catch (_: InvalidProtocolBufferException) {
                log.warning("dropped a malformed frame of type $type")
                return null
            }
        post(Event.Message(message))
        return null
    }

    private fun synced(sync: Mumble.ServerSync): Event.Ended? {
        // Logged, not obeyed (N14): the encoder runs at a fixed rate, and E1 owns the server's value.
        if (sync.hasMaxBandwidth() && sync.maxBandwidth < MIN_BANDWIDTH) {
            log.warning("server max_bandwidth ${sync.maxBandwidth} is below $MIN_BANDWIDTH")
        }
        ourSession = sync.session
        raw?.soTimeout = readTimeoutMs // from the sync on, the client's Pings pace the link
        post(Event.Synced(sync.session))
        return null
    }

    // A Reject goes straight to its Refusal (plan §3.1): no MumbleFailures table.
    private fun rejected(reject: Mumble.Reject): Event.Ended =
        Event.Ended(Refusals.of(reject.type), reject.reason.takeIf { reject.hasReason() }?.let(Refusals::clean))

    // Our own removal is a kick and ends the session; anyone else's is a message for the nets.
    private fun removed(remove: Mumble.UserRemove): Event.Ended? {
        if (ourSession != null && remove.session == ourSession) {
            val reason = remove.reason.takeIf { remove.hasReason() }
            return Event.Ended(Refusals.kicked(), reason?.let(Refusals::clean))
        }
        post(Event.Message(remove))
        return null
    }

    private fun voice(body: ByteArray): Event.Ended? {
        val packet = MumbleVoicePacket.parse(body) ?: return null // a malformed packet is dropped
        if (timing) timeRead(packet)
        post(Event.Voice(packet))
        return null
    }

    private fun timeRead(p: MumbleVoicePacket.Parsed) {
        val k = burstIndex.getOrDefault(p.session, 0)
        if (p.terminator) burstIndex.remove(p.session) else burstIndex[p.session] = k + 1
        logTiming("rx.read k=$k seq=${p.sequence} n=${p.opusPayload.size} last=${if (p.terminator) 1 else 0}") // n=0, not last: a key-up
    }

    // After our own close() nothing is classified, so a closed session writes no AUDIT or WARNING line.
    private fun lost(e: IOException): Event.Ended? = if (closed.get()) null else Event.Ended(Refusals.classify(e), null)

    companion object {
        const val THREAD = "odvoice-session"

        /** Time allowed for the TCP connect. */
        const val CONNECT_TIMEOUT_MS = 10_000

        /**
         * Silence that ends the link at the default Ping, 2 x [PING_MS] < this <= 3 x [PING_MS]; it also bounds the
         * handshake and the wait for ServerSync in every mode.
         */
        const val READ_TIMEOUT_MS = 18_000

        /**
         * How often the client pings, from the core scheduler: often enough to keep a mobile radio connected on
         * networks whose idle timer is 10 s or more (VOICE-FIELD-PLAN D28).
         */
        const val PING_MS = 8_000L

        /** The Ping in power saving: 10 s inside Murmur's 30 s timeout, long enough for the radio to idle between. */
        const val PING_SAVING_MS = 20_000L

        /** The read timeout after the sync for a Ping every [pingMs]: as [READ_TIMEOUT_MS] is for [PING_MS]. */
        fun readTimeoutMs(pingMs: Long): Int = (pingMs * READ_TIMEOUT_MS / PING_MS).toInt()

        /** The largest frame body read; a larger one ends the link before anything is allocated. */
        const val FRAME_CAP_BYTES = 256 * 1024

        // N14: the plan's fixed 32 kbps encoder needs about this much with Mumble's overhead.
        private const val MIN_BANDWIDTH = 40_000
    }
}

private fun Socket.closeQuietly() {
    try {
        close()
    } catch (_: IOException) {
        // closing is best effort; the socket is unusable either way
    }
}

/** The TCP connect to the voice server failed: [Refusals.classify] makes it [Refusal.NO_SERVER]. */
internal class NoServer(
    cause: IOException,
) : IOException(cause)
