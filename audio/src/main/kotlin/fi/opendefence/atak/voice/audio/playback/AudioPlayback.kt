// SPDX-License-Identifier: Apache-2.0
package fi.opendefence.atak.voice.audio.playback

import android.util.Log
import fi.opendefence.atak.voice.audio.TAG
import fi.opendefence.atak.voice.audio.Timing
import fi.opendefence.atak.voice.audio.codec.FRAME_MS
import fi.opendefence.atak.voice.audio.codec.FRAME_SAMPLES
import fi.opendefence.atak.voice.audio.codec.OpusDecoder
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

/** Decoders kept at once; the least recently used one goes first (REV 10, P11). */
internal const val DECODER_LRU = 32

/** A decoder unused this long is closed; a session whose decoder fails is muted this long. */
internal const val DECODER_IDLE_MS = 30_000L

/** Packets waiting for the playback thread; more are dropped (plan §11.3). */
internal const val PLAY_QUEUE_MAX = 256

/**
 * Decoded audio one speaker may hold, the oldest dropped first, so a flood of packets cannot grow memory: as much as
 * the longest wait for SCO buffers, so a cold burst keeps its first words.
 */
internal const val SPEAKER_BACKLOG_SAMPLES = SCO_PENDING_MAX_SAMPLES

/** A speaker's queue starts this big and doubles as it fills, up to [SPEAKER_BACKLOG_SAMPLES]. */
private const val QUEUE_START_SAMPLES = 8 * FRAME_SAMPLES

/** At most one warning this often for a full queue, and one for failing decoders. */
internal const val DROP_WARN_EVERY_MS = 10_000L

/**
 * Decoder failures that mute a session for [DECODER_IDLE_MS] once they fall within [DECODER_IDLE_MS] of each other,
 * whether good packets come between them or not.
 */
internal const val DECODE_FAILURES_MAX = 3

/** A speaker that starts, or starts again after running dry, waits this long or until it holds two frames. */
internal const val JITTER_MS = FRAME_MS.toLong()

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
 * Each speaker's decoded audio waits in its own queue until the writer takes it, and the tone with it: the one
 * state two threads write, against plan §11.3's one owner per state. One short lock guards it, under which both
 * threads only copy samples and set fields: no allocation, logging, IPC or blocking. The playback thread adds what it
 * decodes, grows a queue outside the lock, and tells the sink there is audio ([demand]). Each [pull] sums
 * [PULL_SAMPLES] from every playing speaker and the tone, clamped, silence where nobody plays. A speaker starts once
 * it holds two frames or [JITTER_MS] after the audio it started with came; one that runs dry stops and waits again.
 * Speakers who talk at the same time, Guard and the joined net among them, are summed sample by sample. A tone plays
 * at once over the voice, and is done once the write that carried its last sample returned ([toneWritten]).
 *
 * Timing (M2, [Timing]): each packet's arrival and decode; a speaker's start, logged between the pull that mixed it
 * and its write, with 1 when [trackOpen] said the track was open already when its audio came (warm) and the start
 * wait in ms; and a playing speaker that ran dry before its burst ended, logged when the burst's next audio comes. No
 * line names the speaker: its session number, with Murmur's session-to-name map, would tell who talked when.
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
    private val lastDropWarning = AtomicLong(-DROP_WARN_EVERY_MS) // the first drop warns

    // The playback thread's own.
    private val speakers = LinkedHashMap<Int, Speaker>(DECODER_LRU, 0.75f, true) // access order: eldest = LRU
    private val muted = HashMap<Int, Long>()
    private val failures = HashMap<Int, ArrayDeque<Long>>() // per session, outliving its Speaker
    private var lastDecoderWarning = -DROP_WARN_EVERY_MS
    private var cancelExpiry: (() -> Unit)? = null

    // Under [lock], shared with the writer: every speaker's queue and play state, the speakers mixed, the tone.
    private val lock = Any()
    private val mixing = ArrayList<Speaker>(DECODER_LRU)
    private var tone: Tone? = null

    // The writer's own.
    private val sum = IntArray(PULL_SAMPLES)
    private val startedWarm = BooleanArray(DECODER_LRU)
    private var started = 0
    private var ended: Tone? = null // the tone whose last sample the last pull took

    /** Packets counted but not yet taken by the playback thread. */
    internal val waiting: Int
        get() = pending.get()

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
                warnDropped()
                return
            }
            // A compare-and-set, never an increment that is undone: the count itself never passes the bound.
            if (pending.compareAndSet(waiting, waiting + 1)) break
        }
        submit(Request.Packet(session, opus, last))
    }

    private fun warnDropped() {
        val t = now()
        val previous = lastDropWarning.get()
        if (t - previous >= DROP_WARN_EVERY_MS && lastDropWarning.compareAndSet(previous, t)) {
            Log.w(TAG, "playback queue full: dropping voice packets")
        }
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
     * speaker or the tone played, and [PULLED_TONE_END] when the tone's last sample is in [out].
     */
    fun pull(out: ShortArray): Int {
        sum.fill(0)
        started = 0
        var flags = 0
        val t = now()
        synchronized(lock) {
            for (i in 0 until mixing.size) {
                val s = mixing[i]
                if (!s.playing && s.ready(t)) {
                    s.playing = true
                    startedWarm[started++] = s.warm
                }
                if (s.playing && s.takeInto(sum)) flags = flags or PULLED_AUDIBLE
            }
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
        for (i in 0 until started) Timing.event("rx.mix warm=%d cushion=%d", if (startedWarm[i]) 1 else 0, JITTER_MS)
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
        muted[p.session]?.let { until ->
            if (t < until) return false
            muted.remove(p.session)
        }
        if (p.opus.isEmpty()) {
            // A terminator alone: the speaker's burst is over, and running dry now is no dry run.
            speakers[p.session]?.let { synchronized(lock) { it.end() } }
            return false
        }
        val speaker = speakers[p.session] ?: admit(p.session, t)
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
                decoder.decode(p.opus)
            } catch (e: Exception) {
                // The next packet gets a fresh decoder, until the failures within the window reach the bound.
                speaker.decoder = null
                decoder.close()
                if (failed(p.session, t)) mute(p.session, t, "a speaker's decoder keeps failing", e)
                return false
            }
        Timing.event("rx.dec dur=%d", System.nanoTime() - decoding)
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
        val warm = trackOpen()
        var need = 0
        var resumed =
            synchronized(lock) {
                if (s.fits(pcm.size)) {
                    s.put(pcm, last, warm, t)
                } else {
                    need = s.queued + pcm.size
                    false
                }
            }
        if (need > 0) {
            val bigger = ShortArray(maxOf(need, 2 * s.ring.size).coerceAtMost(SPEAKER_BACKLOG_SAMPLES))
            resumed =
                synchronized(lock) {
                    s.moveTo(bigger)
                    s.put(pcm, last, warm, t)
                }
        }
        if (resumed) Timing.event("rx.dry")
        return true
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
        if (t - lastDecoderWarning >= DROP_WARN_EVERY_MS) {
            lastDecoderWarning = t
            Log.w(TAG, "$what (${e.javaClass.simpleName}): muted for ${DECODER_IDLE_MS / 1000} s")
        }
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
     * One speaker: its decoder (none after a failure, until its next packet), the playback thread's, and under [lock]
     * the audio the writer has not taken, a ring of [ring] from [head], and how it plays.
     */
    private class Speaker(
        var lastUsed: Long,
    ) {
        var decoder: OpusDecoder? = null
        var ring = ShortArray(QUEUE_START_SAMPLES)
        private var head = 0
        var queued = 0
            private set
        var playing = false
        var warm = false
            private set
        private var readyAt = 0L
        private var over = false // the burst's last packet came
        private var dry = false // it ran dry while playing, before its burst was over

        fun fits(n: Int) = queued + n <= ring.size || ring.size == SPEAKER_BACKLOG_SAMPLES

        fun ready(t: Long) = queued > 0 && (t >= readyAt || queued >= 2 * FRAME_SAMPLES)

        /**
         * Appends what fits of [pcm], the oldest audio dropped for it past the ring's size. A speaker that is not
         * playing starts its wait with it. True when it ends a dry run.
         */
        fun put(
            pcm: ShortArray,
            last: Boolean,
            warmNow: Boolean,
            t: Long,
        ): Boolean {
            if (queued == 0 && !playing) {
                readyAt = t + JITTER_MS
                warm = warmNow
            }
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
            over = last
            return dry.also { dry = false }
        }

        /** Adds up to [sum]'s size into it; false, and no longer playing, once it has run dry. */
        fun takeInto(sum: IntArray): Boolean {
            if (queued == 0) {
                playing = false
                dry = !over
                return false
            }
            val n = minOf(sum.size, queued)
            var at = head
            for (i in 0 until n) {
                sum[i] += ring[at]
                if (++at == ring.size) at = 0
            }
            head = at
            queued -= n
            return true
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
