// SPDX-License-Identifier: Apache-2.0
package fi.opendefence.atak.voice.audio.vox

import android.util.Log
import fi.opendefence.atak.voice.audio.TAG
import fi.opendefence.atak.voice.audio.route.HeadsetRoute
import fi.opendefence.atak.voice.audio.route.HeadsetVerdict
import fi.opendefence.atak.voice.audio.route.Port
import fi.opendefence.atak.voice.audio.route.RouteSnapshot

/** What VOX reports to the plugin (D5), in [Vox]'s order of precedence. ARMED: its record listens. */
internal enum class VoxState { OFF, PAUSED_HEADSET, PAUSED_MIC, PAUSED_USER, NO_HEADSET, NOT_ARMED, WAITING_NET, ARMED }

/**
 * VOX's arming (VOICE-ROADMAP §1.3, M6a): the one owner of the record armed between bursts and of its pauses, on the
 * audio thread. The armed record's frames reach only the detector: VOX sends nothing and never presses.
 *
 * VOX wants a record while its switch is on ([setSwitch]), no pause is set, the service is armed ([armed]), the net
 * can be talked on ([canTalk]), and the headset check ([HeadsetRoute]) over [devices] finds a qualifying headset that
 * is neither rejected nor untrusted. Untrusted: its input was not listed at any evaluation while the phone was unlocked
 * ([locked]) since it connected (D2), kept in memory only; each refusal goes to [lockedConnect], whatever the
 * pause. Rejected: its record routed elsewhere, until the devices change ([devicesChanged]).
 *
 * A wired headset's record opens at once ([arm]); a Bluetooth one is not armed yet. The record's idle frames stay
 * withheld until the input it reports ([onRoute]) is the headset's own, and are checked again whenever the qualifying
 * headset changes; any other input closes the record and rejects the headset. A press ([capture]) never takes VOX's
 * record: VOX stops and releases it, and the burst builds its own as without VOX, so no audio from before the press
 * and no net audio still playing reaches the burst; VOX takes the burst's record back at its end under a fresh check.
 * What VOX wants of the record during a burst waits for the burst's end.
 *
 * Pauses: VOX's record silenced or failed (MIC); the notification's Pause while ARMED (USER). The first reason latches
 * and is written to [mark] before the record closes, so it outlives re-attaches and restarts. Only a manual press
 * ([pressed]) or the switch going off lifts it.
 *
 * [report] hears each change once, and the state again at each attach ([attached]) and each switch call, by
 * precedence: OFF, the pause, NO_HEADSET (none, or rejected), NOT_ARMED, WAITING_NET, NO_HEADSET (untrusted), then
 * ARMED once the record's input checked out. While the record arms, the last report stands.
 */
internal class Vox(
    private val mark: VoxPauseMark,
    private val devices: () -> RouteSnapshot,
    private val armed: () -> Boolean,
    private val canTalk: () -> Boolean,
    private val locked: () -> Boolean,
    private val arm: () -> Int,
    private val start: (burst: Int) -> Unit,
    private val stop: () -> Unit,
    private val releaseHold: (generation: Int) -> Unit,
    private val report: (VoxState) -> Unit,
    private val lockedConnect: () -> Unit,
) {
    private enum class Record { NONE, HELD, LIVE }

    private var switchOn = false // until the plugin's replay: fail closed
    private var pause = mark.read()
    private var verdict: HeadsetVerdict = HeadsetVerdict.Other
    private val trusted = HashSet<Port>() // inputs listed at an unlocked evaluation, while still listed
    private val rejected = HashSet<Port>()
    private var record = Record.NONE // VOX's; never a burst's
    private var wantsRecord = false
    private var heldSince = 0 // the generation of VOX's last arm: route reports from before it are stale
    private var inBurst = false
    private var reported = VoxState.OFF
    private var heard = false // the attached listener heard [reported]

    /** The plugin's switch. Off lifts a pause; on never does. Each call reports the state again: none the binder lost stays lost. */
    fun setSwitch(on: Boolean) {
        switchOn = on
        heard = false
        if (!on) lift()
        evaluate()
    }

    /** A manual press (screen, key or BLE), whatever comes of it: lifts a pause. A cause that stands pauses VOX again. */
    fun pressed() {
        lift()
        evaluate()
    }

    /** The notification's Pause. */
    fun pauseByUser() {
        if (reported == VoxState.ARMED) pauseFor(VoxPause.USER)
    }

    /** A device was added or removed: a rejected headset gets another check. */
    fun devicesChanged() {
        rejected.clear()
        evaluate()
    }

    /** A new listener, which hears the state at once. */
    fun attached() {
        heard = false
        evaluate()
    }

    /** Reads every fact again and acts on it: after any change of the switch, can-talk, the arm or the devices. */
    fun evaluate() {
        val s = devices()
        val listed = s.inputs.toHashSet()
        trusted.retainAll(listed)
        if (!locked()) trusted += listed
        val v = HeadsetRoute.classify(s)
        val changed = v != verdict
        if (changed) {
            // The device check's record (RM:166): types and the class, never an address.
            Log.i(TAG, "VOX headset check: output type ${s.output?.type}, Bluetooth class ${s.scoClass}: ${v.javaClass.simpleName}")
            verdict = v
        }
        val input = v.input
        val ready = switchOn && armed() && canTalk() && input != null && input !in rejected
        val known = input != null && input in trusted
        if (ready && !known) lockedConnect() // a pause does not hide a locked connect
        apply(ready && pause == null && known, recheck = changed)
    }

    /** TxController's capture: a press's burst, or null at its end. */
    fun capture(burst: Int?) {
        if (burst != null) {
            inBurst = true
            if (record != Record.NONE) {
                record = Record.NONE
                stop() // the burst's record starts after the press, never on one that listened before it
            }
            start(burst)
            return
        }
        inBurst = false
        // A teardown's abort comes before can-talk and the arm go false: its evaluation closes what this takes.
        if (wantsRecord && armed() && canTalk()) {
            heldSince = arm() // the burst's record, retagged under a fresh check
            record = Record.HELD
        } else {
            stop()
        }
    }

    /** The record's routed input, with its hold's generation: the hold lifts only for the headset's own input. */
    fun onRoute(
        port: Port?,
        generation: Int,
    ) {
        if (record == Record.NONE || inBurst || port == null || generation < heldSince) return
        val s = devices()
        val v = HeadsetRoute.classify(RouteSnapshot(s.inputs, s.output, s.scoClass, port))
        if (v != HeadsetVerdict.Other && v == verdict) {
            releaseHold(generation)
            record = Record.LIVE
            publish()
            return
        }
        Log.w(TAG, "VOX record routed off the headset: closed until the devices change")
        verdict.input?.let { rejected += it }
        close()
        evaluate()
    }

    /** The platform silences the live record, or lets go: silencing VOX's record pauses VOX. */
    fun onSilenced(silenced: Boolean) {
        if (silenced && record != Record.NONE) pauseFor(VoxPause.MIC)
    }

    /** A capture fault: one on VOX's record pauses VOX. True when the record was VOX's, so no burst is to end. */
    fun onFault(): Boolean {
        if (record == Record.NONE) return false
        pauseFor(VoxPause.MIC)
        return true
    }

    private fun apply(
        want: Boolean,
        recheck: Boolean = false,
    ) {
        wantsRecord = want && verdict is HeadsetVerdict.Wired // Bluetooth needs its SCO hold first
        if (wantsRecord) open(recheck) else close()
        publish()
    }

    /** A record for VOX, or, on [recheck], a fresh check of the one it holds: the headset it must route to changed. */
    private fun open(recheck: Boolean) {
        if (inBurst || (record != Record.NONE && !recheck)) return // a burst's end takes the record
        heldSince = arm()
        record = Record.HELD
    }

    private fun close() {
        if (record == Record.NONE) return
        record = Record.NONE
        stop()
    }

    private fun pauseFor(reason: VoxPause) {
        if (pause != null) return // the first reason latches
        pause = reason
        mark.write(reason) // ahead of the close: a death in between still finds VOX paused
        Log.i(TAG, "VOX paused: $reason")
        apply(want = false)
        mark.sync() // durable against a power cut, after the close: a sync can take long
    }

    private fun lift() {
        if (pause == null) return
        pause = null
        mark.erase()
    }

    private fun publish() {
        val input = verdict.input
        val p = pause
        val s =
            when {
                !switchOn -> VoxState.OFF
                p != null -> p.state
                input == null || input in rejected -> VoxState.NO_HEADSET
                !armed() -> VoxState.NOT_ARMED
                !canTalk() -> VoxState.WAITING_NET
                input !in trusted -> VoxState.NO_HEADSET
                record == Record.LIVE -> VoxState.ARMED
                else -> reported // arming: the last report stands
            }
        if (s == reported && heard) return
        reported = s
        heard = true
        report(s)
    }
}

private val VoxPause.state: VoxState
    get() =
        when (this) {
            VoxPause.HEADSET -> VoxState.PAUSED_HEADSET
            VoxPause.MIC -> VoxState.PAUSED_MIC
            VoxPause.USER -> VoxState.PAUSED_USER
        }
