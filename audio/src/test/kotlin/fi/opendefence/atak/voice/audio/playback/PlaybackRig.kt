// SPDX-License-Identifier: Apache-2.0
package fi.opendefence.atak.voice.audio.playback

import fi.opendefence.atak.voice.audio.ManualScheduler
import fi.opendefence.atak.voice.audio.codec.FRAME_MS
import fi.opendefence.atak.voice.audio.codec.FRAME_SAMPLES
import fi.opendefence.atak.voice.audio.codec.OpusDecoder
import fi.opendefence.atak.voice.audio.focus.AudioControllerImpl
import fi.opendefence.atak.voice.audio.focus.FakeAudio
import fi.opendefence.atak.voice.audio.focus.WARM_WINDOW_MS
import fi.opendefence.atak.voice.audio.route.SCO_COOLDOWN_MS
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.TimeUnit

/** This scheduler as the schedule AudioPlayback and TrackSink take: a task after so many ms, and its cancel. */
internal fun ScheduledExecutorService.delayed(): (Long, Runnable) -> () -> Unit =
    { ms, task ->
        val future = schedule(task, ms, TimeUnit.MILLISECONDS)
        val cancel: () -> Unit = { future.cancel(false) }
        cancel
    }

/** The TOC byte of one 20 ms CELT frame (RFC 6716 §3.1, configuration 31, code 0): the playback fakes' packets lead with it. */
internal const val TOC_20MS: Byte = -8 // 0xF8

/** A fake voice packet: one 20 ms frame's TOC byte, then the level the fakes decode it to, in thousands. */
internal fun voice(level: Int) = byteArrayOf(TOC_20MS, level.toByte())

/**
 * The playback path as root B wires it, on one manual clock for the playback and audio threads: AudioPlayback with
 * decoders that decode a [voice] packet to its level, and a TOC byte alone to silence (with
 * [holdNext], as MediaCodec may, the next decode puts out nothing and the decode or drain after it what it held), TrackSink with focus from a real [controller] over
 * [audio] (whose grant refuses it; a loss during transmit calls [onSuspend]; the speaker route when [speakerRoute]),
 * SCO answered at once when [scoAnswers] (a link transmit holds; otherwise the test calls onScoUp), and Playout
 * writing into [track] unless it will not open ([opens]), driven on the test's thread by [run]. The writer's and the
 * controller's reports are posted, as root B posts them.
 */
internal class PlaybackRig(
    val clock: ManualScheduler = ManualScheduler(),
    val track: FakeTrack = FakeTrack(clock),
) {
    var hfpOnly = false
    var scoAnswers = true
    var opens = true
    var onSuspend: () -> Unit = {}
    var speakerRoute = false
    var joined = true // the open track plays in the live capture's session, or none runs
    var holdNext = false
    val audio = FakeAudio()
    val events = mutableListOf<String>()
    val pads = mutableListOf<Int>()
    val speakerAtOpen = mutableListOf<Boolean>() // at each open: whether the speaker was selected
    val closedAt = mutableListOf<Long>()

    private inner class Decoder : OpusDecoder {
        private var held = ShortArray(0)

        override val holding: Boolean
            get() = held.isNotEmpty()

        override fun decode(opus: ByteArray): ShortArray {
            check(opus.size > 1 || opus[0].toInt() and 2 == 0) { "a TOC byte alone with frame code 2 or 3" }
            val level = if (opus.size == 1) 0 else opus[1] * 1000 // concealment the track counts as no voice
            val pcm = held + ShortArray(FRAME_SAMPLES) { level.toShort() }
            held = if (holdNext) pcm else ShortArray(0)
            return if (holdNext) ShortArray(0).also { holdNext = false } else pcm
        }

        override fun drain() = held.also { held = ShortArray(0) }

        override fun close() = Unit
    }

    lateinit var sink: TrackSink
    val controller =
        AudioControllerImpl(
            scheduler = clock,
            system = audio.system,
            useSpeaker = { speakerRoute },
            onSuspend = { onSuspend() },
            onFocusLost = { clock.execute { sink.onFocusLost() } },
            onGiveBack = { clock.execute { sink.onFocusReturned() } },
            coolDownMs = { if (hfpOnly) SCO_COOLDOWN_MS else WARM_WINDOW_MS },
        )
    val playback =
        AudioPlayback(
            newDecoder = { Decoder() },
            now = { clock.now },
            schedule = clock.delayed(),
            trackOpen = { sink.playing },
            demand = { sink.demand() },
            halfDuplex = { false },
            drained = {},
        )
    val playout =
        Playout(
            threads = NO_THREAD,
            pull = playback::pull,
            toneWritten = playback::toneWritten,
            idle = { n -> clock.execute { sink.onIdle(n) } },
            ended = { n -> clock.execute { sink.onEnded(n) } },
            failed = { n -> clock.execute { sink.onWriteFailed(n) } },
            audible = { _, _ -> },
        )

    init {
        sink =
            TrackSink(
                schedule = clock.delayed(),
                focus = { on ->
                    events += if (on) "focus" else "unfocus"
                    clock.execute {
                        if (on) {
                            val granted = controller.enterRx()
                            clock.execute { sink.onFocus(granted) }
                        } else {
                            controller.exitRx()
                        }
                    }
                },
                drop = {
                    events += "drop"
                    clock.execute {
                        if (controller.dropRx()) {
                            controller.routeForWarmTrack()
                            clock.execute { sink.prewarm() }
                        }
                    }
                },
                needsSco = { hfpOnly },
                sco = { on ->
                    events += if (on) "sco" else "unsco"
                    if (on && scoAnswers) clock.execute { sink.onScoUp() }
                },
                prepare = {}, // the simulated device builds nothing
                open = { overSco, pad ->
                    events += "open"
                    pads += pad
                    speakerAtOpen += audio.speaker
                    if (opens) playout.attach(track.open(), pad, overSco) else 0
                },
                close = {
                    events += "close"
                    closedAt += clock.now
                    playout.detach()
                    track.close()
                },
                queued = playback::queued,
                discard = playback::discard,
                routedType = { null },
                fast = { false },
                retarget = {},
                joined = { joined },
                reply = { clock.execute { controller.prepareReply() } },
            )
    }

    /**
     * [packets] 20 ms packets of [level] from [session], one every 20 ms from [startMs] on, then its terminator unless
     * the burst loses it ([terminator] false).
     */
    fun burst(
        packets: Int,
        level: Int = 1,
        session: Int = 1,
        startMs: Long = 0,
        terminator: Boolean = true,
    ) {
        for (i in 0 until packets) later(startMs + i * FRAME_MS) { playback.play(session, voice(level), false) }
        if (terminator) later(startMs + (packets - 1) * FRAME_MS) { playback.play(session, ByteArray(0), true) }
    }

    fun later(
        ms: Long,
        task: () -> Unit,
    ) {
        clock.schedule(Runnable { task() }, ms, TimeUnit.MILLISECONDS)
    }

    /**
     * VoiceService's releaseAudio, in its order: the controller, the mix, then the sink on the playback thread. The rig
     * holds no SCO link, so there is no PlaybackSco to let go of.
     */
    fun releaseAudio() {
        controller.returnToIdle()
        playback.clear()
        clock.execute {
            sink.teardown()
            playout.end()
        }
    }

    /** The playback thread and the writer, for [ms]: the writer writes until the track blocks it, then time passes. */
    fun run(ms: Long) {
        val until = clock.now + ms
        while (clock.now < until) {
            clock.runUntilIdle()
            if (!playout.step()) clock.advance(1)
        }
        clock.runUntilIdle()
    }
}
