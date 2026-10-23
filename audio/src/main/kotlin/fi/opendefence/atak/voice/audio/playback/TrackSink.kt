// SPDX-License-Identifier: Apache-2.0
// Derived from TAK-XVoice app/src/main/java/com/atakmap/android/xv/audio/AudioPlayback.kt at odvoice-port-base (f0209df), Copyright 2026 XV contributors; modified by OpenDefence.
package fi.opendefence.atak.voice.audio.playback

import android.media.AudioAttributes
import android.media.AudioDeviceInfo
import android.media.AudioFormat
import android.media.AudioTimestamp
import android.media.AudioTrack
import android.util.Log
import fi.opendefence.atak.voice.audio.TAG
import fi.opendefence.atak.voice.audio.Timing
import fi.opendefence.atak.voice.audio.codec.SAMPLE_RATE_HZ
import fi.opendefence.atak.voice.audio.ipc.IVoicePlant.PREPARE_GAP_MS

/**
 * Silence written after the last audible frame that ends playback's turn: without SCO focus goes back and the track
 * plays on (WARM); over SCO the track goes, and focus and SCO stay (SCO_HOT). FAILED also ends after this long without
 * new audio, and a speaker's packet this long after its previous one begins a new burst (AudioPlayback).
 */
internal const val TRACK_IDLE_MS = 600L

/**
 * How long after a burst's last audio was written the mode is entered for a reply press: past the output's latency
 * (about 135 ms on an SM-A356B), so the switch falls in silence.
 */
internal const val REPLY_AFTER_MS = 200L

/**
 * How long SCO stays up after the track closed, so a reply within it starts without SCO set-up. From API 35 the
 * platform stops honouring the communication device of an app with no voice playback or recording about 6 s after
 * the last one ended (AudioDeviceBroker's client check), so the hold stays below that.
 */
internal const val SCO_HOLD_MS = 5_000L

/**
 * The longest wait for SCO after focus came: longer than ScoLink's own 3 s readiness timeout, so a link that never
 * answers still ends the wait, and as long as the audio buffered meanwhile.
 */
internal const val SCO_PENDING_MAX_MS = 4_000L

/**
 * Over SCO, the least audio a new track holds before its first voice frame plays, padded with silence where the mix
 * holds less: a resampling SCO output mixes a period a little over a frame, and on a link already warm (SCO_HOT, or
 * SCO that transmit holds) nearly all of it is silence. Kept until SCO gets its own step (VOICE-LATENCY-PLAN R4). A
 * track without SCO gets none: the writer keeps its effective buffer full, of silence while nobody talks.
 */
internal const val PREROLL_SAMPLES = SAMPLE_RATE_HZ / 10

/**
 * Where the mix goes: one voice-communication track, with audio focus and, for a Bluetooth headset that carries
 * audio only over HFP, SCO. Every call runs on the playback thread. The mix (AudioPlayback) holds the audio until a
 * track plays it, and the writer (Playout) fills the track.
 *
 * - IDLE: no track, no focus, no SCO.
 * - AWAITING_FOCUS: focus asked for; the mix buffers until [onFocus] answers, and a track without SCO is built
 *   meanwhile ([prepare]), so the grant only starts it.
 * - PENDING_SCO: focus held and SCO asked for; the mix buffers (up to [SPEAKER_BACKLOG_SAMPLES] a speaker) until
 *   [onScoUp], for at most [SCO_PENDING_MAX_MS].
 * - ACTIVE: the track plays, silence while nobody talks.
 * - WARM: [TRACK_IDLE_MS] of silence gave playback's focus back (exitRx), which starts the controller's cool-down,
 *   and the track, never one over SCO, plays silence on until the controller gives focus and the mode back
 *   ([onFocusReturned]: the cool-down's end, a focus loss, a teardown), the route changes or the teardown. New audio
 *   plays on it at once, unless the route needs SCO by then or a capture runs outside its audio session ([joined]):
 *   then a new track opens, in the capture's session ([onCapture] reopens it there already as transmit starts).
 *   Otherwise focus is asked for again, which ends the cool-down or joins a running transmit, and nothing waits for
 *   the answer. A burst already playing when a capture starts keeps its track, out of the canceller's reach until it
 *   ends. A transmit burst's end opens one from IDLE in the
 *   cool-down its exitTx started ([prewarm]), so a reply finds it playing.
 * - SCO_HOT: [TRACK_IDLE_MS] of silence released the track, but focus and SCO stay for [SCO_HOLD_MS].
 * - FAILED: focus was refused or lost, SCO did not come or went down, or the track did not open or stopped taking
 *   audio: the burst's audio is discarded, holding nothing, until [TRACK_IDLE_MS] pass without new audio. One refusal
 *   or failure per burst, never one per packet.
 *
 * [demand] says the mix holds new audio. [onEnded], [onIdle] and [onWriteFailed] come from the writer, posted with the
 * number [open] returned for the track, so a report about a track already gone does nothing. [onIdle] comes each time
 * the writer wrote another [TRACK_IDLE_MS] of silence, so everything audible has played; audio that came meanwhile
 * keeps the track until the next.
 *
 * The parameters are the hardware: [schedule] runs a task on the playback thread after a delay and returns its
 * cancel; [focus] and [sco] hand requests to the audio thread, which owns the controller and the SCO link (focus
 * true is the controller's enterRx, false its exitRx, which leaves a running transmit alone; [drop] is its dropRx, for a
 * key-up's run that no audio reached); [needsSco] says the route
 * is HFP-only Bluetooth; [prepare] builds a track without SCO and leaves it stopped; [open] starts that one, or builds
 * and starts another, over SCO behind the silence it is given, hands it to the writer and returns its number (0 for
 * none), and [close] takes it back and releases it, a built one too; [queued] is the most audio the mix holds for any
 * speaker or the tone, and [discard] drops all of it; [routedType] is the device the track plays on and [retarget]
 * re-applies the router's choice to it; [joined] says the open track plays in the live capture's audio session, or
 * that no capture runs; [reply] asks the audio thread to enter the mode for a reply press
 * (AudioControllerImpl.prepareReply).
 *
 * Every focus(true) is answered by one [onFocus] call, posted back to the playback thread with enterRx's result;
 * nothing plays before a grant, except in the warm window. The controller posts a focus loss to [onFocusLost], and
 * each give-back to [onFocusReturned], from the audio thread in its own order: a give-back that ended the cool-down
 * before a window burst's enterRx ran comes ahead of that request's answer. Every sco(true) is answered by
 * [onScoUp] or [onScoDown], posted back the same way, also when the link is already CONNECTED for another holder:
 * root B acquires the link, posts [onScoUp] at once if it is CONNECTED, and otherwise forwards its next CONNECTED
 * (onScoUp), DISCONNECTED or SUSPENDED (onScoDown). A missing answer ends the wait after [SCO_PENDING_MAX_MS].
 *
 * Timing (M2, [Timing]): each focus answer acted on, each track built for one, and a track over SCO's silent pad, as it
 * opens, so its voice starts at track position n.
 */
internal class TrackSink(
    private val schedule: (delayMs: Long, task: Runnable) -> () -> Unit,
    private val focus: (on: Boolean) -> Unit,
    private val drop: () -> Unit,
    private val needsSco: () -> Boolean,
    private val sco: (on: Boolean) -> Unit,
    private val prepare: () -> Unit,
    private val open: (overSco: Boolean, padSamples: Int) -> Int,
    private val close: () -> Unit,
    private val queued: () -> Int,
    private val discard: () -> Unit,
    private val routedType: () -> Int?,
    private val fast: () -> Boolean,
    private val retarget: () -> Unit,
    private val joined: () -> Boolean,
    private val reply: () -> Unit,
) {
    internal enum class State { IDLE, AWAITING_FOCUS, PENDING_SCO, ACTIVE, WARM, SCO_HOT, FAILED }

    internal var state = State.IDLE
        private set

    /** A track plays: ACTIVE or WARM. */
    internal val playing: Boolean
        get() = track != 0

    private var track = 0 // the open track's number
    private var prepared = false // a track is built for the focus answer
    private var trackOverSco = false
    private var holdingSco = false
    private var focusAnswersDue = 0
    private var cancelIdle: (() -> Unit)? = null // FAILED's end, or that of a key-up's run no audio reached
    private var cancelSco: (() -> Unit)? = null // the PENDING_SCO deadline, or the SCO_HOT hold
    private var keyed = false // a key-up began this run and no audio has reached it yet (in FAILED: it failed so)

    /**
     * A speaker keyed up (D41): a sink at rest starts as a cold burst does, so its track plays before their audio
     * comes. A run no audio reaches ends [TRACK_IDLE_MS] after the train, as a failed one does, and however it ends it
     * gives focus back at once ([drop]): nobody spoke, so no warm window holds other apps' media for a reply. A
     * cool-down the controller still owes (a press of ours that ended under the run, or one it began in) gets a warm
     * track afresh, as at a burst's end, and a transmit that ends under the run makes its track the warm track at once
     * ([prewarm]). SCO waits for the audio, so a press alone never puts the headset's microphone on the air: a route
     * that needs SCO by the focus answer ends the run ([onFocus]), and by the first audio rebuilds it ([demand]). A
     * capture that begins under the key-up's track before any audio reached it moves the track into its audio session,
     * at TALKING or at the first audio, a permit tone included. A run that failed before any audio stays FAILED while
     * key-ups come, so a train during a call costs one attempt, and its first audio begins afresh: nothing of a burst is
     * lost to a failure it never saw.
     */
    fun keyUp() {
        when {
            state == State.IDLE && !needsSco() -> {
                begin()
                keyed = true
                endDryLater()
            }

            keyed && (state == State.AWAITING_FOCUS || state == State.ACTIVE) -> {
                endDryLater()
            }

            state == State.FAILED && keyed -> {
                discardBurst() // nothing to discard: re-arms FAILED's end
            }
        }
    }

    /** The mix holds new audio. */
    fun demand() {
        val dry = keyed
        keyed = false
        when (state) {
            State.IDLE -> begin()
            State.WARM -> if (needsSco() || !joined()) rebuild() else rewarm()
            State.SCO_HOT -> resume()
            State.FAILED -> if (dry) restart() else discardBurst()
            State.ACTIVE -> if (dry) dryAudio()
            State.AWAITING_FOCUS, State.PENDING_SCO -> Unit // the mix holds it until the track plays
        }
    }

    /**
     * The answer to a focus(true). Answers come in the order asked, so while a newer request is still due an older
     * answer is stale. A refusal drops the buffered audio and the rest of the burst, one on the warm track too.
     */
    fun onFocus(granted: Boolean) {
        if (focusAnswersDue > 0) focusAnswersDue--
        if (focusAnswersDue > 0 || (state != State.AWAITING_FOCUS && state != State.ACTIVE)) return
        Timing.event("rx.focus granted=%d", if (granted) 1 else 0)
        if (!granted) {
            fail()
            return
        }
        if (state == State.ACTIVE) return // a window burst, on the warm track already
        if (needsSco()) {
            if (keyed) return teardown() // the route needs SCO since the key-up: SCO waits for the audio
            state = State.PENDING_SCO
            holdingSco = true
            armSco(SCO_PENDING_MAX_MS) {
                if (state == State.PENDING_SCO) {
                    Log.w(TAG, "SCO not up for playback after $SCO_PENDING_MAX_MS ms")
                    fail()
                }
            }
            sco(true)
            return
        }
        play(overSco = false, refusal = "no playback track")
    }

    /** The controller lost focus to a call or another app: playback stops and the rest of the burst is dropped. */
    fun onFocusLost() {
        if (state != State.IDLE && state != State.FAILED) fail()
    }

    /** SCO reached CONNECTED: the track opens and plays what was buffered (a link up for transmit answers at once). */
    fun onScoUp() {
        if (state != State.PENDING_SCO) return
        cancelScoTimer()
        play(overSco = true, refusal = "no playback track over SCO")
    }

    /**
     * SCO did not come up, dropped or was suspended. While a burst waits for it or plays over it, the rest of the
     * burst is dropped (FAILED), so a link that keeps failing costs one attempt and one warning per burst, not one
     * per frame. In SCO_HOT no burst plays: the hold simply ends, as the platform ends it on its own (see
     * [SCO_HOLD_MS]), and the next audio starts afresh.
     */
    fun onScoDown() {
        when {
            state == State.PENDING_SCO || (state == State.ACTIVE && trackOverSco) -> {
                Log.w(TAG, "SCO went down under playback: dropping the rest of the burst")
                fail()
            }

            state == State.SCO_HOT -> {
                Log.i(TAG, "SCO ended during the hold")
                teardown()
            }
        }
    }

    /**
     * The writer wrote [TRACK_IDLE_MS] of silence into track [n]. Without SCO focus goes and the track plays on
     * (WARM); over SCO only the track goes, and focus and SCO stay for [SCO_HOLD_MS]: media apps stay paused, and a
     * reply within it starts at once.
     */
    fun onIdle(n: Int) {
        if (state != State.ACTIVE || n != track || queued() > 0 || keyed) return // a key-up's run ends on its own timer
        if (!trackOverSco) {
            state = State.WARM
            focus(false)
            return
        }
        close()
        track = 0
        trackOverSco = false
        state = State.SCO_HOT
        armSco(SCO_HOLD_MS) { if (state == State.SCO_HOT) teardown() }
    }

    /**
     * A transmit burst ended, and its exitTx left focus and the mode to the controller's cool-down, whose give-back
     * ([onFocusReturned]) comes after this call: a track without SCO opens and plays silence (WARM) until then, unless
     * one is open, a burst is under way or failed, or the route needs SCO, whose link it would hold. On the speaker
     * route the controller selected the speaker for it first (AudioControllerImpl.routeForWarmTrack). A key-up's run
     * that no audio reached has a track playing silence already: it becomes the warm track.
     */
    fun prewarm() {
        if (state == State.ACTIVE && keyed) {
            cancelIdle?.invoke()
            cancelIdle = null
            keyed = false
            state = State.WARM
            focus(false)
            return
        }
        if (state != State.IDLE || needsSco()) return
        track = open(false, 0)
        if (track != 0) state = State.WARM
    }

    /**
     * A capture runs (transmit is TALKING): a warm track outside its audio session reopens in it, in silence, so the
     * echo canceller sees every burst that plays during it, its first frames included; so does a key-up's track that
     * no audio has reached yet, built before the capture began.
     */
    fun onCapture() {
        if (joined()) return
        if (state == State.ACTIVE && keyed) return reopenDry()
        if (state != State.WARM) return
        track = open(false, 0)
        if (track == 0) state = State.IDLE // a warm track holds no focus
    }

    /**
     * The first audio reached a key-up's track: it starts over SCO if the route came to need it since, as on a warm
     * track, and in a capture's session if one began under it.
     */
    private fun dryAudio() {
        if (needsSco()) {
            rebuild()
        } else if (!joined()) {
            reopenDry(audioWaits = true)
        }
    }

    /**
     * A key-up's track, built before a capture began, reopens in its session: nothing it played can be cut. If that
     * fails, focus goes back, and audio that waits starts afresh, as a rebuild does.
     */
    private fun reopenDry(audioWaits: Boolean = false) {
        track = open(false, 0)
        if (track != 0) return
        teardown()
        if (audioWaits) begin()
    }

    /**
     * The controller gave focus and the mode back: the warm track goes. A window burst whose focus answer is still due
     * waits for it as a cold burst does, since the give-back came first and that answer is a new request's.
     */
    fun onFocusReturned() {
        if (state == State.WARM) {
            teardown()
        } else if (state == State.ACTIVE && focusAnswersDue > 0) {
            close()
            track = 0
            await()
        }
    }

    /**
     * The writer wrote the last audio of the bursts that played into track [n], their terminators come. Once it is
     * heard ([REPLY_AFTER_MS]), and unless new audio came by then, the mode comes for a reply press, well before
     * [onIdle] gives focus back. Over SCO the mode is already held.
     */
    fun onEnded(n: Int) {
        if (state != State.ACTIVE || n != track || trackOverSco) return
        schedule(REPLY_AFTER_MS, Runnable { if (state == State.ACTIVE && n == track && queued() == 0) reply() })
    }

    /** A write into track [n] did not block: the track stopped or failed, and the rest of a burst is dropped. */
    fun onWriteFailed(n: Int) {
        if (n != track || (state != State.ACTIVE && state != State.WARM)) return
        Log.w(TAG, "the playback track stopped taking audio")
        if (state == State.WARM) teardown() else fail()
    }

    /**
     * The router's preferred output changed to a device of [type] (null: none). A warm track goes. Whatever holds SCO
     * (a track over it, the wait for it, the hold after a burst) goes when the output leaves Bluetooth, and so does a
     * track left on the other internal device when the output flips between speaker and earpiece: audio the mix still
     * holds then starts a track on the new route. A track over SCO is otherwise left to the communication device, never
     * retargeted (an A2DP output is suspended while SCO runs); any other track is.
     */
    fun onRoute(type: Int?) {
        val offBluetooth = type != AudioDeviceInfo.TYPE_BLUETOOTH_SCO && type != AudioDeviceInfo.TYPE_BLUETOOTH_A2DP
        val internal = type == AudioDeviceInfo.TYPE_BUILTIN_SPEAKER || type == AudioDeviceInfo.TYPE_BUILTIN_EARPIECE
        when {
            state == State.WARM -> teardown()
            offBluetooth && holdingSco -> rebuild()
            internal && state == State.ACTIVE && !trackOverSco && routedType() != type -> rebuild()
            state == State.ACTIVE && !trackOverSco && fast() != isFast(type) -> rebuild()
            state == State.ACTIVE && !trackOverSco -> retarget()
        }
    }

    /** Releases everything at once: unbind, death, shutdown. A key-up's run that no audio reached gives focus back at once. */
    fun teardown() {
        cancelIdle?.invoke()
        cancelIdle = null
        cancelScoTimer()
        if (track != 0 || prepared) close()
        track = 0
        prepared = false
        if (holdingSco) {
            holdingSco = false
            sco(false)
        }
        trackOverSco = false
        // A focus answer still due finds the sink no longer waiting; the controller gets exitRx after enterRx. WARM
        // holds none: it gave focus back, or a burst's end opened it without asking.
        if (state != State.IDLE && state != State.FAILED && state != State.WARM) {
            if (keyed) drop() else focus(false)
        }
        state = State.IDLE
        keyed = false
    }

    /**
     * A key-up's run ends [TRACK_IDLE_MS] after the train unless audio reached it ([keyUp]). Audio held up longer, as a
     * stall on LTE may, begins afresh as a cold burst; Timing logs each end (rx.dry), so S2's runs can size the wait.
     */
    private fun endDryLater() {
        cancelIdle?.invoke()
        cancelIdle =
            schedule(
                TRACK_IDLE_MS + PREPARE_GAP_MS, // past the gap between the key-ups prepare passes on, as FAILED's end
                Runnable {
                    if (keyed && (state == State.AWAITING_FOCUS || state == State.ACTIVE)) {
                        Timing.event("rx.dry")
                        teardown()
                    }
                },
            )
    }

    private fun begin() {
        askFocus()
        await()
    }

    /** Waits for focus, building a track meanwhile unless the route needs SCO, which opens its own once up. */
    private fun await() {
        state = State.AWAITING_FOCUS
        if (needsSco()) return
        prepare()
        prepared = true
        Timing.event("rx.prep")
    }

    /**
     * A window burst plays at once, on the router's choice as it is now, as a new track would: transmit holds route
     * changes back (AudioRouter). Its request ends the controller's cool-down or joins transmit's focus; nothing waits.
     */
    private fun rewarm() {
        retarget()
        state = State.ACTIVE
        askFocus()
    }

    private fun askFocus() {
        focusAnswersDue++
        focus(true)
    }

    private fun resume() {
        cancelScoTimer()
        play(overSco = true, refusal = "no playback track over warm SCO")
    }

    /** Opens the track; over SCO behind silence up to [PREROLL_SAMPLES], less what the mix holds already. */
    private fun play(
        overSco: Boolean,
        refusal: String,
    ) {
        val pad = if (overSco) (PREROLL_SAMPLES - queued()).coerceAtLeast(0) else 0
        prepared = false // open starts it, or releases it for one over SCO
        val n = open(overSco, pad)
        if (n == 0) {
            Log.w(TAG, refusal)
            fail()
            return
        }
        track = n
        trackOverSco = overSco
        state = State.ACTIVE
        if (overSco) Timing.event("rx.pad n=%d", pad.toLong())
    }

    /** The track goes, and audio the mix still holds starts one on the new route. */
    private fun rebuild() {
        teardown()
        if (queued() > 0) begin()
    }

    private fun fail() {
        val dry = keyed
        teardown()
        state = State.FAILED
        keyed = dry
        discardBurst()
    }

    /** A run that failed before any audio: its first audio begins afresh. */
    private fun restart() {
        cancelIdle?.invoke()
        cancelIdle = null
        state = State.IDLE
        begin()
    }

    /** FAILED: the audio goes until [TRACK_IDLE_MS] pass without more, which ends the burst. */
    private fun discardBurst() {
        discard()
        cancelIdle?.invoke()
        // A key-up's failure outlasts the gap between the key-ups prepare passes on, network jitter included.
        val end = if (keyed) TRACK_IDLE_MS + PREPARE_GAP_MS else TRACK_IDLE_MS
        cancelIdle =
            schedule(
                end,
                Runnable {
                    if (state == State.FAILED) {
                        state = State.IDLE
                        keyed = false
                    }
                },
            )
    }

    private fun armSco(
        delayMs: Long,
        task: () -> Unit,
    ) {
        cancelScoTimer()
        cancelSco = schedule(delayMs, Runnable { task() })
    }

    private fun cancelScoTimer() {
        cancelSco?.invoke()
        cancelSco = null
    }
}

/**
 * The playback AudioTrack: speech, 48 kHz mono 16-bit, with [TRACK_CAPACITY_FRAMES] of capacity, of which the writer
 * keeps only the effective size filled (Playout). It starts once that is full, which the writer's first writes do at
 * once. No app may capture it (ALLOW_CAPTURE_BY_NONE).
 *
 * On the speaker and wired routes, USB included, it is the fast track (D42): game usage at low latency, the one usage
 * the platform grants low latency on an SM-A356B, where the call usage's request comes back refused. That moves the
 * track off the call path, so its level follows the media volume, not the call volume, and the call path's echo
 * canceller no longer has it: the mix mutes while transmitting there (half-duplex, AudioPlayback). The call mode, whose
 * every entry mutes the media strategy for 2 s, stays off those routes (D51, AudioControllerImpl). On an SM-A356B's
 * speaker it played ~40 ms sooner in a conversation (VOICE-250MS-PLAN). Over SCO, on the earpiece and with no route
 * it is the call track: voice-communication usage at the call volume. [fast] tells which one is open; [FAST_OUTPUT]
 * false keeps the call track, and the call mode, on every route.
 *
 * It joins the live capture's
 * audio session ([captureSession]), so the echo canceller has the downlink to subtract from the microphone, and has
 * one of its own while none runs (0 asks the platform for a new one). On an SM-A356B, playback outside the capture's
 * session leaked into the uplink at about -25 to -35 dB through a whole full-duplex run; inside it the canceller
 * converged after the first burst (VOICE-LATENCY-PLAN). [prepare], [open] and [close] run on the playback thread,
 * after the writer let go of the previous track and before it takes the new one; the writer makes every call in
 * between, through the [OutTrack] [open] returns.
 *
 * Timing (M2, [Timing]): each open with the performance mode the track got, its buffer's capacity and size in frames
 * and the type of the device it is routed to (-1 for none); each write once it returns, with its start position in
 * the track, the track's latest presentation timestamp (zeros until one), its underrun count so far and its effective
 * size in frames; and that count again at each close.
 */
internal class PcmTrack(
    private val captureSession: () -> Int,
    private val preferred: () -> AudioDeviceInfo?,
) {
    /** The open track; read by the device tests. */
    internal var track: AudioTrack? = null
        private set

    /** The track [prepare] built, not started yet; read by the device tests. */
    internal var ready: AudioTrack? = null
        private set

    /** Whether the open track is the fast one; read on the writer's thread. */
    @Volatile
    internal var fast = false
        private set

    /**
     * The open track's usage, 0 for none: all the playback callback can tell our player from other apps' by (VoxBusy).
     * Read on the playback thread, which owns the track.
     */
    val usage: Int
        get() = track?.audioAttributes?.usage ?: 0

    private var readyFast = false // the kind of track [ready] is

    /** Builds a track without SCO, for the route then, and leaves it stopped, so that [open] only has to start it. */
    fun prepare() {
        ready?.release()
        readyFast = isFast(preferred()?.type)
        ready = build(overSco = false, readyFast)
    }

    /**
     * A track, playing: the one [prepare] built unless this one is over SCO or the route now wants the other kind, or a
     * new one; null when none opens. Over SCO it has no explicit device: ScoLink's pin routes it.
     */
    fun open(overSco: Boolean): OutTrack? {
        val wantFast = !overSco && isFast(preferred()?.type)
        val session = captureSession()
        // A call track built ahead outside a capture that began since would stay out of its echo canceller's reach.
        val built = ready?.takeUnless { overSco || readyFast != wantFast || (!wantFast && session != 0 && it.audioSessionId != session) }
        if (built != null) ready = null
        close()
        val t = built?.apply { preferredDevice = preferred() } ?: build(overSco, wantFast) ?: return null
        try {
            t.play()
        } catch (e: IllegalStateException) {
            Log.e(TAG, "AudioTrack did not start", e)
            t.release()
            return null
        }
        track = t
        fast = wantFast
        if (Timing.on) {
            Timing.event(
                "rx.track perf=%d cap=%d size=%d dev=%d",
                t.performanceMode.toLong(),
                t.bufferCapacityInFrames.toLong(),
                t.bufferSizeInFrames.toLong(),
                t.routedDevice?.type?.toLong() ?: -1L,
            )
        }
        return Out(t)
    }

    /** Releases the open track and the one [prepare] built. */
    fun close() {
        ready?.release()
        ready = null
        fast = false
        val t = track ?: return
        track = null
        if (Timing.on) Timing.event("rx.close underruns=%d", t.underrunCount.toLong())
        t.release() // stops it first
    }

    private fun build(
        overSco: Boolean,
        fast: Boolean,
    ): AudioTrack? {
        val bytes =
            AudioTrack
                .getMinBufferSize(SAMPLE_RATE_HZ, AudioFormat.CHANNEL_OUT_MONO, AudioFormat.ENCODING_PCM_16BIT)
                .coerceAtLeast(TRACK_CAPACITY_FRAMES * Short.SIZE_BYTES)
        val t =
            try {
                AudioTrack
                    .Builder()
                    .setAudioAttributes(
                        AudioAttributes
                            .Builder()
                            .setUsage(if (fast) AudioAttributes.USAGE_GAME else AudioAttributes.USAGE_VOICE_COMMUNICATION)
                            .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                            .setAllowedCapturePolicy(AudioAttributes.ALLOW_CAPTURE_BY_NONE)
                            .build(),
                    ).setAudioFormat(
                        AudioFormat
                            .Builder()
                            .setSampleRate(SAMPLE_RATE_HZ)
                            .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                            .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                            .build(),
                    ).setBufferSizeInBytes(bytes)
                    .setTransferMode(AudioTrack.MODE_STREAM)
                    .setPerformanceMode(if (fast) AudioTrack.PERFORMANCE_MODE_LOW_LATENCY else AudioTrack.PERFORMANCE_MODE_NONE)
                    .setSessionId(captureSession())
                    .build()
            } catch (e: UnsupportedOperationException) {
                Log.e(TAG, "AudioTrack refused the format", e)
                return null
            }
        t.preferredDevice = if (overSco) null else preferred()
        return t
    }

    fun routedType(): Int? = track?.routedDevice?.type

    /** The open track plays in the live capture's audio session, or no capture runs. */
    fun joined(): Boolean = captureSession().let { it == 0 || it == track?.audioSessionId }

    /** Re-applies the router's choice; TrackSink never retargets a track over SCO. */
    fun retarget() {
        track?.preferredDevice = preferred()
    }

    /** The writer's side of [t]. */
    private class Out(
        private val t: AudioTrack,
    ) : OutTrack {
        private var written = 0L
        private val stamp = AudioTimestamp()

        override val underruns: Int
            get() = unlessReleased(0) { t.underrunCount }

        override fun write(pcm: ShortArray): Int =
            unlessReleased(-1) {
                val n = t.write(pcm, 0, pcm.size, AudioTrack.WRITE_BLOCKING)
                if (Timing.on) {
                    // Where this write starts in the track, and the track's latest presented (position, time).
                    if (!t.getTimestamp(stamp)) {
                        stamp.framePosition = 0
                        stamp.nanoTime = 0
                    }
                    Timing.event(
                        "rx.put pos=%d ppos=%d pts=%d u=%d size=%d",
                        written,
                        stamp.framePosition,
                        stamp.nanoTime,
                        t.underrunCount.toLong(),
                        t.bufferSizeInFrames.toLong(),
                    )
                }
                if (n > 0) written += n
                n
            }

        override fun resize(frames: Int): Int = unlessReleased(-1) { t.setBufferSizeInFrames(frames) }

        override fun pendingMs(): Long = unlessReleased(0L) { unplayedMs(written, t.playbackHeadPosition) }

        /**
         * [call]'s answer, or [released] once the track was released under the writer, by a detach that gave up
         * waiting for it.
         */
        private inline fun <T> unlessReleased(
            released: T,
            call: () -> T,
        ): T =
            try {
                call()
            } catch (_: IllegalStateException) {
                released
            }
    }
}

/**
 * Of [written] frames, the milliseconds not yet played, rounded up, given the track's playback [head]: a 32-bit frame
 * count that wraps every 2^32 frames (about 24.9 h at 48 kHz), so the two are compared in 32 bits.
 */
internal fun unplayedMs(
    written: Long,
    head: Int,
): Long = ((written.toInt() - head).coerceAtLeast(0) * 1000L + SAMPLE_RATE_HZ - 1) / SAMPLE_RATE_HZ

/**
 * D51's switch: true plays the speaker, wired and USB routes on the fast track, with the call mode kept off them
 * (AudioControllerImpl); false puts every route back on the call track and the call mode.
 */
internal const val FAST_OUTPUT = true

/** The outputs the fast track plays on: the speaker and wired ones, USB included (D42). */
private val FAST_ROUTES =
    setOf(
        AudioDeviceInfo.TYPE_BUILTIN_SPEAKER,
        AudioDeviceInfo.TYPE_WIRED_HEADSET,
        AudioDeviceInfo.TYPE_WIRED_HEADPHONES,
        AudioDeviceInfo.TYPE_USB_HEADSET,
        AudioDeviceInfo.TYPE_USB_DEVICE,
    )

/** Whether playback on an output of [type] (null: none) is the fast track (PcmTrack). */
internal fun isFast(type: Int?): Boolean = FAST_OUTPUT && type != null && type in FAST_ROUTES
