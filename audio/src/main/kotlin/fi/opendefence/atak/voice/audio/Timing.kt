// SPDX-License-Identifier: Apache-2.0
package fi.opendefence.atak.voice.audio

import android.util.Log
import java.util.Locale

/**
 * The M2 measurement lines (VOICE-ROADMAP M2, D15): `TIMING <event> <fields> t=<System.nanoTime()>` at DEBUG. Every
 * field is a number (an index, a sequence number, a nanoTime value or a duration), so no audio, name or address can
 * pass through it. Off, a call returns at once. [on] needs a debug build and `log.tag.ODVoice` at DEBUG before the
 * voice service starts (`adb shell setprop log.tag.ODVoice DEBUG`): the one switch for every TIMING line, the core's
 * too, so a plain debug build logs none. The tests switch it.
 */
internal object Timing {
    @Volatile var on = BuildConfig.DEBUG && Log.isLoggable(TAG, Log.DEBUG)

    fun event(
        format: String,
        a: Long = 0,
        b: Long = 0,
        c: Long = 0,
        d: Long = 0,
        e: Long = 0,
    ) {
        if (!on) return
        val t = System.nanoTime()
        Log.d(TAG, "TIMING ${format.format(Locale.ROOT, a, b, c, d, e)} t=$t")
    }
}
