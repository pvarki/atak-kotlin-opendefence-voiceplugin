// SPDX-License-Identifier: Apache-2.0
package fi.opendefence.atak.voice.audio.vox

import android.media.AudioDeviceInfo
import android.os.SystemClock
import android.util.Log
import fi.opendefence.atak.voice.audio.TAG
import fi.opendefence.atak.voice.audio.Timing
import fi.opendefence.atak.voice.audio.after
import fi.opendefence.atak.voice.audio.codec.FRAME_MS
import fi.opendefence.atak.voice.audio.ipc.IVoiceListener
import fi.opendefence.atak.voice.audio.route.HeadsetRoute
import fi.opendefence.atak.voice.audio.route.HeadsetVerdict
import fi.opendefence.atak.voice.audio.route.Port
import fi.opendefence.atak.voice.audio.route.RouteSnapshot
import fi.opendefence.atak.voice.audio.route.ScoLink
import fi.opendefence.atak.voice.audio.route.VOX_BLUETOOTH
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.ScheduledFuture

// TIMING's vox.take: the first of onOpen's checks that refused the open, or TAKEN.
private const val TAKEN = 0
private const val NOT_LISTENING = 1
private const val TRANSMIT_BUSY = 2
private const val BUSY = 3
private const val INPUT_MOVED = 4
private const val REFUSED = 5
private const val LOCKED_USB = 6 // checked ahead of REFUSED's press, but numbered last: the earlier codes keep theirs

// TIMING's vox.end: what ended VOX's burst.
private const val BY_GATE = 0 // the capture thread: the gate's close, a hold or a reopen of the record
private const val BY_VOX = 1 // VOX's own end: a pause (the cap's too), the switch, the headset, a re-check, a route report
private const val BY_TRANSMIT = 2 // within transmit: an abort, or a press the dispatcher ended the burst for

/**
 * What VOX reports to the plugin (D5) as [code], in [Vox]'s order of precedence, and what the notification says of it
 * ([notice]). ARMED: its record listens. OPEN: it sends, in a burst of its own. HELD_BACK: its record listens, but other
 * apps' audio keeps it from opening (VoxBusy).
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
    HELD_BACK(IVoiceListener.VOX_HELD_BACK, VoxNotice.ON),
    ARMED(IVoiceListener.VOX_ARMED, VoxNotice.ON),
    ;

    /**
     * Whether the notification is posted again when VOX reports this state after [last]: for a new notice, and for the
     * same state reported again, as Vox does at each attach and switch call, which the plugin replays at every focus of
     * ATAK's window, so a notification the user swiped away (Android 14 and later), or one NotificationManager dropped,
     * comes back then. A move within one notice, such as a burst's ARMED and OPEN, or ARMED and HELD_BACK as other apps
     * play, posts nothing.
     */
    fun reposts(last: VoxState): Boolean = this == last || notice != last.notice
}

/**
 * What the foreground notification says of VOX. ON: "Voice activation on", with Pause, its one action (never Resume,
 * P20). PAUSED: "Voice activation paused", with no action, as only a press or the switch lifts a pause. NONE: the PTT
 * title alone. OPEN and HELD_BACK read as ARMED: a title that followed VOX's bursts, or other apps' sounds, would change
 * twice for each on the lock screen, and NotificationManager drops a package's updates above 5 a second.
 */
internal enum class VoxNotice { ON, PAUSED, NONE }

/**
 * VOX's arming (VOICE-ROADMAP §1.3, M6a) and its bursts (M6c): the one owner of the record armed between bursts, of
 * VOX's SCO hold, of its pauses and of its own id in the dispatcher, INPUT_VOX, on the audio thread, which [audio] is.
 * The armed record's idle frames reach only the detector, until the capture thread hands VOX's onset over ([onOpen]).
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
 * VOX's own bursts run on its live record. At the gate's open the capture thread tags the record with a new number and
 * posts [onOpen], which takes the open only after its own checks, by pressing INPUT_VOX ([press]); transmit's capture of
 * that number keeps the record, now the burst's. VOX holds its id exactly while its burst runs. The burst ends at the
 * gate's close or a hold or reopen of the record ([onClose], from the capture thread), or at an end of VOX's own (a
 * pause, the switch, the headset gone or checked again, a route report): VOX releases its id ([release]) before its
 * record stops or arms again, and transmit sends the terminator, with no DENIED or tone. Or it ends within transmit (an
 * abort, or a press, for which the dispatcher ends it first), which VOX hears at the capture's end and forgets its id
 * for ([forget]), with no stop. Every end gives the record back to the detector alone by its tag ([untag]), with no
 * hold, so no warm-up. Each burst's span on air ([onAir]) and each open refused as busy ([refusedBusy]) go to the armed
 * run's summary, which the detector logs.
 *
 * Pauses: SCO not coming up for VOX, leaving CONNECTED while the headset stays, or taken by the platform while VOX
 * waits for transmit to end (HEADSET); VOX's record silenced or failed (MIC); the notification's Pause, while VOX is
 * on, ARMED, HELD_BACK or OPEN (USER); the dispatcher's 30 s cap on VOX's own burst ([capped], CAP); more than
 * [DUTY_MAX_MS] on air within any [DUTY_WINDOW_MS] (D3, DUTY), which a timer checks at the soonest the running burst
 * can pass it, a frame after, so a burst is cut within a frame of it, and a burst that ended past it inside that frame
 * pauses VOX at its end. The first reason latches and is written to [mark] before the record closes, so it outlives
 * re-attaches and restarts. Only a manual press ([pressed]) or the switch going off lifts it, and only a lift clears
 * the time on air, which [now] times and only memory keeps: a restart starts it empty.
 *
 * [report] hears each change once, and the state again at each attach ([attached]) and each switch call, by
 * precedence: OFF, the pause, NO_HEADSET (none, or rejected), NOT_ARMED, WAITING_NET, NO_HEADSET (untrusted), OPEN
 * while VOX's burst runs, then, once the record's input checked out, HELD_BACK while other apps' audio holds VOX back
 * under the busy rule ([othersBusy]; owner decision 7), whatever our own playback does, and ARMED otherwise: our
 * playback alone, the net's voice or our tones, is ordinary turn-taking. While the record arms, the last report stands,
 * but never OPEN: a burst that ended while the record arms again shows ARMED, and so does HELD_BACK once other apps no
 * longer hold VOX back. OPEN is reported once the task that took the open is done, so after the onset frames already
 * queued behind it. Other apps' players, and the end of their tail, have the report checked again ([othersChanged]).
 */
internal class Vox(
    private val audio: ScheduledExecutorService,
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
    private val lockedUsbOpen: () -> Unit, // the first open refused as locked on USB after each lock, for its AUDIT line
    private val switched: (on: Boolean) -> Unit, // the switch changed, for its AUDIT line
    private val lifted: (pause: VoxPause, byPress: Boolean) -> Unit, // a lift, by a press or the switch, for its AUDIT line
    // VOX's bursts. release has no default: without it, a burst VOX ends would stay on air until the dispatcher's cap.
    // The defaults left fail closed: press, tagged, routed and busy refuse every open, so VOX never opens; forget
    // leaves INPUT_VOX with the dispatcher, which then refuses VOX's opens; untag leaves an ended or refused number on
    // the record until the gate closes, and transmit drops the frames that carry it.
    private val press: (burst: Int) -> Boolean = { false }, // INPUT_VOX's down for [burst]: true when it began the burst
    private val release: () -> Unit, // INPUT_VOX's up
    private val forget: () -> Unit = {}, // INPUT_VOX leaves the dispatcher, with no stop
    private val untag: (burst: Int) -> Unit = {}, // the live record's tag from [burst] back to idle, if still [burst]
    private val tagged: (burst: Int) -> Boolean = { false }, // whether the live record's frames carry [burst]
    private val routed: () -> Port? = { null }, // the live record's routed input; null when unknown
    private val busy: () -> Boolean = { true }, // anything of ours audible, waiting or queued to play, or another app's
    // HELD_BACK's, with no default: without it, VOX that other apps' audio holds back would show as on.
    private val othersBusy: () -> Boolean, // other apps' audio holds VOX back: VoxBusy's BUSY_OTHERS, its tail too
    // The armed run's summary, with no defaults: a caller that leaves one out does not compile.
    private val onAir: (on: Boolean) -> Unit, // VOX's burst went on air or came off it, for its run's summary
    private val refusedBusy: () -> Unit, // an open refused as [busy], for its run's summary
    private val refusedLockedUsb: () -> Unit, // an open refused as locked on a USB headset, for its run's summary
    private val now: () -> Long = SystemClock::elapsedRealtime, // the duty cycle's clock, in ms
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
    private var lockAudited = false // [lockedUsbOpen] heard of this lock's first refused USB open; an unlocked read clears it
    private var link = Link.NONE
    private var scoDeferred = false // VOX wants SCO, and waits for transmit to end
    private var record = Record.NONE // VOX's, its own bursts' too; never a press's
    private var wantsRecord = false
    private var heldSince = 0 // the generation of VOX's last arm: route reports from before it are stale
    private var inBurst = false // a press's burst
    private var voxBurst = 0 // VOX's running burst, 0 for none: VOX holds INPUT_VOX exactly while it is set
    private var opening = 0 // the burst [onOpen] presses for, while it does: transmit's capture of it is VOX's own
    private var ending = BY_TRANSMIT // what ends the running burst, for TIMING: transmit, unless VOX ends it
    private val duty = VoxDuty()
    private var dutyCheck: ScheduledFuture<*>? = null // the running burst's
    private var reported = VoxState.OFF
    private var heard = false // the attached listener heard [reported]

    init {
        scoLink.addStateListener(::onSco)
    }

    /**
     * The plugin's switch. Off lifts a pause; on never does. Each call reports the state again: none the binder lost
     * stays lost. Each change goes to [switched] for its AUDIT line, never a replay of the same value: any code under
     * ATAK's UID can switch VOX (plan P19). Vox starts off, so a new service's first on is a change.
     */
    fun setSwitch(on: Boolean) {
        if (on != switchOn) switched(on)
        switchOn = on
        heard = false
        if (!on) lift(byPress = false)
        evaluate()
    }

    /** A manual press (screen, key or BLE), whatever comes of it: lifts a pause. A cause that stands pauses VOX again. */
    fun pressed() {
        lift(byPress = true)
        evaluate()
    }

    /** The notification's Pause: it acts exactly while the notification offers it, VOX on ([VoxNotice.ON]). */
    fun pauseByUser() {
        if (reported.notice == VoxNotice.ON) pauseFor(VoxPause.USER)
    }

    /**
     * The dispatcher's cap, ahead of transmit's abort with DENIED and the deny tone: VOX's own burst pauses VOX (CAP),
     * and the abort then ends it. A press's cap leaves VOX alone; its key, locked out while held, refuses VOX's opens.
     */
    fun capped() {
        if (voxBurst != 0) pauseFor(VoxPause.CAP)
    }

    /** A device was added or removed: a rejected headset gets another check. */
    fun devicesChanged() {
        rejected.clear()
        evaluate()
    }

    /**
     * Other apps' players changed in number, or their tail ended (VoxBusy, through the playback callback): the report is
     * checked again, so HELD_BACK lasts exactly as long as they hold VOX back. While VOX is off, as after [shutdown], it
     * does nothing.
     */
    fun othersChanged() {
        if (switchOn) publish()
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
        if (!lockedNow()) trusted += listed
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

    /**
     * The capture thread decided VOX's onset on the live record, tagged it [burst] and posted this ahead of the onset
     * ring and the burst's frames (CaptureLoop). VOX takes the open only while all of these hold, checked in this
     * order: its record is LIVE, which stands for the whole arming rule as at the last change it was told of, with no
     * press's burst or burst of its own, and still carries the number ([tagged]), as a stopped run's late read can post
     * an open too, and an arm's retag can drop the number; transmit is idle; nothing is [busy], as the capture thread
     * judged a snapshot and voice already queued is about to play; the record is still on the checked headset's own
     * input ([routed]), as frames from a new input can reach the gate ahead of the routing callback (one routed
     * elsewhere is rejected as in [onRoute]; an unknown one only refuses); the phone is not [locked] when that input is
     * a USB headset's (D2, plan P17), as a USB audio interface can stay connected with nothing in its jack, keeping its
     * trust, and a headset plugged into it raises no device event: USB VOX opens only while unlocked; and its press of
     * INPUT_VOX ([press]) began the burst, which the dispatcher refuses while any input is held or locked out, and
     * transmit quietly. A refusal gives the record's tag back ([untag]) with no hold, and is not retried while the gate
     * stays open: VOX hears the next onset once the gate closed, so it fails closed. A refused number never begins a
     * burst later, so transmit drops its frames. Each open refused as locked on USB goes to the armed run's summary
     * ([refusedLockedUsb]), and the first after each lock to [lockedUsbOpen] too, for its AUDIT line: a refusal cannot
     * tell the wearer from someone else holding the phone, so one line a lock records the attempt without one per
     * utterance. A lock ends at VOX's next read of the phone unlocked, at an evaluation or an open on USB.
     */
    fun onOpen(burst: Int) {
        val why = take(burst)
        if (why == TAKEN) audio.execute { publish() } else untag(burst)
        if (why == BUSY) refusedBusy()
        if (why == LOCKED_USB) {
            refusedLockedUsb()
            if (!lockAudited) lockedUsbOpen()
            lockAudited = true
        }
        Timing.event("vox.take b=%d why=%d", burst.toLong(), why.toLong())
    }

    /**
     * The capture thread ended VOX's burst [burst]: its gate closed on the frame just read, or its record was held or
     * reopened. A burst already ended, or one VOX refused, is not the running one, and nothing happens.
     */
    fun onClose(burst: Int) {
        if (burst == voxBurst) endBurst(BY_GATE)
    }

    /**
     * TxController's capture: a burst's number at its start, null at its end. The number VOX's own open presses for
     * ([opening]) keeps VOX's record, now the burst's. At a VOX burst's end, by whatever path, VOX lets go of the burst
     * ([ended]); at a press's, it takes the burst's record back under a fresh check.
     */
    fun capture(burst: Int?) {
        if (burst != null && burst == opening) {
            voxBurst = burst
            return
        }
        if (burst == null && voxBurst != 0) {
            ended()
            return
        }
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

    /**
     * The record's routed input, with its hold's generation: the hold lifts only for the headset's own input. A report
     * during VOX's burst, which comes after a route change, ends the burst first and is then checked: none is dropped.
     */
    fun onRoute(
        port: Port?,
        generation: Int,
    ) {
        if (record == Record.NONE || inBurst || port == null || generation < heldSince) return
        endBurst()
        val s = devices()
        val v = HeadsetRoute.classify(RouteSnapshot(s.inputs, s.output, s.scoClass, port), bluetooth)
        if (v != HeadsetVerdict.Other && v == verdict) {
            releaseHold(generation)
            record = Record.LIVE
            publish()
            return
        }
        reject()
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

    /**
     * The service ends: the teardown that follows is no pause, and a pause stays for the next start. The attach's end
     * ended any VOX burst ahead of this, within transmit.
     */
    fun shutdown() {
        switchOn = false
        link = Link.NONE
        record = Record.NONE
        voxBurst = 0
        dutyCheck?.cancel(false)
        dutyCheck = null
    }

    /** Reads [locked]. A read of the phone unlocked ends the lock: the next lock's first refused USB open is audited. */
    private fun lockedNow(): Boolean = locked().also { if (!it) lockAudited = false }

    /** Why the open of [burst] is refused, by the first check that fails (see [onOpen]), or [TAKEN] once it began. */
    private fun take(burst: Int): Int {
        if (record != Record.LIVE || inBurst || voxBurst != 0 || !tagged(burst)) return NOT_LISTENING
        if (transmitting()) return TRANSMIT_BUSY
        if (busy()) return BUSY
        val port = routed()
        val input = verdict.input
        if (port == null || input == null) return INPUT_MOVED
        if (port.type != input.type || port.address != input.address) { // as HeadsetRoute compares them
            reject()
            return INPUT_MOVED
        }
        if (input.type == AudioDeviceInfo.TYPE_USB_HEADSET && lockedNow()) return LOCKED_USB
        opening = burst
        val began = press(burst) // transmit's capture of the burst comes back in here, within the press
        opening = 0
        if (!began) return REFUSED
        duty.open(now())
        onAir(true)
        checkDuty()
        return TAKEN
    }

    /**
     * The running burst's duty check, at the soonest its time on air can pass [DUTY_MAX_MS], a frame after it. Spans
     * that slid out of the window meanwhile only put the crossing off, so the check is set again for it: none is late.
     */
    private fun checkDuty() {
        val due = (DUTY_MAX_MS - duty.usedMs(now())).coerceAtLeast(0) + FRAME_MS
        dutyCheck =
            audio.after(due) {
                dutyCheck = null
                when {
                    voxBurst == 0 -> Unit
                    duty.usedMs(now()) > DUTY_MAX_MS -> pauseFor(VoxPause.DUTY)
                    else -> checkDuty()
                }
            }
    }

    /**
     * VOX ends its running burst itself, [by] its gate's close or its own decision, before its record stops or arms
     * again: its id goes up, so transmit stops, with the terminator and no DENIED or tone, and its capture's end brings
     * [ended]. At the cap the id is locked out and its up only ends that: the cap's abort, in the same task, ends it.
     */
    private fun endBurst(by: Int = BY_VOX) {
        if (voxBurst == 0) return
        ending = by
        release()
    }

    /**
     * VOX's burst ended, whatever ended it: transmit is inside its stop or abort, past the burst's capture. The id is
     * forgotten, never released, as a release from in here would stop transmit again and send a second terminator; the
     * record, VOX's again if it still runs, is untagged with no hold, so the detector hears it on with no warm-up (M6b
     * §11). The report follows once the task that ended the burst is done, and so does a DUTY pause if the burst ended
     * past the limit inside its check's frame: from in here, the pause's close and mark would come ahead of the
     * terminator.
     */
    private fun ended() {
        val burst = voxBurst
        voxBurst = 0
        forget()
        duty.close(now())
        onAir(false)
        dutyCheck?.cancel(false)
        dutyCheck = null
        untag(burst)
        Timing.event("vox.end b=%d by=%d", burst.toLong(), ending.toLong())
        ending = BY_TRANSMIT
        audio.execute {
            if (duty.usedMs(now()) > DUTY_MAX_MS) pauseFor(VoxPause.DUTY) // a press that ended it, too: it lifted nothing
            publish()
        }
    }

    /** The record routed off the checked headset: it closes, and the headset stays rejected until the devices change. */
    private fun reject() {
        Log.w(TAG, "VOX record routed off the headset: closed until the devices change")
        verdict.input?.let { rejected += it }
        close()
        evaluate()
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

    /**
     * A record for VOX, or, on [recheck], a fresh check of the one it holds: the headset it must route to changed, and
     * VOX's burst on it ends first.
     */
    private fun open(recheck: Boolean) {
        if (inBurst || (record != Record.NONE && !recheck)) return // a burst's end takes the record
        endBurst()
        heldSince = arm()
        record = Record.HELD
    }

    /** VOX's record stops, after VOX's burst on it ended. */
    private fun close() {
        if (record == Record.NONE) return
        endBurst()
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
        // Durable against a power cut, after the close, and posted, as a sync can take long: the cap's abort, later
        // in the task that pauses, ends the burst first.
        audio.execute { mark.sync() }
    }

    /**
     * Lifts the pause in force, and clears the time on air with it. With none in force a press or the switch going off
     * keeps the time, so D3 counts across presses: one now and then never starts it over. Each lift goes to [lifted]
     * with its reason and what lifted it, a press ([byPress]) or the switch, for its AUDIT line: VOX may send again,
     * and any code under ATAK's UID can press or switch (plan P19). A pause a start reads from [mark] shows only in its
     * lift.
     */
    private fun lift(byPress: Boolean) {
        val reason = pause ?: return
        duty.clear()
        pause = null
        mark.erase()
        lifted(reason, byPress)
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
                voxBurst != 0 -> VoxState.OPEN
                record == Record.LIVE && othersBusy() -> VoxState.HELD_BACK
                record == Record.LIVE -> VoxState.ARMED
                reported == VoxState.OPEN -> VoxState.ARMED
                reported == VoxState.HELD_BACK && !othersBusy() -> VoxState.ARMED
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
