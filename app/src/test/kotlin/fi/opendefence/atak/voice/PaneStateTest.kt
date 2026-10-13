// SPDX-License-Identifier: Apache-2.0
package fi.opendefence.atak.voice

import fi.opendefence.atak.voice.audio.ipc.IVoiceListener.FAULT_MIC_PERMISSION
import fi.opendefence.atak.voice.audio.ipc.IVoiceListener.PTT_DENIED
import fi.opendefence.atak.voice.audio.ipc.IVoiceListener.PTT_IDLE
import fi.opendefence.atak.voice.audio.ipc.IVoiceListener.PTT_PERMIT
import fi.opendefence.atak.voice.audio.ipc.IVoiceListener.PTT_TALKING
import fi.opendefence.atak.voice.audio.ipc.IVoiceListener.PTT_TIMEOUT_WARNING
import fi.opendefence.atak.voice.core.Link
import fi.opendefence.atak.voice.core.VoiceState
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** What the pane shows for a state: the status dot, the PTT's face, the members and the listened nets. */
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

    private fun face(
        code: Int = PTT_IDLE,
        ready: Ready = Ready.READY,
        fault: Int = 0,
        held: Boolean = false,
        deniedWhileHeld: Boolean = false,
    ) = pttFaceOf(code, ready, fault, held, deniedWhileHeld)

    @Test
    fun `a live burst shows first, whatever else holds`() {
        assertEquals(PttFace.TRANSMITTING, face(PTT_PERMIT))
        assertEquals(PttFace.TRANSMITTING, face(PTT_TALKING, held = true, deniedWhileHeld = true))
        assertEquals(PttFace.TIME_LIMIT, face(PTT_TIMEOUT_WARNING, held = true))
    }

    @Test
    fun `at rest the PTT names why no press can go out, and a denial keeps that cause`() {
        assertEquals(PttFace.NO_AUDIO, face(ready = Ready.OFF))
        assertEquals(PttFace.NO_MIC, face(fault = FAULT_MIC_PERMISSION))
        assertEquals(PttFace.NOT_CONNECTED, face(PTT_DENIED, Ready.NOT_CONNECTED))
        assertEquals(PttFace.JOIN_NET, face(PTT_DENIED, Ready.NO_NET, held = true, deniedWhileHeld = true))
        assertEquals(PttFace.LISTEN_ONLY, face(ready = Ready.LISTEN_ONLY, held = true))
        assertEquals(PttFace.READY, face())
    }

    @Test
    fun `a hold waits for the air, and a denial while held asks for the release`() {
        assertEquals(PttFace.WAIT, face(held = true))
        assertEquals(PttFace.RELEASE, face(PTT_DENIED, held = true, deniedWhileHeld = true))
        assertEquals(PttFace.RELEASE, face(held = true, deniedWhileHeld = true), "the cap: IDLE again, the input still held")
        assertEquals(PttFace.DENIED, face(PTT_DENIED))
    }

    @Test
    fun `waiting, on the air, the time limit and a denial each look different`() {
        val looks = listOf(PttFace.READY, PttFace.TRANSMITTING, PttFace.TIME_LIMIT, PttFace.DENIED).map { it.background }
        assertEquals(looks.size, looks.toSet().size)
        assertTrue(PttFace.TIME_LIMIT.darkText, "dark text on the amber fill")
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
