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

/** Volume up outside ATAK's window (VolumeKeySession, VOICE-ROADMAP M11): the APK's own id, which the binder never sends. */
internal const val INPUT_VOLUME = "volume"

/** A Bluetooth headset's talk button (HeadsetTalk): the APK's own id, which the binder never sends. */
internal const val INPUT_HEADSET = "headset"

/**
 * Every PTT input reaches transmit through here: the binder's screen and key ids, and the APK's own BLE, VOX and
 * volume key and headset ids ([INPUT_GATT], [INPUT_VOX], [INPUT_VOLUME], [INPUT_HEADSET]). Input ids are opaque
 * strings that carry no flags; only VOX's has rules of its own.
 *
 * - **OR-gate.** The first held id starts transmit and the burst lasts until the last held id is released. Another
 *   id going down meanwhile only joins the held set, and releasing one id never releases another.
 * - **Timers.** A press's down that starts a burst arms the warning at [TX_CAP_MS] - [WARN_LEAD_MS] and the cap at
 *   [TX_CAP_MS]. The burst's end disarms both. VOX's burst arms neither: it runs as long as VOX's gate is open.
 * - **Cap lock-out.** At the cap every held id moves to a locked-out set and transmit aborts with the deny tone. A
 *   locked-out id is ignored until its own up, so a key still held, or a GATT notification that repeats the down,
 *   cannot start transmit again.
 * - **VOX** (VOICE-ROADMAP M6c). VOX's id begins a burst only while no id is held or locked out, never joins one, and
 *   stays held only for a burst it began, so VOX never carries on talking for a key that was capped and is still
 *   held. Any other id going down while VOX holds the burst ends it first ([stop], VOX's terminator) and then goes down
 *   as above: a press begins a burst of its own and never runs on VOX's record (P18).
 *
 * Transmit is reached through functions so that the dispatcher holds no reference to the controller's other calls:
 * [start] begins a burst for the id that went down first, told VOX's number for VOX's id and 0 for a press, and says
 * whether one began (false while it is refused, ignored or still ending), [stop] ends it, [warn] plays the warning,
 * [cap] aborts with the deny tone. Every call, and every timer, runs on the audio thread, which [scheduler] is.
 */
internal class PttDispatcher(
    private val scheduler: ScheduledExecutorService,
    private val start: (inputId: String, burst: Int) -> Boolean,
    private val stop: () -> Unit,
    private val warn: () -> Unit,
    private val cap: () -> Unit,
) {
    private val held = LinkedHashSet<String>()
    private val lockedOut = HashSet<String>()
    private var warning: ScheduledFuture<*>? = null
    private var cutoff: ScheduledFuture<*>? = null

    /**
     * [inputId] went down, with VOX's [burst] number for [INPUT_VOX] and 0 for a press. True when this down began a
     * burst. A repeat of a held or locked-out id changes nothing.
     */
    fun down(
        inputId: String,
        burst: Int = 0,
    ): Boolean {
        if (inputId in lockedOut || inputId in held) return false
        val vox = inputId == INPUT_VOX
        if (vox && (held.isNotEmpty() || lockedOut.isNotEmpty())) return false
        if (!vox && held.remove(INPUT_VOX)) stop() // VOX's terminator, before the press's own burst
        val first = held.isEmpty()
        held += inputId
        if (first && start(inputId, burst)) {
            if (!vox) arm()
            return true
        }
        if (vox) held -= inputId // refused: VOX holds its id only for a burst it began
        return false
    }

    /** [inputId] went up. Transmit stops once no id is held; an up also ends that id's lock-out. */
    fun up(inputId: String) {
        if (lockedOut.remove(inputId)) return
        if (!held.remove(inputId) || held.isNotEmpty()) return
        disarm()
        stop()
    }

    /**
     * Transmit ended VOX's burst itself (Vox hears it at its capture's end): VOX's id leaves the held set with no
     * [stop], which from inside transmit's own stop or abort would run a second one and send a second terminator.
     * VOX's id only: dropped this way, a press's id would leave its burst on air until the cap, as its up would stop
     * nothing (plan §2.4).
     */
    fun forgetVox() {
        held -= INPUT_VOX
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
