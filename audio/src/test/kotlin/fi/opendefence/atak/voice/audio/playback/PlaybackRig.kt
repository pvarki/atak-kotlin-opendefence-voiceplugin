// SPDX-License-Identifier: Apache-2.0
package fi.opendefence.atak.voice.audio.playback

import fi.opendefence.atak.voice.audio.ManualScheduler
import fi.opendefence.atak.voice.audio.codec.FRAME_MS
import fi.opendefence.atak.voice.audio.codec.FRAME_SAMPLES
import fi.opendefence.atak.voice.audio.codec.OpusDecoder
import java.util.concurrent.TimeUnit

/**
 * The playback path as root B wires it, on one manual clock for the playback and audio threads: AudioPlayback with
 * decoders whose first payload byte is the level they decode to, TrackSink with focus granted at once ([grant]) and
 * SCO answered at once when [scoAnswers] (a link transmit holds; otherwise the test calls onScoUp), and Playout
 * writing into [track], driven on the test's thread by [run]. The writer's reports are posted, as root B posts them.
 */
internal class PlaybackRig(
    val clock: ManualScheduler = ManualScheduler(),
    val track: FakeTrack = FakeTrack(clock),
) {
    var hfpOnly = false
    var grant = true
    var scoAnswers = true
    val events = mutableListOf<String>()
    val pads = mutableListOf<Int>()
    val closedAt = mutableListOf<Long>()

    private val decoder =
        object : OpusDecoder {
            override fun decode(opus: ByteArray) = ShortArray(FRAME_SAMPLES) { opus[0].toShort() }

            override fun close() = Unit
        }

    lateinit var sink: TrackSink
    val playback = AudioPlayback({ decoder }, { clock.now }, clock.delayed(), { sink.state == TrackSink.State.ACTIVE }, { sink.demand() })
    val playout =
        Playout(
            threads = NO_THREAD,
            pull = playback::pull,
            toneWritten = playback::toneWritten,
            idle = { n -> clock.execute { sink.onIdle(n) } },
            failed = { n -> clock.execute { sink.onWriteFailed(n) } },
        )

    init {
        sink =
            TrackSink(
                schedule = clock.delayed(),
                focus = { on ->
                    events += if (on) "focus" else "unfocus"
                    val granted = grant
                    if (on) clock.execute { sink.onFocus(granted) }
                },
                needsSco = { hfpOnly },
                sco = { on ->
                    events += if (on) "sco" else "unsco"
                    if (on && scoAnswers) clock.execute { sink.onScoUp() }
                },
                open = { overSco, pad ->
                    events += "open"
                    pads += pad
                    playout.attach(track.open(), pad, overSco)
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
                retarget = {},
            )
    }

    /** [packets] 20 ms packets of [level] from [session], one every 20 ms from [startMs] on, then its terminator. */
    fun burst(
        packets: Int,
        level: Int = 1,
        session: Int = 1,
        startMs: Long = 0,
    ) {
        for (i in 0 until packets) later(startMs + i * FRAME_MS) { playback.play(session, byteArrayOf(level.toByte()), false) }
        later(startMs + (packets - 1) * FRAME_MS) { playback.play(session, ByteArray(0), true) }
    }

    fun later(
        ms: Long,
        task: () -> Unit,
    ) {
        clock.schedule(Runnable { task() }, ms, TimeUnit.MILLISECONDS)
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
