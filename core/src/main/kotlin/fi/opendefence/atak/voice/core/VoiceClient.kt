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
 * else. The wanted net and the wanted listens survive drops: after every sync, permission answer and flush, the
 * client joins the net and adds each listener once it may, one at a time, and removes every listener nobody wants.
 * We talk only in the wanted net, the one the user last joined ([join]). Once the client reads that the server placed
 * or moved the session elsewhere, and while a join of ours to another net is unanswered (Murmur may still carry it
 * out ahead of any frame), canSpeak is false, so no frame or key-up goes out until the session is back there. Voice
 * goes wherever the session is at the server (target 0), so what was written before that read still lands in the
 * new net: about a round trip, plus whatever the link still has queued. A move out of that net that is not ours (an
 * admin's, or the server's with no actor, as when its net or one above is renamed or deleted), its channel leaving
 * its path, or no net at that path at the sync ends the standing join ([VoiceState.lostNet], P26): the client never
 * joins that path again, so talk waits for the user's next join. Such a move logs one INFO line in numbers, so an
 * operator can tell in the field why talk stopped:
 * `moved out of the joined net from=<channel> to=<channel> admin=<1 if it named an actor, else 0>`. The user's own
 * joins and moves log nothing.
 * Murmur drops some requests without a word (its rate limit, a vanished channel), so an unanswered one is sent
 * again after [ANSWER_TIMEOUT_MS], and our own UserStates go out at most one per [SELF_STATE_GAP_MS] to stay
 * inside Murmur's default bucket.
 *
 * [timing] turns on the M2 measurement lines ([logTiming]): each voice packet written and read. Debug builds only.
 *
 * The link keeps the CPU awake through [awake] (D28, VOICE-FIELD-PLAN), so the Ping and the timeouts run on time on
 * a locked phone and Murmur, which drops a client silent for 30 s, keeps the session: for [DIAL_AWAKE_MS] from each
 * dial, the key's load, the connect and the handshake's read bound; from the handshake for that bound, and from the
 * sync for a Ping period, each with [AWAKE_SLACK_MS], renewed at each Ping; through the first [AWAKE_ATTEMPTS]
 * backoffs of a tier that retries soon, and their dials, while [network] says a usable network exists, so a server
 * back after a restart is found on time; and not at all through a LONG backoff, a refusal, a backoff with no network,
 * or after [disconnect]. [powerSaving], read at each dial, pings every [MumbleSession.PING_SAVING_MS] instead of
 * [MumbleSession.PING_MS]: a mobile radio then idles between Pings, at the cost of waking up for a pause's first
 * words.
 *
 * Key-up beacons (D41, VOICE-250MS-PLAN): a voice packet with an empty payload that is not a terminator
 * ([MumbleVoicePacket.buildKeyUp]) says a speaker pressed and their audio is on its way, so a listener can get its
 * output ready. From [keyUp] until the burst's first frame, [unkey] or [BEACON_MAX_MS], one goes out every [BEACON_MS]
 * while canSpeak holds, the sequence moved on by that time; a train no audio followed just ends: a key-up is no
 * audio, so no burst ends, and a terminator would only make listeners drain a stale decoder. Only with [beacons] on.
 * Incoming, a key-up goes to [onKeyUp], and only from our net or a listener; never to [onVoice] or the talker list.
 */
class VoiceClient(
    private val dial: () -> Dial,
    /** The voice server's host ([VoiceHost]). Fixed: root A builds a new client when the TAK host changes. */
    val host: String,
    private val port: Int,
    private val scheduler: ScheduledExecutorService,
    private val timing: Boolean = false,
    private val powerSaving: () -> Boolean = { false },
    /** Whether a usable default network exists, so a backoff's redial can succeed; any thread may answer. */
    private val network: () -> Boolean = { true },
    /** Keeps the CPU awake for this many ms from now, or lets it sleep at 0; on the core thread. */
    private val awake: (ms: Long) -> Unit = {},
    /** Whether [keyUp] sends beacons: D41's fleet switch. */
    private val beacons: Boolean = false,
    /** The plugin's version, sent with [RELEASE] so the server sees who runs what. */
    private val version: String = "",
) {
    /** Every new snapshot, on the core thread. */
    @Volatile
    var onState: (VoiceState) -> Unit = {}

    /** Incoming voice: Murmur's session of the speaker, one Opus frame, and whether it ends the burst. */
    @Volatile
    var onVoice: (session: Int, opus: ByteArray, last: Boolean) -> Unit = { _, _, _ -> }

    /** A speaker keyed up, by Murmur's session: their audio is on its way. On the core thread. */
    @Volatile
    var onKeyUp: (session: Int) -> Unit = {}

    // Read by disconnect() on any thread, to close a session stuck in a write; written on the core thread.
    @Volatile
    private var session: MumbleSession? = null

    // Set once disconnect() returns: from then on no callback runs, even from a task that was still queued.
    @Volatile
    private var silenced = false

    // True on the core thread while a task runs; disconnect() reads it on any thread.
    private val inTask = ThreadLocal.withInitial { false }

    // Everything below is owned by the core thread.
    private var gen = 0
    private var closed = false
    private var link = Link.CLOSED
    private var refusal: Refusal? = null
    private var serverText: String? = null
    private var tier: Retry? = null
    private var attempt = 0
    private var timer: Future<*>? = null
    private var ping: Future<*>? = null
    private var pingMs = MumbleSession.PING_MS // this session's period, chosen at its dial
    private var username = ""
    private var self = 0
    private var nets = Nets()
    private var wanted: String? = null
    private var lost: String? = null // the user's net the standing join ended with, until the user's next join
    private var leaving = false // the user left their net: the session moves to the root once it may
    private val wantedListens = HashSet<String>()
    private var requested: String? = null
    private var adding: String? = null // the one listener asked for and not yet answered
    private val removing = HashSet<Int>() // channels whose listener we asked to remove, not yet answered
    private var answerTimer: Future<*>? = null // forgets unanswered requests
    private var pacing: Future<*>? = null // set for SELF_STATE_GAP_MS after each of our UserStates
    private var sequence = 0L
    private var firstFrame = 0L // the sequence of the burst's first frame, for the timing line
    private var beaconTrain: Future<*>? = null
    private val talking = HashMap<Int, Future<*>>()
    private var state = VoiceState()

    /** The live session's read timeout after its sync, for the tests. */
    internal val sessionReadTimeoutMs: Int? get() = session?.readTimeoutMs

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

    /**
     * Stores [path] as the wanted net; it is joined whenever it may be and we are not there yet. canSpeak follows the
     * new choice at once: false while the session is elsewhere, and no move is needed where it is already, as after
     * a server's move, unless a join of ours to another net is still unanswered. A lost net is forgotten; a path where
     * a synced client sees no net is lost at once.
     */
    fun join(path: String) {
        post {
            wanted = path
            lost = null
            leaving = false
            loseIfGone()
            sendWanted()
            publishNow()
        }
    }

    /**
     * Ends the standing join: no net is wanted, and canSpeak drops at once. The session then moves to the root, "no
     * net", once a fresh answer allows Enter there, so it neither hears the net nor shows in it; where the root stays
     * closed it remains in the net without talk. A lost net is forgotten too. A join of ours still in flight ends in the
     * root as well, as Murmur carries out our moves in order; once the session is in no net, a later move by the server
     * into one is left alone.
     */
    fun leave() {
        post {
            wanted = null
            lost = null
            leaving = true
            log.info("left the joined net")
            sendWanted()
            publishNow()
        }
    }

    /**
     * Adds [path] to the wanted listens, or takes it out; a wanted listener is added whenever it may be, and one
     * nobody wants is removed.
     */
    fun listen(
        path: String,
        on: Boolean,
    ) {
        post {
            if (on) wantedListens += path else wantedListens -= path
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

    /** Our press was taken and its audio is on its way, from any thread: key-up beacons until its first frame. */
    fun keyUp() {
        post { startBeacons() }
    }

    /** Our press ended, released or denied, from any thread: a train no frame followed ends, with no packet. */
    fun unkey() {
        post { endBeacons() }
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
            is Event.Message -> message(e.body)
            is Event.Voice -> voice(e.packet)
            is Event.Ended -> fail(e.refusal, e.serverText)
        }

    private fun redial() {
        dropSpeak()
        if (closed) return
        endSession()
        gen++
        val g = gen
        keep(DIAL_AWAKE_MS)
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
        pingMs = if (powerSaving()) MumbleSession.PING_SAVING_MS else MumbleSession.PING_MS
        session =
            MumbleSession(
                factory,
                host,
                port,
                deliver = { e -> onEvent(g, e) },
                readTimeoutMs = MumbleSession.readTimeoutMs(pingMs),
                timing = timing,
            ).also { it.start() }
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
        val held = delay?.takeIf { r.retry != Retry.LONG && attempt < AWAKE_ATTEMPTS && network() }
        keep(if (held != null) held + DIAL_AWAKE_MS else 0)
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
        keep(0)
        gen++
        link = Link.CLOSED
        publish(VoiceState())
    }

    private fun endSession() {
        session?.close()
        session = null
        listOfNotNull(timer, ping, answerTimer, pacing).forEach { it.cancel(false) }
        stopBeacons()
        timer = null
        ping = null
        answerTimer = null
        pacing = null
        talking.values.forEach { it.cancel(false) }
        talking.clear()
        self = 0
        nets = Nets()
        requested = null
        adding = null
        removing.clear()
        sequence = 0
    }

    private fun secured() {
        send(
            MumbleMessageType.VERSION,
            Mumble.Version
                .newBuilder()
                .setVersion(PROTOCOL_1_4_0)
                .setRelease("$RELEASE $version".trimEnd())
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
        keep(MumbleSession.READ_TIMEOUT_MS + AWAKE_SLACK_MS) // the handshake's bound on the wait for ServerSync
        ping =
            every(pingMs) {
                send(MumbleMessageType.PING, Mumble.Ping.getDefaultInstance())
                keep(pingMs + AWAKE_SLACK_MS)
            }
    }

    private fun synced(id: Int) {
        self = id
        link = Link.SYNCED
        keep(pingMs + AWAKE_SLACK_MS)
        refusal = null
        serverText = null
        attempt = 0
        nets.flush().forEach(::query) // every channel, now that the tree is in
        loseIfGone() // deleted while we were away
        sendWanted()
        publishNow()
    }

    private fun message(body: MessageLite) {
        if (body is Mumble.PermissionDenied) denied(body)
        val from = nets.channelOf(self)
        val before = nets.currentPath(self)
        val held = wanted?.let(nets::idOf) // the channel of the user's net
        // A flush keeps the request: Murmur flushes us on our own move too, before the move itself arrives.
        val toQuery = nets.apply(body, self)
        if (link != Link.SYNCED) return // the tree before ServerSync is queried and published with it
        toQuery.forEach(::query)
        val now = nets.currentPath(self)
        if (now != before) requested = null // answered
        // The user's net is lost once its channel leaves its path, or a move not ours takes the session out of it. Our
        // own move carries out a join, maybe one the user replaced since, so the standing join goes back: the actor
        // only keeps the user's choice, it never lets us talk (Nets.into).
        val ours = body is Mumble.UserState && body.hasActor() && body.actor == self
        val w = wanted
        val out = w != null && before == w && now != w && !ours // out of the user's net, and not by our move
        // Out by a UserState is a move of our session, the INFO line of the class doc; by a channel message, its
        // net was renamed, moved or removed, which logs nothing.
        if (out && body is Mumble.UserState) {
            log.info("moved out of the joined net from=$from to=${body.channelId} admin=${if (body.hasActor()) 1 else 0}")
        }
        if (out || (w != null && held?.let(nets::pathOf) != w)) lose()
        if (adding in nets.listening(self)) adding = null
        removing.retainAll(nets.listeningIds(self))
        sendWanted()
        publishNow()
    }

    // The wanted net and listens are kept. A denial without a channel names the request in flight: one join, or
    // one add.
    private fun denied(d: Mumble.PermissionDenied) {
        val type = d.type
        val permission = type == Mumble.PermissionDenied.DenyType.Permission
        val join = type == Mumble.PermissionDenied.DenyType.ChannelFull || (permission && d.permission and Nets.ENTER != 0)
        val listen =
            type == Mumble.PermissionDenied.DenyType.ChannelListenerLimit ||
                type == Mumble.PermissionDenied.DenyType.UserListenerLimit ||
                (permission && d.permission and Nets.LISTEN != 0)
        val named = if (d.hasChannelId()) nets.pathOf(d.channelId) else null
        if (join) {
            (if (d.hasChannelId()) named else requested)?.let(nets::blockJoin)
            requested = null
        }
        if (listen) {
            val path = if (d.hasChannelId()) named else adding
            path?.let(nets::blockListen)
            if (path == adding) adding = null
        }
    }

    // The standing join ends with the user's net (P26): whatever later holds that path is not the net the user chose,
    // so nothing joins it again, and talk waits for the user's next join. Root A forgets the stored net.
    private fun lose() {
        lost = wanted
        wanted = null
    }

    // A synced client that sees no net at the wanted path has lost it.
    private fun loseIfGone() {
        val w = wanted ?: return
        if (link == Link.SYNCED && nets.idOf(w) == null) lose()
    }

    private fun voice(packet: MumbleVoicePacket.Parsed) {
        if (link != Link.SYNCED) return
        val who = packet.session.toInt()
        // A key-up, from the joined net or a listened one. Murmur also relays shouts and whispers, which Whisper gates,
        // not Speak (VOICE-250MS-PLAN V22): those that reach this phone's own channel or this phone come as SHOUT or
        // WHISPER, no key-up, but a shout at a net it listens to comes as LISTEN and keys up. The platform grants
        // Whisper only with Speak, so only those who may speak in that net can.
        if (packet.opusPayload.isEmpty() && !packet.terminator) {
            val heard = packet.context == MumbleVoicePacket.CONTEXT_NORMAL || packet.context == MumbleVoicePacket.CONTEXT_LISTEN
            if (heard) callback { onKeyUp(who) }
            return
        }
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
        stopBeacons() // the burst's frames go on in its beacons' sequence
        val s = session
        if (!state.canSpeak || s == null) {
            sequence = 0
            return
        }
        val packet =
            try {
                MumbleVoicePacket.buildOutbound(sequence, opus, last)
            } catch (_: IllegalArgumentException) {
                log.warning("dropped a voice frame of ${opus.size} bytes")
                return
            }
        s.sendVoice(packet)
        if (sequence == 0L) firstFrame = 0L
        // k: the frame's index in its burst, beacons ahead of it not counted
        if (timing) logTiming("tx.write k=${(sequence - firstFrame) / SEQUENCE_STEP} seq=$sequence last=${if (last) 1 else 0}")
        sequence = if (last) 0 else sequence + SEQUENCE_STEP
    }

    // A train runs from a burst's start only (sequence 0, nothing sent yet), and only while we may speak.
    private fun startBeacons() {
        if (!beacons || beaconTrain != null || sequence != 0L || !state.canSpeak) return
        var left = BEACON_MAX_MS / BEACON_MS
        beacon()
        beaconTrain = every(BEACON_MS) { if (--left > 0) beacon() else endBeacons() }
    }

    private fun beacon() {
        val s = session
        if (!state.canSpeak || s == null) return // speak() ends the train with the burst's next frame or unkey
        s.sendVoice(MumbleVoicePacket.buildKeyUp(sequence))
        if (timing) logTiming("tx.beacon k=${sequence / BEACON_STEP}")
        sequence += BEACON_STEP
    }

    // A train no frame followed ends with no packet, and the next burst starts afresh.
    private fun endBeacons() {
        if (stopBeacons()) sequence = 0
    }

    // True if a train ran.
    private fun stopBeacons(): Boolean {
        val train = beaconTrain ?: return false
        train.cancel(false)
        beaconTrain = null
        firstFrame = sequence // the burst's frames, or its terminator, go on from here
        return true
    }

    // Sends one UserState with what is due and not out already: the wanted join once Nets allows it, or else the
    // wanted listeners once Nets allows them and the removal of every listener nobody wants, by channel id, so on
    // the root and the containers too. A join always goes alone: Murmur checks it first and drops the rest of a
    // refused one unseen, and on a move it flushes us between a refused add's PermissionDenied and the echo that
    // still names that add, which would lift the block that hides it. Nothing goes out within SELF_STATE_GAP_MS of
    // the last one; the end of that gap and the answer timer each call this again.
    private fun sendWanted() {
        if (link != Link.SYNCED || pacing != null) return
        val state = Mumble.UserState.newBuilder().setSession(self)
        val join =
            wanted?.takeIf { it != requested && it != nets.currentPath(self) && nets.canJoin(it) }?.let { path ->
                nets.idOf(path)?.let { path to it }
            }
        if (leaving && requested == null && nets.currentPath(self) == null) leaving = false // out of every net already
        if (join != null) {
            state.setChannelId(join.second)
            requested = join.first
        } else if (leaving && nets.canEnterRoot()) {
            state.setChannelId(Nets.ROOT)
            leaving = false
            log.info("leave: moving to the root")
        } else if (!listenerChanges(state)) {
            return
        }
        send(MumbleMessageType.USER_STATE, state.build())
        pacing =
            later(SELF_STATE_GAP_MS) {
                pacing = null
                sendWanted()
            }
        answerTimer?.cancel(false)
        answerTimer =
            later(ANSWER_TIMEOUT_MS) {
                answerTimer = null
                requested = null
                adding = null
                removing.clear()
                sendWanted()
                publishNow() // a forgotten join no longer holds talk back
            }
    }

    // Puts the due listener changes into [state]; false if none is due. One add at most is in flight, so a listener
    // limit, which names no channel, names exactly that add, and Murmur made no other one to hide.
    private fun listenerChanges(state: Mumble.UserState.Builder): Boolean {
        val listening = nets.listening(self)
        val add =
            if (adding != null) {
                null
            } else {
                wantedListens.filter { it !in listening && nets.canListen(it) }.sorted().firstNotNullOfOrNull { path ->
                    nets.idOf(path)?.let { path to it }
                }
            }
        val remove = nets.listeningIds(self).filter { nets.netOf(it) !in wantedListens && it !in removing }.sorted()
        add?.let { (path, id) ->
            state.addListeningChannelAdd(id)
            adding = path
        }
        state.addAllListeningChannelRemove(remove)
        removing += remove
        return add != null || remove.isNotEmpty()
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
                lostNet = lost,
            )
        // Murmur handles our UserStates and voice in order: while a join elsewhere is unanswered, a frame may land there.
        val chosen = wanted.takeIf { requested == null || it == requested }
        publish(if (link == Link.SYNCED) nets.into(base, self, chosen) else base)
    }

    private fun publish(s: VoiceState) {
        if (s == state) return
        state = s
        callback { onState(s) }
    }

    // [awake], guarded as a callback is, but also during the shutdown: the CPU must be let go.
    private fun keep(ms: Long) {
        try {
            awake(ms)
        } catch (e: Exception) {
            log.warning("the keep-awake hook threw ${e.javaClass.simpleName}")
        }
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

        /** How late a Ping or a timeout may run before the CPU may sleep under it. */
        const val AWAKE_SLACK_MS = 2_000L

        /** The CPU kept awake for a dial: the connect's bound and the handshake's ([MumbleSession.READ_TIMEOUT_MS]). */
        const val DIAL_AWAKE_MS = MumbleSession.CONNECT_TIMEOUT_MS + MumbleSession.READ_TIMEOUT_MS + AWAKE_SLACK_MS

        /** The backoffs of a tier the CPU stays awake through (about a minute of NORMAL), so a refusal loop lets it sleep. */
        const val AWAKE_ATTEMPTS = 6

        /** A speaker leaves the talker list this long after their last frame. */
        const val TALKER_TTL_MS = 600L

        /** A join or listener change with no answer by then is forgotten and sent again. */
        const val ANSWER_TIMEOUT_MS = 3_000L

        /** The least time between two of our UserStates: Murmur's default messagelimit is 1 per second. */
        const val SELF_STATE_GAP_MS = 1_000L

        // Mumble 1.4.0: listeners work, and Murmur keeps the legacy voice framing (plan §5.3).
        private const val PROTOCOL_1_4_0 = 0x0001_0400
        private const val RELEASE = "OpenDefence Voice"

        // The sequence counts 10 ms units, and v1 sends 20 ms frames like the browser.
        private const val SEQUENCE_STEP = 2

        /** A key-up beacon goes out this often while our press waits for its first frame. */
        const val BEACON_MS = 50L

        /** A train's longest run: past a cold SCO press's wait for its link (ScoLink's 3 s) and its priming. */
        const val BEACON_MAX_MS = 5_000L

        private const val BEACON_STEP = BEACON_MS / 10
    }
}
