// SPDX-License-Identifier: Apache-2.0
package fi.opendefence.atak.voice.audio.playback

import android.util.Log
import fi.opendefence.atak.voice.audio.TAG
import fi.opendefence.atak.voice.audio.Timing
import fi.opendefence.atak.voice.audio.codec.FRAME_MS
import fi.opendefence.atak.voice.audio.codec.FRAME_SAMPLES
import fi.opendefence.atak.voice.audio.codec.OpusDecoder
import fi.opendefence.atak.voice.audio.codec.SAMPLE_RATE_HZ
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

/** Decoded audio one speaker may hold ahead of the mixer, so a flood of packets cannot grow memory. */
internal const val SPEAKER_BACKLOG_SAMPLES = SAMPLE_RATE_HZ

/** At most one warning this often for a full queue, and one for failing decoders. */
internal const val DROP_WARN_EVERY_MS = 10_000L

/**
 * Decoder failures that mute a session for [DECODER_IDLE_MS] once they fall within [DECODER_IDLE_MS] of each other,
 * whether good packets come between them or not.
 */
internal const val DECODE_FAILURES_MAX = 3

/** A speaker that starts, or starts again after running dry, waits this long or until it holds two frames. */
internal const val JITTER_MS = FRAME_MS.toLong()

/** How far the frame clock catches up after the playback thread fell behind; older lag is written off. */
internal const val MAX_LAG_MS = 5L * FRAME_MS

/**
 * Incoming voice and tones, from Opus packets to one stream of mixed PCM.
 *
 * [play] runs on any thread (the binder pool) and never blocks: it counts the packet in an atomic pending count,
 * drops it while [PLAY_QUEUE_MAX] wait, and otherwise wakes the playback thread. Everything else runs on that
 * thread, which [schedule] posts to after a delay and returns the cancel for (production: odvoice-play's Handler).
 *
 * One decoder per speaker session, at most [DECODER_LRU]; a timer closes a decoder idle for [DECODER_IDLE_MS], with
 * or without later traffic. A session whose decoder fails to build, or throws [DECODE_FAILURES_MAX] times within
 * [DECODER_IDLE_MS] (good packets between them or not), is muted for [DECODER_IDLE_MS], so bad packets cost at most
 * [DECODE_FAILURES_MAX] decoders per session in that time, never one per packet.
 *
 * The mixer has its own frame clock: while any speaker or the tone has audio, it sums one [FRAME_SAMPLES] frame
 * every [FRAME_MS] from every speaker that is playing and the tone, clamps it and hands it to [write]; it stops once
 * everything has played. Speakers who talk at the same time, Guard and the joined net among them, are summed
 * whenever their packets arrive. Each speaker keeps one frame of jitter buffer ([JITTER_MS]), so packets that
 * arrive a little apart still meet in one frame. Requests are taken as they arrive, between frames, so a tone or
 * its cancellation never waits behind a burst of voice.
 *
 * Timing (M2, [Timing]): each packet's arrival, each decode with its duration, and a speaker's first frame mixed after
 * it was silent, logged before the frame is written, with 1 when [trackOpen] says it goes to a track already open
 * (warm). No line names the speaker: its session number, with Murmur's session-to-name map, would tell who talked when.
 */
internal class AudioPlayback(
    private val newDecoder: () -> OpusDecoder,
    private val write: (ShortArray) -> Unit,
    private val now: () -> Long,
    private val schedule: (delayMs: Long, task: Runnable) -> () -> Unit,
    private val trackOpen: () -> Boolean,
) {
    private val pending = AtomicInteger()
    private val requests = ConcurrentLinkedQueue<Request>()
    private val woken = AtomicBoolean()
    private val lastDropWarning = AtomicLong(-DROP_WARN_EVERY_MS) // the first drop warns

    // The playback thread's own state.
    private val speakers = LinkedHashMap<Int, Speaker>(DECODER_LRU, 0.75f, true) // access order: eldest = LRU
    private val muted = HashMap<Int, Long>()
    private val failures = HashMap<Int, ArrayDeque<Long>>() // per session, outliving its Speaker
    private var tone: Tone? = null
    private var lastDecoderWarning = -DROP_WARN_EVERY_MS
    private var nextTick = 0L
    private var cancelTick: (() -> Unit)? = null
    private var cancelExpiry: (() -> Unit)? = null

    /** Packets counted but not yet taken by the playback thread. */
    internal val waiting: Int
        get() = pending.get()

    /**
     * Any thread. Dropped while [PLAY_QUEUE_MAX] packets wait. An empty [opus] carries only the end of a burst.
     * [last] is the binder contract's end-of-burst flag; a speaker's queue simply runs out, so only the timing line
     * carries it.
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
        submit(Request.Packet(session, opus))
    }

    private fun warnDropped() {
        val t = now()
        val previous = lastDropWarning.get()
        if (t - previous >= DROP_WARN_EVERY_MS && lastDropWarning.compareAndSet(previous, t)) {
            Log.w(TAG, "playback queue full: dropping voice packets")
        }
    }

    /**
     * Any thread. Mixes [pcm] over the voice and calls [done] on the playback thread once its last sample is
     * written. A newer tone replaces an older one, which then never calls done. Returns the cancel handle.
     */
    fun tone(
        pcm: ShortArray,
        done: () -> Unit,
    ): () -> Unit {
        val t = Tone(pcm, done)
        submit(Request.PlayTone(t))
        return { submit(Request.CancelTone(t)) }
    }

    /** Any thread. Closes every decoder and drops queued audio; later packets start afresh. */
    fun clear() = submit(Request.Clear)

    private fun submit(r: Request) {
        requests += r
        if (woken.compareAndSet(false, true)) schedule(0, Runnable { drain() })
    }

    /** The playback thread: takes every request, then starts the frame clock and the expiry timer as needed. */
    private fun drain() {
        woken.set(false)
        while (true) handle(requests.poll() ?: break)
        if (cancelTick == null && audible()) {
            val t = now()
            nextTick = maxOf(nextTick, t) // never sooner than one frame after the last one
            armTick(t)
        }
        armExpiry()
    }

    private fun handle(r: Request) {
        when (r) {
            is Request.Packet -> {
                pending.decrementAndGet()
                receive(r)
            }

            is Request.PlayTone -> {
                tone = r.tone
            }

            is Request.CancelTone -> {
                if (tone === r.tone) tone = null
            }

            Request.Clear -> {
                speakers.values.forEach { it.decoder?.close() }
                speakers.clear()
                muted.clear()
                failures.clear()
                tone = null
                cancelTick?.invoke()
                cancelTick = null
                cancelExpiry?.invoke()
                cancelExpiry = null
            }
        }
    }

    private fun receive(p: Request.Packet) {
        if (p.opus.isEmpty()) return // a terminator alone: the speaker's queue simply runs out
        val t = now()
        muted[p.session]?.let { until ->
            if (t < until) return
            muted.remove(p.session)
        }
        val speaker = speakers[p.session] ?: admit(p.session, t)
        speaker.lastUsed = t
        val decoder =
            speaker.decoder ?: try {
                newDecoder().also { speaker.decoder = it }
            } catch (e: Exception) {
                mute(p.session, t, "no decoder for a speaker", e)
                return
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
                return
            }
        Timing.event("rx.dec dur=%d", System.nanoTime() - decoding)
        speaker.add(pcm, t)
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
        if (speakers.size >= DECODER_LRU) {
            val eldest = speakers.entries.first()
            speakers.remove(eldest.key)
            eldest.value.decoder?.close()
        }
        return Speaker(t).also { speakers[session] = it }
    }

    /** Drops the session's decoder and audio for [DECODER_IDLE_MS]. The warning is rate-limited and has no trace. */
    private fun mute(
        session: Int,
        t: Long,
        what: String,
        e: Exception,
    ) {
        speakers.remove(session)?.decoder?.close()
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
        val idle = speakers.entries.filter { t - it.value.lastUsed >= DECODER_IDLE_MS }
        idle.forEach {
            speakers.remove(it.key)
            it.value.decoder?.close()
        }
        armExpiry()
    }

    private fun audible(): Boolean = tone != null || speakers.values.any { it.queued > 0 }

    private fun armTick(t: Long) {
        cancelTick = schedule((nextTick - t).coerceAtLeast(0), Runnable { tick() })
    }

    /** One frame of the clock. It re-arms while audio is queued and stops once everything has played. */
    private fun tick() {
        cancelTick = null
        val t = now()
        mixFrame(t)
        nextTick = maxOf(nextTick + FRAME_MS, t - MAX_LAG_MS)
        if (audible()) {
            armTick(now()) // write may have blocked
        } else {
            speakers.values.forEach { it.playing = false } // the next packet of each waits for its jitter again
        }
    }

    /** Sums one frame from every playing speaker and the tone, clamps it and writes it, unless all are silent. */
    private fun mixFrame(t: Long) {
        val sum = IntArray(FRAME_SAMPLES)
        var any = false
        for (speaker in speakers.values) any = speaker.takeInto(sum, t) or any
        val tn = tone
        if (tn != null) any = tn.takeInto(sum) or any
        if (any) {
            write(ShortArray(FRAME_SAMPLES) { sum[it].coerceIn(Short.MIN_VALUE.toInt(), Short.MAX_VALUE.toInt()).toShort() })
        }
        if (tn != null && tn.finished && tone === tn) {
            tone = null
            tn.done()
        }
    }

    private sealed interface Request {
        class Packet(
            val session: Int,
            val opus: ByteArray,
        ) : Request

        class PlayTone(
            val tone: Tone,
        ) : Request

        class CancelTone(
            val tone: Tone,
        ) : Request

        object Clear : Request
    }

    /** One speaker's decoder (none after a failure, until its next packet) and the PCM the mixer has not taken. */
    private inner class Speaker(
        var lastUsed: Long,
    ) {
        var decoder: OpusDecoder? = null
        var playing = false
        private val chunks = ArrayDeque<ShortArray>()
        private var offset = 0 // into the first chunk
        private var readyAt = 0L

        /** Samples queued and not yet mixed. */
        var queued = 0
            private set

        fun add(
            pcm: ShortArray,
            t: Long,
        ) {
            if (pcm.isEmpty()) return
            if (queued == 0 && !playing) readyAt = t + JITTER_MS
            chunks.addLast(pcm)
            queued += pcm.size
            while (queued > SPEAKER_BACKLOG_SAMPLES) {
                queued -= chunks.removeFirst().size - offset
                offset = 0
            }
        }

        /** Adds up to one frame into [sum]. False when the speaker has nothing to play at [t]. */
        fun takeInto(
            sum: IntArray,
            t: Long,
        ): Boolean {
            if (queued == 0) {
                playing = false // ran dry: its next packet waits for the jitter again
                return false
            }
            if (!playing && t < readyAt && queued < 2 * FRAME_SAMPLES) return false
            if (!playing && Timing.on) Timing.event("rx.mix warm=%d", if (trackOpen()) 1 else 0)
            playing = true
            var i = 0
            while (i < sum.size && chunks.isNotEmpty()) {
                val head = chunks.first()
                val n = minOf(sum.size - i, head.size - offset)
                for (k in 0 until n) sum[i + k] += head[offset + k]
                i += n
                offset += n
                queued -= n
                if (offset == head.size) {
                    chunks.removeFirst()
                    offset = 0
                }
            }
            return true
        }
    }

    private class Tone(
        private val pcm: ShortArray,
        val done: () -> Unit,
    ) {
        private var position = 0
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
