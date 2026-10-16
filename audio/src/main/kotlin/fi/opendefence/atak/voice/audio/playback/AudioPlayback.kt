// SPDX-License-Identifier: Apache-2.0
package fi.opendefence.atak.voice.audio.playback

import fi.opendefence.atak.voice.audio.Timing
import fi.opendefence.atak.voice.audio.WarnLimiter
import fi.opendefence.atak.voice.audio.codec.FRAME_SAMPLES
import fi.opendefence.atak.voice.audio.codec.OpusDecoder
import fi.opendefence.atak.voice.audio.codec.SAMPLE_RATE_HZ
import fi.opendefence.atak.voice.audio.codec.opusSamples
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/** Decoders kept at once; the least recently used one goes first (REV 10, P11). */
internal const val DECODER_LRU = 32

/** A decoder unused this long is closed; a session whose decoder fails is muted this long. */
internal const val DECODER_IDLE_MS = 30_000L

/** Packets waiting for the playback thread; more are dropped (plan §11.3). */
internal const val PLAY_QUEUE_MAX = 256

/**
 * Decoded audio one speaker may hold, the oldest dropped first, so a flood of packets cannot grow memory: what
 * buffers while focus and SCO come up (SCO takes 1-2 s typically, [SCO_PENDING_MAX_MS] at most), so a cold burst
 * keeps its first words.
 */
internal const val SPEAKER_BACKLOG_SAMPLES = (SAMPLE_RATE_HZ * SCO_PENDING_MAX_MS / 1000).toInt()

/** A speaker's queue starts this big and doubles as it fills, up to [SPEAKER_BACKLOG_SAMPLES]. */
private const val QUEUE_START_SAMPLES = 8 * FRAME_SAMPLES

/**
 * Decoder failures that mute a session for [DECODER_IDLE_MS] once they fall within [DECODER_IDLE_MS] of each other,
 * whether good packets come between them or not.
 */
internal const val DECODE_FAILURES_MAX = 3

/** D43: the jitter cushion a link starts with, in ms, and its bounds. */
internal const val CUSHION_START_MS = 60
internal const val CUSHION_MIN_MS = 20
internal const val CUSHION_MAX_MS = 60

/** The cushion is the 99th percentile of the last this many frames' delays: at most 1 % come too late for it. */
internal const val DELAYS_KEPT = 1_000

/** It is learned once this many frames counted, the fewest whose 1 % is a frame. */
internal const val DELAYS_MIN = 100

/** Frames within [SETTLE_MS] of the link's first packet after [LINK_QUIET_MS] without one count in no delay. */
internal const val LINK_QUIET_MS = 1_000L
internal const val SETTLE_MS = 400L

private const val SAMPLES_PER_MS = SAMPLE_RATE_HZ / 1000

/** D13: a playing speaker that holds this much more than the cushion drops its oldest audio down to the cushion. */
internal const val TRIM_ABOVE_MS = 140

/** The trim's crossfade at the cut: 5 ms. */
internal const val TRIM_FADE_SAMPLES = 5 * SAMPLES_PER_MS

/**
 * Incoming voice and tones, from Opus packets to the mix the writer pulls (Playout).
 *
 * [play] runs on any thread (the binder pool) and never blocks: it counts the packet in an atomic pending count,
 * drops it while [PLAY_QUEUE_MAX] wait, and otherwise wakes the playback thread. Decoding and the requests run on
 * that thread, which [schedule] posts to after a delay and returns the cancel for (production: odvoice-play's
 * Handler); [pull] and [toneWritten] run on the writer's (odvoice-out).
 *
 * One decoder per speaker session, at most [DECODER_LRU]; a timer closes a decoder idle for [DECODER_IDLE_MS], with
 * or without later traffic. A session whose decoder fails to build, or throws [DECODE_FAILURES_MAX] times within
 * [DECODER_IDLE_MS] (good packets between them or not), is muted for [DECODER_IDLE_MS], so bad packets cost at most
 * [DECODE_FAILURES_MAX] decoders per session in that time, never one per packet.
 *
 * Each speaker's decoded audio waits in its own queue until the writer takes it, and the tone and the link's cushion
 * with it: the one state two threads write, against plan §11.3's one owner per state. One short lock guards it, under
 * which both threads only copy samples and set fields: no allocation, logging, IPC or blocking. The playback thread
 * adds what it decodes, grows a queue outside the lock, and tells the sink there is audio ([demand]). Each [pull] sums
 * [PULL_SAMPLES] from every playing speaker and the tone, clamped, silence where nobody plays. Speakers who talk at the
 * same time, Guard and the joined net among them, are summed sample by sample. A tone plays at once over the voice,
 * and is done once the write that carried its last sample returned ([toneWritten]).
 *
 * The jitter cushion, one per link (every speaker comes over the one TCP link) and kept for the service's life, is
 * learned as each burst begins (D43): the 99th percentile of the last [DELAYS_KEPT] frames' delays, within
 * [CUSHION_MIN_MS]-[CUSHION_MAX_MS], so at most 1 % of frames come later than the cushion; [CUSHION_START_MS] until
 * [DELAYS_MIN] frames counted. A frame's delay is its arrival less its place in the burst, the packets before it by
 * their TOC bytes ([opusSamples]), against the burst's frame that came soonest for its place. Frames within
 * [SETTLE_MS] of the link's first packet after [LINK_QUIET_MS] without one count in none, as a radio waking up holds
 * them. A speaker starts once it holds its level, the cushion and one frame, or once the cushion's time passed since its
 * burst's first audio came, whichever is first. One that runs dry mid-burst plays silence and resumes as soon as its
 * audio comes, with no new wait. A terminator ends its burst also when its packet's decode puts out nothing or fails. A
 * packet [TRACK_IDLE_MS] after the speaker's previous one begins a new burst, as one whose terminator was lost would
 * otherwise run on; the burst begins with the first audio from then on, as that packet's decode may put out none. What
 * a speaker's decoder still holds at its burst's terminator plays as that burst's last audio; at a stale gap it belongs
 * to the burst before the gap, and is dropped.
 *
 * D13's trim is the backstop that catches a speaker up after a stall: one that plays and holds more than the cushion
 * and [TRIM_ABOVE_MS] drops its oldest audio down to the cushion, cross-fading the cut over [TRIM_FADE_SAMPLES]. Audio
 * that came while no track played (a cold start, a reopen) is never trimmed: a speaker that holds any is left alone
 * until its queue has run empty, so a cold burst loses no words.
 *
 * Timing (M2, [Timing]): each packet's arrival and decode; a speaker's start, logged between the pull that mixed it
 * and its write, with 1 when [trackOpen] said the track was open already when its audio came (warm) and the cushion in
 * ms; a playing speaker that ran dry before its burst ended, logged when the burst's next audio comes; and each trim,
 * with the ms it dropped. No line names the speaker: its session number, with Murmur's session-to-name map, would tell
 * who talked when.
 */
internal class AudioPlayback(
    private val newDecoder: () -> OpusDecoder,
    private val now: () -> Long,
    private val schedule: (delayMs: Long, task: Runnable) -> () -> Unit,
    private val trackOpen: () -> Boolean,
    private val demand: () -> Unit,
) {
    private val pending = AtomicInteger()
    private val requests = ConcurrentLinkedQueue<Request>()
    private val woken = AtomicBoolean()
    private val dropWarning = WarnLimiter(now)

    // The playback thread's own.
    private val speakers = LinkedHashMap<Int, Speaker>(DECODER_LRU, 0.75f, true) // access order: eldest = LRU
    private val muted = HashMap<Int, Long>()
    private val failures = HashMap<Int, ArrayDeque<Long>>() // per session, outliving its Speaker
    private val decoderWarning = WarnLimiter(now)
    private var cancelExpiry: (() -> Unit)? = null
    private val delays = IntArray(DELAYS_KEPT) // the frames' delays in ms, a ring written at [delayAt]
    private var delayCount = 0
    private var delayAt = 0
    private var heardAt = Long.MIN_VALUE / 2 // the link's last packet
    private var settleUntil = 0L // frames before it count in no delay

    // Under [lock], shared with the writer: every speaker's queue and play state, the speakers mixed, the tone, the
    // link's cushion in ms.
    private val lock = Any()
    private val mixing = ArrayList<Speaker>(DECODER_LRU)
    private var tone: Tone? = null
    private var cushionMs = CUSHION_START_MS

    // The writer's own.
    private val sum = IntArray(PULL_SAMPLES)
    private val startedWarm = BooleanArray(DECODER_LRU)
    private var started = 0
    private var startCushion = 0 // the cushion the last pull's starts waited for
    private var ended: Tone? = null // the tone whose last sample the last pull took

    /** Packets counted but not yet taken by the playback thread. */
    internal val waiting: Int
        get() = pending.get()

    /** The link's cushion, in ms. */
    internal val cushion: Int
        get() = synchronized(lock) { cushionMs }

    /**
     * Any thread. Dropped while [PLAY_QUEUE_MAX] packets wait. An empty [opus] carries only the end of a burst.
     * [last] is the binder contract's end-of-burst flag: a speaker that runs dry before it is not done talking.
     */
    fun play(
        session: Int,
        opus: ByteArray,
        last: Boolean,
    ) {
        Timing.event("rx.play last=%d", if (last) 1 else 0)
        while (true) {
            val waiting = pending.get()
            if (waiting >= PLAY_QUEUE_MAX) {
                dropWarning.warn("playback queue full: dropping voice packets")
                return
            }
            // A compare-and-set, never an increment that is undone: the count itself never passes the bound.
            if (pending.compareAndSet(waiting, waiting + 1)) break
        }
        submit(Request.Packet(session, opus, last))
    }

    /**
     * Any thread. Mixes [pcm] over the voice and calls [done] once the write that carried its last sample returned,
     * on the writer's thread: played when that write went whole into a playing track, with the audio the track then
     * held not yet played. A tone the sink drops is done at once, not played. A newer tone replaces an older one,
     * which then never calls done. Returns the cancel handle.
     */
    fun tone(
        pcm: ShortArray,
        done: (played: Boolean, queuedMs: Long) -> Unit,
    ): () -> Unit {
        val t = Tone(pcm, done)
        submit(Request.PlayTone(t))
        return { submit(Request.CancelTone(t)) }
    }

    /** Any thread. Closes every decoder and drops queued audio and the tone; later packets start afresh. */
    fun clear() = submit(Request.Clear)

    /** The playback thread: the most audio a speaker or the tone holds for the writer, in samples. */
    fun queued(): Int =
        synchronized(lock) {
            var most = tone?.left ?: 0
            for (i in 0 until mixing.size) most = maxOf(most, mixing[i].queued)
            most
        }

    /** The playback thread, for a sink that failed: every speaker's audio goes, and the tone, as not played. */
    fun discard() {
        val dropped =
            synchronized(lock) {
                for (i in 0 until mixing.size) mixing[i].drop()
                tone.also { tone = null }
            }
        dropped?.done?.invoke(false, 0L)
    }

    /**
     * The writer: [PULL_SAMPLES] of the mix into [out], silence where nobody plays. Returns [PULLED_AUDIBLE] when a
     * speaker or the tone played, [PULLED_TONE_END] when the tone's last sample is in [out], and [PULLED_BURST_END]
     * when a burst played out in it and no other speaker's audio plays or waits.
     */
    fun pull(out: ShortArray): Int {
        sum.fill(0)
        started = 0
        var flags = 0
        var burstEnded = false
        var busy = false // a speaker plays on, or waits to start
        val t = now()
        synchronized(lock) {
            startCushion = cushionMs
            val level = level()
            for (i in 0 until mixing.size) {
                val s = mixing[i]
                if (!s.playing && s.queued > 0 && (s.queued >= level || t - s.firstAt >= cushionMs)) {
                    s.playing = true
                    startedWarm[started++] = !s.cold
                }
                if (!s.playing) {
                    if (s.queued > 0) busy = true
                    continue
                }
                val n = s.takeInto(sum)
                if (n > 0) flags = flags or PULLED_AUDIBLE
                if (s.queued == 0 && s.over) {
                    s.playing = false // its burst played out
                    burstEnded = true
                } else {
                    busy = true
                    if (n < PULL_SAMPLES) s.dry = true
                }
            }
            if (burstEnded && !busy) flags = flags or PULLED_BURST_END
            val tn = tone
            if (tn != null) {
                if (tn.takeInto(sum)) flags = flags or PULLED_AUDIBLE
                if (tn.finished) {
                    tone = null
                    ended = tn
                    flags = flags or PULLED_TONE_END
                }
            }
        }
        for (i in out.indices) out[i] = sum[i].coerceIn(Short.MIN_VALUE.toInt(), Short.MAX_VALUE.toInt()).toShort()
        for (i in 0 until started) Timing.event("rx.mix warm=%d cushion=%d", if (startedWarm[i]) 1 else 0, startCushion.toLong())
        return flags
    }

    /** The writer, once the write of a pull with [PULLED_TONE_END] returned: that tone is done. */
    fun toneWritten(
        played: Boolean,
        queuedMs: Long,
    ) {
        val t = ended ?: return
        ended = null
        t.done(played, queuedMs)
    }

    private fun submit(r: Request) {
        requests += r
        if (woken.compareAndSet(false, true)) schedule(0, Runnable { drain() })
    }

    /** The playback thread: takes every request, tells the sink about new audio, and keeps the expiry timer. */
    private fun drain() {
        woken.set(false)
        var fed = false
        while (true) {
            val r = requests.poll() ?: break
            fed = handle(r) || (fed && r !== Request.Clear) // a clear drops the audio that came before it
        }
        if (fed) demand()
        armExpiry()
    }

    /** True when the request gave the writer audio. */
    private fun handle(r: Request): Boolean {
        when (r) {
            is Request.Packet -> {
                pending.decrementAndGet()
                return receive(r)
            }

            is Request.PlayTone -> {
                synchronized(lock) { tone = r.tone }
                return true
            }

            is Request.CancelTone -> {
                synchronized(lock) { if (tone === r.tone) tone = null }
            }

            Request.Clear -> {
                speakers.values.forEach { it.decoder?.close() }
                speakers.clear()
                synchronized(lock) {
                    mixing.clear()
                    tone = null
                }
                muted.clear()
                failures.clear()
                cancelExpiry?.invoke()
                cancelExpiry = null
            }
        }
        return false
    }

    private fun receive(p: Request.Packet): Boolean {
        val t = now()
        if (t - heardAt >= LINK_QUIET_MS) settleUntil = t + SETTLE_MS
        heardAt = t
        muted[p.session]?.let { until ->
            if (t < until) return false
            muted.remove(p.session)
        }
        if (p.opus.isEmpty()) {
            // A terminator alone: the speaker's burst is over, with what its decoder still held, and running dry now
            // is no dry run.
            val s = speakers[p.session] ?: return false
            val tail = s.decoder?.let(::drained) ?: ShortArray(0)
            synchronized(lock) { s.dry = false }
            return queue(s, tail, true, t)
        }
        val speaker = speakers[p.session] ?: admit(p.session, t)
        if (t - speaker.lastUsed >= TRACK_IDLE_MS) {
            speaker.stale = true
            speaker.decoder?.let(::drained) // what it still held is the burst before the gap's, too late to play
        }
        speaker.lastUsed = t
        val decoder =
            speaker.decoder ?: try {
                newDecoder().also { speaker.decoder = it }
            } catch (e: Exception) {
                mute(p.session, t, "no decoder for a speaker", e)
                return false
            }
        val decoding = System.nanoTime()
        val pcm =
            try {
                decoder.decode(p.opus).let { if (p.last) it + drained(decoder) else it }
            } catch (e: Exception) {
                // The next packet gets a fresh decoder, until the failures within the window reach the bound.
                speaker.decoder = null
                decoder.close()
                if (p.last) synchronized(lock) { speaker.end() } // its audio is lost, not the burst's end
                if (failed(p.session, t)) mute(p.session, t, "a speaker's decoder keeps failing", e)
                return false
            }
        Timing.event("rx.dec dur=%d", System.nanoTime() - decoding)
        if (speaker.over || speaker.stale) begin(speaker)
        note(speaker, opusSamples(p.opus), t)
        return queue(speaker, pcm, p.last, t)
    }

    /** Hands [pcm] to the writer; a queue too small for it grows outside the lock. */
    private fun queue(
        s: Speaker,
        pcm: ShortArray,
        last: Boolean,
        t: Long,
    ): Boolean {
        if (pcm.isEmpty()) {
            if (last) synchronized(lock) { s.end() }
            return false
        }
        val open = trackOpen()
        val need = synchronized(lock) { if (s.fits(pcm.size)) 0 else s.queued + pcm.size }
        val bigger = if (need > 0) ShortArray(maxOf(need, 2 * s.ring.size).coerceAtMost(SPEAKER_BACKLOG_SAMPLES)) else null
        var cut = 0
        val resumed =
            synchronized(lock) {
                bigger?.let { s.moveTo(it) }
                add(s, pcm, last, open, t).also { cut = trim(s) }
            }
        if (resumed) Timing.event("rx.dry")
        if (cut > 0) Timing.event("rx.trim ms=%d", (cut / SAMPLES_PER_MS).toLong())
        return true
    }

    /** A burst begins: its frames' delays count from its own, and the cushion is learned from the frames before. */
    private fun begin(s: Speaker) {
        s.place = 0
        s.base = Long.MAX_VALUE
        if (delayCount < DELAYS_MIN) return
        val sorted = delays.copyOf(delayCount).apply { sort() }
        val ms = sorted[(delayCount * 99 + 99) / 100 - 1].coerceIn(CUSHION_MIN_MS, CUSHION_MAX_MS)
        synchronized(lock) { cushionMs = ms }
    }

    /** A packet of [n] samples of [s]'s burst came at [t]: its delay counts, unless the link is settling (see the class). */
    private fun note(
        s: Speaker,
        n: Int,
        t: Long,
    ) {
        val x = t - s.place / SAMPLES_PER_MS
        s.base = minOf(s.base, x)
        s.place += n
        if (t < settleUntil) return
        delays[delayAt] = minOf(x - s.base, CUSHION_MAX_MS + 1L).toInt()
        delayAt = (delayAt + 1) % DELAYS_KEPT
        if (delayCount < DELAYS_KEPT) delayCount++
    }

    /** Under [lock]: what a speaker holds when it plays in step, the cushion and one frame, in samples. */
    private fun level() = cushionMs * SAMPLES_PER_MS + FRAME_SAMPLES

    /** Under [lock]: D13's trim of [s] (see the class); returns the samples it dropped. */
    private fun trim(s: Speaker): Int {
        val keep = cushionMs * SAMPLES_PER_MS
        if (!s.playing || s.cold || s.queued <= keep + TRIM_ABOVE_MS * SAMPLES_PER_MS) return 0
        val cut = s.queued - keep
        s.skip(cut)
        return cut
    }

    /**
     * Under [lock]: [pcm] joins [s]'s queue, [open] when a track played as it came. It begins a new burst after a
     * terminator or a stale gap, and otherwise ends a dry run. True when it ended one.
     */
    private fun add(
        s: Speaker,
        pcm: ShortArray,
        last: Boolean,
        open: Boolean,
        t: Long,
    ): Boolean {
        var resumed = false
        if (s.over || s.stale) {
            s.over = false
            s.stale = false
            s.dry = false
            if (s.queued == 0) s.playing = false // a new start wait, unless the last burst's audio still plays
        } else if (s.dry) {
            s.dry = false
            resumed = true
        }
        if (s.queued == 0) {
            if (!s.playing) s.firstAt = t
            s.cold = false
        }
        if (!open) s.cold = true
        s.put(pcm)
        if (last) s.end()
        return resumed
    }

    /** What [d] still holds; nothing when that fails, as the next decode then finds the codec broken. */
    private fun drained(d: OpusDecoder): ShortArray =
        try {
            d.drain()
        } catch (_: Exception) {
            ShortArray(0)
        }

    /** Records a decoder failure; true once [DECODE_FAILURES_MAX] fall within [DECODER_IDLE_MS]. */
    private fun failed(
        session: Int,
        t: Long,
    ): Boolean {
        val times = failures.getOrPut(session) { ArrayDeque() }
        while (times.isNotEmpty() && t - times.first() >= DECODER_IDLE_MS) times.removeFirst()
        times.addLast(t)
        return times.size >= DECODE_FAILURES_MAX
    }

    private fun admit(
        session: Int,
        t: Long,
    ): Speaker {
        if (speakers.size >= DECODER_LRU) forget(speakers.keys.first())
        val s = Speaker(t)
        speakers[session] = s
        synchronized(lock) { mixing += s }
        return s
    }

    /** The session's speaker goes: its decoder closes and the writer no longer mixes it. */
    private fun forget(session: Int) {
        val s = speakers.remove(session) ?: return
        synchronized(lock) { mixing -= s }
        s.decoder?.close()
    }

    /** Drops the session's decoder and audio for [DECODER_IDLE_MS]. The warning is rate-limited and has no trace. */
    private fun mute(
        session: Int,
        t: Long,
        what: String,
        e: Exception,
    ) {
        forget(session)
        failures.remove(session)
        muted[session] = t + DECODER_IDLE_MS
        decoderWarning.warn("$what (${e.javaClass.simpleName}): muted for ${DECODER_IDLE_MS / 1000} s")
    }

    /**
     * While a decoder is open, a session muted or a failure counted, a timer closes and forgets the expired ones,
     * traffic or not.
     */
    private fun armExpiry() {
        if (cancelExpiry != null) return
        val opened = speakers.values.map { it.lastUsed + DECODER_IDLE_MS }
        val counted = failures.values.map { it.last() + DECODER_IDLE_MS }
        val due = (opened + muted.values + counted).minOrNull() ?: return
        cancelExpiry = schedule((due - now()).coerceAtLeast(0), Runnable { expire() })
    }

    private fun expire() {
        cancelExpiry = null
        val t = now()
        muted.values.removeAll { it <= t }
        failures.values.removeAll { t - it.last() >= DECODER_IDLE_MS }
        speakers.filterValues { t - it.lastUsed >= DECODER_IDLE_MS }.keys.forEach(::forget)
        armExpiry()
    }

    private sealed interface Request {
        class Packet(
            val session: Int,
            val opus: ByteArray,
            val last: Boolean,
        ) : Request

        class PlayTone(
            val tone: Tone,
        ) : Request

        class CancelTone(
            val tone: Tone,
        ) : Request

        object Clear : Request
    }

    /**
     * One speaker: its decoder (none after a failure, until its next packet), whether a stale gap began a burst that
     * has had no audio yet, and its burst's place and soonest frame, the playback thread's; and under [lock] the audio
     * the writer has not taken, a ring of [ring] from [head], and how it plays.
     */
    private class Speaker(
        var lastUsed: Long,
    ) {
        var decoder: OpusDecoder? = null
        var stale = false
        var place = 0L // where the burst's next packet starts, by the packets' TOC bytes, in samples
        var base = 0L // the soonest any of the burst's frames came: its arrival less its place, in ms
        var ring = ShortArray(QUEUE_START_SAMPLES)
        private var head = 0
        var queued = 0
            private set
        var playing = false // from its start until its burst played out, dry runs included
        var cold = false // it holds audio that came while no track played
        var firstAt = 0L // when the audio it starts with came
        var over = true // its burst's last packet came
        var dry = false // it ran dry while playing, before its burst was over

        fun fits(n: Int) = queued + n <= ring.size || ring.size == SPEAKER_BACKLOG_SAMPLES

        /** Appends what fits of [pcm], the oldest audio dropped for it past the ring's size. */
        fun put(pcm: ShortArray) {
            val n = minOf(pcm.size, ring.size)
            val excess = queued + n - ring.size
            if (excess > 0) {
                head = (head + excess) % ring.size
                queued -= excess
            }
            val at = (head + queued) % ring.size
            val first = minOf(n, ring.size - at)
            System.arraycopy(pcm, pcm.size - n, ring, at, first)
            System.arraycopy(pcm, pcm.size - n + first, ring, 0, n - first)
            queued += n
        }

        /** Adds up to [sum]'s size into it; returns how many samples it had. */
        fun takeInto(sum: IntArray): Int {
            val n = minOf(sum.size, queued)
            var at = head
            for (i in 0 until n) {
                sum[i] += ring[at]
                if (++at == ring.size) at = 0
            }
            head = at
            queued -= n
            return n
        }

        /** Drops the oldest [n] samples, the [TRIM_FADE_SAMPLES] that would have played next fading into the kept. */
        fun skip(n: Int) {
            val to = (head + n) % ring.size
            for (i in 0 until TRIM_FADE_SAMPLES) {
                val gone = ring[(head + i) % ring.size]
                val k = (to + i) % ring.size
                ring[k] = ((gone * (TRIM_FADE_SAMPLES - i) + ring[k] * i) / TRIM_FADE_SAMPLES).toShort()
            }
            head = to
            queued -= n
        }

        fun moveTo(bigger: ShortArray) {
            val first = minOf(queued, ring.size - head)
            System.arraycopy(ring, head, bigger, 0, first)
            System.arraycopy(ring, 0, bigger, first, queued - first)
            ring = bigger
            head = 0
        }

        fun end() {
            over = true
            dry = false
        }

        fun drop() {
            head = 0
            queued = 0
            playing = false
            dry = false
        }
    }

    private class Tone(
        private val pcm: ShortArray,
        val done: (played: Boolean, queuedMs: Long) -> Unit,
    ) {
        private var position = 0
        val left: Int
            get() = pcm.size - position
        val finished: Boolean
            get() = position >= pcm.size

        fun takeInto(sum: IntArray): Boolean {
            if (finished) return false
            val n = minOf(sum.size, pcm.size - position)
            for (k in 0 until n) sum[k] += pcm[position + k]
            position += n
            return true
        }
    }
}
