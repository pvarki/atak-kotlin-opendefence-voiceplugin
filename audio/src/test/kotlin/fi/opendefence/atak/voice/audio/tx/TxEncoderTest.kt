// SPDX-License-Identifier: Apache-2.0
package fi.opendefence.atak.voice.audio.tx

import fi.opendefence.atak.voice.audio.ipc.IVoiceListener.PTT_DENIED
import fi.opendefence.atak.voice.audio.ipc.IVoiceListener.PTT_IDLE
import fi.opendefence.atak.voice.audio.ipc.IVoiceListener.PTT_PERMIT
import fi.opendefence.atak.voice.audio.route.SCO_COOLDOWN_MS
import java.io.IOException
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** What a codec puts out at the end of the stream, told apart from FakeEncoder's frame numbers. */
private val TAIL = listOf(byteArrayOf(-1), byteArrayOf(-2))

/**
 * Transmit's encoder (VOICE-ROADMAP M3): every packet the codec hands back goes out, oldest first, and the end of the
 * stream goes out ahead of the terminator, always a burst's last packet. Each burst encodes on a fresh codec, built
 * ahead of the press while the service is armed, and closed when the burst ends.
 */
class TxEncoderTest {
    /** What went out: each packet's bytes, and whether it was the last. */
    private fun TxRig.out() = emitted.map { it.first.toList() to it.second }

    /** FakeEncoder's packets for the frames [numbers], none of them the last. */
    private fun packets(vararg numbers: Int) = numbers.map { listOf(it.toByte()) to false }

    private fun tail() = TAIL.map { it.toList() to false }

    private val terminator = emptyList<Byte>() to true

    /** A press through TALKING, then frames until the encoders have taken [count] of them. */
    private fun TxRig.speak(count: Int = 2) {
        talk()
        while (delivered.size < count) feed()
    }

    /** [speak] on a new rig, over a warm SCO link with [sco]. */
    private fun encoding(
        count: Int,
        sco: Boolean = false,
        setUp: (TxRig) -> Unit = {},
    ): TxRig {
        val rig = TxRig(sco).also(setUp)
        if (sco) {
            rig.link.acquire(this) // playback holds a warm link
            rig.scoUp()
        }
        rig.speak(count)
        return rig
    }

    @Test
    fun `a packet the codec held comes out with the next one, oldest first`() {
        val rig = encoding(1) { it.encodersHoldFirst = true }
        assertEquals(emptyList(), rig.out(), "the codec holds the first packet")
        rig.feed()
        assertEquals(packets(1, 2), rig.out(), "both, in order")
        rig.feed()
        rig.tx.stop()
        assertEquals(packets(1, 2, 3) + terminator, rig.out())
    }

    @Test
    fun `a packet the codec still holds at the release goes out ahead of the terminator`() {
        val rig = encoding(1) { it.encodersHoldFirst = true }
        rig.tx.stop()
        assertEquals(packets(1) + terminator, rig.out())
    }

    @Test
    fun `the end of the stream goes out ahead of the terminator, and the encoder is closed after it`() {
        val rig = encoding(3) { it.encoderTail = TAIL }
        rig.tx.stop()
        assertEquals(packets(1, 2, 3) + tail() + terminator, rig.out())
        val encoder = rig.encoders.single()
        assertTrue(encoder.finished && encoder.closed)
    }

    @Test
    fun `an end of the stream that fails loses only what the codec held, and the terminator still goes out`() {
        val rig = encoding(2) { it.encoderTail = TAIL }
        val encoder = rig.encoders.first()
        encoder.throwNext = true
        rig.tx.stop()
        assertEquals(packets(1, 2) + terminator, rig.out())
        assertTrue(encoder.closed)
    }

    @Test
    fun `every end of a burst that sent voice puts the end of the stream ahead of the terminator`() {
        val exits: List<Triple<String, Boolean, (TxRig) -> Unit>> =
            listOf(
                Triple("release in TALKING", false) { r -> r.tx.stop() },
                Triple("release in WARNING", false) { r ->
                    r.tx.warn()
                    r.tx.stop()
                },
                Triple("abort with the tone: the cap, a capture fault", false) { r -> r.tx.abort(withTone = true) },
                Triple("abort without the tone: unbind, re-attach", false) { r -> r.tx.abort(withTone = false) },
                Triple("can-talk lost", false) { r -> r.tx.canTalk = false },
                Triple("foreground lost", false) { r -> r.tx.foreground = false },
                Triple("SCO lost", true) { r -> r.link.handleSystemSuspend() },
            )
        for ((name, sco, exit) in exits) {
            val rig = encoding(2, sco) { it.encoderTail = TAIL }
            exit(rig)
            assertEquals(packets(1, 2) + tail() + terminator, rig.out(), name)
        }
    }

    @Test
    fun `a burst aborted before any voice went out sends nothing, its end of stream neither`() {
        val rig =
            encoding(1) {
                it.encodersHoldFirst = true
                it.encoderTail = TAIL
            }
        rig.tx.abort(withTone = true)
        assertEquals(emptyList(), rig.out())
    }

    @Test
    fun `a release before any frame reached the encoder sends the terminator alone`() {
        val rig = TxRig().also { it.encoderTail = TAIL }
        assertTrue(rig.tx.start())
        rig.feed(level = 1_000)
        rig.toneDone()
        rig.feed()
        assertEquals(TxController.State.TALKING, rig.tx.state, "the permit tone may still be heard: the gate is closed")
        rig.tx.stop()
        assertEquals(listOf(terminator), rig.out())
    }

    @Test
    fun `a release while the BLE button's tail still holds every frame sends the terminator alone`() {
        val rig =
            TxRig().also {
                it.tx.tones = false
                it.encoderTail = TAIL
            }
        assertTrue(rig.tx.start(INPUT_GATT))
        rig.feedMany(2)
        rig.tx.stop()
        assertEquals(listOf(terminator), rig.out())
    }

    // ---- One fresh encoder per burst, built ahead of the press ----

    @Test
    fun `armed, the next burst's encoder is built ahead of the press, and the press builds none`() {
        val rig = TxRig()
        rig.scheduler.runUntilIdle()
        val ready = rig.encoders.single()
        rig.speak()
        assertEquals(listOf(ready), rig.encoders, "the burst encodes on the encoder built ahead")
        rig.tx.stop()
        assertTrue(ready.closed)
        rig.scheduler.runUntilIdle()
        assertEquals(0, rig.encoders.last().calls, "the next burst's is built once this one has ended")
        assertEquals(2, rig.encoders.size)
    }

    @Test
    fun `with no encoder ready, the press builds one as before`() {
        val rig = TxRig().also { it.encoderFails = true }
        rig.scheduler.runUntilIdle() // the build ahead fails
        assertEquals(emptyList(), rig.encoders)
        rig.encoderFails = false
        rig.speak(count = 1)
        val encoder = rig.encoders.single()
        assertEquals(1, encoder.inputs.size)
    }

    @Test
    fun `a codec the platform cannot create denies the press, also when it throws a checked exception`() {
        val rig =
            TxRig().also {
                it.tx.tones = false
                it.encoderCreationError = IOException("simulated: no codec instance")
            }
        rig.scheduler.runUntilIdle() // the build ahead fails
        assertTrue(rig.tx.start())
        rig.feed()
        assertEquals(listOf(PTT_PERMIT, PTT_DENIED, PTT_IDLE), rig.ptt)
    }

    @Test
    fun `every end of a burst closes its encoder, and the next burst encodes on a fresh one`() {
        val exits: List<Triple<String, Boolean, (TxRig) -> Unit>> =
            listOf(
                Triple("release in ACQUIRING_SCO", true) { r ->
                    r.tx.start()
                    r.tx.stop()
                },
                Triple("release in PRIMING", false) { r ->
                    r.tx.start()
                    r.tx.stop()
                },
                Triple("release in PERMIT", false) { r ->
                    r.tx.start()
                    r.feed(level = 1_000)
                    r.tx.stop()
                },
                Triple("release in TALKING", false) { r ->
                    r.speak()
                    r.tx.stop()
                },
                Triple("release in WARNING", false) { r ->
                    r.speak()
                    r.tx.warn()
                    r.tx.stop()
                },
                Triple("abort with the tone: a capture fault", false) { r ->
                    r.speak()
                    r.tx.abort(withTone = true)
                },
                Triple("abort without the tone", false) { r ->
                    r.speak()
                    r.tx.abort(withTone = false)
                },
                Triple("the cap", false) { r ->
                    r.speak()
                    r.tx.warn()
                    r.tx.abort(withTone = true)
                },
                Triple("SCO lost", true) { r ->
                    r.link.acquire(this)
                    r.scoUp()
                    r.speak()
                    r.link.handleSystemSuspend()
                },
                Triple("capture silenced", false) { r ->
                    r.speak()
                    r.tx.onCaptureSilenced(r.capturing!!, silenced = true)
                },
                Triple("can-talk lost", false) { r ->
                    r.speak()
                    r.tx.canTalk = false
                },
                Triple("foreground lost", false) { r ->
                    r.speak()
                    r.tx.foreground = false
                },
                Triple("unbind: Plant's teardown", false) { r ->
                    r.speak()
                    r.tx.abort(withTone = false)
                    r.tx.canTalk = false
                    r.tx.foreground = false
                },
                Triple("re-attach", false) { r ->
                    r.speak()
                    r.tx.abort(withTone = false)
                    r.tx.canTalk = false
                },
            )
        for ((name, sco, exit) in exits) {
            val r = TxRig(sco)
            exit(r)
            val used = r.encoders.filter { it.calls > 0 }
            assertTrue(used.all { it.closed }, "$name: the burst's encoder is closed")
            r.scheduler.runUntilIdle() // the next burst's encoder is built
            assertTrue(r.encoders.count { !it.closed } <= 1, "$name: one encoder at most stands ready")
            // The next burst, on a route without SCO, once the deny tone, the refractory and the cool-down are over.
            if (r.tx.state == TxController.State.DENYING) r.toneDone()
            r.scoNeeded = false
            r.tx.canTalk = true
            r.tx.foreground = true
            r.scheduler.advance(SCO_COOLDOWN_MS)
            r.speak(count = r.delivered.size + 1)
            val next = r.encoders.filter { it.calls > 0 && it !in used }
            assertEquals(1, next.size, "$name: one encoder took the next burst's first frame")
            assertEquals(listOf(r.delivered.last()), next.single().inputs, "$name: and it is fresh")
        }
    }

    @Test
    fun `the ready encoder is closed when the arm or the attach ends, and built again only while armed`() {
        val rig = TxRig()
        rig.scheduler.runUntilIdle()
        val first = rig.encoders.single()
        rig.tx.abort(withTone = false) // a re-attach: the service stays armed
        rig.scheduler.runUntilIdle()
        val second = rig.encoders.last()
        assertTrue(first.closed)
        assertTrue(second !== first && !second.closed, "a fresh one for the new attach")
        rig.tx.foreground = false // the teardown
        rig.scheduler.runUntilIdle()
        assertTrue(second.closed)
        assertEquals(2, rig.encoders.size, "none is built while not armed")
        rig.tx.foreground = true
        rig.scheduler.runUntilIdle()
        assertEquals(3, rig.encoders.size)
    }

    @Test
    fun `an encode failure closes a ready encoder too, and a new one takes the next frame`() {
        val rig = TxRig()
        rig.speak()
        val failing = rig.encoders.single()
        rig.tx.foreground = true // a ready encoder beside the burst's, though in use the burst has taken it
        rig.scheduler.runUntilIdle()
        val ready = rig.encoders.last()
        failing.throwNext = true
        rig.feed()
        assertTrue(failing.closed && ready.closed)
        val fresh = rig.encoders.last()
        rig.feed()
        assertTrue(fresh !== ready && fresh.inputs.size == 1, "the next frame encodes on a new encoder")
    }
}
