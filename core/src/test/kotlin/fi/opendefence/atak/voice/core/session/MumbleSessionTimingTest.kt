// SPDX-License-Identifier: Apache-2.0
package fi.opendefence.atak.voice.core.session

import fi.opendefence.atak.voice.core.channelRemove
import fi.opendefence.atak.voice.core.logged
import fi.opendefence.atak.voice.core.timings
import fi.opendefence.atak.voice.core.voicePacket
import fi.opendefence.atak.voice.core.wire.Mumble
import fi.opendefence.atak.voice.core.wire.MumbleMessageType
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs

/** The M2 lines of the receive path (VOICE-ROADMAP M2): one per voice packet read, and only with timing on. */
class MumbleSessionTimingTest {
    @Test
    fun `with timing, each packet read logs its index in its speaker's burst and its sequence, never the speaker`() {
        val (events, lines) = receive(timing = true)
        assertEquals(
            listOf(
                "rx.read k=0 seq=0 n=2 last=0", // speaker 5
                "rx.read k=0 seq=40 n=2 last=0", // speaker 6
                "rx.read k=1 seq=2 n=2 last=0",
                "rx.read k=2 seq=4 n=0 last=1", // the terminator ends speaker 5's burst
                "rx.read k=0 seq=0 n=0 last=0", // speaker 7 keyed up
                "rx.read k=1 seq=42 n=2 last=0",
                "rx.read k=0 seq=0 n=2 last=0",
            ),
            lines,
        )
        assertEquals(receive(timing = false).first, events, "timing changes no event")
    }

    @Test
    fun `without timing, a session logs no timing line`() = assertEquals(emptyList(), receive(timing = false).second)

    // Two speakers' packets, a malformed one among them, from the fake Murmur: the voice events as the session
    // posted them, and the timing lines. The closing sentinel is read only after the last packet's line was logged.
    private fun receive(timing: Boolean): Pair<List<String>, List<String>> =
        SessionRig(timing = timing).use { rig ->
            val peer = rig.secured().second
            val opus = byteArrayOf(0x11, 0x22)
            val sent =
                listOf(
                    voicePacket(session = 5, sequence = 0, opus = opus),
                    voicePacket(session = 6, sequence = 40, opus = opus),
                    voicePacket(session = 5, sequence = 2, opus = opus),
                    voicePacket(session = 5, sequence = 4, opus = byteArrayOf(), terminator = true),
                    byteArrayOf(0x80.toByte()), // malformed: no event and no line
                    voicePacket(session = 7, sequence = 0, opus = byteArrayOf()), // a key-up
                    voicePacket(session = 6, sequence = 42, opus = opus),
                    voicePacket(session = 5, sequence = 0, opus = opus),
                )
            val events = mutableListOf<String>()
            val records =
                logged {
                    sent.forEach { peer.sendRaw(MumbleMessageType.UDP_TUNNEL, it) }
                    peer.send(MumbleMessageType.CHANNEL_REMOVE, channelRemove(999))
                    repeat(sent.size - 1) {
                        val p = assertIs<Event.Voice>(rig.next()).packet
                        events += "${p.session} ${p.sequence} ${p.terminator} ${p.opusPayload.toList()}"
                    }
                    assertEquals(999, rig.message<Mumble.ChannelRemove>().channelId)
                }
            events to timings(records)
        }
}
