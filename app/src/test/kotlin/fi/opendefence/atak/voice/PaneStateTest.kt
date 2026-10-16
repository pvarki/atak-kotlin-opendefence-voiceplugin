// SPDX-License-Identifier: Apache-2.0
package fi.opendefence.atak.voice

import fi.opendefence.atak.voice.audio.ipc.IVoiceListener.FAULT_BLUETOOTH_OFF
import fi.opendefence.atak.voice.audio.ipc.IVoiceListener.FAULT_MIC_PERMISSION
import fi.opendefence.atak.voice.audio.ipc.IVoiceListener.PTT_DENIED
import fi.opendefence.atak.voice.audio.ipc.IVoiceListener.PTT_IDLE
import fi.opendefence.atak.voice.audio.ipc.IVoiceListener.PTT_PERMIT
import fi.opendefence.atak.voice.audio.ipc.IVoiceListener.PTT_TALKING
import fi.opendefence.atak.voice.audio.ipc.IVoiceListener.PTT_TIMEOUT_WARNING
import fi.opendefence.atak.voice.core.Link
import fi.opendefence.atak.voice.core.Net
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
        assertEquals(PttFace.READY, restingFaceOf(PlantLink.ATTACHED, synced, 0))
        assertEquals(PttFace.NO_AUDIO, restingFaceOf(PlantLink.UNBOUND, synced, 0))
        assertEquals(PttFace.NOT_CONNECTED, restingFaceOf(PlantLink.ATTACHED, null, 0))
        assertEquals(PttFace.NOT_CONNECTED, restingFaceOf(PlantLink.ATTACHED, VoiceState(link = Link.CONNECTING), 0))
        assertEquals(PttFace.JOIN_NET, restingFaceOf(PlantLink.ATTACHED, synced.copy(currentPath = null), 0))
        assertEquals(PttFace.LISTEN_ONLY, restingFaceOf(PlantLink.ATTACHED, synced.copy(canSpeak = false), 0))
        assertEquals(PttFace.VOICE_OFF, restingFaceOf(PlantLink.UNBOUND, null, 0, voiceOn = false), "voice off unbinds on purpose")
        assertEquals(PttFace.VOICE_OFF, restingFaceOf(PlantLink.ATTACHED, synced, 0, voiceOn = false))
    }

    @Test
    fun `a missing microphone grant shows once the service is attached, before the link`() {
        assertEquals(PttFace.NO_MIC, restingFaceOf(PlantLink.ATTACHED, synced, FAULT_MIC_PERMISSION))
        assertEquals(PttFace.NO_MIC, restingFaceOf(PlantLink.ATTACHED, null, FAULT_MIC_PERMISSION))
        assertEquals(PttFace.NO_AUDIO, restingFaceOf(PlantLink.UNBOUND, synced, FAULT_MIC_PERMISSION))
        assertEquals(PttFace.VOICE_OFF, restingFaceOf(PlantLink.ATTACHED, synced, FAULT_MIC_PERMISSION, voiceOn = false))
    }

    private fun face(
        code: Int = PTT_IDLE,
        rest: PttFace = PttFace.READY,
        held: Boolean = false,
        deniedWhileHeld: Boolean = false,
    ) = pttFaceOf(code, rest, held, deniedWhileHeld)

    @Test
    fun `a live burst shows first, whatever else holds`() {
        assertEquals(PttFace.TRANSMITTING, face(PTT_PERMIT))
        assertEquals(PttFace.TRANSMITTING, face(PTT_TALKING, held = true, deniedWhileHeld = true))
        assertEquals(PttFace.TIME_LIMIT, face(PTT_TIMEOUT_WARNING, held = true))
    }

    @Test
    fun `at rest the PTT names why no press can go out, and a denial keeps that cause`() {
        assertEquals(PttFace.VOICE_OFF, face(rest = PttFace.VOICE_OFF))
        assertEquals(PttFace.NO_AUDIO, face(rest = PttFace.NO_AUDIO))
        assertEquals(PttFace.NO_MIC, face(PTT_DENIED, PttFace.NO_MIC))
        assertEquals(PttFace.NOT_CONNECTED, face(PTT_DENIED, PttFace.NOT_CONNECTED))
        assertEquals(PttFace.JOIN_NET, face(PTT_DENIED, PttFace.JOIN_NET, held = true, deniedWhileHeld = true))
        assertEquals(PttFace.LISTEN_ONLY, face(rest = PttFace.LISTEN_ONLY, held = true))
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

    @Test
    fun `a join shows as on its way until the answer is in, and as refused only once it is`() {
        val guard = Net("Missions/Guard", enter = true, listen = true)
        val red = Net("Teams/Red", enter = false, listen = true, answered = false)
        val voice = synced.copy(currentPath = "Missions/Guard", nets = listOf(guard, red))
        assertEquals(null, joinOf(voice, null))
        assertEquals(null, joinOf(voice, "Missions/Guard"), "in the net already")
        assertEquals(null, joinOf(voice.copy(link = Link.CONNECTING), "Teams/Red"), "no link, no join state")
        assertEquals(Join.JOINING, joinOf(voice, "Teams/Red"), "no answer yet: not a refusal")
        assertEquals(Join.NO_ACCESS, joinOf(voice.copy(nets = listOf(guard, red.copy(answered = true))), "Teams/Red"))
        assertEquals(Join.JOINING, joinOf(voice.copy(nets = listOf(guard, red.copy(enter = true))), "Teams/Red"))
        assertEquals(Join.NO_ACCESS, joinOf(voice, "Units/Gone"), "not listed: gone, or closed to the user")
    }

    @Test
    fun `talkers show with the net they talk in, and an unplaced one with the joined net`() {
        val voice =
            synced.copy(
                listening = setOf("Teams/Cyan", "Roles/Medic"),
                members = mapOf("Missions/Guard" to listOf("Alpha---a1"), "Teams/Cyan" to listOf("Cyan---c1")),
                talkers = listOf("Cyan---c1", "Alpha---a1", "Ghost---g1"),
            )
        val talk = talkersOf(voice)
        assertEquals(listOf("Alpha---a1", "Ghost---g1"), talk.here)
        assertEquals(mapOf("Teams/Cyan" to listOf("Cyan---c1")), talk.listened)
        assertEquals(Talkers(emptyList(), emptyMap()), talkersOf(synced))
    }

    @Test
    fun `the scan line says Bluetooth is off first, then that a scan runs, then that it found nothing`() {
        assertEquals(ScanStatus.BLUETOOTH_OFF, scanStatusOf(FAULT_BLUETOOTH_OFF, scanning = true, scanned = true, found = 2))
        assertEquals(ScanStatus.SCANNING, scanStatusOf(0, scanning = true, scanned = true, found = 0))
        assertEquals(ScanStatus.NONE_FOUND, scanStatusOf(0, scanning = false, scanned = true, found = 0))
        assertEquals(null, scanStatusOf(0, scanning = false, scanned = true, found = 1))
        assertEquals(null, scanStatusOf(0, scanning = false, scanned = false, found = 0), "no scan yet: nothing to say")
        assertEquals(ScanStatus.VOICE_OFF, scanStatusOf(FAULT_BLUETOOTH_OFF, scanning = true, scanned = true, found = 0, voiceOn = false))
    }
}
