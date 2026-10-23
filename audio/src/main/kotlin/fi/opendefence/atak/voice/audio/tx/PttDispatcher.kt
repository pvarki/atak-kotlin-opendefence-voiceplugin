// SPDX-License-Identifier: Apache-2.0
// Derived from TAK-XVoice app/src/main/java/com/atakmap/android/xv/audio/PttDispatcher.kt at odvoice-port-base (f0209df), Copyright 2026 XV contributors; modified by OpenDefence.
package fi.opendefence.atak.voice.audio.tx

import android.util.Log
import fi.opendefence.atak.voice.audio.TAG
import fi.opendefence.atak.voice.audio.after
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.ScheduledFuture

/** The hard transmit cap, a constant with no setting (plan §2.4): a held press ends here. */
internal const val TX_CAP_MS = 30_000L

/** The warning tone plays this long before the cap. */
internal const val WARN_LEAD_MS = 5_000L

/** The BLE PTT's input id (plan §11.2): the APK's own, so the binder, which takes only screen and key, never sends it. */
internal const val INPUT_GATT = "gatt"

/** VOX's opens (Vox, VOICE-ROADMAP M6c): the APK's own id, so the binder, which takes only screen and key, never sends it. */
internal const val INPUT_VOX = "vox"

/**
 * Every PTT input reaches transmit through here: the binder's screen and key ids, and the APK's own BLE id
 * ([INPUT_GATT]). Input ids are opaque strings that carry no flags.
 *
 * - **OR-gate.** The first held id starts transmit and the burst lasts until the last held id is released. Another
 *   id going down meanwhile only joins the held set, and releasing one id never releases another.
 * - **Timers.** A press that starts a burst arms the warning at [TX_CAP_MS] - [WARN_LEAD_MS] and the cap at
 *   [TX_CAP_MS]. The burst's end disarms both.
 * - **Cap lock-out.** At the cap every held id moves to a locked-out set and transmit aborts with the deny tone. A
 *   locked-out id is ignored until its own up, so a key still held, or a GATT notification that repeats the down,
 *   cannot start transmit again.
 *
 * Transmit is reached through functions so that the dispatcher holds no reference to the controller's other
 * calls: [start] begins a burst for the id that went down first and says whether one began (false while it is
 * refused, ignored or still ending), [stop] ends it, [warn] plays the warning, [cap] aborts with the deny tone. Every
 * call, and every timer, runs on the audio thread, which [scheduler] is.
 */
internal class PttDispatcher(
    private val scheduler: ScheduledExecutorService,
    private val start: (inputId: String) -> Boolean,
    private val stop: () -> Unit,
    private val warn: () -> Unit,
    private val cap: () -> Unit,
) {
    private val held = LinkedHashSet<String>()
    private val lockedOut = HashSet<String>()
    private var warning: ScheduledFuture<*>? = null
    private var cutoff: ScheduledFuture<*>? = null

    /** [inputId] went down. A repeat of a held or locked-out id changes nothing. */
    fun down(inputId: String) {
        if (inputId in lockedOut || inputId in held) return
        val first = held.isEmpty()
        held += inputId
        if (first && start(inputId)) arm()
    }

    /** [inputId] went up. Transmit stops once no id is held; an up also ends that id's lock-out. */
    fun up(inputId: String) {
        if (lockedOut.remove(inputId)) return
        if (!held.remove(inputId) || held.isNotEmpty()) return
        disarm()
        stop()
    }

    /**
     * Unbind, binder death and re-attach: every id is forgotten and transmit stops. A PTT device change releases only
     * its own input (Plant).
     */
    fun releaseAll() {
        held.clear()
        lockedOut.clear()
        disarm()
        stop()
    }

    private fun arm() {
        disarm()
        warning = scheduler.after(TX_CAP_MS - WARN_LEAD_MS) { warn() }
        cutoff = scheduler.after(TX_CAP_MS) { onCap() }
    }

    private fun disarm() {
        warning?.cancel(false)
        warning = null
        cutoff?.cancel(false)
        cutoff = null
    }

    private fun onCap() {
        warning = null
        cutoff = null
        Log.i(TAG, "transmit cap after $TX_CAP_MS ms: ${held.size} input(s) locked out until released")
        lockedOut += held
        held.clear()
        cap()
    }
}
