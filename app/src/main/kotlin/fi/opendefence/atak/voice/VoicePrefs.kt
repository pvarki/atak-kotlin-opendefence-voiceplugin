// SPDX-License-Identifier: Apache-2.0
package fi.opendefence.atak.voice

import android.content.SharedPreferences
import androidx.core.content.edit

/**
 * The plugin's only stored values (plan §11.7): the net the user joined, by full path, the selected PTT device's
 * address, whether the PTT tones play, whether voice is off, and whether power saving is on. ATAK's clear content
 * removes the net and the device ([clear]); the settings are no data and stay. The listen toggles live in memory only. Thread safe:
 * SharedPreferences is. The KTX `edit` is inline, so nothing of androidx runs from the APK.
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

    /** Removes the net and the device, synchronously: clear content may end with ATAK's process. */
    fun clear() =
        sp.edit(commit = true) {
            remove(NET_PATH)
            remove(PTT_ADDRESS)
        }

    companion object {
        /** The preferences file, in ATAK's data directory: the plugin's code runs as ATAK. */
        const val FILE = "fi.opendefence.atak.voice"
        private const val NET_PATH = "net_path"
        private const val PTT_ADDRESS = "ptt_address"
        private const val TONES = "ptt_tones"
        private const val VOICE_OFF = "voice_off"
        private const val POWER_SAVING = "power_saving"
    }
}
