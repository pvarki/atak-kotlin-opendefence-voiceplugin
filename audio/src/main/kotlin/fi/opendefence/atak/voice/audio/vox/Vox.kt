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
 * VOX's arming (VOICE-ROADMAP §1.3, M6a), on the audio thread: what VOX wants, and what it reports. VOX sends nothing
 * and never presses.
 *
 * VOX wants a record while its switch is on ([setSwitch]), no pause is set, the service is armed ([armed]), the net
 * can be talked on ([canTalk]), and the headset check ([HeadsetRoute]) over [devices] finds a qualifying headset that
 * is trusted: its input was listed at an evaluation while the phone was unlocked ([locked]) since it connected (D2),
 * kept in memory only. Each refusal of an untrusted one goes to [lockedConnect], whatever the pause.
 *
 * A pause outlives re-attaches and restarts in [mark]. Only a manual press ([pressed]) or the switch going off lifts
 * it.
 *
 * [report] hears each change once, and the state again at each attach ([attached]) and each switch call, by
 * precedence: OFF, the pause, NO_HEADSET (none), NOT_ARMED, WAITING_NET, NO_HEADSET (untrusted), then ARMED once the
 * record's input checked out. While the record arms, the last report stands.
 */
internal class Vox(
    private val mark: VoxPauseMark,
    private val devices: () -> RouteSnapshot,
    private val armed: () -> Boolean,
    private val canTalk: () -> Boolean,
    private val locked: () -> Boolean,
    private val report: (VoxState) -> Unit,
    private val lockedConnect: () -> Unit,
) {
    private var switchOn = false // until the plugin's replay: fail closed
    private var pause = mark.read()
    private var verdict: HeadsetVerdict = HeadsetVerdict.Other
    private val trusted = HashSet<Port>() // inputs listed at an unlocked evaluation, while still listed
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

    /** A device was added or removed. */
    fun devicesChanged() = evaluate()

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
        if (v != verdict) {
            // The device check's record (RM:166): types and the class, never an address.
            Log.i(TAG, "VOX headset check: output type ${s.output?.type}, Bluetooth class ${s.scoClass}: ${v.javaClass.simpleName}")
            verdict = v
        }
        val input = v.input
        val ready = switchOn && armed() && canTalk() && input != null
        val known = input != null && input in trusted
        if (ready && !known) lockedConnect() // a pause does not hide a locked connect
        publish()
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
                input == null -> VoxState.NO_HEADSET
                !armed() -> VoxState.NOT_ARMED
                !canTalk() -> VoxState.WAITING_NET
                input !in trusted -> VoxState.NO_HEADSET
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
