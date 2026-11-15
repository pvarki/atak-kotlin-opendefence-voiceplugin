// SPDX-License-Identifier: Apache-2.0
// Derived from TAK-XVoice app/src/main/java/com/atakmap/android/xv/audio/TxController.kt at odvoice-port-base (f0209df), Copyright 2026 XV contributors; modified by OpenDefence.
package fi.opendefence.atak.voice.audio.tx

import android.util.Log
import fi.opendefence.atak.voice.audio.TAG
import fi.opendefence.atak.voice.audio.Timing
import fi.opendefence.atak.voice.audio.after
import fi.opendefence.atak.voice.audio.capture.IDLE_TAG
import fi.opendefence.atak.voice.audio.codec.FRAME_MS
import fi.opendefence.atak.voice.audio.codec.OpusEncoder
import fi.opendefence.atak.voice.audio.focus.AudioController
import fi.opendefence.atak.voice.audio.ipc.IVoiceListener.PTT_DENIED
import fi.opendefence.atak.voice.audio.ipc.IVoiceListener.PTT_IDLE
import fi.opendefence.atak.voice.audio.ipc.IVoiceListener.PTT_PERMIT
import fi.opendefence.atak.voice.audio.ipc.IVoiceListener.PTT_TALKING
import fi.opendefence.atak.voice.audio.ipc.IVoiceListener.PTT_TIMEOUT_WARNING
import fi.opendefence.atak.voice.audio.route.SCO_ACQUIRE_MS
import fi.opendefence.atak.voice.audio.route.SCO_COOLDOWN_MS
import fi.opendefence.atak.voice.audio.route.ScoLink
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.ScheduledFuture
import kotlin.math.sqrt

/**
 * The PCM held back while talking on a burst the BLE button ([INPUT_GATT]) began: its release click lands in it, and
 * it is dropped at the release. Only that button clicks by XVoice's data, so any other input's frames go out as soon
 * as they are encoded (VOICE-ROADMAP M3; M10's click check decides the key's).
 */
internal const val TAIL_MS = 60L

/**
 * A press this soon after the last press's stop is ignored; [REFRACTORY_COLD_MS] when it needs SCO and the link is
 * down. A VOX burst's stop arms neither: VOX takes no SCO of transmit's own, and a press right after VOX's gate closed,
 * or one that ends VOX's burst to begin its own, must not be lost.
 */
internal const val REFRACTORY_WARM_MS = 50L

/** Rapid cold presses thrash a Bluetooth chipset: each acquire and abandon leaves it worse. */
internal const val REFRACTORY_COLD_MS = 200L

/**
 * The longest wait for a live microphone before the permit tone, from the capture's start; [PRIME_COLD_MS] after a
 * cold SCO set-up, whose first frame can take most of a second.
 */
internal const val PRIME_MS = 500L
internal const val PRIME_COLD_MS = 1_500L

/** After a cold SCO set-up the uplink modem underruns for a while: the permit tone waits this long more. */
internal const val COLD_SCO_HOLD_MS = 700L

/** Priming completes after this much audio has been read (any level), or one frame at [PRIME_RMS_FLOOR]. */
internal const val PRIME_ALIVE_MS = 50L

/** A cold SCO chipset ramps up with noise-floor hiss: this much non-silent audio, or one frame at speech level. */
internal const val PRIME_ALIVE_COLD_MS = 300L

/** [PRIME_ALIVE_MS] and [PRIME_ALIVE_COLD_MS] in frames, rounded up. */
internal const val PRIME_ALIVE_FRAMES = ((PRIME_ALIVE_MS + FRAME_MS - 1) / FRAME_MS).toInt()
internal const val PRIME_ALIVE_COLD_FRAMES = ((PRIME_ALIVE_COLD_MS + FRAME_MS - 1) / FRAME_MS).toInt()

/** Above literal zeros (a not-yet-live input) and below a quiet room's noise floor. */
internal const val PRIME_RMS_FLOOR = 5

/** Above a cold SCO chipset's warm-up noise, below the onset of speech. */
internal const val PRIME_RMS_FLOOR_COLD = 200

/**
 * How long after a tone has left the track its tail may still be heard and reach the microphone: the output's own
 * pipeline, which needed 100 ms of trailing margin on a built-in speaker in XV's field tuning (TptPlayer
 * SILENCE_POSTROLL_MS). The completion comes when the mixer wrote the tone's last sample (AudioPlayback.tone), so
 * the audio the track still held then, which [TxController.onToneDone] is given, comes on top. No captured audio
 * from inside that window is ever delivered.
 */
internal const val TONE_TAIL_MS = 100L

/**
 * XV's SCO_TAIL_GUARD_MS: over Bluetooth SCO, XV waited this long more for the headset's buffers before it opened
 * the microphone, counted from the end of the 100 ms post-roll that [TONE_TAIL_MS] stands for.
 */
private const val SCO_TAIL_GUARD_MS = 350L

/** As [TONE_TAIL_MS] over Bluetooth SCO: XV's 100 ms post-roll before its marker, then its 350 ms guard. */
internal const val TONE_TAIL_SCO_MS = TONE_TAIL_MS + SCO_TAIL_GUARD_MS

/**
 * A tone whose completion has not come within twice its length and this much never will: AudioPlayback drops a
 * replaced or cleared tone without calling done. XV's TptPlayer watchdog, which kept transmit from sticking.
 */
internal const val TONE_DONE_SLACK_MS = 500L

/** Encoder failures that end a burst: a broken codec is replaced, but never once per frame. */
internal const val ENCODE_FAILURES_MAX = 3

private val EMPTY = ByteArray(0)
private val NO_PCM = ShortArray(0)

/** [TAIL_MS] in frames. */
private const val TAIL_FRAMES = (TAIL_MS / FRAME_MS).toInt()

/**
 * The transmit state machine (plan §11.4, "Audio PTT and TX"), on the audio thread (odvoice-audio), which
 * [scheduler] is. Only [PttDispatcher] calls [start], [stop] and [warn]; root B sets [canTalk] and [foreground]
 * and calls [abort], and posts capture frames to [onPcm], the capture's silencing to [onCaptureSilenced] and tone
 * completions to [onToneDone].
 *
 * A press runs IDLE, then ACQUIRING_SCO while a cold Bluetooth SCO link comes up ([needsSco]), then PRIMING until
 * the microphone delivers live audio, then PERMIT while the permit tone plays, then TALKING; WARNING is the last
 * [WARN_LEAD_MS] before the cap. Captured audio is discarded until TALKING, and leaves only through [deliver] (plan
 * §2.6 rule 2), encoded and handed to [emit]. A refused press, and transmit ended by the plugin, play one deny tone
 * (DENYING) and then return to IDLE. Only this class reports PTT states, through [onPtt]. Without [tones] no tone
 * plays: PERMIT goes straight on to TALKING with the gate open, a refusal reports DENIED and then IDLE at once, and
 * WARNING only reports. On a route without SCO, the burst's first frame, at any level, then ends PRIMING and is the
 * first to go out; never TALKING before a frame (plan P10). SCO keeps the gates: its input starts with a cold link's
 * hiss, or garbage while unrouted.
 *
 * A VOX open ([INPUT_VOX], VOICE-ROADMAP M6c) runs IDLE to TALKING at once on VOX's live record, on the encoder built
 * ahead ([startVox]). It never primes, skips the refractory, takes no SCO hold of its own, and is refused without
 * DENIED, a tone or a key-up: nobody pressed. With tones on it plays the permit tone over its first frames, which never
 * wait for it, as they carry the start of speech. Its first two frames are the onset's, the two reads that opened VOX's
 * gate. It ends as a press's burst does: the terminator at [stop], and from [abort] DENIED as well, with the deny tone
 * when tones are on.
 *
 * Hand-offs (plan §11.3): presses number their bursts up from 1, VOX's opens down from -2, so no number is used twice;
 * a press's frames are tagged with it at [capture], VOX's by the capture thread at its open decision, and [onPcm] drops
 * frames of any other burst, so a stopped or refused burst's frames still in flight never reach a new one. Every tone
 * request has its own id; its completion is posted with that id and acts only while that tone is the pending one,
 * which VOX's permit tone never is. A completion that never comes ends the pending tone after twice its length and
 * [TONE_DONE_SLACK_MS]. Audio captured while a pending tone may still be heard, up to the audio the track still held at
 * its completion and [TONE_TAIL_MS] ([TONE_TAIL_SCO_MS] while the burst holds SCO or the link is up) after it, is
 * discarded: the frame task that opens the gate is queued behind every frame read before it.
 *
 * A burst that got focus, a VOX open's too, calls [keyUp] at once, ahead of SCO, priming and any tone: the plugin's
 * key-up beacons (D41) tell listeners its audio is on its way. A press denied before focus, and a refused VOX open,
 * call nothing.
 *
 * Audio focus: [AudioController.enterTx] at the press and exitTx once the burst and its deny tone have ended. SCO:
 * held from the press, released [SCO_COOLDOWN_MS] after the burst unless another press comes, and at once by
 * abort(false), by a press on a route that does not need it, or by a VOX open. VOX holds the link for its own record
 * and refuses a re-pin, so a selection the platform drops suspends the link and VOX ends its burst; a hold of
 * transmit's would re-pin it under the burst instead. So transmit holds SCO during a burst only when that burst is a
 * press's that uses the link. A press whose SCO does not come up is denied: capture would still prefer the headset's
 * SCO input, which carries no audio without the link. A repeated CONNECTED, or CONNECTING during a re-selection,
 * changes nothing; DISCONNECTED or SUSPENDED ends a burst that used the link.
 *
 * A burst that held focus asks at its end for a track for the reply: exitTx leaves focus and the mode to
 * AudioController's cool-down, and once the task that ended the burst is done, [prewarm], which selects the speaker
 * on the speaker route and posts to playback's thread, is called if focus is still held then. A focus loss or a
 * teardown that ends a burst gives focus back within its task, and a track opened after a give-back would have none
 * to close it; a route change transmit held back reaches playback within it too, ahead of the track. A press never
 * asks: on some devices a track that opens while the record is set up delays the burst's first frame.
 *
 * Encoders: a fresh codec per burst, closed at the burst's end and never reused, so no codec state outlives its
 * burst. The next burst's is built ahead of the press, on this thread once the task at hand is done: when the
 * service is armed ([foreground]) and when a burst's encoder is closed. A press's TALKING takes it, or builds one when
 * none is ready. A VOX open takes it too, but can overtake its build: the capture thread may post the next open
 * within a frame or two of a VOX burst's close, ahead of the build that close queued. Such an open builds its own
 * before it asks for focus, quietly, so a build that fails takes no focus, sends nothing and logs nothing: the arm's
 * build logs a codec fault, as a press's does, and VOX tries again at its next onset. The ready one is closed when the
 * arm or the attach ends ([foreground] false, or [abort] without the tone; a re-attach leaves the service armed, so a
 * fresh one is built for it) and when an encode fails.
 *
 * Timing (M2, [Timing]): the burst's start, with 1 or 0 for whether focus and the mode were still held (warm) and
 * whether the screen was on ([screenOn], read only for this line, and never for a VOX open); the end of priming with
 * its reason, 1 the first frame (no tones, no SCO), 2 a frame at the level floor, 3 the frame count, 4 the timeout on
 * silent frames; TALKING with the time it took to get its encoder, which a VOX open that built its own spent ahead of
 * its start line; and each frame given to the encoder with its capture index (the burst's frames counted from 0, as
 * capture counts a press's; a VOX burst's from the onset's first), the encode call's duration and how many packets it
 * emitted, the terminator counted with the packets ahead of it.
 */
internal class TxController(
    private val scoLink: ScoLink,
    private val scheduler: ScheduledExecutorService,
    private val audio: AudioController,
    private val needsSco: () -> Boolean,
    private val capture: (burst: Int?) -> Unit,
    private val tone: (TptTone, id: Int) -> () -> Unit,
    private val newEncoder: () -> OpusEncoder,
    private val emit: (opus: ByteArray, last: Boolean) -> Unit,
    private val onPtt: (state: Int) -> Unit,
    private val keyUp: () -> Unit,
    private val ensureForeground: () -> Unit,
    private val screenOn: () -> Boolean,
    private val prewarm: () -> Unit,
) {
    internal enum class State { IDLE, ACQUIRING_SCO, PRIMING, PERMIT, TALKING, WARNING, DENYING }

    var state = State.IDLE
        private set

    /** True only while the link is up, a net is joined and Speak is granted there. False ends a burst. */
    var canTalk = false
        set(value) {
            field = value
            if (!value) abort(withTone = true)
        }

    /** Whether the permit, deny and warning tones play: the plugin's setting, off by default. */
    var tones = false

    /** Armed: the service runs in the foreground with the microphone type. False is treated like !canTalk. */
    var foreground = false
        set(value) {
            field = value
            if (value) {
                prepare()
            } else {
                abort(withTone = true)
                closeReady()
            }
        }

    private var burst = 0 // the current burst's number: a press's, or VOX's
    private var presses = 0 // the last press's number, apart from VOX's, so a press never gets the idle tag
    private var vox = false // the current burst is a VOX open's: no refractory at its end
    private var holdsSco = false
    private var coldSco = false // this burst waited for SCO to come up
    private var txEntered = false // enterTx granted, exitTx not yet called
    private var timer: ScheduledFuture<*>? = null // the current state's one timer
    private var coolDown: ScheduledFuture<*>? = null
    private var refractoryWarm: ScheduledFuture<*>? = null
    private var refractoryCold: ScheduledFuture<*>? = null
    private var toneSeq = 0
    private var pendingTone: TptTone? = null // the tone whose completion is awaited; its id is toneSeq
    private var cancelTone: (() -> Unit)? = null
    private var denyWaitsForSco = false
    private var encoder: OpusEncoder? = null // this burst's
    private var ready: OpusEncoder? = null // the next burst's: built while armed, never fed
    private var encodeFailures = 0
    private var sent = false // a voice frame went out in this burst
    private var gateOpen = false // the last tone can no longer be heard
    private val timed = Timing.on // fixed for the controller's life, so held and heldIndex never fall out of step
    private var captured = 0L // frames of this burst so far, for the timing line
    private val held = ArrayDeque<ShortArray>()
    private val heldIndex = ArrayDeque<Long>() // with timing only, as it boxes: each held frame's capture index
    private var tailFrames = 0 // TAIL_FRAMES on a burst the BLE button began, 0 otherwise
    private var primeFrames = 0
    private var primeLiveFrames = 0

    init {
        scoLink.addStateListener(::onSco)
    }

    /**
     * A press of [input], the burst's first, or for [INPUT_VOX] VOX's open of [voxBurst], its number ([startVox]); a
     * press numbers its own, and its [voxBurst] is 0. True when it began a burst; false when it was denied or ignored,
     * or a burst is still ending.
     */
    fun start(
        input: String,
        voxBurst: Int = 0,
    ): Boolean {
        if (input == INPUT_VOX) return startVox(voxBurst)
        if (state != State.IDLE) {
            Log.i(TAG, "press while $state: ignored")
            return false
        }
        val warm = scoLink.state == ScoLink.State.CONNECTED
        if (refractoryWarm != null || (refractoryCold != null && !warm && needsSco())) {
            Log.i(TAG, "press within the refractory after the last stop: ignored")
            return false
        }
        burst = ++presses
        captured = 0L
        tailFrames = if (input == INPUT_GATT) TAIL_FRAMES else 0
        if (Timing.on) Timing.event("tx.start b=%d warm=%d screen=%d", burst.toLong(), if (audio.warm) 1 else 0, if (screenOn()) 1 else 0)
        if (!foreground) ensureForeground()
        if (!canTalk || !foreground) {
            Log.i(TAG, "press denied (canTalk=$canTalk, foreground=$foreground)")
            beginDeny(waitForSco = true)
            return false
        }
        if (!audio.enterTx()) {
            Log.w(TAG, "press denied: audio focus refused")
            beginDeny(waitForSco = false)
            return false
        }
        txEntered = true
        keyUp()
        if (!needsSco()) {
            releaseSco() // a hold left by an earlier burst's cool-down: this burst does not use the link
            coldSco = false
            prime()
            return true
        }
        cancel(coolDown)
        coolDown = null
        if (!holdsSco) {
            holdsSco = true
            scoLink.acquire(this) // a selection that fails at once reports DISCONNECTED in here
        }
        when {
            scoLink.state == ScoLink.State.CONNECTED -> {
                coldSco = false
                prime()
            }

            holdsSco -> {
                coldSco = true // a link coming up after the acquire, a re-selected one too, is cold
                state = State.ACQUIRING_SCO
                timer =
                    scheduler.after(SCO_ACQUIRE_MS) {
                        if (state == State.ACQUIRING_SCO) denyWithoutSco("not up after $SCO_ACQUIRE_MS ms")
                    }
            }

            else -> {
                denyWithoutSco("selection failed")
                return false
            }
        }
        return true
    }

    /**
     * The last input was released, or another went down during VOX's burst (PttDispatcher). A deny tone that plays is
     * never cancelled by it (REV 7).
     */
    fun stop() {
        when (state) {
            State.ACQUIRING_SCO, State.PRIMING, State.PERMIT -> {
                capture(null)
                cancelPendingTone()
                toIdle()
            }

            State.TALKING, State.WARNING -> {
                capture(null)
                dropHeld() // the release click
                deliver(NO_PCM, last = true)
                toIdle()
            }

            State.IDLE, State.DENYING -> {
                return
            }
        }
    }

    /** The dispatcher's warning timer: the warning tone; frames captured under it are dropped. */
    fun warn() {
        if (state != State.TALKING) return
        state = State.WARNING
        if (tones) {
            cancelTimer()
            gateOpen = false
            playTone(TptTone.WARNING)
        }
        onPtt(PTT_TIMEOUT_WARNING)
    }

    /**
     * Ends a burst from outside the dispatcher's release. With the tone (the cap, can-talk or foreground lost, a
     * capture fault): the terminator if anything was sent, then one deny tone, and exitTx and the SCO cool-down once
     * it ends; nothing happens while a deny tone already plays. Without it (unbind, binder death, re-attach,
     * teardown): IDLE at once, with SCO released at once; a deny tone already playing is left to play out. The attach
     * ends with it, and the ready encoder with the attach.
     */
    fun abort(withTone: Boolean) {
        val busy = state != State.IDLE && state != State.DENYING
        if (withTone) {
            if (!busy) return
            windDown()
            beginDeny(waitForSco = true)
            return
        }
        if (busy) windDown()
        if (state != State.IDLE) toIdle()
        releaseSco()
        closeReady()
        prepare()
    }

    /** A captured frame. Frames of any other burst than the current one are dropped. */
    fun onPcm(
        burst: Int,
        pcm: ShortArray,
    ) {
        if (burst != this.burst) return
        captured++
        when (state) {
            State.PRIMING -> primeFrame(pcm)
            State.TALKING, State.WARNING -> talkFrame(pcm)
            else -> Unit
        }
    }

    /**
     * The platform silences the capture of [burst] (the microphone privacy toggle, the concurrent-capture policy):
     * its frames keep coming, every sample zero, which the priming gates cannot tell from a microphone warming up.
     * The burst ends with the deny tone, never the permit tone, and with the terminator if voice went out.
     */
    fun onCaptureSilenced(
        burst: Int,
        silenced: Boolean,
    ) {
        if (!silenced || burst != this.burst || state == State.IDLE || state == State.DENYING) return
        Log.w(TAG, "capture silenced by the platform: ending the burst")
        abort(withTone = true)
    }

    /**
     * The mixer wrote the last sample of the tone requested as [id], while the track still held [queuedMs] of audio
     * not yet played, that tone's tail among it. [played] says that last frame went into a playing track; when it
     * did not (the sink dropped or still buffers it), a permit tone counts as never heard. Acts only for the pending
     * tone.
     */
    fun onToneDone(
        id: Int,
        queuedMs: Long,
        played: Boolean,
    ) {
        if (pendingTone == null || id != toneSeq) return
        if (!played && pendingTone == TptTone.PERMIT) {
            Log.w(TAG, "the permit tone reached no playing track")
            abort(withTone = true) // never on the air without a permit tone that was played
            return
        }
        val t = pendingTone
        clearPendingTone()
        cancelTimer() // the tone's deadline
        when {
            t == TptTone.PERMIT && state == State.PERMIT -> talk(queuedMs)
            t == TptTone.WARNING && state == State.WARNING -> openGateAfterTone(queuedMs)
            t == TptTone.DENY && state == State.DENYING -> toIdle()
        }
    }

    /** The tone requested as [id] never completed: it was replaced or dropped. */
    private fun onToneLost(id: Int) {
        timer = null
        if (pendingTone == null || id != toneSeq) return
        Log.w(TAG, "no completion for the $pendingTone tone")
        onToneDone(id, queuedMs = 0, played = false)
    }

    /**
     * SCO did not come up for the press, so it is denied. Capture prefers the headset's SCO input whenever it is
     * listed, and without the link that input carries no audio: a permit tone would put the operator on the air
     * with silence.
     */
    private fun denyWithoutSco(why: String) {
        Log.w(TAG, "SCO $why: press denied")
        releaseSco()
        beginDeny(waitForSco = false)
    }

    /**
     * VOX's open of [burst], the number the capture thread drew at its decision: IDLE to TALKING within this call, on
     * VOX's live record and the encoder built ahead, or one built here when the open overtook that build. The record is
     * live already, past its gate's warm-up (transmit's cold-SCO path), so nothing primes and no refractory
     * applies. With tones on the permit tone plays once TALKING, never pending: no frame waits for it, and its
     * completion, or none, changes nothing. Refused unless transmit is idle, the number is VOX's ([IDLE_TAG] and
     * above are not), it can talk in the foreground, it has an encoder and focus is granted, and quietly: nobody
     * pressed, so no DENIED, tone, key-up or log line, its own build's fault included; VOX hears the next onset once
     * its gate closes. Its frames are then dropped at [onPcm]. The TIMING line comes before focus is asked for, so its
     * time to TALKING counts focus, and with timing on a focus refusal leaves that tx.start line with no tx.talking.
     */
    private fun startVox(burst: Int): Boolean {
        if (state != State.IDLE || burst >= IDLE_TAG || !canTalk || !foreground) return false
        if (ready == null) ready = build(quiet = true) ?: return false // an open can overtake the build its last close queued
        if (Timing.on) Timing.event("tx.start b=%d warm=%d", burst.toLong(), if (audio.warm) 1 else 0)
        if (!audio.enterTx()) return false
        txEntered = true
        this.burst = burst
        vox = true
        captured = 0L
        tailFrames = 0
        coldSco = false
        keyUp()
        releaseSco() // VOX holds the link for its own record; a press's cool-down hold goes
        capture(burst) // VOX's record goes on, the burst's now
        talk(queuedMs = null)
        if (tones) tone(TptTone.PERMIT, ++toneSeq)
        return true
    }

    private fun prime() {
        cancelTimer()
        state = State.PRIMING
        primeFrames = 0
        primeLiveFrames = 0
        capture(burst)
        // Only now: a cold record with the platform's voice effects can take most of the timeout just to start.
        timer = scheduler.after(if (coldSco) PRIME_COLD_MS else PRIME_MS) { onPrimeTimeout() }
    }

    private fun primeFrame(pcm: ShortArray) {
        primeFrames++
        val level = rms(pcm)
        if (level > 0) primeLiveFrames++
        val floor = if (coldSco) PRIME_RMS_FLOOR_COLD else PRIME_RMS_FLOOR
        val alive = if (coldSco) primeLiveFrames >= PRIME_ALIVE_COLD_FRAMES else primeFrames >= PRIME_ALIVE_FRAMES
        val first = !tones && !holdsSco // no tone to wait for, and no SCO input to wait out
        val exit =
            when {
                first -> 1L
                level >= floor -> 2L
                alive -> 3L
                else -> return
            }
        Timing.event("tx.prime b=%d exit=%d", burst.toLong(), exit)
        permit()
        if (first && state == State.TALKING) talkFrame(pcm) // the burst's first frame on the air
    }

    private fun onPrimeTimeout() {
        timer = null
        if (state != State.PRIMING) return
        if (primeFrames > 0) {
            Log.w(TAG, "priming timed out on $primeFrames silent frame(s): the permit tone plays anyway")
            Timing.event("tx.prime b=%d exit=4", burst.toLong())
            permit()
            return
        }
        // A permit tone now would tell the operator "you are on the air" with no audio path at all.
        Log.w(TAG, "priming timed out with no frame: the microphone is dead")
        abort(withTone = true)
    }

    private fun permit() {
        cancelTimer()
        state = State.PERMIT
        if (coldSco) {
            timer = scheduler.after(COLD_SCO_HOLD_MS) { if (state == State.PERMIT) playPermit() }
        } else {
            playPermit()
        }
    }

    private fun playPermit() {
        timer = null
        if (!tones) {
            onPtt(PTT_PERMIT)
            talk(queuedMs = null)
            return
        }
        playTone(TptTone.PERMIT)
        onPtt(PTT_PERMIT)
    }

    /**
     * TALKING on the encoder built ahead, or on a new one; the gate opens once the permit tone's [queuedMs] and tail
     * have played, or at once without a tone.
     */
    private fun talk(queuedMs: Long?) {
        encodeFailures = 0
        val made = System.nanoTime()
        encoder = ready ?: build()
        ready = null
        if (encoder == null) {
            abort(withTone = true)
            return
        }
        state = State.TALKING
        Log.i(TAG, "on the air")
        Timing.event("tx.talking b=%d enc_new=%d", burst.toLong(), System.nanoTime() - made)
        sent = false
        if (queuedMs == null) {
            cancelTimer()
            gateOpen = true
        } else {
            openGateAfterTone(queuedMs)
        }
        onPtt(PTT_TALKING)
    }

    /** The gate opens once the [queuedMs] the track held ahead of the tone's end, and the tone's tail, have played. */
    private fun openGateAfterTone(queuedMs: Long) {
        cancelTimer()
        gateOpen = false
        // The burst's route: a link it holds plays the tone over SCO also while it is re-selected (CONNECTING).
        val tail = if (holdsSco || scoLink.state == ScoLink.State.CONNECTED) TONE_TAIL_SCO_MS else TONE_TAIL_MS
        // One frame more: a frame read just before the gate opens still holds audio from a frame's time earlier.
        timer =
            scheduler.after(queuedMs.coerceAtLeast(0) + tail + FRAME_MS) {
                timer = null
                gateOpen = true
            }
    }

    private fun talkFrame(pcm: ShortArray) {
        if (!gateOpen) return // a tone may still be heard
        held.addLast(pcm)
        if (timed) heldIndex.addLast(captured - 1)
        while (held.size > tailFrames) {
            deliver(held.removeFirst(), last = false, if (timed) heldIndex.removeFirst() else -1)
        }
    }

    /**
     * The one place captured audio leaves transmit (plan §2.6 rule 2, §11.9): every packet the encoder hands back,
     * oldest first. The empty frame with [last] ends the stream: what the encoder still holds goes out, then the
     * terminator, always the burst's last packet. [index] is the frame's capture index, -1 for the terminator.
     */
    private fun deliver(
        pcm: ShortArray,
        last: Boolean,
        index: Long = -1,
    ) {
        val fed = System.nanoTime()
        val packets = if (last) finish() else encode(pcm)
        val out = packets.size + if (last) 1L else 0L
        Timing.event("tx.emit b=%d f=%d enc=%d out=%d", burst.toLong(), index, System.nanoTime() - fed, out)
        if (packets.isNotEmpty()) sent = true
        for (opus in packets) emit(opus, false)
        if (last) emit(EMPTY, true)
    }

    /**
     * A codec that throws is replaced by a new one, so the next frame encodes on fresh state, and the ready one goes
     * too, as it may share the fault. The [ENCODE_FAILURES_MAX]th failure in a burst, or a codec that cannot be
     * replaced, ends the burst instead.
     */
    private fun encode(pcm: ShortArray): List<ByteArray> {
        val enc = encoder ?: return emptyList()
        return try {
            enc.encode(pcm)
        } catch (e: RuntimeException) {
            enc.close()
            encoder = null
            closeReady()
            if (++encodeFailures >= ENCODE_FAILURES_MAX) {
                Log.e(TAG, "opus encode failed $encodeFailures times: ending the burst", e)
                abortLater()
                return emptyList()
            }
            Log.w(TAG, "opus encode failed: a fresh encoder takes the next frame", e)
            encoder = build()
            if (encoder == null) abortLater()
            emptyList()
        }
    }

    /** The end of the stream: the packets the encoder still holds. A codec that fails here loses only those. */
    private fun finish(): List<ByteArray> =
        try {
            encoder?.finish().orEmpty()
        } catch (e: RuntimeException) {
            Log.w(TAG, "opus end of stream failed", e)
            emptyList()
        }

    /** Ends this burst with the deny tone once the frame being handled is done with. */
    private fun abortLater() {
        val b = burst
        scheduler.execute { if (b == burst) abort(withTone = true) }
    }

    /** Stops what a burst runs, for an abort: the end of the stream and the terminator go out only if voice did. */
    private fun windDown() {
        cancelTimer()
        cancelPendingTone()
        capture(null)
        dropHeld()
        if (sent) deliver(NO_PCM, last = true)
        closeEncoder()
    }

    /**
     * DENIED, then one deny tone; on a cold SCO route only once SCO is up (or failed), so the headset hears it.
     * Without tones, IDLE at once.
     */
    private fun beginDeny(waitForSco: Boolean) {
        state = State.DENYING
        onPtt(PTT_DENIED)
        if (!tones) {
            toIdle()
            return
        }
        if (!waitForSco || !needsSco() || scoLink.state == ScoLink.State.CONNECTED) {
            playDeny()
            return
        }
        denyWaitsForSco = true
        if (!holdsSco) {
            holdsSco = true
            scoLink.acquire(this) // a selection that fails at once plays the tone from in here
        }
        if (!denyWaitsForSco) return
        timer = scheduler.after(SCO_ACQUIRE_MS) { if (state == State.DENYING && denyWaitsForSco) playDeny() }
    }

    private fun playDeny() {
        denyWaitsForSco = false
        playTone(TptTone.DENY)
    }

    /** Requests [t] under a fresh id; the state's one timer becomes the tone's deadline. */
    private fun playTone(t: TptTone) {
        cancelTimer()
        val id = ++toneSeq
        pendingTone = t
        cancelTone = tone(t, id)
        timer = scheduler.after(TptToneGenerator.durationMs(t) * 2 + TONE_DONE_SLACK_MS) { onToneLost(id) }
    }

    private fun cancelPendingTone() {
        cancelTone?.invoke()
        clearPendingTone()
    }

    /** Forgets the pending tone without cancelling it: a deny tone always plays out (REV 7). */
    private fun clearPendingTone() {
        pendingTone = null
        cancelTone = null
    }

    private fun toIdle() {
        cancelTimer()
        clearPendingTone()
        closeEncoder()
        dropHeld()
        gateOpen = false
        sent = false
        denyWaitsForSco = false
        if (state == State.TALKING || state == State.WARNING) Log.i(TAG, "off the air")
        state = State.IDLE
        if (txEntered) {
            txEntered = false
            audio.exitTx()
            // A focus loss or a teardown that ended the burst gives focus back within this task: ask after it.
            scheduler.execute { if (audio.warm) prewarm() }
        }
        if (holdsSco) {
            cancel(coolDown)
            coolDown =
                scheduler.after(SCO_COOLDOWN_MS) {
                    coolDown = null
                    if (state == State.IDLE) releaseSco()
                }
        }
        if (!vox) { // a press's burst only; a VOX burst's end leaves any earlier press's refractory as it was
            cancel(refractoryWarm)
            cancel(refractoryCold)
            refractoryWarm = scheduler.after(REFRACTORY_WARM_MS) { refractoryWarm = null }
            refractoryCold = scheduler.after(REFRACTORY_COLD_MS) { refractoryCold = null }
        }
        vox = false
        onPtt(PTT_IDLE)
    }

    /** Only while transmit holds the link, which during a burst means the burst uses it. */
    private fun onSco(s: ScoLink.State) {
        if (!holdsSco || s == ScoLink.State.CONNECTING) return // CONNECTING: a re-selection, not routed yet
        if (s == ScoLink.State.CONNECTED) {
            // A link that is up again after a re-selection changes nothing.
            if (state == State.ACQUIRING_SCO) {
                prime()
            } else if (state == State.DENYING && denyWaitsForSco) {
                playDeny()
            }
            return
        }
        releaseSco() // DISCONNECTED or SUSPENDED: only a fresh acquire can bring the link back
        when (state) {
            State.ACQUIRING_SCO -> {
                denyWithoutSco(s.name)
            }

            State.DENYING -> {
                if (denyWaitsForSco) playDeny()
            }

            State.PRIMING, State.PERMIT, State.TALKING, State.WARNING -> {
                Log.w(TAG, "SCO $s during transmit: ending the burst")
                windDown()
                beginDeny(waitForSco = false)
            }

            State.IDLE -> {
                return
            }
        }
    }

    private fun releaseSco() {
        cancel(coolDown)
        coolDown = null
        if (!holdsSco) return
        holdsSco = false
        scoLink.release(this)
    }

    private fun dropHeld() {
        held.clear()
        heldIndex.clear()
    }

    /** The burst's encoder ends with it, and the next burst's is built. */
    private fun closeEncoder() {
        val enc = encoder ?: return
        encoder = null
        enc.close()
        prepare()
    }

    /** Builds the next burst's encoder once the task at hand is done, while armed and none is ready. */
    private fun prepare() =
        scheduler.execute {
            if (foreground && ready == null) ready = build()
        }

    private fun closeReady() {
        ready?.close()
        ready = null
    }

    /** A new encoder, or null when the platform has none for transmit, which is logged as a fault unless [quiet]. */
    private fun build(quiet: Boolean = false): OpusEncoder? =
        try {
            newEncoder()
        } catch (e: Exception) {
            if (!quiet) Log.e(TAG, "no opus encoder for transmit", e)
            null
        }

    private fun cancelTimer() {
        cancel(timer)
        timer = null
    }

    private fun cancel(f: ScheduledFuture<*>?) {
        f?.cancel(false)
    }

    companion object {
        /** The root mean square of a frame's samples; 0 for an empty frame. */
        fun rms(pcm: ShortArray): Int = if (pcm.isEmpty()) 0 else sqrt(pcm.sumOf { it.toDouble() * it } / pcm.size).toInt()
    }
}
