// SPDX-License-Identifier: Apache-2.0
package fi.opendefence.atak.voice.core

import com.google.protobuf.MessageLite
import fi.opendefence.atak.voice.core.nets.Nets
import fi.opendefence.atak.voice.core.session.Event
import fi.opendefence.atak.voice.core.session.MumbleSession
import fi.opendefence.atak.voice.core.session.Refusals
import fi.opendefence.atak.voice.core.tls.Dial
import fi.opendefence.atak.voice.core.tls.Tls
import fi.opendefence.atak.voice.core.wire.Mumble
import fi.opendefence.atak.voice.core.wire.MumbleMessageType
import fi.opendefence.atak.voice.core.wire.MumbleVoicePacket
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Future
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.TimeUnit

/**
 * The single API to the voice link (plan §2.5, §11.2): one session at a time to one host.
 *
 * Every mutable field belongs to [scheduler], a single-thread executor (`odvoice-core`, plan §11.3): public
 * calls and session events are posted to it, and [onState] and [onVoice] run on it. Each dial gets a new
 * generation, and an event from an older one is dropped. [dial] runs on that thread before every dial, so a
 * re-enrolled key or a changed truststore applies on the next dial, and no field keeps the key.
 *
 * The link follows plan §11.4. Every transition out of SYNCED publishes `canSpeak = false` before anything
 * else. The wanted net survives drops: after every sync, permission answer and flush, the client joins it once
 * it may. Murmur drops some joins without a word (its rate limit, a vanished channel), so an unanswered join
 * is sent again after [JOIN_TIMEOUT_MS], and our own UserStates go out at most one per [SELF_STATE_GAP_MS] to
 * stay inside Murmur's default bucket. After [disconnect] returns, no callback runs.
 */
class VoiceClient(
    private val dial: () -> Dial,
    /** Fixed: root A builds a new client when the TAK host changes. */
    val host: String,
    private val port: Int,
    private val scheduler: ScheduledExecutorService,
) {
    /** Every new snapshot, on the core thread. */
    @Volatile
    var onState: (VoiceState) -> Unit = {}

    /** Incoming voice: Murmur's session of the speaker, one Opus frame, and whether it ends the burst. */
    @Volatile
    var onVoice: (session: Int, opus: ByteArray, last: Boolean) -> Unit = { _, _, _ -> }

    // Read by disconnect() on any thread, to close a session stuck in a write; written on the core thread.
    @Volatile
    private var session: MumbleSession? = null

    // Set once disconnect() returns: from then on no callback runs, even from a task that was still queued.
    @Volatile
    private var silenced = false

    // Everything below is owned by the core thread.
    private val inTask = ThreadLocal.withInitial { false }
    private var gen = 0
    private var closed = false
    private var link = Link.CLOSED
    private var refusal: Refusal? = null
    private var serverText: String? = null
    private var tier: Retry? = null
    private var attempt = 0
    private var timer: Future<*>? = null
    private var ping: Future<*>? = null
    private var username = ""
    private var self = 0
    private var nets = Nets()
    private var wanted: String? = null
    private var requested: String? = null
    private var joinTimer: Future<*>? = null // forgets an unanswered join
    private var pacing: Future<*>? = null // set for SELF_STATE_GAP_MS after each of our UserStates
    private var sequence = 0L
    private val talking = HashMap<Int, Future<*>>()
    private var state = VoiceState()

    /** The current generation, for tests that post events with [onEvent]. */
    internal val generation: Int get() = gen

    /**
     * "(Re)connect now", from any thread; returns at once. Redials from every state except a LONG backoff,
     * whose timer it keeps, so the client never fights the server's agent (plan §5.3). Does nothing after
     * [disconnect].
     */
    fun connect() {
        post { if (link != Link.BACKOFF || refusal?.retry != Retry.LONG) redial() }
    }

    /**
     * Closes the link for good and publishes CLOSED, from any thread or from a callback. Off the core thread it
     * waits at most [DRAIN_MS] for the core; once it returns, no callback of this client runs.
     */
    fun disconnect() {
        if (inTask.get()) {
            shutDown()
        } else {
            session?.close() // unblocks a core thread stuck in a write
            val drained = CountDownLatch(1)
            if (post(always = true) {
                    shutDown()
                    drained.countDown()
                }
            ) {
                drained.await(DRAIN_MS, TimeUnit.MILLISECONDS)
            }
        }
        silenced = true
    }

    /** Stores [path] as the wanted net; it is joined whenever it may be and we are not there yet. */
    fun join(path: String) {
        post {
            wanted = path
            sendWanted()
        }
    }

    /** Sends one Opus frame of 20 ms into the joined net, from any thread; dropped unless `canSpeak`. */
    fun sendVoice(
        opus: ByteArray,
        last: Boolean,
    ) {
        val frame = opus.copyOf() // the caller may reuse its buffer once this returns
        post { speak(frame, last) }
    }

    /**
     * The session's entry point, and the test seam: [e] is handled on the core thread if [gen] is current. False
     * once the scheduler shut down, so the session stops instead of holding the link open.
     */
    internal fun onEvent(
        gen: Int,
        e: Event,
    ): Boolean = post { if (gen == this.gen) handle(e) }

    // --- core thread from here on ---

    private fun handle(e: Event) =
        when (e) {
            Event.Secured -> secured()
            is Event.Synced -> synced(e.session)
            is Event.Message -> message(e.type, e.body)
            is Event.Voice -> voice(e.packet)
            is Event.Ended -> fail(e.refusal, e.serverText)
        }

    private fun redial() {
        dropSpeak()
        if (closed) return
        endSession()
        gen++
        val g = gen
        val (factory, name) =
            try {
                val d = dial()
                Tls.socketFactory(d) to d.username
            } catch (e: Exception) {
                // Whatever the supplier throws means it has no identity to give.
                fail(Refusals.identity(e), null)
                return
            }
        username = name
        link = Link.CONNECTING
        session = MumbleSession(factory, host, port, deliver = { e -> onEvent(g, e) }).also { it.start() }
        publishNow()
    }

    private fun fail(
        r: Refusal,
        text: String?,
    ) {
        dropSpeak()
        if (closed) return
        endSession()
        if (r.retry != tier) {
            tier = r.retry
            attempt = 0
        }
        refusal = r
        serverText = text
        val delay = r.retry.delayMs(attempt)
        if (delay == null) {
            link = Link.REFUSED // STOP: the next connect() retries
        } else {
            link = Link.BACKOFF
            attempt++
            timer = later(delay) { redial() }
        }
        publishNow()
    }

    private fun shutDown() {
        if (closed) return
        dropSpeak()
        if (closed) return // a callback of that publish disconnected already
        closed = true
        endSession()
        gen++
        link = Link.CLOSED
        publish(VoiceState())
    }

    private fun endSession() {
        session?.close()
        session = null
        listOfNotNull(timer, ping, joinTimer, pacing).forEach { it.cancel(false) }
        timer = null
        ping = null
        joinTimer = null
        pacing = null
        talking.values.forEach { it.cancel(false) }
        talking.clear()
        self = 0
        nets = Nets()
        requested = null
        sequence = 0
    }

    private fun secured() {
        send(
            MumbleMessageType.VERSION,
            Mumble.Version
                .newBuilder()
                .setVersion(PROTOCOL_1_4_0)
                .setRelease(RELEASE)
                .build(),
        )
        // The certificate is the credential: no password and no access tokens.
        send(
            MumbleMessageType.AUTHENTICATE,
            Mumble.Authenticate
                .newBuilder()
                .setUsername(username)
                .setOpus(true)
                .build(),
        )
        ping = every(MumbleSession.PING_MS) { send(MumbleMessageType.PING, Mumble.Ping.getDefaultInstance()) }
    }

    private fun synced(id: Int) {
        self = id
        link = Link.SYNCED
        refusal = null
        serverText = null
        attempt = 0
        nets.flush().forEach(::query) // every channel, now that the tree is in
        sendWanted()
        publishNow()
    }

    private fun message(
        type: Int,
        body: MessageLite,
    ) {
        if (type == MumbleMessageType.PERMISSION_DENIED) denied(body as Mumble.PermissionDenied)
        val before = nets.currentPath(self)
        // A flush keeps the request: Murmur flushes us on our own move too, before the move itself arrives.
        val toQuery = nets.apply(type, body, self)
        if (link != Link.SYNCED) return // the tree before ServerSync is queried and published with it
        toQuery.forEach(::query)
        if (nets.currentPath(self) != before) forgetJoin()
        sendWanted()
        publishNow()
    }

    // A refused join, listen or full net blocks its path until a flush; the request itself is kept.
    private fun denied(d: Mumble.PermissionDenied) {
        val type = d.type
        val blocks =
            type == Mumble.PermissionDenied.DenyType.ChannelFull ||
                (type == Mumble.PermissionDenied.DenyType.Permission && d.permission and (Nets.ENTER or Nets.LISTEN) != 0)
        if (!blocks) return
        (if (d.hasChannelId()) nets.pathOf(d.channelId) else requested)?.let(nets::block)
        forgetJoin()
    }

    private fun voice(packet: MumbleVoicePacket.Parsed) {
        if (link != Link.SYNCED) return
        val who = packet.session.toInt()
        val old = talking.remove(who)
        old?.cancel(false)
        val known = old != null
        if (!packet.terminator) {
            later(TALKER_TTL_MS) {
                talking.remove(who)
                publishNow()
            }?.let { talking[who] = it }
        }
        callback { onVoice(who, packet.opusPayload, packet.terminator) }
        if (!closed && known != (who in talking)) publishNow()
    }

    private fun speak(
        opus: ByteArray,
        last: Boolean,
    ) {
        val s = session
        if (!state.canSpeak || s == null) {
            sequence = 0
            return
        }
        val packet =
            try {
                MumbleVoicePacket.buildOutbound(MumbleVoicePacket.TARGET_NORMAL_TALK, sequence, opus, last)
            } catch (_: IllegalArgumentException) {
                log.warning("dropped a voice frame of ${opus.size} bytes")
                return
            }
        s.sendVoice(packet)
        sequence = if (last) 0 else sequence + SEQUENCE_STEP
    }

    // Sends the wanted join once Nets allows it, unless it is out already or a UserState went out within
    // SELF_STATE_GAP_MS; the end of that gap and an unanswered join each call this again.
    private fun sendWanted() {
        val path = wanted ?: return
        if (link != Link.SYNCED || pacing != null || path == requested || path == nets.currentPath(self)) return
        if (!nets.canJoin(path)) return
        val id = nets.idOf(path) ?: return
        send(
            MumbleMessageType.USER_STATE,
            Mumble.UserState
                .newBuilder()
                .setSession(self)
                .setChannelId(id)
                .build(),
        )
        requested = path
        pacing =
            later(SELF_STATE_GAP_MS) {
                pacing = null
                sendWanted()
            }
        joinTimer?.cancel(false)
        joinTimer =
            later(JOIN_TIMEOUT_MS) {
                joinTimer = null
                requested = null
                sendWanted()
            }
    }

    // The join is answered (a move or a denial), or moot.
    private fun forgetJoin() {
        requested = null
        joinTimer?.cancel(false)
        joinTimer = null
    }

    private fun query(channel: Int) =
        send(
            MumbleMessageType.PERMISSION_QUERY,
            Mumble.PermissionQuery
                .newBuilder()
                .setChannelId(channel)
                .build(),
        )

    private fun send(
        type: Int,
        body: MessageLite,
    ) {
        session?.send(type, body)
    }

    // canSpeak goes false before anything else on every drop, and the next burst starts a new sequence.
    private fun dropSpeak() {
        sequence = 0
        if (state.canSpeak) publish(state.copy(canSpeak = false))
    }

    private fun publishNow() {
        val base =
            VoiceState(
                link = link,
                refusal = refusal,
                serverText = serverText,
                talkers = talking.keys.mapNotNull(nets::nameOf).sorted(),
            )
        publish(if (link == Link.SYNCED) nets.into(base, self) else base)
    }

    private fun publish(s: VoiceState) {
        if (s == state) return
        state = s
        callback { onState(s) }
    }

    private fun callback(block: () -> Unit) {
        if (silenced) return
        try {
            block()
        } catch (e: Exception) {
            // Kotlin lets a callback throw a checked exception too, such as a binder call's RemoteException. An
            // escape would leave a transition half done, so the link must outlive a bug in a callback.
            log.warning("a voice callback threw ${e.javaClass.simpleName}")
        }
    }

    // Runs [block] on the core thread, marked as a core task, unless the client is closed (or [always]).
    // False if the scheduler is shut down; a session posting after that simply stops.
    private fun post(
        always: Boolean = false,
        block: () -> Unit,
    ): Boolean =
        try {
            scheduler.execute(task(always, block))
            true
        } catch (_: RejectedExecutionException) {
            false
        }

    private fun later(
        ms: Long,
        block: () -> Unit,
    ): Future<*>? =
        try {
            scheduler.schedule(task(false, block), ms, TimeUnit.MILLISECONDS)
        } catch (_: RejectedExecutionException) {
            null
        }

    private fun every(
        ms: Long,
        block: () -> Unit,
    ): Future<*>? =
        try {
            scheduler.scheduleAtFixedRate(task(false, block), ms, ms, TimeUnit.MILLISECONDS)
        } catch (_: RejectedExecutionException) {
            null
        }

    private fun task(
        always: Boolean,
        block: () -> Unit,
    ) = Runnable {
        inTask.set(true)
        try {
            if (always || !closed) block()
        } finally {
            inTask.set(false)
        }
    }

    companion object {
        /** Murmur's port on the TAK host (PV k8s/app-mumble murmur.service.yaml); Mumble's registered default. */
        const val PORT = 64738

        /** The longest [disconnect] waits for the core thread. */
        const val DRAIN_MS = 1_000L

        /** A speaker leaves the talker list this long after their last frame. */
        const val TALKER_TTL_MS = 600L

        /** A join with no move or denial by then is forgotten and sent again. */
        const val JOIN_TIMEOUT_MS = 3_000L

        /** The least time between two of our UserStates: Murmur's default messagelimit is 1 per second. */
        const val SELF_STATE_GAP_MS = 1_000L

        // Mumble 1.4.0: listeners work, and Murmur keeps the legacy voice framing (plan §5.3).
        private const val PROTOCOL_1_4_0 = 0x0001_0400
        private const val RELEASE = "OpenDefence Voice"

        // The sequence counts 10 ms units, and v1 sends 20 ms frames like the browser.
        private const val SEQUENCE_STEP = 2
    }
}
