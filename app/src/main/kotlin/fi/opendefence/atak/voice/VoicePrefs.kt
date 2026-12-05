package fi.opendefence.atak.voice

import android.content.SharedPreferences
import androidx.core.content.edit
import fi.opendefence.atak.voice.audio.ipc.IVoiceListener
import fi.opendefence.atak.voice.audio.ipc.IVoicePlant.VOX_SENSITIVITY_DEFAULT
import fi.opendefence.atak.voice.audio.ipc.IVoicePlant.VOX_SENSITIVITY_MAX

/**
 * The plugin's only stored values (plan §11.7): the net the user joined, by full path, until the core loses it
 * ([forgetNet]), the selected PTT device's address, whether the PTT tones play, whether voice is off, whether power
 * saving is on, whether VOX is on, VOX's sensitivity, whether volume up is a PTT key, and the voice servers this device
 * was synced with ([syncedHosts]). ATAK's clear content removes the net, the device and those servers ([clear]); the
 * settings are no data and stay. The listen toggles live in memory only. Thread safe: SharedPreferences is. The KTX `edit` is inline, so nothing of androidx runs from the APK.
 */
internal class VoicePrefs(
    private val sp: SharedPreferences,
) {
    var netPath: String?
        get() = sp.getString(NET_PATH, null)
        set(value) = sp.edit { putString(NET_PATH, value) }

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

    /** The hosts of the voice servers this device was synced with, for Main's Reconnecting (`linkLineOf`). */
    val syncedHosts: Set<String>
        get() = sp.getStringSet(SYNCED_HOSTS, null)?.toSet().orEmpty()

    /** Adds [host] to [syncedHosts]; writes only when it is new. */
    fun synced(host: String) {
        val now = syncedHosts
        if (host !in now) sp.edit { putStringSet(SYNCED_HOSTS, now + host) }
    }

    /** Whether the service's VOX [state] goes against the stored wish: another caller turned VOX on, or an off was lost. */
    fun voxStray(state: Int): Boolean = state != IVoiceListener.VOX_OFF && !vox

    /** Removes the stored net while it is still [path]: the core lost it (`VoiceState.lostNet`). A newer one stays. */
    fun forgetNet(path: String) {
        if (netPath == path) netPath = null
    }

    /** Removes the net, the device and the synced servers, synchronously: clear content may end with ATAK's process. */
    fun clear() =
        sp.edit(commit = true) {
            remove(NET_PATH)
            remove(PTT_ADDRESS)
            remove(SYNCED_HOSTS)
        }

    companion object {
        /** The preferences file, in ATAK's data directory: the plugin's code runs as ATAK. */
        const val FILE = "fi.opendefence.atak.voice"
        private const val NET_PATH = "net_path"
        private const val PTT_ADDRESS = "ptt_address"
        private const val TONES = "ptt_tones"
        private const val VOICE_OFF = "voice_off"
        private const val POWER_SAVING = "power_saving"
        private const val VOX = "vox"
        private const val VOX_SENSITIVITY = "vox_sensitivity"
        private const val VOLUME_KEY_PTT = "volume_key_ptt"
        private const val HEADSET_PTT = "headset_ptt"
        private const val SYNCED_HOSTS = "synced_hosts"
    }
}
