// SPDX-License-Identifier: Apache-2.0
package fi.opendefence.atak.voice.audio.tx

import fi.opendefence.atak.voice.audio.ManualScheduler
import fi.opendefence.atak.voice.audio.codec.FRAME_MS
import fi.opendefence.atak.voice.audio.codec.FRAME_SAMPLES
import fi.opendefence.atak.voice.audio.codec.OpusEncoder
import fi.opendefence.atak.voice.audio.codec.SAMPLE_RATE_HZ
import fi.opendefence.atak.voice.audio.focus.AudioController
import fi.opendefence.atak.voice.audio.ipc.IVoiceListener.PTT_IDLE
import fi.opendefence.atak.voice.audio.ipc.IVoicePlant.INPUT_SCREEN
import fi.opendefence.atak.voice.audio.playback.PREROLL_SAMPLES
import fi.opendefence.atak.voice.audio.route.ScoLink
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * The AudioController seam: records transmit's focus, as AudioControllerImpl's TX direction would hold it; [warm] as
 * AudioControllerImpl's: from a granted enterTx, through the cool-down after exitTx, until returnToIdle.
 */
internal class FakeAudioController : AudioController {
    override var warm = false
    var grantFocus = true
    var txOn = false
        private set
    var enters = 0
        private set
    var exits = 0
        private set

    override fun enterRx(): Boolean = true

    override fun enterTx(): Boolean {
        enters++
        if (grantFocus) {
            txOn = true
            warm = true
        }
        return grantFocus
    }

    override fun exitTx() {
        exits++
        txOn = false
    }

    override fun exitRx() = Unit

    override fun returnToIdle() {
        txOn = false
        warm = false
    }

    override fun shutdown() = returnToIdle()
}

/**
 * The OpusEncoder seam: one byte per frame, its number, and the frames it took kept by identity; it throws when told
 * to. With [holdFirst] the first frame's packet comes out with the second's, as from a codec late for its first call.
 * [finish] hands back what is still held, then [tail]: the packets a codec puts out at the end of the stream; none
 * from an encoder never given a frame. [calls] counts encode and finish: an encoder with none has no codec state.
 */
internal class FakeEncoder(
    private val throwAlways: Boolean = false,
    private val holdFirst: Boolean = false,
    private val tail: List<ByteArray> = emptyList(),
) : OpusEncoder {
    val inputs = mutableListOf<ShortArray>()
    var throwNext = false
    var closed = false
        private set
    var finished = false
        private set
    var calls = 0
        private set
    private val held = mutableListOf<ByteArray>()

    override fun encode(pcm: ShortArray): List<ByteArray> {
        check(!closed && !finished) { "encode after the end of the stream" }
        calls++
        fail()
        inputs += pcm
        held += byteArrayOf(inputs.size.toByte())
        return if (holdFirst && inputs.size == 1) emptyList() else out()
    }

    override fun finish(): List<ByteArray> {
        check(!closed && !finished) { "a second end of the stream" }
        calls++
        finished = true
        fail()
        return if (inputs.isEmpty()) emptyList() else out() + tail
    }

    override fun close() {
        closed = true
    }

    private fun fail() {
        if (!throwAlways && !throwNext) return
        throwNext = false
        throw IllegalStateException("simulated codec error")
    }

    private fun out(): List<ByteArray> = held.toList().also { held.clear() }
}

/** A press of the screen button, the input most cases press: no release tail. */
internal fun TxController.start() = start(INPUT_SCREEN)

/** One tone request: what, under which id, and whether its cancel handle ran. */
internal class ToneCall(
    val tone: TptTone,
    val id: Int,
    val at: Long,
) {
    var cancelled = false
}

/**
 * A TxController on fakes and a manual clock: a real ScoLink over a recording platform, the AudioController fake,
 * capture, tones, the encoder and the binder's emit as recorders. Frames are posted to the audio thread as root B
 * posts them, and their read time is remembered.
 */
internal class TxRig(
    sco: Boolean = false,
) {
    val scheduler = ManualScheduler()
    val audio = FakeAudioController()
    var scoNeeded = sco
    var pinWorks = true
    var routedToSco = false
    val link =
        ScoLink(
            scheduler = scheduler,
            pin = { pinWorks },
            pinned = { routedToSco },
            unpin = { routedToSco = false },
            watch = {
                val stop: () -> Unit = {}
                stop
            },
        )
    val captures = mutableListOf<Int?>()
    var captureStartMs = 0L // how long the audio thread waits on a capture's start
    val capturing: Int?
        get() = captures.lastOrNull()
    val tones = mutableListOf<ToneCall>()
    val encoders = mutableListOf<FakeEncoder>()
    var encoderFails = false
    var encoderCreationError: Exception? = null // thrown by the factory as it is, a checked one too
    var encodersThrow = false
    var encodersHoldFirst = false
    var encoderTail = emptyList<ByteArray>()
    val emitted = mutableListOf<Pair<ByteArray, Boolean>>()
    val ptt = mutableListOf<Int>()
    var onEnsureForeground: () -> Unit = {}
    var onPttAlso: (Int) -> Unit = {}
    var ensureForegroundCalls = 0
    var screenOn = true
    var screenReads = 0
    val prewarms = mutableListOf<Boolean>() // each one asked for: true when transmit's cool-down held focus then
    val readAt = HashMap<ShortArray, Long>()
    private var nextLevel = 1_000

    val tx =
        TxController(
            scoLink = link,
            scheduler = scheduler,
            audio = audio,
            needsSco = { scoNeeded },
            capture = {
                captures += it
                if (it != null) scheduler.block(captureStartMs)
            },
            tone = { t, id ->
                val call = ToneCall(t, id, scheduler.now)
                tones += call
                val cancel: () -> Unit = { call.cancelled = true }
                cancel
            },
            newEncoder = {
                check(!encoderFails) { "simulated codec creation failure" }
                encoderCreationError?.let { throw it }
                FakeEncoder(encodersThrow, encodersHoldFirst, encoderTail).also { encoders += it }
            },
            emit = { opus, last -> emitted += opus to last },
            onPtt = {
                ptt += it
                onPttAlso(it)
            },
            ensureForeground = {
                ensureForegroundCalls++
                onEnsureForeground()
            },
            screenOn = {
                screenReads++
                screenOn
            },
            prewarm = { prewarms += audio.warm && !audio.txOn },
        ).also {
            it.canTalk = true
            it.foreground = true
            it.tones = true // the tone paths; TxTonesOffTest covers the default
        }

    /** The frames every encoder took, in order. */
    val delivered: List<ShortArray>
        get() = encoders.flatMap { it.inputs }

    /** Voice frames emitted, terminators excluded. */
    val voiceFrames: Int
        get() = emitted.count { it.first.isNotEmpty() }

    val terminators: Int
        get() = emitted.count { it.first.isEmpty() && it.second }

    fun frame(level: Int = nextLevel++): ShortArray = ShortArray(FRAME_SAMPLES) { if (it % 2 == 0) level.toShort() else (-level).toShort() }

    /**
     * One frame period passes, then capture reads a frame for [burst] (by default the burst capture runs for) and
     * posts it to the audio thread, which runs it.
     */
    fun feed(
        level: Int = nextLevel++,
        burst: Int? = capturing,
    ): ShortArray {
        scheduler.advance(FRAME_MS.toLong())
        val f = frame(level)
        readAt[f] = scheduler.now
        val b = burst ?: -1
        scheduler.execute { tx.onPcm(b, f) }
        scheduler.runUntilIdle()
        return f
    }

    /** [count] frames, one per frame period. */
    fun feedMany(count: Int): List<ShortArray> = List(count) { feed() }

    /** Frames until the encoders have taken [count], failing after [limit] frames rather than hanging. */
    fun feedUntilDelivered(
        count: Int,
        limit: Int = 100,
    ) {
        repeat(limit) {
            if (delivered.size >= count) return
            feed()
        }
        assertTrue(delivered.size >= count, "the encoders took ${delivered.size} of $count frames in $limit")
    }

    /**
     * The mixer wrote the last sample of the newest tone, with [queuedMs] still in the track ahead of it (by default
     * a fresh track's pre-roll), into a playing track unless [played] is false: root B posts the completion to the
     * audio thread.
     */
    fun toneDone(
        call: ToneCall = tones.last(),
        queuedMs: Long = FRESH_TRACK_MS,
        played: Boolean = true,
    ) {
        scheduler.execute { tx.onToneDone(call.id, queuedMs, played) }
        scheduler.runUntilIdle()
    }

    /** SCO comes up: the platform routes to the selected device and the link's readiness poll sees it. */
    fun scoUp() {
        routedToSco = true
        scheduler.advance(READINESS_MS)
    }

    /**
     * A press of [input] on a ready route through to TALKING with the tone's tail behind it: frames are delivered from
     * here.
     */
    fun talk(input: String = INPUT_SCREEN) {
        assertTrue(tx.start(input))
        feed(level = 1_000) // speech level: priming completes on the first frame
        assertEquals(TxController.State.PERMIT, tx.state)
        scheduler.advance(TptToneGenerator.durationMs(TptTone.PERMIT))
        toneDone()
        assertEquals(TxController.State.TALKING, tx.state)
        scheduler.advance(gateMs())
    }

    fun gateMs(queuedMs: Long = FRESH_TRACK_MS): Long =
        queuedMs + (if (scoNeeded || link.state == ScoLink.State.CONNECTED) TONE_TAIL_SCO_MS else TONE_TAIL_MS) + FRAME_MS

    /**
     * What every path to IDLE leaves behind: no focus, no capture, every encoder that was used closed, and SCO released
     * in time. One unused encoder may stand ready for the next burst.
     */
    fun assertIdleAndReleased() {
        assertEquals(TxController.State.IDLE, tx.state)
        assertTrue(!audio.txOn, "transmit's focus is given back")
        assertNull(capturing, "capture is off")
        assertTrue(encoders.all { it.closed || it.calls == 0 }, "every encoder that was used is closed")
        scheduler.runUntilIdle() // the next burst's encoder is built
        assertTrue(encoders.count { !it.closed } <= 1, "one encoder at most stands ready")
        assertEquals(PTT_IDLE, ptt.last(), "the last state reported is IDLE")
        scheduler.advance(fi.opendefence.atak.voice.audio.route.SCO_COOLDOWN_MS)
        assertEquals(0, link.holdersCount(), "SCO is released after the cool-down at the latest")
    }

    companion object {
        /** Longer than ScoLink's readiness poll. */
        const val READINESS_MS = 25L

        /** What a freshly opened track holds ahead of a tone's end: TrackSink's pre-roll. */
        const val FRESH_TRACK_MS = PREROLL_SAMPLES * 1000L / SAMPLE_RATE_HZ

        /** When a tone whose completion never came is given up. */
        fun toneLostMs(t: TptTone): Long = TptToneGenerator.durationMs(t) * 2 + TONE_DONE_SLACK_MS
    }
}
