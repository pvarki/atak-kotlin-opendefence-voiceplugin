// SPDX-License-Identifier: Apache-2.0
package fi.opendefence.atak.voice.core

import fi.opendefence.atak.voice.core.wire.MumbleMessageType
import kotlin.test.Test
import kotlin.test.assertEquals

/** The M2 lines of the send path (VOICE-ROADMAP M2): one per UDPTunnel write, and only with timing on. */
class VoiceClientTimingTest {
    @Test
    fun `with timing, each voice packet written logs its index in the burst and whether it ends it`() {
        val (wire, lines) = twoBursts(timing = true)
        assertEquals(
            listOf("tx.write k=0 seq=0 last=0", "tx.write k=1 seq=2 last=0", "tx.write k=2 seq=4 last=1", "tx.write k=0 seq=0 last=0"),
            lines,
        )
        assertEquals(twoBursts(timing = false).first, wire, "timing changes nothing on the wire")
    }

    @Test
    fun `without timing, the client logs no timing line`() = assertEquals(emptyList(), twoBursts(timing = false).second)

    @Test
    fun `beacons log their own lines, and a burst's frames count from its first frame`() {
        val burst = listOf("tx.beacon k=0", "tx.beacon k=1", "tx.beacon k=2", "tx.write k=0 seq=15 last=0", "tx.write k=1 seq=17 last=1")
        val tap = listOf("tx.beacon k=0") // released before its audio: no packet ends it
        val untrained = listOf("tx.write k=0 seq=0 last=0", "tx.write k=1 seq=2 last=1")
        assertEquals(burst + tap + untrained, beaconRun(timing = true))
    }

    @Test
    fun `without timing, beacons log no timing line either`() = assertEquals(emptyList(), beaconRun(timing = false))

    // A press whose train its first frame ends, a tap released before its audio, and a burst with no train ahead.
    private fun beaconRun(timing: Boolean): List<String> =
        ClientRig(murmur = true, timing = timing, beacons = true).use { rig ->
            val peer = rig.secured()
            rig.speaking()
            peer.expectQueries()
            timings(
                logged {
                    rig.client.keyUp()
                    rig.pump()
                    rig.scheduler.advance(2 * VoiceClient.BEACON_MS)
                    rig.client.sendVoice(byteArrayOf(1), false)
                    rig.client.sendVoice(byteArrayOf(), true)
                    rig.client.keyUp()
                    rig.client.unkey()
                    rig.client.sendVoice(byteArrayOf(2), false)
                    rig.client.sendVoice(byteArrayOf(), true)
                    rig.pump()
                },
            )
        }

    // A burst of two frames and its terminator, and the first frame of the next one, from a speaking client: the
    // tunnelled packets as the fake Murmur read them, and the timing lines.
    private fun twoBursts(timing: Boolean): Pair<List<List<Byte>>, List<String>> =
        ClientRig(murmur = true, timing = timing).use { rig ->
            val peer = rig.secured()
            rig.speaking()
            peer.expectQueries()
            val records =
                logged {
                    rig.client.sendVoice(byteArrayOf(1), false)
                    rig.client.sendVoice(byteArrayOf(2), false)
                    rig.client.sendVoice(byteArrayOf(), true)
                    rig.client.sendVoice(byteArrayOf(3), false)
                    rig.pump()
                }
            List(4) { peer.expect(MumbleMessageType.UDP_TUNNEL).body.toList() } to timings(records)
        }
}
