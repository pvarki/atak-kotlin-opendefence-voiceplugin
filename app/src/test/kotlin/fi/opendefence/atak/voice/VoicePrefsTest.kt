package fi.opendefence.atak.voice

import fi.opendefence.atak.voice.audio.ipc.IVoiceListener
import fi.opendefence.atak.voice.audio.ipc.IVoicePlant.VOX_SENSITIVITY_DEFAULT
import fi.opendefence.atak.voice.audio.ipc.IVoicePlant.VOX_SENSITIVITY_MAX
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** VoicePrefs over an in-memory SharedPreferences: the values, and clear content removing the net, the device and the servers. */
class VoicePrefsTest {
    private val sp = MemoryPrefs()
    private val prefs = VoicePrefs(sp)

    @Test
    fun `both values are stored and read back`() {
        assertNull(prefs.netPath)
        assertNull(prefs.pttAddress)
        prefs.netPath = "Teams/Red"
        prefs.pttAddress = "AA:BB:CC:DD:EE:FF"
        assertEquals("Teams/Red", VoicePrefs(sp).netPath)
        assertEquals("AA:BB:CC:DD:EE:FF", VoicePrefs(sp).pttAddress)
    }

    @Test
    fun `a lost net is forgotten only while it is still the stored one`() {
        prefs.netPath = "Teams/Red"
        prefs.forgetNet("Missions/Red")
        assertEquals("Teams/Red", prefs.netPath, "the user chose another since")
        prefs.forgetNet("Teams/Red")
        assertNull(VoicePrefs(sp).netPath)
    }

    @Test
    fun `the tones are off until turned on`() {
        assertFalse(prefs.tones)
        prefs.tones = true
        assertTrue(VoicePrefs(sp).tones)
        prefs.tones = false
        assertFalse(VoicePrefs(sp).tones)
    }

    @Test
    fun `voice is on until turned off`() {
        assertFalse(prefs.voiceOff)
        prefs.voiceOff = true
        assertTrue(VoicePrefs(sp).voiceOff)
    }

    @Test
    fun `VOX is off until turned on`() {
        assertFalse(prefs.vox)
        prefs.vox = true
        assertTrue(VoicePrefs(sp).vox)
    }

    @Test
    fun `volume-up PTT is off until turned on`() {
        assertFalse(prefs.volumeKeyPtt)
        prefs.volumeKeyPtt = true
        assertTrue(VoicePrefs(sp).volumeKeyPtt)
        prefs.volumeKeyPtt = false
        assertFalse(VoicePrefs(sp).volumeKeyPtt)
    }

    @Test
    fun `headset PTT is off until turned on`() {
        assertFalse(prefs.headsetPtt)
        prefs.headsetPtt = true
        assertTrue(VoicePrefs(sp).headsetPtt)
        prefs.headsetPtt = false
        assertFalse(VoicePrefs(sp).headsetPtt)
    }

    @Test
    fun `VOX's sensitivity is the default until moved, and a stored one out of range reads as the default`() {
        assertEquals(VOX_SENSITIVITY_DEFAULT, prefs.voxSensitivity)
        for (position in listOf(0, VOX_SENSITIVITY_MAX, VOX_SENSITIVITY_DEFAULT)) {
            prefs.voxSensitivity = position
            assertEquals(position, VoicePrefs(sp).voxSensitivity)
        }
        for (stray in listOf(-1, VOX_SENSITIVITY_MAX + 1)) {
            sp.values["vox_sensitivity"] = stray
            assertEquals(VOX_SENSITIVITY_DEFAULT, prefs.voxSensitivity, "$stray")
        }
    }

    @Test
    fun `a running VOX against the stored switch is stray`() {
        assertTrue(prefs.voxStray(IVoiceListener.VOX_ARMED), "VOX runs unasked")
        assertFalse(prefs.voxStray(IVoiceListener.VOX_OFF))
        prefs.vox = true
        assertFalse(prefs.voxStray(IVoiceListener.VOX_ARMED))
        prefs.vox = false
        assertTrue(prefs.voxStray(IVoiceListener.VOX_PAUSED_MIC), "any state but OFF")
    }

    @Test
    fun `a synced host is added once, and the earlier ones stay`() {
        assertEquals(emptySet(), prefs.syncedHosts)
        prefs.synced("mumble.one.example")
        prefs.synced("mumble.two.example")
        assertEquals(setOf("mumble.one.example", "mumble.two.example"), VoicePrefs(sp).syncedHosts)
        val written = sp.values["synced_hosts"]
        prefs.synced("mumble.one.example")
        assertTrue(written === sp.values["synced_hosts"], "a known host writes nothing")
        assertEquals(setOf("mumble.one.example", "mumble.two.example"), prefs.syncedHosts)
    }

    @Test
    fun `clear removes the net, the device and the synced hosts, synchronously, and nothing else`() {
        sp.values["someone_else"] = "kept"
        prefs.netPath = "Missions/Alpha"
        prefs.pttAddress = "AA:BB:CC:DD:EE:FF"
        prefs.synced("mumble.one.example")
        prefs.tones = true
        prefs.vox = true
        prefs.voxSensitivity = 70
        prefs.volumeKeyPtt = true
        prefs.headsetPtt = true
        prefs.clear()
        assertNull(prefs.netPath)
        assertNull(prefs.pttAddress)
        assertEquals(emptySet(), prefs.syncedHosts)
        assertTrue(prefs.tones, "a setting, not data")
        assertEquals(
            mapOf<String, Any?>(
                "someone_else" to "kept",
                "ptt_tones" to true,
                "vox" to true,
                "vox_sensitivity" to 70,
                "volume_key_ptt" to true,
                "headset_ptt" to true,
            ),
            sp.values,
        )
        assertEquals(1, sp.commits)
    }
}
