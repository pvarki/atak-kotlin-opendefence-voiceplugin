package fi.opendefence.atak.voice

import fi.opendefence.atak.voice.audio.ipc.IVoiceListener.FAULT_BLUETOOTH_OFF
import fi.opendefence.atak.voice.audio.ipc.IVoiceListener.FAULT_MIC_PERMISSION
import fi.opendefence.atak.voice.audio.ipc.IVoiceListener.PTT_DENIED
import fi.opendefence.atak.voice.audio.ipc.IVoiceListener.PTT_IDLE
import fi.opendefence.atak.voice.audio.ipc.IVoiceListener.PTT_PERMIT
import fi.opendefence.atak.voice.audio.ipc.IVoiceListener.PTT_TALKING
import fi.opendefence.atak.voice.audio.ipc.IVoiceListener.PTT_TIMEOUT_WARNING
import fi.opendefence.atak.voice.audio.ipc.IVoiceListener.VOX_ARMED
import fi.opendefence.atak.voice.audio.ipc.IVoiceListener.VOX_NOT_ARMED
import fi.opendefence.atak.voice.audio.ipc.IVoiceListener.VOX_NO_HEADSET
import fi.opendefence.atak.voice.audio.ipc.IVoiceListener.VOX_OFF
import fi.opendefence.atak.voice.audio.ipc.IVoiceListener.VOX_OPEN
import fi.opendefence.atak.voice.audio.ipc.IVoiceListener.VOX_PAUSED_HEADSET
import fi.opendefence.atak.voice.audio.ipc.IVoiceListener.VOX_PAUSED_MIC
import fi.opendefence.atak.voice.audio.ipc.IVoiceListener.VOX_PAUSED_USER
import fi.opendefence.atak.voice.audio.ipc.IVoiceListener.VOX_WAITING_NET
import fi.opendefence.atak.voice.audio.ipc.IVoicePlant.VOX_SENSITIVITY_DEFAULT
import fi.opendefence.atak.voice.audio.ipc.IVoicePlant.VOX_SENSITIVITY_MAX
import fi.opendefence.atak.voice.core.Link
import fi.opendefence.atak.voice.core.Net
import fi.opendefence.atak.voice.core.Refusal
import fi.opendefence.atak.voice.core.VoiceState
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** What the pane shows for a state. */
class PaneStateTest {
    @Test
    fun `initials take the first two letters or digits, upper-cased`() {
        assertEquals("AL", initials("alpha-1"))
        assertEquals("R2", initials("r2"))
        assertEquals("", initials("--"))
    }

    @Test
    fun `a member keeps one avatar fill`() {
        assertEquals(avatarFill("BRAVO"), avatarFill("BRAVO"))
        assertTrue(avatarFill("BRAVO") in listOf(0xFF2C4D55, 0xFF3C4130, 0xFF3A2D4A, 0xFF4A3A2A, 0xFF2D3F5C, 0xFF4A2D36))
    }

    @Test
    fun `dot colours come from the Matrix palette`() {
        assertEquals(R.color.ok, colorOf(Dot.OK))
        assertEquals(R.color.warn_button, colorOf(Dot.BUSY))
        assertEquals(R.color.danger, colorOf(Dot.BAD))
        assertEquals(R.color.muted, colorOf(Dot.OFF))
    }

    private val synced = VoiceState(link = Link.SYNCED, currentPath = "Missions/Guard", inWantedNet = true, canSpeak = true)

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
    fun `the link line is Connecting for a server never synced and Reconnecting for one that was`() {
        assertEquals(LinkLine.CLOSED, linkLineOf(VoiceState(link = Link.CLOSED), known = false, online = true))
        assertEquals(LinkLine.SYNCED, linkLineOf(synced, known = false, online = true))
        val dialling = VoiceState(link = Link.CONNECTING)
        assertEquals(LinkLine.CONNECTING, linkLineOf(dialling, known = false, online = true))
        assertEquals(LinkLine.RECONNECTING, linkLineOf(dialling, known = true, online = true))
        val lost = VoiceState(link = Link.BACKOFF, refusal = Refusal.LINK_LOST)
        assertEquals(LinkLine.RECONNECTING, linkLineOf(lost, known = true, online = true))
        assertEquals(LinkLine.CONNECTING, linkLineOf(lost, known = false, online = true))
    }

    @Test
    fun `a sync is recorded only at the change into SYNCED`() {
        assertTrue(enteredSync(null, synced))
        assertTrue(enteredSync(VoiceState(link = Link.CONNECTING), synced))
        assertTrue(enteredSync(VoiceState(link = Link.BACKOFF), synced))
        assertFalse(enteredSync(synced, synced), "a snapshot while synced, such as Clear Content's, records nothing")
        assertFalse(enteredSync(synced, VoiceState(link = Link.BACKOFF)))
    }

    @Test
    fun `a server that never answered reads No service, unless it is known or the device is offline`() {
        val nothing = VoiceState(link = Link.BACKOFF, refusal = Refusal.NO_SERVER)
        assertEquals(LinkLine.NO_SERVICE, linkLineOf(nothing, known = false, online = true))
        assertEquals(LinkLine.CONNECTING, linkLineOf(nothing, known = false, online = false), "offline: nothing was tried")
        assertEquals(LinkLine.RECONNECTING, linkLineOf(nothing, known = true, online = true))
        val redial = VoiceState(link = Link.CONNECTING, refusal = Refusal.NO_SERVER)
        assertEquals(LinkLine.NO_SERVICE, linkLineOf(redial, known = false, online = true), "no flicker between retries")
    }

    @Test
    fun `every other refusal shows its own text, and a redial after one reads Connecting`() {
        assertEquals(LinkLine.REFUSED, linkLineOf(VoiceState(link = Link.BACKOFF, refusal = Refusal.WRONG_SERVER_PW), false, true))
        assertEquals(LinkLine.REFUSED, linkLineOf(VoiceState(link = Link.REFUSED, refusal = Refusal.TLS), false, true))
        assertEquals(LinkLine.REFUSED, linkLineOf(VoiceState(link = Link.REFUSED, refusal = Refusal.TLS), true, true))
        assertEquals(LinkLine.CONNECTING, linkLineOf(VoiceState(link = Link.CONNECTING, refusal = Refusal.TLS), false, true))
    }

    @Test
    fun `a press can go out only when attached, synced, in the net the user joined and allowed to speak`() {
        assertEquals(PttFace.READY, restingFaceOf(PlantLink.ATTACHED, synced, 0))
        assertEquals(PttFace.NO_AUDIO, restingFaceOf(PlantLink.UNBOUND, synced, 0))
        assertEquals(PttFace.NOT_CONNECTED, restingFaceOf(PlantLink.ATTACHED, null, 0))
        assertEquals(PttFace.NOT_CONNECTED, restingFaceOf(PlantLink.ATTACHED, VoiceState(link = Link.CONNECTING), 0))
        val outside = synced.copy(inWantedNet = false, canSpeak = false)
        assertEquals(PttFace.JOIN_NET, restingFaceOf(PlantLink.ATTACHED, outside.copy(currentPath = null), 0))
        assertEquals(PttFace.JOIN_NET, restingFaceOf(PlantLink.ATTACHED, outside, 0), "a net the server put the session in")
        assertEquals(PttFace.LISTEN_ONLY, restingFaceOf(PlantLink.ATTACHED, synced.copy(canSpeak = false), 0))
        assertEquals(PttFace.VOICE_OFF, restingFaceOf(PlantLink.UNBOUND, null, 0, voiceOn = false), "voice off unbinds on purpose")
        assertEquals(PttFace.VOICE_OFF, restingFaceOf(PlantLink.ATTACHED, synced, 0, voiceOn = false))
    }

    @Test
    fun `moved up out of a net that is gone, the card line names it until the user joins again, and the PTT asks for a join`() {
        val moved =
            VoiceState(
                link = Link.SYNCED,
                currentPath = "Units/A",
                nets = listOf(Net("Units/A", enter = true, listen = true)),
                lostNet = "Units/A/Red",
            )
        assertEquals(Join.LOST, joinOf(moved, null), "root A forgot the stored net")
        assertEquals(Join.LOST, joinOf(moved, "Units/A/Red"))
        assertEquals(null, joinOf(moved.copy(link = Link.CONNECTING), null), "no link, no join state")
        assertEquals(PttFace.JOIN_NET, restingFaceOf(PlantLink.ATTACHED, moved, 0))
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
        assertEquals(Join.NOT_JOINED, joinOf(voice, null), "in a net the user has not joined")
        assertEquals(null, joinOf(voice.copy(currentPath = null), null), "in no net")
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
    fun `VOX's line follows the service, whatever is stored, and shows nothing while voice is off`() {
        val attached = PlantLink.ATTACHED
        val on = { state: Int -> VoxUi(on = true, state = state) }
        assertEquals(null, voxLineOf(voiceOn = false, attached, on(VOX_ARMED)))
        assertEquals(null, voxLineOf(voiceOn = true, PlantLink.UNBOUND, on(VOX_ARMED)))
        assertEquals(null, voxLineOf(voiceOn = true, attached, VoxUi(on = false, state = VOX_OFF)))
        val stray = voxLineOf(voiceOn = true, attached, VoxUi(on = false, state = VOX_ARMED))
        assertEquals(VoxLine.ARMED, stray, "VOX that runs shows, whatever the stored switch says")
        val lines =
            mapOf(
                VOX_NO_HEADSET to VoxLine.NO_HEADSET,
                VOX_ARMED to VoxLine.ARMED,
                VOX_OPEN to VoxLine.OPEN,
                VOX_PAUSED_HEADSET to VoxLine.PAUSED_HEADSET,
                VOX_PAUSED_MIC to VoxLine.PAUSED_MIC,
                VOX_PAUSED_USER to VoxLine.PAUSED_USER,
                VOX_WAITING_NET to VoxLine.WAITING_NET,
                VOX_NOT_ARMED to VoxLine.NOT_ARMED,
                VOX_OFF to null, // the replay has not landed yet
            )
        for ((state, line) in lines) assertEquals(line, voxLineOf(voiceOn = true, attached, on(state)), "state $state")
        assertEquals((VOX_OFF..VOX_PAUSED_USER).toSet(), lines.keys, "every code the binder defines (PlantClient's range)")
        assertEquals(VoxLine.entries.toSet(), lines.values.filterNotNull().toSet(), "a line of its own for each code")
        assertEquals(VoxLine.ARMED, voxLineOf(voiceOn = true, attached, on(VOX_PAUSED_USER + 1)), "a later code shows as on")
    }

    @Test
    fun `the VOX box is checked while VOX is wanted or runs, so a tap can always turn it off`() {
        assertTrue(voxChecked(VoxUi(on = true, state = VOX_OFF)))
        assertTrue(voxChecked(VoxUi(on = false, state = VOX_ARMED)), "another caller's VOX")
        assertTrue(voxChecked(VoxUi(on = false, state = VOX_PAUSED_MIC)))
        assertFalse(voxChecked(VoxUi(on = false, state = VOX_OFF)))
        assertTrue(voxChecked(VoxUi(on = false, state = VOX_OPEN)), "a tap turns VOX off")
    }

    @Test
    fun `Default restores the default sensitivity, so it is enabled anywhere but there`() {
        assertFalse(voxDefaultEnabled(VOX_SENSITIVITY_DEFAULT))
        for (position in listOf(0, VOX_SENSITIVITY_DEFAULT - 1, VOX_SENSITIVITY_DEFAULT + 1, VOX_SENSITIVITY_MAX)) {
            assertTrue(voxDefaultEnabled(position), "at $position")
        }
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
