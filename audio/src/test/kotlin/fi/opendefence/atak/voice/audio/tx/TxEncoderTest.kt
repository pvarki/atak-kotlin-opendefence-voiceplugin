// SPDX-License-Identifier: Apache-2.0
package fi.opendefence.atak.voice.audio.tx

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** What a codec puts out at the end of the stream, told apart from FakeEncoder's frame numbers. */
private val TAIL = listOf(byteArrayOf(-1), byteArrayOf(-2))

/**
 * Transmit's encoder (VOICE-ROADMAP M3): every packet the codec hands back goes out, oldest first, and the end of the
 * stream goes out ahead of the terminator, always a burst's last packet.
 */
class TxEncoderTest {
    /** What went out: each packet's bytes, and whether it was the last. */
    private fun TxRig.out() = emitted.map { it.first.toList() to it.second }

    /** FakeEncoder's packets for the frames [numbers], none of them the last. */
    private fun packets(vararg numbers: Int) = numbers.map { listOf(it.toByte()) to false }

    private fun tail() = TAIL.map { it.toList() to false }

    private val terminator = emptyList<Byte>() to true

    /** A press through TALKING (warm SCO with [sco]), then frames until the encoder has taken [count] of them. */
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
        rig.talk()
        while (rig.delivered.size < count) rig.feed()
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
}
