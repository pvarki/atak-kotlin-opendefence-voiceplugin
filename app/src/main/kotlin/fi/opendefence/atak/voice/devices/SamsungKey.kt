// SPDX-License-Identifier: Apache-2.0
// Derived from TAK-XVoice app/src/main/java/com/atakmap/android/xv/ptt/SamsungActiveKeyForegroundReader.kt and app/src/main/java/com/atakmap/android/xv/util/SamsungActiveKey.kt at odvoice-port-base (f0209df), Copyright 2026 XV contributors; modified by OpenDefence.
package fi.opendefence.atak.voice.devices

import android.view.KeyEvent

/**
 * The Samsung Active Key (XCover, Tab Active) as a PTT key while ATAK is in the foreground (plan §3.1, N1). Root A
 * feeds it ATAK's key events (MapView.addOnKeyListener) on supported models only ([supported]), and sends what it
 * reports to the service as INPUT_KEY down and up.
 *
 * The key arrives as KeyEvent 1015, a down on the press and an up on the release; the system's broadcast for it
 * never comes on the firmware tested (XV docs/hardware/samsung-active-key.md). Only a down at repeat count 0 is a
 * press: a held key's auto-repeat, or a second down without an up between, is no new press. An up without a press
 * (the key went down while ATAK was in the background) reports nothing. Every event of the key is consumed, every
 * other key passed on. Main thread.
 */
internal class SamsungKey(
    private val onPtt: (down: Boolean) -> Unit,
) {
    private var held = false

    /** One key event; true when it was the Active Key's, so ATAK does not handle it as well. */
    fun onKey(
        keyCode: Int,
        action: Int,
        repeatCount: Int,
    ): Boolean {
        if (keyCode != KEY_CODE) return false
        when (action) {
            KeyEvent.ACTION_DOWN -> {
                if (repeatCount != 0 || held) return true
                held = true
                onPtt(true)
            }

            KeyEvent.ACTION_UP -> {
                if (!held) return true
                held = false
                onPtt(false)
            }

            else -> {
                return false
            }
        }
        return true
    }

    /** The listener goes (the plugin stops): a press in progress is released. */
    fun release() {
        if (!held) return
        held = false
        onPtt(false)
    }

    companion object {
        /** Samsung's PTT key code, the side Active Key. */
        const val KEY_CODE = 1015

        // The models with the key that XV listed: Tab Active5, Tab Active4 Pro, Tab Active3, XCover7, XCover6 Pro.
        private val MODELS =
            listOf("SM-X300", "SM-X306", "SM-X308", "SM-T630", "SM-T636", "SM-T570", "SM-T575", "SM-T577", "SM-G556", "SM-G736")

        /** True on a Samsung model that has the key, from Build.MANUFACTURER and Build.MODEL. */
        fun supported(
            manufacturer: String,
            model: String,
        ): Boolean {
            if (!manufacturer.equals("samsung", ignoreCase = true)) return false
            val m = model.trim()
            return m.isNotEmpty() && MODELS.any { m.startsWith(it, ignoreCase = true) }
        }
    }
}
