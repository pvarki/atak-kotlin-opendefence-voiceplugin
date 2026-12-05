package fi.opendefence.atak.voice

import android.content.SharedPreferences
import androidx.core.content.edit
import fi.opendefence.atak.voice.audio.ipc.IVoiceListener
import fi.opendefence.atak.voice.audio.ipc.IVoicePlant.VOX_SENSITIVITY_DEFAULT
import fi.opendefence.atak.voice.audio.ipc.IVoicePlant.VOX_SENSITIVITY_MAX

/**
 * The plugin's only stored values (plan §11.7): the net the user joined, by full path, with the TAK server it was
 * joined on ([join], [netOn]) until the core loses it ([forgetNet]) or the user leaves it ([leave]), the selected PTT
 * device's address, whether the PTT tones play, whether voice is off, whether power saving is on, whether VOX is on,
 * VOX's sensitivity, whether volume up is a PTT key, the TAK server the user chose for voice ([server]), the Deploy
 * App TAK servers this device has shown ODVoice ([knownServers]) with whether a newly imported one still has to be
 * asked about ([askFor]), and the voice servers this device was synced with ([syncedHosts]). ATAK's clear content
 * removes the net with its server, the device, the chosen TAK server, the known servers, the pending question and the
 * synced servers ([clear]); the settings are no data and stay. The listen toggles live in memory only. Thread safe:
 * SharedPreferences is, and [synced], [saw] and [clear] are synchronized with each other. After clear content nothing
 * is recorded until the plugin starts again ([synced], [saw]). The KTX `edit` is inline, so nothing of androidx runs
 * from the APK.
 */
internal class VoicePrefs(
    private val sp: SharedPreferences,
) {
    private var wiped = false // clear content ran: [synced] and [saw] record nothing from then on

    /** The net the user joined, by full path; written only with its TAK server ([join]) and removed by [leave]. */
    val netPath: String?
        get() = sp.getString(NET_PATH, null)

    /** The TAK server the stored net was joined on; null for a net stored before servers were recorded. */
    val netServer: TakServer?
        get() = sp.getString(NET_HOST, null)?.let { TakServer(it, sp.getInt(NET_PORT, 0)) }

    /** The stored net when it may be joined on [tak]: joined there, or stored before servers were recorded. */
    fun netOn(tak: TakServer?): String? =
        netPath?.takeIf { tak != null && netServer.let { joined -> joined == null || sameServer(joined, tak) } }

    /** The user joined [path] on [tak]: stored together. Nothing after clear content. */
    @Synchronized
    fun join(
        path: String,
        tak: TakServer,
    ) {
        if (wiped) return
        sp.edit {
            putString(NET_PATH, path)
            putString(NET_HOST, tak.host)
            putInt(NET_PORT, tak.port)
        }
    }

    /** The user left their net: the net and its server go. */
    @Synchronized
    fun leave() =
        sp.edit {
            remove(NET_PATH)
            remove(NET_HOST)
            remove(NET_PORT)
        }

    var pttAddress: String?
        get() = sp.getString(PTT_ADDRESS, null)
        set(value) = sp.edit { putString(PTT_ADDRESS, value) }

    /** Off unless the user turned the tones on. */
    var tones: Boolean
        get() = sp.getBoolean(TONES, false)
        set(value) = sp.edit { putBoolean(TONES, value) }

    /** On only while the user keeps voice off: no voice client and no voice service until they turn it on. */
    var voiceOff: Boolean
        get() = sp.getBoolean(VOICE_OFF, false)
        set(value) = sp.edit { putBoolean(VOICE_OFF, value) }

    /** Off unless the user turned it on: the voice link then pings less often (VoiceClient). */
    var powerSaving: Boolean
        get() = sp.getBoolean(POWER_SAVING, false)
        set(value) = sp.edit { putBoolean(POWER_SAVING, value) }

    /** Off unless the user turned it on in Settings, which is their consent (D2): VOX arms only on a qualifying headset. */
    var vox: Boolean
        get() = sp.getBoolean(VOX, false)
        set(value) = sp.edit { putBoolean(VOX, value) }

    /** VOX's sensitivity: the default until the user moves it, and for a stored value outside 0 to VOX_SENSITIVITY_MAX. */
    var voxSensitivity: Int
        get() = sp.getInt(VOX_SENSITIVITY, VOX_SENSITIVITY_DEFAULT).takeIf { it in 0..VOX_SENSITIVITY_MAX } ?: VOX_SENSITIVITY_DEFAULT
        set(value) = sp.edit { putInt(VOX_SENSITIVITY, value) }

    /** Off unless the user turned it on in Settings: volume up then talks in ATAK, other apps and locked (M10, M11). */
    var volumeKeyPtt: Boolean
        get() = sp.getBoolean(VOLUME_KEY_PTT, false)
        set(value) = sp.edit { putBoolean(VOLUME_KEY_PTT, value) }

    /** Off unless the user turned it on in Settings: a Bluetooth headset's talk button then talks, also locked. */
    var headsetPtt: Boolean
        get() = sp.getBoolean(HEADSET_PTT, false)
        set(value) = sp.edit { putBoolean(HEADSET_PTT, value) }

    /**
     * The TAK server the user chose in the question; voice uses it while ATAK is connected to it. Null until they
     * choose.
     */
    var server: TakServer?
        get() = sp.getString(SERVER_HOST, null)?.let { TakServer(it, sp.getInt(SERVER_PORT, 0)) }
        set(value) =
            sp.edit {
                if (value == null) {
                    remove(SERVER_HOST)
                    remove(SERVER_PORT)
                } else {
                    putString(SERVER_HOST, value.host)
                    putInt(SERVER_PORT, value.port)
                }
            }

    /** The hosts of the voice servers this device was synced with, for Main's Reconnecting (`linkLineOf`). */
    val syncedHosts: Set<String>
        get() = sp.getStringSet(SYNCED_HOSTS, null)?.toSet().orEmpty()

    /**
     * The link synced with the voice server [host]: [host] joins [syncedHosts]. Writes only what is new. Synchronized
     * with [clear], which ATAK's clear content runs on its own thread. After [clear] it records nothing until the
     * plugin starts again (ATAK exits after a clear).
     */
    @Synchronized
    fun synced(host: String) {
        if (wiped) return
        val now = syncedHosts
        if (host in now) return
        sp.edit { putStringSet(SYNCED_HOSTS, now + host) }
    }

    /** The Deploy App TAK servers this device has shown ODVoice, by [serverKey]; a new one is an import. */
    val knownServers: Set<String>
        get() = sp.getStringSet(KNOWN_SERVERS, null)?.toSet().orEmpty()

    /** The imported TAK servers, by [serverKey], the user has not answered the question about yet. */
    val askFor: Set<String>
        get() = sp.getStringSet(ASK_SERVERS, null)?.toSet().orEmpty()

    /** The user answered the question: chose a server or cancelled it. */
    @Synchronized
    fun answered() = sp.edit { remove(ASK_SERVERS) }

    /**
     * ATAK's Deploy App servers now, by [serverKey]: they join [knownServers], and the [imported] ones join [askFor].
     * Writes only what is new; nothing after clear content (the `wiped` latch). Synchronized with [clear].
     */
    @Synchronized
    fun saw(
        keys: Set<String>,
        imported: Set<String>,
    ) {
        if (wiped) return
        val known = knownServers
        val asked = askFor
        val add = !known.containsAll(keys)
        val ask = !asked.containsAll(imported)
        if (!add && !ask) return
        sp.edit {
            if (add) putStringSet(KNOWN_SERVERS, known + keys)
            if (ask) putStringSet(ASK_SERVERS, asked + imported)
        }
    }

    /** Whether the service's VOX [state] goes against the stored wish: another caller turned VOX on, or an off was lost. */
    fun voxStray(state: Int): Boolean = state != IVoiceListener.VOX_OFF && !vox

    /** Removes the stored net while it is still [path]: the core lost it (`VoiceState.lostNet`). A newer one stays. */
    fun forgetNet(path: String) {
        if (netPath == path) leave()
    }

    /**
     * Removes the net with its server, the device, the chosen TAK server, the known servers, the pending question and
     * the synced servers, synchronously: clear content may end with ATAK's process. A link that was still dialling
     * cannot write them back: [synced] and [saw] record nothing from now on.
     */
    @Synchronized
    fun clear() {
        wiped = true
        sp.edit(commit = true) {
            remove(NET_PATH)
            remove(NET_HOST)
            remove(NET_PORT)
            remove(PTT_ADDRESS)
            remove(SERVER_HOST)
            remove(SERVER_PORT)
            remove(SYNCED_HOSTS)
            remove(KNOWN_SERVERS)
            remove(ASK_SERVERS)
        }
    }

    companion object {
        /** The preferences file, in ATAK's data directory: the plugin's code runs as ATAK. */
        const val FILE = "fi.opendefence.atak.voice"
        private const val NET_PATH = "net_path"
        private const val NET_HOST = "net_host"
        private const val NET_PORT = "net_port"
        private const val PTT_ADDRESS = "ptt_address"
        private const val TONES = "ptt_tones"
        private const val VOICE_OFF = "voice_off"
        private const val POWER_SAVING = "power_saving"
        private const val VOX = "vox"
        private const val VOX_SENSITIVITY = "vox_sensitivity"
        private const val VOLUME_KEY_PTT = "volume_key_ptt"
        private const val HEADSET_PTT = "headset_ptt"
        private const val SERVER_HOST = "server_host"
        private const val SERVER_PORT = "server_port"
        private const val SYNCED_HOSTS = "synced_hosts"
        private const val KNOWN_SERVERS = "known_servers"
        private const val ASK_SERVERS = "ask_servers"
    }
}
