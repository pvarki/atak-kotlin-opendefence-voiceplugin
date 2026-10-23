// SPDX-License-Identifier: Apache-2.0
package fi.opendefence.atak.voice.audio.vox

import android.util.Log
import fi.opendefence.atak.voice.audio.TAG
import fi.opendefence.atak.voice.audio.ipc.IVoiceListener
import fi.opendefence.atak.voice.audio.route.HeadsetRoute
import fi.opendefence.atak.voice.audio.route.HeadsetVerdict
import fi.opendefence.atak.voice.audio.route.Port
import fi.opendefence.atak.voice.audio.route.RouteSnapshot
import fi.opendefence.atak.voice.audio.route.ScoLink
import fi.opendefence.atak.voice.audio.route.VOX_BLUETOOTH
import java.util.concurrent.Executor

/**
 * What VOX reports to the plugin (D5) as [code], in [Vox]'s order of precedence, and what the notification says of it
 * ([notice]). ARMED: its record listens. OPEN: it sends, in a burst of its own.
 */
internal enum class VoxState(
    val code: Int,
    val notice: VoxNotice,
) {
    OFF(IVoiceListener.VOX_OFF, VoxNotice.NONE),
    PAUSED_HEADSET(IVoiceListener.VOX_PAUSED_HEADSET, VoxNotice.PAUSED),
    PAUSED_MIC(IVoiceListener.VOX_PAUSED_MIC, VoxNotice.PAUSED),
    PAUSED_USER(IVoiceListener.VOX_PAUSED_USER, VoxNotice.PAUSED),
    PAUSED_CAP(IVoiceListener.VOX_PAUSED_CAP, VoxNotice.PAUSED),
    PAUSED_DUTY(IVoiceListener.VOX_PAUSED_DUTY, VoxNotice.PAUSED),
    NO_HEADSET(IVoiceListener.VOX_NO_HEADSET, VoxNotice.NONE),
    NOT_ARMED(IVoiceListener.VOX_NOT_ARMED, VoxNotice.NONE),
    WAITING_NET(IVoiceListener.VOX_WAITING_NET, VoxNotice.NONE),
    OPEN(IVoiceListener.VOX_OPEN, VoxNotice.ON),
    ARMED(IVoiceListener.VOX_ARMED, VoxNotice.ON),
    ;

    /**
     * Whether the notification is posted again when VOX reports this state after [last]: for a new notice, and for the
     * same state reported again, as Vox does at each attach and switch call, which the plugin replays at every focus of
     * ATAK's window, so a notification the user swiped away (Android 14 and later), or one NotificationManager dropped,
     * comes back then. A move within one notice, such as a burst's ARMED and OPEN, posts nothing.
     */
    fun reposts(last: VoxState): Boolean = this == last || notice != last.notice
}

/**
 * What the foreground notification says of VOX. ON: "Voice activation on", with Pause, its one action (never Resume,
 * P20). PAUSED: "Voice activation paused", with no action, as only a press or the switch lifts a pause. NONE: the PTT
 * title alone. OPEN reads as ARMED: a title that followed each burst would change twice an utterance on the lock
 * screen, and NotificationManager drops a package's updates above 5 a second.
 */
internal enum class VoxNotice { ON, PAUSED, NONE }

/**
 * VOX's arming (VOICE-ROADMAP §1.3, M6a): the one owner of the record armed between bursts, of VOX's SCO hold and of
 * its pauses, on the audio thread, which [audio] is. The armed record's frames reach only the detector: VOX sends
 * nothing and never presses.
 *
 * VOX wants a record while its switch is on ([setSwitch]), no pause is set, the service is armed ([armed]), the net
 * can be talked on ([canTalk]), and the headset check ([HeadsetRoute], Bluetooth only with [bluetooth]) over [devices]
 * finds a qualifying headset that is neither rejected nor untrusted. Untrusted: its input was not listed at any
 * evaluation while the phone was unlocked ([locked]) since it connected (D2), kept in memory only; each refusal goes
 * to [lockedConnect], whatever the pause. Rejected: its record routed elsewhere, until the devices change
 * ([devicesChanged]).
 *
 * A wired headset's record opens at once ([arm]); for Bluetooth VOX first holds the call mode ([holdMode]) and SCO,
 * refusing the re-pin, and opens once SCO is up. The record's idle frames stay withheld until the input it reports
 * ([onRoute]) is the headset's own, and are checked again whenever the qualifying headset changes; any other input
 * closes the record and rejects the headset. A press ([capture]) never takes VOX's record: VOX stops and releases it,
 * and the burst builds its own as without VOX, so no audio from before the press and no net audio still playing
 * reaches the burst; VOX takes the burst's record back at its end under a fresh check. What VOX wants of the record
 * waits for the burst's end, and of the call mode and SCO for transmit's ([transmitting], the deny tone included).
 *
 * Pauses: SCO not coming up for VOX, leaving CONNECTED while the headset stays, or taken by the platform while VOX
 * waits for transmit to end (HEADSET); VOX's record silenced or failed (MIC); the notification's Pause, while VOX is
 * on, ARMED or OPEN (USER). The first reason latches and is written to [mark] before the record closes, so it outlives
 * re-attaches and restarts. Only a manual press ([pressed]) or the switch going off lifts it.
 *
 * [report] hears each change once, and the state again at each attach ([attached]) and each switch call, by
 * precedence: OFF, the pause, NO_HEADSET (none, or rejected), NOT_ARMED, WAITING_NET, NO_HEADSET (untrusted), then
 * ARMED once the record's input checked out. While the record arms, the last report stands.
 */
internal class Vox(
    private val audio: Executor,
    private val scoLink: ScoLink,
    private val mark: VoxPauseMark,
    private val devices: () -> RouteSnapshot,
    private val armed: () -> Boolean,
    private val canTalk: () -> Boolean,
    private val transmitting: () -> Boolean,
    private val locked: () -> Boolean,
    private val arm: () -> Int,
    private val start: (burst: Int) -> Unit,
    private val stop: () -> Unit,
    private val releaseHold: (generation: Int) -> Unit,
    private val holdMode: (on: Boolean) -> Unit,
    private val report: (VoxState) -> Unit,
    private val lockedConnect: () -> Unit,
    private val bluetooth: Boolean = VOX_BLUETOOTH,
) {
    private enum class Link { NONE, ACQUIRING, UP }

    private enum class Record { NONE, HELD, LIVE }

    private var switchOn = false // until the plugin's replay: fail closed
    private var pause = mark.read()
    private var verdict: HeadsetVerdict = HeadsetVerdict.Other
    private var checked: Pair<Int?, Int?>? = null // the output type and the Bluetooth class last logged
    private val trusted = HashSet<Port>() // inputs listed at an unlocked evaluation, while still listed
    private val rejected = HashSet<Port>()
    private var link = Link.NONE
    private var scoDeferred = false // VOX wants SCO, and waits for transmit to end
    private var record = Record.NONE // VOX's; never a burst's
    private var wantsRecord = false
    private var heldSince = 0 // the generation of VOX's last arm: route reports from before it are stale
    private var inBurst = false
    private var reported = VoxState.OFF
    private var heard = false // the attached listener heard [reported]

    init {
        scoLink.addStateListener(::onSco)
    }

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

    /** The notification's Pause: it acts exactly while the notification offers it, VOX on ([VoxNotice.ON]). */
    fun pauseByUser() {
        if (reported.notice == VoxNotice.ON) pauseFor(VoxPause.USER)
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
        val v = HeadsetRoute.classify(s, bluetooth)
        val changed = v != verdict
        val seen = s.output?.type to s.scoClass
        if (changed || seen != checked) {
            // The device check's record (VOICE-ROADMAP §1.3): types and the class, never an address. Each headset once,
            // the ones VOX passes over too: a car kit's class is what the open car-kit check needs (M6a's device checks).
            Log.i(TAG, "VOX headset check: output type ${s.output?.type}, Bluetooth class ${s.scoClass}: ${v.javaClass.simpleName}")
            checked = seen
        }
        if (changed) verdict = v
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
        val v = HeadsetRoute.classify(RouteSnapshot(s.inputs, s.output, s.scoClass, port), bluetooth)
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

    /** The service ends: the teardown that follows is no pause, and a pause stays for the next start. */
    fun shutdown() {
        switchOn = false
        link = Link.NONE
        record = Record.NONE
    }

    private fun apply(
        want: Boolean,
        recheck: Boolean = false,
    ) {
        val bluetooth = want && verdict is HeadsetVerdict.Bluetooth
        scoDeferred = bluetooth && link == Link.NONE && transmitting()
        // A disarm closes the record ahead of the link and the mode: a SCO record stopped after the call mode's drop
        // waits out the route change, 155 ms against 22 on the A35 with AirPods (RM M6a's 100 ms close).
        if (!want) close()
        if (bluetooth && link == Link.NONE && !scoDeferred) {
            scoLink.release(this) // a release still posted goes first: this hold starts afresh
            holdMode(true) // ahead of the link, which comes up in the call mode
            link = Link.ACQUIRING
            scoLink.acquire(this, refusesRepin = true) // a selection that fails at once pauses VOX in here
            if (link == Link.ACQUIRING && scoLink.state == ScoLink.State.CONNECTED) link = Link.UP // up for another holder
        } else if (!bluetooth && link != Link.NONE) {
            releaseLink()
        }
        wantsRecord = want && pause == null && (!bluetooth || link == Link.UP)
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

    private fun releaseLink() {
        link = Link.NONE
        holdMode(false)
        // Posted: ScoLink may still be telling its listeners of the change that got VOX here.
        audio.execute { if (link == Link.NONE) scoLink.release(this) }
    }

    private fun onSco(s: ScoLink.State) {
        if (link == Link.NONE) {
            // The platform took what VOX waits for; a headset that went is no pause, as for a link VOX holds.
            if (scoDeferred && s == ScoLink.State.SUSPENDED && waitedFor()) pauseFor(VoxPause.HEADSET)
            return
        }
        if (s == ScoLink.State.CONNECTING && link == Link.ACQUIRING) return // coming up
        when {
            s == ScoLink.State.CONNECTED -> {
                link = Link.UP
                evaluate()
            }

            waitedFor() -> {
                pauseFor(VoxPause.HEADSET) // not up, or gone from under VOX, with the headset still there
            }

            else -> {
                evaluate() // the headset went
            }
        }
    }

    /** The Bluetooth headset VOX holds SCO for, or waits to, is still there. */
    private fun waitedFor() = HeadsetRoute.classify(devices(), bluetooth) is HeadsetVerdict.Bluetooth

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
            VoxPause.CAP -> VoxState.PAUSED_CAP
            VoxPause.DUTY -> VoxState.PAUSED_DUTY
        }
