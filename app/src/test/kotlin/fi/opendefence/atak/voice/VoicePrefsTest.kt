package fi.opendefence.atak.voice

import fi.opendefence.atak.voice.audio.ipc.IVoiceListener
import fi.opendefence.atak.voice.audio.ipc.IVoicePlant.VOX_SENSITIVITY_DEFAULT
import fi.opendefence.atak.voice.audio.ipc.IVoicePlant.VOX_SENSITIVITY_MAX
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * VoicePrefs over an in-memory SharedPreferences: the values, the net with its TAK server, the servers seen, and clear
 * content removing the net, the device and the servers.
 */
class VoicePrefsTest {
    private val sp = MemoryPrefs()
    private val prefs = VoicePrefs(sp)
    private val red = TakServer("tak.red.example", 8089)
    private val blue = TakServer("tak.blue.example", 8089)

    @Test
    fun `both values are stored and read back`() {
        assertNull(prefs.netPath)
        assertNull(prefs.pttAddress)
        prefs.join("Teams/Red", red)
        prefs.pttAddress = "AA:BB:CC:DD:EE:FF"
        assertEquals("Teams/Red", VoicePrefs(sp).netPath)
        assertEquals("AA:BB:CC:DD:EE:FF", VoicePrefs(sp).pttAddress)
    }

    @Test
    fun `a lost net is forgotten only while it is still the stored one, with its server`() {
        prefs.join("Teams/Red", red)
        prefs.forgetNet("Missions/Red")
        assertEquals("Teams/Red", prefs.netPath, "the user chose another since")
        assertEquals(red, prefs.netServer)
        prefs.forgetNet("Teams/Red")
        assertNull(VoicePrefs(sp).netPath)
        assertNull(VoicePrefs(sp).netServer)
        assertEquals(emptyMap<String, Any?>(), sp.values, "net_host and net_port go with the net")
    }

    @Test
    fun `a net is stored with the TAK server it was joined on`() {
        prefs.join("Teams/Red", red)
        assertEquals("Teams/Red", VoicePrefs(sp).netPath)
        assertEquals(red, VoicePrefs(sp).netServer)
        prefs.join("Teams/Blue", blue)
        assertEquals("Teams/Blue", VoicePrefs(sp).netPath)
        assertEquals(blue, VoicePrefs(sp).netServer)
    }

    @Test
    fun `a net is joined only on the TAK server it was joined on`() {
        prefs.join("Teams/Red", red)
        assertEquals("Teams/Red", prefs.netOn(red))
        assertEquals("Teams/Red", prefs.netOn(TakServer(red.host, red.port)))
        assertNull(prefs.netOn(blue), "another deployment has its own Teams/Red")
        assertNull(prefs.netOn(TakServer(red.host, 8443)), "the same host on another port")
        assertNull(prefs.netOn(null), "no server to join on")
        assertEquals("Teams/Red", prefs.netPath, "the other server's net stays stored")
    }

    @Test
    fun `a net stored before servers were recorded is joined on any server`() {
        sp.values["net_path"] = "Teams/Red"
        assertNull(prefs.netServer)
        assertEquals("Teams/Red", prefs.netOn(red))
        assertEquals("Teams/Red", prefs.netOn(blue))
        assertNull(prefs.netOn(null))
        prefs.join("Teams/Red", blue)
        assertNull(prefs.netOn(red), "joining it records the server")
        assertEquals("Teams/Red", prefs.netOn(blue))
    }

    @Test
    fun `no net is no net on any server`() {
        assertNull(prefs.netOn(red))
        assertNull(prefs.netOn(null))
    }

    @Test
    fun `leaving removes the net and its server`() {
        prefs.join("Teams/Red", red)
        prefs.pttAddress = "AA:BB:CC:DD:EE:FF"
        prefs.leave()
        assertNull(VoicePrefs(sp).netPath)
        assertNull(VoicePrefs(sp).netServer)
        assertEquals(mapOf<String, Any?>("ptt_address" to "AA:BB:CC:DD:EE:FF"), sp.values)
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
    fun `a sync stores no TAK server`() {
        prefs.synced("mumble.one.example")
        assertNull(prefs.server)
        assertEquals(mapOf<String, Any?>("synced_hosts" to setOf("mumble.one.example")), sp.values)
        prefs.server = blue
        prefs.synced("mumble.two.example")
        assertEquals(blue, prefs.server, "the user's choice stays")
    }

    @Test
    fun `after clear a sync writes nothing`() {
        prefs.join("Missions/Alpha", red)
        prefs.synced("mumble.one.example")
        prefs.clear()
        prefs.synced("mumble.two.example")
        assertEquals(emptyMap<String, Any?>(), sp.values, "a link that was dialling cannot write the wiped values back")
        assertEquals(emptySet(), prefs.syncedHosts)
        assertNull(prefs.server)
    }

    @Test
    fun `after clear a join writes nothing`() {
        prefs.clear()
        prefs.join("Teams/Red", red)
        assertEquals(emptyMap<String, Any?>(), sp.values)
    }

    @Test
    fun `a net is joined on its server whatever the case of the host`() {
        prefs.join("Teams/Red", red)
        assertEquals("Teams/Red", prefs.netOn(TakServer(red.host.uppercase(), red.port)))
    }

    @Test
    fun `after clear the servers seen are not recorded and no question is set`() {
        prefs.saw(setOf("tak.a.fi:8089"), imported = emptySet())
        prefs.clear()
        prefs.saw(setOf("tak.a.fi:8089", "tak.b.fi:8089"), imported = setOf("tak.b.fi:8089"))
        assertEquals(emptyMap<String, Any?>(), sp.values, "a late read cannot write the wiped values back")
        assertEquals(emptySet(), prefs.knownServers)
        assertEquals(emptySet(), prefs.askFor)
    }

    @Test
    fun `no server is known and no question pending at first`() {
        assertEquals(emptySet(), prefs.knownServers)
        assertEquals(emptySet(), prefs.askFor)
    }

    @Test
    fun `the servers seen are recorded, and the earlier ones stay`() {
        prefs.saw(setOf("tak.a.fi:8089"), imported = emptySet())
        prefs.saw(setOf("tak.a.fi:8089", "tak.b.fi:8089"), imported = emptySet())
        assertEquals(setOf("tak.a.fi:8089", "tak.b.fi:8089"), VoicePrefs(sp).knownServers)
        prefs.saw(setOf("tak.b.fi:8089"), imported = emptySet())
        assertEquals(setOf("tak.a.fi:8089", "tak.b.fi:8089"), prefs.knownServers, "a server that left stays known")
        assertEquals(emptySet(), prefs.askFor, "no import, no question")
    }

    @Test
    fun `an import is asked about until the user answers`() {
        prefs.saw(setOf("tak.a.fi:8089"), imported = emptySet())
        prefs.saw(setOf("tak.a.fi:8089", "tak.b.fi:8089"), imported = setOf("tak.b.fi:8089"))
        assertEquals(setOf("tak.b.fi:8089"), VoicePrefs(sp).askFor)
        assertEquals(setOf("tak.a.fi:8089", "tak.b.fi:8089"), prefs.knownServers)
        prefs.saw(setOf("tak.a.fi:8089", "tak.b.fi:8089", "tak.c.fi:8089"), imported = setOf("tak.c.fi:8089"))
        assertEquals(setOf("tak.b.fi:8089", "tak.c.fi:8089"), prefs.askFor, "a second import joins the first")
        prefs.answered()
        assertEquals(emptySet(), VoicePrefs(sp).askFor)
        assertEquals(setOf("tak.a.fi:8089", "tak.b.fi:8089", "tak.c.fi:8089"), prefs.knownServers, "answering forgets no server")
        assertFalse(sp.values.containsKey("ask_servers"), "nothing pending is not stored")
    }

    @Test
    fun `seeing nothing new writes nothing, and no import leaves a pending question alone`() {
        prefs.saw(setOf("tak.a.fi:8089", "tak.b.fi:8089"), imported = setOf("tak.b.fi:8089"))
        val before = sp.values.toMap()
        prefs.saw(setOf("tak.a.fi:8089"), imported = emptySet())
        prefs.saw(setOf("tak.a.fi:8089", "tak.b.fi:8089"), imported = setOf("tak.b.fi:8089"))
        assertEquals(before, sp.values, "known servers and a pending question write nothing")
        assertEquals(setOf("tak.b.fi:8089"), prefs.askFor, "an unanswered question stays pending")
        prefs.saw(emptySet(), imported = emptySet())
        assertEquals(before, sp.values)
    }

    @Test
    fun `the chosen TAK server is stored by host and port, and null removes it`() {
        assertNull(prefs.server)
        prefs.server = TakServer("tak.a.fi", 8089)
        assertEquals(TakServer("tak.a.fi", 8089), VoicePrefs(sp).server)
        prefs.server = TakServer("tak.b.fi", 8443)
        assertEquals(TakServer("tak.b.fi", 8443), VoicePrefs(sp).server)
        prefs.server = null
        assertNull(VoicePrefs(sp).server)
        assertEquals(emptyMap<String, Any?>(), sp.values, "both keys are gone")
    }

    @Test
    fun `clear removes the net with its server, the device, the servers and the question, and nothing else`() {
        sp.values["someone_else"] = "kept"
        prefs.join("Missions/Alpha", red)
        prefs.pttAddress = "AA:BB:CC:DD:EE:FF"
        prefs.server = TakServer("tak.a.fi", 8089)
        prefs.synced("mumble.one.example")
        prefs.saw(setOf("tak.a.fi:8089"), imported = emptySet())
        prefs.saw(setOf("tak.a.fi:8089", "tak.b.fi:8089"), imported = setOf("tak.b.fi:8089"))
        prefs.tones = true
        prefs.vox = true
        prefs.voxSensitivity = 70
        prefs.volumeKeyPtt = true
        prefs.headsetPtt = true
        prefs.clear()
        assertNull(prefs.netPath)
        assertNull(prefs.netServer)
        assertNull(prefs.pttAddress)
        assertNull(prefs.server)
        assertEquals(emptySet(), prefs.syncedHosts)
        assertEquals(emptySet(), prefs.knownServers)
        assertEquals(emptySet(), prefs.askFor)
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
