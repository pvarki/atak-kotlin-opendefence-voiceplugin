// SPDX-License-Identifier: Apache-2.0
package fi.opendefence.atak.voice.audio.vox

import android.util.Log
import fi.opendefence.atak.voice.audio.Timing
import fi.opendefence.atak.voice.audio.TimingReset
import fi.opendefence.atak.voice.audio.capture.CaptureLoop
import fi.opendefence.atak.voice.audio.capture.IDLE_TAG
import fi.opendefence.atak.voice.audio.codec.FRAME_MS
import fi.opendefence.atak.voice.audio.codec.FRAME_SAMPLES
import fi.opendefence.atak.voice.audio.ipc.IVoiceListener.PTT_IDLE
import fi.opendefence.atak.voice.audio.ipc.IVoiceListener.PTT_TALKING
import fi.opendefence.atak.voice.audio.route.RouteSnapshot
import fi.opendefence.atak.voice.audio.timings
import fi.opendefence.atak.voice.audio.tx.INPUT_VOX
import fi.opendefence.atak.voice.audio.tx.PttDispatcher
import fi.opendefence.atak.voice.audio.tx.TptTone
import fi.opendefence.atak.voice.audio.tx.TxController.State
import fi.opendefence.atak.voice.audio.tx.TxRig
import fi.opendefence.atak.voice.audio.vox.VoxRig.Companion.MIC
import fi.opendefence.atak.voice.audio.vox.VoxRig.Companion.WIRED_IN
import fi.opendefence.atak.voice.audio.vox.VoxRig.Companion.WIRED_OUT
import org.junit.Rule
import org.junit.rules.TestRule
import java.io.File
import java.util.concurrent.TimeUnit.MILLISECONDS
import java.util.concurrent.atomic.AtomicInteger
import kotlin.io.path.createTempDirectory
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.fail

/**
 * VOX's whole path (VOICE-ROADMAP M6c), from the armed record's reads to the packets: a real CaptureLoop with VOX's
 * detector and gate, a real Vox, a PttDispatcher with the service's cap and TxRig's TxController, wired as VoiceService
 * wires them, the capture thread's posts to the audio thread and VOX's reports to the detector's summary included. The
 * test is the wired headset's microphone, which hears a quiet room and two utterances ([sound]), and the clock: the
 * audio thread runs a frame's time of its tasks during each read, so it hears of each read a frame later. A gate of its
 * own, given the same sound, says which reads each burst may send.
 */
class VoxPathTest {
    @get:Rule
    val reset: TestRule = TimingReset()

    private val rig = TxRig()
    private val tx = rig.tx
    private val audio = rig.scheduler
    private val dir = createTempDirectory("vox").toFile()
    private val reports = mutableListOf<VoxState>()
    private val reads = mutableListOf<ShortArray>() // every frame the record read, by identity
    private var queuedUntil = 0L // our voice waits to play until then, in ms: the open's busy rule (playback.queued())
    private val ids = AtomicInteger(IDLE_TAG) // VOX's numbers, which every run of the capture shares
    private val detector = VoxDetector(VoxGate(VOX_WARM_FRAMES) { 0.0 }, now = { MILLISECONDS.toNanos(audio.now) }, whose = { 0 })

    private val loop: CaptureLoop =
        CaptureLoop(
            onFrame = { burst, pcm -> audio.execute { tx.onPcm(burst, pcm) } },
            onFault = { fail("capture fault $it") },
            onSilenced = { _, _ -> },
            detect = detector::onFrame,
            voxIds = ids,
            onVoxOpen = { burst -> audio.execute { vox.onOpen(burst) } },
            onVoxClose = { burst -> audio.execute { vox.onClose(burst) } },
        )

    private val dispatcher = PttDispatcher(audio, tx::start, tx::stop, tx::warn) { tx.abort(withTone = true) }

    private val vox: Vox =
        Vox(
            audio = audio,
            scoLink = rig.link,
            mark = VoxPauseMark(File(dir, "vox-pause")),
            devices = { RouteSnapshot(listOf(MIC, WIRED_IN), WIRED_OUT, null, null) },
            armed = { tx.foreground },
            canTalk = { tx.canTalk },
            transmitting = { tx.state != State.IDLE },
            locked = { false },
            arm = { loop.hold().also { loop.retag(IDLE_TAG) } }, // AudioCapture.arm: the record held, and idle
            start = { fail("a press's record") },
            stop = { fail("VOX's record stopped") },
            releaseHold = loop::releaseHold,
            holdMode = {},
            report = { reports += it },
            lockedConnect = {},
            lockedUsbOpen = {},
            switched = {},
            lifted = { _, _ -> },
            press = { dispatcher.down(INPUT_VOX, it) },
            release = { dispatcher.up(INPUT_VOX) },
            forget = { dispatcher.forgetVox() },
            untag = loop::untag,
            tagged = { loop.burst == it }, // AudioCapture.tagged: the live record is this loop's
            routed = { WIRED_IN },
            busy = { audio.now < queuedUntil },
            othersBusy = { false },
            onAir = detector::onAir,
            refusedBusy = detector::refusedBusy,
            refusedLockedUsb = detector::refusedLockedUsb,
        ).also {
            rig.onCapture = it::capture
            rig.onPttAlso = { state -> if (state == PTT_IDLE) audio.execute { it.evaluate() } } // as Plant does
        }

    @AfterTest
    fun removeMark() {
        dir.deleteRecursively()
    }

    /** VOX on over the wired headset, its record's input checked and the first encoder built: ARMED. */
    private fun listen() {
        vox.setSwitch(true)
        vox.onRoute(WIRED_IN, loop.holdGenerationNow) // the record reports its input
        audio.runUntilIdle()
        assertEquals(VoxState.ARMED, reports.last())
        reports.clear()
    }

    /**
     * 9 s of a quiet room, pink noise at -60 dBFS, with two 1 s utterances over it at 3 and 6 s, each from a frame's
     * first sample: the telephone band's noise at -26 dBFS, a voice's band and level.
     */
    private fun sound(): DoubleArray =
        Noise.PINK
            .of(-60.0, 9.0, 1)
            .mix(Noise.BAND.of(-26.0, 1.0, 2), samples(3.0))
            .mix(Noise.BAND.of(-26.0, 1.0, 3), samples(6.0))

    /**
     * The record reads [sound] on this thread, the capture thread's, until it stops, and the audio thread then runs
     * what is left. Returns the gate's answer after each frame, from a gate of its own.
     */
    private fun play(sound: DoubleArray): BooleanArray {
        val heard = frames(sound)
        loop.running.set(true)
        loop.pump(
            read = { frame ->
                audio.advance(FRAME_MS.toLong())
                if (reads.size < heard.size) {
                    heard[reads.size].copyInto(frame)
                    reads += frame
                } else {
                    loop.running.set(false) // the record stops
                }
                FRAME_SAMPLES
            },
            reopen = { fail("a reopen") },
        )
        audio.runUntilIdle()
        return VoxGate(VOX_WARM_FRAMES) { 0.0 }.decide(sound)
    }

    /**
     * What each burst may send, by the gate's [answers]: the reads from the one before its open, the onset ring's
     * first, to the one before its close.
     */
    private fun bursts(answers: BooleanArray): List<List<ShortArray>> =
        answers.opens().zip(answers.closes()) { open, close -> reads.subList(open - 1, close) }

    /** The frames each encoder took, for the encoders that took any: one a burst. */
    private fun encoded(): List<List<ShortArray>> = rig.encoders.map { it.inputs }.filter { it.isNotEmpty() }

    /** The armed run's release summary, as VOX's record stops. */
    private fun summary(): String {
        detector.summary()
        return Log.lines.single { "armed run" in it }.substringAfter(": ")
    }

    /** VOX's TIMING lines, the decision's time cut off. */
    private fun voxLines(): List<String> = timings().filter { it.startsWith("vox.") }.map { it.substringBefore(" dec=") }

    @Test
    fun `each utterance goes out from its first frame in a burst of its own, which the gate's close ends`() {
        Timing.on = true
        listen()
        val answers = play(sound())
        assertEquals(listOf(151, 301), answers.opens(), "each utterance opens the gate on its second frame")
        val bursts = bursts(answers)
        assertEquals(bursts, encoded(), "a fresh encoder a burst, fed its onset ring and the frames after it alone, by identity")
        assertEquals(
            bursts.flatMap { List(it.size) { false } + true },
            rig.emitted.map { it.second },
            "a packet a frame, then the terminator",
        )
        assertEquals(2, rig.keyUps)
        assertEquals(listOf(PTT_TALKING, PTT_IDLE, PTT_TALKING, PTT_IDLE), rig.ptt, "TALKING at once, with tones on")
        assertEquals(listOf(TptTone.PERMIT, TptTone.PERMIT), rig.tones.map { it.tone }, "the permit tone at each open")
        assertEquals(listOf(VoxState.OPEN, VoxState.ARMED, VoxState.OPEN, VoxState.ARMED), reports)
        assertEquals(
            listOf("vox.open b=-2 f=151", "vox.take b=-2 why=0", "vox.end b=-2 by=0") +
                listOf("vox.open b=-3 f=301", "vox.take b=-3 why=0", "vox.end b=-3 by=0"),
            voxLines(),
            "VOX takes each open, and each burst ends at the gate's close",
        )
        assertEquals(IDLE_TAG, loop.burst)
        assertEquals(
            "VOX armed run: 450 frames, 0 all zero, 2 opens on air for 4 s, 0 frames sent while ours played, " +
                "0 while other apps' played, 0 incoming voice samples drained unheard, 0 onsets suppressed, 0 refused busy, " +
                "0 refused locked on USB",
            summary(),
            "each 1 s utterance on air from its take to its gate's close, 89 frames on",
        )
    }

    @Test
    fun `an open a stopped run posts is refused, as the live record does not carry its number`() {
        Timing.on = true
        listen()
        // The last run's capture thread, stopped after its last running check: its gate still opens on that read, and
        // it posts the open and the ring under a number of its own while VOX's new record listens, idle.
        var reads = 0
        lateinit var stopped: CaptureLoop
        stopped =
            CaptureLoop(
                onFrame = { burst, pcm -> audio.execute { tx.onPcm(burst, pcm) } },
                onFault = { fail("capture fault $it") },
                onSilenced = { _, _ -> },
                detect = { _, _ ->
                    if (++reads == 2) stopped.running.set(false) // stop() lands as the read is judged
                    reads == 2
                },
                voxIds = ids,
                onVoxOpen = { burst -> audio.execute { vox.onOpen(burst) } },
                onVoxClose = { burst -> audio.execute { vox.onClose(burst) } },
            )
        stopped.running.set(true)
        stopped.burst = IDLE_TAG
        stopped.pump(read = { FRAME_SAMPLES }, reopen = { fail("a reopen") })
        audio.runUntilIdle()
        assertEquals(listOf("vox.open b=-2 f=1", "vox.take b=-2 why=1"), voxLines(), "not listening: not the live record's")
        assertEquals(emptyList(), rig.captures, "nothing pressed")
        assertEquals(emptyList(), encoded(), "its ring dropped")
        assertEquals(emptyList(), reports)
        val answers = play(sound())
        assertEquals(bursts(answers), encoded(), "the live record's utterances go out as ever")
        assertEquals(listOf(VoxState.OPEN, VoxState.ARMED, VoxState.OPEN, VoxState.ARMED), reports)
    }

    @Test
    fun `an open refused while voice waits to play sends nothing of its utterance, and the next one goes out`() {
        Timing.on = true
        listen()
        queuedUntil = 5_000 // voice came in at the first utterance and waits to play
        val answers = play(sound())
        assertEquals(listOf(151, 301), answers.opens())
        assertEquals(bursts(answers).drop(1), encoded(), "the first utterance reaches no encoder, its onset ring neither")
        assertEquals(listOf(-3, null), rig.captures, "transmit never hears of the refused number")
        assertEquals(1, rig.keyUps)
        assertEquals(listOf(VoxState.OPEN, VoxState.ARMED), reports)
        assertEquals(
            listOf("vox.open b=-2 f=151", "vox.take b=-2 why=3", "vox.open b=-3 f=301", "vox.take b=-3 why=0", "vox.end b=-3 by=0"),
            voxLines(),
            "refused as busy, and not tried again while the gate stayed open",
        )
        assertEquals(
            "VOX armed run: 450 frames, 0 all zero, 1 opens on air for 2 s, 0 frames sent while ours played, " +
                "0 while other apps' played, 0 incoming voice samples drained unheard, 0 onsets suppressed, 1 refused busy, " +
                "0 refused locked on USB",
            summary(),
        )
    }
}
