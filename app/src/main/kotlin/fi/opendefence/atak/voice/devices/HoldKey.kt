// SPDX-License-Identifier: Apache-2.0
// Derived from TAK-XVoice app/src/main/java/com/atakmap/android/xv/ptt/SamsungActiveKeyForegroundReader.kt at odvoice-port-base (f0209df), Copyright 2026 XV contributors; modified by OpenDefence.
package fi.opendefence.atak.voice.devices

import android.view.KeyEvent

/**
 * A hardware key held to talk while ATAK is in the foreground (plan §3.1, N1), such as the Samsung Active Key
 * ([SamsungKey]). Root A feeds it the key events of ATAK's own window (MapView.addOnKeyListener) and sends what it
 * reports to the service as INPUT_KEY down and up.
 *
 * Only a down of [keyCode] at repeat count 0 is a press: a held key's auto-repeat, or a second down without an up
 * between, is no new press. An up without a press (the key went down while ATAK was in the background) reports
 * nothing. Every event of [keyCode] is consumed, every other key passed on. Main thread.
 */
internal class HoldKey(
    private val keyCode: Int,
    private val onPtt: (down: Boolean) -> Unit,
) {
    private var held = false

    /** One key event; true when it was [keyCode]'s, so ATAK does not handle it as well. */
    fun onKey(
        keyCode: Int,
        action: Int,
        repeatCount: Int,
    ): Boolean {
        if (keyCode != this.keyCode) return false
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
}
