// SPDX-License-Identifier: Apache-2.0
package fi.opendefence.atak.voice.audio.playback

import fi.opendefence.atak.voice.audio.Timing
import fi.opendefence.atak.voice.audio.WarnLimiter
import fi.opendefence.atak.voice.audio.codec.FRAME_SAMPLES
import fi.opendefence.atak.voice.audio.codec.OpusDecoder
import fi.opendefence.atak.voice.audio.codec.SAMPLE_RATE_HZ
import fi.opendefence.atak.voice.audio.codec.opusSamples
import fi.opendefence.atak.voice.audio.focus.WARM_WINDOW_MS
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/** Decoders kept at once; the least recently used one goes first (REV 10, P11). */
internal const val DECODER_LRU = 32

/** A decoder unused this long is closed; a session whose decoder fails is muted this long. */
internal const val DECODER_IDLE_MS = 30_000L

/** Packets counted and not yet handled, waiting for the playback thread or in its decoder; more are dropped (plan §11.3). */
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

/** The most concealment a speaker gets in a row before it stalls: 60 ms. */
internal const val CONCEAL_MAX_SAMPLES = 60 * SAMPLES_PER_MS

/**
 * A 10 ms chunk whose samples all stay within this, -40 dBFS, is quiet: a speaker past its level may drop one inside a
 * pause. ponytail: a fixed level, so noise above it (a vehicle, wind) never drains; one set from the burst's own noise
 * floor if field backlogs need it.
 */
internal const val QUIET_PEAK = 328

/** Warm audio more than this past a speaker's level is cut down to it. */
internal const val CUT_ABOVE_MS = 1_000

/** The cross-fade where audio is cut, and where late audio replaces concealment: 5 ms. */
internal const val FADE_SAMPLES = 5 * SAMPLES_PER_MS

// A speaker's counts of its burst, in samples: concealment heard, late audio dropped, concealment decoded, quiet
// audio dropped, audio cut.
private const val CONCEALED = 0
private const val LATE = 1
private const val PLC = 2
private const val QUIET = 3
private const val CUT = 4
private const val COUNTS = 5

/**
 * Incoming voice and tones, from Opus packets to the mix the writer pulls (Playout).
 *
 * [play] runs on any thread (the binder pool) and never blocks: it counts the packet in an atomic pending count,
 * drops it while [PLAY_QUEUE_MAX] wait, and otherwise wakes the playback thread. Decoding and the requests run on
 * that thread, which [schedule] posts to after a delay and returns the cancel for (production: odvoice-play's
 * Handler); [pull] and [toneWritten] run on the writer's (odvoice-out).
 *
 * One decoder per speaker session, at most [DECODER_LRU]; a timer closes a decoder idle for [DECODER_IDLE_MS], with
 * or without later traffic, and once the link has been quiet for [WARM_WINDOW_MS], past nearly every reply gap, builds
 * a fresh spare in its place, one at most, which the next speaker without a decoder takes: a talker back after a pause
 * starts without building one on its burst's path (36-61 ms on an SM-A356B, VOICE-250MS-PLAN). A spare whose first
 * decode fails, as one does after the codec service restarted while it idled, gives way to a fresh decoder for the
 * same packet, with no failure counted. A session whose decoder fails to build, or throws [DECODE_FAILURES_MAX] times within
 * [DECODER_IDLE_MS] (good packets between them or not), is muted for [DECODER_IDLE_MS], so bad packets cost at most
 * [DECODE_FAILURES_MAX] decoders per session in that time, never one per packet.
 *
 * Each speaker's decoded audio waits in its own queue until the writer takes it, and the tone and the link's cushion
 * with it: the one state two threads write, against plan §11.3's one owner per state. One short lock guards it, under
 * which both threads only copy samples and set fields: no allocation, logging, IPC or blocking. The playback thread
 * adds what it decodes, grows a queue outside the lock, and tells the sink there is audio ([demand]). Each [pull] sums
 * [PULL_SAMPLES] from every playing speaker and the tone, clamped, silence where nobody plays. Speakers who talk at the
 * same time, Guard and the joined net among them, are summed sample by sample. A tone plays at once over the voice,
 * and is done once the write that carried its last sample returned ([toneWritten]). While [halfDuplex] holds
 * (transmitting on the fast track, which the call path's echo canceller does not see: D42), a pull takes the speakers'
 * audio as ever and plays none of it, and tells [drained] how many samples it took, which VOX's armed-run summary
 * counts; the tone still plays.
 *
 * The jitter buffer (D43) plays each speaker on a schedule. A speaker starts once it holds its level, the link's
 * cushion and one frame, or once the cushion's time passed since its burst's first audio came, whichever is first.
 * Once a playing speaker holds less than a pull and its burst is not over, the writer asks the playback thread to
 * conceal it: that decodes the TOC byte of the speaker's last packet alone, as a one-frame packet (code 0, RFC 6716
 * §3.2; VOICE-250MS-PLAN S1), at most [CONCEAL_MAX_SAMPLES] in a row, and owes the speaker as much audio. A decoder
 * that still holds output is left alone: the next packet brings it. Audio that comes while owed is late: the part
 * whose concealment played is dropped once decoded, the decode keeping the decoder's state, and the rest is written
 * over the concealment still queued, cross-faded in over [FADE_SAMPLES] where it does not follow the speaker's last
 * audio; owed concealment queued after it, decoded before it, goes. A speaker whose concealment is spent fades out
 * over [FADE_SAMPLES] and stalls once dry: the schedule re-anchors, so nothing is owed any more, and it resumes,
 * fading in, once it holds half the cushion and a frame, half the cushion's time after its audio came back, or once
 * its burst is over. Owed concealment still queued when its burst ends fades out at once.
 *
 * The cushion, one per link (every speaker comes over the one TCP link) and kept for the service's life, is learned
 * as each burst begins: the 99th percentile of the last [DELAYS_KEPT] frames' delays, within
 * [CUSHION_MIN_MS]-[CUSHION_MAX_MS], so at most 1 % of frames come later than the cushion; [CUSHION_START_MS] until
 * [DELAYS_MIN] frames counted. A frame's delay is its arrival less its place in the burst, the packets before it by
 * their TOC bytes ([opusSamples]), against the burst's frame that came soonest for its place. Frames within
 * [SETTLE_MS] of the link's first packet after [LINK_QUIET_MS] without one count in none, as a radio waking up holds
 * them.
 *
 * A playing speaker more than two pulls past its level, owing nothing, drops each 10 ms chunk inside a pause: one about
 * to play that is quiet ([QUIET_PEAK]), with the chunk it played last and the one after it quiet too, so a backlog, as
 * after a radio hold, drains through the talker's pauses with no word or stop lost (Android's speed control is refused
 * on fast tracks). Warm audio more than [CUT_ABOVE_MS] past the level is cut down to it, cross-fading over
 * [FADE_SAMPLES]. Audio that came while no track played (a cold start, a reopen) is never cut (M4): a speaker that
 * holds any drains through its pauses alone, and plays late, until its queue has run empty.
 *
 * A terminator ends its burst also when its packet's decode puts out nothing or fails. A packet [TRACK_IDLE_MS] after
 * the speaker's previous one begins a new burst, as one whose terminator was lost would otherwise run on; the burst
 * begins with the first audio from then on, as that packet's decode may put out none. What a speaker's decoder still
 * holds at its burst's terminator plays as that burst's last audio; at a stale gap it belongs to the burst before the
 * gap, and is dropped.
 *
 * Timing (M2, [Timing]): each packet's arrival and decode; each spare's build; a speaker's start, logged between the pull that mixed it
 * and its write, with 1 when [trackOpen] said the track was open already when its audio came (warm) and the cushion
 * in ms; and each burst that played out, in ms: the concealment heard, the late audio dropped, the concealment
 * decoded, the quiet audio dropped and the audio cut. No line names the speaker: its session number, with Murmur's
 * session-to-name map, would tell who talked when.
 */
internal class AudioPlayback(
    private val newDecoder: () -> OpusDecoder,
    private val now: () -> Long,
    private val schedule: (delayMs: Long, task: Runnable) -> () -> Unit,
    private val trackOpen: () -> Boolean,
    private val demand: () -> Unit,
    // halfDuplex has no default: without it, incoming voice would play on the fast track while we transmit, which the
    // call path's echo canceller does not see (D42), and in a VOX burst could hold VOX's gate open.
    private val halfDuplex: () -> Boolean,
    private val drained: (samples: Int) -> Unit, // no default, so the service cannot drop it unseen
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
    private var spare: OpusDecoder? = null
    private var spareWanted = false // an idle decoder closed, and no spare was built in its place yet
    private var cancelSpare: (() -> Unit)? = null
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
    private val unheard = IntArray(PULL_SAMPLES) // where a muted pull's voice goes
    private val startedWarm = BooleanArray(DECODER_LRU)
    private var started = 0
    private var startCushion = 0 // the cushion the last pull's starts waited for
    private val endedCounts = IntArray(DECODER_LRU * COUNTS) // the counts of the bursts that played out in it
    private var finished = 0
    private var ended: Tone? = null // the tone whose last sample the last pull took

    /**
     * Packets counted and not yet handled: waiting for the playback thread or in its decoder, so a packet counts until
     * its audio is queued (Vox's busy rule).
     */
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

    /**
     * Any thread, reading under the mix's lock: the most audio a speaker or the tone holds for the writer, in samples.
     * The sink asks on the playback thread, and VOX's open on odvoice-audio, once per open (Vox's busy rule).
     */
    fun queued(): Int =
        synchronized(lock) {
            var most = tone?.left ?: 0
            for (i in 0 until mixing.size) most = maxOf(most, mixing[i].queued)
            most
        }

    /**
     * Any thread, reading under the mix's lock: whether a speaker is mid-burst, its terminator still to come, with audio
     * queued or playing, or stalled with none queued, and its last audio less than [TRACK_IDLE_MS] old, which bounds a
     * terminator that never comes. VOX's open asks, once per open (Vox's busy rule), as [queued] misses a stall.
     */
    fun talking(): Boolean {
        val t = now()
        synchronized(lock) {
            for (i in 0 until mixing.size) {
                val s = mixing[i]
                if (!s.over && (s.playing || s.queued > 0) && t - s.lastAt < TRACK_IDLE_MS) return true
            }
        }
        return false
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
     * when a burst played out in it and no other speaker's audio plays or waits. A speaker it leaves short is
     * concealed (see the class). A pull [filling] a new track's buffer, ahead of its clock, takes from a speaker only
     * what it holds past its level and a pull, so its cushion stays its own.
     */
    fun pull(
        out: ShortArray,
        filling: Boolean = false,
    ): Int {
        sum.fill(0)
        started = 0
        finished = 0
        var flags = 0
        var burstEnded = false
        var busy = false // a speaker plays on, or waits to start or resume
        var ask = false
        val t = now()
        val silent = halfDuplex()
        if (silent) unheard.fill(0)
        var muted = 0 // the samples a silent pull took
        synchronized(lock) {
            startCushion = cushionMs
            val level = level()
            val resume = cushionMs * SAMPLES_PER_MS / 2 + FRAME_SAMPLES
            for (i in 0 until mixing.size) {
                val s = mixing[i]
                if (!s.playing && s.queued > 0 && (s.queued >= level || t - s.firstAt >= cushionMs)) {
                    s.playing = true
                    startedWarm[started++] = !s.cold
                }
                if (s.stalled && (s.queued >= resume || s.over || (s.queued > 0 && t - s.firstAt >= cushionMs / 2))) {
                    s.stalled = false
                    s.fadeIn()
                }
                if (!s.playing || s.stalled) {
                    if (s.queued > 0 || s.stalled) busy = true
                    continue
                }
                if (filling && s.queued < level + PULL_SAMPLES) {
                    busy = true
                    continue
                }
                while (s.debt == 0 && s.lastQuiet && s.queued > level + 2 * PULL_SAMPLES && s.quiet(0) && s.quiet(PULL_SAMPLES)) {
                    s.skip(PULL_SAMPLES, fade = false) // inside a pause: both sides of the join are quiet
                    s.counts[QUIET] += PULL_SAMPLES
                }
                val n = s.takeInto(if (silent) unheard else sum)
                if (n > 0) flags = flags or PULLED_AUDIBLE
                if (silent) muted += n
                if (s.queued == 0 && s.over) {
                    s.playing = false // its burst played out
                    burstEnded = true
                    s.counts.copyInto(endedCounts, finished++ * COUNTS)
                } else {
                    busy = true
                    if (s.concealing >= CONCEAL_MAX_SAMPLES) {
                        if (n < PULL_SAMPLES) {
                            s.stalled = true
                            s.debt = 0 // the schedule re-anchors: its audio is no longer late
                        }
                    } else if (s.queued < PULL_SAMPLES && !s.over && !s.asked) {
                        s.asked = true
                        ask = true
                    }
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
        for (i in 0 until finished) {
            val c = i * COUNTS
            Timing.event(
                "rx.burst conceal=%d late=%d plc=%d quiet=%d cut=%d",
                ms(endedCounts[c + CONCEALED]),
                ms(endedCounts[c + LATE]),
                ms(endedCounts[c + PLC]),
                ms(endedCounts[c + QUIET]),
                ms(endedCounts[c + CUT]),
            )
        }
        if (muted > 0) drained(muted)
        if (ask) submit(Request.Conceal)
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
                try {
                    return receive(r)
                } finally {
                    pending.decrementAndGet() // once its audio is queued: [waiting] counts it through its decode
                }
            }

            is Request.PlayTone -> {
                synchronized(lock) { tone = r.tone }
                return true
            }

            is Request.CancelTone -> {
                synchronized(lock) { if (tone === r.tone) tone = null }
            }

            Request.Conceal -> {
                conceal()
            }

            Request.Clear -> {
                speakers.values.forEach { it.decoder?.close() }
                speakers.clear()
                spare?.close()
                spare = null
                spareWanted = false
                cancelSpare?.invoke()
                cancelSpare = null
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
            // A terminator alone: the speaker's burst is over, with what its decoder still held, unless that came
            // before a stale gap, as for audio: a press with no audio ends with a terminator alone, seconds later.
            val s = speakers[p.session] ?: return false
            val held = s.decoder?.let(::drained) ?: ShortArray(0)
            val tail = if (t - s.lastUsed >= TRACK_IDLE_MS) ShortArray(0) else held
            return queue(s, tail, true, t)
        }
        val speaker = speakers[p.session] ?: admit(p.session, t)
        if (t - speaker.lastUsed >= TRACK_IDLE_MS) {
            speaker.stale = true
            speaker.decoder?.let(::drained) // what it still held is the burst before the gap's, too late to play
        }
        speaker.lastUsed = t
        val spared = speaker.decoder == null && spare != null
        val decoder =
            speaker.decoder ?: try {
                (spare ?: newDecoder()).also {
                    spare = null
                    speaker.decoder = it
                }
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
                if (spared) return receive(p) // the spare's fault, not the session's: a fresh one takes the packet
                if (p.last) synchronized(lock) { speaker.end() } // its audio is lost, not the burst's end
                if (failed(p.session, t)) mute(p.session, t, "a speaker's decoder keeps failing", e)
                return false
            }
        speaker.toc = (p.opus[0].toInt() and 0xFC).toByte() // code 0: one frame, the only code a TOC byte alone can be
        Timing.event("rx.dec dur=%d", System.nanoTime() - decoding)
        if (speaker.over || speaker.stale) begin(speaker)
        note(speaker, opusSamples(p.opus), t)
        return queue(speaker, pcm, p.last, t)
    }

    /**
     * Each speaker the writer asked to conceal that still plays short of a pull, mid-burst, gets its last packet's TOC
     * byte decoded alone, as long as its concealment in a row stays under [CONCEAL_MAX_SAMPLES]. One with no decoder,
     * or whose last packet is [TRACK_IDLE_MS] old, has its concealment spent instead, so it stalls once dry, as has one
     * whose decode puts out nothing; one whose decoder still holds output is skipped, as the next packet brings it. A
     * decode that fails counts as the decoder's failure.
     */
    private fun conceal() {
        val t = now()
        for ((session, s) in speakers.entries.toList()) { // a mute below forgets a speaker
            val decoder = s.decoder
            val toc = s.toc
            val can = decoder != null && toc != null && t - s.lastUsed < TRACK_IDLE_MS
            val due =
                synchronized(lock) {
                    val asked = s.asked
                    s.asked = false
                    val due = asked && s.playing && !s.stalled && !s.over && s.queued < PULL_SAMPLES && s.concealing < CONCEAL_MAX_SAMPLES
                    if (due && !can) s.spend()
                    due
                }
            if (!due || !can || decoder.holding) continue
            val pcm =
                try {
                    decoder.decode(byteArrayOf(toc))
                } catch (e: Exception) {
                    s.decoder = null
                    decoder.close()
                    if (failed(session, t)) mute(session, t, "a speaker's decoder keeps failing", e)
                    continue
                }
            s.seam = true
            synchronized(lock) { if (pcm.isEmpty()) s.spend() else s.conceal(pcm) } // nothing out: no asking again
        }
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
        synchronized(lock) {
            bigger?.let { s.moveTo(it) }
            add(s, pcm, last, open, t)
            cut(s)
        }
        return true
    }

    /** A burst begins: its frames' delays count from its own, and the cushion is learned from the frames before. */
    private fun begin(s: Speaker) {
        s.place = 0
        s.base = Long.MAX_VALUE
        s.seam = false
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

    /** Under [lock]: warm audio more than [CUT_ABOVE_MS] past [s]'s level is cut down to it. */
    private fun cut(s: Speaker) {
        val level = level()
        if (!s.playing || s.cold || s.queued <= level + CUT_ABOVE_MS * SAMPLES_PER_MS) return
        val n = s.queued - level
        s.skip(n)
        s.counts[CUT] += n
    }

    /** Under [lock]: what a speaker holds when it plays in step, the cushion and one frame, in samples. */
    private fun level() = cushionMs * SAMPLES_PER_MS + FRAME_SAMPLES

    /**
     * Under [lock]: [pcm] joins [s]'s queue, [open] when a track played as it came, paying first what [s] is owed. It
     * begins a new burst after a terminator or a stale gap, with a new start wait unless the last burst's audio still
     * plays.
     */
    private fun add(
        s: Speaker,
        pcm: ShortArray,
        last: Boolean,
        open: Boolean,
        t: Long,
    ) {
        if (s.over || s.stale) {
            s.over = false
            s.stale = false
            s.stalled = false
            s.debt = 0
            s.concealing = 0
            s.counts.fill(0)
            if (s.queued == 0) s.playing = false
        }
        if (s.queued == 0) {
            if (!s.playing || s.stalled) s.firstAt = t
            s.cold = false
        }
        if (!open) s.cold = true
        s.lastAt = t
        val paid = s.pay(pcm)
        if (paid < pcm.size) {
            s.put(pcm, paid, pcm.size - paid)
            s.concealing = 0
            s.seam = false
        }
        if (last) s.end()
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
        val idle = speakers.filterValues { t - it.lastUsed >= DECODER_IDLE_MS }.keys
        idle.forEach(::forget)
        if (idle.isNotEmpty() && spare == null) spareWanted = true
        armSpare()
        armExpiry()
    }

    /**
     * Builds the spare an idle decoder's close asked for once the link has been quiet for [WARM_WINDOW_MS], so the
     * build, on this thread, rarely meets a burst; until then it looks again as that time comes.
     */
    private fun armSpare() {
        if (!spareWanted || cancelSpare != null) return
        val wait = heardAt + WARM_WINDOW_MS - now()
        if (wait > 0) {
            cancelSpare =
                schedule(
                    wait,
                    Runnable {
                        cancelSpare = null
                        armSpare()
                    },
                )
            return
        }
        spareWanted = false
        val building = System.nanoTime()
        // A spare that fails to build is no fault: the next speaker builds its own, and a failure there mutes it.
        spare = runCatching { newDecoder() }.getOrNull()
        Timing.event("rx.spare dur=%d", System.nanoTime() - building)
    }

    private fun ms(samples: Int) = (samples / SAMPLES_PER_MS).toLong()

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

        object Conceal : Request

        object Clear : Request
    }

    /**
     * One speaker. The playback thread's own: its decoder (none after a failure, until its next packet), whether a
     * stale gap began a burst that has had no audio yet, its last packet's TOC byte, whether its decoder put out
     * concealment since its audio was last written, and its burst's place and soonest frame. Under [lock]: the audio
     * the writer has not taken, a ring of [ring] from [head], how it plays, and when its last audio came.
     */
    private class Speaker(
        var lastUsed: Long,
    ) {
        var decoder: OpusDecoder? = null
        var stale = false
        var toc: Byte? = null
        var seam = false
        var place = 0L // where the burst's next packet starts, by the packets' TOC bytes, in samples
        var base = 0L // the soonest any of the burst's frames came: its arrival less its place, in ms
        var ring = ShortArray(QUEUE_START_SAMPLES)
        private var head = 0
        var queued = 0
            private set
        var playing = false // from its start until its burst played out, stalls included
        var cold = false // it holds audio that came while no track played
        var firstAt = 0L // when the audio it starts or resumes with came
        var over = true // its burst's last packet came
        var asked = false // the writer asked for concealment
        var stalled = false // it ran dry with its concealment spent, and waits to resume
        var debt = 0 // concealment queued whose audio has not come, in samples
        var concealing = 0 // concealment queued since its own audio last joined the queue, in samples
        var lastQuiet = false // the chunk it played last was quiet
        var lastAt = 0L // when its last audio came
        val counts = IntArray(COUNTS) // its burst's, in samples

        fun fits(n: Int) = queued + n <= ring.size || ring.size == SPEAKER_BACKLOG_SAMPLES

        /** Appends what fits of [n] samples of [pcm] from [from], the oldest audio dropped for it past the ring's size. */
        fun put(
            pcm: ShortArray,
            from: Int,
            n: Int,
        ) {
            val m = minOf(n, ring.size)
            val src = from + n - m
            val excess = queued + m - ring.size
            if (excess > 0) {
                head = (head + excess) % ring.size
                queued -= excess
            }
            val at = (head + queued) % ring.size
            val first = minOf(m, ring.size - at)
            System.arraycopy(pcm, src, ring, at, first)
            System.arraycopy(pcm, src + first, ring, 0, m - first)
            queued += m
        }

        /** Concealment joins the queue, owed, up to [CONCEAL_MAX_SAMPLES] in a row; the last of it fades out. */
        fun conceal(pcm: ShortArray) {
            val n = minOf(pcm.size, CONCEAL_MAX_SAMPLES - concealing)
            put(pcm, 0, n)
            debt += n
            concealing += n
            counts[CONCEALED] += n
            counts[PLC] += n
            if (concealing == CONCEAL_MAX_SAMPLES) fadeOut(minOf(queued, FADE_SAMPLES))
        }

        /** No more concealment until its own audio comes: what it holds fades out, and it stalls once dry. */
        fun spend() {
            concealing = CONCEAL_MAX_SAMPLES
            fadeOut(minOf(queued, FADE_SAMPLES))
        }

        /**
         * Late audio pays what is owed from [pcm]'s start: the part whose concealment played is dropped, the rest
         * written over the concealment still queued, which is the queue's end, and the owed concealment after that
         * goes. Returns how much of [pcm] went.
         */
        fun pay(pcm: ShortArray): Int {
            if (debt == 0) return 0
            val unplayed = minOf(queued, debt)
            val late = minOf(pcm.size, debt - unplayed)
            val over = minOf(pcm.size, debt) - late
            if (over > 0) {
                overwrite(pcm, late, over, queued - unplayed, seam || late > 0)
                seam = false
                val stale = debt - late - over // queued after it, from the decoder's state before it
                queued -= stale
                counts[CONCEALED] -= stale
                debt = late + over
            }
            debt -= late + over
            counts[LATE] += late
            counts[CONCEALED] -= over
            return late + over
        }

        /** Writes [n] samples of [pcm] from [from] over the queue from [at] on, cross-fading into them if [fade]. */
        private fun overwrite(
            pcm: ShortArray,
            from: Int,
            n: Int,
            at: Int,
            fade: Boolean,
        ) {
            val f = if (fade) minOf(FADE_SAMPLES, n) else 0
            var k = (head + at) % ring.size
            for (i in 0 until n) {
                val v = pcm[from + i]
                ring[k] = if (i < f) ((ring[k] * (f - i) + v * i) / f).toShort() else v
                if (++k == ring.size) k = 0
            }
        }

        /** Fades the first [FADE_SAMPLES] queued in from silence. */
        fun fadeIn() {
            val n = minOf(queued, FADE_SAMPLES)
            for (i in 0 until n) {
                val k = (head + i) % ring.size
                ring[k] = (ring[k] * i / n).toShort()
            }
        }

        /** Fades the last [n] queued out to silence. */
        private fun fadeOut(n: Int) {
            for (i in 0 until n) {
                val k = (head + queued - n + i) % ring.size
                ring[k] = (ring[k] * (n - 1 - i) / n).toShort()
            }
        }

        /** Adds up to [sum]'s size into it, noting whether that was a quiet chunk; returns how many samples it had. */
        fun takeInto(sum: IntArray): Int {
            val n = minOf(sum.size, queued)
            var at = head
            var quiet = n == sum.size
            for (i in 0 until n) {
                val v = ring[at]
                sum[i] += v
                if (v > QUIET_PEAK || v < -QUIET_PEAK) quiet = false
                if (++at == ring.size) at = 0
            }
            head = at
            queued -= n
            lastQuiet = quiet
            return n
        }

        /** Whether the [PULL_SAMPLES] from [offset] on all stay within [QUIET_PEAK]; it holds them. */
        fun quiet(offset: Int): Boolean {
            var at = (head + offset) % ring.size
            for (i in 0 until PULL_SAMPLES) {
                if (ring[at] > QUIET_PEAK || ring[at] < -QUIET_PEAK) return false
                if (++at == ring.size) at = 0
            }
            return true
        }

        /** Drops the oldest [n] samples, the [FADE_SAMPLES] that would have played next fading into the kept if [fade]. */
        fun skip(
            n: Int,
            fade: Boolean = true,
        ) {
            val to = (head + n) % ring.size
            if (fade) {
                for (i in 0 until FADE_SAMPLES) {
                    val gone = ring[(head + i) % ring.size]
                    val k = (to + i) % ring.size
                    ring[k] = ((gone * (FADE_SAMPLES - i) + ring[k] * i) / FADE_SAMPLES).toShort()
                }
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

        /** Its burst's last packet came: owed concealment still queued will not be paid, and fades out at once. */
        fun end() {
            over = true
            val owed = minOf(queued, debt)
            val keep = minOf(owed, FADE_SAMPLES)
            queued -= owed - keep
            counts[CONCEALED] -= owed - keep
            fadeOut(keep)
            debt = 0
        }

        fun drop() {
            head = 0
            queued = 0
            playing = false
            lastQuiet = false
            asked = false
            stalled = false
            debt = 0
            concealing = 0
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
