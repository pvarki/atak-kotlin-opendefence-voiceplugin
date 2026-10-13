// SPDX-License-Identifier: Apache-2.0
package fi.opendefence.atak.voice

import fi.opendefence.atak.voice.audio.ipc.IVoiceListener.PTT_DENIED
import fi.opendefence.atak.voice.audio.ipc.IVoiceListener.PTT_IDLE
import fi.opendefence.atak.voice.audio.ipc.IVoiceListener.PTT_PERMIT
import fi.opendefence.atak.voice.audio.ipc.IVoiceListener.PTT_TALKING
import fi.opendefence.atak.voice.audio.ipc.IVoiceListener.PTT_TIMEOUT_WARNING
import fi.opendefence.atak.voice.core.Link
import fi.opendefence.atak.voice.core.VoiceState
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** What the pane shows for a state: the status dot, the PTT's label, the members and the listened nets. */
class PaneStateTest {
    private val synced = VoiceState(link = Link.SYNCED, currentPath = "Missions/Guard", canSpeak = true)

    @Test
    fun `the dot is green only when synced with the audio service attached`() {
        assertEquals(Dot.OK, dotOf(synced, PlantLink.ATTACHED))
        assertEquals(Dot.BUSY, dotOf(synced, PlantLink.UNBOUND), "the audio service is coming back")
        assertEquals(Dot.BUSY, dotOf(VoiceState(link = Link.CONNECTING), PlantLink.ATTACHED))
        assertEquals(Dot.BUSY, dotOf(VoiceState(link = Link.BACKOFF), PlantLink.ATTACHED))
        assertEquals(Dot.BAD, dotOf(VoiceState(link = Link.REFUSED), PlantLink.ATTACHED))
        assertEquals(Dot.BAD, dotOf(synced, PlantLink.UNTRUSTED))
        assertEquals(Dot.BAD, dotOf(synced, PlantLink.REFUSED))
        assertEquals(Dot.OFF, dotOf(null, PlantLink.ATTACHED))
        assertEquals(Dot.OFF, dotOf(VoiceState(link = Link.CLOSED), PlantLink.ATTACHED))
    }

    @Test
    fun `a press can go out only when attached, synced, in a net and allowed to speak`() {
        assertEquals(Ready.READY, readyOf(PlantLink.ATTACHED, synced))
        assertEquals(Ready.OFF, readyOf(PlantLink.UNBOUND, synced))
        assertEquals(Ready.NOT_CONNECTED, readyOf(PlantLink.ATTACHED, null))
        assertEquals(Ready.NOT_CONNECTED, readyOf(PlantLink.ATTACHED, VoiceState(link = Link.CONNECTING)))
        assertEquals(Ready.NO_NET, readyOf(PlantLink.ATTACHED, synced.copy(currentPath = null)))
        assertEquals(Ready.LISTEN_ONLY, readyOf(PlantLink.ATTACHED, synced.copy(canSpeak = false)))
    }

    @Test
    fun `the PTT label follows the live PTT state, then the reason a press cannot go out`() {
        assertEquals(R.string.ptt_transmitting, pttLabel(PTT_PERMIT, Ready.READY))
        assertEquals(R.string.ptt_transmitting, pttLabel(PTT_TALKING, Ready.READY))
        assertEquals(R.string.ptt_time_limit, pttLabel(PTT_TIMEOUT_WARNING, Ready.READY))
        assertEquals(R.string.ptt_denied, pttLabel(PTT_DENIED, Ready.READY), "the service's own reason: the fault line says why")
        assertEquals(R.string.ptt_join_net, pttLabel(PTT_DENIED, Ready.NO_NET), "the cause, rather than a bare denial")
        assertEquals(R.string.ptt_listen_only, pttLabel(PTT_IDLE, Ready.LISTEN_ONLY))
        assertEquals(R.string.ptt_not_connected, pttLabel(PTT_IDLE, Ready.NOT_CONNECTED))
        assertEquals(R.string.ptt_hold, pttLabel(PTT_IDLE, Ready.READY))
        assertEquals(R.string.ptt_hold, pttLabel(PTT_IDLE, Ready.OFF))
    }

    @Test
    fun `the PTT shows as transmitting from the permit through the warning`() {
        assertTrue(listOf(PTT_PERMIT, PTT_TALKING, PTT_TIMEOUT_WARNING).all(::transmitting))
        assertFalse(listOf(PTT_IDLE, PTT_DENIED).any(::transmitting))
    }

    @Test
    fun `the members are the joined net's, and nobody's without a net`() {
        val members = mapOf("Missions/Guard" to listOf("Alpha---a1", "Bravo---b1"), "Teams/Red" to listOf("Charlie---c1"))
        assertEquals(listOf("Alpha---a1", "Bravo---b1"), membersOf(synced.copy(members = members)))
        assertEquals(emptyList(), membersOf(synced.copy(currentPath = null, members = members)))
        assertEquals(emptyList(), membersOf(synced.copy(currentPath = "Teams/Blue", members = members)))
        assertEquals(emptyList(), membersOf(null))
    }

    @Test
    fun `the listened nets leave out the joined one, sorted`() {
        val voice = synced.copy(listening = setOf("Teams/Cyan", "Missions/Guard", "Roles/Medic"))
        assertEquals(listOf("Roles/Medic", "Teams/Cyan"), listenedOf(voice))
        assertEquals(emptyList(), listenedOf(null))
    }
}
